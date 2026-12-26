package com.bydmate.app.data.camera

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.util.Log
import com.bydmate.app.cluster.ForegroundHintFilter
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Detects when the BYD built-in camera/parking surface (`com.byd.avc`) or a
 * YouTube client takes the foreground. Reads the most recent MOVE_TO_FOREGROUND
 * event from UsageStatsManager every [POLL_INTERVAL_MS], and takes accessibility hints
 * ([onForegroundHint]) as the fast path — a poll can still be half a second behind the screen,
 * while the window-state event arrives as the native view opens. Requires the
 * GET_USAGE_STATS appop, which TrackingService grants at startup via the
 * on-device ADB. YouTube detection feeds [youtubeForeground]; hiding is opt-in
 * via WidgetPreferences.KEY_HIDE_ON_YOUTUBE.
 */
@Singleton
class CameraStateMonitor @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    private val _youtubeForeground = MutableStateFlow(false)
    val youtubeForeground: StateFlow<Boolean> = _youtubeForeground.asStateFlow()

    /**
     * Foreground package for the "hide in these apps" list and the home-only rule. Unlike [active]
     * it moves only once display 0 does not deny the package (#303): the cluster and projection
     * displays resume their own activities every few seconds, and UsageStats does not say where.
     */
    private val _foregroundPackage = MutableStateFlow<String?>(null)
    val foregroundPackage: StateFlow<String?> = _foregroundPackage.asStateFlow()

    /** Window-list answer for "is this package on display 0", null when it cannot be read. */
    internal var mainDisplayPresence: (String) -> Boolean? = { pkg ->
        SteeringWheelKeyService.instance?.let { ForegroundHintFilter.mainDisplayPresence(it, pkg) }
    }
    internal var clock: () -> Long = System::currentTimeMillis

    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    /** Wakes the poller immediately when the head unit screen turns back on (ACTION_SCREEN_ON). */
    fun onScreenWake() {
        wakeSignal.trySend(Unit)
    }

    // Tail-the-event-stream state: remember the most recent ACTIVITY_RESUMED
    // we have already consumed so each poll queries only the delta since then.
    // Survives polling ticks; reset by start(). On the very first poll
    // (lastEventTs == 0) we use a wider initial window so we catch a foreground
    // event that fired before TrackingService started — e.g. camera engaged
    // before BYDMate boot finishes.
    @Volatile private var lastForegroundPkg: String? = null
    @Volatile private var lastEventTs: Long = 0L

    // "package/class" -> whether it names an activity of that package. The same few windows
    // repeat all drive long, and the lookup is a PackageManager call on the a11y thread.
    private val activityClasses = ConcurrentHashMap<String, Boolean>()
    // Last ignored "package/class", so a popup firing on every gesture leaves one line per run.
    // a11y thread only.
    private var lastIgnoredHint: String? = null
    // Last package the trace named as the foreground. Unlike lastForegroundPkg it survives
    // stop()/start(), so a poller restart does not write the same app again.
    @Volatile private var lastTracedPkg: String? = null

    // Confirmed foreground, guarded by this. A package display 0 denies stays a candidate for
    // CONFIRM_WINDOW_MS: an app opening cold reports its activity before its window is listed.
    private var confirmedPkg: String? = null
    private var candidatePkg: String? = null
    private var candidateSrc: String? = null
    private var candidateDeadline = 0L
    // Bumped by every raw foreground change: a window read taken before it is stale even when the
    // package came back (A -> B -> A) while the read ran.
    private var foregroundRevision = 0
    // Packages already traced as not on the main screen: one line per run, not one per tick.
    private val tracedNotMain = mutableSetOf<String>()

    fun start() {
        if (job?.isActive == true) return
        // A poll in flight when stop() ran may have confirmed a package after the reset there.
        synchronized(this) {
            confirmedPkg = null
            candidatePkg = null
            tracedNotMain.clear()
        }
        lastForegroundPkg = null
        lastEventTs = 0L
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        job = s.launch {
            while (true) {
                if (powerManager?.isInteractive == false) {
                    withTimeoutOrNull(SCREEN_OFF_POLL_INTERVAL_MS) { wakeSignal.receive() }
                    continue
                }
                refreshForegroundPackage()
                recheckForegroundCandidate()
                // queryEvents is blocking; check we weren't cancelled mid-IO
                // before publishing. Stops a stale value from clobbering the
                // false set in stop().
                ensureActive()
                publish()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        scope?.cancel()
        scope = null
        _active.value = false
        _youtubeForeground.value = false
        _foregroundPackage.value = null
        synchronized(this) {
            confirmedPkg = null
            candidatePkg = null
            tracedNotMain.clear()
        }
        lastForegroundPkg = null
        lastEventTs = 0L
    }

    /**
     * Window-state hint from our accessibility service: the app that just took the screen, seen
     * the moment it happens instead of on the next poll. The poll stays the fallback (the service
     * can be off) and still wins whenever it brings a newer event.
     *
     * The event fires for any window of a package, not only an activity: an overlay, a dialog or a
     * popup (field log 28.09: the camera app's parking radar overlay read as the camera and hid
     * the widget). Only a [className] naming an activity of the package counts as a screen change.
     */
    fun onForegroundHint(packageName: String, className: String?, displayId: Int? = null) {
        if (packageName == context.packageName || packageName in HINT_IGNORED_PACKAGES) return
        if (packageName.contains(INPUT_METHOD_MARKER)) return
        if (!isActivityClass(context.packageManager, activityClasses, packageName, className)) {
            val key = "$packageName/$className"
            // Same dedup as the log line: a popup firing on every gesture is one event per run.
            if (key != lastIgnoredHint) {
                Trace.event(TraceArea.SCREEN, "hint-ignored", "pkg" to packageName, "class" to className)
                Log.i(TAG, "foreground hint ignored: $packageName class=$className (not an activity)")
            }
            lastIgnoredHint = key
            return
        }
        if (!acceptForeground(packageName, clock())) return
        // Before publish(): the widget reads it as the cause of the hide or show that follows.
        lastForegroundTraceId = Trace.event(TraceArea.SCREEN, "foreground", "pkg" to packageName,
            "class" to className, "src" to "a11y", "display" to (displayId ?: "unknown"))
        lastTracedPkg = packageName
        offerForeground(packageName, "a11y")
        publish()
        lastIgnoredHint = null
        Log.i(TAG, "foreground hint: $packageName class=$className (a11y)")
    }

    /**
     * Newest observation of the foreground wins. A hint is stamped with the moment it arrived, so
     * a UsageStats event older than it cannot undo it — and a genuinely newer poll event can.
     * Returns true when the foreground package changed.
     */
    @Synchronized
    internal fun acceptForeground(packageName: String, eventTs: Long): Boolean {
        if (eventTs < lastEventTs) return false
        val changed = packageName != lastForegroundPkg
        if (changed) foregroundRevision++
        lastForegroundPkg = packageName
        lastEventTs = eventTs
        return changed
    }

    /** A changed foreground is confirmed at once unless display 0 denies it. The window list is
     *  read outside the lock: it is a binder call, and the a11y thread waits here. */
    private fun offerForeground(pkg: String, src: String) {
        val revision = synchronized(this) { foregroundRevision }
        val accepted = ForegroundHintFilter.confirmsForeground(mainDisplayPresence(pkg))
        synchronized(this) {
            // A newer foreground arrived on the other thread while the list was read.
            if (revision != foregroundRevision || pkg != lastForegroundPkg) return
            if (accepted) {
                candidatePkg = null
                confirmedPkg = pkg
            } else {
                candidatePkg = pkg
                candidateSrc = src
                candidateDeadline = clock() + CONFIRM_WINDOW_MS
            }
        }
    }

    /** Every poll tick: a pending candidate is confirmed once seen on display 0, dropped after
     *  the deadline. An unconfirmed one never touches the published foreground. */
    internal fun recheckForegroundCandidate() {
        val (pkg, revision) = synchronized(this) { (candidatePkg ?: return) to foregroundRevision }
        val accepted = ForegroundHintFilter.confirmsForeground(mainDisplayPresence(pkg))
        synchronized(this) {
            // A newer foreground replaced the candidate while the list was read.
            if (revision != foregroundRevision || candidatePkg != pkg) return
            if (accepted) {
                candidatePkg = null
                confirmedPkg = pkg
                return
            }
            if (clock() < candidateDeadline) return
            candidatePkg = null
            if (tracedNotMain.add(pkg)) {
                Trace.event(TraceArea.SCREEN, "not-main", "pkg" to pkg, "src" to candidateSrc)
                Log.i(TAG, "foreground $pkg not on the main display ($candidateSrc): keeps $confirmedPkg")
            }
        }
    }

    internal fun publish() {
        // The camera surface may not be an a11y window: it follows the raw package, unconfirmed.
        _active.value = lastForegroundPkg == CAMERA_PACKAGE
        val confirmed = synchronized(this) { confirmedPkg }
        _youtubeForeground.value = isYoutubePackage(confirmed)
        _foregroundPackage.value = confirmed
    }

    private fun refreshForegroundPackage() {
        val now = System.currentTimeMillis()
        val beginTs = if (lastEventTs == 0L) now - INITIAL_LOOKBACK_MS else lastEventTs + 1
        try {
            val latest = latestResumed(usm, beginTs, now + 1)
            if (latest != null) onPolled(latest.first, latest.second)
            // No new events => keep prior foreground (camera still on, etc.).
            // Forward through start() ensures the very first call has lastEventTs=0,
            // forcing the wider window above.
            if (lastEventTs == 0L) lastEventTs = now
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "queryEvents failed: ${e.message}")
        }
    }

    /** The newest ACTIVITY_RESUMED a poll found; published by the caller. */
    internal fun onPolled(pkg: String, ts: Long) {
        if (!acceptForeground(pkg, ts)) return
        Log.i(TAG, "foreground: $pkg (poll)")
        // A restart of the poller forgets the foreground and re-reads the same app: not a change.
        if (pkg != lastTracedPkg) {
            lastForegroundTraceId = Trace.event(TraceArea.SCREEN, "foreground", "pkg" to pkg, "src" to "poll")
            lastTracedPkg = pkg
        }
        offerForeground(pkg, "poll")
    }

    companion object {
        private const val TAG = "CameraMonitor"

        /** Trace event of the last accepted foreground change: the cause of a widget hide or
         *  show that follows from it. Process-wide like the monitor itself. */
        @Volatile var lastForegroundTraceId = 0L
            private set
        private const val CAMERA_PACKAGE = "com.byd.avc"

        // A window-state event fires for the status bar shade and for the keyboard too; taking
        // those as "the foreground app" would hide the camera window over nothing.
        private val HINT_IGNORED_PACKAGES = setOf("com.android.systemui")
        private const val INPUT_METHOD_MARKER = "inputmethod"
        // 500 ms: the blind-spot PiP must drop within half a second of the native 360 view
        // taking the screen (#183 feedback: a 2 s lag reads as a bug). Each poll is a delta
        // UsageStats query since the last consumed event, so the extra ticks are cheap.
        private const val POLL_INTERVAL_MS = 500L
        // While the head unit screen is off, no foreground app switch is visible; sleep gently
        // instead of querying UsageStatsManager twice per second.
        private const val SCREEN_OFF_POLL_INTERVAL_MS = 5_000L
        // How long a package display 0 denies may take to show its window there (cold start).
        private const val CONFIRM_WINDOW_MS = 2_000L
        // First-poll window — wide enough to catch the camera ACTIVITY_RESUMED
        // that fired before our service even started (boot + immediate-reverse
        // scenario). Subsequent polls only fetch the delta since lastEventTs.
        private const val INITIAL_LOOKBACK_MS = 5L * 60_000L

        // Known YouTube clients for the "hide widget over YouTube" toggle. anddea.youtube is
        // the ReVanced build already preferred by the youtube automation action; extend the
        // list if the on-car client is missing from it.
        private val YOUTUBE_PACKAGES = setOf(
            "anddea.youtube",
            "com.google.android.youtube",
            "com.google.android.youtube.tv",
            "app.revanced.android.youtube",
            "app.rvx.android.youtube",
        )

        fun isYoutubePackage(pkg: String?): Boolean = pkg != null && pkg in YOUTUBE_PACKAGES

        /** Latest ACTIVITY_RESUMED (package, timestamp) in [beginTs, endTs], or null when there
         *  are no such events. Shared by the continuous poller and one-shot foreground checks
         *  (agent navigate verification). Caller handles exceptions. */
        fun latestResumed(usm: UsageStatsManager, beginTs: Long, endTs: Long): Pair<String, Long>? {
            val events = usm.queryEvents(beginTs, endTs)
            val ev = UsageEvents.Event()
            // Pick latest by timestamp, not by iteration order — Android's queryEvents is
            // documented to return chronological order, but relying on it would silently
            // break under future framework changes or vendor patches.
            var latestTs = -1L
            var latestPkg: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                if (ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED && ev.timeStamp > latestTs) {
                    latestTs = ev.timeStamp
                    latestPkg = ev.packageName
                }
            }
            return latestPkg?.let { it to latestTs }
        }
    }
}

private fun isActivityClass(
    pm: PackageManager,
    cache: ConcurrentHashMap<String, Boolean>,
    packageName: String,
    className: String?,
): Boolean {
    if (className.isNullOrBlank()) return false
    return cache.getOrPut("$packageName/$className") {
        try {
            pm.getActivityInfo(ComponentName(packageName, className), 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }
}
