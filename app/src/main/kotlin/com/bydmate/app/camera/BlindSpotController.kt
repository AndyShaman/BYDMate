package com.bydmate.app.camera

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.bydmate.app.cluster.CENTER_OFFSET_PCT
import com.bydmate.app.cluster.ClusterFrameUi7
import com.bydmate.app.cluster.ClusterGeometry
import com.bydmate.app.cluster.ClusterJournal
import com.bydmate.app.cluster.ClusterMode
import com.bydmate.app.cluster.ClusterProjectionManager
import com.bydmate.app.cluster.MAX_PROJECTION_PCT
import com.bydmate.app.cluster.cameraNeedsCompositor
import com.bydmate.app.cluster.geometryFor
import com.bydmate.app.data.camera.CameraStateMonitor
import com.bydmate.app.data.nativestack.FidAddresses
import com.bydmate.app.data.push.FidPushChannel
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.autoservice.SentinelDecoder
import com.bydmate.app.data.vehicle.BatchReadItem
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.widget.WidgetController
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/** Log tag shared by the blind-spot camera classes. */
internal const val BLIND_SPOT_TAG = "BlindSpot"

/** Glow frame around a camera window; the position overlay draws the same frame. */
internal const val GLOW_STROKE_DP = 12f
/** Orange: red draws the eye worse against the camera picture (field feedback). */
internal const val GLOW_COLOR = 0xFFFF7A00.toInt()

/** Transacts the fast loop reads its telemetry by (Leopard 3, on-car 2026-07-31). */
internal const val BLIND_SPOT_TX_INT = 5
internal const val BLIND_SPOT_TX_FLOAT = 7

/** Fast-loop telemetry in batch order: FidMap field name and the transact it answers on. */
private val BLIND_SPOT_BATCH_FIELDS = listOf(
    "turnSignal" to BLIND_SPOT_TX_INT,     // turn signal mask: 1=off 2=L 4=R 6=hazard
    "speed" to BLIND_SPOT_TX_FLOAT,        // km/h
    "gear" to BLIND_SPOT_TX_INT,           // gear: 1=P 2=R 3=N 4=D
)

private val BLIND_SPOT_BSD_FIELDS = listOf(
    "bsdLeft" to BLIND_SPOT_TX_INT,
    "bsdRight" to BLIND_SPOT_TX_INT,
)

/** Fields the fast loop reads this tick, in the order the INDEX_* constants expect. */
internal fun blindSpotBatchFields(withBsd: Boolean): List<Pair<String, Int>> =
    if (withBsd) BLIND_SPOT_BATCH_FIELDS + BLIND_SPOT_BSD_FIELDS else BLIND_SPOT_BATCH_FIELDS

/**
 * The batch at the addresses in force right now. Read out of [FidAddresses] on every tick and
 * never cached: the firmware catalog can keep any of these fids somewhere else (Song DiLink 4.0,
 * dump 2026-09-18: speed moved to 303038472), and the resolved table is installed after the app
 * has already started — a loop holding the compiled constant reads a sentinel forever, which the
 * loss watchdog turns into a camera that never opens.
 */
internal fun blindSpotBatchItems(withBsd: Boolean): List<BatchReadItem> =
    blindSpotBatchFields(withBsd).map { (field, tx) ->
        val address = FidAddresses.of(field)
        BatchReadItem(tx, address.device, address.fid)
    }

private const val PROJECTION_DISPLAY_NAME = "XDJAScreenProjection"

/** Bitmap the first-frame brightness is measured on: 16:9, a few hundred pixels. */
private const val LUMA_W = 32
private const val LUMA_H = 18

/**
 * Mean brightness of what [view] shows right now, from a tiny bitmap; a failed read is a failed
 * result, so nothing here can break the preview.
 */
internal fun frameLuma(view: TextureView?): Result<Int?> = runCatching {
    val bitmap = view?.getBitmap(LUMA_W, LUMA_H) ?: return@runCatching null
    try {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        blindSpotFrameLuma(pixels)
    } finally {
        bitmap.recycle()
    }
}

/** The luma for the log: the number, the error's class name, or `none` without a bitmap. */
internal fun Result<Int?>.lumaText(): String =
    getOrNull()?.toString() ?: exceptionOrNull()?.javaClass?.simpleName ?: "none"

/**
 * The cluster projection panel the blind-spot windows go to, or null when this car has none.
 * The settings card asks the same question to decide whether the cluster opt-in is offered.
 */
fun blindSpotClusterDisplay(context: Context): Display? {
    val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    val projection = dm.displays.filter {
        it.name.contains(PROJECTION_DISPLAY_NAME, ignoreCase = true)
    }
    return projection.firstOrNull { it.name.endsWith("_1") } ?: projection.firstOrNull()
}

/**
 * Turn signal → blind-spot camera.
 *
 * The main poll (1 s) only arms the pipeline: once the car is near the speed threshold a fast
 * loop takes over and reads blink/speed/gear through the daemon every 150 ms, because a turn
 * signal that shows up a second late is useless. The camera is opened on demand, when a turn
 * signal asks for a view (both previews bound at once, the other window parked off screen), and
 * closed once no signal has wanted it for [COOL_DOWN_MS]: a blinker pulled again inside that
 * reuses the open camera, and a show is then one updateViewLayout. Holding it open at every
 * speed above the threshold loaded the head unit. Hiding moves the window off screen rather
 * than dropping its alpha, so the vendor keeps filling a live surface.
 *
 * Left goes on the cluster (that is where the driver looks before a left lane change), in the
 * window geometry the navigation projection uses, right goes into a small window on the main
 * screen. Without a projection display the left view falls back to a second main-screen window,
 * mirrored across the right one. Two opt-ins move them: both on the main screen (#183), or both
 * on the cluster (#240), where the right camera gets a second cluster window of the same geometry.
 * Reverse gear closes everything: the factory rear view owns the screens there. So does the
 * factory 360 view for as long as it is in the foreground.
 *
 * Threading: window work runs on Main, every vendor-stack call runs on a private
 * single camera thread ([cameraDispatcher]) because open/close block for hundreds of
 * milliseconds. The two are never mixed — each hop is an explicit withContext.
 */
