package com.bydmate.app.data.automation

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Calendar
import kotlin.math.abs
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.RuleLogEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.R
import com.bydmate.app.util.AppStrings
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.telegram.withReportRuleName
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.service.AutostartTrace
import com.bydmate.app.service.TrackingService
import com.bydmate.app.ui.overlay.OverlayNotificationManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@Suppress("LargeClass") // rule evaluation loop, manual triggers and confirmation flow
class AutomationEngine @Inject @Suppress("LongParameterList") constructor( // Hilt-injected dependencies
    private val ruleDao: RuleDao,
    private val ruleLogDao: RuleLogDao,
    private val actionDispatcher: ActionDispatcher,
    private val placeRepository: PlaceRepository,
    private val networkAvailableMonitor: NetworkAvailableMonitor,
    @ApplicationContext private val context: Context,
    private val appStrings: AppStrings,
    private val powerOffWiper: PowerOffWiperRule = PowerOffWiperRule(),
) {
    companion object {
        private const val TAG = "AutomationEngine"
        private const val CONFIRM_CHANNEL_ID = "bydmate_automation_confirm"
        private const val CONFIRM_TIMEOUT_MS = 30_000L
        private const val NOTIF_BASE_ID = 5000
        // Trace `src=` of the edges that do not come from a manual trigger kind.
        private const val SRC_POLL = "poll"
        private const val SRC_VOICE = "voice"

        const val ACTION_CONFIRM = "com.bydmate.app.AUTOMATION_CONFIRM"
        const val ACTION_CANCEL = "com.bydmate.app.AUTOMATION_CANCEL"
        const val EXTRA_NOTIF_ID = "notif_id"

        // How long after it fires the service_start trigger stays true, giving
        // cold-start params a few polls to warm up (#51).
        const val SERVICE_START_WINDOW_MS = 30_000L

        // Legacy service_start session keys of 3.17.x-3.18.0 (#177): no longer read or written,
        // the stale values stay in prefs and are kept out of backups.
        internal const val PREFS_NAME = "automation"
        internal const val KEY_SERVICE_START_BOOT_ID = "service_start_boot_id"
        internal const val KEY_SERVICE_START_LAST_SEEN_ELAPSED = "service_start_last_seen_elapsed"
        internal const val KEY_SERVICE_START_LAST_SEEN_UPTIME = "service_start_last_seen_uptime"
        internal const val KEY_SERVICE_START_CAR_OFF = "service_start_car_off"

        // Android 10 a11y recovery force-stops our own process after service_start fired, and
        // RECOVER_START brings a new one back (11-44 s on Atto 3 logs). The dying process stores
        // its elapsedRealtime here; the next process skips service_start once if it starts within
        // SELF_RESTART_MAX_GAP_MS of it. 120 s is about 3x the slowest restart seen; the restarted
        // process consumes the mark, so a later car start never sees it.
        internal const val KEY_SERVICE_START_SELF_RESTART_ELAPSED = "service_start_self_restart_elapsed"
        const val SELF_RESTART_MAX_GAP_MS = 120_000L
        // The mark holds elapsed and wall time; a reboot makes their gaps disagree, so a real
        // start after a reboot is never taken for our restart.
        private const val SELF_RESTART_CLOCK_TOLERANCE_MS = 5_000L

        // Steering-wheel key trigger: manual only, like button_press. Fires from
        // the a11y key filter through onSteeringKey(), never from the poll.
        const val TRIGGER_KIND_STEERING_KEY = "steering_key"
        const val TRIGGER_PARAM_STEERING_KEY = "steering_key"
        const val TRIGGER_KIND_BT_CONNECTED = "bt_connected"
        const val TRIGGER_KIND_BT_DISCONNECTED = "bt_disconnected"
        const val TRIGGER_KIND_INTERNET_CONNECTED = "internet_connected"
        const val TRIGGER_PARAM_BT_DEVICE = "BtDevice"

        /** An enabled rule with a steering_key trigger needs the a11y key filter bound (#262). */
        fun hasEnabledSteeringKeyRule(rules: List<RuleEntity>): Boolean = rules.any { rule ->
            rule.enabled && TriggerDef.listFromJson(rule.triggers).any { it.kind == TRIGGER_KIND_STEERING_KEY }
        }

        /**
         * Creates the confirmation channel, or renames it: the same id updates the name and the
         * description to [strings], a context in the app language.
         */
        fun createConfirmChannel(context: Context, strings: Context) {
            val channel = NotificationChannel(
                CONFIRM_CHANNEL_ID,
                strings.getString(R.string.notif_channel_auto_confirm_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = strings.getString(R.string.notif_channel_auto_confirm_desc)
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingConfirmations = ConcurrentHashMap<Int, PendingAction>()
    // Edge triggering: only fire when condition transitions from false→true.
    // triggersHash detects rule edits, so a saved edit reseeds instead of
    // comparing the new condition against state of the OLD one — which fired
    // rules right at save time (issue #51).
    private val edgeTracker = TriggerEdgeTracker()
    // How long each «держится N с» condition has been true (#551).
    private val holdTracker = TriggerHoldTracker()

    // What the place conditions of each rule answered at the last GPS point (#418).
    private val placeMemory = PlaceMemory(context)
    // Once-per-trip gate: ruleId -> tripStartedAt captured when rule last fired
    private val lastFiredTripByRule = ConcurrentHashMap<Long, Long>()
    // Per-rule consumption marker for the network_available trigger. Tracks the
    // most recent NetworkAvailableMonitor.lastAvailableAt that this rule has
    // already responded to, so a single VALIDATED edge fires the rule at most
    // once even if the rule's other AND-conditions delay the actual fire.
    private val lastSeenNetworkAvailableAt = ConcurrentHashMap<Long, Long>()
    // One-shot rules waiting for a constraint's sensor.
    private val oneShotSensorWait = ConcurrentHashMap<Long, OneShotWait>()
    // service_start rules waiting for a constraint's sensor until the window runs out.
    private val serviceStartSensorWait = ConcurrentHashMap<Long, WaitedConstraint>()
    // Service-start trigger (#177): a new process is a car start. At car off the firmware
    // force-stops every app and the process comes back through WorkManager, sometimes while the
    // screen is still dark. So the trigger fires on the first evaluate() of this process with the
    // screen on, then stays true for SERVICE_START_WINDOW_MS while the screen is on, and each
    // rule fires on it once per process. The window keeps "запуск BYDMate AND темп > 22" from
    // missing the trip when ExtTemp is still null on tick one (issue #51). Memory only: a new
    // process starts over.
    @Volatile private var serviceStartFiredAt: Long? = null
    @Volatile private var serviceStartWaitLogged = false
    // Whether this process is our own a11y recovery restart; read once, on the first evaluate.
    @Volatile private var selfRestartVerdict: Boolean? = null
    private val serviceStartConsumed: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    // evaluate() has two callers (the poll tick and every push event), and its per-rule gates are
    // read-then-write across several steps: cooldown, once-per-trip, service_start consumption,
    // updateLastTriggered. Two overlapping calls could pass the same rule and dispatch its actions
    // twice, so callers run it under this lock. Actions are dispatched inside the engine's own
    // scope, so the lock is held for the rule scan only.
    val evaluateMutex = Mutex()
    // Test seam: monotonic clock of the service_start window.
    internal var elapsedMs: () -> Long = { SystemClock.elapsedRealtime() }
    // Test seam: whether the head unit screen is on. Without a PowerManager the screen is taken
    // as on, so service_start fires on the first evaluate().
    internal var interactiveProvider: () -> Boolean = {
        runCatching {
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        }.getOrElse {
            if (!powerManagerWarned) {
                powerManagerWarned = true
                Log.w(TAG, "service_start: PowerManager unavailable, assuming screen on")
            }
            true
        }
    }
    @Volatile private var powerManagerWarned = false
    // Test seam: whether DiLink 5.0 still holds its quickboot-off marker (Sentry wake).
    internal var quickBootOffProvider: () -> Boolean = { AutostartTrace.isQuickBootOffNow() }
    // Test seam: wall clock of evaluate().
    internal var nowMs: () -> Long = { System.currentTimeMillis() }
    // Test seam: how often «Ждать условие» looks at its condition.
    internal var waitPollMs: Long = 500L
    // Test seam: the freshest poll, read before every step so a speed gate after a pause sees
    // the car as it is then, not as it was when the rule fired.
    internal var liveData: () -> DiParsData? = { TrackingService.lastData.value }
    // Test seam: the range the Dashboard shows, for the RangeKm condition.
    internal var rangeKm: () -> Double? = { TrackingService.lastRangeKm.value }
    // Connected Bluetooth device addresses (wired by TrackingService; overridden in tests, #486).
    internal var connectedBtAddresses: () -> Set<String> = { emptySet() }
        set(value) {
            field = value
            customBtProvider = true
        }
    private var customBtProvider = false
    // The same for constraints, but null while it is not known what is connected: a «not connected»
    // constraint must not pass then.
    internal var connectedBtAddressesOrNull: () -> Set<String>? = {
        if (customBtProvider) connectedBtAddresses() else null
    }
    // «Why was the rule skipped» lines: one per rule and reason per minute.
    private val skipLog = com.bydmate.app.data.autoservice.LogThrottle()
    private val journal = RuleJournal(ruleLogDao, appStrings, skipLog) { nowMs() }
    // The DriveMode condition value; trusts the target fid once it agreed with dev 1006.
    private val driveModeCondition = DriveModeCondition { Log.i(TAG, it) }

    /** Resolves DriveMode using the engine's trusted target fid state for editor live badges. */
    fun driveModeValue(legacy: Int?, target: Int?): Int? = driveModeCondition.value(legacy, target)
    // Rules already logged as «true at the first check» in this process.
    private val firstCheckLogged: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    // Runs in progress (a run can wait hours in a pause). An automatic fire is skipped while its
    // rule still runs; manual starts are never gated but are counted.
    private val runs = RuleRuns()
    // Keycodes bound to a steering_key trigger of an ENABLED rule. Kept as a
    // live cache so the a11y key filter can answer "is this key mine?" on the
    // key event itself — a DB read there would run on the input path.
    private val _steeringKeyCodes = MutableStateFlow<Set<Int>>(emptySet())
    val steeringKeyCodes: StateFlow<Set<Int>> = _steeringKeyCodes
    // Subset of steeringKeyCodes that have at least one enabled rule with press = "double" (#451).
    private val _steeringKeyDoubleCodes = MutableStateFlow<Set<Int>>(emptySet())
    val steeringKeyDoubleCodes: StateFlow<Set<Int>> = _steeringKeyDoubleCodes

    /**
     * The constraint a service_start rule waits for; null when none can be named. [settleAtWindowEnd]:
     * only a link that is down kept it from firing, so it gets one more check when the window runs out.
     */
    private data class WaitedConstraint(val constraint: TriggerDef?, val settleAtWindowEnd: Boolean = false)

    /** A one-shot rule waiting since [startedElapsed]; [momentValue] tells whether its time was edited since. */
    private data class OneShotWait(val startedElapsed: Long, val momentValue: String, val constraint: TriggerDef?)

    private data class PendingAction(
        val rule: RuleEntity,
        val actions: List<ActionDef>,
        val snapshot: String,
        val createdAt: Long,
        // Trace id of the edge that asked, the cause of what the confirmed run traces.
        val cause: Long,
        // Read before the rule was fired: a cancelAllRuns() since then voids the question.
        val generation: Long,
    )

    init {
        createConfirmChannel()
        registerConfirmReceiver()
        observeSteeringKeyCodes()
    }

    // Rule edits reach the engine only through the DAO flow (the poll re-reads
    // getEnabled() every tick), so the same flow keeps the keycode cache fresh.
    private fun observeSteeringKeyCodes() {
        scope.launch {
            ruleDao.getAll().collect { rules ->
                val enabledTriggers = rules
                    .filter { it.enabled }
                    .flatMap { TriggerDef.listFromJson(it.triggers) }
                    .filter { it.kind == TRIGGER_KIND_STEERING_KEY }
                // 0 = "not assigned yet" (a trigger just added from the menu); it must never
                // claim a key, so the filter never sees it.
                val allCodes = HashSet<Int>()
                val doubleCodes = HashSet<Int>()
                for (trigger in enabledTriggers) {
                    val code = trigger.value.toIntOrNull()?.takeIf { it > 0 } ?: continue
                    allCodes.add(code)
                    if (trigger.press == TriggerDef.PRESS_DOUBLE) doubleCodes.add(code)
                }
                _steeringKeyDoubleCodes.value = doubleCodes
                _steeringKeyCodes.value = allCodes
            }
        }
    }

    // Read from the DB, not steeringKeyCodes: that cache is filled asynchronously after start.
    suspend fun steeringKeyRuleEnabled(): Boolean = hasEnabledSteeringKeyRule(ruleDao.getEnabled())

    // One line for the diagnostics dump (#177).
    fun serviceStartDumpLine(): String {
        val quickBootOff = if (quickBootOffProvider()) " quickboot_off=true" else ""
        return "service_start: interactive=${interactiveProvider()} fired=${serviceStartFiredAt != null}$quickBootOff"
    }

    /**
     * Whether service_start is true on this evaluate(): fires on the first one with the screen on
     * and quickboot-off clear, then stays true for [SERVICE_START_WINDOW_MS] while both hold.
     * Runs under [evaluateMutex].
     */
    private fun serviceStartWindowOpen(): Boolean {
        // Judged on the first evaluate of the process, whatever the screen: a recovery process
        // can come up dark and see the screen only after the mark has aged.
        val bySelf = selfRestartVerdict ?: restartedBySelf().also { selfRestartVerdict = it }
        val lit = interactiveProvider()
        val quickBootOff = quickBootOffProvider()
        val firedAt = serviceStartFiredAt
        if (firedAt != null) return lit && !quickBootOff && elapsedMs() - firedAt <= SERVICE_START_WINDOW_MS
        if (!lit || quickBootOff) {
            if (!serviceStartWaitLogged) {
                serviceStartWaitLogged = true
                val msg = if (quickBootOff) {
                    "service_start: quickboot off at start, waiting"
                } else {
                    "service_start: screen off at start, waiting for screen on"
                }
                Log.i(TAG, msg)
            }
            return false
        }
        if (bySelf) {
            // Fired and expired: the start already fired in the process our recovery killed.
            serviceStartFiredAt = elapsedMs() - SERVICE_START_WINDOW_MS - 1
            return false
        }
        serviceStartFiredAt = elapsedMs()
        Log.i(TAG, "service_start: fired (new process, screen on)")
        return true
    }

    /** Judged by time alone: the screen going dark also closes the window, but it opens again with the screen. */
    private fun serviceStartWindowExpired(): Boolean =
        serviceStartFiredAt?.let { elapsedMs() - it > SERVICE_START_WINDOW_MS } == true

    /** Reads and clears the self-restart mark; true when this process is our a11y recovery restart. */
    private fun restartedBySelf(): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SERVICE_START_SELF_RESTART_ELAPSED, null) ?: return false
        prefs.edit().remove(KEY_SERVICE_START_SELF_RESTART_ELAPSED).apply()
        val parts = raw.split(',').mapNotNull { it.toLongOrNull() }
        if (parts.size != 2) {
            Log.i(TAG, "service_start: self-restart mark ignored, unreadable: $raw")
            return false
        }
        val gap = elapsedMs() - parts[0]
        val wallGap = nowMs() - parts[1]
        // After a reboot elapsed restarts and wall time does not, so the two gaps disagree.
        val agree = abs(gap - wallGap) <= SELF_RESTART_CLOCK_TOLERANCE_MS
        if (gap !in 0..SELF_RESTART_MAX_GAP_MS || wallGap !in 0..SELF_RESTART_MAX_GAP_MS || !agree) {
            Log.i(TAG, "service_start: self-restart mark ignored, gap=${gap}ms wallGap=${wallGap}ms")
            return false
        }
        Log.i(TAG, "service_start: suppressed, our own a11y recovery restart ${gap}ms ago")
        return true
    }

    /**
     * Called right before the a11y recovery force-stops this process: if service_start already
     * fired here, the restarted process must not fire it again. Written synchronously, the process
     * is about to die.
     */
    fun markSelfRestart() {
        if (serviceStartFiredAt == null) return
        val now = elapsedMs()
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_SERVICE_START_SELF_RESTART_ELAPSED, "$now,${nowMs()}").commit()
        Log.i(TAG, "service_start: self-restart mark written at elapsed=$now saved=$saved")
    }

    /** The recovery call returned, so this process survived: the next one is a real start. */
    fun clearSelfRestartMark() {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove(KEY_SERVICE_START_SELF_RESTART_ELAPSED).commit()
    }

    // Parsed TriggerDef cache keyed by raw triggers JSON (bounded, guarded by evaluateMutex).
    private val parsedTriggersCache = HashMap<String, List<TriggerDef>>()
    // Reference-keyed placesById cache: avoids re-allocating the map when PlaceRepository returns
    // the same cached snapshot list on consecutive ticks.
    private var lastPlacesSnapshot: List<com.bydmate.app.data.local.entity.PlaceEntity>? = null
    private var lastPlacesById: Map<Long, com.bydmate.app.data.local.entity.PlaceEntity> = emptyMap()

    // Called every 3s from TrackingService poll loop.
    // tripStartedAt is passed explicitly (not read from TrackingService.tripStartedAt)
    // because the latter mirrors TripTracker via an async collect, which lags by a
    // poll tick — would make the once-per-trip gate unreliable at trip boundaries.
    suspend fun evaluate(data: DiParsData, tripStartedAt: Long?) {
        val gen = runs.currentGeneration()
        cleanupExpired()

        val location = TrackingService.lastLocation.value
        val placesSnapshot = placeRepository.getAllSnapshot()
        val placesById = if (placesSnapshot === lastPlacesSnapshot) {
            lastPlacesById
        } else {
            placesSnapshot.associateBy { it.id }.also {
                lastPlacesSnapshot = placesSnapshot
                lastPlacesById = it
            }
        }

        val rules = ruleDao.getEnabled()
        val now = nowMs()

        val serviceStartWindow = serviceStartWindowOpen()
        val serviceStartExpired = !serviceStartWindow && serviceStartWindowExpired()

        // Prune per-rule state for rules that have been deleted (or disabled
        // and removed from the active set). Without this, `edgeTracker`,
        // `lastFiredTripByRule` and `lastSeenNetworkAvailableAt` would grow
        // monotonically over the app lifetime as the user creates and removes
        // rules. O(rules) per tick — negligible at typical N (≤ a few dozen).
        val activeIds = rules.mapTo(HashSet()) { it.id }
        edgeTracker.retain(activeIds)
        holdTracker.retain(activeIds)
        placeMemory.retain(activeIds)
        lastFiredTripByRule.keys.retainAll(activeIds)
        lastSeenNetworkAvailableAt.keys.retainAll(activeIds)
        oneShotSensorWait.keys.retainAll(activeIds)
        serviceStartSensorWait.keys.retainAll(activeIds)
        // serviceStartConsumed is not pruned: a rule disabled for a tick must not fire twice.
        runs.cancelStale(rules, ruleDao::getById)

        var wantPowerOffWiper = false
        for (rule in rules) {
            try {
                val triggers = parsedTriggersCache[rule.triggers] ?: TriggerDef.listFromJson(rule.triggers).also {
                    if (parsedTriggersCache.size >= 128) parsedTriggersCache.clear()
                    parsedTriggersCache[rule.triggers] = it
                }
                if (triggers.isEmpty()) continue
                if (triggers.any { it.kind == PowerOffWiperRule.KIND }) {
                    if (powerOffWiperHolds(rule, triggers, data, location, placesById)) wantPowerOffWiper = true
                    continue
                }
                val oneShot = triggers.firstOrNull { it.kind == OneShotTrigger.KIND }
                if (oneShot != null && OneShotTrigger.state(oneShot.value, now) == OneShotTrigger.State.EXPIRED) {
                    ruleDao.setEnabled(rule.id, false)
                    journal.oneShotExpired(rule, oneShot.value, now)
                    continue
                }

                // network_available is an event trigger (like service_start) — fire when
                // VALIDATED internet edge happened that this rule has not consumed yet.
                // We CONSUME the edge eagerly (before cooldown / park-mode / matched
                // checks) so a stale edge can't fire later when the AND-condition or
                // cooldown finally permits. Edge semantics: network-validated is a
                // moment-in-time signal, not a persistent state.
                //
                // First observation of a rule (newly created, freshly enabled, or
                // first poll after a process restart) SEEDS the watermark with the
                // monitor's current value without firing. Without this guard the rule
                // would fire on any stale edge that happened before the rule was
                // active — including a probe-success captured at app startup before
                // the user toggled the rule on.
                val networkEdgeAt = networkAvailableMonitor.lastAvailableAt
                val seenAt = lastSeenNetworkAvailableAt[rule.id]
                val networkEdge: Boolean = when {
                    // Async-probe race guard. If we seed 0 here while a probe is
                    // about to publish a fresh edge, the next poll would treat
                    // that edge as "new" and fire — exactly the false-fire this
                    // logic is meant to prevent. Defer one tick.
                    seenAt == null && networkAvailableMonitor.probePending -> false
                    seenAt == null -> {
                        lastSeenNetworkAvailableAt[rule.id] = networkEdgeAt
                        false
                    }
                    else -> {
                        val isEdge = networkEdgeAt > 0L && networkEdgeAt > seenAt
                        if (isEdge) lastSeenNetworkAvailableAt[rule.id] = networkEdgeAt
                        isEdge
                    }
                }

                val settlingServiceStart = serviceStartExpired && closeServiceStartWait(rule, triggers, data)
                val serviceStartActive = settlingServiceStart ||
                    (serviceStartWindow && rule.id !in serviceStartConsumed)
                val triggersHash = (rule.triggers + rule.triggerLogic).hashCode()
                val rawReadings = evaluateEachTrigger(triggers, data, location, placesById, serviceStartActive, networkEdge)
                val readings = applyHolds(rule.id, triggersHash, triggers, rawReadings)
                // A sensor with no value now never makes a match; only the tracker looks past the gap.
                val placeResolution = placeMemory.resolve(
                    rule, triggers, location != null, readings.map { it == true },
                ) { combineByLogic(it, rule.triggerLogic) }
                val (perTrigger, firstPointOnly) = placeResolution
                val matched = combineByLogic(perTrigger, rule.triggerLogic)
                if (!matched) logMissingData(rule, triggers, data)

                // Event-style triggers (service_start, network_available) bypass edge
                // detection ONLY when the matched=true was driven by the event itself.
                // Without this discriminator, a rule like `network_available OR speed > 50`
                // would fire every poll where speed > 50 (after cooldown), because the
                // bypass branch would see `hasEventTrigger=true` regardless of whether
                // the event actually contributed to the match.
                //
                // Edge bookkeeping happens BEFORE the cooldown / park gates so that a
                // front occurring while the rule is gated is consumed, not frozen and
                // fired minutes later when the gate finally opens (issue #51: "сценарий
                // сработал сам по себе"). A front must happen while the rule is able
                // to act on it.
                val matchedViaEvent = matchedViaEventTrigger(triggers, perTrigger, rule.triggerLogic)
                val edge = edgeTracker.onCheck(
                    rule.id, triggersHash,
                    TriggerEdgeTracker.Check(
                        logic = rule.triggerLogic,
                        triggers = triggers,
                        readings = readings,
                        perTrigger = perTrigger,
                        matched = matched,
                        matchedViaEvent = matchedViaEvent,
                        firstPointOnly = firstPointOnly,
                        seededIndexes = placeResolution.seededPlaceIndexes,
                        restoredIndexes = placeResolution.restoredPlaceIndexes,
                    ),
                )
                if (!matchedViaEvent && firstPointOnly) {
                    // #418: the first GPS point only tells where the car already is. A match
                    // that exists only because of it is remembered, not fired.
                    Log.i(TAG, "rule ${rule.id} '${rule.name}': true at the first GPS point, remembered without firing")
                    AutoTrace.edge(rule.id, EdgeOutcome.SEED_FIRST_CHECK, SRC_POLL)
                } else if (edge.seededFirstCheck && firstCheckLogged.add(rule.id)) {
                    // Audit point 1: a condition already true when first seen is only remembered.
                    Log.i(TAG, "rule ${rule.id} '${rule.name}': already true at first check, remembered without firing")
                    AutoTrace.edge(rule.id, EdgeOutcome.SEED_FIRST_CHECK, SRC_POLL)
                }
                if (!edge.shouldFire) continue

                // Still running (e.g. waiting in a pause): the front is consumed, not deferred
                val running = runs.count(rule.id)
                if (running > 0) {
                    logSkip(rule, "running", "$running run in progress")
                    AutoTrace.edge(rule.id, EdgeOutcome.SKIP_RUNNING, SRC_POLL)
                    continue
                }

                // Cooldown (the front above is already consumed, never deferred)
                val lastFired = rule.lastTriggeredAt ?: 0L
                if (now - lastFired < rule.cooldownSeconds * 1000L) {
                    logSkip(rule, "cooldown", "${rule.cooldownSeconds}s, last ${(now - lastFired) / 1000}s ago")
                    AutoTrace.edge(rule.id, EdgeOutcome.SKIP_COOLDOWN, SRC_POLL)
                    continue
                }

                // Park-only rule
                if (rule.requirePark && data.gear != 1) {
                    logSkip(rule, "park only", "gear=${data.gear}")
                    AutoTrace.edge(rule.id, EdgeOutcome.SKIP_PARK, SRC_POLL)
                    continue
                }

                // Once-per-trip gate: skip if already fired in the current trip
                if (rule.fireOncePerTrip && tripStartedAt != null &&
                    lastFiredTripByRule[rule.id] == tripStartedAt) {
                    logSkip(rule, "once per trip", "trip=$tripStartedAt")
                    AutoTrace.edge(rule.id, EdgeOutcome.SKIP_ONCE, SRC_POLL)
                    continue
                }

                // Constraints («Только если»): checked strictly before mutating any fired/consumed state.
                val isServiceStart = serviceStartActive && triggers.any { it.kind == "service_start" }
                val judged = evaluateConstraints(rule, data, location, placesById)
                val outcome = when {
                    oneShot != null -> oneShotOutcome(rule.id, oneShot.value, judged)
                    isServiceStart && settlingServiceStart ->
                        settledServiceStartOutcome(rule, data, location, placesById)
                    isServiceStart -> serviceStartOutcome(rule, data, location, placesById)
                    else -> judged
                } ?: continue // still waiting for the sensor
                if (outcome.eval != ConstraintEval.PASS) {
                    if (isServiceStart) serviceStartConsumed.add(rule.id)
                    if (oneShot != null) ruleDao.setEnabled(rule.id, false)
                    AutoTrace.edge(rule.id, EdgeOutcome.SKIP_CONSTRAINT, SRC_POLL)
                    journal.constraintFailed(
                        rule, buildSnapshot(triggers, data), constraintReason(outcome),
                        throttleRow = !isServiceStart && oneShot == null,
                    )
                    continue
                }

                val actions = ActionDef.listFromJson(rule.actions)
                if (actions.isEmpty()) continue

                // Mark triggered immediately to prevent re-fire
                ruleDao.updateLastTriggered(rule.id, now)
                if (isServiceStart) serviceStartConsumed.add(rule.id)
                if (rule.fireOncePerTrip && tripStartedAt != null) {
                    lastFiredTripByRule[rule.id] = tripStartedAt
                }
                // A one-shot rule is spent by this fire, even if its confirmation is cancelled.
                if (oneShot != null) {
                    ruleDao.setEnabled(rule.id, false)
                    Log.i(TAG, "one-shot rule ${rule.id} '${rule.name}' fired (at=${oneShot.value}), switched off")
                }

                val snapshot = buildSnapshot(triggers, data)

                if (rule.confirmBeforeExecute) {
                    val edgeId = AutoTrace.edge(rule.id, EdgeOutcome.CONFIRM, SRC_POLL)
                    confirmThenRun(PendingAction(rule, actions, snapshot, now, edgeId, gen))
                } else {
                    val edgeId = AutoTrace.edge(rule.id, EdgeOutcome.FIRE, SRC_POLL)
                    runs.launch(scope, rule, expectedGeneration = gen) {
                        executeAndLog(rule, actions, snapshot, data, edgeId)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error evaluating rule '${rule.name}': ${e.message}")
            }
        }
        powerOffWiper.wanted = wantPowerOffWiper
    }

    /**
     * The car is switching off: every run in progress stops where it is, a confirmation still
     * waiting for an answer no longer runs anything, and the «держится N с» counts start over.
     * The rules that had one also forget their last answers, otherwise a condition still true
     * after the restart would look like it has just turned true.
     */
    fun cancelAllRuns() {
        runs.cancelAll()
        pendingConfirmations.clear()
        edgeTracker.forget(holdTracker.clearAll())
    }

    /** The [raw] answers of [triggers] with «держится N с» applied to the parameter ones. */
    private fun applyHolds(
        ruleId: Long,
        triggersHash: Int,
        triggers: List<TriggerDef>,
        raw: List<Boolean?>,
    ): List<Boolean?> = triggers.mapIndexed { i, t ->
        if (t.kind != "param") raw[i]
        else holdTracker.evaluate(ruleId, triggersHash, i, t.holdSeconds, raw[i], elapsedMs())
    }

    private fun powerOffWiperHolds(
        rule: RuleEntity,
        triggers: List<TriggerDef>,
        data: DiParsData,
        location: Location?,
        placesById: Map<Long, PlaceEntity>,
    ): Boolean {
        val actions = ActionDef.listFromJson(rule.actions)
        if (RuleDraftValidator.powerOffActionsInvalid(triggers, actions)) return false
        val rawReadings = evaluateEachTrigger(
            triggers, data, location, placesById, serviceStartActive = false, networkAvailableEdge = false,
        )
        val triggersHash = (rule.triggers + rule.triggerLogic).hashCode()
        val readings = applyHolds(rule.id, triggersHash, triggers, rawReadings)
        val legacyOk = triggers.indices.all { triggers[it].kind == PowerOffWiperRule.KIND || readings[it] == true }
        return legacyOk && evaluateConstraints(rule, data, location, placesById).eval == ConstraintEval.PASS
    }

    /**
     * Direct, explicit entry point for a widget button press. Runs every ENABLED
     * rule whose button_press trigger value equals [buttonId] immediately —
     * independent of the 3-second poll. See [fireManualTrigger] for the semantics.
     *
     * Returns the number of rules matched by button number (0 ⇒ caller shows the
     * "no rules for button N" toast).
     */
    suspend fun onButtonPress(buttonId: Int): Int =
        fireManualTrigger("button_press", buttonId.toString())

    /**
     * Direct entry point for a steering-wheel key bound to a rule, called from the
     * a11y key filter. Same manual semantics as [onButtonPress]. Runs single-press rules only.
     *
     * Returns the number of rules matched by keycode (0 ⇒ nothing was bound to it).
     */
    suspend fun onSteeringKey(keyCode: Int): Int =
        onSteeringKeyPress(keyCode, double = false)

    /**
     * Direct entry point for a steering-wheel key press distinguishing single ([double] = false,
     * matching press null only) and double press ([double] = true, matching press "double" only).
     */
    suspend fun onSteeringKeyPress(keyCode: Int, double: Boolean): Int {
        val expectedPress = if (double) TriggerDef.PRESS_DOUBLE else null
        return fireManualTrigger(TRIGGER_KIND_STEERING_KEY, keyCode.toString()) { trigger ->
            trigger.press == expectedPress
        }
    }

    /**
     * Shared body of the manual (event) trigger paths. Runs every ENABLED rule
     * carrying a [kind] trigger whose value equals [value]. The press is an
     * explicit user command, so:
     *  - co-triggers on the matched rule are NOT evaluated (the press alone is
     *    enough to run the rule),
     *  - cooldownSeconds and fireOncePerTrip are bypassed (a repeatable manual
     *    action),
     *  - requirePark and confirmBeforeExecute are honored, and every per-action
     *    ActionDispatcher safety gate stays in force (it reads the same snapshot).
     * Safety snapshot is the latest TrackingService.lastData.value, read anew for every rule.
     *
     * Returns the number of matched rules. A matched-but-park-gated rule still
     * counts, so the caller does not falsely report "no rules".
     */
    private suspend fun fireManualTrigger(
        kind: String,
        value: String,
        triggerPredicate: (TriggerDef) -> Boolean = { true },
    ): Int {
        val gen = runs.currentGeneration()
        val matching = ruleDao.getEnabled().filter { rule ->
            TriggerDef.listFromJson(rule.triggers).any {
                it.kind == kind && it.value == value && triggerPredicate(it)
            }
        }
        if (matching.isEmpty()) return 0

        val fireCtx = ManualFireContext(
            kind = kind,
            value = value,
            placesById = placesForConstraints(matching),
            pressId = Trace.cause(),
            generation = gen,
        )
        for ((idx, rule) in matching.withIndex()) {
            // The car is switching off: the rest of the press goes with the runs in progress.
            if (runs.isCancelledSince(gen)) break
            try {
                // The rule before is awaited and may have spent minutes in a pause: this one may have changed.
                if (idx > 0 && !isStillEnabled(rule)) {
                    Log.i(TAG, "$kind: rule ${rule.id} skipped, it was edited, switched off or deleted")
                    continue
                }
                // Read per rule, for the same reason.
                dispatchManualRule(rule, fireCtx, manualTriggerData(rule), System.currentTimeMillis())
            } catch (e: CancellationException) {
                if (runs.isCancelledSince(gen)) break
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "$kind error for rule '${rule.name}': ${e.message}")
            }
        }
        return matching.size
    }

    /** The places by id, read only when one of [rules] has constraints. */
    private suspend fun placesForConstraints(rules: List<RuleEntity>): Map<Long, PlaceEntity> =
        if (rules.any(RuleConstraints::hasRawConstraints)) {
            placeRepository.getAllSnapshot().associateBy { it.id }
        } else {
            emptyMap()
        }

    /** Whether [rule], still waiting for its turn in a press, is enabled and unchanged. */
    private suspend fun isStillEnabled(rule: RuleEntity): Boolean =
        runs.isCurrent(rule, oneShot = false, currencyFetcher(rule, fromVoice = false, oneShot = false))

    private class ManualFireContext(
        val kind: String,
        val value: String,
        val placesById: Map<Long, PlaceEntity>,
        val pressId: Long?,
        val generation: Long,
    )

    private fun manualTriggerData(rule: RuleEntity): DiParsData? =
        if (rule.requirePark || RuleConstraints.hasRawConstraints(rule)) {
            liveData() ?: TrackingService.lastData.value
        } else {
            TrackingService.lastData.value
        }

    private suspend fun dispatchManualRule(rule: RuleEntity, ctx: ManualFireContext, data: DiParsData?, now: Long) {
        // Honor requirePark even on the manual path. Reuse the engine's
        // existing parked-check semantics: parked = gear == 1. When data
        // is null the park gate is closed (null?.gear != 1 → true).
        if (rule.requirePark && data?.gear != 1) {
            journal.parkRequired(rule, JSONObject().put(ctx.kind, ctx.value).toString(), data?.gear)
            AutoTrace.edge(rule.id, EdgeOutcome.SKIP_PARK, ctx.kind, by = ctx.pressId)
            return
        }

        val outcome = evaluateConstraints(rule, data, TrackingService.lastLocation.value, ctx.placesById)
        if (outcome.eval != ConstraintEval.PASS) {
            journal.constraintFailed(rule, JSONObject().put(ctx.kind, ctx.value).toString(), constraintReason(outcome))
            AutoTrace.edge(rule.id, EdgeOutcome.SKIP_CONSTRAINT, ctx.kind, by = ctx.pressId)
            return
        }

        val actions = ActionDef.listFromJson(rule.actions)
        if (actions.isEmpty()) return

        val triggers = TriggerDef.listFromJson(rule.triggers)
        val snapshot = if (data != null) buildSnapshot(triggers, data) else "{}"

        // Mark triggered before execution (same ordering as evaluate path).
        ruleDao.updateLastTriggered(rule.id, now)

        if (rule.confirmBeforeExecute) {
            val edgeId = AutoTrace.edge(rule.id, EdgeOutcome.CONFIRM, ctx.kind, by = ctx.pressId)
            confirmThenRun(PendingAction(rule, actions, snapshot, now, edgeId, ctx.generation))
        } else {
            val edgeId = AutoTrace.edge(rule.id, EdgeOutcome.FIRE, ctx.kind, by = ctx.pressId)
            // A child of the caller, awaited, so the caller's coroutine observes dispatch
            // completion deterministically; cancelling the run leaves the caller running.
            coroutineScope {
                runs.launch(this, rule, expectedGeneration = ctx.generation) {
                    executeAndLog(rule, actions, snapshot, data, edgeId)
                }
            }
        }
    }

    // --- Trigger evaluation ---

    private fun evaluateEachTrigger(
        triggers: List<TriggerDef>,
        data: DiParsData,
        location: Location?,
        places: Map<Long, PlaceEntity>,
        serviceStartActive: Boolean,
        networkAvailableEdge: Boolean
    ): List<Boolean?> = triggers.map { trigger ->
        when (trigger.kind) {
            "place_enter", "place_exit" ->
                if (location == null) null
                else evaluatePlace(trigger, location, places, enterKind = trigger.kind == "place_enter")
            TRIGGER_KIND_BT_CONNECTED, TRIGGER_KIND_BT_DISCONNECTED ->
                matchesBluetooth(trigger, trigger.kind == TRIGGER_KIND_BT_CONNECTED, connectedBtAddresses())
            "time_of_day" -> if (location == null) null else evaluateTimeOfDay(trigger, location)
            "time_range" -> evaluateSchedule(trigger)
            "service_start" -> serviceStartActive
            "network_available" -> networkAvailableEdge
            // Button-press triggers never match during the 3-second poll. They
            // fire only through the explicit onButtonPress() entry point, so a
            // rule built around a widget button can't be triggered by polling.
            // Same for steering-wheel keys: only the a11y filter fires them,
            // through onSteeringKey(). Voice is fired on demand via fireVoiceRule.
            "button_press", TRIGGER_KIND_STEERING_KEY, "voice", PowerOffWiperRule.KIND -> false
            // One-shot: from its moment for a day, screen on. The rule is switched off once it fires.
            OneShotTrigger.KIND ->
                OneShotTrigger.state(trigger.value, nowMs()) == OneShotTrigger.State.DUE && interactiveProvider()
            else -> { // "param" (default)
                val actual = getParamValue(data, trigger.param) ?: return@map null
                compareParam(actual, trigger)
            }
        }
    }

    private fun evaluateConstraints(
        rule: RuleEntity,
        data: DiParsData?,
        location: Location?,
        placesById: Map<Long, PlaceEntity>,
        adjust: (TriggerDef, ConstraintEval) -> ConstraintEval = { _, raw -> raw },
    ): ConstraintsOutcome {
        if (!RuleConstraints.hasRawConstraints(rule)) return ConstraintsOutcome(ConstraintEval.PASS)
        // Constraints that cannot be read refuse the rule: it must not run as if it had none.
        val parsed = TriggerDef.parseListOrNull(rule.constraints) ?: return ConstraintsOutcome(ConstraintEval.FAIL)
        return RuleConstraints.evaluate(parsed, rule.constraintLogic) { c ->
            adjust(c, judgeConstraint(c, data, location, placesById))
        }
    }

    /**
     * [judged] for a one-shot rule, or null while it waits for a sensor. The wait ends
     * [SERVICE_START_WINDOW_MS] after its first check, however late after the moment that was (the
     * car may be started later); from then on the rule is refused even if the sensor has answered
     * since. A wait begun for another [momentValue] is from before the user moved the rule.
     */
    private fun oneShotOutcome(ruleId: Long, momentValue: String, judged: ConstraintsOutcome): ConstraintsOutcome? {
        val known = oneShotSensorWait[ruleId]?.takeIf { it.momentValue == momentValue }
        val missing = judged.eval == ConstraintEval.SENSOR_MISSING
        if (known == null && !missing) return judged
        val waited = known
            ?: OneShotWait(elapsedMs(), momentValue, judged.failedConstraint).also { oneShotSensorWait[ruleId] = it }
        val expired = elapsedMs() - waited.startedElapsed >= SERVICE_START_WINDOW_MS
        if (missing && !expired) return null
        oneShotSensorWait.remove(ruleId)
        return if (expired) ConstraintsOutcome(ConstraintEval.SENSOR_MISSING, waited.constraint) else judged
    }

    /**
     * The outcome for a rule started by service_start, or null while it waits for a sensor or for a
     * link that may still be coming up. It gets the check at the window end only if absent links are
     * all it lacks now; a link already up counts as up, or a late sensor could fire an OR rule.
     */
    private fun serviceStartOutcome(
        rule: RuleEntity,
        data: DiParsData,
        location: Location?,
        placesById: Map<Long, PlaceEntity>,
    ): ConstraintsOutcome? {
        val provisional = evaluateConstraints(rule, data, location, placesById, RuleConstraints::deferBootConnectivity)
        if (provisional.eval == ConstraintEval.SENSOR_MISSING) {
            val ifAbsent = evaluateConstraints(rule, data, location, placesById) { c, raw ->
                if (raw == ConstraintEval.SENSOR_MISSING && RuleConstraints.wantsBootLinkAbsent(c)) ConstraintEval.PASS else raw
            }
            serviceStartSensorWait[rule.id] =
                WaitedConstraint(provisional.failedConstraint, settleAtWindowEnd = ifAbsent.eval == ConstraintEval.PASS)
            return null
        }
        serviceStartSensorWait.remove(rule.id)
        return provisional
    }

    /**
     * The last check of a rule started by service_start, at the window end. Under OR only an absent
     * link may pass it: any other constraint that held during the window has already fired the rule,
     * so one that holds only now is late.
     */
    private fun settledServiceStartOutcome(
        rule: RuleEntity,
        data: DiParsData,
        location: Location?,
        placesById: Map<Long, PlaceEntity>,
    ): ConstraintsOutcome = evaluateConstraints(rule, data, location, placesById) { c, raw ->
        if (rule.constraintLogic != "OR" || RuleConstraints.wantsBootLinkAbsent(c)) raw else ConstraintEval.FAIL
    }

    /**
     * Ends the wait of a rule once the service_start window has run out. True when only a link that
     * is down held it back: this check is then its last one, with the links taken as they are.
     * Otherwise it is refused here. Either way the trigger is spent for this process.
     */
    private suspend fun closeServiceStartWait(rule: RuleEntity, triggers: List<TriggerDef>, data: DiParsData): Boolean {
        val waited = serviceStartSensorWait.remove(rule.id) ?: return false
        serviceStartConsumed.add(rule.id)
        if (waited.settleAtWindowEnd && interactiveProvider() && !quickBootOffProvider()) return true
        AutoTrace.edge(rule.id, EdgeOutcome.SKIP_CONSTRAINT, SRC_POLL)
        val outcome = ConstraintsOutcome(ConstraintEval.SENSOR_MISSING, waited.constraint)
        journal.constraintFailed(rule, buildSnapshot(triggers, data), constraintReason(outcome))
        return false
    }

    private fun judgeConstraint(
        constraint: TriggerDef,
        data: DiParsData?,
        location: Location?,
        placesById: Map<Long, PlaceEntity>,
    ): ConstraintEval = when (constraint.kind) {
        "param" -> judgeParamConstraint(constraint, data)
        TRIGGER_KIND_INTERNET_CONNECTED -> RuleConstraints.internet(constraint, networkAvailableMonitor)
        TRIGGER_KIND_BT_CONNECTED -> judgeBluetoothConstraint(constraint, wantConnected = true)
        TRIGGER_KIND_BT_DISCONNECTED -> judgeBluetoothConstraint(constraint, wantConnected = false)
        "place_enter", "place_exit" ->
            if (location == null) ConstraintEval.SENSOR_MISSING
            else evalBool(evaluatePlace(constraint, location, placesById, enterKind = constraint.kind == "place_enter"))
        "time_of_day" ->
            if (location == null) ConstraintEval.SENSOR_MISSING
            else evalBool(evaluateTimeOfDay(constraint, location))
        "time_range" -> evalBool(evaluateSchedule(constraint))
        else -> ConstraintEval.FAIL
    }

    private fun judgeParamConstraint(constraint: TriggerDef, data: DiParsData?): ConstraintEval {
        if (data == null) return ConstraintEval.SENSOR_MISSING
        val raw = getParamValue(data, constraint.param) ?: return ConstraintEval.SENSOR_MISSING
        return evalBool(compareParam(raw, constraint))
    }

    private fun judgeBluetoothConstraint(constraint: TriggerDef, wantConnected: Boolean): ConstraintEval {
        val connected = connectedBtAddressesOrNull() ?: return ConstraintEval.SENSOR_MISSING
        return evalBool(matchesBluetooth(constraint, wantConnected, connected))
    }

    private fun evalBool(passed: Boolean): ConstraintEval =
        if (passed) ConstraintEval.PASS else ConstraintEval.FAIL

    private fun constraintReason(outcome: ConstraintsOutcome): String {
        val name = outcome.failedConstraint?.let { constraintStateText(it, appStrings) }.orEmpty()
        return appStrings.get(R.string.auto_log_constraint_failed, name)
    }

    private fun compareParam(actual: Double, trigger: TriggerDef): Boolean {
        val expected = TriggerNumber.parse(trigger.value) ?: return false
        return compare(actual, trigger.operator, expected)
    }

    private fun combineByLogic(results: List<Boolean>, logic: String): Boolean = when (logic) {
        "OR" -> results.any { it }
        else -> results.all { it }
    }

    /**
     * Determines whether the rule's matched=true was actually driven by an event
     * trigger (service_start / network_available), so the bypass-edge-detection
     * branch only fires for genuine events. Without this gate, a rule like
     * `network_available OR speed > 50` would re-fire on every poll where speed
     * exceeds 50 (after cooldown), because the bypass logic would see a present
     * event-trigger regardless of whether the event itself contributed.
     */
    private fun matchedViaEventTrigger(
        triggers: List<TriggerDef>,
        perTrigger: List<Boolean>,
        logic: String
    ): Boolean {
        return when (logic) {
            // OR: at least one event-trigger must be true on its own.
            "OR" -> triggers.zip(perTrigger).any { (t, r) -> r && t.kind in EVENT_TRIGGER_KINDS }
            // AND: every trigger must be true; if at least one of them is an
            // event, the whole composition fires only when that event was true,
            // so the rule is event-driven.
            else -> triggers.any { it.kind in EVENT_TRIGGER_KINDS } && perTrigger.all { it }
        }
    }

    private fun evaluatePlace(
        trigger: TriggerDef,
        location: Location,
        places: Map<Long, PlaceEntity>,
        enterKind: Boolean
    ): Boolean {
        val placeId = trigger.placeId ?: return false
        val place = places[placeId] ?: return false
        val inside = PlaceGeometry.isInside(
            location.latitude, location.longitude,
            place.lat, place.lon, place.radiusM
        )
        return if (enterKind) inside else !inside
    }

    private fun matchesBluetooth(trigger: TriggerDef, wantConnected: Boolean, connected: Set<String>): Boolean {
        val target = trigger.value.trim()
        if (target.isEmpty()) return false
        val present = connected.any { it.equals(target, ignoreCase = true) }
        return if (wantConnected) present else !present
    }

    private fun evaluateTimeOfDay(trigger: TriggerDef, location: Location): Boolean {
        val phase = SunTimeCalculator.currentPhase(location)
        val target = trigger.value.uppercase()
        return phase.name == target
    }

    private fun evaluateSchedule(trigger: TriggerDef): Boolean {
        val spec = ScheduleSpec.fromJson(trigger.value) ?: return false
        val cal = Calendar.getInstance()
        val nowMinute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        // Calendar: SUNDAY=1..SATURDAY=7 → ISO: MONDAY=1..SUNDAY=7
        val nowDow = if (cal.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY) 7
            else cal.get(Calendar.DAY_OF_WEEK) - 1
        return isWithinSchedule(spec, nowMinute, nowDow)
    }

    private fun compare(actual: Double, op: String, expected: Double): Boolean =
        AutomationParamEval.compare(actual, op, expected)

    private fun getParamValue(data: DiParsData, param: String): Double? =
        AutomationParamEval.read(data, param, rangeKm(), driveModeCondition::value)

    // --- Execution ---

    /**
     * Reads [rule] as it is stored now: among the enabled ones, or by id when it was fired by voice
     * (as it was looked up then) or is a one-shot one, already switched off by its own fire.
     */
    private fun currencyFetcher(rule: RuleEntity, fromVoice: Boolean, oneShot: Boolean): suspend () -> RuleEntity? =
        if (fromVoice || oneShot) {
            { ruleDao.getById(rule.id) }
        } else {
            { ruleDao.getEnabled().firstOrNull { it.id == rule.id } }
        }

    /** Tells whether a run of [rule] may go on: false once it was edited, switched off or deleted. */
    private fun currencyCheck(rule: RuleEntity, fromVoice: Boolean = false): suspend () -> Boolean {
        val oneShot = runs.isOneShot(rule)
        val fetchCurrent = currencyFetcher(rule, fromVoice, oneShot)
        return { runs.isCurrent(rule, oneShot, fetchCurrent) }
    }

    /** Ends the run right here, without a journal entry, when [isStillCurrent] says no. */
    private suspend fun ensureCurrent(rule: RuleEntity, isStillCurrent: suspend () -> Boolean) {
        if (isStillCurrent()) return
        Log.i(TAG, "rule ${rule.id}: run stopped, the rule was edited, switched off or deleted")
        throw CancellationException("rule changed")
    }

    @Suppress("LongParameterList") // the fired rule, its data and trace id, and the check that it has not changed
    private suspend fun executeAndLog(
        rule: RuleEntity,
        actions: List<ActionDef>,
        snapshot: String,
        data: DiParsData?,
        // Trace id of the edge that fired the rule: the cause of its step lines and of what the
        // vehicle layer traces under them (a write's late check).
        cause: Long = 0L,
        isStillCurrent: suspend () -> Boolean = currencyCheck(rule),
    ) {
        // One chime per rule firing, regardless of action kinds (per-rule "Выполнять со звуком").
        if (rule.playSound) {
            OverlayNotificationManager.playNotificationSound(context)
        }

        val (results, allSuccess) = executeSteps(rule, actions, data, cause, isStillCurrent)

        ruleLogDao.insert(
            RuleLogEntity(
                ruleId = rule.id,
                ruleName = rule.name,
                triggeredAt = System.currentTimeMillis(),
                triggersSnapshot = snapshot,
                actionsResult = results.toString(),
                success = allSuccess
            )
        )
        Log.i(TAG, "Rule '${rule.name}' executed: success=$allSuccess")
    }

    private suspend fun executeSteps(
        rule: RuleEntity,
        actions: List<ActionDef>,
        data: DiParsData?,
        cause: Long,
        isStillCurrent: suspend () -> Boolean,
    ): Pair<JSONArray, Boolean> {
        val results = JSONArray()
        var allSuccess = true
        var prevAction: ActionDef? = null
        var passedDelay = false

        for ((i, action) in actions.withIndex()) {
            delay(RuleStepPacing.gapBefore(prevAction, action))
            prevAction = action
            if (passedDelay) ensureCurrent(rule, isStillCurrent)
            // Fresh data per step: a pause may lie between the fire and this step. A speed-gated
            // step does not trust it either: the dispatcher reads the speed itself right before.
            val fresh = liveData()
            val stepData = fresh ?: data
            // After a pause the gear at fire time proves nothing: no fresh data means not parked.
            if (passedDelay && rule.requirePark && fresh?.gear != 1) {
                val blocked = DispatchResult(false, appStrings.get(R.string.auto_log_park_lost))
                AutoTrace.step(rule.id, i + 1, action, blocked, by = cause)
                Log.i(TAG, "rule ${rule.id} step ${i + 1}/${actions.size} ${action.kind} aborted: gear=${fresh?.gear}")
                recordStep(results, action, blocked)
                allSuccess = false
                break
            }
            if (action.kind == "delay") {
                Log.i(TAG, "rule ${rule.id} step ${i + 1}/${actions.size} delay ${action.payload} ms: waiting")
            }
            val result = runStep(rule, action, stepData, cause, isStillCurrent)
            AutoTrace.step(rule.id, i + 1, action, result, by = cause)
            Log.i(
                TAG,
                "rule ${rule.id} step ${i + 1}/${actions.size} ${action.kind} speed=${stepData?.speed} " +
                    "-> ${if (result.success) "ok" else "failed: ${result.reason}"}",
            )
            recordStep(results, action, result)
            if (!result.success) {
                allSuccess = false
                if (action.kind == WaitConditionAction.KIND) break
            }
            if (action.kind in PAUSE_KINDS) passedDelay = true
        }
        return results to allSuccess
    }

    private suspend fun runStep(
        rule: RuleEntity,
        action: ActionDef,
        data: DiParsData?,
        cause: Long,
        isStillCurrent: suspend () -> Boolean,
    ): DispatchResult =
        if (action.kind == WaitConditionAction.KIND) {
            awaitCondition(rule, action, isStillCurrent)
        } else {
            withContext(Trace.causedBy(cause)) {
                actionDispatcher.dispatch(action.withReportRuleName(rule.name), data)
            }
        }

    /** One «Ждать условие» step: done once its condition holds, or when the time ran out and the rule goes on anyway. */
    private suspend fun awaitCondition(
        rule: RuleEntity,
        action: ActionDef,
        isStillCurrent: suspend () -> Boolean,
    ): DispatchResult {
        val spec = WaitConditionSpec.fromJson(action.payload)
            ?: return DispatchResult(false, appStrings.get(R.string.auto_log_wait_invalid))
        val placesById = placeRepository.getAllSnapshot().associateBy { it.id }
        Log.i(TAG, "rule ${rule.id} wait_condition ${spec.condition.kind} up to ${spec.timeoutSeconds} s: waiting")
        val outcome = WaitConditionRunner.await(spec, pollMs = waitPollMs, elapsedMs = elapsedMs) {
            ensureCurrent(rule, isStillCurrent)
            val data = liveData() ?: TrackingService.lastData.value
            judgeConstraint(spec.condition, data, TrackingService.lastLocation.value, placesById)
        }
        // The wait ends at its deadline without one more look at the rule: a changed rule did not time out.
        if (outcome != WaitOutcome.MET) ensureCurrent(rule, isStillCurrent)
        return when (outcome) {
            WaitOutcome.MET -> DispatchResult(true)
            WaitOutcome.TIMED_OUT_CONTINUE ->
                DispatchResult(true, appStrings.get(R.string.auto_log_wait_timeout_continue, spec.timeoutSeconds))
            WaitOutcome.TIMED_OUT_STOP ->
                DispatchResult(false, appStrings.get(R.string.auto_log_wait_timeout_stop, spec.timeoutSeconds))
        }
    }

    private fun recordStep(results: JSONArray, action: ActionDef, result: DispatchResult) {
        results.put(RuleJournal.recordedAction(action).apply {
            put("success", result.success)
            if (result.reason != null) put("reason", result.reason)
        })
    }

    /**
     * Fire a voice-triggered rule's actions on demand (outside the polling loop).
     * Honors requirePark and confirmBeforeExecute; bypasses cooldown / fireOncePerTrip
     * (anti-spam concepts for automatic triggers, irrelevant to a spoken command).
     * Param actions still pass through the per-action speed gate in ActionDispatcher.
     * The non-confirm path launches execution in [scope] and returns [VoiceFireResult.Fired]
     * as soon as the actions are handed off, not once they finish running.
     */
    suspend fun fireVoiceRule(ruleId: Long, data: DiParsData?): VoiceFireResult {
        val gen = runs.currentGeneration()
        val rule = ruleDao.getById(ruleId) ?: return VoiceFireResult.NotFound
        if (!rule.enabled) return VoiceFireResult.NotFound
        val actions = ActionDef.listFromJson(rule.actions)
        if (actions.isEmpty()) return VoiceFireResult.NotFound

        // requirePark: gear 1 = P.
        if (rule.requirePark && data?.gear != 1) {
            journal.parkRequired(rule, JSONObject().put("voice", true).toString(), data?.gear)
            AutoTrace.edge(rule.id, EdgeOutcome.SKIP_PARK, SRC_VOICE)
            return VoiceFireResult.ParkRequired
        }

        // Fail-closed: safetyBlockReason() allows window/sunroof-open when the whole snapshot
        // is missing. Guard here so voice automations can't open either at unknown speed
        // (both are speed-gated predicates after the T12 split; sunshade is not held).
        if (data == null && actions.any {
                ActionDispatcher.isWindowOpenCommand(it.command) ||
                    ActionDispatcher.isSunroofOpenCommand(it.command)
            }) {
            return VoiceFireResult.SpeedUnknown
        }

        val outcome = evaluateConstraints(
            rule,
            data,
            TrackingService.lastLocation.value,
            placeRepository.getAllSnapshot().associateBy { it.id },
        )
        if (outcome.eval != ConstraintEval.PASS) {
            val reason = constraintReason(outcome)
            journal.constraintFailed(rule, JSONObject().put("voice", true).toString(), reason)
            AutoTrace.edge(rule.id, EdgeOutcome.SKIP_CONSTRAINT, SRC_VOICE)
            return VoiceFireResult.ConstraintNotMet(reason)
        }

        ruleDao.updateLastTriggered(rule.id, System.currentTimeMillis())
        val snapshot = JSONObject().put("voice", true).toString()

        if (rule.confirmBeforeExecute) {
            val edgeId = AutoTrace.edge(rule.id, EdgeOutcome.CONFIRM, SRC_VOICE)
            confirmThenRun(PendingAction(rule, actions, snapshot, System.currentTimeMillis(), edgeId, gen))
            return VoiceFireResult.Confirming
        }

        // Run in the engine's own service-lifetime scope, not the caller's coroutine (mirrors
        // the confirm branch above): a voice-fired rule can contain a delay action, and if we
        // suspend here on the caller's routingJob, the assistant UI disappearing (button tap
        // or timeout) cancels that job mid-sequence, aborting the rule with actions half-run.
        Log.i(TAG, "voice fire: rule=${rule.id} actions=${actions.size} launched in engine scope")
        val edgeId = AutoTrace.edge(rule.id, EdgeOutcome.FIRE, SRC_VOICE)
        runs.launch(scope, rule, expectedGeneration = gen) {
            executeAndLog(rule, actions, snapshot, data, edgeId, currencyCheck(rule, fromVoice = true))
        }
        return VoiceFireResult.Fired
    }

    private fun buildSnapshot(triggers: List<TriggerDef>, data: DiParsData): String {
        val json = JSONObject()
        triggers.forEach { t ->
            when (t.kind) {
                "place_enter" -> json.put("place_enter", t.placeName ?: "?")
                "place_exit" -> json.put("place_exit", t.placeName ?: "?")
                TRIGGER_KIND_BT_CONNECTED, TRIGGER_KIND_BT_DISCONNECTED ->
                    json.put(t.kind, t.displayName.ifBlank { t.value })
                "time_of_day", "time_range", "button_press", TRIGGER_KIND_STEERING_KEY, OneShotTrigger.KIND ->
                    json.put(t.kind, t.value)
                "service_start" -> json.put("service_start", true)
                "network_available" -> json.put("network_available", true)
                else -> json.put(t.param, getParamValue(data, t.param) ?: JSONObject.NULL)
            }
        }
        return json.toString()
    }

    /**
     * Asks before running the actions of [pending]: the overlay, or the notification when overlays
     * are not allowed. The steps run against the data at confirm time; a cancel or no answer goes
     * to the journal with its reason.
     */
    private fun confirmThenRun(pending: PendingAction) {
        val shown = ConfirmOverlayManager.show(
            context = context,
            ruleName = pending.rule.name,
            actionsSummary = pending.actions.joinToString(", ") { it.displayName },
            onConfirm = { launchConfirmed(pending) },
            onCancel = CancelOrTimeout(
                onCancel = { scope.launch { journal.cancelled(pending.rule, pending.snapshot, pending.createdAt) } },
                onTimeout = { scope.launch { journal.timeout(pending.rule, pending.snapshot, pending.createdAt) } },
            ),
        )
        // Fallback: user hasn't granted SYSTEM_ALERT_WINDOW.
        if (!shown) showConfirmNotification(pending)
    }

    private fun launchConfirmed(pending: PendingAction) {
        runs.launch(scope, pending.rule, expectedGeneration = pending.generation) {
            executeConfirmed(pending.rule, pending.actions, pending.snapshot, pending.cause)
        }
    }

    /** The question may have stood for a while: the rule and the gear are checked again before the first step. */
    private suspend fun executeConfirmed(rule: RuleEntity, actions: List<ActionDef>, snapshot: String, cause: Long) {
        val isStillCurrent = currencyCheck(rule)
        if (!isStillCurrent()) {
            Log.i(TAG, "rule ${rule.id} '${rule.name}': confirmed run skipped, rule edited, switched off or deleted")
            return
        }
        val fresh = liveData()
        if (rule.requirePark && fresh?.gear != 1) {
            journal.parkRequired(rule, snapshot, fresh?.gear)
            AutoTrace.edge(rule.id, EdgeOutcome.SKIP_PARK, SRC_POLL, by = cause)
            return
        }
        executeAndLog(rule, actions, snapshot, fresh ?: TrackingService.lastData.value, cause)
    }

    private fun logSkip(rule: RuleEntity, reason: String, detail: String) {
        if (skipLog.shouldLog("${rule.id}:$reason", nowMs())) {
            Log.i(TAG, "rule ${rule.id} '${rule.name}' skipped: $reason ($detail)")
        }
    }

    /** A param condition the car gave no value for is false, whatever it compares: say which. */
    private fun logMissingData(rule: RuleEntity, triggers: List<TriggerDef>, data: DiParsData) {
        val missing = triggers.filter { it.kind == "param" && getParamValue(data, it.param) == null }
        if (missing.isNotEmpty()) logSkip(rule, "no data", missing.joinToString(",") { it.param })
    }

    /** Journal retention, run at service start: 30 days, 2000 rows. */
    suspend fun pruneJournal() = journal.prune(nowMs())

    /** The `--- automation journal ---` dump section: the newest entries with their reasons. */
    suspend fun journalDumpLines(): List<String> = journal.dumpLines()

    /** Every one of [params] as a condition reads it now, for the dump. */
    fun paramSnapshotLine(params: List<String>): String {
        val data = liveData() ?: return "(no data yet)"
        return params.joinToString(" ") { "$it=${getParamValue(data, it) ?: "-"}" }
    }

    // --- Confirmation notifications ---

    private fun showConfirmNotification(pending: PendingAction) {
        val rule = pending.rule
        val actions = pending.actions
        val notifId = NOTIF_BASE_ID + rule.id.toInt()

        pendingConfirmations[notifId] = pending.copy(createdAt = System.currentTimeMillis())

        val summary = actions.joinToString(", ") { it.displayName }

        val confirmPI = PendingIntent.getBroadcast(
            context, notifId,
            Intent(ACTION_CONFIRM).putExtra(EXTRA_NOTIF_ID, notifId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelPI = PendingIntent.getBroadcast(
            context, notifId + 10000,
            Intent(ACTION_CANCEL).putExtra(EXTRA_NOTIF_ID, notifId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CONFIRM_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(rule.name)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .addAction(android.R.drawable.ic_menu_send, appStrings.get(R.string.service_confirm_action_yes), confirmPI)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, appStrings.get(R.string.service_confirm_action_no), cancelPI)
            .setAutoCancel(true)
            .setTimeoutAfter(CONFIRM_TIMEOUT_MS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notifId, notification)
        // Step kinds only, never the display name: it can carry a link, a phone number or a
        // place name. A param step's own command is a fixed vehicle code, safe to log as-is.
        val logSummary = actions.joinToString(", ") { if (it.kind == "param") "param ${it.command}" else it.kind }
        Log.i(TAG, "Confirm requested: '${rule.name}' → $logSummary")
    }

    private fun cleanupExpired() {
        val now = System.currentTimeMillis()
        val expired = pendingConfirmations.entries
            .filter { now - it.value.createdAt > CONFIRM_TIMEOUT_MS }

        for ((notifId, pending) in expired) {
            pendingConfirmations.remove(notifId)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(notifId)
            scope.launch { journal.timeout(pending.rule, pending.snapshot, pending.createdAt) }
        }
    }

    private fun registerConfirmReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)
                val pending = pendingConfirmations.remove(notifId) ?: return

                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(notifId)

                when (intent.action) {
                    ACTION_CONFIRM -> launchConfirmed(pending)
                    ACTION_CANCEL -> scope.launch {
                        journal.cancelled(pending.rule, pending.snapshot, pending.createdAt)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_CONFIRM)
            addAction(ACTION_CANCEL)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun createConfirmChannel() = createConfirmChannel(context, appStrings.context)
}

/**
 * Trigger kinds that are events, not states: a rule with one fires when the event happens, not
 * on a false->true front. A one-shot rule belongs here: it fires at its first check at or after
 * the moment, a rule first seen after the moment would otherwise only be remembered.
 */
internal val EVENT_TRIGGER_KINDS = setOf("service_start", "network_available", OneShotTrigger.KIND)
