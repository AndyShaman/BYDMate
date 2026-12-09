package com.bydmate.app.ui.widget

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.bydmate.app.MainActivity
import com.bydmate.app.cluster.ClusterEntryPoint
import com.bydmate.app.data.camera.CameraStateMonitor
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.service.TrackingService
import com.bydmate.app.data.repository.HybridUsageRepository
import com.bydmate.app.data.repository.UsageLiveBridge
import com.bydmate.app.domain.usage.RealRange
import com.bydmate.app.domain.usage.RealRangeCalculator
import com.bydmate.app.ui.dashboard.HybridPetrolPresentation
import com.bydmate.app.ui.dashboard.livePetrolPresentation
import com.bydmate.app.split.SplitOverlayController
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.split.SplitSessionState
import com.bydmate.app.split.SplitStartResult
import com.bydmate.app.ui.overlay.OverlayLifecycleOwner
import com.bydmate.app.ui.overlay.OverlayNotificationManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import com.bydmate.app.R
import com.bydmate.app.domain.calculator.ConsumptionAggregator
import com.bydmate.app.domain.calculator.ConsumptionState
import com.bydmate.app.domain.calculator.Trend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.StateFlow
import com.bydmate.app.voice.VoiceStatus
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Hilt entry point used by [WidgetController] (a singleton object, not Hilt-managed)
 * to reach the split-screen singletons without constructor injection.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface SplitWidgetEntryPoint {
    fun splitSessionManager(): SplitSessionManager
    fun splitOverlayController(): SplitOverlayController
    fun helperBootstrap(): HelperBootstrap
    fun vehicleKindMonitor(): VehicleKindMonitor
    fun hybridUsageRepository(): HybridUsageRepository
    fun usageLiveBridge(): UsageLiveBridge
}

/**
 * DM-i hybrid (#184) inputs of the widget: the car type, the two fuel slots and the car's own
 * range on battery, which replaces our SOC-based range on a hybrid.
 */
private data class WidgetHybrid(
    val kind: VehicleKind = VehicleKind.UNKNOWN,
    val fuelPercent: Int? = null,
    val fuelRangeKm: Int? = null,
    val evRangeKm: Int? = null,
    val petrol: HybridPetrolPresentation? = null,
    val realRange: RealRange? = null,
) {
    /** A hybrid leads with the learned combined range, rounded to 10 km; its dash stays "~—". */
    fun rangeKm(estimatedRangeKm: Double?): Double? =
        if (kind == VehicleKind.HYBRID) {
            realRange?.combinedKm?.let { RealRangeCalculator.roundCombined(it).toDouble() }
        } else estimatedRangeKm

    fun withData(data: com.bydmate.app.data.remote.DiParsData?): WidgetHybrid =
        copy(fuelPercent = data?.fuelPercent, fuelRangeKm = data?.fuelRangeKm, evRangeKm = data?.evRangeKm)
}

