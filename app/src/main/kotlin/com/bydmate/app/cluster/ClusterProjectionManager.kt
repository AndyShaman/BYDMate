package com.bydmate.app.cluster

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Point
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import com.bydmate.app.R
import com.bydmate.app.util.appLocalizedContext
import com.bydmate.app.data.vehicle.FreeformLaunchResult
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.SplitTaskState
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.split.DisabledSplitPreferences
import com.bydmate.app.split.SplitFreeformVerdict
import com.bydmate.app.split.SplitPreferences
import com.bydmate.app.ui.overlay.OverlayNotificationManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The cluster surface one projection attempt targets, and how it was found.
 *
 * [appDisplay] is the app-uid [Display] whenever DisplayManager in our own process can see the
 * surface — the whole fleet so far (Leopard 3, Sea Lion 07, DiLink 5.1, UI7). It is null when only
 * the daemon could enumerate the display (#194: DiLink 4.0 whitelists DisplayManager per app and
 * answers our process with display 0 alone), and the branches that need a real [Display] — the
 * overlay and the VirtualDisplay pipeline behind it — are then unavailable.
 */
data class ClusterTarget(
    val displayId: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val appDisplay: Display?,
)

/**
 * Owns the cluster projection lifecycle. An overlay SurfaceView is placed on the
 * cluster display in the app process; its Surface backs a VirtualDisplay created
 * in the shell-uid daemon (Phase 1), onto which Navi's task is pinned.
 *
 * Mirrors OpenBYD ClusterOverlayManager but uses our suspend HelperClient instead
 * of ICarControl shell strings. Single in-memory instance — mode resets to OFF on
 * process death (acceptable for v1; persistence is a later concern).
 *
 * Concurrency: every setMode call runs under [mutex], so two fast polls can't
 * build overlapping overlays or clobber [remoteDisplayId]. The whole transition —
 * including the daemon's VirtualDisplay create + launchAndForce — runs inside the
 * lock, so a poll during an in-flight transition is queued, not dropped.
 *
 * State honesty: [currentMode] advances to the requested mode ONLY when the projection
 * fully succeeds (overlay up + VirtualDisplay created + Navi pinned). On ANY failure it
 * falls back to OFF and Navi is pulled back to the main display, so the in-memory mode
 * always matches what is actually on screen.
 *
 * Threading: WindowManager add/removeView run on Main; daemon calls are suspend
 * (HelperClient switches to IO internally).
 */
object ClusterProjectionManager {
    private const val TAG = "ClusterProjection"
    private const val DEFAULT_CLUSTER_DISPLAY_ID = 2          // Phase 0: fission display id
    private const val DEFAULT_CLUSTER_DENSITY_DPI = 320       // Phase 0: native Leopard 3 cluster density
    private const val VIRTUAL_DISPLAY_FLAGS = 322             // TRUSTED | OWN_CONTENT_ONLY | PRESENTATION (OpenBYD)
    private const val VD_FLAG_PUBLIC = 1                      // DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
    private const val VD_NAME = "BYDMate_Cluster_VD"
    private const val OVERLAY_TYPE = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY  // 2038, minSdk 29
    private const val OVERLAY_FLAGS = 264                     // FLAG_NOT_FOCUSABLE(8) | FLAG_LAYOUT_IN_SCREEN(256)
    private const val SURFACE_TIMEOUT_MS = 3000L              // give up if the overlay Surface never gets created
    // DiLink 3.0 activation: the VirtualDisplay shows up ~300 ms after sendInfo(35) on a healthy
    // car; byd-dashcast waits up to 20 s. 10 s covers a slow cold start without
    // leaving the driver looking at a stuck star press for too long.
    private const val ACTIVATION_DISPLAY_WAIT_MS = 10_000L
    private const val ACTIVATION_POLL_MS = 500L
    // #134: how long after a successful direct launch we keep watching the projected task, and
    // how often. The reported death happens a few seconds after the move, i.e. after the daemon
    // has already answered OK (see [armDirectDeathWatch]).
    private const val DIRECT_DEATH_CHECK_INTERVAL_MS = 2000L
    /** When the one post-projection check looks at the cluster. */
    private const val VERIFY_AFTER_MS = 3_000L
    private const val DIRECT_DEATH_CHECKS = 3
    /** How many times one projection puts its moved task back on the cluster before giving up. */
    private const val DIRECT_MOVE_RETURNS = 2

    const val PREFS_NAME = "cluster_projection"
    // Master enable for star-controlled projection (settings switch). Read by SteeringWheelKeyService.
    const val KEY_MIRROR_ENABLED = "mirror_enabled"
    // Read by SteeringWheelKeyService: volume-knob press = play/pause instead of source switch.
    const val KEY_KNOB_PLAY_PAUSE = "knob_play_pause"
    // Read by ClusterMusicBridge: mirror Yandex music onto the instrument's music card.
    const val KEY_CLUSTER_MUSIC_CARD = "cluster_music_card"
    // Steering-wheel keycode that toggles projection. Default = right star (DEFAULT_TRIGGER_KEYCODE).
    // Stored independently of the master switch so the choice survives turning the feature off.
    const val KEY_TRIGGER_KEYCODE = "trigger_keycode"
    // User-tunable window size, % of the cluster panel (MIN_PROJECTION_PCT..MAX, default = full).
    const val KEY_WIDTH_PCT = "width_pct"
    const val KEY_HEIGHT_PCT = "height_pct"
    // User-tunable window position within the free space (MIN_OFFSET_PCT..MAX, default = centered).
    const val KEY_OFFSET_X_PCT = "offset_x_pct"
    const val KEY_OFFSET_Y_PCT = "offset_y_pct"
    // User-tunable content scale: VirtualDisplay buffer size as the inverse % of the window
    // (MIN_SCALE_PCT..MAX, default 100 = 1:1). Tunes what the projected app renders INSIDE the
    // window — how big the UI is and how much map fits — independent of the window size/position.
    const val KEY_SCALE_PCT = "scale_pct"
    // App to project onto the cluster (default Yandex Navi). Label is cached only for the settings row.
    const val KEY_TARGET_PACKAGE = "target_package"
    const val KEY_TARGET_LABEL = "target_label"
    // Last VirtualDisplay id we created. Persisted so a fresh app process can release the display
    // a prior (dead) process left orphaned in the long-lived daemon, instead of leaking it.
    internal const val KEY_LAST_VD_ID = "last_vd_id"
    /** Wave P: power the cluster compositor automatically around projection (default ON). */
    const val KEY_AUTO_CONTAINER = "auto_container_enabled"
    /** Projection transport: direct freeform launch (default) vs legacy VirtualDisplay pipeline. */
    const val KEY_DIRECT_PROJECTION = "direct_projection_enabled"
    /** Render on the full-cluster projection surface ("..._0") instead of the default "..._1". */
    const val KEY_PREFER_FULL_DISPLAY = "cluster_prefer_full_display"
    /**
     * Set while the cluster display of this car is invisible to the app uid (#194), i.e. the
     * direct transport is not a choice but the only one that works. NOT a transport choice of the
     * user's: it never counts as one ([hasTransportChoice] ignores it), it is written by the
     * projection itself, and it is cleared the moment an app-uid lookup succeeds — so a firmware
     * update that opens the display up returns the car to its own setting.
     */
    internal const val KEY_DIRECT_FORCED = "cluster_direct_forced"
    // Set while the daemon has powered the cluster compositor up for our projection; cleared only
    // after a CONFIRMED power-down. Survives process death: when the car shuts off mid-projection
    // the off sequence (18 -> pause -> 0) never runs, the compositor reboots in projection mode
    // with nobody drawing, and the cluster stays black — recoverStaleCompositor() reads this at
    // service start to send the missing power-down.
    internal const val KEY_COMPOSITOR_POWERED = "compositor_powered_on"
    // BOOT_COUNT of the boot in which the DiLink 3.0 activation created the fission display the
    // app uid can see. Only then does the app-side lookup take a "fission"/"xdja" surface: on
    // DiLink 4 cars such a display exists without any activation and stays on the daemon-only path.
    private const val KEY_FISSION_ACTIVATED_BOOT = "cluster_fission_activated_boot"

    // Set when the freeform switch was rejected: enable_freeform_support is read once at boot,
    // so the settings screen shows a "reboot the car" hint until a direct attempt succeeds.
    const val KEY_FREEFORM_REBOOT_PENDING = "freeform_reboot_pending"
    // Set when split-screen is enabled and enable_freeform_support was 0 at the time (direct
    // projection was off). The flag is read once at boot, so freeform will become active only
    // after the next DiLink restart. Cleared when split is disabled.
    const val KEY_SPLIT_FREEFORM_REBOOT_PENDING = "split_freeform_reboot_pending"
    // Cluster display id while direct projection is active; persisted (like KEY_LAST_VD_ID) so
    // a fresh process after a crash can still restore windowing mode and drop the density
    // override on the next pull-back.
    const val KEY_DIRECT_DISPLAY_ID = "direct_display_id"

    // Per-package verdict "this app dies when the cluster display carries a non-native density"
    // (#121, 2GIS/Qt), learned from behaviour by the post-launch death watch — never a package
    // list. Stamped with [DENSITY_PROBE_GENERATION], not the versionCode: a verdict survives app
    // updates (an app that truly cannot take the density pays its probe deaths once), and only a
    // build that changes how the density is applied bumps the generation to re-probe everything.
    // Every key of the verdict (generation stamp, why) shares the prefix, so the wipe and the
    // backup exclusion cover them all.
    const val KEY_DENSITY_UNSAFE_PREFIX = "direct_density_unsafe_"
    const val KEY_DENSITY_UNSAFE_GENERATION = KEY_DENSITY_UNSAFE_PREFIX + "generation"
    private const val KEY_DENSITY_UNSAFE_WHY_PREFIX = KEY_DENSITY_UNSAFE_PREFIX + "why_"
    // 1: two-strike probe (3.19.6 latched on one loss and stamped the versionCode; those verdicts
    // are wiped once by the first read under this generation).
    // 2: a task moved off the cluster alive and freeform is no strike. Generation-1 verdicts whose
    // reason is a live task on another display ("fled") are dropped once, "died" ones are kept.
    const val DENSITY_PROBE_GENERATION = 2

    // WindowConfiguration windowing modes (android.app; hidden constants, stable since API 28).
    private const val WINDOWING_MODE_FULLSCREEN = 1
    private const val WINDOWING_MODE_FREEFORM = 5

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mutex = Mutex()

    @Volatile
    var currentMode: ClusterMode = ClusterMode.OFF
        private set

    /**
     * Split-screen feature preferences. Set by AppModule.provideSplitPreferences so the freeform
     * flag computation includes the split consumer. Defaults to the disabled no-op, which
     * keeps freeformFlagValue() byte-identical to the pre-split behavior.
     */
    @Volatile
    var splitPreferences: SplitPreferences = DisabledSplitPreferences

    /**
     * Called synchronously before [helper.launchFreeform] in the direct-projection path so
     * [SplitSessionManager] can arm a departure-grace window for the pane being transferred
     * (Q1 / F-1). Set by the DI container; null when split is not active.
     *
     * **Lock-order contract:** the caller ([tryDirectProjection]) holds [ClusterProjectionManager.mutex]
     * when it invokes this callback. The implementation ([SplitSessionManager.beginClusterSend])
     * is intentionally lock-free — it reads StateFlow.value and writes @Volatile fields without
     * acquiring [SplitSessionManager.mutex], so there is NO lock-order inversion here.
     * The inverse direction (SSM.mutex → CPM.mutex) exists in the watchdog path via
     * [applyCalibratedBoundsToTask]; that SSM → CPM direction is the ONLY permitted order.
     * NEVER acquire CPM.mutex from inside a callback that was called while already holding it.
     */
    @Volatile
    var onBeforeClusterSend: ((String) -> Unit)? = null

    /**
     * Called on every terminal VD failure (surface timeout, stale-VD release failure,
     * createVirtualDisplay failure, launchAndForce=false, or exception) where the task is
     * confirmed NOT on the cluster, releasing the departure grace armed by [onBeforeClusterSend]
     * early rather than waiting for the full [SplitSessionManager.DEPARTURE_GRACE_MS] backstop.
     * UNAVAILABLE and FAILED results from [tryDirectProjection] do NOT invoke this callback —
     * those paths fall through to the VD pipeline, so grace must remain active until the VD
     * pipeline itself terminates. Set by the DI container alongside [onBeforeClusterSend]; null
     * when split is not active.
     *
     * Same lock-order contract as [onBeforeClusterSend]: invoked while holding
     * [ClusterProjectionManager.mutex] — the implementation ([SplitSessionManager.endClusterSend])
     * must NOT acquire [SplitSessionManager.mutex].
     */
    @Volatile
    var onClusterSendFailed: ((String) -> Unit)? = null

    /** Why the last FULLSCREEN attempt failed, for honest voice answers; null after success/OFF.
     *  "daemon" = helper daemon unreachable (transient, retry later); anything else is a free-form
     *  reason for the log. */
    @Volatile var lastFailure: String? = null
        private set

    private var overlayView: View? = null

    /** Bumped every time the projection overlay view is (re)added to the cluster display.
     *  The blind-spot camera compares it between ticks: its windows share the display and
     *  the window type, so an overlay added after them covers them and they must re-attach. */
    @Volatile private var overlayEpochCounter: Int = 0
    fun overlayEpoch(): Int = overlayEpochCounter

    private var remoteDisplayId: Int = -1
    // Package actually pinned on the cluster (the one we launchAndForce'd). pullBackToMain tugs THIS
    // back, not the live settings target — the two differ when the user switches the projection app
    // mid-projection, and tugging the new target would strand the old app on the cluster.
    private var projectedPackage: String? = null
    /** Cluster display id while direct (freeform) projection is active; -1 otherwise. */
    private var directDisplayId = -1
    /**
     * True once THIS attempt asked the daemon to place a task on the cluster. An attempt that
     * fails before that (no cluster display, daemon unreachable, surface never arrived) left the
     * user's own navigator window exactly where it was — and since the Android 10 compat fix the
     * daemon reports that task, so a pullback would force a live user window fullscreen.
     */
    @Volatile private var placementAttempted = false
    /** #288: the projected task's state before the VD launch of this attempt, for [scheduleVerify]. */
    private var vdStartState: SplitTaskState? = null
    /**
     * [KEY_PREFER_FULL_DISPLAY] as read when the current projection session started. Pinned for
     * the session so a toggle flip mid-projection cannot make [swapToNewSize] resolve a different
     * surface than the one Navi sits on (bounds from one display applied to another). null = no
     * session; [resolveClusterDisplay] then reads the live preference.
     */
    private var sessionPreferFull: Boolean? = null
    /** Density override this process last sent for the cluster display: 0 = native (no override
     *  or reset), -1 = nothing sent yet. Diagnostics only. */
    @Volatile
    private var directDensityApplied: Int = -1

    /** Post-move liveness watch of the direct projection (#134); see [armDirectDeathWatch]. */
    private var directDeathWatchJob: Job? = null
    // PROJECT_MEDIA has no app-side query API (unlike SYSTEM_ALERT_WINDOW / canDrawOverlays),
    // so we grant both via the daemon once per process the first time we project.
    private var projectionPermissionsGranted = false
    private var clusterWidth: Int = 1280
    private var clusterHeight: Int = 480
    private var clusterDensityDpi: Int = 320

    /** True from the first step of a projection attempt until it has either published its
     *  overlay/direct display or failed. See [isProjectionActive]. */
    @Volatile
    private var projectionAttemptInProgress = false

