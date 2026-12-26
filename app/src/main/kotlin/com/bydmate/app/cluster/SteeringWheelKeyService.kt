package com.bydmate.app.cluster

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.bydmate.app.data.autoservice.AdbRestorePreferencesImpl
import com.bydmate.app.data.autoservice.WifiDebuggingDialogAutoAllow
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.media.KnobPlayPause
import com.bydmate.app.navdata.NavA11yFeed
import com.bydmate.app.service.TrackingService
import com.bydmate.app.ui.widget.toggleSplitByUser
import com.bydmate.app.util.appLocalizedContext
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * False for a key that types text (digits, letters, punctuation, numpad): the a11y filter also
 * sees a hardware keyboard, and typed text must never reach the always-on trace journal.
 */
fun isTraceableKey(keyCode: Int): Boolean =
    keyCode !in 7..18 &&   // KEYCODE_0..KEYCODE_9, KEYCODE_STAR, KEYCODE_POUND
        keyCode !in 29..77 && // KEYCODE_A..KEYCODE_Z, KEYCODE_COMMA..KEYCODE_AT (SPACE, ENTER, DEL, TAB)
        keyCode !in 144..163 && // KEYCODE_NUMPAD_0..KEYCODE_NUMPAD_RIGHT_PAREN
        keyCode !in TEXT_KEYS_OUTSIDE_RANGES

/** KEYCODE_PLUS, KEYCODE_YEN, KEYCODE_RO: text keys that sit outside the blocks above. */
private val TEXT_KEYS_OUTSIDE_RANGES = setOf(81, 216, 217)

/**
 * Steering-wheel key filter for cluster projection. When the settings master switch
 * ([ClusterProjectionManager.KEY_MIRROR_ENABLED]) is ON, a short press of the configured trigger
 * button (keycode in [ClusterProjectionManager.KEY_TRIGGER_KEYCODE], default
 * [DEFAULT_TRIGGER_KEYCODE] = the right star) toggles Yandex Navi between the cluster and the centre
 * screen and is consumed; every other key (switch OFF, a non-trigger button, the right-star
 * long-press that opens the native action menu) passes through untouched. A separate switch
 * ([ClusterProjectionManager.KEY_KNOB_PLAY_PAUSE]) makes a volume-knob press play/pause the active
 * MediaSession instead of letting the firmware switch the audio source.
 *
 * Inert unless enabled in secure settings (self-enabled via the daemon when the switch turns on —
 * no Accessibility UI on DiLink) AND the settings switch is on, so it does nothing for users who
 * never opt in.
 */
@Suppress("TooManyFunctions") // the service callbacks, key handling and the Navigator window lookups
class SteeringWheelKeyService : AccessibilityService() {