@Singleton
class BlindSpotController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val prefs: BlindSpotPreferences,
    private val helper: HelperClient,
    /** Shared with [ClusterProjectionManager] — one instance, one timeline (#135). */
    private val clusterJournal: ClusterJournal,
    /** Tells when the factory 360 view is on screen; its windows own the screen, not ours. */
    private val cameraStateMonitor: CameraStateMonitor,
    /** Turn signal / gear / BSD events straight from the car, ahead of the 150 ms tick. */
    private val fidPush: FidPushChannel,
) {
    private val probe = AvmCameraProbe()
    private val telemetry = BlindSpotTelemetryGate()
    private val showLimit = BlindSpotShowLimit()

    /** Teardown must outlive [serviceScope]: TrackingService cancels it right after stop(),
     *  and windows left on screen would survive the service. */
    private val ownScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Touched from the poll collector (IO) and from onDestroy; everything below them lives on Main.
    @Volatile private var serviceScope: CoroutineScope? = null
    @Volatile private var fastLoop: Job? = null
    @Volatile private var pushWatcher: Job? = null

    /**
     * Wakes the fast loop the moment the car reports a blinker, a gear or a BSD change, instead of
     * waiting out the rest of the tick. Conflated: several events inside one tick are one wake, and
     * the tick itself still re-reads every value, so a transient blinker mask never decides
     * anything on its own.
     */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Created on first camera use, closed in [stop]; recreated if the service starts again
     *  (this singleton outlives TrackingService — WorkManager restarts it into the same process). */
    private var cameraThread: ExecutorCoroutineDispatcher? = null
    private var compositorJob: Job? = null

    private var clusterWindow: PreviewWindow? = null   // left camera, cluster display
    private var pipWindow: PreviewWindow? = null       // right camera, main screen (or cluster, #240)
    /** True while [clusterWindow] is the mirrored PiP on the main screen (this car has no
     *  projection display) — the cluster compositor must stay untouched then. */
    private var clusterOnMainScreen = false
    /** True while [pipWindow] carries the right camera on the cluster panel (#240) instead of
     *  the main screen. */
    private var pipOnCluster = false

    /** Whether the attached windows were built with the "both on the main screen" opt-in on. */
    private var mirrorByChoice = false
    /** Same for the "both on the cluster" opt-in (#240). */
    private var clusterByChoice = false
    /** [blindSpotRoutingReason] of the attached windows, for the show log. */
    private var routingReason = "none"
    /** Geometry the PiP window currently carries; a mismatch with the settings re-applies it. */
    private var appliedPipRect: Rect? = null
    /** Geometry the left main-screen window currently has; null when there is no such window. */
    private var appliedLeftRect: Rect? = null
    /** Projection-overlay attach counter as of our own attach; a later value means the overlay
     *  was (re)added above our cluster window and we have to re-attach on top of it. */
    private var lastOverlayEpoch = 0
    /** Windows whose removeView threw for a reason other than "already detached": retried on
     *  every tick and in [stop] rather than dropped, or the overlay would leak. */
    private val pendingDetach = mutableListOf<PreviewWindow>()

    private var shownSide = BlindSpotSide.NONE
    /** elapsedRealtime of the last transition to a shown side; the stall watchdog counts from here. */
    private var shownAt = 0L
    private val backoff = BlindSpotBackoff()
    /** Last seen state of the factory 360 view, so only the transition is logged. */
    private var lastNativeCameraForeground = false
    /** Last raw turn-signal mask seen on the push channel, for the dump; null until one arrives. */
    @Volatile private var lastTurnSignal: Int? = null
    /** elapsedRealtime of [lastTurnSignal]. */
    @Volatile private var lastTurnSignalAt = 0L
    /** Last arming decision from the 1 s poll and why, for the dump; also drives the transition log. */
    @Volatile private var lastArmed = false
    @Volatile private var lastArmedReason = "unknown"
    /** Last late-frame luma per side (#409, #397), for the dump; null until one was measured. */
    @Volatile private var lateLumaLeft: Int? = null
    @Volatile private var lateLumaRight: Int? = null
    @Volatile private var apaProbeDone = false
    private val sideLumasForProbe: () -> Pair<String, String> = {
        BlindSpotApaProbe.formatSideLuma(clusterWindow?.currentLuma, lateLumaLeft) to
            BlindSpotApaProbe.formatSideLuma(pipWindow?.currentLuma, lateLumaRight)
    }
    /** True while the loss watchdog is closing the pipeline, so only the transition is logged. */
    private var telemetryLost = false
    private var cameraOpen = false
    private var compositorPowered = false   // last CONFIRMED compositor state
    private var compositorTarget = false    // last requested state, in flight or applied
    private var discovered = false

    private var windowsAttachedAt = 0L
    private var cameraOpenedAt = 0L
    /** Whether the last tick's decision wanted the camera; its rising edge is a show request. */
    private var cameraWanted = false
    private val showLog = BlindSpotShowLog()
    private var coolingSince = 0L
    private var tearingDown = false

    /** Called from TrackingService.onCreate; the scope dies with the service, and so does the loop. */
    fun start(scope: CoroutineScope) {
        serviceScope = scope
        pushWatcher?.cancel()
        pushWatcher = scope.launch {
            fidPush.events.collect { event ->
                if (isWakeFid(event.fid)) wake.trySend(Unit)
                if (event.fid == com.bydmate.app.data.nativestack.FidAddresses.fid("turnSignal")) {
                    lastTurnSignal = event.intValue
                    lastTurnSignalAt = SystemClock.elapsedRealtime()
                }
            }
        }
    }

    fun stop() {
        fastLoop?.cancel()
        fastLoop = null
        pushWatcher?.cancel()
        pushWatcher = null
        serviceScope = null
        ownScope.launch {
            teardownNow("service stop")
            retryPendingDetach()
            cameraThread?.close()
            cameraThread = null
            // Drop any straggler compositor job; the scope itself stays usable for a restart.
            ownScope.coroutineContext[Job]?.cancelChildren()
        }
    }

    /**
     * Arming gate on the main poll: the fast loop (and the daemon traffic it makes) only runs
     * while the feature is on, the car is out of reverse and at or near the show threshold.
     */
    fun onPollSnapshot(data: DiParsData) {
        val armed = blindSpotArmed(prefs.enabled, data.gear, data.speed, prefs.thresholdKmh)
        val reason = blindSpotArmedReason(prefs.enabled, data.gear, data.speed, prefs.thresholdKmh)
        if (armed != lastArmed) {
            Log.i(TAG, "armed=$armed reason=$reason speed=${data.speed} gear=${data.gear}")
            Trace.event(TraceArea.CAMERA, "armed", "on" to armed, "reason" to reason, "speed" to data.speed, "gear" to data.gear)
            lastArmed = armed
        }
        lastArmedReason = reason
        if (armed) startFastLoop() else stopFastLoop()
    }

    /** Dump lines for the settings dump's "--- blind spot ---" section: enable switch, threshold,
     *  the arming gate and why, the last turn-signal push, the addresses the fast loop reads on
     *  this car, whether the vendor camera stack and the factory 360 view are in the way, and the
     *  camera lookup itself — the probe journal runs before log recording starts, so without these
     *  two lines a car that finds no camera sends a dump that cannot say why. */
    fun dumpLines(): List<String> {
        val turnSignal = lastTurnSignal
        val cameraStack = when {
            !discovered -> "untested"
            probe.cameraId >= 0 -> "available"
            else -> "unavailable"
        }
        return listOf(
            "enabled=${prefs.enabled}",
            "threshold_kmh=${prefs.thresholdKmh} max_show_sec=${prefs.maxShowSec}",
            "both_on_main=${prefs.bothOnMain} both_on_cluster=${prefs.bothOnCluster}",
            "armed=$lastArmed",
            "reason=$lastArmedReason",
            if (turnSignal != null) {
                "last_turn_signal=$turnSignal age=${SystemClock.elapsedRealtime() - lastTurnSignalAt}ms"
            } else {
                "last_turn_signal=(none)"
            },
            "batch=" + blindSpotBatchFields(prefs.bsdGlow).joinToString(" ") { (field, _) ->
                val address = FidAddresses.of(field)
                "$field ${address.device}/${address.fid}"
            },
            "native_camera_foreground=${cameraStateMonitor.active.value}",
            "camera_stack=$cameraStack",
            "camera_probe=" +
                probe.discoverJournal.joinToString(" | ").ifEmpty { "(not run)" },
            "camera_log=" +
                probe.log.value.takeLast(DUMP_LOG_LINES).joinToString(" | ").ifEmpty { "(empty)" },
            lateLumaDumpLine(lateLumaLeft, lateLumaRight),
        )
    }

    private fun startFastLoop() {
        if (fastLoop?.isActive == true) return
        val scope = serviceScope ?: return
        Log.i(TAG, "fast loop start")
        showLimit.reset()
        telemetry.reset(SystemClock.elapsedRealtime())
        telemetryLost = false
        fastLoop = scope.launch(Dispatchers.Main) {
            while (isActive) {
                tick()
                // At most TICK_MS, less when the car pushes a blinker/gear/BSD change first.
                withTimeoutOrNull(TICK_MS) { wake.receive() }
            }
        }
    }

    /** True for the fids whose change is worth a tick of its own, at the addresses in force now. */
    private fun isWakeFid(fid: Int): Boolean =
        WAKE_FIELDS.any { com.bydmate.app.data.nativestack.FidAddresses.fid(it) == fid }

    private fun stopFastLoop() {
        val loop = fastLoop ?: return
        fastLoop = null
        loop.cancel()
        Log.i(TAG, "fast loop stop")
        ownScope.launch { teardownNow("disarmed") }
    }

    /** Cancels the loop we are currently running in; the teardown must already be done. */
    private fun cancelFastLoop() {
        val loop = fastLoop ?: return
        fastLoop = null
        loop.cancel()
    }

    private suspend fun tick() {
        retryPendingDetach()

        // The switch can go off mid-drive, and the preference is all the settings card writes.
        // Checked before anything else so the camera never outlives the switch by a tick.
        if (!prefs.enabled) {
            awaitTeardown("feature switched off")
            cancelFastLoop()
            return
        }

        // The screen preference can flip mid-drive too, and the routing is decided once, at
        // attach time. Comparing against the preference the attached windows were built from
        // keeps this off the display manager on every tick.
        val screenPrefsChanged =
            mirrorByChoice != prefs.bothOnMain || clusterByChoice != prefs.bothOnCluster
        if ((clusterWindow != null || pipWindow != null) && screenPrefsChanged) {
            awaitTeardown("blind-spot screen preference changed")
            return
        }

        // Our cluster windows and the navigation projection overlay share the display AND the
        // window type, so z-order is attach order: an overlay added after us covers us. Only a
        // full teardown fixes it — the camera surfaces are bound to these windows' TextureViews,
        // so re-attaching means re-opening the camera anyway. The mirrored main-screen fallback
        // is on another display and never collides.
        if (anyWindowOnCluster()) {
            val epoch = ClusterProjectionManager.overlayEpoch()
            if (epoch != lastOverlayEpoch) {
                awaitTeardown("projection overlay restacked above camera")
                lastOverlayEpoch = epoch
            }
        }

        val glow = prefs.bsdGlow
        val pairs = helper.readBatch(blindSpotBatchItems(glow))
        val now = SystemClock.elapsedRealtime()
        val sample = pairs?.let {
            BlindSpotSample(it.intAt(INDEX_BLINK), it.floatAt(INDEX_SPEED), it.intAt(INDEX_GEAR))
        }
        val state = telemetry.onSample(sample, now)
        if (state.mustClose) {
            // Edge, not level: a held loss must not write a line every 150 ms, but a silent
            // exit leaves nothing in the log at all (Song DiLink 4.0, 2026-09-18).
            if (!telemetryLost) {
                telemetryLost = true
                Log.w(
                    TAG,
                    "telemetry lost: blink=${sample?.blink} speed=${sample?.speedKmh} " +
                        "gear=${sample?.gear} readFailures=${telemetry.readFailures}",
                )
            }
            if (anythingUp()) awaitTeardown("telemetry lost")
            return
        }
        telemetryLost = false

        // A missing gear is not "not reverse": fall back to the last snapshot that read cleanly,
        // which the loss watchdog above keeps younger than 3 s.
        val gearIsReverse = (sample?.gear ?: state.lastValid?.gear) == BLIND_SPOT_GEAR_REVERSE
        val nativeCameraForeground = cameraStateMonitor.active.value
        if (nativeCameraForeground != lastNativeCameraForeground) {
            lastNativeCameraForeground = nativeCameraForeground
            val verb = if (nativeCameraForeground) "closed" else "may warm again"
            Log.i(TAG, "native camera foreground=$nativeCameraForeground: blind-spot $verb")
            Trace.event(TraceArea.CAMERA, "native-360", "on" to nativeCameraForeground)
            clusterJournal.append(
                "camera: native 360 ${if (nativeCameraForeground) "up, close" else "down, may warm again"}"
            )
        }
        val decision = decideBlindSpot(
            BlindSpotInput(
                blink = sample?.blink,
                speedKmh = sample?.speedKmh,
                gearIsReverse = gearIsReverse,
                thresholdKmh = prefs.thresholdKmh,
                telemetryAgeMs = state.ageMs,
                nativeCameraForeground = nativeCameraForeground,
            )
        )
        // Fed every tick that gets a decision, reverse and the 360 included, so any interruption
        // restarts the show timer. A failed blink read keeps the last clean mask: one missed read
        // must not count as the signal changing and bring a cut window back.
        val maxShowSec = prefs.maxShowSec
        val wasExpired = showLimit.expired
        val show = showLimit.apply(
            decision.show, blindSpotSignalSide(sample?.blink ?: state.lastValid?.blink), now, maxShowSec)
        if (showLimit.expired && !wasExpired) {
            Log.i(TAG, "show limit: ${decision.show} hidden after $maxShowSec s")
            Trace.event(TraceArea.CAMERA, "show-limit", "side" to decision.show, "sec" to maxShowSec)
        }

        if (gearIsReverse) {
            if (anythingUp()) awaitTeardown("reverse")
            return
        }
        // The factory 360 owns the screen like reverse does, and a camera kept warm under it
        // streams two previews nobody sees: the 360 stuttered (tester dump 2026-10-03).
        if (nativeCameraForeground) {
            if (anythingUp()) awaitTeardown("native 360")
            return
        }

        // A fresh signal cancels the error backoff once: the driver is asking for the view now.
        // Edge, not level — otherwise a held blinker would retry the camera every tick.
        backoff.request(decision.show)

        // Looked up once the loop is armed rather than on the first blinker, so the first show
        // of the drive does not wait for the vendor lookup on top of the open.
        if (!discovered) discoverCamera()

        val askedSide = blindSpotSignalSide(sample?.blink)
        if (decision.cameraWarm && !cameraWanted) showLog.requested(askedSide, cameraOpen, now)
        cameraWanted = decision.cameraWarm

        if (decision.cameraWarm) {
            coolingSince = 0L
            ensureWarm(now)
        } else {
            if (coolingSince == 0L) coolingSince = now
            if (now - coolingSince >= COOL_DOWN_MS && anythingUp()) {
                val why = if (askedSide == BlindSpotSide.NONE) "signal off" else "below speed"
                awaitTeardown("$why for ${COOL_DOWN_MS / 1000} s")
            }
        }

        applyPipGeometry()
        applyShow(if (cameraOpen) show else BlindSpotSide.NONE)
        if (glow && pairs != null) {
            clusterWindow?.setGlow(
                shownSide == BlindSpotSide.LEFT && pairs.intAt(INDEX_BSD_LEFT) == BSD_OBJECT)
            pipWindow?.setGlow(
                shownSide == BlindSpotSide.RIGHT && pairs.intAt(INDEX_BSD_RIGHT) == BSD_OBJECT)
        }
    }

    /** Brings up the windows and the camera, and watches the two ways they fail to start. */
    private suspend fun ensureWarm(now: Long) {
        if (backoff.blocked(now)) return
        // The daemon died (#552): an event or a close, not a failed open, so it is caught here,
        // before another tick feeds its crash loop; also after a teardown closed the camera.
        if (probe.daemonDied) return failCamera("daemon died", now, fatal = true)

        // The camera lookup comes before the windows: a car with no camera stack at all (Song
        // DiLink 4.0, 2026-09-18 — BmmCameraInfo missing) must not get windows that nothing will
        // ever draw into, flashing on every blinker tick.
        if (!discovered || (probe.cameraId < 0 && now - probe.lastDiscoverAt >= REDISCOVER_MS)) {
            discoverCamera()
        }
        if (backoff.tripped) return
        if (probe.cameraId < 0) {
            // Wait out the rest of the lookup interval, not a fresh one: a blinker pulled again
            // at second 50 must not push the next lookup from 60 to 110.
            clusterJournal.append("camera: none found, next lookup in ${REDISCOVER_MS / 1000} s")
            backoff.fail(probe.lastDiscoverAt, REDISCOVER_MS)
            return
        }

        if (clusterWindow == null && pipWindow == null) {
            attachWindows()
            windowsAttachedAt = now
            // Nothing attached at all (no overlay permission, WindowManager refused): back off
            // instead of hammering addView every tick.
            if (clusterWindow == null && pipWindow == null) failCamera("no window", now)
            return
        }

        if (!cameraOpen) {
            val surfaces = buildMap {
                clusterWindow?.surface?.let { put(PREVIEW_INDEX_LEFT, it) }
                pipWindow?.surface?.let { put(PREVIEW_INDEX_RIGHT, it) }
            }
            if (surfaces.size < attachedWindowCount()) {
                if (now - windowsAttachedAt >= SURFACE_TIMEOUT_MS) failCamera("no surface", now)
                return
            }
            val opened = backoff.open(now, RETRY_DELAY_MS, cameraDispatcher(), probe, surfaces)
            if (!opened) return failCamera("open failed", now, fatal = probe.daemonDied, countOpenFailure = true)
            // The windows can have gone away while the vendor stack was opening (a teardown from
            // the poll thread, a destroyed surface): do not keep a camera nobody can see.
            if (clusterWindow == null && pipWindow == null) {
                withContext(cameraDispatcher()) { probe.close("windows gone") }
                return
            }
            cameraOpen = true
            cameraOpenedAt = now
            Log.i(TAG, "camera warm on indexes ${surfaces.keys.joinToString()}")
            clusterJournal.append("camera: open indexes=${surfaces.keys.joinToString()}")
            return
        }

        // The first update after open carries a stale buffer, so #2 is the first honest frame.
        val gotFrame = clusterWindow?.hasValidFrame == true || pipWindow?.hasValidFrame == true
        if (!gotFrame) {
            if (now - cameraOpenedAt >= FIRST_FRAME_TIMEOUT_MS) failCamera("no frame", now)
            return
        }
        if (!probe.daemonDied) backoff.resetOpenFailures()
        if (showLog.awaitingFrame) {
            val window = if (showLog.side == BlindSpotSide.RIGHT) pipWindow else clusterWindow
            // Only a frame of the side asked for ends the measurement; the other window's does not.
            window?.validFrameAt?.takeIf { it > 0L }?.let { showLog.firstFrame(it, cameraOpenedAt) }
        }

        // The vendor stream can go quiet while the camera stays open (field 2026-08-25): the
        // TextureView keeps the last buffer, so every following blinker shows a frozen picture.
        // Only the shown window proves it — a hidden one is off screen and may not be redrawn.
        // Measured from the show, not from the last frame: a window parked off screen may have
        // stopped updating long ago, and the stream needs a moment to catch up once it is shown.
        val clusterStalled = clusterWindow?.let {
            blindSpotFrameStalled(
                shownSide == BlindSpotSide.LEFT, it.hasValidFrame, maxOf(it.lastFrameAt, shownAt), now)
        } ?: false
        val pipStalled = pipWindow?.let {
            blindSpotFrameStalled(
                shownSide == BlindSpotSide.RIGHT, it.hasValidFrame, maxOf(it.lastFrameAt, shownAt), now)
        } ?: false
        if (clusterStalled || pipStalled) failCamera("frame stall", now)
    }

    private suspend fun discoverCamera() {
        discovered = true
        withContext(cameraDispatcher()) { probe.discover() }
        Log.i(TAG, "camera discover: id=${probe.cameraId} " + probe.discoverJournal.joinToString(" | "))
        // The ADS/MDC surround view (#552) is not ours to open: no lookup every REDISCOVER_MS either.
        if (probe.mdcAvm) backoff.trip("avm supplier mdc")
    }

    /** [fatal]: the camera daemon died; [countOpenFailure]: a failed open, counted toward the breaker (#552). */
    private suspend fun failCamera(reason: String, now: Long, fatal: Boolean = false, countOpenFailure: Boolean = false) {
        Log.w(TAG, "camera error: $reason; retry in ${RETRY_DELAY_MS / 1000} s")
        Trace.event(TraceArea.CAMERA, "fail", "reason" to reason)
        clusterJournal.append("camera: error $reason, retry in ${RETRY_DELAY_MS / 1000} s")
        // Recorded first: the fast loop can be cancelled while it waits for the teardown (#552).
        backoff.onFailure(reason, now, RETRY_DELAY_MS, fatal, countOpenFailure)
        awaitTeardown(reason)
    }

    private fun attachedWindowCount(): Int =
        (if (clusterWindow != null) 1 else 0) + (if (pipWindow != null) 1 else 0)

    private fun anythingUp(): Boolean =
        clusterWindow != null || pipWindow != null || cameraOpen || probe.isOpen || compositorPowered || compositorTarget

    /** True while a window of ours sits on the projection display, whichever side it carries. */
    private fun anyWindowOnCluster(): Boolean =
        (clusterWindow != null && !clusterOnMainScreen) || (pipWindow != null && pipOnCluster)

    /** Where [side]'s window actually is right now, for the log: none when it never attached. */
    private fun shownTarget(side: BlindSpotSide): String {
        val window = when (side) {
            BlindSpotSide.LEFT -> clusterWindow
            BlindSpotSide.RIGHT -> pipWindow
            BlindSpotSide.NONE -> null
        }
        val onMain = if (side == BlindSpotSide.LEFT) clusterOnMainScreen else !pipOnCluster
        return when {
            window == null -> "none"
            onMain -> "main"
            else -> "cluster"
        }
    }

    private suspend fun attachWindows() {
        BlindSpotOverlayAccess.ensureViaHelper(context, helper)
        // Read BEFORE the addView below: an overlay added between this read and our attach shows
        // up as a mismatch on the next tick, which costs one redundant re-attach — the other
        // order would miss it and leave the camera buried under the overlay.
        lastOverlayEpoch = ClusterProjectionManager.overlayEpoch()
        // No projection display (non-Leopard-3 trims, or the cluster is not fissioned), or the
        // driver asked for both cameras on the main screen (#183): the left camera falls back to a
        // mirrored window there, and setClusterContainerMode is never called — powering a
        // compositor that does not exist, or that the driver opted out of, would black the cluster
        // out. The "both on the cluster" opt-in (#240) moves the right camera there as well.
        mirrorByChoice = prefs.bothOnMain
        clusterByChoice = prefs.bothOnCluster
        val panel = clusterDisplay()
        routingReason = blindSpotRoutingReason(mirrorByChoice, clusterByChoice, panel != null)
        fun screenOf(side: BlindSpotSide) =
            blindSpotScreen(side, mirrorByChoice, clusterByChoice, panel != null)
        if (panel == null || screenOf(BlindSpotSide.LEFT) == BlindSpotScreen.MAIN) {
            attachMirrorWindow()
        } else {
            clusterWindow = attachClusterWindow(panel, "cluster", BlindSpotSide.LEFT)
        }
        if (panel != null && screenOf(BlindSpotSide.RIGHT) == BlindSpotScreen.CLUSTER) {
            pipWindow = attachClusterWindow(panel, "cluster-right", BlindSpotSide.RIGHT)
            pipOnCluster = pipWindow != null
        } else {
            val rect = pipRect()
            val pip = PreviewWindow("pip", BlindSpotSide.RIGHT, rotatable = true)
            if (pip.attach(context, pipParams(rect), offscreenX(rect.width()))) {
                pipWindow = pip
                appliedPipRect = rect
            }
        }
        Log.i(
            TAG,
            "windows: left=${shownTarget(BlindSpotSide.LEFT)} " +
                "right=${shownTarget(BlindSpotSide.RIGHT)} reason=$routingReason",
        )
    }

    /**
     * A camera window on the cluster panel, in [clusterGeometry]. Both sides get the same
     * geometry when they share the panel (#240): only one is on screen at a time, the other is
     * parked off screen like every hidden window.
     */
    private fun attachClusterWindow(display: Display, label: String, side: BlindSpotSide): PreviewWindow? {
        val geo = clusterGeometry(display) ?: return null
        val params = WindowManager.LayoutParams(
            geo.width, geo.height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            OVERLAY_FLAGS,
            // TRANSLUCENT let the navi underneath bleed through on-car; the window is
            // parked off screen instead, which works on an opaque format too.
            PixelFormat.OPAQUE,
        ).apply {
            // Absolute position on the panel, and hiding the window means moving it
            // off screen — both need the corner gravity.
            gravity = Gravity.TOP or Gravity.START
            x = geo.xOffset
            y = geo.yOffset
        }
        val window = PreviewWindow(label, side, rotatable = false)
        val displayContext = context.createDisplayContext(display)
        return if (window.attach(displayContext, params, offscreenX(geo.width))) window else null
    }

    /**
     * Cluster window in the geometry the driver already tuned for the navigation projection: the
     * same preferences and the same formula, so the camera covers exactly the area the map does.
     * On cars whose visible cluster zone is smaller than the projection display (Sea Lion 07) a
     * full-panel window would spill past the zone. The content scale is deliberately not read —
     * it sets the interface density inside the navi window and means nothing to a camera frame.
     * The defaults (full size, centered) give the whole panel, which is what this window was.
     */
    private fun clusterGeometry(display: Display): ClusterGeometry? {
        val metrics = realMetrics(display)
        val prefs = context.getSharedPreferences(
            ClusterProjectionManager.PREFS_NAME, Context.MODE_PRIVATE)
        return geometryFor(
            ClusterMode.FULLSCREEN,
            metrics.widthPixels,
            metrics.heightPixels,
            prefs.getInt(ClusterProjectionManager.KEY_WIDTH_PCT, MAX_PROJECTION_PCT),
            prefs.getInt(ClusterProjectionManager.KEY_HEIGHT_PCT, MAX_PROJECTION_PCT),
            prefs.getInt(ClusterProjectionManager.KEY_OFFSET_X_PCT, CENTER_OFFSET_PCT),
            prefs.getInt(ClusterProjectionManager.KEY_OFFSET_Y_PCT, CENTER_OFFSET_PCT),
        )
    }

    /** Left camera on a car without a cluster to project onto: its own place once the driver set
     *  one (#183), the right PiP mirrored across the screen until then. */
    private fun attachMirrorWindow() {
        val rect = leftPipRect()
        val window = PreviewWindow("left-pip", BlindSpotSide.LEFT, rotatable = true)
        if (window.attach(context, pipParams(rect), offscreenX(rect.width()))) {
            clusterWindow = window
            clusterOnMainScreen = true
            appliedLeftRect = rect
        }
    }

    /** Re-applies the PiP geometry after the user changed the width or dragged a window. */
    private fun applyPipGeometry() {
        // A right window on the cluster (#240) keeps the cluster geometry, not the PiP slider's.
        if ((pipWindow == null || pipOnCluster) && !clusterOnMainScreen) return
        val rect = pipRect()
        // The left window has its own saved corner, so it can move while the right one stands still.
        val left = if (clusterOnMainScreen) leftPipRect() else null
        if (rect == appliedPipRect && left == appliedLeftRect) return
        var applied = true
        pipWindow?.let { if (!it.setGeometry(rect, offscreenX(rect.width()))) applied = false }
        if (left != null) {
            clusterWindow?.let {
                if (!it.setGeometry(left, offscreenX(left.width()))) applied = false
            }
        }
        if (applied) {
            appliedPipRect = rect
            appliedLeftRect = left
        }
    }

    /** Main-screen PiP geometry: 16:9 of the width slider, at the corner the user dragged it to
     *  (the default slot until then), clamped to the screen. */
    private fun pipRect(): Rect {
        val metrics = realMetrics(defaultDisplay())
        return BlindSpotPreferences.placedPipRect(
            metrics.widthPixels, metrics.heightPixels, prefs.pipShape, prefs.pipXPx, prefs.pipYPx)
    }

    /** Geometry of the left window on the main screen; mirrors [pipRect] while it has no own place. */
    private fun leftPipRect(): Rect {
        val metrics = realMetrics(defaultDisplay())
        return BlindSpotPreferences.leftPipRect(
            metrics.widthPixels, metrics.heightPixels, prefs.pipShape,
            prefs.leftPipXPx, prefs.leftPipYPx, pipRect(),
        )
    }

    private fun pipParams(rect: Rect): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            rect.width(), rect.height(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            OVERLAY_FLAGS,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = rect.left
            y = rect.top
        }

    private fun offscreenX(width: Int): Int = -(width + OFFSCREEN_MARGIN_PX)

    /** Display of the cluster projection panel, or null when this car has none. */
    private fun clusterDisplay(): Display? {
        val display = blindSpotClusterDisplay(context)
        if (display == null) Log.i(TAG, "no projection display; cluster window skipped")
        return display
    }

    private fun defaultDisplay(): Display? =
        (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
            .getDisplay(Display.DEFAULT_DISPLAY)

    /** The app's own displayMetrics follow its window (split-screen shrinks them), so overlay
     *  geometry has to come from the display itself or the position drifts between shows. */
    private fun realMetrics(display: Display?): DisplayMetrics {
        if (display == null) return context.resources.displayMetrics
        @Suppress("DEPRECATION")
        return DisplayMetrics().also { display.getRealMetrics(it) }
    }

    /** Flips the windows; the state moves only once the flip actually landed, so a rejected
     *  updateViewLayout is retried on the next tick instead of being assumed applied. */
    private fun applyShow(side: BlindSpotSide) {
        if (side == shownSide) return
        val clusterOk = clusterWindow?.setShown(side == BlindSpotSide.LEFT) ?: true
        val pipOk = pipWindow?.setShown(side == BlindSpotSide.RIGHT) ?: true
        if (!clusterOk || !pipOk) {
            Log.w(TAG, "show $shownSide -> $side not applied; retrying next tick")
            return
        }
        val previous = shownSide
        shownSide = side
        if (side != BlindSpotSide.NONE) shownAt = SystemClock.elapsedRealtime()
        if (side == BlindSpotSide.NONE) {
            Log.i(TAG, "show $previous -> $side")
        } else {
            Log.i(TAG, "show $previous -> $side target=${shownTarget(side)} reason=$routingReason")
        }
        syncWidgetSuppression()
        // The compositor follows whether the shown side sits on the cluster: a flip between two
        // cluster windows (#240) keeps it up, so the panel never drops to the stock frame between
        // them; the window going off screen is what hides the old side.
        if (shownTarget(side) == "cluster") {
            requestCompositor(true)
        } else if (shownTarget(previous) == "cluster") {
            requestCompositor(false)
        }
        if (side != BlindSpotSide.LEFT) clusterWindow?.setGlow(false)
        if (side != BlindSpotSide.RIGHT) pipWindow?.setGlow(false)
    }

    /**
     * Keeps the floating dashboard widget out of the camera image: it is drawn above our window
     * on the main screen (VadimV, 2026-09-12). Nothing is persisted — the release just lets the
     * widget's own rules decide again, and a teardown releases it too, so it can never stay hidden.
     */
    private fun syncWidgetSuppression() {
        WidgetController.setSuppressed(
            WIDGET_SUPPRESS_REASON,
            blindSpotCoversMainScreen(shownSide, clusterOnMainScreen, !pipOnCluster),
        )
    }

    /** Fire-and-forget compositor switch for the show path; one job at a time. */
    private fun requestCompositor(on: Boolean) {
        if (on == compositorTarget) return
        // Only a window that actually sits on the projection display needs the compositor, and
        // only when the user lets us drive it (auto-container on, same gate as the projection);
        // the mirrored main-screen fallback must never touch a cluster that has none. Skipped on
        // the way UP, the target never flips, so no power-down runs on the way back either.
        // anyWindowOnCluster() already leaves the main-screen windows out.
        if (on && !cameraNeedsCompositor(
                ClusterProjectionManager.autoContainerEnabled(context),
                anyWindowOnCluster(),
                clusterOnMainScreen = false)) return
        compositorTarget = on
        compositorJob?.cancel()
        compositorJob = ownScope.launch { applyCompositor(on) }
    }

    /**
     * The cluster only shows our window while its compositor is powered (on-car 2026-07-31).
     * The projection check happens HERE, immediately before the call: a navigation projection
     * that started while this was queued owns the compositor, and powering it down would black
     * out the cluster under it.
     *
     * The two directions are deliberately asymmetric. Powering UP first and framing after keeps
     * the frame off a cluster that has nothing of ours on it. On the way DOWN the frame is
     * restored FIRST: the power-down blocks ~1 s over binder, and while CENTER still points at
     * the Android layer the driver sees it go black (on-car 2026-08-23). Restoring the stock
     * frame first makes the cut invisible — CENTER is already pointing away from our layer.
     */
    private suspend fun applyCompositor(on: Boolean) {
        // Journal into the cluster ring, not a camera one: #135 is about what the cluster shows
        // after a blind-spot alert, and the compositor switches of both owners have to be
        // readable on one timeline.
        if (!on && ClusterProjectionManager.isProjectionActive()) {
            // The camera stops needing the cluster right here even though the compositor stays
            // powered for the projection; the frame's own owner set decides whether that writes
            // anything back to the car.
            holdClusterFrame(false)
            Log.i(TAG, "compositor stays up: projection active")
            clusterJournal.append("camera: compositor power-down skipped (projection active)")
            compositorPowered = false
            compositorTarget = false
            return
        }
        // Unconditional on the way down, before the blocking call: restore is fail-soft and
        // idempotent, and a power-down that then fails only parks the camera window off screen
        // under a stock frame — the next transition retries the power-down, and a show re-applies
        // the frame.
        if (!on) holdClusterFrame(false)
        val ok = runCatching { helper.setClusterContainerMode(on) }.getOrDefault(false)
        // State follows the confirmed result: a failed call leaves the previous state, so the
        // next transition retries instead of assuming the cluster is where we asked for.
        if (ok) compositorPowered = on else compositorTarget = compositorPowered
        Log.i(TAG, "compositor power-${if (on) "up" else "down"} ok=$ok")
        clusterJournal.append("camera: compositor power-${if (on) "up" else "down"} ok=$ok")
        // Power-up only: an unpowered cluster has nothing of ours to frame, so the frame waits
        // for the CONFIRMED power-up.
        if (on && ok) holdClusterFrame(true)
    }

    /**
     * Takes or releases the platformized firmware's cluster frame (OTA V1.6) for the camera, on the
     * instance the navigation projection uses: a second one would race its re-assert job. A no-op
     * on every other firmware, and fail-soft: a frame problem must never break the camera flow.
     */
    private suspend fun holdClusterFrame(hold: Boolean) {
        runCatching {
            val frame = ClusterProjectionManager.frameFor(context)
            if (hold) frame.apply(helper, ClusterFrameUi7.Owner.CAMERA)
            else frame.restore(helper, ClusterFrameUi7.Owner.CAMERA)
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "cluster frame ${if (hold) "apply" else "restore"} failed: ${it.message}")
        }
    }

    /** Runs the teardown in [ownScope] (so a cancelled fast loop cannot abandon a half-closed
     *  camera) and waits for it. */
    private suspend fun awaitTeardown(reason: String) {
        ownScope.launch { teardownNow(reason) }.join()
    }

    private suspend fun teardownNow(reason: String) {
        if (!anythingUp()) return
        if (tearingDown) return
        tearingDown = true
        val openFor = if (cameraOpen) {
            " (camera open ${(SystemClock.elapsedRealtime() - cameraOpenedAt) / 1000.0} s)"
        } else {
            ""
        }
        Log.i(TAG, "teardown: $reason$openFor")
        try {
            // Camera first: nothing may write into a surface that is about to be released. The
            // probe counts too: an open the cancelled fast loop never got to record (#552).
            if (cameraOpen || probe.isOpen) {
                clusterJournal.append("camera: teardown $reason")
                withContext(cameraDispatcher()) { probe.close(reason) }
                cameraOpen = false
            }
            applyShow(BlindSpotSide.NONE)
            // Join, not just cancel: the blocking binder call inside cannot be interrupted, and
            // its confirmed result must land in compositorPowered before the check below, or a
            // power-up that completes after we looked leaves the cluster black.
            compositorJob?.cancelAndJoin()
            compositorJob = null
            compositorTarget = false
            if (compositorPowered) applyCompositor(false)
            releaseWindow(clusterWindow)
            clusterWindow = null
            clusterOnMainScreen = false
            mirrorByChoice = false
            clusterByChoice = false
            releaseWindow(pipWindow)
            pipWindow = null
            pipOnCluster = false
            appliedPipRect = null
            appliedLeftRect = null
        } finally {
            // No windows left, so nothing is shown regardless of where the flips left them.
            shownSide = BlindSpotSide.NONE
            // Nothing is shown any more, so the widget comes back even if applyShow above failed.
            syncWidgetSuppression()
            windowsAttachedAt = 0L
            cameraOpenedAt = 0L
            coolingSince = 0L
            // The next signal is a fresh request, whatever closed this one.
            cameraWanted = false
            showLog.reset()
            tearingDown = false
        }
    }

    private fun releaseWindow(window: PreviewWindow?) {
        if (window == null) return
        if (!window.detach()) pendingDetach += window
    }

    private fun retryPendingDetach() {
        if (pendingDetach.isEmpty()) return
        pendingDetach.removeAll { it.detach() }
        if (pendingDetach.isNotEmpty()) {
            Log.w(TAG, "${pendingDetach.size} window(s) still attached; retrying next tick")
        }
    }

    private fun cameraDispatcher(): ExecutorCoroutineDispatcher =
        cameraThread ?: Executors.newSingleThreadExecutor { r -> Thread(r, "blind-spot-camera") }
            .asCoroutineDispatcher().also { cameraThread = it }

    /**
     * One overlay window: the camera preview plus the BSD border drawn around it.
     * Hidden by moving it off screen rather than by visibility or window alpha, so the vendor
     * keeps filling the SurfaceTexture and a show costs one updateViewLayout.
     */
    private inner class PreviewWindow(
        private val label: String,
        /** Which camera fills this window; the crop turns the picture by it (#207). */
        private val side: BlindSpotSide,
        /** Main-screen PiP: only those follow the "portrait window" setting. */
        private val rotatable: Boolean,
    ) : TextureView.SurfaceTextureListener {
        private var wm: WindowManager? = null
        private var params: WindowManager.LayoutParams? = null
        private var container: View? = null
        private var textureView: TextureView? = null
        private var glow: View? = null
        private var glowAnimator: ValueAnimator? = null
        private var frames = 0
        /** First valid frame luma on this surface, for the one-time APA probe (#409). */
        private var firstLuma: Int? = null

        /** The second luma look of this surface (#409, #397) was taken. */
        private var lateLumaDone = false

        /** elapsedRealtime of the last surface update; read from the fast loop, written on Main. */
        @Volatile var lastFrameAt = 0L
            private set

        /** elapsedRealtime of the first honest frame ([hasValidFrame]); 0 until there is one. */
        @Volatile var validFrameAt = 0L
            private set

        private var shownX = 0
        private var hiddenX = 0
        private var shown = false

        var surface: Surface? = null
            private set

        val hasValidFrame: Boolean get() = frames >= 2

        val currentLuma: Result<Int?> get() = frameLuma(textureView)

        fun attach(
            windowContext: Context,
            layoutParams: WindowManager.LayoutParams,
            offscreenX: Int,
        ): Boolean = try {
            val texture = TextureView(windowContext).apply {
                surfaceTextureListener = this@PreviewWindow
                setOpaque(true)
            }
            val border = View(windowContext).apply {
                background = GradientDrawable().apply {
                    setStroke(
                        (GLOW_STROKE_DP * windowContext.resources.displayMetrics.density).roundToInt(),
                        GLOW_COLOR,
                    )
                    setColor(Color.TRANSPARENT)
                }
                visibility = View.GONE
            }
            val frame = FrameLayout(windowContext).apply {
                setBackgroundColor(Color.BLACK)
                addView(texture, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                addView(border, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            }
            shownX = layoutParams.x
            hiddenX = offscreenX
            layoutParams.x = hiddenX
            val windowManager =
                windowContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager.addView(frame, layoutParams)
            wm = windowManager
            params = layoutParams
            container = frame
            textureView = texture
            glow = border
            Log.i(TAG, "$label window attached rotated=$rotated")
            true
        } catch (e: Throwable) {
            Log.w(TAG, "$label window failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        }

        /** True when the window is in the requested state; false when the flip was rejected. */
        fun setShown(shown: Boolean): Boolean {
            val view = container ?: return true
            val p = params ?: return true
            if (this.shown == shown) return true
            val previous = p.x
            p.x = if (shown) shownX else hiddenX
            return runCatching { wm?.updateViewLayout(view, p) }
                .onSuccess { this.shown = shown }
                .onFailure {
                    p.x = previous
                    Log.w(TAG, "$label show=$shown failed: ${it.javaClass.simpleName}: ${it.message}")
                }
                .isSuccess
        }

        /** New size and working position; a hidden window stays off screen with the new size. */
        fun setGeometry(rect: Rect, offscreenX: Int): Boolean {
            val view = container ?: return true
            val p = params ?: return true
            val prevShownX = shownX
            val prevHiddenX = hiddenX
            val prevWidth = p.width
            val prevHeight = p.height
            val prevX = p.x
            val prevY = p.y
            shownX = rect.left
            hiddenX = offscreenX
            p.width = rect.width()
            p.height = rect.height()
            p.y = rect.top
            p.x = if (shown) shownX else hiddenX
            return runCatching { wm?.updateViewLayout(view, p) }
                .onFailure {
                    // Rejected geometry must not stay in the fields: the next setShown would
                    // apply a position the window manager never accepted.
                    shownX = prevShownX
                    hiddenX = prevHiddenX
                    p.width = prevWidth
                    p.height = prevHeight
                    p.x = prevX
                    p.y = prevY
                    Log.w(TAG, "$label geometry failed: ${it.javaClass.simpleName}: ${it.message}")
                }
                .isSuccess
        }

        fun setGlow(active: Boolean) {
            val border = glow ?: return
            if (active == (glowAnimator != null)) return
            if (!active) {
                glowAnimator?.cancel()
                glowAnimator = null
                border.visibility = View.GONE
                return
            }
            border.visibility = View.VISIBLE
            glowAnimator = ValueAnimator.ofFloat(1f, GLOW_MIN_ALPHA).apply {
                duration = GLOW_HALF_PERIOD_MS
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { border.alpha = it.animatedValue as Float }
                start()
            }
        }

        /**
         * Removes the window. Returns false when it may still be on screen — the caller keeps
         * the object and retries, since dropping the references here would leak the overlay for
         * the life of the process. "Not attached" (IllegalArgumentException) counts as removed.
         */
        fun detach(): Boolean {
            setGlow(false)
            val view = container ?: return true
            val error = runCatching { wm?.removeView(view) }.exceptionOrNull()
            if (error != null && error !is IllegalArgumentException) {
                Log.w(TAG, "$label window remove failed: ${error.javaClass.simpleName}: ${error.message}")
                return false
            }
            if (error != null) Log.i(TAG, "$label window was already detached")
            container = null
            surface?.release()
            surface = null
            textureView = null
            glow = null
            params = null
            wm = null
            frames = 0
            firstLuma = null
            lateLumaDone = false
            lastFrameAt = 0L
            validFrameAt = 0L
            shown = false
            Log.i(TAG, "$label window removed")
            return true
        }

        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
            surface?.release()
            surface = Surface(texture)
            frames = 0
            firstLuma = null
            lateLumaDone = false
            lastFrameAt = 0L
            validFrameAt = 0L
            applyCrop(width, height)
            // The camera is opened on demand, and this surface is what the open waits for.
            wake.trySend(Unit)
        }

        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
            applyCrop(width, height)
        }

        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
            // We keep ownership (false) and release the buffer ourselves only after the vendor
            // stack is closed — returning true would free it while the camera may still write.
            ownScope.launch {
                teardownNow("$label surface destroyed")
                runCatching { texture.release() }
            }
            return false
        }

        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
            val now = SystemClock.elapsedRealtime()
            if (frames < 2 && ++frames == 2) {
                validFrameAt = now
                // The frame counter cannot tell a black frame from a picture, and the side views
                // of the non-panoramic cameras stayed black on some cars (#409, #397).
                if (blindSpotLumaChecked(probe.cameraTag)) {
                    val result = frameLuma(textureView)
                    firstLuma = result.getOrNull()
                    val luma = result.lumaText()
                    Log.i(TAG, "first frame luma $label side=$side tag=${probe.cameraTag}: $luma")
                    Trace.event(TraceArea.CAMERA, "first-frame-luma", "side" to side, "luma" to luma)
                }
            }
            if (lateLumaDue(validFrameAt, now, lateLumaDone) && blindSpotLumaChecked(probe.cameraTag)) {
                lateLumaDone = true
                val result = frameLuma(textureView)
                val lateLuma = result.getOrNull()
                val luma = result.lumaText()
                Log.i(TAG, "late frame luma $label side=$side tag=${probe.cameraTag}: $luma")
                Trace.event(TraceArea.CAMERA, "late-frame-luma", "side" to side, "luma" to luma)
                when (side) {
                    BlindSpotSide.LEFT -> lateLumaLeft = lateLuma
                    BlindSpotSide.RIGHT -> lateLumaRight = lateLuma
                    BlindSpotSide.NONE -> Unit
                }
                if (BlindSpotApaProbe.shouldProbe(probe.cameraTag, firstLuma, lateLuma, apaProbeDone)) {
                    apaProbeDone = true
                    ownScope.launch { BlindSpotApaProbe.run(context, probe, cameraDispatcher(), sideLumasForProbe) }
                }
            }
            lastFrameAt = now
        }

        /** True while this window shows the picture turned a quarter-turn (#207). */
        private val rotated: Boolean get() = rotatable && prefs.pipRotate90

        /** Centered crop of the side buffer to the window's own aspect, scaled to fill it —
         *  the cluster (1280×480) and the 16:9 PiP need different crops of the same source. */
        private fun applyCrop(width: Int, height: Int) {
            if (width <= 0 || height <= 0) return
            val view = textureView ?: return
            view.setTransform(BlindSpotCrop.cropMatrix(rotated, side, width, height))
        }
    }

    private companion object {
        const val TAG = BLIND_SPOT_TAG
        /** Suppression key handed to WidgetController while a window covers the main screen. */
        const val WIDGET_SUPPRESS_REASON = "blind-spot camera"

        const val INDEX_BLINK = 0
        const val INDEX_SPEED = 1
        const val INDEX_GEAR = 2
        const val INDEX_BSD_LEFT = 3
        const val INDEX_BSD_RIGHT = 4

        /** BSD fid: 2 = an object is in the blind spot. */
        const val BSD_OBJECT = 2

        /** AVM preview indexes on Leopard 3 (on-car sweep): 2 = left side, 3 = right side. */
        const val PREVIEW_INDEX_LEFT = 2
        const val PREVIEW_INDEX_RIGHT = 3

        /** FidMap fields whose push event wakes the fast loop early. */
        private val WAKE_FIELDS = listOf("turnSignal", "gear", "bsdLeft", "bsdRight")

        const val TICK_MS = 150L
        const val COOL_DOWN_MS = 10_000L
        const val SURFACE_TIMEOUT_MS = 8_000L
        const val FIRST_FRAME_TIMEOUT_MS = 3_000L
        const val RETRY_DELAY_MS = 3_000L
        /** Quiet time between two camera lookups on a car where none of the tags answered. */
        const val REDISCOVER_MS = 60_000L
        /** Probe log lines carried into the dump; the rest stays in the in-memory ring. */
        const val DUMP_LOG_LINES = 12
        const val GLOW_HALF_PERIOD_MS = 800L
        const val GLOW_MIN_ALPHA = 0.35f

        /** Extra px past the edge so a hidden window cannot show a seam. */
        const val OFFSCREEN_MARGIN_PX = 100

        // Deliberately no FLAG_NOT_TOUCHABLE: stock AOSP (DisplayPolicy.adjustWindowParamsLw)
        // clamps a system-alert window that is NOT_TOUCHABLE and not a trusted overlay down to
        // the maximum obscuring opacity for touch (0.8), and re-applies it on every relayout, so
        // the camera picture showed through whatever was underneath. On-car probe A..F
        // (2026-08-02): the same window without the flag comes back alpha=1.0, and the trusted
        // overlay flag cannot be set from an app uid. The price is that a shown window swallows
        // the touches inside its bounds; a hidden one is off screen and swallows none.
        const val OVERLAY_FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        /** Raw (status, value) pair → int, with the same sentinel filtering a single read applies. */
        fun List<Pair<Int, Int>>.intAt(index: Int): Int? = getOrNull(index)
            ?.let { (status, word) -> if (status == 0) SentinelDecoder.decodeInt(word) else null }

        fun List<Pair<Int, Int>>.floatAt(index: Int): Float? = getOrNull(index)
            ?.let { (status, word) -> if (status == 0) SentinelDecoder.parseFloatFromShellInt(word) else null }
    }
}