    /**
     * Persistent transition journal for the diagnostic dump; installed on the first entry point
     * that carries a Context, so the deep helpers (createClusterVd, hideOverlay) can journal
     * without threading a Context through them. Null only before the first projection command
     * of the process — nothing inside a transition can run before that.
     */
    @Volatile
    private var journal: ClusterJournal? = null

    /**
     * Cluster frame of the platformized firmware (OTA V1.6); installed alongside [journal] because
     * it needs the same prefs the manager keeps its markers in. A no-op on every other firmware.
     */
    @Volatile
    private var frame: ClusterFrameUi7? = null

    // Synchronized: two entry points racing here would build two ClusterFrameUi7 instances, and
    // the loser's re-assert job would keep writing our frame back with nobody left to restore it.
    @Synchronized
    private fun installJournal(context: Context) {
        if (journal == null) {
            journal = ClusterJournal.shared(context)
        }
        if (frame == null) {
            frame = ClusterFrameUi7(
                prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                journal = ::log,
                scope = scope,
            )
        }
    }

    /**
     * The process-wide cluster frame, for the second owner (the blind-spot camera): a second
     * instance would race this one's re-assert job and outlive its restore.
     */
    internal fun frameFor(context: Context): ClusterFrameUi7 {
        installJournal(context.applicationContext)
        return requireNotNull(frame)
    }

    private fun log(payload: String) {
        journal?.append(payload)
        // The journal keeps 30 lines in prefs; the trace puts them on the shared timeline (#288).
        Trace.journal(TraceArea.CLUSTER, payload)
    }

    /** Live projection state for the diagnostic dump. Read lock-free, like [isProjectionActive]:
     *  the dump must not block behind an in-flight transition. */
    data class Diag(
        val mode: ClusterMode,
        val projectedPackage: String?,
        val vdDisplayId: Int,
        val directDisplayId: Int,
        val overlayAttached: Boolean,
        val attemptInProgress: Boolean,
        val lastFailure: String?,
        val directDensityDpi: Int,
    )

    fun diag(): Diag = Diag(
        mode = currentMode,
        projectedPackage = projectedPackage,
        vdDisplayId = remoteDisplayId,
        directDisplayId = directDisplayId,
        overlayAttached = overlayView != null,
        attemptInProgress = projectionAttemptInProgress,
        lastFailure = lastFailure,
        directDensityDpi = directDensityApplied,
    )

    /** Journal ring for the dump, oldest first; usable before any projection ran in this process. */
    fun journalLines(context: Context): List<String> = ClusterJournal.shared(context).lines()

    /**
     * True while something of ours is on the cluster: the VD overlay is attached, a direct
     * freeform session is live, or an attempt is in flight. Read lock-free, like [currentMode] —
     * the only consumer is the blind-spot pipeline, which asks before powering the cluster
     * compositor DOWN (it must not black out a running or starting projection). Taking [mutex]
     * here would block the 150 ms camera loop behind a whole projection attempt.
     */
    fun isProjectionActive(): Boolean =
        overlayView != null || directDisplayId != -1 || projectionAttemptInProgress

    /**
     * Drive the projection to [mode], serialized under [mutex]. Idempotent — a no-op when already
     * in [mode]. Auto-launch is delegated to the daemon's [launchAndForce] (it [launchApp]s Navi
     * when its task is absent), so a press with Navi closed launches it onto the cluster.
     * OFF always tears the projection down.
     *
     * [reason] identifies the caller in the journal (star key, voice agent, settings, split) —
     * a field dump about a cluster that changed on its own has to say who asked.
     */
    fun setMode(
        context: Context, mode: ClusterMode, helper: HelperClient, bootstrap: HelperBootstrap,
        reason: String = "unknown",
    ) {
        val appContext = context.applicationContext
        installJournal(appContext)
        scope.launch {
            mutex.withLock {
                if (mode == currentMode) {
                    log("setMode $mode: already in this mode (reason=$reason)")
                    return@withLock
                }
                Log.i(TAG, "setMode: $currentMode -> $mode")
                log("setMode $currentMode -> $mode (reason=$reason${moveContext(appContext, mode, helper)})")
                applyModeLocked(appContext, mode, helper, bootstrap)
            }
        }
    }

    /**
     * What the projection starts from (#288, #259): whether split is on and the windowing mode and
     * display of the navigator's task before it moves. Empty for OFF: one task read per press.
     */
    private suspend fun moveContext(context: Context, mode: ClusterMode, helper: HelperClient): String {
        if (mode != ClusterMode.FULLSCREEN) return ""
        val split = if (splitPreferences.isFeatureEnabled()) "on" else "off"
        val state = readTaskState(helper, targetPackage(context))
        val task = if (state == null || state.taskId <= 0) "navi_wm=none"
                   else "navi_wm=${state.windowingMode} navi_display=${state.displayId}"
        return " split=$split $task"
    }

    /**
     * One look at a VirtualDisplay projection [VERIFY_AFTER_MS] after it went active (#288: the
     * journal says active, the cluster stays dark): where the projected task really is and in
     * which windowing mode. Skipped when the projection already ended or changed hands. A direct
     * projection gets the same line from its death watch's first read (no read of its own).
     *
     * #288: a projection that started from a native split pane ([before]) gets the same
     * [splitPlacementFailure] check here as right after the launch — an app that restarts on the
     * move (2GIS) is on the VD at the immediate check and gone a moment later — and ends the same
     * honest way: OFF, pulled back. Any other start keeps the verify a log line.
     */
    private fun scheduleVerify(context: Context, helper: HelperClient, pkg: String?, vdId: Int, before: SplitTaskState?) {
        val target = pkg ?: return
        scope.launch {
            delay(VERIFY_AFTER_MS)
            if (currentMode != ClusterMode.FULLSCREEN || projectedPackage != target) return@launch
            val state = readTaskState(helper, target)
            log(verifyLine(VERIFY_AFTER_MS, "vd=$vdId", state))
            val splitMiss = splitPlacementFailure(before, state, vdId) ?: return@launch
            mutex.withLock {
                // The projection may have ended or moved to another VD while the read ran.
                if (currentMode != ClusterMode.FULLSCREEN || projectedPackage != target ||
                    remoteDisplayId != vdId
                ) return@withLock
                Log.e(TAG, "verify found the task off the VD ($splitMiss)")
                log("verify: task not on vd=$vdId pkg=$target $splitMiss")
                onClusterSendFailed?.invoke(target)
                hideOverlay(helper)
                failProjectionLocked(context, helper, "projection")
            }
        }
    }

    /** One task read; null when the daemon could not answer. */
    private suspend fun readTaskState(helper: HelperClient, pkg: String): SplitTaskState? =
        runCatching { helper.getTaskState(pkg) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()

    private fun verifyLine(afterMs: Long, where: String, state: SplitTaskState?): String {
        val task = when {
            state == null -> "task=unknown"
            state.taskId <= 0 -> "task=none"
            else -> "task_display=${state.displayId} wm=${state.windowingMode}"
        }
        val split = if (splitPreferences.isFeatureEnabled()) "on" else "off"
        return "verify after_ms=$afterMs $where $task overlay=${overlayView != null} split=$split"
    }

    /**
     * Steering-wheel toggle: flip projection приборка ↔ центр. Reads [currentMode] (success-honest —
     * a failed FULLSCREEN stays OFF, so the next press retries) and drives [setMode] to the other
     * state. Safe from the a11y key thread: setMode hops to [scope] and serializes under [mutex].
     */
    fun toggle(context: Context, helper: HelperClient, bootstrap: HelperBootstrap) =
        setMode(context, nextMode(currentMode), helper, bootstrap, reason = "star_key")

    /**
     * Applies the user's calibrated cluster window bounds to [taskId] on [taskDisplayId].
     *
     * Called ONCE by SplitSessionManager when a split pane's task departs to the cluster display
     * via the native "show on cluster" button (Task M). No-ops unless [taskDisplayId] is actually
     * a cluster projection surface.
     *
     * Why not resolveClusterDisplay: resolveClusterDisplay applies the user's "Full cluster
     * screen" preference and picks ONE of possibly several "XDJAScreenProjection_N" surfaces by
     * that preference — but the native button decides which surface the task lands on
     * independently of the preference. On a firmware with two projection surfaces, if the native
     * button moves the task to a surface other than the one the preference points at, comparing
     * [taskDisplayId] against resolveClusterDisplay's pick would falsely no-op and never apply
     * calibration. Instead this function looks up [taskDisplayId] directly and classifies it as a
     * cluster surface by name ("XDJAScreenProjection"), falling back to [DEFAULT_CLUSTER_DISPLAY_ID]
     * only when no display carries that name at all — mirroring resolveClusterDisplay's own
     * fallback. Geometry is computed from THAT display's real size, so each surface gets bounds
     * matched to its own resolution. Taking [mutex] here is safe under the established lock order:
     * this function is called from [SplitSessionManager]'s watchdog (already holding SSM.mutex)
     * via the [applyCalibratedBounds] lambda, so the acquisition order is SSM.mutex → CPM.mutex —
     * the only permitted direction (see [onBeforeClusterSend] KDoc for the full cycle analysis).
     *
     * Density is explicitly out of scope: the native mechanism owns the cluster display when this
     * is called, and a density change is a car-visible side effect outside the split session.
     * Fail-soft: any daemon error is swallowed — the departure is already done.
     */
    /**
     * Returns true when calibration succeeded or was not applicable (early-exit paths);
     * false when [helper.setTaskBounds] returned false (IPC failure). The false return
     * signals [SplitSessionManager] to retry on the next watchdog tick (D-1-R1).
     */
    suspend fun applyCalibratedBoundsToTask(taskId: Int, taskDisplayId: Int, context: Context, helper: HelperClient): Boolean {
        if (taskDisplayId <= 0) return true
        return mutex.withLock {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display = dm.getDisplay(taskDisplayId)
            val hasNamedProjectionDisplay = dm.displays.any {
                it.name.contains("XDJAScreenProjection", ignoreCase = true)
            }
            val isClusterSurface = display != null && (
                display.name.contains("XDJAScreenProjection", ignoreCase = true) ||
                    (!hasNamedProjectionDisplay && taskDisplayId == DEFAULT_CLUSTER_DISPLAY_ID)
            )
            if (!isClusterSurface) return@withLock true
            val point = Point()
            @Suppress("DEPRECATION") display!!.getRealSize(point)
            val (widthPct, heightPct) = readSizePct(context)
            val (offsetXPct, offsetYPct) = readOffsetPct(context)
            val geo = geometryFor(
                ClusterMode.FULLSCREEN, point.x, point.y,
                widthPct, heightPct, offsetXPct, offsetYPct,
            ) ?: return@withLock true
            val b = freeformBounds(geo)
            // D-1-R1: propagate the IPC result — false means the daemon rejected the call.
            // Other exceptions (CancellationException re-thrown; unknown exceptions = false).
            val ok = runCatching { helper.setTaskBounds(taskId, b[0], b[1], b[2], b[3]) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrDefault(false)
            Log.i(TAG, "applyCalibratedBoundsToTask: task=$taskId display=$taskDisplayId " +
                "name=\"${display.name}\" ${point.x}x${point.y} bounds=[${b[0]},${b[1]},${b[2]},${b[3]}] ok=$ok")
            ok
        }
    }

    /**
     * Ends the running projection when it is the one holding [pkg] on the cluster (W6-F1 FIX-B).
     *
     * Called by [SplitSessionManager] when a split session is starting and [pkg]'s task is found on
     * a non-main display. Without this the split path would force-stop the app out from under a live
     * projection, leaving this manager reporting [ClusterMode.FULLSCREEN] with nothing on the
     * cluster (overlay still attached, VirtualDisplay still alive, density override still applied).
     *
     * Runs the ordinary [applyModeLocked] OFF sequence — pull-back, overlay teardown, VD release,
     * density reset, markers, compositor power-down — no separate teardown logic exists here.
     *
     * Returns true when a projection of [pkg] was torn down, false when there is nothing to do
     * (mode already OFF, or the projection belongs to another package — e.g. Navi projecting while
     * a different app is being placed into a pane).
     *
     * **Lock order:** the caller holds [SplitSessionManager.mutex] and this function takes
     * [mutex] — the sanctioned SSM → CPM direction, identical to the watchdog's
     * [applyCalibratedBoundsToTask] path. Never invoke it from a callback that already holds
     * [mutex] (see [onBeforeClusterSend] KDoc for the full cycle analysis).
     */
    suspend fun endProjectionForPkg(
        pkg: String, context: Context, helper: HelperClient, bootstrap: HelperBootstrap,
    ): Boolean = mutex.withLock {
        installJournal(context)
        if (currentMode == ClusterMode.OFF || projectedPackage != pkg) return@withLock false
        Log.i(TAG, "endProjectionForPkg: $pkg is on the cluster — ending projection before the split launch")
        log("setMode $currentMode -> OFF (reason=split_takeover pkg=$pkg)")
        applyModeLocked(context.applicationContext, ClusterMode.OFF, helper, bootstrap)
        true
    }

    /**
     * Self-enable our steering-wheel accessibility service via the daemon, so star control works on
     * a clean install with NO ADB (DiLink has no a11y settings UI). Called when the user turns the
     * settings switch on. [bootstrap] starts the daemon first if it is not up yet; the daemon op is
     * idempotent (force re-bind of our own Secure-settings entry, never clobbering other apps).
     */
    fun enableStarControl(helper: HelperClient, bootstrap: HelperBootstrap) {
        scope.launch {
            if (!bootstrap.ensureRunning()) {
                Log.e(TAG, "helper daemon not running; cannot self-enable a11y"); return@launch
            }
            val ok = helper.enableAccessibilityService()
            Log.i(TAG, "enableStarControl: a11y enabled=$ok")
        }
    }

    /**
     * Arms [KEY_SPLIT_FREEFORM_REBOOT_PENDING] when [splitEnabled] is true and direct projection
     * is off (meaning enable_freeform_support was 0 before the split toggle fired). Called by the
     * settings toggle so the UI can show a "reboot required" hint. No-op when direct projection is
     * already on — freeform is already active, no reboot needed. No-op when [splitEnabled] is false
     * (call [clearSplitRebootHint] instead when disabling split).
     */
    fun armSplitRebootHintIfNeeded(context: Context, splitEnabled: Boolean) {
        if (!splitEnabled) return
        if (effectiveDirect(context)) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SPLIT_FREEFORM_REBOOT_PENDING, true).apply()
    }

    /**
     * Clears [KEY_SPLIT_FREEFORM_REBOOT_PENDING]; called when the split feature is disabled.
     * Disarming ends the reboot-and-retry cycle, so the verdict's seen-marker goes with it —
     * see [SplitFreeformVerdict.clearSeenMarker].
     */
    fun clearSplitRebootHint(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_SPLIT_FREEFORM_REBOOT_PENDING, false).apply()
        SplitFreeformVerdict.clearSeenMarker(prefs)
    }

