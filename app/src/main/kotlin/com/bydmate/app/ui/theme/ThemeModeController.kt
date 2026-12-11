package com.bydmate.app.ui.theme

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.ContentObserver
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.data.autoservice.SentinelDecoder
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.nativestack.FidAddresses
import com.bydmate.app.data.vehicle.BatchReadItem
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.service.TrackingService
import com.bydmate.app.util.readSystemProperty
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates live Day/Night theme resolution across the main UI and all system ComposeView overlays.
 *
 * Companion flows expose process-wide state so non-Hilt overlay singletons and diagnostics can
 * observe the active theme without dependency injection.
 */
@Singleton
class ThemeModeController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val localePreferences: LocalePreferences,
    private val helperClient: HelperClient,
) : SharedPreferences.OnSharedPreferenceChangeListener {
    val isDark: StateFlow<Boolean> get() = Companion.isDark
    val mode: StateFlow<ThemeMode> get() = Companion.mode
    val decision: StateFlow<DayNightDecision> get() = Companion.decision

    private val started = AtomicBoolean(false)
    private val fidPoller = AutoserviceFidPoller(helperClient)
    private var uiModeRefresher = CoalescedAutoRefresher()
    private var modeSwitchRefresher = CoalescedAutoRefresher()
    private val stateLock = Any()

    private val hysteresis = DayNightHysteresis(delayMs = DayNightHysteresis.DEFAULT_DELAY_MS)
    private val carSettingsUri: Uri by lazy { Uri.parse(CAR_SETTINGS_URI) }

    private var controllerScope: CoroutineScope? = null
    private var lifecycleJob: Job? = null
    private var hysteresisJob: Job? = null
    private var contentObservers: List<ContentObserver> = emptyList()

    private var currentMode: ThemeMode = ThemeMode.AUTO
    private var currentSignals: DayNightSignals = DayNightSignals()
    private var currentDecision: DayNightDecision = DayNightDecision(true, DayNightSource.SAFE_DARK_FALLBACK)
    private var rawUiMode: Int = 0
    private var initialCommitted: Boolean = false
    private var lastLoggedKey: String? = null
    private val carSettingsReadSeq = AtomicLong(0L)
    private var lastAppliedCarSettingsSeq: Long = 0L
    private var carSettingsLoaded: Boolean = false

    init {
        val initialMode = runCatching { localePreferences.getThemeMode() }.getOrDefault(ThemeMode.AUTO)
        val initialDecision = when (initialMode) {
            ThemeMode.DARK -> DayNightDecision(isDark = true, source = DayNightSource.MANUAL_DARK)
            ThemeMode.LIGHT -> DayNightDecision(isDark = false, source = DayNightSource.MANUAL_LIGHT)
            ThemeMode.AUTO -> DayNightDecision(isDark = true, source = DayNightSource.SAFE_DARK_FALLBACK)
        }
        currentMode = initialMode
        currentDecision = initialDecision
        _mode.value = initialMode
        _isDark.value = initialDecision.isDark
        _decision.value = initialDecision
    }

    fun start(scope: CoroutineScope) {
        val childJob = SupervisorJob(scope.coroutineContext[Job])
        val ownScope = CoroutineScope(scope.coroutineContext + childJob)

        val initialMode = localePreferences.getThemeMode()
        val uiMode = context.resources.configuration.uiMode
        val platformized = readSystemProperty(UI_PLATFORMIZED_PROP) == "1"
        val latestData = TrackingService.lastData.value

        val logText: String? = synchronized(stateLock) {
            if (!started.compareAndSet(false, true)) {
                childJob.cancel()
                return
            }
            controllerScope = ownScope
            lifecycleJob = childJob
            uiModeRefresher = CoalescedAutoRefresher()
            modeSwitchRefresher = CoalescedAutoRefresher()
            carSettingsReadSeq.set(0L)
            lastAppliedCarSettingsSeq = 0L
            carSettingsLoaded = false
            currentMode = initialMode
            rawUiMode = uiMode
            initialCommitted = false
            currentSignals = DayNightSignals(
                lightSide = latestData?.lightSide,
                lightLow = latestData?.lightLow,
                androidNightMode = parseAndroidNightMode(uiMode),
                isUiPlatformized = platformized,
            )
            _mode.value = initialMode
            if (initialMode != ThemeMode.AUTO) {
                reevaluateLocked(immediate = true)
            } else {
                val resolved = DayNightResolver.resolve(currentMode, currentSignals)
                _isDark.value = hysteresis.isDark
                _decision.value = currentDecision
                lastSnapshot = DiagnosticsSnapshot(
                    mode = currentMode,
                    isDark = hysteresis.isDark,
                    decision = resolved,
                    signals = currentSignals,
                    uiModeText = formatUiMode(rawUiMode),
                )
                null
            }
        }
        logText?.let { Log.i(TAG, it) }

        val prefs = context.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(this)

        registerSignalObservers(ownScope, childJob)

        ownScope.launch(Dispatchers.IO) {
            if (initialMode == ThemeMode.AUTO) {
                refreshAutoSignals(ownerJob = childJob, forceFid = true, immediate = true)
            } else {
                // Warm up carsettings in manual mode so a later DARK/LIGHT -> AUTO switch does not flicker.
                refreshAutoSignals(ownerJob = childJob, forceFid = false, immediate = false, warmupOnly = true)
            }
        }

        childJob.invokeOnCompletion { stopIfOwner(expectedOwner = childJob) }
    }

    /** Stops listeners, observers, and child coroutines registered by [start]. */
    fun stop() {
        stopIfOwner(expectedOwner = null)
    }

    private fun stopIfOwner(expectedOwner: Job?) {
        val (observersToUnregister, jobToCancel) = synchronized(stateLock) {
            if (!started.get()) return
            if (expectedOwner != null && lifecycleJob !== expectedOwner) return
            started.set(false)
            hysteresisJob?.cancel()
            hysteresisJob = null
            val job = lifecycleJob
            lifecycleJob = null
            controllerScope = null
            val observers = contentObservers
            contentObservers = emptyList()
            observers to job
        }
        jobToCancel?.cancel()
        runCatching {
            context.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(this)
        }
        val resolver = context.contentResolver
        observersToUnregister.forEach { observer ->
            runCatching { resolver.unregisterContentObserver(observer) }
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (!started.get()) return
        if (key == LocalePreferences.KEY_THEME_MODE || key == null) {
            val updated = sharedPreferences?.let(LocalePreferences::readThemeMode)
                ?: localePreferences.getThemeMode()
            applyMode(updated, onlyIfStarted = true)
        }
    }

    /** Persists [mode] and re-evaluates the active theme immediately without hysteresis. */
    fun setMode(mode: ThemeMode) {
        localePreferences.setThemeMode(mode)
        applyMode(mode, onlyIfStarted = false)
    }

    fun onAndroidUiModeChanged(uiMode: Int) {
        var logText: String? = null
        val refreshTarget: Triple<CoroutineScope, Job, CoalescedAutoRefresher>? = synchronized(stateLock) {
            rawUiMode = uiMode
            currentSignals = currentSignals.copy(androidNightMode = parseAndroidNightMode(uiMode))
            if (!initialCommitted) {
                val resolved = DayNightResolver.resolve(currentMode, currentSignals)
                lastSnapshot = DiagnosticsSnapshot(
                    mode = currentMode,
                    isDark = hysteresis.isDark,
                    decision = resolved,
                    signals = currentSignals,
                    uiModeText = formatUiMode(rawUiMode),
                )
            } else {
                logText = reevaluateLocked(immediate = false)
            }
            val scope = controllerScope
            val owner = lifecycleJob
            if (currentMode == ThemeMode.AUTO && scope != null && owner != null) {
                Triple(scope, owner, uiModeRefresher)
            } else {
                null
            }
        }
        logText?.let { Log.i(TAG, it) }
        refreshTarget?.let { (scope, owner, refresher) ->
            refresher.trigger(
                scope = scope,
                shouldRun = { synchronized(stateLock) { lifecycleJob === owner && currentMode == ThemeMode.AUTO } },
            ) {
                refreshAutoSignals(ownerJob = owner, forceFid = true, immediate = false)
            }
        }
    }

    private fun applyMode(mode: ThemeMode, onlyIfStarted: Boolean = false) {
        var refreshTarget: Triple<CoroutineScope, Job, CoalescedAutoRefresher>? = null
        val logText = synchronized(stateLock) {
            if (onlyIfStarted && !started.get()) return@synchronized null
            if (started.get() && initialCommitted && currentMode == mode) return@synchronized null
            currentMode = mode
            _mode.value = mode
            val scope = controllerScope
            val owner = lifecycleJob
            if (mode == ThemeMode.AUTO && scope != null && owner != null) {
                refreshTarget = Triple(scope, owner, modeSwitchRefresher)
                // Keep the current theme until the first carsettings read completes to avoid cold-start flicker.
                if (!carSettingsLoaded) return@synchronized null
            }
            // No hysteresis on manual switches or when returning to AUTO from manual.
            reevaluateLocked(immediate = true)
        }
        logText?.let { Log.i(TAG, it) }
        refreshTarget?.let { (scope, owner, refresher) ->
            refresher.trigger(
                scope = scope,
                shouldRun = { synchronized(stateLock) { lifecycleJob === owner && currentMode == ThemeMode.AUTO } },
            ) {
                refreshAutoSignals(ownerJob = owner, forceFid = false, immediate = true)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // firmwares without carsettings throw on register
    private fun registerSignalObservers(scope: CoroutineScope, ownerJob: Job) {
        val resolver = context.contentResolver
        val watchedKeys = listOf(KEY_SYS_SCREEN_MODE, KEY_SYS_DAY_OR_NIGHT)
        val registered = watchedKeys.mapNotNull { key ->
            val observer = object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    if (synchronized(stateLock) { lifecycleJob !== ownerJob }) return
                    scope.launch(Dispatchers.IO) {
                        refreshAutoSignals(ownerJob = ownerJob, forceFid = false, immediate = false)
                    }
                }
            }
            try {
                resolver.registerContentObserver(Uri.withAppendedPath(carSettingsUri, key), false, observer)
                observer
            } catch (e: Exception) {
                Log.d(TAG, "carsettings observer unavailable for $key: ${e.javaClass.simpleName}")
                null
            }
        }
        val active = synchronized(stateLock) {
            if (lifecycleJob === ownerJob) {
                contentObservers = registered
                true
            } else {
                false
            }
        }
        if (!active) {
            registered.forEach { observer ->
                runCatching { resolver.unregisterContentObserver(observer) }
            }
            return
        }
        scope.launch {
            TrackingService.lastData.collect { data ->
                val logText = synchronized(stateLock) {
                    if (lifecycleJob !== ownerJob) return@synchronized null
                    currentSignals = currentSignals.copy(
                        lightSide = data?.lightSide,
                        lightLow = data?.lightLow,
                    )
                    if (initialCommitted) reevaluateLocked(immediate = false) else null
                }
                logText?.let { Log.i(TAG, it) }
                if (needsAutoserviceFid) {
                    scope.launch(Dispatchers.IO) {
                        val poll = fidPoller.poll(force = false)
                        if (poll is AutoserviceFidPoller.PollResult.Value) {
                            synchronized(stateLock) {
                                if (lifecycleJob !== ownerJob) return@synchronized null
                                val changed = currentSignals.autoserviceDayNight != poll.decoded
                                currentSignals = currentSignals.copy(autoserviceDayNight = poll.decoded)
                                if (changed) reevaluateLocked(immediate = false) else null
                            }?.let { Log.i(TAG, it) }
                        }
                    }
                }
            }
        }
    }

    private suspend fun refreshAutoSignals(
        ownerJob: Job,
        forceFid: Boolean,
        immediate: Boolean,
        warmupOnly: Boolean = false,
    ) {
        if (synchronized(stateLock) { lifecycleJob !== ownerJob }) return
        val readSeq = carSettingsReadSeq.incrementAndGet()
        val (screenMode, dayOrNight) = withContext(Dispatchers.IO) {
            readCarSettings(context, carSettingsUri)
        }
        val shouldPollFid = synchronized(stateLock) {
            if (lifecycleJob !== ownerJob || readSeq < lastAppliedCarSettingsSeq) return
            lastAppliedCarSettingsSeq = readSeq
            carSettingsLoaded = true
            currentSignals = currentSignals.copy(
                carScreenMode = screenMode,
                carDayOrNight = dayOrNight,
            )
            if (warmupOnly && currentMode != ThemeMode.AUTO) {
                lastSnapshot = DiagnosticsSnapshot(
                    mode = currentMode,
                    isDark = hysteresis.isDark,
                    decision = currentDecision,
                    signals = currentSignals,
                    uiModeText = formatUiMode(rawUiMode),
                )
                return
            }
            currentMode == ThemeMode.AUTO && isCarSettingsUnresolved(currentSignals)
        }
        val poll = if (shouldPollFid) fidPoller.poll(force = forceFid) else null
        val logText = synchronized(stateLock) {
            if (lifecycleJob !== ownerJob) return
            if (poll is AutoserviceFidPoller.PollResult.Value) {
                currentSignals = currentSignals.copy(autoserviceDayNight = poll.decoded)
            }
            reevaluateLocked(immediate = immediate || warmupOnly)
        }
        logText?.let { Log.i(TAG, it) }
    }

    private val needsAutoserviceFid: Boolean
        get() = synchronized(stateLock) {
            currentMode == ThemeMode.AUTO && isCarSettingsUnresolved(currentSignals)
        }

    private fun reevaluateLocked(immediate: Boolean, minNowMs: Long = 0L): String? {
        val nowMs = maxOf(SystemClock.elapsedRealtime(), minNowMs)
        val resolved = DayNightResolver.resolve(currentMode, currentSignals)
        val step = hysteresis.evaluate(desiredDark = resolved.isDark, immediate = immediate, nowMs = nowMs)
        initialCommitted = true

        when (step) {
            is DayNightHysteresis.Step.Pending -> {
                val delayMs = step.remainingMs.coerceAtLeast(1L)
                val targetAtMs = nowMs + step.remainingMs
                hysteresisJob?.cancel()
                hysteresisJob = controllerScope?.launch {
                    delay(delayMs)
                    if (started.get()) {
                        synchronized(stateLock) {
                            reevaluateLocked(immediate = false, minNowMs = targetAtMs)
                        }?.let { Log.i(TAG, it) }
                    }
                }
            }
            is DayNightHysteresis.Step.Switched,
            is DayNightHysteresis.Step.Stable -> {
                hysteresisJob?.cancel()
                hysteresisJob = null
                currentDecision = resolved
            }
        }

        val snapshot = DiagnosticsSnapshot(
            mode = currentMode,
            isDark = hysteresis.isDark,
            decision = currentDecision,
            signals = currentSignals,
            uiModeText = formatUiMode(rawUiMode),
        )
        lastSnapshot = snapshot
        _isDark.value = snapshot.isDark
        _decision.value = snapshot.decision

        val key = "${snapshot.mode.key}|${snapshot.isDark}|${snapshot.decision.source.name}"
        return if (key != lastLoggedKey) {
            lastLoggedKey = key
            val activeObservers = contentObservers.count { !it.deliverSelfNotifications() }
            "${formatDiagnostics(snapshot)} observers=$activeObservers"
        } else {
            null
        }
    }

    private data class DiagnosticsSnapshot(
        val mode: ThemeMode = ThemeMode.AUTO,
        val isDark: Boolean = true,
        val decision: DayNightDecision = DayNightDecision(true, DayNightSource.SAFE_DARK_FALLBACK),
        val signals: DayNightSignals = DayNightSignals(),
        val uiModeText: String = "0x0",
    )

    companion object {
        private const val TAG = "ThemeMode"
        private const val UI_PLATFORMIZED_PROP = "ro.build.ui_platformized"
        private const val CAR_SETTINGS_URI = "content://carsettings/global"
        private const val COL_KEY = "key"
        private const val COL_NAME = "name"
        private const val COL_VALUE = "value"
        private const val KEY_SYS_SCREEN_MODE = "sys_screen_mode"
        private const val KEY_SYS_DAY_OR_NIGHT = "sys_day_or_night"

        private val _isDark = MutableStateFlow(true)
        val isDark: StateFlow<Boolean> = _isDark.asStateFlow()

        private val _mode = MutableStateFlow(ThemeMode.AUTO)
        val mode: StateFlow<ThemeMode> = _mode.asStateFlow()

        private val _decision = MutableStateFlow(
            DayNightDecision(isDark = true, source = DayNightSource.SAFE_DARK_FALLBACK)
        )
        val decision: StateFlow<DayNightDecision> = _decision.asStateFlow()

        @Volatile
        private var lastSnapshot = DiagnosticsSnapshot()

        fun diagnosticsLine(): String = formatDiagnostics(lastSnapshot)

        internal fun parseAndroidNightMode(uiMode: Int): Boolean? =
            when (uiMode and Configuration.UI_MODE_NIGHT_MASK) {
                Configuration.UI_MODE_NIGHT_YES -> true
                Configuration.UI_MODE_NIGHT_NO -> false
                else -> null
            }

        internal fun parseCarDayOrNight(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }

        private fun readCarSettings(context: Context, uri: Uri): Pair<Int?, Boolean?> {
            val primary = runCatching {
                queryCarSettingsColumn(context, uri, COL_KEY)
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                null to null
            }
            if (primary.first != null || primary.second != null) return primary
            return runCatching {
                queryCarSettingsColumn(context, uri, COL_NAME)
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                null to null
            }
        }

        private fun queryCarSettingsColumn(
            context: Context,
            uri: Uri,
            keyColumn: String,
        ): Pair<Int?, Boolean?> {
            var screenMode: Int? = null
            var dayOrNight: Boolean? = null
            context.contentResolver.query(
                uri,
                arrayOf(keyColumn, COL_VALUE),
                "$keyColumn IN (?,?)",
                arrayOf(KEY_SYS_SCREEN_MODE, KEY_SYS_DAY_OR_NIGHT),
                null,
            )?.use { cursor ->
                val keyIdx = cursor.getColumnIndex(keyColumn).takeIf { it >= 0 }
                    ?: cursor.getColumnIndex(COL_NAME)
                val valueIdx = cursor.getColumnIndex(COL_VALUE)
                while (cursor.moveToNext()) {
                    val key = if (keyIdx >= 0) cursor.getString(keyIdx) else null
                    val value = if (valueIdx >= 0) cursor.getString(valueIdx) else null
                    when (key) {
                        KEY_SYS_SCREEN_MODE -> screenMode = value?.trim()?.toIntOrNull()
                        KEY_SYS_DAY_OR_NIGHT -> dayOrNight = parseCarDayOrNight(value)
                    }
                }
            }
            return screenMode to dayOrNight
        }

        private fun isCarSettingsUnresolved(signals: DayNightSignals): Boolean =
            signals.carScreenMode == null || (signals.carScreenMode == 0 && signals.carDayOrNight == null)

        private fun formatUiMode(uiMode: Int): String = "0x${uiMode.toString(16)}"

        private fun formatDiagnostics(s: DiagnosticsSnapshot): String {
            val sig = s.signals
            return "theme: mode=${s.mode.key} isDark=${s.isDark} source=${s.decision.source.name} " +
                "uiMode=${s.uiModeText} ui_platformized=${sig.isUiPlatformized} " +
                "car_screen_mode=${sig.carScreenMode ?: "-"} " +
                "car_day_or_night=${sig.carDayOrNight ?: "-"} " +
                "light_day_night_fid=${sig.autoserviceDayNight ?: "-"} " +
                "lightSide=${sig.lightSide ?: "-"} lightLow=${sig.lightLow ?: "-"}"
        }
    }
}

private class AutoserviceFidPoller(
    private val helperClient: HelperClient,
) {
    sealed interface PollResult {
        data object Skipped : PollResult
        data class Value(val decoded: Int?) : PollResult
    }

    private val lock = Any()
    private val inFlight = AtomicBoolean(false)
    private var lastPollMs: Long = Long.MIN_VALUE

    @Suppress("TooGenericExceptionCaught") // daemon/binder errors fall back cleanly to null
    suspend fun poll(force: Boolean): PollResult {
        val nowMs = SystemClock.elapsedRealtime()
        val due = synchronized(lock) {
            val elapsed = nowMs - lastPollMs
            if (!force && lastPollMs != Long.MIN_VALUE && elapsed in 0 until FID_POLL_INTERVAL_MS) {
                false
            } else {
                lastPollMs = nowMs
                true
            }
        }
        if (!due || !inFlight.compareAndSet(false, true)) return PollResult.Skipped
        return try {
            val decoded = withContext(Dispatchers.IO) {
                try {
                    val addr = FidAddresses.of(LIGHT_DAY_NIGHT_FIELD)
                    val batch = helperClient.readBatch(listOf(BatchReadItem(TX_GET_INT, addr.device, addr.fid)))
                    val raw = batch?.firstOrNull()?.takeIf { it.first == 0 }?.second
                    raw?.let(SentinelDecoder::decodeInt)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            PollResult.Value(decoded)
        } finally {
            inFlight.set(false)
        }
    }

    private companion object {
        const val LIGHT_DAY_NIGHT_FIELD = "lightDayNightMode"
        const val TX_GET_INT = 5
        const val FID_POLL_INTERVAL_MS = 5_000L
    }
}

private class CoalescedAutoRefresher {
    private val inFlight = AtomicBoolean(false)
    private val pending = AtomicBoolean(false)

    fun trigger(scope: CoroutineScope, shouldRun: () -> Boolean, action: suspend () -> Unit) {
        pending.set(true)
        if (!inFlight.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            var ownsFlight = true
            try {
                while (ownsFlight) {
                    while (pending.getAndSet(false) && shouldRun()) {
                        action()
                    }
                    ownsFlight = false
                    inFlight.set(false)
                    ownsFlight = pending.get() && shouldRun() && inFlight.compareAndSet(false, true)
                }
            } finally {
                if (ownsFlight) inFlight.set(false)
            }
        }
    }
}