@Suppress("TooGenericExceptionCaught") // A failed widget subscription must leave the overlay usable.
private suspend fun collectHybridPetrol(
    appCtx: Context,
    onUsage: (VehicleKind, HybridPetrolPresentation?) -> Unit,
) {
    try {
        val entryPoint = EntryPointAccessors.fromApplication(appCtx, SplitWidgetEntryPoint::class.java)
        entryPoint.vehicleKindMonitor().kind.collectLatest { kind ->
            onUsage(kind, null)
            if (widgetShowsFuel(kind)) {
                entryPoint.hybridUsageRepository().observe()
                    .catch { error ->
                        onUsage(kind, null)
                        Log.w("WidgetController", "petrol measurements unavailable", error)
                    }
                    .collect { snapshot ->
                        onUsage(kind, snapshot.currentDrive.livePetrolPresentation())
                    }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onUsage(VehicleKind.UNKNOWN, null)
        Log.w("WidgetController", "hybrid usage subscription failed", e)
    }
}

@Suppress("TooGenericExceptionCaught") // A failed range subscription must leave the overlay usable.
private suspend fun collectRealRange(appCtx: Context, onRange: (RealRange?) -> Unit) {
    try {
        EntryPointAccessors.fromApplication(appCtx, SplitWidgetEntryPoint::class.java)
            .usageLiveBridge().realRange.collect(onRange)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onRange(null)
        Log.w("WidgetController", "real range subscription failed", e)
    }
}

private val petrolDetailRequested = MutableStateFlow(false)
internal val widgetPetrolDetailRequested = petrolDetailRequested.asStateFlow()

internal fun onWidgetPetrolDetailOpened() {
    petrolDetailRequested.value = false
}

@Suppress("TooGenericExceptionCaught") // The overlay stays usable if the app cannot be opened.
private fun openBydMate(context: Context, showPetrol: Boolean) {
    try {
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        if (showPetrol) petrolDetailRequested.value = true
    } catch (e: Exception) {
        Log.w("WidgetController", "openBydMate failed: ${e.message}")
    }
}

private fun localizedContext(appCtx: Context): Context {
    val lang = LocalePreferences(appCtx).getLanguage() ?: return appCtx
    val config = Configuration(appCtx.resources.configuration).apply {
        setLocale(Locale.forLanguageTag(lang))
    }
    return appCtx.createConfigurationContext(config)
}

/**
 * Singleton controller that owns the floating-widget + trash-zone overlay
 * lifecycle. Called from TrackingService when the preference + permission
 * allow, and from ActivityLifecycleCallbacks to show/hide across fore/back.
 */
object WidgetController {

    private const val TAG = "WidgetController"

    // Widget dimensions in dp — matches FloatingWidgetView layout
    private const val WIDGET_WIDTH_DP = WidgetStyle.WIDTH_DP
    private const val WIDGET_HEIGHT_DP = WidgetStyle.HEIGHT_DP
    private const val DRAG_THRESHOLD_DP = 8
    private const val TRASH_RADIUS_DP = 48
    private const val LONG_PRESS_MS = 1500L
    // Tap on the left third of the widget launches the user-configured app
    // (default Yandex Navigator) when zoning is enabled in WidgetPreferences;
    // the right two thirds always open BYDMate. Threshold uses the live view
    // width, so it stays proportional across the 70-200% widget size range.
    private const val LEFT_TAP_FRACTION = 1f / 3f
    private const val DOUBLE_TAP_MS = 250L
    private const val BUTTON_DP = WidgetButtonLayout.BUTTON_DP
    private const val GAP_DP = WidgetButtonLayout.GAP_DP
    private const val SUPPRESSED_PREFIX = "suppressed:"

    @Volatile private var appForegrounded: Boolean = false
    @Volatile private var previewMode: Boolean = false

    /** Overlays of our own that currently cover the widget (the blind-spot camera PiP today).
     *  Non-empty = the widget is hidden for the duration, without touching its preference. */
    internal val suppressReasons = MutableStateFlow<Set<String>>(emptySet())

    private var wm: WindowManager? = null
    private var widgetView: ComposeView? = null
    private var widgetLifecycle: OverlayLifecycleOwner? = null
    private var widgetParams: WindowManager.LayoutParams? = null

    // Current widget bounds in px after scale; touch-listener reads these
    // to clamp drag positions correctly when the user resized the widget.
    @Volatile private var currentWidgetWpx: Int = 0
    @Volatile private var currentWidgetHpx: Int = 0

    private var trashView: ComposeView? = null
    private var trashLifecycle: OverlayLifecycleOwner? = null

    private var dataScope: CoroutineScope? = null
    private var dataJob: Job? = null
    private lateinit var prefsAlphaFlow: kotlinx.coroutines.flow.Flow<Float>
    private lateinit var prefsScaleFlow: kotlinx.coroutines.flow.Flow<Float>
    private lateinit var prefsHideOnYoutubeFlow: kotlinx.coroutines.flow.Flow<Boolean>
    private lateinit var prefsHideInAppsFlow: kotlinx.coroutines.flow.Flow<Set<String>>
    private lateinit var prefsHomeOnlyFlow: kotlinx.coroutines.flow.Flow<Boolean>
    // Launcher packages for the "only on the home screen" rule; null until resolved non-empty.
    @Volatile private var resolvedHomePackages: Set<String>? = null

    // Compose state for the widget data
    private var socState = mutableStateOf<Int?>(null)
    private var rangeState = mutableStateOf<Double?>(null)
    private var consumptionState = mutableStateOf<Double?>(null)
    private var trendState = mutableStateOf(Trend.NONE)
    private var sessionStartedAtState = mutableStateOf<Long?>(null)
    private var tripDistanceKmState = mutableStateOf<Double?>(null)
    private var insideTempState = mutableStateOf<Int?>(null)
    private var batTempState = mutableStateOf<Int?>(null)
    private var voltsState = mutableStateOf<Double?>(null)
    private var hybridState = mutableStateOf(WidgetHybrid())
    private var alphaState = mutableStateOf(1.0f)
    private var scaleState = mutableStateOf(1.0f)
    private var trashActive = mutableStateOf(false)
    // Continuous voice session (Wave B): drives the snake-border listening indication.
    private var listeningState = mutableStateOf(false)
    private var voiceStatusState = mutableStateOf(VoiceStatus.IDLE)

    internal suspend fun collectVoiceStatus(source: StateFlow<VoiceStatus>, sink: (VoiceStatus) -> Unit): Unit = source.collect(sink)
    internal fun voiceStatusForTest(): VoiceStatus = voiceStatusState.value
    internal fun applyVoiceStatusForTest(s: VoiceStatus) { voiceStatusState.value = s }

    // Expandable-buttons state. expandedState drives the button layer's slide
    // animation; collapsedX/Y remember the window origin so an edge-clamped
    // expansion can be restored exactly on collapse.
    private var expandedState = mutableStateOf(false)
    @Volatile private var collapsedX: Int = 0
    @Volatile private var collapsedY: Int = 0
    private var buttonLayerView: ComposeView? = null
    private var buttonLifecycle: OverlayLifecycleOwner? = null
    private var rootContainer: android.widget.FrameLayout? = null

    @Synchronized
    fun attach(context: Context, reason: String = "unspecified") {
        if (appForegrounded && !previewMode) return  // race-guard, but preview wins
        if (widgetView != null) return               // already attached

        val appCtx = context.applicationContext
        val prefs = WidgetPreferences(appCtx)
        // long-press hid widget until user opens MainActivity (preview wins)
        if (prefs.isHiddenUntilAppLaunch() && !previewMode) return

        // AppCompatDelegate.setApplicationLocales does not always refresh the
        // applicationContext's Configuration, so the overlay's ComposeView ends
        // up resolving stringResource against a stale locale. Wrap appCtx with
        // an explicit locale context so the widget always matches the user's
        // chosen language.
        val viewCtx = localizedContext(appCtx)

        val windowManager = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = windowManager

        prefsAlphaFlow = prefs.alphaFlow()
        prefsScaleFlow = prefs.scaleFlow()
        prefsHideOnYoutubeFlow = prefs.hideOnYoutubeFlow()
        prefsHideInAppsFlow = prefs.hideInAppsFlow()
        prefsHomeOnlyFlow = prefs.homeOnlyFlow()
        val metrics = viewCtx.resources.displayMetrics

        val initialScale = prefs.getScale()
        scaleState.value = initialScale
        val widgetWpx = (dp(viewCtx, WIDGET_WIDTH_DP) * initialScale).toInt()
        val widgetHpx = (dp(viewCtx, WIDGET_HEIGHT_DP) * initialScale).toInt()
        currentWidgetWpx = widgetWpx
        currentWidgetHpx = widgetHpx
        val (startX, startY) = resolveStartPosition(prefs, metrics, widgetWpx, widgetHpx)

        val params = WindowManager.LayoutParams(
            widgetWpx,
            widgetHpx,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = startY
        }
        widgetParams = params

        val lifecycleOwner = OverlayLifecycleOwner().also { it.onCreate() }
        widgetLifecycle = lifecycleOwner

        collapsedX = startX
        collapsedY = startY
        expandedState.value = false

        val panelCompose = ComposeView(viewCtx).apply {
            // Dispose on view detach to avoid attach-vs-onDestroy race (see ListeningOverlay).
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            setContent {
                val hybrid = hybridState.value
                FloatingWidgetView(
                    soc = socState.value,
                    rangeKm = hybrid.rangeKm(rangeState.value),
                    consumption = consumptionState.value,
                    trend = trendState.value,
                    sessionStartedAt = sessionStartedAtState.value,
                    tripDistanceKm = tripDistanceKmState.value,
                    insideTemp = insideTempState.value,
                    batTemp = batTempState.value,
                    voltage12v = voltsState.value,
                    alpha = alphaState.value,
                    scaleFactor = scaleState.value,
                    listening = listeningState.value,
                    voice = voiceStatusState.value,
                    kind = hybrid.kind,
                    fuelPercent = hybrid.fuelPercent,
                    fuelRangeKm = hybrid.fuelRangeKm,
                    petrol = hybrid.petrol,
                    realRange = hybrid.realRange,
                    onOpenPetrolDetail = { openBydMate(viewCtx, showPetrol = true) },
                )
            }
            setOnTouchListener(WidgetTouchListener(viewCtx, prefs, metrics))
        }
        widgetView = panelCompose

        val buttonLifecycleOwner = OverlayLifecycleOwner().also { it.onCreate() }
        buttonLifecycle = buttonLifecycleOwner
        val buttonCompose = ComposeView(viewCtx).apply {
            // Dispose on view detach to avoid attach-vs-onDestroy race (see ListeningOverlay).
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setViewTreeLifecycleOwner(buttonLifecycleOwner)
            setViewTreeSavedStateRegistryOwner(buttonLifecycleOwner)
            setContent {
                WidgetButtonPanel(
                    expanded = expandedState.value,
                    scaleFactor = scaleState.value,
                    onButtonClick = { n -> onWidgetButtonClick(viewCtx, n) },
                )
            }
        }
        buttonLayerView = buttonCompose

        // Transparent container: button layer fills the window; the panel pins to
        // the top so the single bottom-row button pocket appears below it on expand.
        val root = android.widget.FrameLayout(viewCtx)
        root.addView(
            buttonCompose,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            panelCompose,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ),
        )
        rootContainer = root

        // WindowManager attaches this FrameLayout, so Compose resolves the window
        // recomposer's lifecycle owner from the root view, not from the child
        // ComposeViews. Without owners on the root, AbstractComposeView throws
        // "ViewTreeLifecycleOwner not found" on attach and the overlay crashes.
        root.setViewTreeLifecycleOwner(lifecycleOwner)
        root.setViewTreeSavedStateRegistryOwner(lifecycleOwner)

        try {
            windowManager.addView(root, params)
        } catch (e: Exception) {
            Log.e(TAG, "addView failed: ${e.message}")
            detach("addview_failed")
            return
        }

        Log.i(TAG, "widget: attached ($reason)")
        Trace.event(TraceArea.WIDGET, "attach", "reason" to reason)
        startDataSubscription(appCtx)
    }

    @Synchronized
    fun setAppForegrounded(foreground: Boolean) {
        appForegrounded = foreground
        if (foreground && !previewMode) detach("app_foreground")
    }

    /**
     * Hides the widget while [reason] is on screen and restores it on release. Nothing is
     * persisted and no preference is touched, so the widget comes back only if the user's own
     * enabled/visibility rules still ask for it.
     */
    fun setSuppressed(reason: String, on: Boolean) {
        val before = suppressReasons.value
        val after = if (on) before + reason else before - reason
        if (after == before) return
        suppressReasons.value = after
        if (on) Log.i(TAG, "widget: suppressed ($reason)")
        else Log.i(TAG, "widget: restored ($reason closed)")
    }

    /**
     * Settings UI calls this while user drags the alpha or size slider so the
     * widget pops over Settings, letting the user see the change live. Set to
     * false on screen leave (DisposableEffect.onDispose) to restore normal
     * foreground-detach behavior.
     */
    @Synchronized
    fun setPreviewMode(context: Context, active: Boolean) {
        previewMode = active
        val appCtx = context.applicationContext
        val prefs = WidgetPreferences(appCtx)
        if (active) {
            // Skip preview-attach silently if overlay permission was revoked —
            // attach() would throw on addView. User toggles widget back on
            // through the main switch which handles the permission flow.
            if (prefs.isEnabled() &&
                widgetView == null &&
                android.provider.Settings.canDrawOverlays(appCtx)
            ) attach(appCtx, "preview")
        } else if (appForegrounded) {
            detach("preview_end")
        }
    }

    @Synchronized
    fun detach(reason: String = "unspecified") {
        val wasAttached = widgetView != null
        dataJob?.cancel()
        dataJob = null
        dataScope?.cancel()
        dataScope = null
        hybridState.value = hybridState.value.copy(petrol = null)

        hideTrashZone()

        widgetView?.let { v -> v.setOnTouchListener(null) }
        rootContainer?.let { r ->
            try {
                wm?.removeView(r)
            } catch (e: Exception) {
                Log.w(TAG, "removeView root: ${e.message}")
            }
        }
        widgetLifecycle?.onDestroy()
        buttonLifecycle?.onDestroy()
        widgetView = null
        buttonLayerView = null
        rootContainer = null
        widgetLifecycle = null
        buttonLifecycle = null
        widgetParams = null
        expandedState.value = false
        listeningState.value = false
        voiceStatusState.value = VoiceStatus.IDLE
        wm = null
        if (wasAttached) {
            Log.i(TAG, "widget: detached ($reason)")
            Trace.event(TraceArea.WIDGET, "detach", "reason" to reason)
        }
    }

    private fun startDataSubscription(appCtx: Context) {
        val scope = CoroutineScope(Dispatchers.Main)
        dataScope = scope
        // Camera, car settings and (opt-in) YouTube/hide-list hide the widget with their own
        // named reason; our own overlays (blind-spot camera PiP) are ORed on top under a
        // "suppressed:<reasons>" label. combine(...) is typed only up to 5 flows, so the
        // suppression is folded in around the five inputs above.
        val hideFlow = combine(
            combine(
                TrackingService.cameraActive,
                TrackingService.youtubeForeground,
                prefsHideOnYoutubeFlow,
                TrackingService.foregroundPackage,
                combine(prefsHideInAppsFlow, prefsHomeOnlyFlow, ::Pair),
            ) { cam, yt, hideYt, fgPkg, (hideApps, homeOnly) ->
                val home = if (homeOnly) homePackagesForWidget(appCtx) else emptySet()
                hideReason(cam, yt, hideYt, fgPkg, hideApps, homeOnly, home)
            },
            suppressReasons,
        ) { reason, reasons ->
            reason ?: reasons.takeIf { it.isNotEmpty() }?.let { SUPPRESSED_PREFIX + it.joinToString(",") }
        }
        // Stock combine(...) is typed only up to 5 flows — bundle consumption +
        // alpha + scale + hideOverlay into one UiBundle so we stay under the limit.
        val uiFlow = combine(
            ConsumptionAggregator.state,
            prefsAlphaFlow,
            prefsScaleFlow,
            hideFlow,
        ) { c, a, s, hide -> UiBundle(c, a, s, hide) }
        var lastHideReason: String? = null
        dataJob = scope.launch {
            combine(
                TrackingService.lastData,
                TrackingService.lastRangeKm,
                TrackingService.sessionStartedAt,
                TrackingService.tripDistanceKm,
                uiFlow,
            ) { data, range, sessionStart, tripDist, bundled ->
                WidgetSnapshot(
                    data = data,
                    range = range,
                    sessionStartedAt = sessionStart,
                    tripDistanceKm = tripDist,
                    consumption = bundled.consumption,
                    alpha = bundled.alpha,
                    scale = bundled.scale,
                    hideOverlay = bundled.hideOverlay,
                )
            }.collect { snap ->
                socState.value = snap.data?.soc
                rangeState.value = snap.range
                insideTempState.value = snap.data?.insideTemp
                batTempState.value = snap.data?.avgBatTemp
                voltsState.value = snap.data?.voltage12v
                hybridState.value = hybridState.value.withData(snap.data)
                sessionStartedAtState.value = snap.sessionStartedAt
                tripDistanceKmState.value = snap.tripDistanceKm
                consumptionState.value = snap.consumption.displayValue
                trendState.value = snap.consumption.trend
                alphaState.value = snap.alpha

                if (scaleState.value != snap.scale) {
                    scaleState.value = snap.scale
                    applyScaleChange(snap.scale)
                }

                // Hide the widget while the BYD camera or car-settings surface is up, or, when
                // opted in, over YouTube/a listed app, or one of our own overlays covers it.
                val reason = snap.hideOverlay
                if (reason != lastHideReason) {
                    if (reason != null) Log.i(TAG, "widget: hidden ($reason)")
                    else Log.i(TAG, "widget: shown (was $lastHideReason)")
                    traceVisibility(reason, lastHideReason)
                    lastHideReason = reason
                }
                // Hide the entire root (panel + button layer) so the buttons
                // don't stay drawn over the camera view when the panel is expanded.
                // Re-show is symmetric: same view, VISIBLE.
                rootContainer?.visibility = if (reason != null) View.GONE else View.VISIBLE
                if (reason != null) hideTrashZone()
            }
        }

        scope.launch {
            collectHybridPetrol(appCtx) { kind, petrol ->
                hybridState.value = hybridState.value.copy(kind = kind, petrol = petrol)
            }
        }

        scope.launch { collectRealRange(appCtx) { hybridState.value = hybridState.value.copy(realRange = it) } }

        // Voice-session listening indicator (Wave B): reuses the existing ClusterEntryPoint Hilt
        // bridge (already used by SteeringWheelKeyService) to reach the @Singleton VoiceController
        // instead of adding a new global singleton.
        scope.launch {
            try {
                val voiceController = EntryPointAccessors
                    .fromApplication(appCtx, ClusterEntryPoint::class.java)
                    .voiceController()
                coroutineScope {
                    launch { voiceController.listening.collect { listeningState.value = it } }
                    launch { collectVoiceStatus(voiceController.status) { voiceStatusState.value = it } }
                }
            } catch (e: CancellationException) {
                // The widget was taken down: the collector is cancelled by design, not broken.
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "listening subscription failed: ${e.message}")
            }
        }
    }

    @Synchronized
    private fun applyScaleChange(scale: Float) {
        val view = widgetView ?: return
        val params = widgetParams ?: return
        val windowManager = wm ?: return
        val ctx = view.context ?: return
        val metrics = ctx.resources.displayMetrics
        val widgetWpx = (dp(ctx, WIDGET_WIDTH_DP) * scale).toInt()
        val widgetHpx = (dp(ctx, WIDGET_HEIGHT_DP) * scale).toInt()
        currentWidgetWpx = widgetWpx
        currentWidgetHpx = widgetHpx
        // Force-fit the explicit pixel size so WindowManager respects the new
        // bounds (WRAP_CONTENT alone doesn't re-measure on density override).
        params.width = widgetWpx
        params.height = widgetHpx
        // Re-clamp current position so an enlarged widget doesn't end up off-screen.
        val (clampedX, clampedY) = DragGestureLogic.clampToScreen(
            x = params.x,
            y = params.y,
            widgetWidth = widgetWpx,
            widgetHeight = widgetHpx,
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
        )
        params.x = clampedX
        params.y = clampedY
        try {
            windowManager.updateViewLayout(rootContainer ?: view, params)
        } catch (e: Exception) {
            Log.w(TAG, "updateViewLayout scale: ${e.message}")
        }
        // If buttons are out while the user resizes, recompute the expanded box so
        // the pockets track the new panel size.
        if (expandedState.value) {
            collapsePanel()
            expandPanel()
        }
    }

    private data class WidgetSnapshot(
        val data: com.bydmate.app.data.remote.DiParsData?,
        val range: Double?,
        val sessionStartedAt: Long?,
        val tripDistanceKm: Double?,
        val consumption: ConsumptionState,
        val alpha: Float,
        val scale: Float,
        val hideOverlay: String?,
    )

    private data class UiBundle(
        val consumption: ConsumptionState,
        val alpha: Float,
        val scale: Float,
        val hideOverlay: String?,
    )

    // --- Button panel expand/collapse ---

    @Synchronized
    private fun expandPanel() {
        if (expandedState.value) return
        val root = rootContainer ?: return
        val params = widgetParams ?: return
        val windowManager = wm ?: return
        val ctx = root.context ?: return
        val metrics = ctx.resources.displayMetrics
        // Remember the collapsed origin so collapse restores it exactly (an
        // edge-clamped expansion may have shifted the panel).
        collapsedX = params.x
        collapsedY = params.y
        val box = WidgetButtonLayout.expandedWindow(
            collapsedX = params.x,
            collapsedY = params.y,
            panelWpx = currentWidgetWpx,
            panelHpx = currentWidgetHpx,
            buttonPx = dp(ctx, (BUTTON_DP * scaleState.value).toInt()),
            gapPx = dp(ctx, (GAP_DP * scaleState.value).toInt()),
            screenW = metrics.widthPixels,
            screenH = metrics.heightPixels,
        )
        params.x = box.x
        params.y = box.y
        params.width = box.width
        params.height = box.height
        try {
            windowManager.updateViewLayout(root, params)
        } catch (e: Exception) {
            Log.w(TAG, "expand updateViewLayout: ${e.message}")
        }
        expandedState.value = true
    }

    @Synchronized
    private fun collapsePanel() {
        if (!expandedState.value) return
        val root = rootContainer ?: return
        val params = widgetParams ?: return
        val windowManager = wm ?: return
        expandedState.value = false
        // Shrink back to the panel-only window at the saved collapsed origin.
        params.x = collapsedX
        params.y = collapsedY
        params.width = currentWidgetWpx
        params.height = currentWidgetHpx
        try {
            windowManager.updateViewLayout(root, params)
        } catch (e: Exception) {
            Log.w(TAG, "collapse updateViewLayout: ${e.message}")
        }
    }

    private fun togglePanel() {
        if (expandedState.value) collapsePanel() else expandPanel()
    }

    /**
     * Button N pressed: run its rules through the engine and auto-collapse. When
     * the engine reports 0 matches (no rule for button N, or the service isn't
     * running) show a fail-soft toast. Result callback may arrive off the main
     * thread, so the toast is posted to the main looper.
     */
    private fun onWidgetButtonClick(context: Context, number: Int) {
        TrackingService.fireAutomationButton(number) { matched ->
            if (matched == 0) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    try {
                        android.widget.Toast.makeText(
                            context,
                            context.getString(R.string.widget_button_no_rules, number),
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    } catch (_: Exception) {}
                }
            }
        }
        collapsePanel()
    }

    // --- Trash zone ---

    internal fun showTrashZone(context: Context) {
        if (trashView != null) return
        val windowManager = wm ?: return

        val lifecycleOwner = OverlayLifecycleOwner().also { it.onCreate() }
        trashLifecycle = lifecycleOwner

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        }

        val compose = ComposeView(context).apply {
            // Dispose on view detach to avoid attach-vs-onDestroy race (see ListeningOverlay).
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            setContent {
                TrashZoneView(active = trashActive.value)
            }
        }
        trashView = compose

        try {
            windowManager.addView(compose, params)
        } catch (e: Exception) {
            Log.w(TAG, "addView trash: ${e.message}")
        }
    }

    internal fun hideTrashZone() {
        trashActive.value = false
        trashView?.let { v ->
            try { wm?.removeView(v) } catch (_: Exception) {}
        }
        trashLifecycle?.onDestroy()
        trashView = null
        trashLifecycle = null
    }

    internal fun setTrashActive(active: Boolean) {
        trashActive.value = active
    }

    // --- Helpers ---

    private fun resolveStartPosition(
        prefs: WidgetPreferences,
        metrics: DisplayMetrics,
        widgetWpx: Int,
        widgetHpx: Int,
    ): Pair<Int, Int> {
        val savedX = prefs.getX()
        val savedY = prefs.getY()
        return if (savedX == 0 && savedY == 0) {
            // Default: centered on screen so user notices it immediately.
            val x = (metrics.widthPixels - widgetWpx) / 2
            val y = (metrics.heightPixels - widgetHpx) / 2
            DragGestureLogic.clampToScreen(
                x = x,
                y = y,
                widgetWidth = widgetWpx,
                widgetHeight = widgetHpx,
                screenWidth = metrics.widthPixels,
                screenHeight = metrics.heightPixels,
            )
        } else {
            DragGestureLogic.clampToScreen(
                x = savedX,
                y = savedY,
                widgetWidth = widgetWpx,
                widgetHeight = widgetHpx,
                screenWidth = metrics.widthPixels,
                screenHeight = metrics.heightPixels,
            )
        }
    }

    /**
     * Called from SettingsViewModel after the user switches app language.
     * Detaches the widget overlay (if attached) and re-localizes the split pill.
     *
     * [appCtx] must be supplied by the caller — NOT derived from [widgetView]. The
     * widget is detached while the Settings Activity is foregrounded (BYDMateApp
     * .onActivityResumed → setAppForegrounded(true) → detach()), so widgetView is
     * always null at the moment the user changes the language. A widgetView-based
     * lookup would be a silent no-op; using the caller's context fixes this regardless
     * of whether the floating widget is enabled (C-5).
     *
     * [splitOverlayRelocaleAction] is overridable in unit tests to avoid requiring a
     * Hilt-initialized application context in the test environment.
     */
    internal var splitOverlayRelocaleAction: (Context) -> Unit = { ctx ->
        EntryPointAccessors.fromApplication(ctx, SplitWidgetEntryPoint::class.java)
            .splitOverlayController().relocale()
    }

    @Synchronized
    fun relocale(appCtx: Context) {
        if (widgetView != null) detach("relocale")
        // C-5: always invoke via caller-supplied appCtx, not widgetView?.context.
        splitOverlayRelocaleAction(appCtx)
    }

    private fun dp(context: Context, dp: Int): Int =
        (dp * context.resources.displayMetrics.density).toInt()

    private fun dpFromMetrics(metrics: DisplayMetrics, dp: Int): Int =
        (dp * metrics.density).toInt()

    // Official BYD car-settings app: some of its screens sit under the widget, so it
    // always hides it while foreground, no preference involved (like the camera).
    // Package not yet confirmed on every car; extend if another variant surfaces.
    private val CAR_SETTINGS_PACKAGES = setOf("com.byd.carsettings")

    /**
     * Packages that answer the HOME intent (the car's launcher differs per model, so it is never
     * hardcoded), plus our own package: the widget never shows over BYDMate except in the settings
     * preview, and the home-only rule must not take that preview away. Empty when nothing
     * resolved, which keeps the widget visible; an empty result is retried on the next call.
     */
    internal fun homePackagesForWidget(context: Context): Set<String> {
        resolvedHomePackages?.let { return it }
        val found = queryHomePackages(context)
        if (found.isEmpty()) {
            Log.w(TAG, "home packages: none resolved, home-only rule keeps the widget visible")
            return emptySet()
        }
        Log.i(TAG, "home packages: $found")
        Trace.event(TraceArea.WIDGET, "home-packages", "pkgs" to found.joinToString(","))
        return (found + context.packageName).also { resolvedHomePackages = it }
    }

    /** Raw HOME-intent query, no caching or tracing; also read by the diagnostics dump. */
    fun queryHomePackages(context: Context): Set<String> = try {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val all = context.packageManager.queryIntentActivities(intent, 0)
        // AOSP Settings registers FallbackHome (priority -1000) as a HOME activity; it is not a
        // launcher, so skip negative-priority entries unless nothing else is left.
        (all.filter { it.priority >= 0 }.ifEmpty { all })
            .mapNotNull { it.activityInfo?.packageName }
            .toSet()
    } catch (e: Exception) {
        Log.w(TAG, "home packages: query failed: ${e.message}")
        emptySet()
    }

    /**
     * Pure visibility decision, unit-tested: camera and car settings always hide, YouTube
     * only by opt-in, plus any package the user put on the "hide in these apps" list.
     * With [homeOnly] on, any foreground app outside [homePackages] hides it too; an unknown
     * foreground or an empty (unresolved) launcher set keeps it visible.
     * Returns the reason that fired, or null when the widget should stay visible.
     */
    @Suppress("LongParameterList") // one flat input per visibility rule, so tests pin each one
    fun hideReason(
        cameraActive: Boolean,
        youtubeForeground: Boolean,
        hideOnYoutube: Boolean,
        foregroundPkg: String?,
        hideInApps: Set<String>,
        homeOnly: Boolean = false,
        homePackages: Set<String> = emptySet(),
    ): String? = when {
        cameraActive -> "camera"
        foregroundPkg != null && foregroundPkg in CAR_SETTINGS_PACKAGES -> "car_settings"
        youtubeForeground && hideOnYoutube -> "youtube"
        foregroundPkg != null && foregroundPkg in hideInApps -> "app:$foregroundPkg"
        homeOnly && foregroundPkg != null && homePackages.isNotEmpty() &&
            foregroundPkg !in homePackages -> "not_home:$foregroundPkg"
        else -> null
    }

    /** Trace event of a hide ([reason]) or show (was [previous]). Every reason but our own
     *  overlays ("suppressed:...") follows from what took the screen, so the last screen change
     *  is its cause. */
    internal fun traceVisibility(reason: String?, previous: String?): Long {
        val fromScreen = (reason ?: previous)?.startsWith(SUPPRESSED_PREFIX) == false
        val cause = CameraStateMonitor.lastForegroundTraceId.takeIf { fromScreen }
        return if (reason != null) Trace.event(TraceArea.WIDGET, "hide", "reason" to reason, by = cause)
        else Trace.event(TraceArea.WIDGET, "show", "was" to previous, by = cause)
    }

    /** Boolean wrapper over [hideReason] for callers that only need the yes/no answer. */
    fun shouldHideOverlay(
        cameraActive: Boolean,
        youtubeForeground: Boolean,
        hideOnYoutube: Boolean,
        foregroundPkg: String?,
        hideInApps: Set<String>,
    ): Boolean = hideReason(cameraActive, youtubeForeground, hideOnYoutube, foregroundPkg, hideInApps) != null

    /**
     * Split-mode left tap, as an inverse toggle: no session → restore the last pair
     * ([onNoPair] when nothing has been saved yet), session → [SplitSessionManager.exit].
     * With [alwaysStart] the toggle loses its exit half — see below.
     *
     * A zombie session (state is Active but the panes are already dead) still routes to
     * exit: exit() tears such a session down fail-soft, so the tap doubles as the manual
     * recovery path. No pane-liveness probing here on purpose.
     *
     * The predicate reads [SplitSessionManager.state] synchronously; a tap racing a
     * teardown is acceptable — the next tap simply starts a session.
     *
     * [onError] receives a string resource id so the decision stays Context-free
     * (and unit-testable); the caller renders it via OverlayNotificationManager,
     * whose show() is suspending — hence the suspend callback.
     *
     * [adbBlocked] is consulted only on a launch failure: every window op goes through the helper
     * daemon, which cannot be (re)spawned without the on-device ADB channel, so a user whose ADB
     * grant is gone needs to hear that instead of a bare "could not launch" (#133).
     *
     * [alwaysStart] drops the exit half of the toggle: on "platformized" firmware (UI7) the tap
     * only ever starts or restores the pair, because a start over a live native session reshuffles
     * the panes in place. Leaving the split there is the firmware's own slider, an automation
     * split_screen_close or the voice agent — never this tap.
     */
    internal suspend fun runSplitTap(
        manager: SplitSessionManager,
        onNoPair: () -> Unit,
        onError: suspend (Int) -> Unit,
        adbBlocked: suspend () -> Boolean = { false },
        alwaysStart: Boolean = false,
    ) {
        if (!alwaysStart && manager.state.value is SplitSessionState.Active) {
            manager.exit()
            return
        }
        when (manager.startLastPair()) {
            null -> onNoPair()
            SplitStartResult.OK -> Unit
            SplitStartResult.FREEFORM_UNAVAILABLE -> onError(
                if (manager.freeformUnsupported()) R.string.split_freeform_unsupported_hint
                else R.string.split_freeform_reboot_hint
            )
            SplitStartResult.LAUNCH_FAILED -> onError(
                if (adbBlocked()) R.string.split_launch_failed_adb else R.string.split_launch_failed
            )
            SplitStartResult.DISABLED -> onError(R.string.split_feature_disabled)
        }
    }

    // --- Touch handling ---

    private class WidgetTouchListener(
        private val context: Context,
        private val prefs: WidgetPreferences,
        private val metrics: DisplayMetrics,
    ) : android.view.View.OnTouchListener {

        // Read from controller state on each gesture so resize-mid-session
        // (e.g. user moved the size slider in Settings) doesn't leave us
        // clamping with stale dimensions.
        private val widgetWpx: Int get() = currentWidgetWpx
        private val widgetHpx: Int get() = currentWidgetHpx

        private var downX = 0f
        private var downY = 0f
        private var initialParamX = 0
        private var initialParamY = 0
        private var dragging = false
        private val longPressHandler = android.os.Handler(android.os.Looper.getMainLooper())
        private var longPressRunnable: Runnable? = null
        private var singleTapRunnable: Runnable? = null
        private var lastTapUpMs: Long = 0L

        override fun onTouch(v: android.view.View, event: MotionEvent): Boolean {
            val params = widgetParams ?: return false
            val windowManager = wm ?: return false
            val thresholdPx = dpFromMetrics(metrics, DRAG_THRESHOLD_DP)

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    initialParamX = params.x
                    initialParamY = params.y
                    dragging = false
                    // Schedule long-press: if finger stays still for LONG_PRESS_MS,
                    // hide widget until user opens BYDMate. Canceled in ACTION_MOVE
                    // as soon as finger travels past drag threshold, and in ACTION_UP.
                    val runnable = Runnable {
                        if (dragging) return@Runnable
                        prefs.setHiddenUntilAppLaunch(true)
                        detach("long_press_hide")
                        try {
                            android.widget.Toast.makeText(
                                context,
                                context.getString(R.string.widget_toast_hidden),
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                        } catch (_: Exception) {}
                    }
                    longPressRunnable = runnable
                    longPressHandler.postDelayed(runnable, LONG_PRESS_MS)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    val totalDistPx = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toInt()
                    if (!dragging && totalDistPx > thresholdPx) {
                        dragging = true
                        longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                        longPressRunnable = null
                        singleTapRunnable?.let { longPressHandler.removeCallbacks(it) }
                        singleTapRunnable = null
                        if (expandedState.value) {
                            collapsePanel()
                            // Re-anchor drag baseline to the collapsed window origin +
                            // current finger so delta is zero at the instant of collapse.
                            // Without this, initialParamX holds the expanded-window origin
                            // (collapsedX - pocket) and every subsequent move positions the
                            // now-collapsed panel one full pocket (~62dp) too far left.
                            initialParamX = params.x
                            initialParamY = params.y
                            downX = event.rawX
                            downY = event.rawY
                        }
                        showTrashZone(context)
                    }
                    if (dragging) {
                        val (clampedX, clampedY) = DragGestureLogic.clampToScreen(
                            x = initialParamX + dx,
                            y = initialParamY + dy,
                            widgetWidth = widgetWpx,
                            widgetHeight = widgetHpx,
                            screenWidth = metrics.widthPixels,
                            screenHeight = metrics.heightPixels,
                        )
                        params.x = clampedX
                        params.y = clampedY
                        try {
                            windowManager.updateViewLayout(rootContainer ?: v, params)
                        } catch (_: Exception) {}

                        // Trash zone hit-test (center-to-center)
                        val widgetCx = clampedX + widgetWpx / 2
                        val widgetCy = clampedY + widgetHpx / 2
                        val trashCx = metrics.widthPixels / 2
                        val trashRadiusPx = dpFromMetrics(metrics, TRASH_RADIUS_DP)
                        val trashBottomMarginPx = dpFromMetrics(metrics, 24 + 36)  // 24dp from bottom + half of 72dp halo
                        val trashCy = metrics.heightPixels - trashBottomMarginPx
                        val inside = DragGestureLogic.isInsideTrash(
                            widgetCx = widgetCx, widgetCy = widgetCy,
                            trashCx = trashCx, trashCy = trashCy,
                            radiusPx = trashRadiusPx,
                        )
                        setTrashActive(inside)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPressRunnable?.let { longPressHandler.removeCallbacks(it) }
                    longPressRunnable = null
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    val wasTap = DragGestureLogic.isTap(0, 0, dx, dy, thresholdPx)

                    if (wasTap) {
                        val width = v.width
                        val buttonsEnabled = prefs.isButtonsEnabled()
                        val leftTap = WidgetGestureLogic.isLeftZone(
                            eventX = event.x, viewWidth = width, fraction = LEFT_TAP_FRACTION,
                        ) && prefs.isLeftTapZoningEnabled()

                        if (leftTap) {
                            // Route left-zone tap to the user-configured mode.
                            handleLeftTap()
                        } else if (!buttonsEnabled) {
                            // Feature off: a right/center tap opens BYDMate, as before.
                            openBydMate(context, widgetShowsFuel(hybridState.value.kind))
                        } else {
                            val now = android.os.SystemClock.uptimeMillis()
                            val pending = singleTapRunnable
                            if (pending != null &&
                                WidgetGestureLogic.isWithinDoubleTapWindow(lastTapUpMs, now, DOUBLE_TAP_MS)
                            ) {
                                // Double tap: cancel the pending toggle, open BYDMate.
                                longPressHandler.removeCallbacks(pending)
                                singleTapRunnable = null
                                lastTapUpMs = 0L
                                openBydMate(context, widgetShowsFuel(hybridState.value.kind))
                            } else {
                                // First tap: arm a single-tap timer that toggles the panel.
                                lastTapUpMs = now
                                val r = Runnable {
                                    singleTapRunnable = null
                                    togglePanel()
                                }
                                singleTapRunnable = r
                                longPressHandler.postDelayed(r, DOUBLE_TAP_MS)
                            }
                        }
                    } else {
                        // End drag
                        if (trashActive.value) {
                            prefs.setEnabled(false)
                            detach("disabled")
                            return true
                        } else {
                            collapsedX = params.x
                            collapsedY = params.y
                            prefs.savePosition(params.x, params.y)
                        }
                        hideTrashZone()
                    }
                    dragging = false
                    return true
                }
            }
            return false
        }

        /** Dispatches to app-launch or split-screen based on the saved mode. */
        private fun handleLeftTap() {
            when (prefs.getLeftTapMode()) {
                LeftTapMode.APP -> launchLeftApp()
                LeftTapMode.SPLIT -> launchSplit()
            }
        }

        private fun launchLeftApp() {
            try {
                val intent = context.packageManager
                    .getLaunchIntentForPackage(prefs.getLeftTapAppPackage())
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "launchLeftApp failed: ${e.message}")
            }
        }

        /**
         * Toggles the split session: starts the last saved pair, or exits the running
         * one (see [runSplitTap]). If no pair exists yet, opens the first-pair picker
         * overlay. Error states are shown via [OverlayNotificationManager].
         */
        private fun launchSplit() {
            dataScope?.launch {
                try {
                    val ep = EntryPointAccessors.fromApplication(
                        context.applicationContext,
                        SplitWidgetEntryPoint::class.java,
                    )
                    val manager = ep.splitSessionManager()
                    runSplitTap(
                        manager = manager,
                        onNoPair = { ep.splitOverlayController().showFirstPairPicker() },
                        onError = { res ->
                            OverlayNotificationManager.show(
                                context.applicationContext,
                                context.getString(res),
                                "",
                            )
                        },
                        adbBlocked = {
                            // Only a daemon that is dead RIGHT NOW makes the recorded reason
                            // relevant: a later successful spawn leaves the old record in place
                            // for the dump, but isHealthy() then keeps it out of the UI.
                            val bootstrap = ep.helperBootstrap()
                            !bootstrap.isHealthy() && bootstrap.lastSpawnFailure()?.reason ==
                                HelperBootstrap.SpawnFailReason.ADB_UNREACHABLE
                        },
                        alwaysStart = manager.isNativePanesFirmware(),
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "launchSplit failed: ${e.message}")
                }
            }
        }
    }
}