    /**
     * Persists the main cluster-projection switch. Enabling self-enables the a11y key filter so
     * star control works without ADB; on an Extended-only car (#194, no transport chip to switch
     * back to factory), toggling projection off also clears any pending reboot hint and restores
     * Settings.Global enable_freeform_support (unless split still needs it), and toggling back on
     * re-aligns it.
     */
    fun setMirrorEnabled(
        context: Context, enabled: Boolean, helper: HelperClient, bootstrap: HelperBootstrap,
    ) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val forced = readDirectForced(appContext)
        val edit = prefs.edit().putBoolean(KEY_MIRROR_ENABLED, enabled)
        if (!enabled && forced) edit.putBoolean(KEY_FREEFORM_REBOOT_PENDING, false)
        edit.apply()
        if (!enabled && forced) SplitFreeformVerdict.clearSeenMarker(prefs)
        if (enabled) enableStarControl(helper, bootstrap)
        if (forced) realignFreeformFlag(appContext, helper, bootstrap, force = true)
    }

    /**
     * Persists the projection transport and immediately aligns Settings.Global
     * enable_freeform_support with it (1 = direct, 0 = VD/factory). The flag is read once at
     * boot, so the system-side effect lands on the next DiLink reboot; the projection pipeline
     * follows the preference on the next star press (same "next press" semantics as the target
     * app picker). VD also clears the direct-mode reboot hint — it is meaningless while the
     * direct path is disabled.
     */
    fun setDirectProjectionEnabled(
        context: Context, enabled: Boolean, helper: HelperClient, bootstrap: HelperBootstrap,
    ) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val edit = prefs.edit().putBoolean(KEY_DIRECT_PROJECTION, enabled)
        if (!enabled) edit.putBoolean(KEY_FREEFORM_REBOOT_PENDING, false)
        edit.apply()
        // Disarming the hint ends the reboot-and-retry cycle the verdict measures.
        if (!enabled) SplitFreeformVerdict.clearSeenMarker(prefs)
        scope.launch {
            if (!bootstrap.ensureRunning()) {
                Log.e(TAG, "helper daemon not running; freeform flag not updated"); return@launch
            }
            // Linearized against project(): waits for any in-flight projection attempt and
            // re-reads the pref inside the lock, so a flip issued mid-attempt cannot be
            // overwritten by that attempt's stale value.
            val ok = alignFreeformFlag(appContext, helper)
            Log.i(TAG, "projection transport flip: direct=$enabled, freeform flag write ok=$ok")
        }
    }

    /**
     * Linearized freeform-flag writer: takes the same [mutex] that serializes project(), and
     * re-reads the transport pref INSIDE the lock. A flip issued while a projection attempt
     * is in flight thus converges: the attempt writes its (possibly stale) value first, this
     * write follows with the freshest pref, and the last write wins in Settings.Global.
     * Must not be called while already holding [mutex].
     */
    internal suspend fun alignFreeformFlag(context: Context, helper: HelperClient): Boolean =
        mutex.withLock {
            runCatching {
                helper.putGlobalSetting(
                    "enable_freeform_support",
                    freeformFlagValue(effectiveDirect(context), splitPreferences.isFreeformSplitInUse()))
            }.getOrDefault(false)
        }

    /** Test seam: runs [block] while holding the projection mutex, so unit tests can pin a
     *  deterministic interleaving of [alignFreeformFlag] against an in-flight attempt. */
    internal suspend fun <T> withProjectionLock(block: suspend () -> T): T =
        mutex.withLock { block() }

    /**
     * Apply the size currently saved in prefs to the live projection (size-slider change). No-op
     * unless we are actively projecting FULLSCREEN — when OFF the new size is picked up on the next
     * star press, since [project] reads the size prefs fresh. When projecting, [swapToNewSize] does
     * an in-place make-before-break resize so Navi never bounces to the main screen; only if that
     * fails do we fall back to a full (visibly bouncing) rebuild. Serialized under [mutex].
     */
    fun reproject(context: Context, helper: HelperClient, bootstrap: HelperBootstrap) {
        val appContext = context.applicationContext
        installJournal(appContext)
        scope.launch {
            mutex.withLock {
                if (currentMode != ClusterMode.FULLSCREEN) return@withLock
                Log.i(TAG, "reproject: in-place resize")
                if (!swapToNewSize(appContext, helper, bootstrap)) {
                    Log.w(TAG, "in-place resize failed; rebuilding projection")
                    log("resize failed; rebuilding projection (reason=settings)")
                    applyModeLocked(appContext, ClusterMode.FULLSCREEN, helper, bootstrap)
                }
            }
        }
    }

    /**
     * Resize the live projection without dropping Navi back to the main screen. Stands up a fresh
     * overlay + VirtualDisplay at the saved size and moves Navi straight onto it, THEN releases the
     * old overlay + VirtualDisplay. Relocating a task to another display is fine, but *removing* a
     * task's only display is what bounces it to the main screen — so by moving Navi onto the new
     * cluster display before releasing the old one, the cluster just redraws at the new size.
     *
     * Caller holds [mutex]. Returns false ONLY when state is left uncertain (Navi may have moved
     * onto a released display) so [reproject] does a clean rebuild; on the benign failures (new
     * overlay/VD never came up) it returns true and leaves the existing projection running untouched.
     */
    private suspend fun swapToNewSize(
        context: Context, helper: HelperClient, bootstrap: HelperBootstrap,
    ): Boolean {
        if (!bootstrap.ensureRunning()) return true        // daemon gone; keep what's on screen
        if (directDisplayId != -1) {
            // Direct mode: no overlay/VD to rebuild — retarget the freeform window in place.
            // The target is resolved for its side effects (cluster W/H/dpi); the resize itself
            // addresses the live task, so the daemon-only case needs no Display here either.
            resolveClusterTarget(context, helper) ?: return true
            val (widthPct, heightPct) = readSizePct(context)
            val (offsetXPct, offsetYPct) = readOffsetPct(context)
            val geo = geometryFor(
                ClusterMode.FULLSCREEN, clusterWidth, clusterHeight,
                widthPct, heightPct, offsetXPct, offsetYPct,
            ) ?: return true
            // Bounds only: the density that carries the scale is set BEFORE a launch, never under
            // the live window (#121), so a scale edit lands on the next send to the cluster.
            val scalePct = readScalePct(context)
            val dpi = directDensityLabel(directDensityFor(scalePct))
            val taskId = helper.getTaskId(projectedPackage ?: targetPackage(context)) ?: return true
            val b = freeformBounds(geo)
            helper.setTaskBounds(taskId, b[0], b[1], b[2], b[3])
            Log.i(TAG, "resize (direct): bounds=[${b[0]},${b[1]},${b[2]},${b[3]}] " +
                "scale=$scalePct% dpi=$dpi (applies on next send to cluster)")
            log("resize direct: task=$taskId bounds=[${b[0]},${b[1]},${b[2]},${b[3]}] " +
                "scale=$scalePct% dpi=$dpi (applies on next send to cluster)")
            return true
        }
        val oldOverlay = overlayView ?: return true
        val oldVdId = remoteDisplayId
        // The overlay needs a real Display; a live overlay means the app uid has one.
        val display = resolveClusterTarget(context, helper)?.appDisplay ?: return true
        val (widthPct, heightPct) = readSizePct(context)
        val (offsetXPct, offsetYPct) = readOffsetPct(context)
        val geo = geometryFor(
            ClusterMode.FULLSCREEN, clusterWidth, clusterHeight, widthPct, heightPct, offsetXPct, offsetYPct,
        ) ?: return true
        val scalePct = readScalePct(context)
        val plan = renderPlanFor(geo, clusterDensityDpi, scalePct)

        // addOverlayAndAwaitSurface points overlayView at the NEW container; oldOverlay keeps the old
        // one so we can drop it after Navi has moved. remoteDisplayId is untouched until we commit.
        val surface = try {
            withTimeoutOrNull(SURFACE_TIMEOUT_MS) {
                addOverlayAndAwaitSurface(context, display, geo, plan, helper)
            }
        } catch (e: Exception) {
            Log.e(TAG, "resize: new overlay threw: ${e.message}"); null
        }
        if (surface == null) {
            Log.e(TAG, "resize: new overlay Surface not ready; keeping current size")
            discardNewOverlayKeepOld(oldOverlay); return true
        }
        val newVdId = createClusterVd(helper, plan, surface)
        if (newVdId == null) {
            Log.e(TAG, "resize: createVirtualDisplay failed; keeping current size")
            discardNewOverlayKeepOld(oldOverlay); return true
        }
        val pkg = targetPackage(context)
        if (!helper.launchAndForce(pkg, newVdId, plan.bufferWidth, plan.bufferHeight)) {
            // Navi may already have been moved onto newVd; release it and let the caller rebuild.
            Log.e(TAG, "resize: launchAndForce failed")
            helper.releaseVirtualDisplay(newVdId)
            discardNewOverlayKeepOld(oldOverlay); return false
        }
        // New projection holds Navi. Commit the new id, then drop the old overlay + VirtualDisplay.
        remoteDisplayId = newVdId
        saveLastVdId(context, newVdId)
        projectedPackage = pkg
        if (oldVdId != -1) helper.releaseVirtualDisplay(oldVdId)
        removeOverlayView(oldOverlay)
        Log.i(TAG, "resize: swapped to ${geo.width}x${geo.height} (vd $oldVdId -> $newVdId)")
        log("resize vd: window ${geo.width}x${geo.height} buffer ${plan.bufferWidth}x${plan.bufferHeight} " +
            "dpi=${plan.densityDpi} (native) scale=$scalePct% (vd $oldVdId -> $newVdId)")
        return true
    }

    /**
     * Failed-resize cleanup: remove the half-built NEW overlay and restore [overlayView] to the
     * still-running old projection, so nothing leaks and the surfaceDestroyed guard keeps matching.
     */
    private suspend fun discardNewOverlayKeepOld(oldOverlay: View) {
        val newOverlay = overlayView
        overlayView = oldOverlay
        if (newOverlay != null && newOverlay !== oldOverlay) removeOverlayView(newOverlay)
    }

    /** Remove an overlay container from its display's WindowManager (main thread, never throws). */
    private suspend fun removeOverlayView(view: View) {
        withContext(Dispatchers.Main) {
            try {
                (view.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(view)
            } catch (e: Exception) {
                Log.w(TAG, "removeView failed: ${e.message}")
            }
        }
    }

    /** Saved window size as (widthPct, heightPct); defaults to a full-screen window. */
    private fun readSizePct(context: Context): Pair<Int, Int> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_WIDTH_PCT, MAX_PROJECTION_PCT) to
            prefs.getInt(KEY_HEIGHT_PCT, MAX_PROJECTION_PCT)
    }

    /** Saved window position as (offsetXPct, offsetYPct); defaults to centered. */
    private fun readOffsetPct(context: Context): Pair<Int, Int> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_OFFSET_X_PCT, CENTER_OFFSET_PCT) to
            prefs.getInt(KEY_OFFSET_Y_PCT, CENTER_OFFSET_PCT)
    }

    /** Saved content scale %; the default reproduces native rendering. */
    private fun readScalePct(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_SCALE_PCT, DEFAULT_SCALE_PCT)

    /**
     * One-time 3.6.x migration: the transport default flips to factory/VD, but users who
     * already ran a direct projection keep freeform — their prefs carry direct-only markers
     * (KEY_FREEFORM_REBOOT_PENDING and KEY_DIRECT_DISPLAY_ID, the only two keys exclusive to
     * the direct pipeline). KEY_COMPOSITOR_POWERED is deliberately NOT consulted: it is written
     * on both transports (auto-container block in project()), so consulting it would falsely
     * migrate a passive user who ever projected via the factory/VD path. Prefs-only and
     * idempotent: once KEY_DIRECT_PROJECTION exists (explicitly chosen or migrated) this
     * is a no-op. No daemon traffic.
     */
    internal fun migrateDirectPrefIfNeeded(prefs: SharedPreferences) {
        if (prefs.contains(KEY_DIRECT_PROJECTION)) return
        // KEY_COMPOSITOR_POWERED is deliberately NOT consulted: it is written on both
        // transports, so it would falsely migrate a passive user who projected via VD.
        val projectedDirect = prefs.contains(KEY_FREEFORM_REBOOT_PENDING) ||
            prefs.contains(KEY_DIRECT_DISPLAY_ID)
        if (projectedDirect) prefs.edit().putBoolean(KEY_DIRECT_PROJECTION, true).apply()
    }

    /** Transport pref as consumers must see it: runs the one-time migration first. */
    fun isDirectProjectionEnabled(context: Context): Boolean = readDirectEnabled(context)

    /** #194: this car's cluster display is reachable only through the daemon (see [KEY_DIRECT_FORCED]). */
    private fun readDirectForced(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DIRECT_FORCED, false)

    /** [readDirectForced] for the settings row, which shows the forced case instead of a choice. */
    fun isDirectForced(context: Context): Boolean = readDirectForced(context)

    /**
     * The transport the projection will actually use: the user's choice, or direct regardless of
     * it when this car has no other option (#194) — unless the driver turned the main projection
     * switch off, which on an Extended-only car is the only way to release enable_freeform_support.
     * Every writer of enable_freeform_support asks THIS, not the raw preference — otherwise the
     * boot-time realignment would put the flag back to 0 on a DiLink 4.0 whose owner picked
     * "factory", and the next ignition cycle would have no freeform to place the window with.
     * [hasTransportChoice] deliberately keeps reading the raw preference: the marker is a property
     * of the car, not a user decision (the settings row shows it as a fact, not as a selected chip).
     */
    private fun effectiveDirect(context: Context): Boolean {
        if (readDirectForced(context)) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean(KEY_MIRROR_ENABLED, true)
        }
        return readDirectEnabled(context)
    }

    /** Records whether this car's cluster display is app-uid visible; see [KEY_DIRECT_FORCED]. */
    private fun setDirectForced(context: Context, forced: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_DIRECT_FORCED, false) == forced) return
        prefs.edit().putBoolean(KEY_DIRECT_FORCED, forced).apply()
        log("direct transport forced marker -> $forced")
    }

    /** True when the user asked for the full-cluster projection surface ("..._0"). */
    fun isPreferFullDisplay(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PREFER_FULL_DISPLAY, false)

    /** Stores the display preference; it takes effect at the next projection start. */
    fun setPreferFullDisplay(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PREFER_FULL_DISPLAY, enabled).apply()
        Log.i(TAG, "prefer full display -> $enabled")
    }

    /** True when the user ever made an explicit transport choice (UI chip or migration).
     *  The system freeform flag is managed ONLY for these users; a passive user's flag is
     *  never touched — it may be owned by a third-party projection app. */
    private fun hasTransportChoice(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        migrateDirectPrefIfNeeded(prefs)
        return prefs.contains(KEY_DIRECT_PROJECTION)
    }

    /** Projection transport chosen in settings: true = direct freeform, false = VD (default). */
    private fun readDirectEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        migrateDirectPrefIfNeeded(prefs)
        // Factory (VD) is the default: a fresh install must not require the system
        // freeform flag. The extended transport is opt-in via the settings chip.
        return prefs.getBoolean(KEY_DIRECT_PROJECTION, false)
    }

    /** Package to project — user-selectable in settings, defaults to Yandex Navi. */
    private fun targetPackage(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TARGET_PACKAGE, NAVI_PACKAGE) ?: NAVI_PACKAGE

    /** Wave P setting: the app may drive the cluster compositor (projection AND blind-spot camera). */
    fun autoContainerEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CONTAINER, true)

    /** Persist the user's chosen trigger keycode (from the learn-button dialog). */
    fun setTriggerKeyCode(context: Context, keyCode: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_TRIGGER_KEYCODE, keyCode).apply()
    }

    /** Remember the last VirtualDisplay id so a future process can release it if we die holding it. */
    private fun saveLastVdId(context: Context, id: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LAST_VD_ID, id).apply()
    }

    /**
     * Release a cluster display a prior process orphaned in the long-lived daemon. No-op when none
     * was recorded or the id is already gone (the daemon only releases displays in its own map).
     */
    private suspend fun releaseOrphanedDisplay(context: Context, helper: HelperClient) {
        val orphan = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_LAST_VD_ID, -1)
        if (orphan != -1) {
            Log.i(TAG, "releasing orphaned VirtualDisplay id=$orphan from a prior session")
            helper.releaseVirtualDisplay(orphan)
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().remove(KEY_LAST_VD_ID).apply()
        }
    }

    /** Caller MUST hold [mutex]. Sets currentMode = mode only on full success, else OFF. */
    private suspend fun applyModeLocked(
        context: Context, mode: ClusterMode, helper: HelperClient, bootstrap: HelperBootstrap,
    ) {
        // Every mode transition makes a pending post-move recovery obsolete: an OFF must not be
        // followed by a relaunch onto a cluster we just gave up, and a re-projection arms its own
        // watch below. cancel() without join — this runs while holding [mutex], which the watch
        // takes for each check (a join would deadlock).
        directDeathWatchJob?.cancel()
        directDeathWatchJob = null
        when (mode) {
            ClusterMode.OFF -> {
                pullBackToMain(context, helper, focus = true)
                hideOverlay(helper)
                projectedPackage = null
                sessionPreferFull = null
                currentMode = ClusterMode.OFF
                lastFailure = null
                frame?.restore(helper, ClusterFrameUi7.Owner.PROJECTION)
                if (autoContainerEnabled(context)) powerDownCompositor(context, helper)
            }
            ClusterMode.FULLSCREEN -> {
                // Marks the window where the compositor is already powered up but overlayView /
                // directDisplayId are not set yet, so [isProjectionActive] cannot answer "false"
                // to anyone deciding whether to power the compositor down.
                projectionAttemptInProgress = true
                val failure = try {
                    project(context, mode, helper, bootstrap)
                } finally {
                    projectionAttemptInProgress = false
                }
                if (failure == null) {
                    currentMode = mode
                    lastFailure = null
                    log("projection active: pkg=$projectedPackage " +
                        if (directDisplayId != -1) "direct display=$directDisplayId"
                        else "vd=$remoteDisplayId")
                    if (directDisplayId == -1) {
                        scheduleVerify(context, helper, projectedPackage, remoteDisplayId, vdStartState)
                    }
                } else {
                    // project() already tore down the overlay/VD on its failure paths.
                    failProjectionLocked(context, helper, failure)
                }
            }
        }
    }

    /**
     * Caller MUST hold [mutex]. Keeps the state honest after a failed projection: the projected
     * app back on the main screen (fullscreen, through [pullBackToMain]) and the mode OFF. Does
     * not touch [directDeathWatchJob], so the watch can end its own projection through here.
     */
    private suspend fun failProjectionLocked(context: Context, helper: HelperClient, failure: String) {
        Log.e(TAG, "projection failed; falling back to OFF")
        log("projection failed ($failure); falling back to OFF")
        pullBackToMain(context, helper, focus = true)
        projectedPackage = null
        sessionPreferFull = null
        currentMode = ClusterMode.OFF
        lastFailure = failure
        frame?.restore(helper, ClusterFrameUi7.Owner.PROJECTION)
        if (autoContainerEnabled(context)) powerDownCompositor(context, helper)
    }

    /**
     * #194 order: on a firmware whose cluster display is invisible to the app uid the compositor
     * is powered up only AFTER the task is confirmed on it. Everywhere else the power-up leads the
     * placement (see [project]) because a failed placement still falls back to the overlay/VD
     * pipeline; here there is no fallback, and a 16 sent for a placement that then failed would
     * leave the cluster in projection mode with nothing drawing on it.
     *
     * Same write-ahead marker contract as the leading power-up: committed BEFORE the call, so a
     * power cut in between still leaves the boot recovery something to heal from, and a failed
     * commit skips the power-up.
     */
    private suspend fun powerUpCompositorAfterPlacement(context: Context, helper: HelperClient) {
        @Suppress("ApplySharedPref")
        val markerWritten = withContext(Dispatchers.IO) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_COMPOSITOR_POWERED, true).commit()
        }
        if (!markerWritten) {
            log("compositor marker not persisted; power-up after placement skipped")
            return
        }
        val up = runCatching { helper.setClusterContainerMode(true) }.getOrDefault(false)
        log("compositor power-up after placement ok=$up")
    }

    /**
     * Wave P: 18 -> pause -> 0 powers the compositor back down. The daemon runs the whole
     * sequence in one transaction, so the 1s pause never blocks this coroutine's caller.
     * The marker is cleared only on a CONFIRMED power-down — a failed call keeps it so the
     * next service start retries via [recoverStaleCompositor].
     */
    private suspend fun powerDownCompositor(context: Context, helper: HelperClient) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // #85/#62: no marker = we never powered the compositor up (e.g. projection aborted
        // on a car with no cluster display) - sending the down sequence would be a fresh
        // ИПЦ write to a cluster we never touched.
        if (!prefs.getBoolean(KEY_COMPOSITOR_POWERED, false)) return
        val off = runCatching { helper.setClusterContainerMode(false) }.getOrDefault(false)
        if (off) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_COMPOSITOR_POWERED, false).apply()
        } else {
            Log.w(TAG, "compositor power-down not confirmed; keeping marker for recovery")
            log("compositor power-down not confirmed; marker kept")
        }
    }

    /**
     * One-shot recovery at service start: if a prior process (or the whole head unit) died while
     * the compositor was powered up for projection, the off sequence never ran and the cluster
     * boots BLACK — the compositor sits in projection mode with nobody drawing. Sends the missing
     * power-down and clears the marker. No-op when a projection is live in THIS process (it owns
     * the compositor), when no marker is set, or when auto-container is off.
     *
     * Also restores the platformized firmware's cluster frame ([ClusterFrameUi7.recoverStale]) left
     * behind by the same kind of death; it carries its own marker and is skipped independently.
     */
    fun recoverStaleCompositor(context: Context, helper: HelperClient, bootstrap: HelperBootstrap) {
        val appContext = context.applicationContext
        installJournal(appContext)
        scope.launch {
            mutex.withLock {
                val marker = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(KEY_COMPOSITOR_POWERED, false)
                val compositorStale =
                    shouldRecoverCompositor(marker, currentMode, autoContainerEnabled(appContext))
                // Same class of recovery, own marker: the UI7 cluster frame must be put back even
                // when auto-container is off, and it has nothing to put back on any firmware but
                // the platformized one — so no other car reaches ensureRunning() through this.
                val frameStale = frame?.hasStalePair() == true
                if (!compositorStale && !frameStale) return@withLock
                if (!bootstrap.ensureRunning()) {
                    val stale = listOfNotNull(
                        "compositor".takeIf { compositorStale },
                        "ui7 frame".takeIf { frameStale },
                    ).joinToString("+")
                    Log.w(TAG, "recoverStaleCompositor: daemon unreachable; keeping $stale marker for next start")
                    return@withLock
                }
                if (frameStale) frame?.recoverStale(helper)
                if (compositorStale) {
                    Log.i(TAG, "recoverStaleCompositor: powering down compositor left on by a prior session")
                    log("recovery: compositor power-down (marker from a prior session)")
                    powerDownCompositor(appContext, helper)
                }
            }
        }
    }

    /**
     * Crash recovery inside project(): a persisted marker with no live member means a prior
     * process died mid-direct-mode and its density override may still be active on the cluster
     * display. Drop the override BEFORE resolveClusterDisplay() reads metrics, or it would be
     * absorbed as the native base density and compound on every crash -> re-project cycle
     * (320 -> 230 -> 165 -> ...). The marker is intentionally NOT cleared here — the stranded
     * task is not reclaimed on this path (tryDirectProjection is about to re-adopt it), so the
     * marker must survive until a confirmed reclaim (pullBackToMain / recoverStaleDirectTask).
     * A set marker also keeps density absorption suppressed, so the base safely falls back to
     * last-known / 320 default.
     */
    private suspend fun recoverStaleDirectDensity(context: Context, helper: HelperClient) {
        if (directDisplayId != -1) return  // live session owns the override
        val staleId = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_DIRECT_DISPLAY_ID, -1)
        if (staleId == -1) return
        // The stranded task is still ON that display: resetting now is the live Configuration
        // change of #121, and tryDirectProjection is about to re-adopt the task rather than
        // relaunch it, so it leaves the density as is too. The marker stays set either way, so
        // density absorption remains suppressed and the base does not compound.
        val strandedHere = runCatching { helper.getTaskState(targetPackage(context)) }
            .getOrNull()?.let { it.taskId > 0 && it.displayId == staleId } == true
        if (strandedHere) {
            log("direct: stale density kept, task still on display $staleId")
            return
        }
        if (runCatching { helper.setDisplayDensity(staleId, 0) }.getOrNull()?.ok != true) {
            Log.w(TAG, "recoverStaleDirectDensity: reset failed on display $staleId")
        } else {
            directDensityApplied = 0
        }
    }

    /**
     * One-shot recovery at service start (sibling of [recoverStaleCompositor]): if a prior
     * process died while direct projection was active, the navigator task survives as a
     * freeform window on the (now unwatched) cluster display — invisible everywhere, and an
     * explicit setMode(OFF) is dropped as idempotent because currentMode is already OFF.
     * Resets the density override and pulls the task back to the main display fullscreen,
     * without focusing it (this runs at boot). Marker cleared only when BOTH the density
     * reset and the task reclaim are confirmed (or the task is gone). No-op when a
     * projection is live in THIS process or no marker is set.
     */
    fun recoverStaleDirectTask(context: Context, helper: HelperClient, bootstrap: HelperBootstrap) {
        val appContext = context.applicationContext
        installJournal(appContext)
        scope.launch {
            mutex.withLock {
                val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val staleId = prefs.getInt(KEY_DIRECT_DISPLAY_ID, -1)
                if (!shouldRecoverDirectTask(staleId, currentMode)) return@withLock
                if (!bootstrap.ensureRunning()) {
                    Log.w(TAG, "recoverStaleDirectTask: daemon unreachable; keeping marker for next start")
                    return@withLock
                }
                Log.i(TAG, "recoverStaleDirectTask: pulling back task left in direct mode by a prior session")
                val taskId = helper.getTaskId(targetPackage(appContext))
                var modeOk = false
                var moveOk = false
                // Same already-home guard as pullBackToMain: since the Android 10 compat fix the
                // daemon reports the user's own navigator task here too, and a task already
                // fullscreen on the main display is a completed reclaim, not something to restore.
                val homeState = if (taskId != null) helper.getTaskState(targetPackage(appContext)) else null
                val alreadyHome = homeState != null && homeState.taskId == taskId &&
                    homeState.displayId == 0 && homeState.windowingMode == WINDOWING_MODE_FULLSCREEN
                if (alreadyHome) {
                    modeOk = true
                    moveOk = true
                    log("recovery: task=$taskId already home (display 0, fullscreen), nothing to restore")
                } else if (taskId != null) {
                    modeOk = helper.setTaskWindowingMode(taskId, WINDOWING_MODE_FULLSCREEN)
                    // Same compat-path handling as pullBackToMain: a changed task id means the
                    // daemon relaunched the task fullscreen on the main display already.
                    val relaunchedId = if (modeOk) helper.getTaskId(targetPackage(appContext)) else null
                    if (relaunchedId != null && relaunchedId != taskId) {
                        moveOk = true
                        log("recovery: task recreated by setMode: $taskId -> $relaunchedId")
                    } else {
                        // Same light-path readback as pullBackToMain: a task already on the main
                        // display must not be moved again (AOSP 12 throws), or the marker would
                        // survive and this recovery would run at every service start.
                        val state = if (modeOk) helper.getTaskState(targetPackage(appContext)) else null
                        if (state != null && state.taskId == taskId && state.displayId == 0) {
                            moveOk = true
                            log("recovery: light path, task=$taskId already on display 0")
                        } else {
                            moveOk = helper.moveTaskToDisplay(taskId, 0)
                        }
                        helper.setTaskBounds(taskId, 0, 0, 0, 0)  // cosmetic; not gating the marker
                    }
                }
                // Density LAST and only on a confirmed reclaim, as in pullBackToMain (#121): the
                // stranded task leaves the cluster display first, so the override is never dropped
                // under a live window; a failed reclaim keeps both the override and the marker.
                val reclaimed = taskId == null || moveOk
                val reset = if (reclaimed) {
                    runCatching { helper.setDisplayDensity(staleId, 0) }.getOrNull()
                } else null
                val resetOk = reset?.ok == true
                if (resetOk) directDensityApplied = 0
                if (reclaimed) log("recovery: density reset ok=$resetOk display=$staleId " +
                    "readback=[${reset?.readback.orEmpty()}]")
                else log("recovery: density reset skipped, task still on display $staleId")
                if (shouldClearDirectMarker(resetOk, taskId != null, modeOk, moveOk)) {
                    prefs.edit().putInt(KEY_DIRECT_DISPLAY_ID, -1).apply()
                    log("recovery: direct task reclaimed from display $staleId")
                } else {
                    Log.w(TAG, "recoverStaleDirectTask: recovery incomplete " +
                        "(reset=$resetOk task=${taskId != null} mode=$modeOk move=$moveOk); keeping marker for next start")
                    log("recovery: direct task reclaim incomplete " +
                        "(reset=$resetOk task=${taskId != null} mode=$modeOk move=$moveOk); marker kept")
                }
            }
        }
    }

    /**
     * One-shot at service start, sibling of [recoverStaleCompositor]: with the VD/factory
     * transport chosen, re-asserts enable_freeform_support=0. Heals a flip whose daemon write
     * failed (daemon down at flip) and cars whose cluster display never resolves, where the
     * in-project() write is unreachable (Song / DiLink 3-4). Deliberately writes NOTHING for
     * the direct pref: arming the system flag belongs to an explicit projection attempt, not
     * to boot - never-projecting users keep a system untouched by BYDMate.
     * Passive users (no explicit transport choice, no migration markers) are skipped entirely —
     * their system flag may belong to a third-party app and is never BYDMate's to manage.
     *
     * @param force When true, bypasses the passive-user and direct-only guards. Pass true for
     *              an explicit user action (e.g. disabling split in settings) so the flag is
     *              written even when no projection transport has been chosen.
     */
    fun realignFreeformFlag(
        context: Context,
        helper: HelperClient,
        bootstrap: HelperBootstrap,
        force: Boolean = false,
    ) {
        val appContext = context.applicationContext
        scope.launch {
            val splitInUse = splitPreferences.isFreeformSplitInUse()
            // Skip drivers with no explicit transport choice — their flag may be owned by a
            // third-party app, and for a split user SplitSessionManager writes 1 at the split
            // start. An Extended-only car (#194) with projection turned off is included so boot
            // realignment heals a toggle-off write that missed the daemon. [force] bypasses this
            // guard for explicit user toggle actions.
            val forcedOff = readDirectForced(appContext) &&
                !appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(KEY_MIRROR_ENABLED, true)
            if (!force && !hasTransportChoice(appContext) && !forcedOff) return@launch
            // When direct is chosen (and split is off), the flag is already 1 from project().
            // Only VD/factory transport and the split consumer need this boot-time realignment.
            if (!force && effectiveDirect(appContext) && !splitInUse) return@launch
            if (!bootstrap.ensureRunning()) {
                Log.w(TAG, "realignFreeformFlag: daemon unreachable; retrying next service start")
                return@launch
            }
            val ok = alignFreeformFlag(appContext, helper)
            Log.i(TAG, "realignFreeformFlag: freeform flag write ok=$ok (split=$splitInUse, force=$force)")
        }
    }

    /** Returns null only when the overlay is up, the VirtualDisplay exists, and Navi is pinned;
     *  otherwise a failure reason ("daemon" = helper daemon unreachable, "projection" = anything
     *  else) so [applyModeLocked] can report an honest [lastFailure]. */
    private suspend fun project(
        context: Context, mode: ClusterMode, helper: HelperClient, bootstrap: HelperBootstrap,
    ): String? {
        placementAttempted = false
        if (!bootstrap.ensureRunning()) {
            Log.e(TAG, "helper daemon not running; aborting projection")
            log("abort: helper daemon not running")
            return "daemon"
        }
        recoverStaleDirectDensity(context, helper)
        // Pin the display preference for this session (see [sessionPreferFull]).
        sessionPreferFull = isPreferFullDisplay(context)
        // VD/factory transport: return the freeform flag to 0 BEFORE any display-dependent
        // branch. On cars whose cluster display never resolves (Song, DiLink 3-4) project()
        // exits below, so a later write never runs there - exactly the population the
        // factory restore exists for. Direct mode keeps its byte-identical call order: its
        // write stays in the direct-first block below.
        // effectiveDirect, not the raw pref: on a car whose cluster is daemon-only (#194) the
        // factory restore must not zero the flag the placement depends on — see [effectiveDirect].
        // Identical to the raw pref everywhere the app uid can see the cluster display.
        val directTransport = effectiveDirect(context)
        if (!directTransport && hasTransportChoice(context)) runCatching {
            helper.putGlobalSetting(
                "enable_freeform_support",
                freeformFlagValue(directTransport, splitPreferences.isFreeformSplitInUse()))
        }
        // #85/#62: resolve the display BEFORE any compositor ИПЦ write. Song family /
        // DiLink 3-4 expose no projection display; powering the compositor up there painted
        // a black rectangle on the cluster that survived until reboot. Local read-only
        // DisplayManager query - hoisting it does not reorder any daemon call on cars
        // that do have the display.
        // DiLink 3.0 (1-for-2 fission): the cluster display does not exist until it is asked
        // for; activateClusterDisplay() creates it and returns null everywhere else.
        // Activation only when the daemon confirmed there is no cluster display: a failed
        // inventory read says nothing about the car and must not power the compositor up.
        var activatedThisAttempt = false
        val lookup = lookupClusterTarget(context, helper)
        val target = lookup.target
            ?: (if (lookup.daemonConfirmedAbsent) activateClusterDisplay(context, helper) else null)
                ?.also { activatedThisAttempt = true }
            ?: run {
            // Failure-path parity with the pre-hoist order: a live overlay (reproject on a
            // display that vanished mid-session) must not survive a failed attempt. No-op on
            // cars without a cluster display - overlayView is always null there.
            if (overlayView != null) hideOverlay(helper)
            Log.e(TAG, "cluster display not found")
            log("abort: cluster display not found")
            // #182: ask the daemon for a read-only snapshot of the firmware's display stack on
            // every abort. No gate here on purpose: the user usually retries right after turning
            // log recording on (which wipes logcat), and the daemon rate-limits the collection
            // itself, replaying its cached block otherwise. Collection only, unreachable on cars
            // where the display resolves.
            run {
                val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                val appDisplays = dm.displays.joinToString { "${it.displayId}:\"${it.name}\"" }
                log("cluster diag: app displays=$appDisplays; asking daemon for snapshot")
                Log.i(TAG, "cluster diag requested; app displays=$appDisplays")
                runCatching { helper.logClusterDisplayDiag() }
            }
            // Tell the driver explicitly when this car has no cluster output display (#478).
            withContext(Dispatchers.Main) {
                runCatching {
                    Toast.makeText(context, R.string.cluster_no_display_for_output, Toast.LENGTH_LONG).show()
                }
            }
            return "projection"
        }
        // #194: a display only the daemon can see has no app-uid [Display] behind it, so the
        // overlay — and with it the whole VirtualDisplay pipeline — cannot be built. The transport
        // is then direct regardless of the settings chip: it is the only one that works there.
        val daemonOnly = target.appDisplay == null
        val direct = directTransport || daemonOnly
        log("transport=${if (direct) "direct" else "vd"} display=${target.displayId} " +
            "\"${target.name}\" ${clusterWidth}x$clusterHeight dpi=$clusterDensityDpi " +
            "prefer_full=$sessionPreferFull")
        if (daemonOnly) log("transport=direct (forced: display invisible to app uid)")
        // The compositor power-up moves BELOW the placement in the daemon-only case (see the
        // direct block): with no overlay to fall back on, a 16 sent before a placement that then
        // fails would leave the cluster in projection mode with nobody drawing on it.
        if (activatedThisAttempt) {
            // The activation itself sent 16 (and wrote the compositor marker): a second power-up
            // would only re-send the same command to a compositor already in projection mode.
            log("compositor power-up skipped (sent by the activation)")
        } else if (autoContainerEnabled(context) && !daemonOnly) {
            // Wave P: power the cluster compositor up before projecting; replaces the manual
            // "star key -> Navi mode" step. Fail-soft: projection proceeds even if this call
            // fails (the compositor may already be on). The marker is persisted even on failure —
            // compositor state is then unknown, and an extra recovery power-down against an
            // already-off compositor is harmless. Write-ahead mirrors KEY_DIRECT_DISPLAY_ID:
            // commit() on Dispatchers.IO, not apply() — a hard power-cut between the power-up
            // call and an async flush would lose the marker, and the marker-gated boot recovery
            // would never send the healing power-down. A failed commit voids that guarantee —
            // skip the power-up (the compositor may already be on, same fail-soft contract).
            @Suppress("ApplySharedPref")
            val markerWritten = withContext(Dispatchers.IO) {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_COMPOSITOR_POWERED, true).commit()
            }
            if (markerWritten) {
                val up = runCatching { helper.setClusterContainerMode(true) }.getOrDefault(false)
                log("compositor power-up ok=$up")
            } else {
                log("compositor marker not persisted; power-up skipped")
            }
        }
        if (overlayView != null) hideOverlay(helper)  // defensive: never stack overlays
        if (daemonOnly) {
            // No overlay is ever built on this path, so a missing SYSTEM_ALERT_WINDOW must not
            // abort the one transport the car has.
            log("overlay permission check skipped (direct-only)")
        } else if (!ensureOverlayPermission(context, helper)) {
            Log.e(TAG, "overlay permission unavailable; aborting projection")
            log("abort: SYSTEM_ALERT_WINDOW unavailable")
            return "projection"
        }
        val (widthPct, heightPct) = readSizePct(context)
        val (offsetXPct, offsetYPct) = readOffsetPct(context)
        val geo = geometryFor(
            mode, clusterWidth, clusterHeight, widthPct, heightPct, offsetXPct, offsetYPct,
        ) ?: return "projection"
        val scalePct = readScalePct(context)
        val plan = renderPlanFor(geo, clusterDensityDpi, scalePct)

        // Direct mode first (2026-07-15, validated on-car): Navi runs ON the cluster display
        // itself, so the a11y feed (voice agent / HUD) can read it — a private VirtualDisplay
        // is invisible to accessibility and this firmware rejects PUBLIC VDs. Release any VD a
        // prior process orphaned first — the direct path never reaches the VD-path cleanup
        // below. Falls through to the VD pipeline when freeform is not active yet (flag needs
        // one reboot) or anything fails. Skip orphan release when a live member handle is
        // present — it is our own VD retry handle, not an orphan.
        //
        // The freeform flag is re-asserted on EVERY direct attempt: the framework reads it
        // once at boot, so a direct write arms the NEXT ignition cycle even when this attempt
        // still falls back. The VD counterpart write happens above, before the
        // display-dependent branches.
        if (direct) {
            runCatching {
                helper.putGlobalSetting(
                    "enable_freeform_support",
                    freeformFlagValue(direct, splitPreferences.isFreeformSplitInUse()))
            }
            if (remoteDisplayId == -1) releaseOrphanedDisplay(context, helper)
            if (tryDirectProjection(context, helper, target, geo, plan)) {
                // #194: the compositor is powered up only now, with the task already placed —
                // the opposite order of the rest of the fleet, where the overlay/VD fallback
                // still covers a failed placement (see the auto-container block above).
                if (daemonOnly && autoContainerEnabled(context) && !activatedThisAttempt) {
                    powerUpCompositorAfterPlacement(context, helper)
                }
                // Platformized firmware only: open the cluster's Map frame now that something of
                // ours is actually on it. Fail-soft — a projection is never failed by the frame.
                frame?.apply(helper, ClusterFrameUi7.Owner.PROJECTION)
                return null
            }
        }
        if (daemonOnly) {
            // The VD pipeline below needs an app-uid Display for its overlay; there is none.
            Log.e(TAG, "direct projection failed and no VD fallback on this firmware")
            log("direct failed and no VD fallback on this firmware (display invisible to app uid)")
            onClusterSendFailed?.invoke(targetPackage(context))
            return "projection"
        }

        // F-1 fix (Round 8): hoist pkg so all VD terminal failure paths can call onClusterSendFailed.
        // Grace was armed by onBeforeClusterSend in tryDirectProjection (direct=true path) and must
        // be released on every path where the task is confirmed NOT on the cluster. On success (null)
        // the watchdog's departed-branch resolves grace via the normal departure detection flow.
        // Grace is armed on every path that reaches here: direct=true fires onBeforeClusterSend
        // inside tryDirectProjection; direct=false (VD-only) fires the re-arm six lines below (line
        // 835). Safety: terminal VD failures call endClusterSend to release grace early; the
        // DEPARTURE_GRACE_MS backstop bounds the suppression in case a terminal is missed; and a
        // successful VD projection is resolved normally by the watchdog's departed-branch detection.
        val pkg = targetPackage(context)
        // F-1 fix (Round 9 / NEW-8-1): re-arm departure grace at VD-path entry. The full worst-case
        // VD pipeline (surface 3s + release stale VD ~2s + createVd ~2s + launchAndForce up to
        // FORCE_TIMEOUT_MS=15s) can easily exceed DEPARTURE_GRACE_MS. beginClusterSend is
        // idempotent (overwrites deadline, no-op outside an active session), so calling it here and
        // again just before launchAndForce is always safe. The first re-arm covers surface→createVd;
        // the second re-arm covers the launchAndForce window specifically.
        onBeforeClusterSend?.invoke(pkg)
        // The daemon-only case returned above, so the app uid has a Display for the overlay here.
        val display = target.appDisplay ?: run {
            log("abort: no app-uid display for the VD pipeline")
            return "projection"
        }
        val failure = try {
            val surface = withTimeoutOrNull(SURFACE_TIMEOUT_MS) {
                addOverlayAndAwaitSurface(context, display, geo, plan, helper)
            }
            if (surface == null) {
                Log.e(TAG, "overlay Surface not ready within ${SURFACE_TIMEOUT_MS}ms")
                log("vd: overlay Surface not ready within ${SURFACE_TIMEOUT_MS}ms")
                onClusterSendFailed?.invoke(pkg)
                hideOverlay(helper); return "projection"
            }
            // Release a stale VD (a prior release that failed) before overwriting the id. If it
            // fails AGAIN, abort rather than dropping the only handle — otherwise the daemon-side
            // VirtualDisplay leaks unrecoverably.
            if (remoteDisplayId != -1) {
                val staleId = remoteDisplayId
                if (!helper.releaseVirtualDisplay(staleId)) {
                    Log.w(TAG, "stale releaseVirtualDisplay($staleId) failed; aborting to keep retry handle")
                    log("vd: stale release($staleId) failed; abort (retry handle kept)")
                    onClusterSendFailed?.invoke(pkg)
                    hideOverlay(helper); return "projection"
                }
                remoteDisplayId = -1
            } else {
                // Cold start (fresh process): release any display this app orphaned in the daemon
                // before its last death, so cluster displays can't pile up across restarts. The
                // daemon only releases ids in its own map, so a reused/stale id is a safe no-op.
                releaseOrphanedDisplay(context, helper)
            }
            log("vd plan: buffer ${plan.bufferWidth}x${plan.bufferHeight} window ${geo.width}x${geo.height} " +
                "dpi=${plan.densityDpi} (native) scale=$scalePct%")
            val id = createClusterVd(helper, plan, surface)
            if (id == null) {
                Log.e(TAG, "createVirtualDisplay failed")
                log("vd: create failed ${plan.bufferWidth}x${plan.bufferHeight}@${plan.densityDpi}")
                onClusterSendFailed?.invoke(pkg)
                hideOverlay(helper); return "projection"
            }
            remoteDisplayId = id
            saveLastVdId(context, id)
            Log.i(TAG, "VirtualDisplay id=$id ${plan.bufferWidth}x${plan.bufferHeight}@${plan.densityDpi}; launchAndForce $pkg")
            // F-1 / NEW-8-1 second re-arm: launchAndForce can block up to FORCE_TIMEOUT_MS=15s,
            // which approaches the DEPARTURE_GRACE_MS set by the VD-entry re-arm above. Refresh
            // grace immediately before this call so the full DEPARTURE_GRACE_MS window covers the
            // task-transition phase (see SSM.DEPARTURE_GRACE_MS invariant KDoc for derivation).
            onBeforeClusterSend?.invoke(pkg)
            placementAttempted = true
            // #288: where the task starts from; only a native split pane gets the check below.
            val before = readTaskState(helper, pkg)
            vdStartState = before
            val ok = helper.launchAndForce(pkg, id, plan.bufferWidth, plan.bufferHeight)
            if (!ok) {
                Log.e(TAG, "launchAndForce failed")
                log("vd: launchAndForce failed pkg=$pkg vd=$id (task never appeared on the cluster)")
                onClusterSendFailed?.invoke(pkg)
                hideOverlay(helper); return "projection"
            }
            val splitMiss = splitPlacementFailure(
                before, if (inSplitPane(before)) readTaskState(helper, pkg) else null, id,
            )
            if (splitMiss != null) {
                Log.e(TAG, "launchAndForce left the task off the VD ($splitMiss)")
                log("vd: launchAndForce ok but task not on vd=$id pkg=$pkg $splitMiss")
                onClusterSendFailed?.invoke(pkg)
                hideOverlay(helper); return "projection"
            }
            projectedPackage = pkg
            null
        } catch (e: Exception) {
            // wm.addView (BadTokenException) or any reflective daemon call can throw — tear the
            // overlay down and report failure so applyModeLocked falls back to OFF + pull-back,
            // keeping currentMode honest.
            Log.e(TAG, "projection threw: ${e.message}", e)
            log("vd: threw ${e.javaClass.simpleName}: ${e.message}")
            onClusterSendFailed?.invoke(pkg)
            hideOverlay(helper); "projection"
        }
        // Same fail-soft frame hook as the direct path above, outside the try: a cancellation
        // thrown inside apply() is a cancelled projection, not a failed one, and must not be
        // swallowed into a "projection threw" verdict.
        if (failure == null) frame?.apply(helper, ClusterFrameUi7.Owner.PROJECTION)
        return failure
    }

    /**
     * Attempts the direct freeform launch on [display]. True = Navi is on the cluster display
     * (direct mode active, no overlay/VD needed); false = fall back to the VD pipeline.
     */
    private suspend fun tryDirectProjection(
        context: Context, helper: HelperClient, target: ClusterTarget, geo: ClusterGeometry, plan: RenderPlan,
    ): Boolean {
        val pkg = targetPackage(context)
        val bounds = freeformBounds(geo)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // #139: on firmwares proven to ignore the freeform flag every attempt destroys the
        // navigator task before falling back, so skip straight to the VD pipeline, which covers
        // the user fully (field-confirmed on DiLink 5.1). No hint: there is nothing to reboot for.
        val verdict = SplitFreeformVerdict(
            prefs,
            bootCount = { currentBootCount(context) },
        )
        // One attempt per real boot still goes through, so a latch set by mistake can heal.
        // unsupported() is a cheap prefs read — safe on Main. The IO hop is only for the latched
        // case, where suppressStart() may commit() the retry stamp to disk.
        val suppressed = verdict.unsupported() && withContext(Dispatchers.IO) { verdict.suppressStart() }
        if (suppressed) {
            Log.i(TAG, "direct projection: freeform unsupported on this firmware; VD fallback")
            log("direct suppressed: freeform unsupported on this firmware; VD fallback")
            return false
        }
        // Write-ahead marker (mirrors KEY_COMPOSITOR_POWERED): persisted BEFORE the daemon call,
        // so a death between the daemon-side move and our handling of the reply still leaves a
        // marker for boot recovery to find. commit() on Dispatchers.IO, not apply(): the
        // write-ahead guarantee needs the marker ON DISK before the daemon moves the task —
        // apply() is async and a process death during the (up to 15s) binder call could lose
        // it (manager coroutines live on Main, so the blocking write moves to IO). A failed
        // write voids the crash-safety guarantee — fall back to the VD pipeline. Cleared below
        // only on UNAVAILABLE (the daemon's setMode threw before any move — nothing to clean
        // up); on FAILED it stays: the daemon may have half-applied the launch, and a stale
        // marker is healed by the next recoverStaleDirectTask / recoverStaleDirectDensity pass.
        @Suppress("ApplySharedPref")
        val markerWritten = withContext(Dispatchers.IO) {
            prefs.edit().putInt(KEY_DIRECT_DISPLAY_ID, target.displayId).commit()
        }
        if (!markerWritten) {
            Log.w(TAG, "direct projection: write-ahead marker not persisted; VD fallback")
            log("direct: marker not persisted; VD fallback")
            return false
        }
        // Notify SplitSessionManager that [pkg] is about to be sent to the cluster so it can
        // suppress watchdog misclassifications during the transient REMOVE+RELAUNCH (Q1 / F-1).
        // No-op when [pkg] is not a split pane or no session is active.
        onBeforeClusterSend?.invoke(pkg)
        // STANDARD (#134): a live navigator task is STANDARD, so asking for RECENTS forced the
        // daemon to remove and recreate it (a task can only be typed at creation) — on Sea Lion 07
        // the navigator process died with it and the route was lost. STANDARD matches the live
        // type, so the daemon takes the light path (one `am start` with mode+display, task id
        // survives). Price: AOSP draws its freeform DecorCaption over a STANDARD window.
        placementAttempted = true
        // Scale (#121): the density override is the only scale lever in direct mode, and it is set
        // HERE — before the launch, with a settle — because changing the density of a display that
        // already hosts a rendered window is the Configuration change that kills 2GIS (Qt). Same
        // order BYD DashCast uses (`wm density N -d <display>`, then `am start`). A task of ours
        // already sitting on the target display is exactly that forbidden case: the launch below
        // only re-adopts it, so the density stays as it is.
        val adopted = runCatching { helper.getTaskState(pkg) }.getOrNull()
            ?.let { it.taskId > 0 && it.displayId == target.displayId } == true
        var densitySent = 0
        if (adopted) {
            log("direct: task already on display ${target.displayId}, density left as is")
        } else if (densityUnsafe(context, pkg)) {
            log("direct: density skipped for $pkg (died after non-native dpi earlier)")
        } else {
            val scalePct = readScalePct(context)
            val density = directDensityFor(scalePct)
            val result = runCatching { helper.setDisplayDensity(target.displayId, density) }
                .getOrNull()
            val ok = result?.ok == true
            if (ok) directDensityApplied = density
            log("direct: density scale=$scalePct% dpi=${directDensityLabel(density)} " +
                "display=${target.displayId} ok=$ok readback=[${result?.readback.orEmpty()}] " +
                "(before launch)")
            if (density != 0) {
                densitySent = density
                delay(DIRECT_DENSITY_SETTLE_MS)
            }
        }
        // A failed launch leaves the display scaled for whatever the firmware puts there next, and
        // UNAVAILABLE also clears the direct marker boot recovery would reset it from.
        suspend fun resetDensityAfter(what: String) {
            if (densitySent == 0) return
            // ...but only once the task is off that display. The daemon's failure path restores
            // fullscreen WITHOUT moving the task back (it can be left fullscreen ON the cluster
            // display), and resetting under a live window is the Configuration change of #121 that
            // the pre-launch order exists to avoid — the same confirmed-only invariant
            // pullBackToMain follows. The override and the write-ahead marker both stay, so
            // recoverStaleDirectDensity / recoverStaleDirectTask drop them at the next start.
            val stillOnTarget = runCatching { helper.getTaskState(pkg) }.getOrNull()
                ?.let { it.taskId > 0 && it.displayId == target.displayId } == true
            if (stillOnTarget) {
                prefs.edit().putInt(KEY_DIRECT_DISPLAY_ID, target.displayId).apply()
                log("direct: density reset skipped after $what, " +
                    "task still on display ${target.displayId}")
                return
            }
            val result = runCatching { helper.setDisplayDensity(target.displayId, 0) }.getOrNull()
            val ok = result?.ok == true
            if (ok) directDensityApplied = 0
            log("direct: density reset after $what ok=$ok readback=[${result?.readback.orEmpty()}]")
        }
        return when (helper.launchFreeform(
            pkg, target.displayId, bounds[0], bounds[1], bounds[2], bounds[3],
            HelperBinderProtocol.PANE_TYPE_STANDARD,
        )) {
            FreeformLaunchResult.OK -> {
                directDisplayId = target.displayId
                prefs.edit().putBoolean(KEY_FREEFORM_REBOOT_PENDING, false).apply()
                verdict.clearOnSuccess()
                projectedPackage = pkg
                Log.i(TAG, "direct projection: $pkg on display ${target.displayId} " +
                    "bounds=[${bounds[0]},${bounds[1]},${bounds[2]},${bounds[3]}] dpi=${plan.densityDpi}")
                log("direct OK: $pkg display=${target.displayId} " +
                    "bounds=[${bounds[0]},${bounds[1]},${bounds[2]},${bounds[3]}] dpi=${plan.densityDpi}")
                armDirectDeathWatch(context, helper, pkg, target.displayId, bounds, densitySent)
                true
            }
            FreeformLaunchResult.UNAVAILABLE -> {
                // Task was not moved, but grace must SURVIVE: execution falls through to the VD
                // fallback which owns the task for up to SURFACE_TIMEOUT_MS. Releasing grace here
                // (old D-3) left a window where the task was transiently fullscreen@display0 while
                // the VD pipeline was still running — the watchdog classified MAXIMIZED and killed
                // the session on a routine fallback (F-1 class). onClusterSendFailed is now called
                // only at terminal VD failures (inside project()), where the task is confirmed gone.
                val firstTime = !prefs.getBoolean(KEY_FREEFORM_REBOOT_PENDING, false)
                prefs.edit()
                    .putBoolean(KEY_FREEFORM_REBOOT_PENDING, true)
                    .putInt(KEY_DIRECT_DISPLAY_ID, -1)
                    .apply()
                Log.i(TAG, "direct projection: freeform unavailable (reboot pending); VD fallback")
                log("direct UNAVAILABLE: freeform not active yet (reboot pending); VD fallback")
                resetDensityAfter("UNAVAILABLE")
                // After the edit above: the verdict pairs this outcome with the armed hint.
                if (verdict.noteUnavailable()) {
                    log("freeform unavailable again after reboot - latching unsupported verdict")
                }
                // One-time overlay on the FIRST fallback after install/update: the settings hint
                // alone is only seen if the user opens Settings. Silent (no ringtone) — this is
                // informational, not an alarm. Cleared-then-failed-again cycles show it again,
                // which is correct: the reboot requirement is back.
                if (firstTime) {
                    runCatching {
                        OverlayNotificationManager.show(
                            context,
                            context.appLocalizedContext().getString(R.string.settings_display_mirror_title),
                            context.appLocalizedContext().getString(R.string.settings_cluster_direct_reboot_hint),
                        )
                    }
                }
                false
            }
            FreeformLaunchResult.FAILED -> {
                // Same rationale as UNAVAILABLE above: grace survives for the VD fallback.
                // onClusterSendFailed is called only at terminal VD failures, not here.
                Log.w(TAG, "direct projection failed; VD fallback (marker kept for recovery)")
                log("direct FAILED: launchFreeform rejected pkg=$pkg display=${target.displayId}; VD fallback")
                resetDensityAfter("FAILED")
                false
            }
        }
    }

    /**
     * #134 (Sea Lion 07, DiLink 5.0 eng build): the navigator renders a slice of the map on the
     * cluster and its process dies a few seconds later — long after [HelperClient.launchFreeform]
     * answered OK, so the daemon's own relaunch-once check (2GIS fix, commit 527682c2) has already
     * run and seen a live task. This watch polls the task for a short window afterwards and, when
     * the cluster has lost it, relaunches it through that same call: with no live task left,
     * the daemon's resolveOrLaunchTask starts the app with `--windowingMode 5 --display N`, so it
     * is BORN on the cluster display and the killing cross-display move never happens.
     *
     * "Lost" means gone OR living on another display: the system restarts a killed foreground app
     * on the main screen, and a task read without its display id would report that restart as a
     * healthy projection while the cluster stays empty (Codex audit). Both cases take the same
     * recovery, with their own journal wording.
     *
     * At the native density one relaunch only — a second loss is journaled and the watch ends,
     * no retry loop.
     *
     * The caller holds [mutex]; each check takes it too, so a concurrent setMode is serialized
     * against a relaunch instead of racing it, and the state guard is read under the same lock
     * that writes it. [applyModeLocked] cancels the watch on every mode transition.
     *
     * Healthy fleet (Leopard 3, where the navigator survives the move): three
     * [HelperClient.getTaskState] reads and nothing else — one verify line, no daemon writes.
     *
     * The watch doubles as the probe behind [densityUnsafe]: when [densityApplied] is non-zero the
     * scale override is a suspect for the death (#121), but one loss is no proof — on some cars the
     * move itself kills the app whatever the density (#134). So the first loss relaunches at the
     * same density; a second loss drops it to the native one and latches the package. Every
     * relaunch after a scaled loss gets a full set of checks again, so a loss seen on the last
     * check is not left unwatched. Worst case: three sets of checks and two relaunches.
     *
     * A third shape is no death at all: the placed task itself (same id), alive and still freeform,
     * on another display — moved there by the app's own start chain after a cold start (tester's
     * car, 3.19.8). It is never a strike; the task goes back to the cluster and the checks start
     * over, at most [DIRECT_MOVE_RETURNS] times per projection. When it does not stay, and when a
     * born-on-display relaunch does not hold, the projection ends through [failProjectionLocked]:
     * the task fullscreen on the main screen and the mode OFF, not a piece of window there under a
     * projection still reported active.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod") // one watch loop, one branch per loss shape
    private fun armDirectDeathWatch(
        context: Context, helper: HelperClient, pkg: String, displayId: Int, bounds: IntArray,
        densityApplied: Int,
    ) {
        directDeathWatchJob?.cancel()
        directDeathWatchJob = scope.launch {
            var density = densityApplied
            var strikes = 0
            var returns = 0
            var nativeRelaunched = false
            var verified = false
            // Id of the task last seen on the cluster; 0 until one was seen.
            var placedTaskId = 0
            var checksLeft = DIRECT_DEATH_CHECKS
            while (checksLeft > 0) {
                checksLeft--
                delay(DIRECT_DEATH_CHECK_INTERVAL_MS)
                mutex.withLock {
                    // Anything but our own live direct session ends the watch: an OFF, a rebuild or
                    // a switch of the projected app already owns the cluster.
                    if (!ownsDirectSession(pkg, displayId)) return@launch
                    // The channel the split watchdog reads tasks with: null = the daemon could not
                    // answer, and an unreachable daemon must not be read as a lost projection.
                    val state = helper.getTaskState(pkg) ?: return@withLock
                    // The first answer doubles as the post-projection check (#288).
                    if (!verified) {
                        verified = true
                        log(verifyLine(DIRECT_DEATH_CHECK_INTERVAL_MS, "direct display=$displayId", state))
                    }
                    // Alive ON THE CLUSTER, not just alive: the daemon answers with the package's
                    // first task regardless of display, so a task the system auto-restarted on the
                    // main screen (taskId > 0, displayId 0) would otherwise mask the death and leave
                    // the cluster empty for the rest of the session.
                    if (state.taskId > 0 && state.displayId == displayId) {
                        placedTaskId = state.taskId
                        return@withLock
                    }
                    if (isMovedTask(state, placedTaskId)) {
                        returns++
                        val what = traceMovedTask(pkg, displayId, state, returns)
                        if (returns > DIRECT_MOVE_RETURNS) {
                            Log.w(TAG, "direct projection: $pkg $what again; ending the projection")
                            log("direct: task did not stay on display $displayId after " +
                                "$DIRECT_MOVE_RETURNS returns ($what) pkg=$pkg; ending projection")
                            failProjectionLocked(context, helper, "projection")
                            return@launch
                        }
                        Log.w(TAG, "direct projection: $pkg $what; returning it to display $displayId")
                        log("direct task $what; returning it to display $displayId " +
                            "(return $returns of $DIRECT_MOVE_RETURNS, pkg=$pkg)")
                        // The same task is moved back: the daemon finds it and re-pins it, the call
                        // project() makes on every star press. Density untouched: a move is no strike.
                        val result = helper.launchFreeform(
                            pkg, displayId, bounds[0], bounds[1], bounds[2], bounds[3],
                            HelperBinderProtocol.PANE_TYPE_STANDARD,
                        )
                        log("direct: return result=$result")
                        if (result == FreeformLaunchResult.OK) placedTaskId = taskOnCluster(helper, pkg, displayId) ?: placedTaskId
                        checksLeft = DIRECT_DEATH_CHECKS
                        return@withLock
                    }
                    strikes++
                    val what = traceDirectLoss(pkg, displayId, state, strikes, density)
                    if (nativeRelaunched) {
                        Log.w(TAG, "direct projection: relaunched $pkg $what again; giving up")
                        log("direct: born-on-display relaunch did not hold ($what) pkg=$pkg display=$displayId")
                        failProjectionLocked(context, helper, "projection")
                        return@launch
                    }
                    Log.w(TAG, "direct projection: $pkg $what; relaunching on display $displayId")
                    log("direct task $what; relaunching on display $displayId (pkg=$pkg)")
                    val scaledLoss = density != 0
                    if (scaledLoss && strikes == 1) {
                        log("direct: dpi=$density kept for the relaunch (first loss of $pkg)")
                    } else if (scaledLoss) {
                        // The second loss in a row under the scale override: drop it BEFORE the
                        // relaunch (which must run at the native density to stand a chance) and
                        // remember it for this package.
                        val resetOk = runCatching { helper.setDisplayDensity(displayId, 0) }
                            .getOrNull()?.ok == true
                        if (resetOk) directDensityApplied = 0
                        markDensityUnsafe(context, pkg, "$what on display $displayId")
                        Trace.event(TraceArea.SCREEN, "cluster-density-unsafe", "pkg" to pkg,
                            "dpi" to density, "loss" to what, "reset" to resetOk)
                        log("direct: density reset to native before relaunch ok=$resetOk; " +
                            "$pkg marked density-unsafe (dpi=$density, $what, second loss)")
                        density = 0
                    }
                    // Once true the next loss returns above, so a plain assignment is enough.
                    nativeRelaunched = density == 0
                    // With no task left this births the app on the cluster display; with a task that
                    // fled to the main screen it moves that task back — the same operation project()
                    // performs on every star press, so a healthy machine sees nothing new here.
                    // Same STANDARD typing as the send above (#134): the recovery must not be the
                    // one path that still removes and recreates the navigator task.
                    val result = helper.launchFreeform(
                        pkg, displayId, bounds[0], bounds[1], bounds[2], bounds[3],
                        HelperBinderProtocol.PANE_TYPE_STANDARD,
                    )
                    log("direct: recovery relaunch result=$result")
                    // The relaunch may have made a new task: it is the placed one from now on, or a
                    // move of it before the next check would be read against the dead task's id.
                    if (result == FreeformLaunchResult.OK) placedTaskId = taskOnCluster(helper, pkg, displayId) ?: placedTaskId
                    // A loss under the scale is watched for a full set again: the relaunched app may
                    // die as well, and that second loss is the verdict. The native path keeps the
                    // checks it has left, as before.
                    if (scaledLoss) checksLeft = DIRECT_DEATH_CHECKS
                }
            }
        }
    }

    /** Id of [pkg]'s task when it is on [displayId], else null (elsewhere, gone or no answer). */
    private suspend fun taskOnCluster(helper: HelperClient, pkg: String, displayId: Int): Int? =
        helper.getTaskState(pkg)?.takeIf { it.taskId > 0 && it.displayId == displayId }?.taskId

    private fun ownsDirectSession(pkg: String, displayId: Int): Boolean =
        currentMode == ClusterMode.FULLSCREEN && projectedPackage == pkg && directDisplayId == displayId

    /**
     * The placed task itself, alive and freeform, on another display: moved, not dead. A task under
     * another id than the one seen on the cluster is a new one (the placed task died), and a task
     * in another mode was restarted or reset by the system — both stay strikes.
     */
    private fun isMovedTask(state: SplitTaskState, placedTaskId: Int): Boolean =
        state.taskId > 0 && state.windowingMode == WINDOWING_MODE_FREEFORM &&
            (placedTaskId <= 0 || state.taskId == placedTaskId)

    /** Trace event of one loss seen by the death watch (the cluster journal keeps 30 lines only);
     *  returns the journal wording of the loss. */
    private fun traceDirectLoss(
        pkg: String, displayId: Int, state: SplitTaskState, strike: Int, density: Int,
    ): String {
        val fled = state.taskId > 0
        Trace.event(TraceArea.SCREEN, "cluster-loss", "pkg" to pkg, "loss" to if (fled) "fled" else "died",
            "to" to state.displayId.takeIf { fled }, "display" to displayId, "task" to state.taskId,
            "wm" to state.windowingMode, "strike" to strike, "dpi" to density)
        return if (fled) "fled to display ${state.displayId}" else "died post-move"
    }

    /** Same trace event for a moved task ([isMovedTask]), which is no strike; returns its wording. */
    private fun traceMovedTask(pkg: String, displayId: Int, state: SplitTaskState, returns: Int): String {
        Trace.event(TraceArea.SCREEN, "cluster-loss", "pkg" to pkg, "loss" to "moved",
            "to" to state.displayId, "display" to displayId, "task" to state.taskId,
            "wm" to state.windowingMode, "return" to returns)
        return "moved to display ${state.displayId} (task=${state.taskId} wm=${state.windowingMode})"
    }

    /** Settle after a density change before the launch, as BYD DashCast does it. */
    private const val DIRECT_DENSITY_SETTLE_MS = 150L

    /**
     * Content scale in direct mode. There is no VirtualDisplay to size a buffer on (the inverse
     * buffer trick of [renderPlanFor]) — the app runs in a freeform window on the real cluster
     * display, so a density override IS the scale: a smaller density draws smaller content, the
     * same direction the buffer gives on the VD path. 100% -> 0 = no override, native density.
     *
     * #121 is about WHEN, not whether: a density change on a display that already hosts a rendered
     * window is the Configuration change 2GIS (Qt) dies on. The rule this code keeps is therefore
     * that the density is only ever changed while no live task of the projected package sits on
     * that display — before a launch (with [DIRECT_DENSITY_SETTLE_MS] to settle), and never under
     * a live window: a task already on the cluster is left alone, a resize moves bounds only and
     * the new scale lands on the next send, and every exit path resets the override.
     */
    private fun directDensityFor(scalePct: Int): Int {
        val clamped = scalePct.coerceIn(MIN_SCALE_PCT, MAX_SCALE_PCT)
        return if (clamped == DEFAULT_SCALE_PCT) 0
               else (clusterDensityDpi * clamped / 100).coerceAtLeast(1)
    }

    /** Journal wording for a density value: 0 is a reset to the panel's own density. */
    private fun directDensityLabel(density: Int): String = if (density == 0) "native" else "$density"

    /**
     * #121 self-heal. The 2GIS crash was diagnosed as "dies a few seconds after launch at every
     * dpi except the native one", i.e. a pre-launch density can kill it too — the safe ORDER is
     * not a proof of safety. So the density is treated as a probe: [armDirectDeathWatch] already
     * watches the task for a few seconds after the launch, and a death that followed a non-native
     * density latches this verdict for that package. Every later send of it runs at the native
     * density, and the scale slider silently stops applying to that one app.
     *
     * Learned from behaviour, never a package list: the firmware and the app both vary across the
     * fleet, and a car where 2GIS survives keeps its scale.
     *
     * Death shapes count: a task gone, a new task under another id, or a task in another mode on
     * another display (the system restarts a killed foreground app there). The placed task moved
     * away alive and still freeform does not ([armDirectDeathWatch] returns it instead). It takes
     * two losses in a row under the override, though: one can be the move itself (#134).
     */
    private fun densityUnsafe(context: Context, pkg: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        migrateDensityVerdicts(prefs)
        return prefs.getBoolean(KEY_DENSITY_UNSAFE_PREFIX + pkg, false)
    }

    /**
     * Brings the stored verdicts to [DENSITY_PROBE_GENERATION] and stamps it. From generation 1
     * only the verdicts whose reason is not a death are dropped: 3.19.7/3.19.8 wrote "fled to
     * display N" for any live task off the cluster, a moved freeform task included, so those may be
     * false, while "died post-move" ones are real. Everything else (another generation, or the
     * versionCode stamp of 3.19.6 and earlier) is wiped whole, as before.
     */
    private fun migrateDensityVerdicts(prefs: SharedPreferences) {
        val generation = prefs.getInt(KEY_DENSITY_UNSAFE_GENERATION, -1)
        if (generation == DENSITY_PROBE_GENERATION) return
        val keys = prefs.all.keys.filter { it.startsWith(KEY_DENSITY_UNSAFE_PREFIX) }
        val stale = if (generation == 1) {
            keys.filter { it != KEY_DENSITY_UNSAFE_GENERATION && !it.startsWith(KEY_DENSITY_UNSAFE_WHY_PREFIX) }
                .map { it.removePrefix(KEY_DENSITY_UNSAFE_PREFIX) }
                // A mark without a reason cannot be told apart: dropped too.
                .filterNot { prefs.getString(KEY_DENSITY_UNSAFE_WHY_PREFIX + it, null).orEmpty().startsWith("died") }
                .flatMap { listOf(KEY_DENSITY_UNSAFE_PREFIX + it, KEY_DENSITY_UNSAFE_WHY_PREFIX + it) }
        } else {
            keys
        }
        prefs.edit()
            .apply { stale.forEach { remove(it) } }
            .putInt(KEY_DENSITY_UNSAFE_GENERATION, DENSITY_PROBE_GENERATION)
            .apply()
        if (stale.isNotEmpty()) log("direct: density verdicts of an earlier probe wiped (${stale.size} keys)")
    }

    /** [why] = the loss and the display; the time is added here. Both go to the dump. */
    private fun markDensityUnsafe(context: Context, pkg: String, why: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        migrateDensityVerdicts(prefs)
        val at = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        prefs.edit()
            .putBoolean(KEY_DENSITY_UNSAFE_PREFIX + pkg, true)
            .putString(KEY_DENSITY_UNSAFE_WHY_PREFIX + pkg, "$why, $at")
            .apply()
    }

    /** Why and when [pkg] was latched density-unsafe, for the diagnostic dump; null if unknown. */
    fun densityUnsafeReason(context: Context, pkg: String): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_DENSITY_UNSAFE_WHY_PREFIX + pkg, null)

    /** Packages currently latched as density-unsafe, for the diagnostic dump. */
    fun densityUnsafePackages(context: Context): List<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all
            .filter { (k, v) -> k.startsWith(KEY_DENSITY_UNSAFE_PREFIX) && v == true }
            .map { it.key.removePrefix(KEY_DENSITY_UNSAFE_PREFIX) }
            .sorted()

    /**
     * Creates the projection VirtualDisplay, preferring PUBLIC flags: accessibility ignores
     * private virtual displays (confirmed on-car 2026-07-15: display 9 missing from
     * mWindowsForAccessibilityObserver), which blinds findNavigatorRoot()/NavA11yFeed —
     * get_route_info and the HUD feed — whenever the Navigator is projected. A PUBLIC display
     * is a11y-tracked. The firmware may reject PUBLIC for the shell uid (AOSP wants
     * CAPTURE_VIDEO_OUTPUT, which shell lacks); fall back to the field-tested private
     * flags (OpenBYD) so projection itself works either way.
     */
    private suspend fun createClusterVd(helper: HelperClient, plan: RenderPlan, surface: Surface): Int? {
        helper.createVirtualDisplay(
            VD_NAME, plan.bufferWidth, plan.bufferHeight, plan.densityDpi,
            VIRTUAL_DISPLAY_FLAGS or VD_FLAG_PUBLIC, surface,
        )?.let {
            Log.i(TAG, "VirtualDisplay $it created PUBLIC (a11y-visible)")
            log("vd created id=$it ${plan.bufferWidth}x${plan.bufferHeight}@${plan.densityDpi} PUBLIC")
            return it
        }
        Log.w(TAG, "PUBLIC VirtualDisplay rejected; falling back to private flags")
        return helper.createVirtualDisplay(
            VD_NAME, plan.bufferWidth, plan.bufferHeight, plan.densityDpi, VIRTUAL_DISPLAY_FLAGS, surface,
        )?.also {
            log("vd created id=$it ${plan.bufferWidth}x${plan.bufferHeight}@${plan.densityDpi} " +
                "PRIVATE (PUBLIC rejected, a11y-invisible)")
        }
    }

    /** One `id:"name" WxH` entry per projection surface, for the display-choice log lines. */
    private fun projectionDisplaysDescription(displays: List<Display>): String =
        displays.joinToString {
            val size = Point()
            @Suppress("DEPRECATION") it.getRealSize(size)
            "${it.displayId}:\"${it.name}\" ${size.x}x${size.y}"
        }

    /**
     * DiLink 3.0 "1-for-2" fission firmware: creates the cluster projection display that this
     * firmware only builds on request, and returns it as the attempt's target.
     *
     * The daemon sends auto_container sendInfo(1000, 16) -> 3 s -> sendInfo(1000, 35) (the
     * sequence byd-dashcast uses on the same platform) and refuses to send anything on
     * firmware without the Qt projection backend, so the rest of the fleet only pays one
     * transaction answered UNSUPPORTED. The compositor marker is written BEFORE the call, like
     * every other power-up here: a process death mid-activation still leaves boot recovery the
     * marker it needs to send the 18 -> 0 power-down. When no display appears, that power-down
     * runs at once so the driver gets the native cluster back.
     *
     * Null = not applicable (auto-container off, firmware unsupported) or the display never
     * appeared; the caller then takes its ordinary "no cluster display" abort.
     */
    private suspend fun activateClusterDisplay(context: Context, helper: HelperClient): ClusterTarget? {
        if (!autoContainerEnabled(context)) return null
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        @Suppress("ApplySharedPref")
        val markerWritten = withContext(Dispatchers.IO) {
            prefs.edit().putBoolean(KEY_COMPOSITOR_POWERED, true).commit()
        }
        if (!markerWritten) {
            log("cluster activation skipped: compositor marker not persisted")
            return null
        }
        val outcome = runCatching { helper.activateClusterDisplay() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
        when (outcome) {
            HelperBinderProtocol.CLUSTER_ACTIVATION_SENT,
            HelperBinderProtocol.CLUSTER_ACTIVATION_FAILED,
            null -> Unit
            else -> {
                // UNSUPPORTED (or an answer this build does not know): nothing was sent.
                prefs.edit().putBoolean(KEY_COMPOSITOR_POWERED, false).apply()
                log("cluster activation not applicable on this firmware (outcome=$outcome)")
                return null
            }
        }
        // FAILED and no answer still wait: `service call` exit codes are not a reliable verdict,
        // and the display is the only proof either way.
        log("cluster activation sent (outcome=$outcome); waiting for the cluster display")
        Log.i(TAG, "cluster activation outcome=$outcome; waiting up to ${ACTIVATION_DISPLAY_WAIT_MS}ms")
        val waited = withTimeoutOrNull(ACTIVATION_DISPLAY_WAIT_MS) {
            while (!clusterDisplayVisible(context, helper)) delay(ACTIVATION_POLL_MS)
            true
        } == true
        val target = if (waited) resolveClusterTarget(context, helper, allowActivatedFission = true) else null
        if (target == null) {
            Log.e(TAG, "cluster activation: no cluster display within ${ACTIVATION_DISPLAY_WAIT_MS}ms")
            log("cluster activation: no cluster display within ${ACTIVATION_DISPLAY_WAIT_MS}ms; " +
                "restoring the native cluster")
            powerDownCompositor(context, helper)
            return null
        }
        log("cluster display created by activation: id=${target.displayId} \"${target.name}\" " +
            "${target.width}x${target.height}")
        // Later attempts in this boot reuse the activated display instead of activating again.
        currentBootCount(context).takeIf { it > 0 }?.let {
            prefs.edit().putInt(KEY_FISSION_ACTIVATED_BOOT, it).apply()
        }
        return target
    }

    /**
     * Quiet probe for the activation wait: the same two sources [resolveClusterTarget] reads, but
     * without its per-call journal lines, which a 500 ms poll would repeat twenty times.
     */
    private suspend fun clusterDisplayVisible(context: Context, helper: HelperClient): Boolean {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        if (dm.displays.any { it.displayId != Display.DEFAULT_DISPLAY && isFissionSurfaceName(it.name) }) {
            return true
        }
        val devices = runCatching { helper.listDisplays() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull() ?: return false
        return pickClusterFromDaemon(devices) != null
    }

    /**
     * The cluster surface for this attempt: the app-uid lookup first, the daemon's inventory only
     * when the app uid found nothing (#194).
     *
     * On every car where [resolveClusterDisplay] answers — the whole current fleet — this is that
     * answer wrapped in a [ClusterTarget] and NOT one extra daemon call; the fallback exists for
     * firmwares that hide the display from our uid entirely, where the alternative is today's
     * abort. Null keeps the caller's existing abort path (with its cdiag snapshot).
     */
    private suspend fun resolveClusterTarget(
        context: Context,
        helper: HelperClient,
        allowActivatedFission: Boolean = fissionActivatedThisBoot(context),
    ): ClusterTarget? = lookupClusterTarget(context, helper, allowActivatedFission).target

    /**
     * [resolveClusterTarget] plus whether the daemon's inventory was read and holds no cluster
     * display — the only state that justifies the DiLink 3.0 activation. A failed read (binder
     * error, timeout) leaves it false: the display may well be there.
     */
    private class TargetLookup(val target: ClusterTarget?, val daemonConfirmedAbsent: Boolean)

    private suspend fun lookupClusterTarget(
        context: Context,
        helper: HelperClient,
        allowActivatedFission: Boolean = fissionActivatedThisBoot(context),
    ): TargetLookup {
        val match = resolveClusterDisplay(context, allowActivatedFission)
        if (match != null) {
            // The app uid can see the cluster: whatever transport the user picked is available,
            // so a marker left by an older firmware (or an older app version) is dropped here.
            setDirectForced(context, false)
            return TargetLookup(
                ClusterTarget(match.displayId, match.name, clusterWidth, clusterHeight, clusterDensityDpi, match),
                daemonConfirmedAbsent = false,
            )
        }
        val devices = runCatching { helper.listDisplays() }.getOrNull()
            ?: return TargetLookup(null, daemonConfirmedAbsent = false)
        val preferFull = sessionPreferFull ?: isPreferFullDisplay(context)
        val picked = pickClusterFromDaemon(devices, preferFull) ?: run {
            log("no cluster display in the daemon inventory: " +
                devices.joinToString { "${it.id}:\"${it.name}\"" })
            // An inventory without the built-in display is not a real reading of the display
            // stack, so it cannot confirm the cluster is absent.
            val hasPrimary = devices.any { it.id == Display.DEFAULT_DISPLAY }
            if (!hasPrimary) log("daemon inventory lacks the primary display (id=0): activation skipped")
            return TargetLookup(null, daemonConfirmedAbsent = hasPrimary)
        }
        // From here on every writer of enable_freeform_support must keep the flag at 1: the
        // overlay transport cannot work on this car, and the flag is read once per boot.
        setDirectForced(context, true)
        clusterWidth = picked.width
        clusterHeight = picked.height
        // A dump without a readable density (truncated / unknown wording) keeps the cluster
        // default rather than handing 0 dpi to the render plan.
        clusterDensityDpi = if (picked.densityDpi > 0) picked.densityDpi else DEFAULT_CLUSTER_DENSITY_DPI
        val line = "cluster display via daemon: id=${picked.id} \"${picked.name}\" " +
            "${clusterWidth}x$clusterHeight dpi=$clusterDensityDpi " +
            "owner=${picked.ownerPkg ?: "?"}(${picked.ownerUid}) " +
            "flags=[${picked.flags.joinToString(",")}] (app uid sees none)"
        Log.i(TAG, line)
        log(line)
        return TargetLookup(
            ClusterTarget(picked.id, picked.name, clusterWidth, clusterHeight, clusterDensityDpi, null),
            daemonConfirmedAbsent = false,
        )
    }

    /** True once the activation created the cluster display in the current boot (see [KEY_FISSION_ACTIVATED_BOOT]). */
    private fun fissionActivatedThisBoot(context: Context): Boolean {
        val stamp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_FISSION_ACTIVATED_BOOT, -1)
        return stamp > 0 && stamp == currentBootCount(context)
    }

    /** Settings.Global.BOOT_COUNT, -1 when unreadable. */
    private fun currentBootCount(context: Context): Int =
        runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)

    /**
     * App-side display lookup. The cluster's projection surfaces are virtual displays owned by
     * com.byd.containerservice, named "*XDJAScreenProjection*" (1280x480). Validated on-car
     * 2026-06-02: the panel composites the "..._1" surface in Full mode, so we pick it by name;
     * if it is absent we take the first projection surface, else fall back to id 2. Name-based
     * selection survives containerservice reassigning display ids at boot; [KEY_PREFER_FULL_DISPLAY]
     * flips the pick to the full-cluster "..._0" surface. Updates cluster W/H/dpi.
     * [allowActivatedFission] admits the DiLink 3.0 fission surface (see [KEY_FISSION_ACTIVATED_BOOT]).
     */
    private fun resolveClusterDisplay(context: Context, allowActivatedFission: Boolean): Display? {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val projectionDisplays = dm.displays.filter {
            it.name.contains("XDJAScreenProjection", ignoreCase = true)
        }
        val preferFull = sessionPreferFull ?: isPreferFullDisplay(context)
        val pickedName = pickProjectionDisplayName(projectionDisplays.map { it.name }, preferFull)
        val match = projectionDisplays.firstOrNull { it.name == pickedName }
            ?: dm.getDisplay(DEFAULT_CLUSTER_DISPLAY_ID)
            // DiLink 3.0 after activation: `fission_bg_xdjaVirtualSurface`, usually id 1. Last in
            // the chain, so only cars that resolved nothing before can take this branch.
            ?: dm.displays.firstOrNull {
                allowActivatedFission && it.displayId != Display.DEFAULT_DISPLAY && isFissionSurfaceName(it.name)
            }
        if (match == null) {
            // Song family / DiLink 3-4 report no projection surface at all; the full list
            // is the only clue whether a cluster display exists under another name.
            val available = dm.displays.joinToString { "${it.displayId}:\"${it.name}\"" }
            Log.e(TAG, "no projection display; available: $available")
            log("no projection display; available: $available")
        }
        if (match != null) {
            val point = Point()
            @Suppress("DEPRECATION") match.getRealSize(point)
            clusterWidth = point.x
            clusterHeight = point.y
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION") match.getMetrics(metrics)
            // While direct projection is active — or a crash marker survives (density reset
            // unconfirmed) — the display's logical density may be our own wm-density override;
            // absorbing it would compound the scale on every cycle. Keep the last-known base
            // (320 default = native Leopard 3) instead.
            val markerId = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_DIRECT_DISPLAY_ID, -1)
            if (shouldAbsorbDisplayDensity(directDisplayId, markerId, metrics.densityDpi)) {
                clusterDensityDpi = metrics.densityDpi
            }
            Log.i(TAG, "cluster display id=${match.displayId} \"${match.name}\" " +
                "${clusterWidth}x$clusterHeight dpi=$clusterDensityDpi prefer_full=$preferFull " +
                "candidates=[${projectionDisplaysDescription(projectionDisplays)}]")
        }
        return match
    }

    /**
     * Builds the overlay container + SurfaceView on the cluster display (main thread) and
     * suspends until the Surface is created, returning the live Surface for the daemon to wrap.
     * Sets [overlayView] so a later hideOverlay() can tear it down even if we time out waiting.
     */
    private suspend fun addOverlayAndAwaitSurface(
        context: Context, display: Display, geo: ClusterGeometry, plan: RenderPlan, helper: HelperClient,
    ): Surface {
        val ready = CompletableDeferred<Surface>()
        withContext(Dispatchers.Main) {
            val displayContext = context.createDisplayContext(display)
            val wm = displayContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

            val container = FrameLayout(displayContext)
            val surfaceView = SurfaceView(displayContext)
            // Layout = the physical window on the cluster (geo); the Surface buffer = the render
            // plan. The compositor scales the buffer to the view (aspect preserved).
            val surfaceParams = FrameLayout.LayoutParams(geo.width, geo.height, Gravity.TOP or Gravity.START).apply {
                leftMargin = geo.xOffset
                topMargin = geo.yOffset
            }
            container.addView(surfaceView, surfaceParams)

            surfaceView.holder.setFixedSize(plan.bufferWidth, plan.bufferHeight)
            surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    Log.d(TAG, "surfaceCreated buffer ${plan.bufferWidth}x${plan.bufferHeight} window ${geo.width}x${geo.height}")
                    if (!ready.isCompleted) ready.complete(holder.surface)
                }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    Log.d(TAG, "surfaceDestroyed")
                    // Safety net: if the system tore the Surface down outside hideOverlay(), the
                    // VirtualDisplay would render into a dead Surface — release it (mirrors OpenBYD).
                    // Identity guard: during an OFF->FULLSCREEN re-projection this OLD overlay's
                    // callback must not release the NEW VirtualDisplay created for the next overlay.
                    scope.launch {
                        mutex.withLock {
                            if (overlayView === container) releaseRemoteDisplayIfAlive(helper)
                        }
                    }
                }
            })

            val overlayParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                OVERLAY_TYPE,
                OVERLAY_FLAGS,
                PixelFormat.TRANSLUCENT,  // -3
            )
            wm.addView(container, overlayParams)
            overlayView = container
            // Also covers swapToNewSize, which re-adds through here: a re-added overlay lands
            // above the camera windows again, so the camera has to know about it too.
            overlayEpochCounter++
        }
        return ready.await()
    }

    /**
     * Moves the projected app's task back to the main display and (optionally) refocuses it.
     * In direct mode also restores fullscreen windowing and drops the cluster density override.
     * The persisted KEY_DIRECT_DISPLAY_ID marker lets a fresh process after a crash still clean
     * up; marker cleared only when BOTH the density reset and the task reclaim are confirmed
     * (or the task is gone).
     */
    private suspend fun pullBackToMain(context: Context, helper: HelperClient, focus: Boolean) {
        val pkg = projectedPackage ?: targetPackage(context)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Member first, persisted marker second: the marker survives an app-process restart, so
        // a fresh process can still restore windowing mode / drop the density override after a
        // crash mid-direct-mode.
        val directId = if (directDisplayId != -1) directDisplayId
                       else prefs.getInt(KEY_DIRECT_DISPLAY_ID, -1)
        // Always clear the member: keeps the VD path out of the direct-resize branch even when
        // the density reset fails (daemon dead).
        directDisplayId = -1
        // Nothing was sent to the daemon this attempt and no crash marker is pending: there is no
        // task of ours to reclaim, and the navigator the user has open on the main screen (maybe
        // freeform, maybe in a split) must keep its window.
        if (!placementAttempted && directId == -1) {
            log("pullback: nothing was placed this attempt, leaving task untouched (pkg=$pkg)")
            return
        }
        val taskId = helper.getTaskId(pkg)
        var modeOk = false
        var moveOk = false
        // Android 10 head units (DiLink 3.0 / 4.0) used to answer null here, so pullback was a
        // silent no-op; now they report the user's live navigator task. A task already sitting
        // fullscreen on the main display needs no restore — sending mode/move/bounds at it would
        // shuffle a window this projection never touched.
        val homeState = if (taskId != null) helper.getTaskState(pkg) else null
        val alreadyHome = taskId != null && homeState != null && homeState.taskId == taskId &&
            homeState.displayId == 0 && homeState.windowingMode == WINDOWING_MODE_FULLSCREEN
        if (alreadyHome) {
            modeOk = true
            moveOk = true
            log("pullback: task=$taskId already home (display 0, fullscreen), skipping restore (pkg=$pkg)")
            if (focus) helper.setFocusedTask(taskId)
        } else if (taskId != null) {
            // Restore fullscreen windowing before moving back to the main display; a freeform
            // task otherwise keeps its tiny bounds. For a VD-mode task this is a no-op in ATMS;
            // sending it unconditionally also covers the daemon-switched-but-client-FAILED window.
            modeOk = helper.setTaskWindowingMode(taskId, WINDOWING_MODE_FULLSCREEN)
            // The daemon's compat path (DiLink 5 has no setTaskWindowingMode binder API) restores
            // fullscreen by removing the stack and relaunching on the main display — a changed
            // task id means the relaunch already placed the task there, and ops on the old id
            // would fail and falsely keep the marker.
            val relaunchedId = if (modeOk) helper.getTaskId(pkg) else null
            if (relaunchedId != null && relaunchedId != taskId) {
                moveOk = true
                log("pullback: task recreated by setMode: $taskId -> $relaunchedId (pkg=$pkg)")
                if (focus) helper.setFocusedTask(relaunchedId)
            } else {
                // The daemon's light path applies mode AND display in one am start, so the task
                // can already be home. moveTaskToDisplay into the display area a task is already
                // in throws on AOSP 12 — a false moveOk would keep KEY_DIRECT_DISPLAY_ID set and
                // make every service start replay this recovery against the navigator.
                val state = if (modeOk) helper.getTaskState(pkg) else null
                if (state != null && state.taskId == taskId && state.displayId == 0) {
                    moveOk = true
                    log("pullback: light path, task=$taskId already on display 0 (pkg=$pkg)")
                } else {
                    moveOk = helper.moveTaskToDisplay(taskId, 0)
                }
                helper.setTaskBounds(taskId, 0, 0, 0, 0)  // cosmetic; not gating the marker
                if (focus) helper.setFocusedTask(taskId)
            }
        } else {
            Log.d(TAG, "pullBackToMain: projected task ($pkg) not found")
            log("pullback: task $pkg not found (already gone)")
        }
        // Density LAST, and only on a CONFIRMED reclaim (#121): dropping the override while the
        // task still sits on the cluster is the live Configuration change the pre-launch order
        // exists to avoid. A failed reclaim keeps the override and, through resetOk=false, the
        // marker — the next service start retries both.
        val reclaimed = taskId == null || moveOk
        val reset = if (directId != -1 && reclaimed) {
            runCatching { helper.setDisplayDensity(directId, 0) }.getOrNull()
        } else null
        val resetOk = reset?.ok == true
        if (resetOk) directDensityApplied = 0
        if (directId != -1) {
            if (reclaimed) log("pullback: density reset ok=$resetOk display=$directId " +
                "readback=[${reset?.readback.orEmpty()}]")
            else log("pullback: density reset skipped, task still on display $directId")
        }
        // Same confirmed-only invariant as recoverStaleDirectTask: the marker survives until
        // BOTH the density reset and the task reclaim are confirmed (or the task is gone), so
        // the next service start can retry.
        if (directId != -1 && shouldClearDirectMarker(resetOk, taskId != null, modeOk, moveOk)) {
            prefs.edit().putInt(KEY_DIRECT_DISPLAY_ID, -1).apply()
        }
    }

    /**
     * Release the VirtualDisplay and remove the overlay (main thread). [remoteDisplayId] is
     * cleared ONLY after a confirmed release so a failed release can be retried instead of
     * leaking the daemon-side VirtualDisplay.
     */
    private suspend fun hideOverlay(helper: HelperClient) {
        val id = remoteDisplayId
        if (id != -1) {
            if (helper.releaseVirtualDisplay(id)) {
                remoteDisplayId = -1
                log("vd released id=$id")
            } else {
                Log.w(TAG, "releaseVirtualDisplay($id) failed; keeping id for retry")
                log("vd release($id) failed; id kept for retry")
            }
        }
        withContext(Dispatchers.Main) {
            overlayView?.let { v ->
                try {
                    val wm = v.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    wm.removeView(v)
                } catch (e: Exception) {
                    Log.w(TAG, "removeView failed: ${e.message}")
                }
            }
            overlayView = null
        }
    }

    /** surfaceDestroyed safety net; caller holds [mutex]. No-op once the id is already cleared. */
    private suspend fun releaseRemoteDisplayIfAlive(helper: HelperClient) {
        val id = remoteDisplayId
        if (id != -1) {
            Log.d(TAG, "surfaceDestroyed: releasing leaked VirtualDisplay $id")
            log("vd: surface destroyed under a live projection; releasing id=$id")
            if (helper.releaseVirtualDisplay(id)) remoteDisplayId = -1
        }
    }

    private suspend fun ensureOverlayPermission(context: Context, helper: HelperClient): Boolean {
        // Grant SYSTEM_ALERT_WINDOW + PROJECT_MEDIA via the daemon once per process. We can't gate
        // on PROJECT_MEDIA (no app-side query), and SYSTEM_ALERT_WINDOW may already be granted, so
        // the daemon call must run unconditionally — not only when canDrawOverlays is false.
        if (!projectionPermissionsGranted) {
            Log.i(TAG, "granting overlay + project_media via daemon")
            if (helper.grantOverlayPermission()) projectionPermissionsGranted = true
        }
        if (Settings.canDrawOverlays(context)) return true
        Log.w(TAG, "SYSTEM_ALERT_WINDOW still missing; waiting for grant to apply")
        repeat(10) {
            delay(200)
            if (Settings.canDrawOverlays(context)) return true
        }
        return false
    }
}