    private var cachedEntryPoint: ClusterEntryPoint? = null
    // Start of the companion window of the key in capturedKey (isLearnCompanion, learnWindowAnchor).
    private var learnCaptureAtMs = 0L
    // The split key's toggle runs here; the start itself runs in SplitSessionManager's own scope.
    private val keyScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val splitKeyGuard = SplitKeyBusyGuard()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val doublePress = SteeringDoublePress()
    private val doublePressDeadlines = mutableMapOf<Int, PendingDoublePress>()
    private class PendingDoublePress(val runnable: Runnable, val keyId: Long)
    private val prefs: SharedPreferences by lazy {
        applicationContext.getSharedPreferences(ClusterProjectionManager.PREFS_NAME, Context.MODE_PRIVATE)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS  // 32
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        // Windows-aware reads: the Navigator projected to the instrument cluster lives on
        // display 2 and is invisible to rootInActiveWindow; these flags open getWindows()/
        // getWindowsOnAllDisplays(). Not-important views: some guidance widgets are marked
        // not-important-for-accessibility on the 2026 Navigator build (Codex fix 5).
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        serviceInfo = info
        instance = this
        isConnected = true
        Log.d(TAG, "connected; filtering steering-wheel keys")
        // Streak before markBound resets it: > 0 means this bind follows our own force-stop recovery.
        Trace.event(TraceArea.APP, "a11y-connected",
            "streak" to prefs.getInt(com.bydmate.app.service.A11yRecoveryGate.KEY_FAIL_STREAK, 0),
            "service_running" to TrackingService.isRunning.value)
        com.bydmate.app.service.A11yRecoveryGate.markBound(prefs)  // ends the Android 10 recovery streak
        // ADB restore: the wireless-debugging dialog may already be up from before this bind.
        WifiDebuggingDialogAutoAllow.onServiceConnected(this, applicationContext)
        // Android 10 (DiLink 3.0/4.0) a11y recovery: the daemon force-stops our package and the
        // framework re-binds this service, which brings the process back without TrackingService.
        // The daemon also broadcasts RECOVER_START, but this path does not depend on it. Idempotent
        // (startForegroundService on a running service is a no-op); gated so DiLink 5.x is untouched.
        if (android.os.Build.VERSION.SDK_INT <= 29 && !TrackingService.isRunning.value) {
            try {
                TrackingService.start(this, com.bydmate.app.service.AutostartTrace.TRIGGER_A11Y)
                Log.i(TAG, "a11y connected with TrackingService stopped: started it")
            } catch (e: Exception) {
                Log.w(TAG, "a11y connected: TrackingService start failed: ${e.message}")
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val isDown = event.action == KeyEvent.ACTION_DOWN
        val firstDown = isDown && event.repeatCount == 0
        if (firstDown) keyCounters.onPress(event.keyCode)
        learnVerdict(event, isDown)?.let { return it }
        // Voice check: runs after learn-mode, before star decision. Returns true only when voice is
        // enabled and the configured voice key is pressed (isDown). Non-voice keys fall through.
        val voicePrefs = applicationContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
        val voiceEnabled = voicePrefs.getBoolean(SettingsRepository.KEY_VOICE_ENABLED, false)
        val voiceKey = voicePrefs.getInt(SettingsRepository.KEY_VOICE_KEYCODE, DEFAULT_VOICE_KEYCODE)
        val voiceCompanions = voiceCompanionsFromCsv(
            voicePrefs.getString(SettingsRepository.KEY_VOICE_COMPANIONS, null))
        when (voiceDecision(event.keyCode, isDown, voiceEnabled, voiceKey, voiceCompanions)) {
            VoiceKeyDecision.TRIGGER -> {
                entryPoint().voiceController().onPttPressed()
                return traced(event, "voice")
            }
            // Swallow the matching key's UP edge too — otherwise it falls through to the
            // native BYD assistant, which owns the same hardware keycode (Finding 2). A DOWN
            // consumed here is a companion code of the same press, the only one traced.
            VoiceKeyDecision.CONSUME -> return traced(event, "voice_companion")
            VoiceKeyDecision.IGNORE -> {}
        }
        // Volume-knob press: runs before the star decision, own switch, default off. The key is
        // consumed whenever the feature is on — even when no MediaSession answers — because the
        // alternative is the firmware's source switch, which is exactly what the user turned this
        // on to avoid (pre-V1.6 firmware behaved the same: first controller or nothing).
        val knobEnabled = prefs.getBoolean(ClusterProjectionManager.KEY_KNOB_PLAY_PAUSE, false)
        when (knobDecision(event.keyCode, isDown, knobEnabled)) {
            KnobDecision.CONSUME_AND_PLAY_PAUSE -> {
                KnobPlayPause.dispatch(applicationContext)
                return traced(event, "play_pause")
            }
            KnobDecision.CONSUME -> return true
            KnobDecision.PASS_THROUGH -> {}
        }
        val enabled = prefs.getBoolean(ClusterProjectionManager.KEY_MIRROR_ENABLED, false)
        val trigger = prefs.getInt(ClusterProjectionManager.KEY_TRIGGER_KEYCODE, DEFAULT_TRIGGER_KEYCODE)
        return when (starDecision(event.keyCode, isDown, enabled, trigger)) {
            StarDecision.CONSUME_AND_TOGGLE -> {
                val ep = entryPoint()
                ClusterProjectionManager.toggle(applicationContext, ep.helperClient(), ep.helperBootstrap())
                traced(event, "cluster_toggle")
            }
            StarDecision.CONSUME -> true
            // Automation rules bound to a key run LAST: projection, voice, the knob and the split
            // key keep priority over a user assignment, and the settings UI warns about occupied keys.
            StarDecision.PASS_THROUGH -> splitKeyVerdict(event, isDown) ?: steeringAutomationVerdict(event, isDown, firstDown)
        }
    }

    /** Automation rules bound to a steering-wheel key (double-press keys or single-press keys). */
    private fun steeringAutomationVerdict(event: KeyEvent, isDown: Boolean, firstDown: Boolean): Boolean {
        if (TrackingService.steeringKeyHasDouble(event.keyCode)) {
            return handleDoublePressKey(event, firstDown)
        }
        return when (
            steeringKeyDecision(event.keyCode, isDown, TrackingService.steeringKeyAssigned(event.keyCode))
        ) {
            SteeringKeyDecision.FIRE -> {
                if (firstDown) keyCounters.onMatched()
                // The rules it runs trace their own lines, linked to this press by by=#id.
                val keyId = traceId(event, "automation")
                TrackingService.fireSteeringKey(event.keyCode, keyId) { matched ->
                    Log.i(TAG, "steering key ${event.keyCode}: $matched rule(s)")
                }
                true
            }
            SteeringKeyDecision.CONSUME -> true
            // Counted, not traced: the volume keys alone wrote hundreds of lines a day.
            SteeringKeyDecision.PASS_THROUGH -> {
                if (firstDown) keyCounters.onPassed()
                false
            }
        }
    }

    /**
     * Handles a key present in steeringKeyDoubleCodes (#451): every edge is consumed, only first
     * DOWN (repeatCount == 0) enters [SteeringDoublePress], PENDING schedules onDeadline on
     * [mainHandler], DOUBLE fires double rules and a passing deadline fires single rules.
     */
    private fun handleDoublePressKey(event: KeyEvent, firstDown: Boolean): Boolean {
        if (!firstDown) return true
        val keyCode = event.keyCode
        val atMs = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
        if (doublePress.onDeadline(keyCode, atMs)) {
            val prev = doublePressDeadlines.remove(keyCode)
            prev?.let { mainHandler.removeCallbacks(it.runnable) }
            fireSinglePressAtDeadline(keyCode, prev?.keyId ?: 0L)
        }
        val keyId = traceId(event, "automation")
        when (doublePress.onDown(keyCode, atMs)) {
            DoublePressVerdict.PENDING -> {
                Log.i(TAG, "steering key $keyCode: PENDING")
                doublePressDeadlines.remove(keyCode)?.let { mainHandler.removeCallbacks(it.runnable) }
                val deadline = Runnable {
                    doublePressDeadlines.remove(keyCode)
                    if (doublePress.onDeadline(keyCode, SystemClock.uptimeMillis())) {
                        if (learnMode) {
                            Log.i(TAG, "steering key $keyCode: single at deadline suppressed (learn mode)")
                        } else {
                            fireSinglePressAtDeadline(keyCode, keyId)
                        }
                    }
                }
                doublePressDeadlines[keyCode] = PendingDoublePress(deadline, keyId)
                mainHandler.postAtTime(deadline, atMs + SteeringDoublePress.WINDOW_MS)
            }
            DoublePressVerdict.DOUBLE -> {
                Log.i(TAG, "steering key $keyCode: DOUBLE")
                doublePressDeadlines.remove(keyCode)?.let { mainHandler.removeCallbacks(it.runnable) }
                keyCounters.onMatched()
                TrackingService.fireSteeringKey(keyCode, keyId, double = true) { matched ->
                    Log.i(TAG, "steering key $keyCode (double): $matched rule(s)")
                }
            }
        }
        return true
    }

    private fun fireSinglePressAtDeadline(keyCode: Int, keyId: Long) {
        Log.i(TAG, "steering key $keyCode: single at deadline")
        keyCounters.onMatched()
        TrackingService.fireSteeringKey(keyCode, keyId, double = false) { matched ->
            Log.i(TAG, "steering key $keyCode (single): $matched rule(s)")
        }
    }

    private fun clearDoublePressState() {
        doublePressDeadlines.values.forEach { mainHandler.removeCallbacks(it.runnable) }
        doublePressDeadlines.clear()
        doublePress.clear()
    }

    /** The split key: after voice, knob and projection, before the automation rules. Null = not it. */
    private fun splitKeyVerdict(event: KeyEvent, isDown: Boolean): Boolean? {
        val split = entryPoint().splitPreferences()
        return when (splitKeyDecision(event.keyCode, isDown, event.repeatCount,
            split.isFeatureEnabled(), split.getSteeringKeyCode(), split.getSteeringKeyCompanions())) {
            SplitKeyDecision.TOGGLE -> {
                val keyCode = event.keyCode
                keyScope.launch {
                    // A press while the previous start/exit still runs would decide on a stale state.
                    val ran = splitKeyGuard.runIfIdle {
                        toggleSplitByUser(applicationContext.appLocalizedContext(), fromWidget = false)
                    }
                    if (!ran) Log.i(TAG, "split key $keyCode: ignored, previous toggle still running")
                }
                traced(event, "split_toggle")
            }
            SplitKeyDecision.CONSUME -> true
            SplitKeyDecision.PASS_THROUGH -> null
        }
    }

    /** Learn mode and the companion window right after a capture; null when the key is not part
     *  of learning and the normal filter decides. */
    private fun learnVerdict(event: KeyEvent, isDown: Boolean): Boolean? {
        // A second keycode of the press just learned joins the capture and is swallowed. Checked
        // before learn mode: the dialog may have re-armed it already (occupied key), and the
        // companion must not become a capture of its own.
        // The capture lives in capturedKey, which the dialog clears on "again" and on closing:
        // outside the dialog there is no window and nothing is swallowed.
        val capture = capturedKey.value?.takeIf { it.assignable }
        if (capture != null) {
            if (isLearnCompanion(event.keyCode, isDown, capture.keyCode, learnCaptureAtMs, event.eventTime)) {
                capturedKey.value = capture.copy(companions = capture.companions + event.keyCode)
                return traced(event, "learn_companion")
            }
            learnCaptureAtMs = learnWindowAnchor(event.keyCode, capture.keyCode, learnCaptureAtMs, event.eventTime)
            if (learnCaptureSwallows(event.keyCode, capture.keyCode)) return true
        }
        if (!learnMode) return null
        return when (learnDecision(event.keyCode, isDown)) {
            LearnAction.CAPTURE -> {
                val result = CaptureResult(event.keyCode, assignable = true)
                capturedKey.value = result
                learnCaptureAtMs = event.eventTime
                learnMode = false  // got it; dialog moves to the confirm step
                traced(event, "learn")
            }
            LearnAction.REJECT -> {
                capturedKey.value = CaptureResult(event.keyCode, assignable = false)
                // stay in learn mode; dialog shows "can't assign", waits for another key
                traced(event, "learn_rejected")
            }
            LearnAction.CONSUME -> true
        }
    }

    /** Trace of a key press and what it did, once per press: only the first DOWN is written, so
     *  UP edges and auto-repeats (a held key, the volume knob) stay out of the journal, and keys that
     *  type text never are. Returns true: every traced key is consumed. */
    private fun traced(event: KeyEvent, action: String): Boolean {
        traceId(event, action)
        return true
    }

    /** [traced] that returns the event id (0 when nothing was written), for the rules a key fires. */
    private fun traceId(event: KeyEvent, action: String): Long =
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && isTraceableKey(event.keyCode)) {
            Trace.event(TraceArea.USER, "key", "code" to event.keyCode, "action" to action)
        } else {
            0L
        }

    private fun entryPoint(): ClusterEntryPoint =
        cachedEntryPoint ?: EntryPointAccessors
            .fromApplication(applicationContext, ClusterEntryPoint::class.java)
            .also { cachedEntryPoint = it }

    /** Root of the Navigator window wherever it lives: the active window, a minimized
     *  mini-window, or the instrument cluster (display 2, projection mode). The default window
     *  set is the guidance sources — the HUD's and the cluster mirror's view; the navigate flow
     *  widens it to NavPackages.NAVIGATE_A11Y_PACKAGES so its start button is found on Maps.me's
     *  route screen too. Caller must recycle the returned node. Null when no matching app has
     *  a window anywhere. */
    fun findNavigatorRoot(
        packages: Set<String> = com.bydmate.app.navdata.NavPackages.GUIDANCE_SOURCES,
    ): android.view.accessibility.AccessibilityNodeInfo? {
        val active = runCatching { rootInActiveWindow }.getOrNull()
        if (active != null) {
            if (active.packageName?.toString() in packages) return active
            @Suppress("DEPRECATION") runCatching { active.recycle() }
        }
        val windowList = allWindows() ?: return null
        for (window in windowList) {
            val root = runCatching { window.root }.getOrNull() ?: continue
            if (root.packageName?.toString() in packages) return root
            @Suppress("DEPRECATION") runCatching { root.recycle() }
        }
        return null
    }

    /** Roots of every window on all displays that belongs to the Navigator, for the no-guidance
     *  log; null when the window list cannot be read. Caller must recycle every returned node. */
    fun navigatorWindowRoots(): List<android.view.accessibility.AccessibilityNodeInfo>? {
        val windowList = allWindows() ?: return null
        return windowList.mapNotNull { window ->
            val root = runCatching { window.root }.getOrNull() ?: return@mapNotNull null
            val pkg = runCatching { root.packageName?.toString() }.getOrNull()
            if (pkg in com.bydmate.app.navdata.NavPackages.GUIDANCE_SOURCES) return@mapNotNull root
            @Suppress("DEPRECATION") runCatching { root.recycle() }
            null
        }
    }

    private fun allWindows(): List<android.view.accessibility.AccessibilityWindowInfo>? = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val byDisplay = windowsOnAllDisplays
            (0 until byDisplay.size()).flatMap { byDisplay.valueAt(it) }
        } else windows
    }.getOrNull()

    // Single volatile read when the HUD feature is off - see NavA11yFeed.enabled.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        NavA11yFeed.onEvent(this, event)
        // Whoever just took the MAIN screen, reported the moment it happens: the blind-spot
        // window has to be gone before the native 360 view is drawn, and the UsageStats poll is
        // half a second behind. Events from the cluster are dropped by the filter, and the poll
        // stays the fallback for everything the hints miss.
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (pkg != null && ForegroundHintFilter.allows(this, event, pkg)) {
                entryPoint().cameraStateMonitor().onForegroundHint(
                    pkg, event.className?.toString(), ForegroundHintFilter.eventDisplayId(event))
            }
            // ADB restore: the wireless-debugging dialog returns on every boot on a hotspot
            // (new BSSID each time), and nobody but us can press Allow before ADB is back.
            if (WifiDebuggingDialogAutoAllow.isDialog(event.packageName, event.className)) {
                WifiDebuggingDialogAutoAllow.onDialogShown(
                    this, applicationContext, event, AdbRestorePreferencesImpl(applicationContext).isEnabled(),
                    pkg = event.packageName, cls = event.className)
            }
        }
    }

    override fun onInterrupt() { /* no-op */ }

    // The framework letting go of the service is the other half of a11y-connected: without it a
    // dump showing a11y_connected=false next to an enabled setting has no moment to point at (#262).
    override fun onUnbind(intent: Intent?): Boolean {
        clearDoublePressState()
        instance = null
        isConnected = false
        Log.i(TAG, "unbound; star key filter inactive")
        Trace.event(TraceArea.APP, "a11y-unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearDoublePressState()
        instance = null
        isConnected = false
        keyScope.cancel()
        Trace.event(TraceArea.APP, "a11y-destroyed")
        super.onDestroy()
    }

    companion object {
        const val TAG = "SteeringWheelKeySvc"

        private val _connected = MutableStateFlow(false)

        /** Reactive connection state observed by settings status UI. */
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        /**
         * True liveness signal. Set when the framework actually binds + connects this service (the
         * only moment the key filter is live), cleared on unbind/destroy. The Secure-settings
         * enabled-list is NOT reliable across boot/wake, so the re-assert watchdog in TrackingService
         * gates on THIS first. Mirrors OpenBYD's SteeringWheelAccessibilityService.isConnected.
         */
        var isConnected: Boolean
            get() = _connected.value
            internal set(value) {
                _connected.value = value
            }

        /** Live service instance for on-demand window reads (NaviScreenReader). Set on
         *  connect, cleared on unbind/destroy - callers must handle null. */
        @Volatile
        var instance: SteeringWheelKeyService? = null
            private set

        /**
         * Learn mode: when true, the next steering-wheel key is captured into [capturedKey] instead
         * of toggling projection, and every key is consumed so its native action can't fire. Set by
         * the settings learn dialog; cleared by the service on CAPTURE or by the dialog on dismiss.
         */
        @Volatile
        var learnMode: Boolean = false

        /** Result of a learn-mode key press; the settings dialog (same process) collects this.
         *  [companions]: other keycodes the same press sent (see isLearnCompanion). */
        data class CaptureResult(val keyCode: Int, val assignable: Boolean, val companions: Set<Int> = emptySet())

        /** Last captured key while learning; null = nothing captured yet. */
        val capturedKey = MutableStateFlow<CaptureResult?>(null)

        /** Process-wide key counters, for the steering key dump section and the end snapshot. */
        val keyCounters = KeyCounters()
    }
}
