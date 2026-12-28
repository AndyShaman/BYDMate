package com.bydmate.app.agent

import android.content.Context
import android.content.Intent
import android.location.Location
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.BuildConfig
import com.bydmate.app.cluster.ClusterMode
import com.bydmate.app.cluster.ClusterVoiceControl
import com.bydmate.app.camera.BlindSpotPreferences
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.ActionValidationError
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.BtMacRedaction
import com.bydmate.app.data.automation.ConfirmOverlayManager
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.automation.PowerStateRuleMigration
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.data.automation.RuleConstraints
import com.bydmate.app.data.automation.RuleDraftValidator
import com.bydmate.app.data.automation.RuleInserts
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.automation.VoiceFireResult
import com.bydmate.app.data.automation.WaitConditionAction
import com.bydmate.app.data.automation.hhmmToMinute
import com.bydmate.app.data.automation.pairedBluetoothDevices
import com.bydmate.app.data.charging.AheadOutcome
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.charging.ChargerChoice
import com.bydmate.app.data.charging.ChargerPick
import com.bydmate.app.data.charging.ChargerSearchClient
import com.bydmate.app.data.charging.ChargerSelection
import com.bydmate.app.data.charging.ChargerSource
import com.bydmate.app.data.charging.ChargerWhere
import com.bydmate.app.data.charging.LatLon
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.autoservice.Pm25Reader
import com.bydmate.app.data.autoservice.SentinelDecoder
import com.bydmate.app.data.carstatus.CarStatusReader
import com.bydmate.app.data.docs.InAppDocsRepository
import com.bydmate.app.data.dtc.DtcScanRepository
import com.bydmate.app.data.headunit.HeadUnitMonitorRepository
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.RuleLogEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.nativestack.MotorSplit
import com.bydmate.app.data.nativestack.SharedPrefsMotorPresenceStore
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.nativestack.motorSplitPercent
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.remote.InsightData
import com.bydmate.app.data.remote.InsightStatsAggregator
import com.bydmate.app.data.remote.InsightsManager
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.tpms.TpmsRepository
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.vehicle.CommandTranslator
import com.bydmate.app.data.vehicle.DriveMode
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.WriteAllowlist
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.domain.calculator.RangeEstimate
import com.bydmate.app.domain.cost.CostCalculator
import com.bydmate.app.domain.tracker.TrackPoint
import com.bydmate.app.domain.tracker.TravelCourse
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.camera.CameraStateMonitor
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.media.NaviRouteHolder
import com.bydmate.app.media.NaviScreenReader
import com.bydmate.app.navdata.NavPackages
import com.bydmate.app.service.TrackingService
import com.bydmate.app.ui.automation.OPERATORS
import com.bydmate.app.ui.automation.TRIGGER_PARAMS
import com.bydmate.app.ui.automation.TriggerParamOption
import com.bydmate.app.ui.automation.localizedEnumLabel
import com.bydmate.app.ui.theme.ThemeMode
import com.bydmate.app.ui.theme.ThemeModeController
import com.bydmate.app.voice.VoiceCommandLabels
import com.bydmate.app.voice.VoiceGate
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import com.bydmate.app.split.DisabledSplitPreferences
import com.bydmate.app.split.Pane
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitPreferences
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.split.SplitSessionState
import com.bydmate.app.split.SplitSide
import com.bydmate.app.split.SplitStartResult
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * Tool registry + executor for the voice agent. Tools are the ONLY surface the
 * LLM sees: reads go through existing repositories, writes go exclusively through
 * ActionDispatcher (kind="param"/"media_volume") so every safety gate applies.
 * Executor results are compact JSON strings fed back as tool-role messages.
 */
@Singleton
class AgentTools @Inject @Suppress("LongParameterList") constructor( // Hilt-injected dependencies
    private val gate: VoiceGate,
    private val batteryStateRepository: BatteryStateRepository,
    private val rangeCalculator: RangeCalculator,
    private val tripDao: TripDao,
    private val chargeDao: ChargeDao,
    private val actionDispatcher: ActionDispatcher,
    private val ruleDao: RuleDao,
    private val automationEngine: AutomationEngine,
    private val placeRepository: PlaceRepository,
    private val weatherClient: WeatherClient,
    private val exaSearchClient: ExaSearchClient,
    private val openRouterClient: OpenRouterClient,
    private val settingsRepository: SettingsRepository,
    @ApplicationContext private val context: Context,
    private val clusterVoiceControl: ClusterVoiceControl,
    private val chargerSearchClient: ChargerSearchClient,
    private val insightsManager: InsightsManager,
    private val llmConnections: LlmConnectionResolver,
) {
    // Split-screen dependencies are not in the @Inject constructor to avoid updating
    // every existing test file. Hilt injects them via method injection after construction;
    // tests that cover split_screen call injectSplit() directly.
    private var splitPrefs: SplitPreferences = DisabledSplitPreferences
    private var splitMgr: SplitSessionManager? = null

    /** Called by Hilt after construction; call manually in unit tests that test split_screen. */
    @Inject
    internal fun injectSplit(prefs: SplitPreferences, mgr: SplitSessionManager) {
        splitPrefs = prefs
        splitMgr = mgr
    }

    // Same method-injection reason as splitPrefs above: keeps every existing test constructor
    // call intact. Null until Hilt injects it; add_charge then leaves the session unpriced
    // rather than inventing a rate.
    private var costCalculator: CostCalculator? = null

    /** Called by Hilt after construction; call manually in unit tests that add charges. */
    @Inject
    internal fun injectCostCalculator(calculator: CostCalculator) {
        costCalculator = calculator
    }

    // Same method-injection reason as splitPrefs above: keeps every existing test constructor
    // call intact. The default is an in-memory instance, so remember_fact never crashes.
    private var driverMemory: DriverMemory = DriverMemory(prefs = null)

    /** Called by Hilt after construction; call manually in unit tests that test the memory tools. */
    @Inject
    internal fun injectDriverMemory(memory: DriverMemory) {
        driverMemory = memory
    }

    // Same method-injection reason as driverMemory above: keeps every existing test constructor
    // call intact. Null until Hilt injects it; forget_fact(all=true) then clears driverMemory only.
    private var dayMemory: DayMemory? = null

    /** Called by Hilt after construction; call manually in unit tests of forget_fact(all=true). */
    @Inject
    internal fun injectDayMemory(memory: DayMemory) {
        dayMemory = memory
    }

    /** Paired devices for the Bluetooth conditions of a rule; replaced in unit tests, which have no adapter. */
    internal var pairedBtDevicesProvider: () -> List<PairedBluetoothDevice> = ::pairedBluetoothDevices

    /** Callback wired by [AgentOrchestrator] to drop active conversation history on forget_fact(all=true). */
    internal var onForgetAllHistory: (() -> Unit)? = null

    // Same method-injection reason as splitPrefs above. Null until Hilt injects it; get_vehicle_state
    // then falls back to the old dev=1006 drive_mode mapping (see driveModeName below).
    private var helperClient: HelperClient? = null

    /** Called by Hilt after construction; call manually in unit tests of get_vehicle_state's
     *  drive_mode field. */
    @Inject
    internal fun injectHelperClient(client: HelperClient) {
        helperClient = client
    }

    // Same method-injection reason as splitPrefs above. Null until Hilt injects it; where_am_i
    // then answers with an error instead of guessing.
    private var settlementSearchClient: SettlementSearchClient? = null

    /** Called by Hilt after construction; call manually in unit tests of where_am_i. */
    @Inject
    internal fun injectSettlementSearch(client: SettlementSearchClient) {
        settlementSearchClient = client
    }

    // Same method-injection reason as splitPrefs above. Null until Hilt injects it; the car then
    // counts as not a hybrid and get_vehicle_state answers as on an EV.
    private var vehicleKindMonitor: VehicleKindMonitor? = null

    /** Called by Hilt after construction; call manually in unit tests of the hybrid fields. */
    @Inject
    internal fun injectVehicleKind(monitor: VehicleKindMonitor) {
        vehicleKindMonitor = monitor
    }

    // Wave 6A method injections: keep the primary @Inject constructor stable for existing tests.
    private var carStatusReader: CarStatusReader? = null
    private var dtcScanRepository: DtcScanRepository? = null
    private var tpmsRepository: TpmsRepository? = null
    private var pm25Reader: Pm25Reader? = null

    @Inject
    internal fun injectCarHealthSources(
        carStatusReader: CarStatusReader,
        dtcScanRepository: DtcScanRepository,
        tpmsRepository: TpmsRepository,
        pm25Reader: Pm25Reader,
    ) {
        this.carStatusReader = carStatusReader
        this.dtcScanRepository = dtcScanRepository
        this.tpmsRepository = tpmsRepository
        this.pm25Reader = pm25Reader
    }

    private var tripCounterResets: TripCounterResets? = null
    private var tariffPeriodDao: TariffPeriodDao? = null

    @Inject
    internal fun injectTripExtras(
        tripCounterResets: TripCounterResets,
        tariffPeriodDao: TariffPeriodDao,
    ) {
        this.tripCounterResets = tripCounterResets
        this.tariffPeriodDao = tariffPeriodDao
    }

    private var ruleLogDao: RuleLogDao? = null

    @Inject
    internal fun injectRuleLogDao(dao: RuleLogDao) {
        this.ruleLogDao = dao
    }

    private var themeController: ThemeModeController? = null
    private var headUnitMonitor: HeadUnitMonitorRepository? = null
    private var inAppDocs: InAppDocsRepository? = null

    @Inject
    internal fun injectV5Features(
        themeController: ThemeModeController,
        headUnitMonitor: HeadUnitMonitorRepository,
        inAppDocs: InAppDocsRepository,
    ) {
        this.themeController = themeController
        this.headUnitMonitor = headUnitMonitor
        this.inAppDocs = inAppDocs
    }

    private var adbVerdictMonitor: AdbVerdictMonitor? = null

    @Inject
    internal fun injectAdbVerdictMonitor(monitor: AdbVerdictMonitor) {
        this.adbVerdictMonitor = monitor
    }

    /** Metadata of the active media session returned by `media_control(action="now_playing")`. */
    data class NowPlayingInfo(
        val playing: Boolean,
        val title: String?,
        val artist: String?,
        val packageName: String?,
    )

    /** Test seam — reads active media session metadata for `media_control(now_playing)`. */
    internal var nowPlayingProvider: () -> NowPlayingInfo? = {
        runCatching {
            val controllers = MediaSessionListenerService.activeControllers(context)
            val target = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                ?: controllers.firstOrNull {
                    val st = it.playbackState?.state
                    st == PlaybackState.STATE_PAUSED || st == PlaybackState.STATE_BUFFERING
                }
            target?.let { c ->
                val meta = c.metadata
                NowPlayingInfo(
                    playing = c.playbackState?.state == PlaybackState.STATE_PLAYING,
                    title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() },
                    artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim()?.takeIf { it.isNotEmpty() },
                    packageName = c.packageName?.takeIf { it.isNotBlank() },
                )
            }
        }.getOrNull()
    }

    /** Test seam — false when the front axle has been proven absent by MotorPresence. */
    internal var frontMotorPresentProvider: () -> Boolean = {
        runCatching {
            val prefs = context.getSharedPreferences(SharedPrefsMotorPresenceStore.PREFS_NAME, Context.MODE_PRIVATE)
            "front" !in SharedPrefsMotorPresenceStore(prefs).load()
        }.getOrDefault(true)
    }

    /** Test seam — false when the rear axle has been proven absent by MotorPresence. */
    internal var rearMotorPresentProvider: () -> Boolean = {
        runCatching {
            val prefs = context.getSharedPreferences(SharedPrefsMotorPresenceStore.PREFS_NAME, Context.MODE_PRIVATE)
            "rear" !in SharedPrefsMotorPresenceStore(prefs).load()
        }.getOrDefault(true)
    }

    /** Retained test seam for backwards source compatibility with existing schema tests. */
    internal var ruleWatchScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Test seam — deterministic time for period queries. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** Test seam — overlay confirm gate for dangerous agent actions (П7). */
    internal var confirmGate: (Context, String, String, () -> Unit, () -> Unit) -> Boolean =
        { ctx, ruleName, summary, onConfirm, onCancel ->
            ConfirmOverlayManager.show(ctx, ruleName, summary, onConfirm, onCancel)
        }

    /** Test seam — scope that runs a confirmed dangerous dispatch off the UI thread. */
    internal var confirmScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Test seam — live GPS position, default reads TrackingService's last known fix. */
    internal var locationProvider: () -> Pair<Double, Double>? =
        { TrackingService.lastLocation.value?.let { it.latitude to it.longitude } }

    /** A GPS fix for where_am_i: [ageMs] since it was taken, [live] = delivered by the GPS
     *  listener in this service run rather than the start-time last-known seed. */
    internal data class GpsFix(val lat: Double, val lon: Double, val ageMs: Long, val live: Boolean)

    /** Test seam - monotonic clock for [gpsFixAgeMs], default SystemClock.elapsedRealtimeNanos().
     *  Not System.currentTimeMillis()/Location.time: a wall-clock change (manual or NTP) must not
     *  turn a stale fix fresh, or a fresh one stale. */
    internal var elapsedRealtimeNanos: () -> Long = { SystemClock.elapsedRealtimeNanos() }

    /** GPS fix age from the monotonic clock in [elapsedRealtimeNanos], immune to the wall clock
     *  ([nowMs]) changing underneath it. A provider that leaves the monotonic stamp unset (0)
     *  would make every fix look as old as the uptime, so such a fix falls back to the wall clock. */
    internal fun gpsFixAgeMs(location: Location): Long {
        val stamp = location.elapsedRealtimeNanos
        val ageMs = if (stamp > 0L) (elapsedRealtimeNanos() - stamp) / 1_000_000L else nowMs() - location.time
        return ageMs.coerceAtLeast(0L)
    }

    /** Test seam - [locationProvider] plus the age and origin of the fix, for where_am_i. Reads
     *  TrackingService's location+live snapshot once, so the two never come from different fixes. */
    internal var gpsFixProvider: () -> GpsFix? = {
        TrackingService.lastLocationFix?.let { fix ->
            GpsFix(fix.location.latitude, fix.location.longitude, gpsFixAgeMs(fix.location), fix.isLive)
        }
    }

    /** Test seam - launchable apps as label to package pairs. */
    internal var launcherAppsProvider: () -> List<Pair<String, String>> = { queryLauncherApps() }

    /** Test seam - a11y read of the Navigator window. findNavigatorRoot() also sees the
     *  Navigator when it is minimized or projected to the instrument cluster (display 2),
     *  where rootInActiveWindow is blind. Caller-side recycle happens here. */
    internal var naviScreenProvider: () -> NaviScreenReader.ScreenInfo? = {
        val root = SteeringWheelKeyService.instance?.findNavigatorRoot()
        try {
            NaviScreenReader.read(root)
        } finally {
            @Suppress("DEPRECATION")
            root?.let { r -> runCatching { r.recycle() } }
        }
    }

    /** Test seam - which packages came to the front since [sinceMs]: the UsageStats
     *  ACTIVITY_RESUMED one and the live a11y window one. Android 12 blocks background activity
     *  starts SILENTLY, so a non-throwing startActivity alone is not proof. */
    internal var foregroundPackagesSince: (Long) -> List<String> = { sinceMs ->
        val viaEvents = runCatching {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE)
                as android.app.usage.UsageStatsManager
            CameraStateMonitor.latestResumed(usm, sinceMs, System.currentTimeMillis() + 1)?.first
        }.getOrNull()
        val viaWindow = runCatching {
            SteeringWheelKeyService.instance?.rootInActiveWindow?.packageName?.toString()
        }.getOrNull()
        listOfNotNull(viaEvents, viaWindow)
    }

    /** Test seam - did the Navigator reach the foreground since [sinceMs]? */
    internal var naviForegroundCheck: (Long) -> Boolean = { sinceMs ->
        NaviRouteHolder.NAVI_PACKAGE in foregroundPackagesSince(sinceMs)
    }

    /** The same question for app="maps" (#200): Maps ships under several store package names,
     *  and waiting for the Navigator there would call a working route a failure. */
    internal var mapsForegroundCheck: (Long) -> Boolean = { sinceMs ->
        foregroundPackagesSince(sinceMs).any { it in NavPackages.YANDEX_MAPS }
    }

    /** The same question for a route pinned to 2GIS or Waze (#305): that package, not the Navigator. */
    internal var pinnedForegroundCheck: (Long, String) -> Boolean = { since, pkg ->
        pkg in foregroundPackagesSince(since)
    }

    /** Test seam - poll interval for the navigate foreground verification. */
    internal var naviVerifyIntervalMs = 150L

    /** Test seam - poll attempts before declaring the Navigator missing (34 x 150ms ≈ 5s). */
    internal var naviVerifyAttempts = 34

    // All agent navigation goes through here: startActivity "success" only means "no exception
    // thrown", Android 12 background-start blocks are silent. Verify the Navigator actually
    // surfaced before letting the LLM claim the route was built.
    private suspend fun dispatchNavigate(displayName: String, payload: JSONObject): DispatchResult {
        val since = System.currentTimeMillis() - 1_000L
        // The route went to whichever app the payload named or the settings default resolved
        // to (#200), so that is the app whose arrival proves it: waiting for the Navigator on
        // a Maps route (explicit app="maps" or Maps chosen in settings) fails a working route.
        // The same goes for a route pinned to 2GIS or Waze (#305).
        val maps = actionDispatcher.willOpenMaps(payload)
        val pinned = if (maps) null else actionDispatcher.willOpenPinned(payload)?.takeIf { it.isNotBlank() }
        val surfaced: (Long) -> Boolean = when {
            maps -> mapsForegroundCheck
            pinned != null -> { since -> pinnedForegroundCheck(since, pinned) }
            else -> naviForegroundCheck
        }
        val appName = appNameFor(maps, pinned)
        val result = actionDispatcher.dispatch(
            ActionDef(command = "", displayName = displayName, kind = "navigate",
                payload = payload.toString()), data = null)
        if (!result.success) return result
        repeat(naviVerifyAttempts) {
            if (runCatching { surfaced(since) }.getOrDefault(false)) return result
            delay(naviVerifyIntervalMs)
        }
        return DispatchResult(false,
            "интент отправлен, но $appName не вышел на передний план: маршрут скорее всего " +
                "не построен, предложи пользователю открыть приложение вручную")
    }

    /** The app the driver should look for in the failure notice of a navigate dispatch. */
    private fun appNameFor(maps: Boolean, pinned: String?): String {
        val pkg = pinned ?: return if (maps) "Яндекс Карты" else "Навигатор"
        return when (pkg) {
            RouteNavigatorUris.DGIS_PACKAGE -> "2ГИС"
            RouteNavigatorUris.WAZE_PACKAGE -> "Waze"
            in NavPackages.ORGANIC_MAPS -> "Organic Maps"
            in NavPackages.MAPSME -> "Maps.me"
            else -> "Навигатор"
        }
    }

    private fun queryLauncherApps(): List<Pair<String, String>> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0).map {
            it.loadLabel(pm).toString() to it.activityInfo.packageName
        }
    }

    @Suppress("RedundantSuspendModifier") // kept suspend for caller and test compatibility
    suspend fun schemas(includeAutomationTools: Boolean = true): JSONArray =
        agentToolSchemas(includeAutomationTools)

    // runCatching swallows CancellationException (it is an Exception subtype), which would turn
    // a PTT-stop cancellation mid-suspend-call (e.g. ruleDao.getEnabled(), findByName()) into a
    // caught failure instead of letting it unwind to execute()'s top-level rethrow. Use this in
    // place of runCatching everywhere in this file so cancellation still propagates.
    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Throwable, not Exception: keeps runCatching's scope so device-only Errors
            // (e.g. NoSuchMethodError absent from JVM tests) still map to the site's
            // Russian error instead of escaping the tool call.
            Result.failure(e)
        }

    suspend fun execute(call: AgentToolCall, allowAutomationTools: Boolean = true): String {
        val args = runCatchingCancellable { JSONObject(call.arguments.ifBlank { "{}" }) }
            .getOrElse { return BAD_ARGS_ERROR }
        // Last-resort net: every branch already has its own runCatching guards for specific
        // Russian messages, but a future/overlooked throw must still never escape as a raw
        // exception. CancellationException must be rethrown, not swallowed here, or a PTT-stop
        // mid-tool-call would silently turn into an error JSON instead of cancelling the session.
        return try {
            if (!allowAutomationTools && call.name in AUTOMATION_TOOLS) {
                return """{"error":"инструмент ${call.name} недоступен в сессии, запущенной автоматизацией"}"""
            }
            when (call.name) {
                "get_vehicle_state" -> vehicleState()
                "get_car_health" -> getCarHealth(args)
                "get_weather" -> getWeather(args)
                "where_am_i" -> whereAmI()
                "web_search" -> webSearch(args)
                "get_app_status" -> getAppStatus(args)
                "search_app_help" -> buildHelpSearchJson(args, inAppDocs, currentVoiceLanguage().code)
                "get_app_changelog" -> buildAppChangelogJson(args, inAppDocs, currentVoiceLanguage().code, BuildConfig.VERSION_NAME)
                "query_trips" -> queryTrips(args)
                "query_charges" -> queryCharges(args)
                "add_charge" -> addCharge(args)
                "get_stats_summary" -> statsSummary(args)
                "vehicle_control" -> vehicleControl(args)
                "media_volume" -> mediaVolume(args)
                "media_control" -> mediaControl(args)
                "run_automation" -> runAutomation(args)
                "list_automations" -> listAutomations()
                "list_places" -> listPlaces()
                "create_place" -> createPlace(args)
                "remember_fact" -> rememberFact(args)
                "forget_fact" -> forgetFact(args)
                "navigate_to" -> navigateTo(args)
                "show_on_map" -> showOnMap(args)
                "search_on_map" -> searchOnMap(args)
                "show_point_on_map" -> showPointOnMap(args)
                "find_chargers" -> findChargers(args)
                "range_to_destination" -> rangeToDestination(args)
                "get_route_info" -> routeInfo()
                "headunit_control" -> headunitControl(args)
                "go_home" -> dispatchPlain("go_home", "Домой")
                "go_back" -> dispatchPlain("go_back", "Назад")
                // The voice session closes itself on this outcome (VoiceController); nothing to do here.
                "end_conversation" -> """{"ok":true}"""
                "play_music" -> playMusic(args)
                "youtube" -> youtubeTool(args)
                "launch_app" -> launchAppTool(args)
                "set_cluster_projection" -> setClusterProjection(args)
                "set_sentry" -> setSentry(args)
                "set_hotspot" -> setHotspot(args)
                "set_screen" -> setScreen(args)
                "split_screen" -> splitScreen(args)
                "set_automation_enabled" -> setAutomationEnabled(args)
                "get_automation_builder_guide" -> automationBuilderGuide()
                "create_automation" -> createAutomation(args)
                else -> """{"error":"неизвестный инструмент ${call.name}"}"""
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            INTERNAL_ERROR
        }
    }

    private suspend fun getCarHealth(args: JSONObject): String = buildCarHealthJson(
        args,
        CarHealthContext(
            snapshot = gate.vehicleSnapshot(),
            carStatusReader = carStatusReader,
            dtcScanRepository = dtcScanRepository,
            tpmsRepository = tpmsRepository,
            pm25Reader = pm25Reader,
            chargeDao = chargeDao,
            frontMotorPresent = runCatchingCancellable { frontMotorPresentProvider() }.getOrDefault(true),
            rearMotorPresent = runCatchingCancellable { rearMotorPresentProvider() }.getOrDefault(true),
            nowMs = nowMs(),
        ),
    )

    private suspend fun getAppStatus(args: JSONObject): String = buildAppStatusJson(
        args,
        AppStatusContext(
            context = context,
            adbVerdictMonitor = adbVerdictMonitor,
            helperClient = helperClient,
            headUnitMonitor = headUnitMonitor,
        ),
    )

    // --- get_vehicle_state ---

    private suspend fun vehicleState(): String {
        val d = gate.vehicleSnapshot()
            ?: return """{"error":"нет данных с машины (нет связи или машина спит)"}"""
        val o = JSONObject()
        fun putIf(key: String, v: Any?) { if (v != null) o.put(key, v) }
        // The snapshot is never cleared on transport loss, so the model needs its age to
        // tell a live reading from a stale one (see TrackingService.lastDataAtMs).
        putIf("age_s", gate.snapshotAgeMs()?.let { it / 1000L })
        putIf("soc_percent", d.soc)
        putIf("speed_kmh", d.speed)
        putIf("power_kw", d.power)
        putIf("gear", when (d.gear) { 1 -> "P"; 2 -> "R"; 3 -> "N"; 4 -> "D"; else -> null })
        putIf("mileage_km", d.mileage)
        putIf("inside_temp_c", d.insideTemp)
        putIf("outside_temp_c", d.exteriorTemp)
        putIf("ac_on", d.acStatus?.let { it == 1 })
        putIf("ac_temp_c", d.acTemp)
        putIf("fan_level", d.fanLevel)
        // Same 1..5 enum the blow-direction actions write (CommandTranslator ac_wind_mode):
        // the agent could set it but not read it back, which is worse than not having it.
        putIf("ac_wind_mode", when (d.acWindMode) {
            1 -> "в лицо"
            2 -> "в лицо и ноги"
            3 -> "в ноги"
            4 -> "в ноги и на стекло"
            5 -> "на стекло"
            else -> null
        })
        putIf("recirculation_inner", d.acCirc?.let { it == 1 })
        putIf("defrost_front_on", d.acDefrostFront?.let { it == 1 })
        putIf("ac_auto_mode", d.acCtrlMode?.let { it == 0 })
        putIf("seat_heat_driver_level", d.seatHeatDriver)
        putIf("seat_vent_driver_level", d.seatVentDriver)
        putIf("seat_heat_passenger_level", d.seatHeatPassenger)
        putIf("seat_vent_passenger_level", d.seatVentPassenger)
        putIf("window_front_left_pct", d.windowFL)
        putIf("window_front_right_pct", d.windowFR)
        putIf("window_rear_left_pct", d.windowRL)
        putIf("window_rear_right_pct", d.windowRR)
        putIf("sunroof_pct", d.sunroof)
        putIf("trunk_open", d.trunk?.let { it == 1 })
        putIf("hood_open", d.hood?.let { it == 1 })
        putIf("locked", d.lockFL?.let { it == 2 })
        // Absent door sensors -> omit the key entirely: a hardcoded 0 would read as
        // "all doors closed" while the truth is "unknown" (e.g. reduced D+ payload).
        val doorStates = listOfNotNull(d.doorFL, d.doorFR, d.doorRL, d.doorRR)
        if (doorStates.isNotEmpty()) o.put("doors_open", doorStates.count { it == 1 })
        putIf("tire_press_fl_kpa", d.tirePressFL)
        putIf("tire_press_fr_kpa", d.tirePressFR)
        putIf("tire_press_rl_kpa", d.tirePressRL)
        putIf("tire_press_rr_kpa", d.tirePressRR)
        putIf("tire_temp_fl_c", d.tyreTempFL)
        putIf("tire_temp_fr_c", d.tyreTempFR)
        putIf("tire_temp_rl_c", d.tyreTempRL)
        putIf("tire_temp_rr_c", d.tyreTempRR)
        // Deterministic low-pressure flag so the model reliably warns by voice.
        // 210 kPa is ~16% below the Leopard 3 cold placard (~250 kPa).
        val tirePressures = listOfNotNull(d.tirePressFL, d.tirePressFR, d.tirePressRL, d.tirePressRR)
        if (tirePressures.isNotEmpty() && tirePressures.any { it < TIRE_WARN_MIN_KPA }) {
            o.put("tire_pressure_warning",
                "давление в одном из колёс ниже нормы, предупреди водителя")
        }
        // Power split between the motors, from the same helper the «Техника» screen uses.
        // Null = single-motor car or no data; Idle = standing still, where the ratio is noise.
        when (val split = motorSplitPercent(d.motorCurrentFront, d.motorCurrentRear)) {
            is MotorSplit.Share -> {
                o.put("motor_share_front_pct", split.frontPercent)
                o.put("motor_share_rear_pct", split.rearPercent)
            }
            MotorSplit.Idle -> o.put("motor_share", "моторы сейчас не тянут")
            null -> Unit
        }
        // What the BMS allows right now; the peak on hard acceleration is higher.
        putIf("bms_max_charge_kw", d.bmsMaxChargeKw)
        putIf("bms_max_discharge_allow_kw", d.bmsMaxDischargeAllowKw)
        // Despite its SDK name this fid is the pack's current nominal capacity, Ah (#402).
        putIf("battery_capacity_ah", d.bmsMaxDischargeKw)
        putIf("voltage_12v", d.voltage12v)
        putIf("battery_temp_avg_c", d.avgBatTemp)
        putIf("battery_temp_max_c", d.maxBatTemp)
        putIf("battery_temp_min_c", d.minBatTemp)
        putIf("cell_voltage_min_v", d.minCellVoltage)
        putIf("cell_voltage_max_v", d.maxCellVoltage)
        // Cell delta in millivolts -- the unit battery diagnostics are discussed in.
        if (d.minCellVoltage != null && d.maxCellVoltage != null) {
            o.put("cell_voltage_delta_mv", ((d.maxCellVoltage - d.minCellVoltage) * 1000).roundToInt())
        }
        // Gun fid: 1=NONE, 2=AC, 3=DC, 4=AC_DC, 5=VTOL -- NONE is 1, not 0.
        putIf("charging_gun_connected", d.chargeGunState?.let { it >= 2 })
        // The old dev=1006 fid (d.driveMode) stays 3/NORMAL for sand/mud/mountain/smart (live L3
        // 2026-09-27); prefer driveModeTarget already present in the snapshot before falling back to IPC.
        putIf("drive_mode", driveModeName(d.driveModeTarget, d.driveMode))
        putIf("work_mode", when (d.workMode) { 0 -> "STOP"; 1 -> "EV"; 2 -> "FORCED_EV"; 3 -> "HEV"; else -> null })
        putIf("light_low_beam_on", d.lightLow?.let { it == 1 })
        putIf("light_high_beam_on", d.lightHigh?.let { it == 1 })
        putIf("light_side_on", d.lightSide?.let { it == 1 })
        // DRL fid: 1=ON, 2=OFF, 0=invalid -- not a plain boolean.
        putIf("light_drl_on", when (d.drl) { 1 -> true; 2 -> false; else -> null })
        // Cabin sensors (sensors wave). Absent sensor -> omit the key: null must
        // read as "unknown", not as a fabricated false.
        putIf("seatbelt_driver_fastened", d.seatbeltFL?.let { it == 1 })
        putIf("seatbelt_front_passenger_fastened", d.seatbeltFR?.let { it == 1 })
        // Occupancy raw codes: 1=free, 2=occupied.
        putIf("seat_occupied_driver", d.occupancyFL?.let { it == 2 })
        putIf("seat_occupied_front_passenger", d.occupancyFR?.let { it == 2 })
        putIf("seat_occupied_rear_left", d.occupancyRL?.let { it == 2 })
        putIf("seat_occupied_rear_middle", d.occupancyRM?.let { it == 2 })
        putIf("seat_occupied_rear_right", d.occupancyRR?.let { it == 2 })
        putIf("ambient_light_level_1dark_5bright", d.lightLevel)
        putIf("key_fob_battery_ok", d.keyBatteryStatus?.let { it == 0 })
        putIf("rain_detected", d.rain?.let { it == 1 })
        putIf("cruise_active", d.cruiseMode?.let { it in 3..7 })
        // Blind-spot cameras are a BYDMate feature, not a car parameter: the driver asks why
        // the picture does not appear, and the answer is usually "off" or "below the threshold".
        runCatchingCancellable { BlindSpotPreferences(context) }.getOrNull()?.let { bs ->
            o.put("blind_spot_cameras_enabled", bs.enabled)
            if (bs.enabled) o.put("blind_spot_cameras_from_kmh", bs.thresholdKmh)
        }
        // Deterministic belt flag (same pattern as tire_pressure_warning): moving with
        // the driver unbuckled, or an occupied front passenger seat unbuckled.
        val moving = (d.speed ?: 0) > 0
        val driverUnbuckled = d.seatbeltFL == 0
        val passengerUnbuckled = d.occupancyFR == 2 && d.seatbeltFR == 0
        if (moving && (driverUnbuckled || passengerUnbuckled)) {
            o.put("seatbelt_warning", "кто-то не пристёгнут при движении, предупреди водителя")
        }
        locationProvider()?.let { (lat, lon) ->
            o.put("gps_lat", lat)
            o.put("gps_lon", lon)
            runCatchingCancellable { placeRepository.getAllSnapshot() }.getOrNull()
                ?.firstOrNull { PlaceGeometry.isInside(lat, lon, it.lat, it.lon, it.radiusM) }
                ?.let { p -> o.put("place", p.name) }
        }
        var soh: Double? = null
        val batteryState = runCatchingCancellable { batteryStateRepository.cached() }
            .getOrNull()?.takeIf { it.autoserviceAvailable }
            ?: runCatchingCancellable { batteryStateRepository.refresh() }.getOrNull()
        batteryState?.let { b ->
            soh = b.sohPercent?.toDouble()
            // Float -> Double: Android org.json has no put(String, float) overload.
            putIf("soh_percent", soh)
            putIf("lifetime_km", b.lifetimeKm?.toDouble())
            putIf("lifetime_kwh", b.lifetimeKwh?.toDouble())
        }
        // A DM-i reports its own ranges; SOC x capacity would be an invented range there.
        val hybrid = isHybrid()
        if (hybrid) {
            val hybridRange = hybridDashboardRange(d)
            putIf("range_km", hybridRange?.evKm)
            putIf("ev_range_km", hybridRange?.evKm)
            putIf("fuel_percent", d.fuelPercent)
            val tankLiters = runCatchingCancellable { settingsRepository.getFuelTankLiters() }.getOrNull()
            val tankEst = com.bydmate.app.domain.calculator.FuelTankMath.estimate(d.fuelPercent, tankLiters)
            putIf("fuel_tank_liters", tankLiters)
            putIf("fuel_liters_est", tankEst?.remainingLiters)
            putIf("fuel_to_full_liters_est", tankEst?.toFullLiters)
            putIf("fuel_range_km", hybridRange?.fuelKm)
            putIf("total_range_km", hybridRange?.totalKm)
            putIf("engine_rpm", d.engineRpm)
            putIf("mileage_hev_km", d.mileageHevKm)
            putIf("mileage_ev_km", d.mileageEvKm)
        }
        // Every figure below is SOC x capacity, so a DM-i gets none of them.
        if (!hybrid) runCatchingCancellable {
            rangeCalculator.estimateDetailed(d.soc, d.totalElecConsumption, d.avgBatTemp, d.exteriorTemp)
        }
            .getOrNull()?.let { est ->
                val nominalCap = runCatchingCancellable { settingsRepository.getBatteryCapacity() }
                    .getOrNull()?.takeIf { it > 0.0 } ?: est.capacityKwh
                o.put("range_km", est.rangeKm.roundToInt())
                o.put("battery_capacity_kwh", nominalCap)
                o.put("battery_remaining_kwh", (est.remainingKwh * 10).roundToInt() / 10.0)
                o.put("avg_consumption_kwh_100km", (est.avgKwhPer100 * 10).roundToInt() / 10.0)
                val s = soh
                if ((s != null && s in com.bydmate.app.data.charging.AutoserviceChargingDetector.SOH_SANITY_MIN..100.0) ||
                    est.capacityKwh < nominalCap - 0.05
                ) {
                    o.put("battery_effective_capacity_kwh", (est.capacityKwh * 10).roundToInt() / 10.0)
                }
            }
        appendVehicleStateV5Extras(o, d, hybrid, settingsRepository)
        return o.toString()
    }

    /**
     * Real drive mode name from SETTING_TARGET_DRIVING_MODE (dev=1023, the fid DriveModeChannel
     * writes and verifies). Uses [targetFromSnapshot] directly without IPC whenever the snapshot
     * already carries it; falls back to HelperClient read only when [targetFromSnapshot] is null,
     * and finally to the dev=1006 mapping in [fallback].
     */
    private suspend fun driveModeName(targetFromSnapshot: Int?, fallback: Int?): String? {
        val target = if (targetFromSnapshot != null) {
            SentinelDecoder.decodeInt(targetFromSnapshot)
        } else {
            helperClient?.let { hc ->
                runCatchingCancellable { hc.read(WriteAllowlist.DRIVE_MODE_DEV, WriteAllowlist.DRIVE_MODE_TARGET_FID)?.toInt() }
                    .getOrNull()
            }?.let { SentinelDecoder.decodeInt(it) }
        }
        val name = when (target) {
            null -> null
            DriveMode.TARGET_FLOTATION -> "FLOTATION"
            else -> DriveMode.entries.firstOrNull { it.value == target }?.name
        }
        return name ?: when (fallback) { 1 -> "ECO"; 2 -> "SPORT"; 3 -> "NORMAL"; 4 -> "SNOW"; else -> null }
    }

    // --- get_weather ---

    private suspend fun getWeather(args: JSONObject): String {
        val city = args.optString("city").trim().ifBlank { null }
        val lang = currentVoiceLanguage()
        val lat: Double
        val lon: Double
        // Name of the place the forecast is for: the geocoder's name on the city path, the
        // saved Place on the GPS path (Open-Meteo has no reverse geocoding), null if neither.
        val location: String?
        if (city != null) {
            val geo = weatherCall("geocode") { weatherClient.geocode(city, lang) }.getOrElse { return weatherErrorJson(it) }
            lat = geo.lat
            lon = geo.lon
            location = geo.name.ifBlank { null }
        } else {
            val gps = locationProvider() ?: return """{"error":"нет GPS и не указан город"}"""
            lat = gps.first
            lon = gps.second
            location = placeNameAt(lat, lon)
        }
        val forecast = weatherCall("forecast") { weatherClient.forecast(lat, lon, lang) }.getOrElse { return weatherErrorJson(it) }
        if (location == null) return forecast
        // location is a String, so no put(String, float) hazard here.
        return JSONObject(forecast).put("location", location).toString()
    }

    // Same saved-place lookup as get_vehicle_state: first Place whose radius contains the fix,
    // exception-safe so a DAO failure just omits the name instead of failing the weather call.
    private suspend fun placeNameAt(lat: Double, lon: Double): String? =
        runCatchingCancellable { placeRepository.getAllSnapshot() }.getOrNull()
            ?.firstOrNull { PlaceGeometry.isInside(lat, lon, it.lat, it.lon, it.radiusM) }
            ?.name

    // One line per failed weather request: exception class, HTTP code and time only. The message
    // and the URL are never logged, the forecast query carries the car's coordinates.
    private suspend fun <T> weatherCall(step: String, call: suspend () -> Result<T>): Result<T> {
        val startMs = nowMs()
        return call().onFailure { e ->
            Log.w(TAG, "get_weather: $step failed: ${e.javaClass.simpleName} " +
                "http=${(e as? WeatherClient.HttpError)?.code ?: "-"} took=${nowMs() - startMs}ms")
        }
    }

    // Raw Throwable messages are English ("timeout", "No value for current") and must not leak
    // into the error JSON the LLM reads back to the driver; only WeatherClient.UserError carries
    // deliberately user-facing Russian text.
    private fun weatherErrorJson(e: Throwable): String {
        val msg = (e as? WeatherClient.UserError)?.message ?: "погода недоступна"
        return JSONObject().put("error", msg).toString()
    }

    // --- web_search ---

    // Exa failure falls through to the primary connection's native search; only when the
    // whole chain fails does it collapse to the fixed Russian string: raw Throwable
    // messages from search engines are English and must never reach the LLM.
    private suspend fun webSearch(args: JSONObject): String {
        val query = args.optString("query").trim()
        if (query.isEmpty()) return """{"error":"не указан запрос"}"""
        val exaKey = runCatchingCancellable {
            settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "")
        }.getOrDefault("")
        if (exaKey.isNotBlank()) {
            exaSearchClient.search(exaKey, query).onSuccess { return it }
            // Exa failed: fall through to the primary connection's native search.
        }
        return nativeSearch(query)
    }

    /** Native search of the PRIMARY connection; Google direct and custom connections have none. */
    private suspend fun nativeSearch(query: String): String {
        val conn = runCatchingCancellable { llmConnections.primary() }.getOrNull() ?: return SEARCH_ERROR
        return when (conn.id) {
            LlmConnectionResolver.ID_OPENROUTER -> openRouterWebSearch(conn, query)
            else -> SEARCH_ERROR
        }
    }

    /** One-shot completion with the openrouter:web_search server tool doing the search server-side. */
    private suspend fun openRouterWebSearch(conn: LlmConnection, query: String): String {
        val lang = currentVoiceLanguage()
        val systemPrompt = if (lang == VoiceLanguage.RU) {
            "Найди в интернете актуальную информацию по запросу пользователя и изложи факты кратко, по-русски, с датами и источниками."
        } else {
            "Find up-to-date information on the web for the user's query and summarize the facts concisely in ${lang.promptName}, with dates and sources."
        }
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", query))
        val tools = JSONArray().put(JSONObject().put("type", "openrouter:web_search"))
        val extras = LlmAgentBackend.providerExtras(conn, streaming = false)
        val message = openRouterClient.chatRaw(conn.baseUrl, conn.apiKey, conn.model, messages, tools, extras)
            .getOrElse { return SEARCH_ERROR }
        val content = if (message.isNull("content")) null
            else message.optString("content").takeIf { it.isNotBlank() }
        return content ?: SEARCH_ERROR
    }

    // --- query_trips / query_charges ---

    /** Absolute range from "from"/"to" (YYYY-MM-DD, device timezone, "to" inclusive) when given;
     *  otherwise the legacy relative "period" (day/week/month back from now). Null = bad args. */
    private fun periodRange(args: JSONObject): Pair<Long, Long>? {
        val fromStr = args.optString("from").trim()
        if (fromStr.isNotEmpty()) {
            // SimpleDateFormat.parse consumes a prefix and ignores trailing garbage even with
            // isLenient=false ("2026-06-01xyz" parses fine) -- require the exact shape first.
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
            fun parseDay(s: String): Long? =
                if (!s.matches(Regex("""\d{4}-\d{2}-\d{2}"""))) null
                else runCatching { fmt.parse(s)!!.time }.getOrNull()
            val from = parseDay(fromStr) ?: return null
            val toStr = args.optString("to").trim()
            val toDay = if (toStr.isEmpty()) from else (parseDay(toStr) ?: return null)
            if (toDay < from) return null
            // Half-open day boundary (AC-14): DAO compares start_ts <= :to, so stop
            // 1 ms short of next-day midnight — an exactly-00:00 record belongs to
            // the NEXT day, not this period.
            return from to toDay + DAY_MS - 1
        }
        val now = nowMs()
        val from = when (args.optString("period")) {
            "day" -> now - DAY_MS
            "week" -> now - 7 * DAY_MS
            "month" -> now - 30 * DAY_MS
            else -> return null
        }
        return from to now
    }

    private suspend fun queryTrips(args: JSONObject): String {
        when (args.optString("mode").trim().lowercase(Locale.ROOT)) {
            "recent" -> return buildRecentTripsJson(args, tripDao)
            "counters" -> return buildTripCountersJson(
                TripQueryContext(
                    tripDao = tripDao,
                    tripCounterResets = tripCounterResets,
                    settingsRepository = settingsRepository,
                    sessionStartedAt = sessionProvider(),
                    nowMs = nowMs(),
                ),
            )
            "tariffs" -> return buildTariffsJson(tariffPeriodDao, settingsRepository, nowMs())
            "", "summary" -> Unit
            else -> return BAD_ARGS_ERROR
        }
        val (from, to) = periodRange(args)
            ?: return PERIOD_ERROR
        val s = tripDao.getPeriodSummary(from, to)
        return JSONObject().apply {
            put("trips", s.tripCount)
            put("distance_km", round1(s.totalKm))
            put("energy_kwh", round1(s.totalKwh))
            if (s.kwhKm > 0.5) put("avg_kwh_per_100km", round1(s.knownDistKwh / s.kwhKm * 100))
            put("cost", round1(s.totalCost))
            if (s.totalFuelLiters > 0.0) {
                put("fuel_liters", round1(s.totalFuelLiters))
                put("fuel_cost", round1(s.totalFuelCost))
                if (s.totalKm > 0.5) put("avg_l_per_100km", round1(s.totalFuelLiters / s.totalKm * 100))
            }
        }.toString()
    }

    private suspend fun queryCharges(args: JSONObject): String {
        val (from, to) = periodRange(args)
            ?: return PERIOD_ERROR
        val summary = chargeDao.getPeriodSummary(from, to)
        val split = InsightStatsAggregator.chargingWeek(
            // <= to matches getPeriodSummary's inclusive upper bound so the AC/DC split always
            // sums to the top-level totals, including a charge starting exactly at the boundary.
            chargeDao.getCompletedSince(from).filter { it.startTs <= to })
        return JSONObject().apply {
            put("sessions", summary.sessionCount)
            put("energy_kwh", round1(summary.totalKwh))
            put("cost", round1(summary.totalCost))
            put("ac_kwh", round1(split.acKwh))
            put("dc_kwh", round1(split.dcKwh))
            put("ac_sessions", split.acSessions)
            put("dc_sessions", split.dcSessions)
        }.toString()
    }

    // Mirrors the manual add path (ChargesViewModel.onCreateNewCharge + ChargeEditDialog):
    // kWh derived from SOC delta x battery capacity when both SOC given, otherwise explicit
    // kwh; cost = kWh x tariff (settings default by type unless spoken). detectionSource
    // stays "manual" so every existing screen/stat treats it like a hand-entered record.
    private suspend fun addCharge(args: JSONObject): String {
        val type = args.optString("type", "AC").uppercase(Locale.US)
        if (type != "AC" && type != "DC") return BAD_ARGS_ERROR
        val socStart = if (args.has("soc_start")) args.optInt("soc_start", -1) else null
        val socEnd = if (args.has("soc_end")) args.optInt("soc_end", -1) else null
        if (socStart != null && socStart !in 0..100) return BAD_ARGS_ERROR
        if (socEnd != null && socEnd !in 0..100) return BAD_ARGS_ERROR
        if (socStart != null && socEnd != null && socEnd <= socStart) {
            return """{"error":"конечный процент должен быть больше начального"}"""
        }

        val kwhFromSoc = if (socStart != null && socEnd != null) {
            val capacity = runCatchingCancellable { settingsRepository.getBatteryCapacity() }
                .getOrDefault(72.9)
            (socEnd - socStart) / 100.0 * capacity
        } else null
        val kwhManual = if (args.has("kwh")) args.optDouble("kwh").takeIf { it > 0.0 } else null
        val kwh = kwhFromSoc ?: kwhManual
            ?: return """{"error":"нужен либо процент заряда с и по, либо количество кВтч"}"""

        val spokenTariff = if (args.has("tariff")) {
            args.optDouble("tariff").takeIf { it >= 0.0 } ?: return BAD_ARGS_ERROR
        } else null

        val startTs = args.optString("date").trim().let { dateStr ->
            if (dateStr.isEmpty()) System.currentTimeMillis()
            else parseDayToNoon(dateStr) ?: return """{"error":"дата должна быть в формате ГГГГ-ММ-ДД"}"""
        }

        val cost = chargeCost(spokenTariff, startTs, type, kwh)
        val tariff = if (kwh > 0.0) cost / kwh else 0.0

        val saved = saveManualCharge(
            ChargeEntity(
                id = 0L,
                startTs = startTs,
                endTs = startTs + 3_600_000L,
                type = type,
                gunState = 2,
                detectionSource = "manual",
                socStart = socStart,
                socEnd = socEnd,
                kwhCharged = kwh,
                kwhChargedSoc = kwhFromSoc,
                cost = cost,
                costManual = spokenTariff != null,
            )
        )
        if (!saved) return INTERNAL_ERROR

        val currency = runCatchingCancellable { settingsRepository.getCurrency() }.getOrNull()
        return JSONObject()
            .put("ok", true)
            .put("type", type)
            .apply {
                if (socStart != null) put("soc_start", socStart)
                if (socEnd != null) put("soc_end", socEnd)
            }
            .put("kwh", Math.round(kwh * 100) / 100.0)
            .put("cost", Math.round(cost * 100) / 100.0)
            .put("tariff", tariff)
            .apply { currency?.let { put("currency", it.symbol) } }
            .toString()
    }

    /**
     * Stores a hand-entered session and re-prices what it can affect: a backdated charge
     * changes what a kWh in the pack cost from that day on, so the trips already priced
     * after it have to be re-priced too. False when the row could not be written.
     */
    private suspend fun saveManualCharge(charge: ChargeEntity): Boolean {
        runCatchingCancellable { chargeDao.insert(charge) }.getOrElse { return false }
        runCatchingCancellable { costCalculator?.recalculate(charge.startTs, Long.MAX_VALUE) }
        return true
    }

    /**
     * A spoken rate is the user pricing the session by hand; without one the period covering
     * that date decides, losses included.
     */
    private suspend fun chargeCost(
        spokenTariff: Double?,
        startTs: Long,
        type: String,
        kwh: Double,
    ): Double {
        if (spokenTariff != null) return kwh * spokenTariff
        return runCatchingCancellable {
            costCalculator?.costForNewCharge(startTs = startTs, type = type, kwhCharged = kwh)
        }.getOrNull() ?: 0.0
    }

    private suspend fun statsSummary(args: JSONObject): String {
        val periodDays = if (args.optString("period") == "month") 30 else 7
        val metrics = runCatchingCancellable { insightsManager.dynamicsFor(periodDays) }
            .getOrElse { return INTERNAL_ERROR }
        val insightJson = buildInsightJson(
            runCatchingCancellable { insightsManager.getDisplayInsight(periodDays) }.getOrNull(),
        )
        if (metrics.isEmpty() && insightJson == null) return """{"error":"недостаточно данных за период"}"""
        val arr = JSONArray()
        for (m in metrics) {
            arr.put(
                JSONObject()
                    .put("label", m.label)
                    .put("current", m.current)
                    .putOpt("previous", m.previous)
                    .putOpt("change_pct", m.changePct)
                    .put("sentiment", m.sentiment),
            )
        }
        return JSONObject()
            .put("period_days", periodDays)
            .put("metrics", arr)
            .putOpt("insight", insightJson)
            .toString()
    }

    private fun buildInsightJson(insight: InsightData?): JSONObject? {
        if (insight == null) return null
        val hasContent = insight.title.isNotBlank() || insight.summary.isNotBlank() || insight.insights.isNotEmpty()
        if (!hasContent) return null
        return JSONObject()
            .putOpt("title", insight.title.takeIf { it.isNotBlank() })
            .putOpt("summary", insight.summary.takeIf { it.isNotBlank() })
            .putOpt("tone", insight.tone.takeIf { it.isNotBlank() })
            .putOpt("findings", insight.insights.takeIf { it.isNotEmpty() }?.let(::JSONArray))
    }

    // Strict YYYY-MM-DD -> that local day at 12:00 (backdated entries need no exact time;
    // noon keeps the record inside the intended calendar day in any timezone math).
    private fun parseDayToNoon(s: String): Long? {
        if (!s.matches(Regex("""\d{4}-\d{2}-\d{2}"""))) return null
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
        val day = runCatching { fmt.parse(s)!!.time }.getOrNull() ?: return null
        return day + 12L * 3_600_000L
    }

    // --- control tools ---

    // П7 origin-based defense: a dangerous agent-initiated action never fires
    // directly. It shows a confirmation overlay and dispatches ONLY from the
    // user's "confirm" tap (via confirmScope, off the UI thread). Fail-closed:
    // if the overlay cannot be shown (SYSTEM_ALERT_WINDOW not granted), the
    // action is refused, never executed silently.
    private fun confirmDangerous(action: ActionDef, summary: String): String {
        val lang = currentVoiceLanguage()
        val localizedSummary = dangerousActionKey(action)
            ?.let { VoiceOverlayText.dangerousActionSummary(lang, it) }
            ?: summary.takeIf { isReadableForLanguage(it, lang) }
            ?: VoiceOverlayText.confirmTitle(lang)
        val shown = confirmGate(
            context,
            VoiceOverlayText.confirmTitle(lang),
            localizedSummary,
            // Re-read live vehicle data at confirm time (mirrors AutomationEngine ~line 573):
            // the overlay can sit open while the car accelerates, so the >30 km/h unlock
            // gate must see current speed, not the stale snapshot captured at tool-call time.
            { confirmScope.launch { actionDispatcher.dispatch(action, TrackingService.lastData.value) } },
            { },
        )
        return if (shown) {
            JSONObject().put("ok", true).put("status", VoiceOverlayText.actionConfirmedStatus(lang)).toString()
        } else {
            JSONObject().put("ok", false)
                .put("error", VoiceOverlayText.actionDeniedError(lang))
                .toString()
        }
    }

    private suspend fun vehicleControl(args: JSONObject): String {
        val device = args.optString("device").trim()
        val legacyInput = args.optString("command").trim()
        if (device.isEmpty() && legacyInput.isEmpty()) return """{"error":"не указана команда"}"""
        val valueOrNull = if (args.has("value") && !args.isNull("value")) args.optInt("value") else null
        val (inputLabel, command) = resolveVehicleControl(args, device, legacyInput, valueOrNull)
            ?: return unknownCommandError(device.ifEmpty { legacyInput })
        val snapshot = gate.vehicleSnapshot()
        // Fail-closed, same invariant as VoiceController.execute: safetyBlockReason()
        // allows window-open when the whole snapshot is missing, so refuse here.
        if (snapshot == null && (ActionDispatcher.isWindowOpenCommand(command) || ActionDispatcher.isSunroofOpenCommand(command))) {
            return """{"error":"скорость неизвестна, окна и люк не открываю"}"""
        }
        val actionDef = ActionDef(command = command, displayName = command, kind = "param")
        if (ActionDispatcher.isDangerousAction(actionDef)) {
            val label = confirmActionLabel(inputLabel, command, currentVoiceLanguage())
            return confirmDangerous(actionDef.copy(displayName = label), label)
        }
        val result = actionDispatcher.dispatch(actionDef, data = snapshot)
        return dispatchJson(result)
    }

    private fun resolveVehicleControl(
        args: JSONObject,
        device: String,
        legacyInput: String,
        valueOrNull: Int?,
    ): Pair<String, String>? {
        if (device.isNotEmpty()) {
            val target = args.optString("target").trim().ifEmpty { null }
            val action = args.optString("action").trim().ifEmpty { null }
            val resolved = AgentCommandCatalog.resolveStructured(device, target, action, valueOrNull) ?: return null
            val label = listOfNotNull(device, target, action, valueOrNull?.toString()).joinToString("/")
            return label to resolved
        }
        // Backward compatibility for legacy flat catalog ids and raw Chinese strings.
        val resolved = AgentCommandCatalog.resolve(legacyInput, valueOrNull)
            ?: legacyInput.takeIf {
                CommandTranslator.resolve(it).isNotEmpty() ||
                    CommandTranslator.resolveSeat(it) != null ||
                    CommandTranslator.resolveRearSeatHeat(it) != null
            } ?: return null
        return legacyInput to resolved
    }

    private fun dangerousActionKey(action: ActionDef): String? = when (action.kind) {
        "param" -> dangerousParamKey(action.command)
        "sentry" -> if (action.payload == "0") "sentry_off" else null
        "call" -> "call"
        "toggle" -> DANGEROUS_TOGGLE_KEYS[action.payload]
        else -> null
    }

    private fun dangerousParamKey(command: String): String? = when {
        ActionDispatcher.isFrontTrunkOpenCommand(command) -> "front_trunk_open"
        ActionDispatcher.isRearTrunkOpenCommand(command) -> "rear_trunk_open"
        ActionDispatcher.isDoorUnlockCommand(command) -> "doors_unlock"
        else -> null
    }

    /** Human-readable, language-appropriate non-CJK label for the dangerous-action confirmation overlay. */
    private fun confirmActionLabel(input: String, command: String, lang: VoiceLanguage): String {
        dangerousParamKey(command)
            ?.let { VoiceOverlayText.dangerousActionSummary(lang, it) }
            ?.let { return it }
        if (lang == VoiceLanguage.RU) {
            catalogActionLabel(input, command)?.let { return it }
            VoiceCommandLabels.of(command).takeIf(::isReadableLabel)?.let { return it }
        }
        return input.takeIf { isReadableForLanguage(it, lang) } ?: VoiceOverlayText.confirmTitle(lang)
    }

    private fun catalogActionLabel(input: String, command: String): String? =
        AgentCommandCatalog.ALL
            .firstOrNull { it.id == input || (it.value == null && it.chinese(null) == command) }
            ?.ru?.takeIf(::isReadableLabel)

    private fun isReadableLabel(text: String): Boolean = text.isNotBlank() && !containsCjk(text)

    private fun isReadableForLanguage(text: String, lang: VoiceLanguage): Boolean =
        isReadableLabel(text) && (lang in CYRILLIC_VOICE_LANGUAGES || !containsCyrillic(text))

    private fun unknownCommandError(input: String): String {
        val sample = AgentCommandCatalog.ALL.take(10).joinToString(", ") { it.id }
        return JSONObject().put("error", "неизвестная команда '$input'. Доступные команды: $sample…").toString()
    }

    private suspend fun mediaVolume(args: JSONObject): String {
        val op = args.optString("op").trim()
        if (op.isEmpty()) return """{"error":"не указана операция"}"""
        val result = actionDispatcher.dispatch(
            ActionDef(command = "media_volume", displayName = "media_volume",
                kind = "media_volume", payload = op),
            data = gate.vehicleSnapshot(),
        )
        return dispatchJson(result)
    }

    private suspend fun mediaControl(args: JSONObject): String =
        when (val action = args.optString("action").trim().lowercase(Locale.ROOT)) {
            "play", "pause", "next", "previous" -> {
                val result = actionDispatcher.dispatch(
                    ActionDef(command = "media_key", displayName = "media_key", kind = "media_key", payload = action),
                    data = gate.vehicleSnapshot(),
                )
                dispatchJson(result)
            }
            "now_playing" -> nowPlayingJson()
            "" -> """{"error":"не указано действие media_control"}"""
            else -> JSONObject().put("error", "неизвестное действие media_control: $action").toString()
        }

    private fun nowPlayingJson(): String {
        val info = runCatchingCancellable { nowPlayingProvider() }.getOrNull()
            ?: return JSONObject().put("playing", false).toString()
        return JSONObject()
            .put("playing", info.playing)
            .putOpt("title", info.title?.takeIf { it.isNotBlank() })
            .putOpt("artist", info.artist?.takeIf { it.isNotBlank() })
            .putOpt("package", info.packageName?.takeIf { it.isNotBlank() })
            .toString()
    }

    private suspend fun runAutomation(args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return """{"error":"не указано имя"}"""
        val rule = ruleDao.getEnabled()
            .firstOrNull { it.name.trim().equals(name, ignoreCase = true) }
            ?: return """{"error":"автоматизация не найдена"}"""
        return when (val fired = automationEngine.fireVoiceRule(rule.id, gate.vehicleSnapshot())) {
            VoiceFireResult.Fired -> OK
            VoiceFireResult.Confirming -> JSONObject()
                .put("ok", true)
                .put("status", VoiceOverlayText.actionConfirmedStatus(currentVoiceLanguage()))
                .toString()
            VoiceFireResult.ParkRequired -> """{"error":"выполняется только на паркинге"}"""
            VoiceFireResult.SpeedUnknown -> """{"error":"скорость неизвестна"}"""
            is VoiceFireResult.ConstraintNotMet -> JSONObject().put("error", fired.reason).toString()
            VoiceFireResult.NotFound -> """{"error":"автоматизация не найдена"}"""
        }
    }

    private suspend fun listAutomations(): String {
        val rules = runCatchingCancellable { ruleDao.getAllList() }
            .getOrElse { return """{"error":"не удалось прочитать автоматизации"}""" }
        val lastLogsByRule: Map<Long, RuleLogEntity> = ruleLogDao?.let { dao ->
            runCatchingCancellable { dao.getLastPerRule().first() }
                .getOrNull()
                ?.associateBy { it.ruleId }
        }.orEmpty()
        val arr = JSONArray()
        rules.forEach { rule ->
            arr.put(JSONObject().apply {
                put("name", rule.name)
                put("enabled", rule.enabled)
                put("triggers", TriggerDef.listFromJson(rule.triggers).joinToString(", ") { triggerLabel(it) })
                val constraints = TriggerDef.listFromJson(rule.constraints)
                if (constraints.isNotEmpty()) {
                    put("constraints", constraints.joinToString(", ") { constraintLabel(it) })
                    put("constraint_logic", rule.constraintLogic)
                }
                put("actions", ActionDef.listFromJson(rule.actions).joinToString(", ") { actionLabel(it) })
                lastLogsByRule[rule.id]?.let { log ->
                    put(
                        "last_run",
                        JSONObject()
                            .put("at", log.triggeredAt)
                            .put("outcome", if (log.success) "ok" else "error")
                            .put("reason", BtMacRedaction.redactAll(log.actionsResult)),
                    )
                }
            })
        }
        return JSONObject().put("automations", arr).toString()
    }

    // --- places ---

    private suspend fun listPlaces(): String {
        val places = runCatchingCancellable { placeRepository.getAllSnapshot() }
            .getOrElse { return """{"error":"не удалось прочитать места"}""" }
        val arr = JSONArray()
        places.forEach { p ->
            arr.put(JSONObject()
                .put("name", p.name)
                .put("lat", p.lat)
                .put("lon", p.lon)
                .put("radius_m", p.radiusM))
        }
        return JSONObject().put("places", arr).toString()
    }

    private suspend fun createPlace(args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return """{"error":"не указано имя"}"""
        if (name.length > 40) return """{"error":"имя длиннее 40 символов"}"""
        val existing = runCatchingCancellable { placeRepository.getAllSnapshot() }
            .getOrElse { return """{"error":"не удалось создать место"}""" }
        if (existing.any { it.name.trim().equals(name, ignoreCase = true) }) {
            return JSONObject().put("error", "место с именем «$name» уже существует").toString()
        }
        if (existing.size >= MAX_PLACES) return """{"error":"достигнут предел в 50 мест"}"""
        val hasLat = args.has("lat") && !args.isNull("lat")
        val hasLon = args.has("lon") && !args.isNull("lon")
        val coords: Pair<Double, Double> = when {
            hasLat && hasLon -> {
                val la = args.optDouble("lat", Double.NaN)
                val lo = args.optDouble("lon", Double.NaN)
                if (!la.isFinite() || la !in -90.0..90.0 || !lo.isFinite() || lo !in -180.0..180.0) {
                    return """{"error":"некорректные координаты"}"""
                }
                la to lo
            }
            hasLat != hasLon -> return """{"error":"нужны обе координаты lat и lon"}"""
            else -> locationProvider()
                ?: return """{"error":"нет GPS-позиции; назови координаты или создай место на экране Автоматизации"}"""
        }
        // Same radius bounds as PlaceEditDialog (20..500 m).
        val radius = args.optInt("radius_m", 100).coerceIn(20, 500)
        runCatchingCancellable {
            placeRepository.insert(PlaceEntity(name = name, lat = coords.first, lon = coords.second, radiusM = radius))
        }.getOrElse { return """{"error":"не удалось создать место"}""" }
        return JSONObject().put("ok", true).put("name", name).put("radius_m", radius).toString()
    }

    // --- driver memory ---

    private fun rememberFact(args: JSONObject): String {
        val rawSlot = args.optString("slot").trim().takeIf { it.isNotEmpty() }
        val slot = if (rawSlot != null) {
            DriverMemory.Slot.fromKey(rawSlot)
                ?: return JSONObject().put("error", "неизвестный слот: $rawSlot").toString()
        } else null
        val replaceId = args.optString("replace_id").trim().takeIf { it.isNotEmpty() }
        return when (val result = driverMemory.remember(args.optString("fact"), slot = slot, replaceId = replaceId)) {
            is RememberResult.Stored -> JSONObject().put("ok", true)
                .put("fact", result.fact)
                .apply {
                    slot?.let { put("slot", it.key) }
                    result.evicted?.let { put("evicted", it) }
                }
                .toString()
            RememberResult.Duplicate -> """{"ok":true,"duplicate":true}"""
            is RememberResult.Rejected -> JSONObject().put("error", result.reason).toString()
        }
    }

    private fun forgetFact(args: JSONObject): String {
        if (requireBoolArg(args, "all") == true) {
            val count = driverMemory.forgetAll()
            dayMemory?.forgetAll()
            onForgetAllHistory?.invoke()
            return JSONObject().put("ok", true).put("forgotten_all", count).toString()
        }
        val id = args.optString("id").trim()
        if (id.isNotEmpty()) {
            val removed = driverMemory.forgetById(id)
            return JSONObject().put("ok", true).put("id", id).put("removed", removed).toString()
        }
        val rawSlot = args.optString("slot").trim()
        if (rawSlot.isNotEmpty()) {
            val slot = DriverMemory.Slot.fromKey(rawSlot)
                ?: return JSONObject().put("error", "неизвестный слот: $rawSlot").toString()
            return JSONObject().put("ok", true).put("slot", slot.key).put("cleared", driverMemory.clearSlot(slot)).toString()
        }
        val query = args.optString("fact").trim()
        if (query.isEmpty()) return """{"error":"не указано, что забыть"}"""
        return JSONObject().put("ok", true)
            .put("forgotten", JSONArray(driverMemory.forget(query))).toString()
    }

    // --- navigation ---

    // app rides the navigate payload only when the driver named Maps explicitly: without it
    // the dispatcher's default (Navigator) path stays byte-identical. #200.
    private fun JSONObject.putApp(app: String): JSONObject = if (app.isEmpty()) this else put("app", app)

    private fun navApp(args: JSONObject): String =
        if (args.optString("app").trim().equals("maps", ignoreCase = true)) "maps" else ""

    /** Per-command options of a route: «поехали» vs «построй маршрут», and which map app. */
    private data class NavOptions(val go: Boolean = false, val app: String = "")

    private suspend fun navigateTo(args: JSONObject): String {
        val destination = args.optString("destination").trim()
        // «поехали туда» vs «построй маршрут»: only the first one lets us press «Поехали».
        val opts = NavOptions(args.optBoolean("go", false), navApp(args))
        if (args.has("lat") && args.has("lon")) {
            val label = destination.ifEmpty { "точка" }
            return dispatchRoute(args.getDouble("lat"), args.getDouble("lon"), "destination", label, opts)
        }
        if (destination.isEmpty()) return """{"error":"не указано, куда ехать"}"""
        homeWorkTarget(destination)?.let { return navigateHomeWork(it, opts).json }
        val placesResult = runCatchingCancellable { placeRepository.getAllSnapshot() }
        val place = placesResult.getOrNull()?.firstOrNull { it.name.equals(destination, ignoreCase = true) }
        if (place != null) return dispatchRoute(place.lat, place.lon, "place", place.name, opts)
        // Free text: geocode (Open-Meteo, city-level) so the Navigator builds a real route from
        // the current position instead of just opening map search (field defect APK 336: «маршрут
        // до Орши» opened a search window). Street-level addresses do not geocode and fall back.
        val geo = runCatchingCancellable { weatherClient.geocode(destination, currentVoiceLanguage()) }
            .getOrNull()?.getOrNull()
        if (geo != null) return dispatchRoute(geo.lat, geo.lon, "destination", geo.name, opts)
        val result = dispatchNavigate("Навигация", JSONObject().put("query", destination).putApp(opts.app))
        if (!result.success) return JSONObject()
            .put("error", result.reason ?: "не получилось открыть навигатор").toString()
        routeDestination = null
        val json = JSONObject().put("ok", true).put("mode", "search")
            .put("note", "точку не удалось найти автоматически, открыт поиск на карте")
        result.navigatorNote?.takeIf { it.isNotBlank() }?.let { json.put("navigator_note", it) }
        return json.toString()
    }

    private suspend fun showOnMap(args: JSONObject): String =
        when (args.optString("mode").trim().lowercase(Locale.ROOT)) {
            "search" -> {
                val searchArgs = if (args.optString("query").isBlank() && args.optString("destination").isNotBlank()) {
                    JSONObject(args.toString()).put("query", args.optString("destination"))
                } else args
                searchOnMap(searchArgs)
            }
            "point" -> {
                val pointArgs = if (args.optString("destination").isBlank() && args.optString("query").isNotBlank()) {
                    JSONObject(args.toString()).put("destination", args.optString("query"))
                } else args
                showPointOnMap(pointArgs)
            }
            "" -> when {
                args.has("lat") && args.has("lon") -> showPointOnMap(args)
                args.optString("query").isNotBlank() -> searchOnMap(args)
                args.optString("destination").isNotBlank() -> showPointOnMap(args)
                else -> BAD_ARGS_ERROR
            }
            else -> BAD_ARGS_ERROR
        }

    private suspend fun searchOnMap(args: JSONObject): String {
        val query = args.optString("query").trim()
        if (query.isEmpty()) return """{"error":"не указано, что искать"}"""
        val result = dispatchNavigate("Поиск на карте", JSONObject().put("query", query).putApp(navApp(args)))
        if (!result.success) return JSONObject()
            .put("error", result.reason ?: "не получилось открыть навигатор").toString()
        val json = JSONObject().put("ok", true).put("mode", "search")
            .put("note", "открыта выдача в навигаторе, пользователь выберет точку сам")
        result.navigatorNote?.takeIf { it.isNotBlank() }?.let { json.put("navigator_note", it) }
        return json.toString()
    }

    private suspend fun showPointOnMap(args: JSONObject): String {
        val destination = args.optString("destination").trim()
        if (destination.isEmpty() && !(args.has("lat") && args.has("lon"))) return BAD_ARGS_ERROR
        // Explicit coordinates take priority; otherwise resolve from saved places or geocode.
        val coords: Triple<Double, Double, String>? = if (args.has("lat") && args.has("lon")) {
            Triple(args.getDouble("lat"), args.getDouble("lon"), destination.ifEmpty { "точка" })
        } else {
            val place = runCatchingCancellable { placeRepository.getAllSnapshot() }
                .getOrNull()?.firstOrNull { it.name.equals(destination, ignoreCase = true) }
            if (place != null) Triple(place.lat, place.lon, place.name)
            else runCatchingCancellable { weatherClient.geocode(destination, currentVoiceLanguage()) }
                .getOrNull()?.getOrNull()?.let { Triple(it.lat, it.lon, it.name) }
        }
        // No coordinates found (street-level address etc.): degrade to map search so the
        // user still sees the point in the Navigator's search results.
        if (coords == null) return searchOnMap(
            JSONObject().put("query", destination).putApp(navApp(args)))
        val result = dispatchNavigate("Точка на карте",
            JSONObject().put("show", true).put("lat", coords.first)
                .put("lon", coords.second).put("label", coords.third).putApp(navApp(args)))
        if (!result.success) return JSONObject()
            .put("error", result.reason ?: "не получилось открыть навигатор").toString()
        val json = JSONObject().put("ok", true).put("mode", "show").put("point", coords.third)
        result.navigatorNote?.takeIf { it.isNotBlank() }?.let { json.put("navigator_note", it) }
        return json.toString()
    }

    private data class HomeWork(val placeName: String, val shortcut: String)

    private fun homeWorkTarget(destination: String): HomeWork? =
        when (destination.lowercase(Locale.ROOT)) {
            in HOME_WORDS -> HomeWork("Дом", "home")
            in WORK_WORDS -> HomeWork("Работа", "work")
            else -> null
        }

    /**
     * «домой» / «на работу» routed. [error]: the navigate action's refusal, null when it reported
     * success; [viaPlace]: the BYDMate Place [placeName] carried the route, not the navigator's
     * own saved point; [json]: the agent's tool answer.
     */
    class HomeWorkRoute(
        val error: String?, val viaPlace: Boolean, val placeName: String, val json: String,
        /** The navigator refused its saved point and named no reason of its own. */
        val addressMissing: Boolean = false,
        /** Extra guidance from the navigator (e.g. Google Maps.me manual route or navigator fallback). */
        val navigatorNote: String? = null,
    )

    private fun currentVoiceLanguage(): VoiceLanguage = runCatching {
        VoiceLanguage.fromCode(
            context.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .getString(VoiceLanguage.PREF_KEY, null),
        )
    }.getOrDefault(VoiceLanguage.RU)

    /** The offline phrases «поехали домой» ([go]) and «маршрут домой» (built, not started), and the
     *  same for «на работу» ([shortcut] "home" / "work"): the agent's own route. */
    suspend fun routeHomeWork(shortcut: String, go: Boolean): HomeWorkRoute =
        routeHomeWork(shortcut, go, currentVoiceLanguage())

    suspend fun routeHomeWork(shortcut: String, go: Boolean, language: VoiceLanguage): HomeWorkRoute =
        navigateHomeWork(
            requireNotNull(homeWorkTarget(shortcut)) { "unknown shortcut $shortcut" },
            NavOptions(go = go),
            language,
        )

    // "домой"/"на работу": the BYDMate Place wins (exact coordinates, range assessment works),
    // then the Navigator's own saved Home/Work via its exported shortcut actions.
    private suspend fun navigateHomeWork(
        target: HomeWork,
        opts: NavOptions,
        language: VoiceLanguage = currentVoiceLanguage(),
    ): HomeWorkRoute {
        val preferredName = VoiceOverlayText.homeWorkPlaceName(language, target.shortcut)
        val allPlaces = runCatchingCancellable { placeRepository.getAllSnapshot() }.getOrNull().orEmpty()
        val place = preferredName?.let { name ->
            allPlaces.firstOrNull { it.name.equals(name, ignoreCase = true) }
        } ?: allPlaces.firstOrNull { it.name.equals(target.placeName, ignoreCase = true) }
        if (place != null) {
            val json = dispatchRoute(place.lat, place.lon, "place", place.name, opts)
            val parsed = JSONObject(json)
            val error = parsed.optString("error").takeIf(String::isNotEmpty)
            val navigatorNote = parsed.optString("navigator_note").takeIf(String::isNotEmpty)
            return HomeWorkRoute(error, viaPlace = true, target.placeName, json, navigatorNote = navigatorNote)
        }
        val result = dispatchNavigate("Навигация",
            JSONObject().put("shortcut", target.shortcut).put("go", opts.go).putApp(opts.app))
        if (!result.success) {
            val error = result.reason ?: ("адрес не найден: добавь Место \"${target.placeName}\" в BYDMate " +
                "или сохрани точку \"${target.placeName}\" в навигаторе")
            return HomeWorkRoute(error, viaPlace = false, target.placeName,
                JSONObject().put("error", error).toString(), addressMissing = result.reason == null)
        }
        // A new route to a point we do not know: the previous destination is no longer the route.
        routeDestination = null
        val note = result.navigatorNote?.takeIf { it.isNotBlank() }
        val json = JSONObject().put("ok", true)
            .put("mode", "route").put("target", target.placeName)
            .put("note", "если адрес \"${target.placeName}\" сохранён в навигаторе, " +
                "маршрут построится по нему; запас хода не оценивался, координаты неизвестны")
        note?.let { json.put("navigator_note", it) }
        return HomeWorkRoute(null, viaPlace = false, target.placeName, json.toString(), navigatorNote = note)
    }

    private suspend fun dispatchRoute(
        lat: Double, lon: Double, labelKey: String, label: String, opts: NavOptions = NavOptions(),
    ): String {
        val result = dispatchNavigate("Навигация",
            JSONObject().put("lat", lat).put("lon", lon).put("go", opts.go).putApp(opts.app))
        if (!result.success) return JSONObject()
            .put("error", result.reason ?: "не получилось открыть навигатор").toString()
        rememberRoute(lat, lon)
        val json = JSONObject().put("ok", true).put("mode", "route").put(labelKey, label)
        result.navigatorNote?.takeIf { it.isNotBlank() }?.let { json.put("navigator_note", it) }
        rangeAssessment(lat, lon)?.let { ra ->
            ra.keys().forEach { k -> json.put(k, ra.get(k)) }
        }
        return json.toString()
    }

    // Same distance-vs-range math as rangeToDestination, but advisory: returns null when
    // any input is missing so route dispatch is never blocked by a failed assessment.
    private suspend fun rangeAssessment(lat: Double, lon: Double): JSONObject? {
        val gps = locationProvider() ?: return null
        val d = gate.vehicleSnapshot() ?: return null
        val straightKm = PlaceGeometry.distanceMeters(gps.first, gps.second, lat, lon) / 1000.0
        val distanceKm = (straightKm * ROAD_FACTOR).roundToInt()
        if (isHybrid()) {
            val hybridRange = hybridDashboardRange(d) ?: return null
            val json = JSONObject().put("distance_km", distanceKm)
            hybridRange.evKm?.let { json.put("ev_range_km", it) }
            hybridRange.fuelKm?.let { json.put("fuel_range_km", it) }
            val total = hybridRange.totalKm ?: return json
            return appendRangeVerdict(json, total, distanceKm, hybrid = true)
        }
        val range = runCatchingCancellable {
            rangeCalculator.estimate(d.soc, d.totalElecConsumption, d.avgBatTemp, d.exteriorTemp)
        }.getOrNull()?.roundToInt() ?: return null
        return appendRangeVerdict(JSONObject().put("distance_km", distanceKm), range, distanceKm, hybrid = false)
    }

    private fun appendRangeVerdict(json: JSONObject, range: Int, distanceKm: Int, hybrid: Boolean): JSONObject {
        val reserve = range - distanceKm
        json.put("range_km", range)
            .put("enough", range >= distanceKm)
            .put("reserve_km", reserve)
            .put("note", "distance_km примерное (по прямой с коэффициентом 1.25), не называй его " +
                "точным остатком пути; точный километраж и время даёт get_route_info во время ведения")
        if (range < distanceKm || reserve < distanceKm * 0.2) {
            json.put("charge_note",
                if (hybrid) "общего запаса хода впритык или не хватит, предупреди водителя"
                else "заряда впритык или не хватит, предупреди и предложи найти зарядки по пути")
        }
        return json
    }

    // --- find_chargers ---

    /** Where the agent's own navigate_to last built a route, for find_chargers ahead. In memory
     *  only: [session] ties it to the trip it was built in, [startKm] = straight km to it then. */
    private data class RouteDestination(val lat: Double, val lon: Double, val session: Long?, val startKm: Double?)

    @Volatile private var routeDestination: RouteDestination? = null

    /** Test seam - the GPS fixes of the last minutes, for the direction of travel. */
    internal var recentTrackProvider: () -> List<TrackPoint> =
        { TrackingService.recentTrack.snapshot(SystemClock.elapsedRealtime()) }

    /** Test seam - the ignition-on stamp of the current trip, null while the car is idle. */
    internal var sessionProvider: () -> Long? = { TrackingService.sessionStartedAt.value }

    private fun rememberRoute(lat: Double, lon: Double) {
        val startKm = locationProvider()?.let { PlaceGeometry.distanceMeters(it.first, it.second, lat, lon) / 1000.0 }
        routeDestination = RouteDestination(lat, lon, sessionProvider(), startKm)
    }

    /** What the car is doing, for find_chargers: course over the last kilometre, speed, the
     *  destination of the route built in this trip while still heading to it, range. */
    private data class TripContext(
        val course: Double? = null,
        val speedKmh: Int? = null,
        val destination: LatLon? = null,
        val rangeKm: Double? = null,
    )

    private suspend fun tripContext(car: LatLon): TripContext {
        val track = runCatchingCancellable { recentTrackProvider() }.getOrDefault(emptyList())
        val course = TravelCourse.of(track)
        val d = gate.vehicleSnapshot()
        val rangeKm = d?.let {
            if (isHybrid()) hybridDashboardRange(it)?.totalKm?.toDouble()
            else runCatchingCancellable {
                rangeCalculator.estimate(it.soc, it.totalElecConsumption, it.avgBatTemp, it.exteriorTemp)
            }.getOrNull()
        }
        val session = sessionProvider()
        val destination = routeDestination
            ?.takeIf { session != null && it.session == session }
            ?.let { LatLon(it.lat, it.lon) to it.startKm }
            ?.takeIf { (point, startKm) -> ChargerSelection.stillApproaching(car, point, startKm, course) }
            ?.first
        return TripContext(course, d?.speed ?: track.lastOrNull()?.speedKmh?.roundToInt(), destination, rangeKm)
    }

    private suspend fun findChargers(args: JSONObject): String {
        val city = args.optString("city").trim()
        val origin = if (city.isNotEmpty()) {
            runCatchingCancellable { weatherClient.geocode(city, currentVoiceLanguage()) }.getOrNull()?.getOrNull()
                ?.let { LatLon(it.lat, it.lon) }
                ?: return """{"error":"не нашёл такую точку, уточни название"}"""
        } else locationProvider()?.let { LatLon(it.first, it.second) } ?: return """{"error":"нет GPS и не указан город"}"""
        val connector = ChargeConnector.parse(args.optString("connector"))
            ?: runCatchingCancellable { settingsRepository.getChargeConnector() }.getOrDefault(ChargeConnector.GBT)
        // The direction of travel belongs to the car, not to a city asked by name.
        val trip = if (city.isEmpty()) tripContext(origin) else TripContext()
        val (where, radiusKm) = chargerScope(args, city.isNotEmpty(), trip)
        val found = runCatchingCancellable {
            chargerSearchClient.find(origin.lat, origin.lon, radiusKm * 1000, connector)
        }.getOrNull()?.getOrNull()
            ?: return """{"error":"сервис поиска зарядок недоступен, попробуй позже"}"""
        val choice = ChargerSelection.choose(origin, found.stations, connector, where, trip.course, trip.destination)
        // Counts and modes only: no place, name or coordinate.
        Log.i(TAG, "find_chargers: source=${found.source.code} found=${found.stations.size} picks=${choice.picks.size} " +
            "where=${where.code} ahead=${choice.ahead} course=${trip.course != null} dest=${trip.destination != null} " +
            "radius=${radiusKm}km connector=${connector.key} missing=${choice.connectorMissing} range=${trip.rangeKm != null}")
        Trace.event(TraceArea.AGENT, "chargers", "source" to found.source.code, "found" to found.stations.size,
            "picks" to choice.picks.size, "where" to where.code, "ahead" to choice.ahead.name.lowercase(),
            "radius_km" to radiusKm, "connector" to connector.key, by = Trace.cause())
        return chargersJson(found, choice, connector, radiusKm, trip)
    }

    /** Direction and radius of the search: a city is searched around it; `ahead` looks 30-100 km
     *  out by speed when the course or the route's end is known; otherwise 30 km around. */
    private fun chargerScope(args: JSONObject, city: Boolean, trip: TripContext): Pair<ChargerWhere, Int> {
        val asked = ChargerWhere.entries.firstOrNull { it.code.equals(args.optString("where").trim(), ignoreCase = true) }
        val where = if (city) ChargerWhere.AROUND else asked ?: ChargerSelection.defaultWhere(trip.course, trip.speedKmh)
        val canLookAhead = where == ChargerWhere.AHEAD && (trip.course != null || trip.destination != null)
        val radiusKm = when {
            args.has("radius_km") -> args.optInt("radius_km", CHARGER_RADIUS_KM).coerceIn(1, MAX_CHARGER_RADIUS_KM)
            canLookAhead -> ChargerSelection.aheadRadiusKm(trip.speedKmh)
            else -> CHARGER_RADIUS_KM
        }
        return where to radiusKm
    }

    private fun chargersJson(
        found: ChargerSearchClient.Found,
        choice: ChargerChoice,
        connector: ChargeConnector,
        radiusKm: Int,
        trip: TripContext,
    ): String {
        val connectorKnown = found.source == ChargerSource.BETA
        // Gateway: a whole-station status for some networks only, so known when any pick has one,
        // and it is the station's as a whole, not the car's connector's.
        val stationScope = !connectorKnown && choice.picks.any { it.station.status != null }
        val where = if (choice.ahead == AheadOutcome.NO_COURSE || choice.ahead == AheadOutcome.NOT_ASKED) {
            ChargerWhere.AROUND
        } else ChargerWhere.AHEAD
        return JSONObject()
            .put("status_source", found.source.code)
            .put("connector", connector.label)
            .put("connector_known", connectorKnown)
            .put("status_known", connectorKnown || stationScope)
            .putOpt("status_scope", if (connectorKnown) "connector" else "station".takeIf { stationScope })
            .put("where", where.code)
            .putOpt("course", trip.course?.let(::compassOf))
            .put("radius_km", radiusKm)
            .put("chargers", JSONArray().apply { choice.picks.forEach { put(chargerJson(it, trip.rangeKm)) } })
            .put("note", chargersNote(choice, connector, radiusKm, stationScope))
            .toString()
    }

    private fun chargerJson(pick: ChargerPick, rangeKm: Double?): JSONObject {
        val s = pick.station
        val json = JSONObject()
            .put("name", s.name)
            .putOpt("address", s.address)
            .putOpt("operator", s.operator)
            .put("distance_km", round1(pick.distanceKm))
            .put("direction_from_car", compassOf(pick.bearingDeg))
            .putOpt("position", pick.position?.code)
            .putOpt("detour_km", pick.detourKm?.let { round1(it.coerceAtLeast(0.0)) })
            .put("lat", s.lat)
            .put("lon", s.lon)
            // With the car's connectors known, a null status means unknown: no station-wide fallback.
            .putOpt("status", (if (pick.summary != null) pick.summary.status else s.status)?.code)
        pick.summary?.let { c ->
            json.put("connectors_total", c.total)
                .put("connectors_free", c.free)
                .putOpt("connectors_unknown", c.unknown.takeIf { it > 0 })
                .putOpt("max_power_kw", c.maxPowerKw)
                .putOpt("price_per_kwh", c.minPricePerKwh)
                .putOpt("price_max_per_kwh", c.maxPricePerKwh?.takeIf { it != c.minPricePerKwh })
                .putOpt("currency", c.currency)
        }
        // The car's type is missing here (listed only because no station has it): say what it has.
        if (pick.summary == null && s.connectors != null) {
            json.put("connector_types", JSONArray(s.connectors.map { c ->
                ChargeConnector.entries.firstOrNull { it.matches(c.standard) }?.label ?: c.standard
            }.distinct()))
        }
        s.statusAtMs?.let { at ->
            val ageMin = ((nowMs() - at) / 60_000L).coerceAtLeast(0L)
            json.put("status_age_min", ageMin)
            if (ageMin > STALE_STATUS_MIN) json.put("status_stale", true)
        }
        // Road distance is longer than the straight line: the same fudge as range_to_destination.
        if (rangeKm != null && pick.distanceKm * ROAD_FACTOR > rangeKm) json.put("beyond_range", true)
        return json
    }

    private fun chargersNote(choice: ChargerChoice, connector: ChargeConnector, radiusKm: Int, stationScope: Boolean): String {
        if (choice.picks.isEmpty()) return "в радиусе $radiusKm км зарядок не найдено"
        val parts = mutableListOf<String>()
        when (choice.ahead) {
            AheadOutcome.NOTHING_AHEAD ->
                parts += "впереди по ходу движения станций не найдено, показаны ближайшие вокруг: скажи об этом"
            AheadOutcome.NO_COURSE ->
                parts += "показаны станции вокруг: направление движения неизвестно, машина стоит или проехала мало"
            AheadOutcome.DESTINATION ->
                parts += "станции по пути к точке маршрута, detour_km - лишний крюк по прямой"
            AheadOutcome.CORRIDOR, AheadOutcome.NOT_ASKED -> Unit
        }
        if (choice.connectorMissing) {
            parts += "станций с разъёмом ${connector.label} в радиусе нет, показаны станции с другими " +
                "разъёмами (connector_types): скажи об этом"
        }
        if (stationScope) parts += "занятость по станции целиком, про разъём машины неизвестно"
        if (choice.picks.any { (it.summary?.unknown ?: 0) > 0 }) {
            parts += "по части разъёмов (connectors_unknown) нет данных о занятости: так и скажи, не называй их занятыми"
        }
        parts += "distance_km по прямой, по дороге дальше: говори «по прямой»"
        parts += "когда водитель выберет станцию, вызови navigate_to с её lat и lon"
        return parts.joinToString("; ")
    }

    // --- where_am_i ---

    private suspend fun whereAmI(): String {
        val fix = gpsFixProvider()
            ?: return """{"error":"нет GPS-позиции машины, не могу определить, где мы"}"""
        val lat = fix.lat
        val lon = fix.lon
        val client = settlementSearchClient
            ?: return """{"error":"поиск населённых пунктов недоступен"}"""
        Log.i(TAG, "where_am_i: request, fix age=${fix.ageMs / 1000}s live=${fix.live}")
        val searchStartMs = nowMs()
        val answer = runCatchingCancellable {
            client.search(lat, lon, SETTLEMENT_RADIUS_M, TOWN_RADIUS_M, currentVoiceLanguage())
        }.getOrNull()?.getOrElse {
            Log.w(TAG, "where_am_i: search failed: ${it.message}")
            null
        } ?: return """{"error":"сервис карт недоступен, не могу определить, где мы"}"""
        val latencyMs = nowMs() - searchStartMs
        return when (answer) {
            is SettlementSearchClient.Surroundings.Nearby -> nearbyJson(fix, answer.settlements, latencyMs, client.lastEndpoint)
            is SettlementSearchClient.Surroundings.Address -> addressJson(fix, answer, latencyMs, client.lastEndpoint)
        }
    }

    /** where_am_i from Overpass: settlement centres around the car, nearest first. */
    private fun nearbyJson(
        fix: GpsFix,
        found: List<SettlementSearchClient.Settlement>,
        latencyMs: Long,
        endpoint: String?,
    ): String {
        val lat = fix.lat
        val lon = fix.lon
        fun km(s: SettlementSearchClient.Settlement) = PlaceGeometry.distanceMeters(lat, lon, s.lat, s.lon) / 1000.0
        // A lone farmstead is a poor answer to "где я" while any real settlement is around.
        val regular = found.filter { it.place != "isolated_dwelling" }
        val nearest = (regular.ifEmpty { found }).sortedBy { km(it) }.take(MAX_SETTLEMENTS)
        val town = found.filter { it.place == "city" || it.place == "town" }.minByOrNull { km(it) }
        // No place names in this log: user logs land in public GitHub issues and a name+distance
        // pair would localize the car. Counts, the rounded nearest distance, fix age/origin,
        // latency and the answering endpoint are enough to diagnose a "wrong answer" report.
        val nearestKm = nearest.firstOrNull()?.let { round1(km(it)) }?.toString() ?: "-"
        Log.i(TAG, "where_am_i: found=${found.size} nearest_km=$nearestKm town=${town != null} " +
            "fix_age=${fix.ageMs / 1000}s live=${fix.live} latency=${latencyMs}ms endpoint=${endpoint ?: "-"}")
        val json = JSONObject().put("fix_age_min", fix.ageMs / 60_000L)
        staleFixNote(fix)?.let { json.put("fix_note", it) }
        if (nearest.isEmpty()) {
            return json.put("settlements", JSONArray())
                .put("note", "рядом населённых пунктов в OpenStreetMap не найдено; не называй место наугад")
                .toString()
        }
        json.put("settlements", JSONArray().apply {
            nearest.forEach { put(settlementJson(lat, lon, it)) }
        })
        if (town != null) json.put("nearest_town", settlementJson(lat, lon, town))
        return json.put("note", "distance_km - по прямой до центра населённого пункта, direction_from_car - " +
            "в какой стороне он от машины. Границ в данных нет: даже при малом расстоянии не говори, что машина " +
            "в нём, говори «примерно N км от X, X к северу от нас». Называй только эти места").toString()
    }

    /** where_am_i when only Nominatim answered: the address of the point itself, no centres, so
     *  no distance or direction. The same no-place-names rule for the log line as above. */
    private fun addressJson(
        fix: GpsFix,
        address: SettlementSearchClient.Surroundings.Address,
        latencyMs: Long,
        endpoint: String?,
    ): String {
        Log.i(TAG, "where_am_i: address settlement=${address.settlement != null} street=${address.road != null} " +
            "fix_age=${fix.ageMs / 1000}s live=${fix.live} latency=${latencyMs}ms endpoint=${endpoint ?: "-"}")
        val json = JSONObject().put("fix_age_min", fix.ageMs / 60_000L)
        staleFixNote(fix)?.let { json.put("fix_note", it) }
        address.settlement?.let { name ->
            json.put("settlements", JSONArray().put(JSONObject().put("name", name)
                .putOpt("type", address.place?.let { SETTLEMENT_TYPES[it] ?: it })))
        }
        JSONObject()
            .putOpt("street", address.road)
            .putOpt("district", address.district)
            .putOpt("region", address.region)
            .putOpt("country", address.country)
            .takeIf { it.length() > 0 }
            ?.let { json.put("address", it) }
        return json.put("note", "в этом ответе нет расстояний: это адрес точки машины по OpenStreetMap. " +
            "settlements - населённый пункт из адреса, машина в нём или рядом с ним; address - улица, район, " +
            "область, страна. Говори «мы в X или рядом, улица Y». Называй только эти места").toString()
    }

    /** Null for a fresh fix. A stale fix always gets a hedge, live or seed: the 8 m GPS filter
     *  explains why a live fix stops updating while genuinely parked, but the car's current
     *  speed proves nothing about whether it moved after the signal was lost - so the hedge
     *  cannot be made conditional on it. A start-time seed may predate the drive. */
    private fun staleFixNote(fix: GpsFix): String? {
        if (fix.ageMs <= FRESH_FIX_MS) return null
        val min = fix.ageMs / 60_000L
        return if (fix.live) {
            "GPS-позиция не обновлялась $min мин: машина могла стоять, либо сигнал пропал - " +
                "всегда говори «по последним данным»"
        } else {
            "свежего GPS-сигнала после запуска не было, позиция сохранена $min мин назад - говори " +
                "«по последним данным»"
        }
    }

    private fun settlementJson(lat: Double, lon: Double, s: SettlementSearchClient.Settlement): JSONObject =
        JSONObject()
            .put("name", s.name)
            .put("type", SETTLEMENT_TYPES[s.place] ?: s.place)
            .put("distance_km", round1(PlaceGeometry.distanceMeters(lat, lon, s.lat, s.lon) / 1000.0))
            .put("direction_from_car", compassRu(lat, lon, s.lat, s.lon))

    /** Eight-point compass direction from the car to the point, in Russian. */
    private fun compassRu(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): String {
        val phi1 = Math.toRadians(fromLat)
        val phi2 = Math.toRadians(toLat)
        val dLon = Math.toRadians(toLon - fromLon)
        val y = Math.sin(dLon) * Math.cos(phi2)
        val x = Math.cos(phi1) * Math.sin(phi2) - Math.sin(phi1) * Math.cos(phi2) * Math.cos(dLon)
        val bearing = (Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0
        return compassOf(bearing)
    }

    /** Eight-point compass name of a bearing in degrees from north, in Russian. */
    private fun compassOf(bearing: Double): String = COMPASS_RU[((bearing + 22.5) / 45.0).toInt() % 8]

    // Same saved-place-then-geocode lookup as navigateTo, plus a straight-line distance
    // (with a road-factor fudge) against the current range estimate.
    private suspend fun rangeToDestination(args: JSONObject): String {
        val destination = args.optString("destination").trim()
        if (destination.isEmpty()) return BAD_ARGS_ERROR
        val gps = locationProvider()
            ?: return """{"error":"нет GPS-позиции машины"}"""
        val place = runCatchingCancellable { placeRepository.getAllSnapshot() }
            .getOrNull()?.firstOrNull { it.name.equals(destination, ignoreCase = true) }
        val target = if (place != null) Triple(place.lat, place.lon, place.name)
            else runCatchingCancellable { weatherClient.geocode(destination, currentVoiceLanguage()) }
                .getOrNull()?.getOrNull()?.let { Triple(it.lat, it.lon, it.name) }
                ?: return """{"error":"не нашёл такую точку, уточни название"}"""
        val straightKm = PlaceGeometry.distanceMeters(
            gps.first, gps.second, target.first, target.second) / 1000.0
        val distanceKm = (straightKm * ROAD_FACTOR).roundToInt()
        val d = gate.vehicleSnapshot()
            ?: return """{"error":"нет данных с машины (нет связи или машина спит)"}"""
        if (isHybrid()) {
            val hybridRange = hybridDashboardRange(d)
                ?: return """{"error":"нет данных о запасе хода с приборной панели"}"""
            val json = JSONObject()
                .put("destination", target.third)
                .put("distance_km", distanceKm)
            hybridRange.evKm?.let { json.put("ev_range_km", it) }
            hybridRange.fuelKm?.let { json.put("fuel_range_km", it) }
            val total = hybridRange.totalKm
            if (total != null) {
                json.put("range_km", total)
                    .put("enough", total >= distanceKm)
                    .put("reserve_km", total - distanceKm)
                    .put("note", "расстояние по прямой с дорожным коэффициентом 1.25, оценка примерная")
            } else {
                json.put("note", "данные о запасе хода неполные, общий запас оценить нельзя")
            }
            return json.toString()
        }
        val range = runCatchingCancellable {
            rangeCalculator.estimate(d.soc, d.totalElecConsumption, d.avgBatTemp, d.exteriorTemp)
        }.getOrNull()?.roundToInt()
            ?: return """{"error":"не хватает данных для оценки запаса хода (нужен пробег с учётом расхода)"}"""
        return JSONObject()
            .put("destination", target.third)
            .put("distance_km", distanceKm)
            .put("range_km", range)
            .put("enough", range >= distanceKm)
            .put("reserve_km", range - distanceKm)
            .put("note", "расстояние по прямой с дорожным коэффициентом 1.25, оценка примерная")
            .toString()
    }

    private suspend fun routeInfo(): String {
        val snap = NaviRouteHolder.latest
        // Screen is windows-aware: findNavigatorRoot() sees the Navigator minimized or
        // projected to the cluster. The hub keeps the last 90 s of guidance from the
        // a11y feed / notification channel for moments when no window read succeeds.
        val screen = runCatching { naviScreenProvider() }.getOrNull()
        val hub = com.bydmate.app.navdata.NavGuidanceHub.snapshot(nowMs())
        if (snap == null && screen == null && !hub.active)
            return """{"error":"Яндекс Навигатор не ведёт маршрут, или данных нет: нет уведомления, окно Яндекс Навигатора не найдено и свежих данных ведения нет"}"""
        return JSONObject().apply {
            snap?.maneuver?.let { put("maneuver", it) }
            if (snap?.maneuver == null) snap?.maneuverIcon?.let { put("maneuver_icon", it) }
            (snap?.maneuverDistance ?: screen?.maneuverDistance)?.let { put("maneuver_distance", it) }
            (snap?.street ?: screen?.street)?.let { put("street", it) }
            if (snap != null && snap.bigTexts.isNotEmpty()) put("route_lines", JSONArray(snap.bigTexts))
            snap?.title?.let { put("raw_title", it) }
            snap?.text?.let { put("raw_text", it) }
            snap?.subText?.let { put("raw_sub_text", it) }
            screen?.remainingDistance?.let { put("remaining_distance", it) }
            screen?.remainingTime?.let { put("remaining_time", it) }
            screen?.arrivalTime?.let { put("arrival_time", it) }
            screen?.speedLimit?.let { put("speed_limit", it) }
            screen?.exitNumber?.let { put("exit_number", it) }
            // Unified hub fallback: numerics captured by the HUD a11y feed or the
            // notification channel fill gaps left by both direct sources.
            if (hub.active) {
                if (!has("maneuver")) {
                    com.bydmate.app.navdata.NavManeuverCodes.gaodePhrase(hub.maneuverGaode)
                        ?.let { put("maneuver", it) }
                }
                if (!has("maneuver_distance") && hub.distanceMeters > 0)
                    put("maneuver_distance", formatMeters(hub.distanceMeters))
                if (!has("street") && hub.road.isNotEmpty()) put("street", hub.road)
                if (!has("speed_limit") && hub.speedLimit > 0)
                    put("speed_limit", hub.speedLimit.toString())
                if (!has("remaining_distance") && hub.totalDistMeters > 0)
                    put("remaining_distance", formatMeters(hub.totalDistMeters))
                if (!has("remaining_time") && hub.etaSeconds > 0)
                    put("remaining_time", formatEtaSeconds(hub.etaSeconds))
                put("hub_age_sec", (nowMs() - hub.lastUpdateMs) / 1000L)
            }
            // Capture SOC, range, and detailed estimate for energy projection.
            // A DM-i hybrid reports dashboard EV + fuel ranges directly; SOC x capacity would
            // fabricate an EV-only soc_at_arrival_percent.
            val routeEst: RangeEstimate? = gate.vehicleSnapshot()?.let { d ->
                putRouteRange(this, d)
            }
            // Remaining route length: hub numeric first, else the Navigator screen string.
            val remainingRouteKm: Double? =
                if (hub.active && hub.totalDistMeters > 0) hub.totalDistMeters / 1000.0
                else parseDistanceKm(screen?.remainingDistance)
            // Guard capacityKwh > 0 so the division for soc_at_arrival never produces NaN.
            if (routeEst != null && routeEst.capacityKwh > 0 && routeEst.avgKwhPer100 > 0
                && remainingRouteKm != null && remainingRouteKm > 0) {
                val needed = remainingRouteKm * routeEst.avgKwhPer100 / 100.0
                val socAtArrival = (routeEst.remainingKwh - needed) / routeEst.capacityKwh * 100.0
                put("energy_estimate", org.json.JSONObject().apply {
                    put("remaining_km", (remainingRouteKm * 10).roundToInt() / 10.0)
                    put("avg_consumption_kwh_100km", (routeEst.avgKwhPer100 * 10).roundToInt() / 10.0)
                    put("energy_needed_kwh", (needed * 10).roundToInt() / 10.0)
                    put("battery_now_kwh", (routeEst.remainingKwh * 10).roundToInt() / 10.0)
                    put("soc_at_arrival_percent", socAtArrival.roundToInt().coerceIn(0, 100))
                    put("enough", routeEst.remainingKwh >= needed)
                    if (socAtArrival < 10.0) put("warning",
                        "на финише останется меньше 10 процентов батареи, предупреди водителя")
                    put("note", "расход средний по данным приложения, оценка примерная")
                })
            }
            // Screen values are live; notification age matters only when it is the source.
            put("age_min", if (snap != null) ((nowMs() - snap.postedAtMs) / 60_000L) else 0L)
            put("note", "данные из уведомления Яндекс Навигатора, его окна (включая приборку и " +
                "свёрнутый режим) и накопленных данных ведения (hub_age_sec = их возраст)")
        }.toString()
    }

    private suspend fun putRouteRange(json: JSONObject, d: DiParsData): RangeEstimate? {
        json.put("soc", d.soc)
        if (isHybrid()) {
            hybridDashboardRange(d)?.let { hr ->
                hr.evKm?.let { json.put("ev_range_km", it) }
                hr.fuelKm?.let { json.put("fuel_range_km", it) }
                hr.totalKm?.let { json.put("range_km", it) }
            }
            return null
        }
        val est = runCatchingCancellable {
            rangeCalculator.estimateDetailed(d.soc, d.totalElecConsumption, d.avgBatTemp, d.exteriorTemp)
        }.getOrNull()
        est?.let { json.put("range_km", it.rangeKm.roundToInt()) }
        return est
    }

    private fun formatMeters(meters: Int): String =
        if (meters >= 1000) String.format(java.util.Locale.US, "%.1f км", meters / 1000.0)
        else "$meters м"

    // Strict full-string match: "124 км", "1,5 км", "800 м", "1 234 км" (thousands
    // separators: space or NBSP). Signs, latin units or extra text -> null.
    private fun parseDistanceKm(text: String?): Double? {
        if (text == null) return null
        val m = Regex("""^\s*(\d{1,3}(?:[  ]\d{3})+|\d+)(?:[.,](\d+))?\s*(км|м)\.?\s*$""")
            .find(text) ?: return null
        val intPart = m.groupValues[1].replace(" ", "").replace(" ", "")
        val frac = m.groupValues[2]
        val v = (intPart + if (frac.isNotEmpty()) ".$frac" else "").toDoubleOrNull() ?: return null
        return if (m.groupValues[3] == "м") v / 1000.0 else v
    }

    private fun formatEtaSeconds(seconds: Int): String {
        val min = seconds / 60
        return if (min >= 60)
            String.format(java.util.Locale.US, "%d ч %02d мин", min / 60, min % 60)
        else "$min мин"
    }

    private suspend fun headunitControl(args: JSONObject): String =
        when (val action = args.optString("action").trim().lowercase(Locale.ROOT)) {
            "home", "go_home" -> dispatchPlain("go_home", "Домой")
            "back", "go_back" -> dispatchPlain("go_back", "Назад")
            "sentry" -> setSentry(args)
            "hotspot" -> setHotspot(args)
            "screen" -> setScreen(args)
            "cluster_projection" -> setClusterProjection(args)
            "set_theme" -> setTheme(args)
            "" -> """{"error":"не указано действие headunit_control"}"""
            else -> JSONObject().put("error", "неизвестное действие headunit_control: $action").toString()
        }

    private fun setTheme(args: JSONObject): String {
        val controller = themeController
            ?: return """{"error":"управление темой недоступно"}"""
        val raw = args.optString("theme").trim().lowercase(Locale.ROOT)
        val parsed = when (raw) {
            ThemeMode.AUTO.key -> ThemeMode.AUTO
            ThemeMode.DARK.key -> ThemeMode.DARK
            ThemeMode.LIGHT.key -> ThemeMode.LIGHT
            else -> return JSONObject()
                .put("error", "неизвестная тема: ${raw.ifEmpty { "не указана" }} (допустимо: auto, dark, light)")
                .toString()
        }
        controller.setMode(parsed)
        return JSONObject().put("ok", true).put("theme", parsed.key).toString()
    }

    /** A payload-free action kind (go_home, go_back) run once. */
    private suspend fun dispatchPlain(kind: String, displayName: String): String {
        val result = actionDispatcher.dispatch(
            ActionDef(command = "", displayName = displayName, kind = kind), data = null)
        return if (result.success) """{"ok":true}"""
        else JSONObject().put("error", result.reason ?: "не получилось").toString()
    }

    private suspend fun playMusic(args: JSONObject): String {
        val query = args.optString("query").trim()
        val mode = args.optString("mode").takeIf { it == "search" } ?: "play"
        val payload = if (query.isEmpty()) JSONObject().put("mode", "mybeat")
            else JSONObject().put("mode", mode).put("query", query)
        val result = actionDispatcher.dispatch(
            ActionDef(command = "", displayName = "Музыка", kind = "yandex_music",
                payload = payload.toString()), data = null)
        return if (result.success) JSONObject().put("ok", true)
            .put("playing", if (query.isEmpty()) "Моя волна" else query).toString()
        else JSONObject().put("error", result.reason ?: "не получилось включить музыку").toString()
    }

    private suspend fun youtubeTool(args: JSONObject): String {
        val query = args.optString("query").trim()
        if (query.isEmpty()) return BAD_ARGS_ERROR
        val mode = args.optString("mode").takeIf { it == "search" } ?: "play"
        val result = actionDispatcher.dispatch(
            ActionDef(command = "", displayName = "YouTube", kind = "youtube",
                payload = JSONObject().put("mode", mode).put("query", query).toString()), data = null)
        return if (result.success) JSONObject().put("ok", true).put(
            if (mode == "play") "playing" else "searching", query).toString()
        else JSONObject().put("error", result.reason ?: "не получилось открыть YouTube").toString()
    }

    /** Resolve a human app name to (label, packageName) via aliases + launcher labels. */
    private suspend fun resolveLauncherApp(name: String): Built<Pair<String, String>> {
        val apps = runCatchingCancellable { launcherAppsProvider() }.getOrNull()
            ?: return Built.Error("список приложений недоступен")
        val needle = name.lowercase()
        // Exact alias hit first so stock DiLink aliases stay crisp without hijacking other apps.
        val exactCandidates = if (needle == NAVIGATOR_ALIAS) chosenNavigatorPackages() else APP_ALIASES[needle]
        val exactAliasMatch = exactCandidates?.firstNotNullOfOrNull { pkg ->
            apps.firstOrNull { it.second == pkg }
        }
        if (exactAliasMatch != null) return Built.Value(exactAliasMatch)
        // Exact launcher label match before inflected prefix fallback («Музыка ВК» must not be
        // hijacked by an alias prefix).
        val exact = apps.filter { it.first.lowercase() == needle }
        if (exact.size == 1) return Built.Value(exact.single())
        if (exact.size > 1) {
            return Built.Error(
                "несколько совпадений: ${exact.take(5).joinToString(", ") { it.first }}. Уточни название",
            )
        }
        // Inflected prefix fallback applies strictly to Maps.me / Organic Maps aliases
        // («органик мэпса» -> «органик мэпс») so «музыка вк» / «карты гугл» / «камера 360»
        // never jump to Yandex Music, Yandex Maps, or the stock camera.
        val inflectedMatch = mapsmeInflectedCandidates(needle)?.firstNotNullOfOrNull { pkg ->
            apps.firstOrNull { it.second == pkg }
        }
        if (inflectedMatch != null) return Built.Value(inflectedMatch)
        val matches = apps.filter { it.first.lowercase().contains(needle) }
        return when {
            matches.isEmpty() -> Built.Error("приложение не найдено: $name")
            matches.size > 1 -> Built.Error(
                "несколько совпадений: ${matches.take(5).joinToString(", ") { it.first }}. Уточни название")
            else -> Built.Value(matches.single())
        }
    }

    /**
     * Inflected prefix fallback limited to Maps.me / Organic Maps spoken keys (the LLM often
     * inflects «органик мэпс» -> «органик мэпса», live 2026-12-25).
     */
    private fun mapsmeInflectedCandidates(needle: String): List<String>? {
        if (needle.length < ALIAS_PREFIX_MIN) return null
        val longestKey = MAPSME_INFLECTED_KEYS.filter { needle.startsWith(it) }.maxByOrNull { it.length }
            ?: return null
        return APP_ALIASES.getValue(longestKey)
    }

    /** Test seam — is a package on the car: the navigator chain probes its candidates with it. */
    internal var isPackageInstalled: (String) -> Boolean = { pkg ->
        runCatching { context.packageManager.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
    }

    /** "навигатор" = the app chosen in «Навигатор для маршрутов» (#334), also for the offline
     *  «открой навигатор» (#416); the chain extends the list with the installed known
     *  navigators in the UI order (Maps.me last, 2026-12), so the launch works on cars without
     *  any Yandex app; see [RouteNavigatorUris.launchPackages]. */
    internal fun chosenNavigatorPackages(): List<String> = RouteNavigatorUris.launchPackages(
        runCatching {
            context.getSharedPreferences(RouteNavigatorUris.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(RouteNavigatorUris.KEY_ROUTE_NAVIGATOR, null)
        }.getOrNull(),
        isPackageInstalled)

    private suspend fun launchAppTool(args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return """{"error":"не указано название приложения"}"""
        val (label, pkg) = when (val r = resolveLauncherApp(name)) {
            is Built.Error -> return JSONObject().put("error", r.message).toString()
            is Built.Value -> r.value
        }
        val result = actionDispatcher.dispatch(
            ActionDef(command = "", displayName = "Запуск $label", kind = "app_launch",
                payload = JSONObject().put("packageName", pkg).toString()), data = null)
        return if (result.success) JSONObject().put("ok", true).put("app", label).toString()
        else JSONObject().put("error", result.reason ?: "не получилось запустить $label").toString()
    }

    // --- cluster projection ---

    // Drive the projection through the SAME ActionDispatcher path as a "cluster_projection"
    // automation action. The dispatcher already applies the mode and polls it back, so the
    // verdict in DispatchResult is the honest one and the voice turn waits for exactly one
    // poll (5 s budget) instead of a second 15 s poll of its own.
    private suspend fun setClusterProjection(args: JSONObject): String {
        if (!args.has("on")) return """{"error":"не указано, включить или выключить проекцию"}"""
        val on = args.optBoolean("on")
        val want = if (on) ClusterMode.FULLSCREEN else ClusterMode.OFF
        // Treat an unreadable state as OFF: for on=true we then still actuate (worst case a
        // no-op inside the manager's mutex), never lie that the projection is already up.
        val before = runCatchingCancellable { clusterVoiceControl.projectionMode() }
            .getOrDefault(ClusterMode.OFF)
        val label = runCatchingCancellable { clusterVoiceControl.projectedAppLabel() }
            .getOrNull() ?: "Навигатор"
        if (before == want) return JSONObject().put("ok", true)
            .put("note", if (on) "$label уже на приборке" else "проекции уже нет на приборке")
            .toString()
        val result = actionDispatcher.dispatch(
            ActionDef(command = "cluster_projection", displayName = "Вывод на приборку",
                kind = "cluster_projection", payload = if (on) "1" else "0"), data = null)
        return when {
            result.success -> JSONObject().put("ok", true).put("app", label).toString()
            // The daemon restart is a "try again in a minute", not a failed command.
            on && result.daemonRestarting -> JSONObject().put("ok", false)
                .put("note", "служебный процесс перезапускается, попробуй ещё раз через минуту").toString()
            on -> JSONObject().put("error",
                "проекция не включилась. Попробуй повторить команду через несколько секунд").toString()
            else -> JSONObject().put("error", "не получилось убрать проекцию с приборки").toString()
        }
    }

    // Immediate sentry toggle: routes through the SAME ActionDispatcher path as a "sentry"
    // automation action (dispatchSentry -> helper.putGlobalSetting), so the write is honest —
    // DispatchResult carries the real success/failure, unlike a fire-and-forget projection.
    private suspend fun setSentry(args: JSONObject): String {
        val on = requireBoolArg(args, "on")
            ?: return """{"error":"не указано, включить или выключить охрану"}"""
        val action = ActionDef(command = "sentry",
            displayName = if (on) "Включить охрану" else "Выключить охрану",
            kind = "sentry", payload = if (on) "1" else "0")
        if (ActionDispatcher.isDangerousAction(action)) {
            return confirmDangerous(action, action.displayName)
        }
        val result = actionDispatcher.dispatch(action, data = null)
        return dispatchJson(result)
    }

    // Immediate Wi-Fi hotspot toggle: same ActionDispatcher path as a "hotspot" automation
    // action, so the reported result is the real one.
    private suspend fun setHotspot(args: JSONObject): String {
        val on = requireBoolArg(args, "on")
            ?: return """{"error":"не указано, включить или выключить точку доступа"}"""
        val action = ActionDef(command = "hotspot",
            displayName = if (on) "Включить точку доступа" else "Выключить точку доступа",
            kind = "hotspot", payload = if (on) "1" else "0")
        val result = actionDispatcher.dispatch(action, data = null)
        return dispatchJson(result)
    }

    // Immediate screen backlight off/on (#275): same ActionDispatcher path as a "screen"
    // automation action, so the reported result is the real one. No speed gate: the stock
    // screen-off works in motion too (chat #394), as in ActionDispatcher.dispatchScreen.
    private suspend fun setScreen(args: JSONObject): String {
        val on = requireBoolArg(args, "on")
            ?: return """{"error":"не указано, включить или выключить экран"}"""
        val action = ActionDef(command = "screen",
            displayName = if (on) "Включить экран" else "Выключить экран",
            kind = "screen", payload = if (on) "1" else "0")
        val result = actionDispatcher.dispatch(action, data = null)
        return dispatchJson(result)
    }

    // Accepts a JSON boolean or the strings "true"/"false" (some LLMs emit stringified
    // booleans); anything else (missing key, null, number) is treated as unspecified so a
    // malformed call can never silently disable a rule.
    private fun requireBoolArg(args: JSONObject, key: String): Boolean? {
        if (!args.has(key) || args.isNull(key)) return null
        return when (val raw = args.get(key)) {
            is Boolean -> raw
            is String -> when (raw.trim().lowercase()) {
                "true" -> true
                "false" -> false
                else -> null
            }
            else -> null
        }
    }

    // --- split_screen ---

    private suspend fun splitScreen(args: JSONObject): String {
        if (!splitPrefs.isFeatureEnabled()) {
            return """{"error":"разделение экрана выключено в настройках"}"""
        }
        val mgr = splitMgr
            ?: return """{"error":"разделение экрана недоступно"}"""
        return when (val action = args.optString("action").trim()) {
            "start" -> {
                val narrowName = args.optString("narrow_app").trim().takeIf { it.isNotEmpty() }
                val wideName = args.optString("wide_app").trim().takeIf { it.isNotEmpty() }
                when {
                    narrowName == null && wideName == null -> {
                        // No apps specified — restore the last saved pair.
                        val result = mgr.startLastPair()
                            ?: return """{"error":"нет сохранённой пары приложений для восстановления"}"""
                        splitStartResultJson(result)
                    }
                    narrowName != null && wideName != null -> {
                        val (_, narrowPkg) = when (val r = resolveLauncherApp(narrowName)) {
                            is Built.Error -> return JSONObject().put("error", r.message).toString()
                            is Built.Value -> r.value
                        }
                        val (_, widePkg) = when (val r = resolveLauncherApp(wideName)) {
                            is Built.Error -> return JSONObject().put("error", r.message).toString()
                            is Built.Value -> r.value
                        }
                        if (narrowPkg == widePkg) {
                            return """{"error":"оба приложения одинаковые, выбери разные"}"""
                        }
                        val side = parseSplitSide(args.optString("side"))
                        splitStartResultJson(mgr.start(SplitPair(narrowPkg, widePkg, side)))
                    }
                    else -> """{"error":"укажи оба приложения (narrow_app и wide_app) или ни одного"}"""
                }
            }
            "mirror" -> {
                if (mgr.state.value is SplitSessionState.Idle) {
                    return """{"error":"сплит не запущен"}"""
                }
                // mirror() is a silent no-op in half a dozen states (pane on the cluster,
                // move in progress): report the reason instead of an empty "готово".
                mgr.mirror()?.let { return JSONObject().put("error", it).toString() }
                OK
            }
            "swap" -> {
                if (mgr.state.value is SplitSessionState.Idle) {
                    return """{"error":"сплит не запущен"}"""
                }
                mgr.swapApps()
                OK
            }
            "change" -> {
                val active = mgr.state.value as? SplitSessionState.Active
                    ?: return """{"error":"сплит не запущен"}"""
                val sideStr = args.optString("side").trim()
                if (sideStr.isEmpty()) {
                    return """{"error":"не указана сторона (поле side: left или right)"}"""
                }
                val appName = args.optString("app").trim()
                if (appName.isEmpty()) {
                    return """{"error":"не указано приложение (поле app)"}"""
                }
                val (_, newPkg) = when (val r = resolveLauncherApp(appName)) {
                    is Built.Error -> return JSONObject().put("error", r.message).toString()
                    is Built.Value -> r.value
                }
                val sideEnum = parseSplitSide(sideStr)
                // Determine which Pane corresponds to the requested screen side.
                val pane = if (sideEnum == active.pair.narrowSide) Pane.NARROW else Pane.WIDE
                // Reject if the replacement would make both panes show the same app.
                val otherPkg = if (pane == Pane.NARROW) active.pair.widePkg else active.pair.narrowPkg
                if (newPkg == otherPkg) {
                    return """{"error":"оба приложения одинаковые, выбери разные"}"""
                }
                splitStartResultJson(mgr.changeApp(pane, newPkg))
            }
            "exit" -> {
                if (mgr.state.value is SplitSessionState.Idle) {
                    return """{"error":"сплит не запущен"}"""
                }
                mgr.exit()
                OK
            }
            else -> JSONObject().put("error", "неизвестное действие split_screen: $action").toString()
        }
    }

    /** Converts a side string ("left" / anything else → right) to [SplitSide]. */
    private fun parseSplitSide(s: String): SplitSide =
        if (s.trim().lowercase() == "left") SplitSide.LEFT else SplitSide.RIGHT

    /** Maps [SplitStartResult] to a terse tool-result JSON string. */
    private fun splitStartResultJson(result: SplitStartResult): String = when (result) {
        SplitStartResult.OK -> OK
        // #139: a reboot never enables freeform on firmwares that ignore the flag.
        SplitStartResult.FREEFORM_UNAVAILABLE ->
            if (splitMgr?.freeformUnsupported() == true) {
                """{"error":"разделение экрана недоступно на прошивке этой машины"}"""
            } else {
                """{"error":"разделение экрана будет доступно после перезагрузки машины"}"""
            }
        SplitStartResult.LAUNCH_FAILED ->
            """{"error":"не удалось запустить приложение"}"""
        SplitStartResult.DISABLED ->
            """{"error":"разделение экрана выключено в настройках"}"""
    }

    private suspend fun setAutomationEnabled(args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return """{"error":"не указано имя"}"""
        val enabled = requireBoolArg(args, "enabled") ?: return """{"error":"не указано значение enabled"}"""
        val matches = runCatchingCancellable { ruleDao.getAllList() }
            .getOrElse { return """{"error":"не удалось изменить автоматизацию"}""" }
            .filter { it.name.trim().equals(name, ignoreCase = true) }
        return when {
            matches.isEmpty() -> JSONObject().put("error", "автоматизация не найдена: $name").toString()
            matches.size > 1 ->
                JSONObject().put("error", "несколько автоматизаций с именем $name, переименуйте").toString()
            enabled && !RuleConstraints.canEnable(matches.first()) ->
                JSONObject().put("error", "правило не заполнено: откройте его в приложении и выберите недостающие поля")
                    .toString()
            else -> {
                runCatchingCancellable { ruleDao.setEnabled(matches.first().id, enabled) }
                    .getOrElse { return """{"error":"не удалось изменить автоматизацию"}""" }
                JSONObject().put("ok", true).put("name", name).put("enabled", enabled).toString()
            }
        }
    }

    // --- create_automation ---

    /** Lazy reference payload for create_automation so every regular turn avoids shipping
     *  the 49-param trigger catalog, enum code table, and command id list. */
    private fun automationBuilderGuide(): String {
        val triggers = JSONArray().apply {
            TRIGGER_PARAMS.forEach { p ->
                put(JSONObject().put("param", p.param).apply {
                    runCatching { context.getString(p.nameRes) }.getOrNull()
                        ?.takeIf { it.isNotBlank() }?.let { put("label", it) }
                    p.unitRes?.let { res ->
                        runCatching { context.getString(res) }.getOrNull()
                            ?.takeIf { it.isNotBlank() }?.let { put("unit", it) }
                    }
                })
            }
        }
        val actions = JSONObject()
            .put("kinds", JSONArray(AUTOMATION_ACTION_KINDS))
            .put("command_ids", JSONArray(AgentCommandCatalog.ALL.map { it.id }))
            .put("fields", "param: command_id(+value); delay: ms(0..86400000); media_volume: op; " +
                "notification: title+text; call: phone; navigate: lat+lon+go; url: url; yandex_music: mode; " +
                "youtube: query+mode; sentry/hotspot/screen/cluster_projection: on; app_launch/app_close: app; " +
                "media_key: key(play|pause); speak: text; agent_query: prompt; split_screen: narrow_app+wide_app+side; " +
                WAIT_CONDITION_GUIDE)
        return JSONObject()
            .put("trigger_kinds", JSONArray(AUTOMATION_TRIGGER_KINDS))
            .put("triggers", triggers)
            .put("operators", JSONArray(OPERATORS))
            .put("actions", actions)
            .put("enum_values", enumValueGuide())
            .put("notes", "time_range: value=\"HH:MM-HH:MM\", weekdays=[1..7]; time_of_day: dawn/day/dusk/night; " +
                "place_enter/place_exit: place_name; voice: phrase; button_press: button(1..4); " +
                TRIGGER_V3_GUIDE)
            .putConstraintGuide(pairedBtDevicesProvider())
            .toString()
    }

    private val draftParser = AutomationDraftParser { buildTrigger(it) }

    private suspend fun createAutomation(args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return """{"error":"не указано имя"}"""
        val triggerArg = args.optJSONObject("trigger")
            ?: return """{"error":"не указан триггер"}"""
        val actionsArg = args.optJSONArray("actions")
        if (actionsArg == null || actionsArg.length() == 0) return """{"error":"не указаны действия"}"""

        val existing = runCatchingCancellable { ruleDao.getAllList() }
            .getOrElse { return """{"error":"не удалось создать автоматизацию"}""" }
        if (existing.size >= MAX_AUTOMATIONS) return """{"error":"достигнут предел в 50 автоматизаций"}"""
        if (existing.any { it.name.trim().equals(name, ignoreCase = true) }) {
            return JSONObject().put("error", "автоматизация с именем «$name» уже существует").toString()
        }

        val trigger = when (val r = draftParser.trigger(triggerArg)) {
            is Built.Error -> return JSONObject().put("error", r.message).toString()
            is Built.Value -> r.value
        }
        val onlyIf = when (val r = draftParser.onlyIf(args)) {
            is Built.Error -> return JSONObject().put("error", r.message).toString()
            is Built.Value -> r.value
        }

        // Validate voice-phrase collisions across existing rules. editingId=0L because this is a
        // new rule with no persisted id yet.
        RuleDraftValidator.validateTriggers(
            listOf(trigger), editingId = 0L, existingRules = existing,
        )?.let { return JSONObject().put("error", triggerErrorText(it)).toString() }

        val actions = mutableListOf<ActionDef>()
        for (i in 0 until actionsArg.length()) {
            val obj = actionsArg.optJSONObject(i)
                ?: return """{"error":"некорректное описание действия"}"""
            when (val r = buildAction(obj)) {
                is Built.Error -> return JSONObject().put("error", r.message).toString()
                is Built.Value -> actions += r.value
            }
        }
        RuleDraftValidator.validateActions(actions)?.let { return actionErrorJson(it) }

        val cooldown = args.optInt("cooldown_seconds", 60).coerceAtLeast(1)
        val playSound = args.optBoolean("play_sound", false)
        val rule = RuleEntity(
            name = name,
            enabled = true,
            triggers = TriggerDef.listToJson(listOf(trigger)),
            actions = ActionDef.listToJson(actions),
            cooldownSeconds = cooldown,
            playSound = playSound,
            confirmBeforeExecute = actions.any { ActionDispatcher.isDangerousAction(it) },
            constraintLogic = onlyIf.logic,
            constraints = TriggerDef.listToJson(onlyIf.constraints),
        )
        runCatchingCancellable { RuleInserts.insertWithinLimit(ruleDao, rule, MAX_AUTOMATIONS) }
            .getOrElse { return """{"error":"не удалось создать автоматизацию"}""" }
            ?: return """{"error":"достигнут предел в 50 автоматизаций"}"""
        // One compact Russian line the model is told to read back: the driver hears exactly
        // what was created and catches a wrong threshold or action on the spot.
        return JSONObject()
            .put("ok", true)
            .put("name", name)
            .put("rule", ruleSummary(name, trigger, onlyIf, actions))
            .put("hint", "скажи «выключи автоматизацию $name» чтобы отключить")
            .toString()
    }

    /** Enum trigger params persist a numeric code; the agent may pass the code ("4") or the
     *  human label it saw in get_vehicle_state ("D"/"d"). Returns the code, or null when the
     *  raw value matches neither (caller rejects with [enumValuesHint]). */
    private fun resolveEnumCode(option: TriggerParamOption, raw: String): String? {
        val enums = option.enumValues ?: return raw
        enums.firstOrNull { it.first == raw }?.let { return it.first }
        return enums.firstOrNull {
            option.localizedEnumLabel(it.first, context).equals(raw, ignoreCase = true)
        }?.first
    }

    /** "label (code)" list of one enum param's valid values, for the rejection message. */
    private fun enumValuesHint(option: TriggerParamOption): String =
        option.enumValues.orEmpty().joinToString(", ") {
            "${option.localizedEnumLabel(it.first, context)} (${it.first})"
        }

    /** Compact "Param:label(code)/..." guide across every enum trigger param, injected into
     *  the create_automation value-field description so the LLM emits codes, not raw labels. */
    private fun enumValueGuide(): String =
        TRIGGER_PARAMS.filter { it.enumValues != null }.joinToString("; ") { p ->
            p.param + ":" + p.enumValues!!.joinToString("/") {
                "${p.localizedEnumLabel(it.first, context)}(${it.first})"
            }
        }

    private suspend fun buildTrigger(t: JSONObject): Built<TriggerDef> {
        val kind = t.optString("kind")
        return when (kind) {
            "param" -> {
                val paramArg = t.optString("param").trim()
                if (paramArg.equals(PowerStateRuleMigration.PARAM, ignoreCase = true)) return powerStateTrigger(t)
                val option = TRIGGER_PARAMS.firstOrNull { it.param.equals(paramArg, ignoreCase = true) }
                    ?: return Built.Error("неизвестный параметр триггера: $paramArg")
                val operator = t.optString("operator").trim()
                if (operator !in OPERATORS) return Built.Error("недопустимый оператор: $operator")
                val rawValue = t.optString("value").trim()
                if (rawValue.isEmpty()) return Built.Error("не указано значение триггера")
                // Enum params persist a numeric code ("4"=Drive), but the LLM naturally writes
                // the human label it saw in get_vehicle_state ("D"). The engine parses
                // value.toDoubleOrNull(), so a raw label silently makes the predicate false
                // forever (visible + enabled rule that never fires). Normalize label -> code;
                // reject an unknown enum value loudly instead of persisting a dead rule.
                // Numeric params pass through unchanged.
                val value = if (option.enumValues != null) {
                    resolveEnumCode(option, rawValue)
                        ?: return Built.Error(
                            "недопустимое значение «$rawValue» для «${option.param}»; допустимо: ${enumValuesHint(option)}")
                } else rawValue
                val displayValue = option.localizedEnumLabel(value, context)
                Built.Value(TriggerDef(
                    param = option.param,
                    chineseName = option.chineseName,
                    operator = operator,
                    value = value,
                    displayName = "${option.param} $operator $displayValue",
                ))
            }
            "place_enter", "place_exit" -> {
                val placeName = t.optString("place_name").trim()
                if (placeName.isEmpty()) return Built.Error("не указано имя места")
                val places = runCatchingCancellable { placeRepository.getAllSnapshot() }
                    .getOrElse { return Built.Error("не удалось создать автоматизацию") }
                val matches = places.filter { it.name.trim().equals(placeName, ignoreCase = true) }
                when {
                    matches.isEmpty() -> Built.Error("место не найдено: $placeName")
                    matches.size > 1 -> Built.Error("несколько мест с именем $placeName, переименуйте")
                    else -> {
                        val place = matches.first()
                        val verb = if (kind == "place_enter") "Въезд в" else "Выезд из"
                        Built.Value(TriggerDef(
                            param = "Place", chineseName = "位置", operator = "==", value = "enter",
                            displayName = "$verb «${place.name}»",
                            kind = kind, placeId = place.id, placeName = place.name,
                        ))
                    }
                }
            }
            "time_of_day" -> {
                val value = t.optString("value").trim().lowercase()
                if (value !in setOf("dawn", "day", "dusk", "night")) {
                    return Built.Error("недопустимое время суток: $value")
                }
                Built.Value(TriggerDef(
                    param = "TimeOfDay", chineseName = "时间段", operator = "==",
                    value = value.uppercase(), displayName = value, kind = "time_of_day",
                ))
            }
            "time_range" -> {
                val raw = t.optString("value").trim()
                val parts = raw.split("-")
                val from = parts.getOrNull(0)?.let { hhmmToMinute(it.trim()) }
                val to = parts.getOrNull(1)?.let { hhmmToMinute(it.trim()) }
                if (parts.size != 2 || from == null || to == null) {
                    return Built.Error("неверный формат времени, ожидается HH:MM-HH:MM")
                }
                val days = mutableSetOf<Int>()
                t.optJSONArray("weekdays")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val day = arr.optInt(i, -1)
                        if (day !in 1..7) return Built.Error("день недели должен быть числом 1-7 (1=понедельник, 7=воскресенье)")
                        days += day
                    }
                }
                val spec = ScheduleSpec(from, to, days)
                Built.Value(TriggerDef(
                    param = "Schedule", chineseName = "时间表", operator = "==",
                    value = spec.toJson(), displayName = raw, kind = "time_range",
                ))
            }
            "service_start" -> Built.Value(TriggerDef(
                param = "ServiceStart", chineseName = "服务启动", operator = "==", value = "true",
                displayName = "Запуск приложения", kind = "service_start",
            ))
            "network_available" -> Built.Value(TriggerDef(
                param = "NetworkAvailable", chineseName = "网络可用", operator = "==", value = "true",
                displayName = "Есть сеть", kind = "network_available",
            ))
            // Mirrors newVoiceTrigger in AutomationScreen.kt: phrase is stored as both value
            // and displayName; collision validation (builtin / taken) runs in createAutomation.
            "voice" -> {
                val phrase = t.optString("phrase").trim()
                if (phrase.isEmpty()) return Built.Error("не указана голосовая фраза (поле phrase)")
                Built.Value(TriggerDef(
                    param = "Voice", chineseName = "语音", operator = "==",
                    value = phrase, displayName = phrase, kind = "voice",
                ))
            }
            // Mirrors newButtonPressTrigger in AutomationViewModel.kt: value is button number
            // as string; displayName is "Кнопка N".
            "button_press" -> {
                val button = t.optInt("button", -1)
                if (button !in 1..4) return Built.Error("номер кнопки виджета должен быть от 1 до 4 (поле button)")
                Built.Value(TriggerDef(
                    param = "button", chineseName = "", operator = "==",
                    value = button.toString(), displayName = "Кнопка $button", kind = "button_press",
                ))
            }
            AutomationEngine.TRIGGER_KIND_BT_CONNECTED, AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED ->
                bluetoothTrigger(kind, t, pairedBtDevicesProvider())
            else -> Built.Error("недопустимый тип триггера: ${BtMacRedaction.redactAll(kind)}")
        }
    }

    /** The removed PowerState condition, converted the way a saved rule is: ON and DRIVE are the
     *  app start, anything else could fire only with the car off and is refused. */
    private fun powerStateTrigger(t: JSONObject): Built<TriggerDef> {
        val value = when (val raw = t.optString("value").trim().uppercase()) {
            "ON" -> "1"
            "DRIVE" -> "2"
            "OFF" -> "0"
            else -> raw
        }
        val legacy = TriggerDef(
            param = PowerStateRuleMigration.PARAM, chineseName = "", operator = t.optString("operator").trim(),
            value = value, displayName = "",
        )
        val converted = PowerStateRuleMigration.convert("AND", listOf(legacy), AGENT_POWER_LABELS, driveIsGear = false)
            ?: return Built.Error(
                "условия PowerState нет: на выключенной машине правило не сработает. " +
                    "При включении машины: kind=service_start; при движении: param=Gear, value=4")
        return Built.Value(converted.single())
    }

    private suspend fun buildAction(a: JSONObject): Built<ActionDef> {
        val kind = a.optString("kind")
        return when (kind) {
            "param" -> {
                val id = a.optString("command_id").trim()
                val cmd = AgentCommandCatalog.ALL.firstOrNull { it.id == id }
                    ?: return Built.Error("неизвестная команда: $id")
                val value = if (a.has("value") && !a.isNull("value")) a.optInt("value") else null
                val chinese = AgentCommandCatalog.resolve(id, value)
                    ?: return Built.Error("неверное значение для команды $id")
                Built.Value(ActionDef(command = chinese, displayName = cmd.ru, kind = "param"))
            }
            "delay" -> {
                val hasMs = a.has("ms") && !a.isNull("ms")
                val ms = if (hasMs) a.optLong("ms", -1) else -1
                if (!hasMs || ms !in 0..ActionDispatcher.MAX_DELAY_MS) {
                    return Built.Error("не указана длительность паузы (мс, 0..${ActionDispatcher.MAX_DELAY_MS})")
                }
                Built.Value(ActionDef(command = "delay", displayName = "Пауза $ms мс",
                    kind = "delay", payload = ms.toString()))
            }
            "media_volume" -> {
                val op = a.optString("op").trim()
                Built.Value(ActionDef(command = "media_volume", displayName = "Громкость $op",
                    kind = "media_volume", payload = op))
            }
            // Accept legacy kind names and normalize all three to the canonical "notification".
            "notification", "notification_sound", "notification_silent" -> {
                val title = a.optString("title").trim()
                val text = a.optString("text").trim()
                val payload = JSONObject().put("title", title).put("text", text).toString()
                Built.Value(ActionDef(command = "notification", displayName = title.ifBlank { "Уведомление" },
                    kind = "notification", payload = payload))
            }
            "call" -> {
                val phone = a.optString("phone").trim()
                // displayName has no phone number: list_automations serializes it straight back
                // to the LLM (the payload, which does carry the phone for the dispatcher, never is).
                Built.Value(ActionDef(command = "call", displayName = "Звонок", kind = "call",
                    payload = JSONObject().put("phone", phone).put("autoDial", true).toString()))
            }
            "navigate" -> {
                val hasLat = a.has("lat") && !a.isNull("lat")
                val hasLon = a.has("lon") && !a.isNull("lon")
                val lat = if (hasLat) a.optDouble("lat", Double.NaN) else Double.NaN
                val lon = if (hasLon) a.optDouble("lon", Double.NaN) else Double.NaN
                if (!hasLat || !hasLon || !lat.isFinite() || !lon.isFinite()) {
                    return Built.Error("не указаны координаты lat/lon")
                }
                Built.Value(ActionDef(command = "navigate", displayName = "Маршрут", kind = "navigate",
                    payload = JSONObject().put("lat", lat).put("lon", lon)
                        .put("go", a.optBoolean("go", false)).toString()))
            }
            "url" -> {
                val url = a.optString("url").trim()
                Built.Value(ActionDef(command = "url", displayName = url.ifBlank { "Ссылка" }, kind = "url",
                    payload = JSONObject().put("url", url).toString()))
            }
            "yandex_music" -> {
                val mode = a.optString("mode").trim()
                if (mode.isEmpty()) return Built.Error("не указан режим Я.Музыки")
                Built.Value(ActionDef(command = "yandex_music", displayName = "Я.Музыка",
                    kind = "yandex_music", payload = JSONObject().put("mode", mode).toString()))
            }
            "youtube" -> {
                val query = a.optString("query").trim()
                if (query.isEmpty()) return Built.Error("не указано, что включить на YouTube (поле query)")
                val mode = a.optString("mode").trim().takeIf { it == "search" } ?: "play"
                Built.Value(ActionDef(command = "", displayName = "YouTube: $query", kind = "youtube",
                    payload = JSONObject().put("mode", mode).put("query", query).toString()))
            }
            "go_home" -> Built.Value(
                ActionDef(command = "", displayName = "Домой", kind = "go_home"))
            "go_back" -> Built.Value(
                ActionDef(command = "", displayName = "Назад", kind = "go_back"))
            "sentry" -> {
                val on = requireBoolArg(a, "on") ?: return Built.Error("не указано состояние охранного режима")
                Built.Value(ActionDef(command = "sentry",
                    displayName = if (on) "Включить охрану" else "Выключить охрану",
                    kind = "sentry", payload = if (on) "1" else "0"))
            }
            "hotspot" -> {
                val on = requireBoolArg(a, "on") ?: return Built.Error("для hotspot укажи on: true или false")
                Built.Value(ActionDef(command = "hotspot",
                    displayName = if (on) "Включить точку доступа" else "Выключить точку доступа",
                    kind = "hotspot", payload = if (on) "1" else "0"))
            }
            "screen" -> {
                val on = requireBoolArg(a, "on") ?: return Built.Error("для screen укажи on: true или false")
                Built.Value(ActionDef(command = "screen",
                    displayName = if (on) "Включить экран" else "Выключить экран",
                    kind = "screen", payload = if (on) "1" else "0"))
            }
            "app_launch", "app_close" -> {
                val name = a.optString("app").trim()
                if (name.isEmpty()) return Built.Error("не указано приложение (поле app)")
                val (label, pkg) = when (val r = resolveLauncherApp(name)) {
                    is Built.Error -> return r
                    is Built.Value -> r.value
                }
                val payload = JSONObject().put("packageName", pkg).put("appLabel", label)
                Built.Value(if (kind == "app_launch") ActionDef(
                    command = "", displayName = "Запуск $label", kind = "app_launch",
                    payload = payload.put("minimize", false).toString(),
                ) else ActionDef(command = "", displayName = "Закрыть $label", kind = "app_close",
                    payload = payload.toString()))
            }
            "media_key" -> {
                val key = a.optString("key").trim()
                if (key != "play" && key != "pause") return Built.Error("для media_key укажи key: play или pause")
                Built.Value(ActionDef(command = "", displayName = if (key == "play") "Медиа: играть" else "Медиа: пауза",
                    kind = "media_key", payload = key))
            }
            "cluster_projection" -> {
                val on = requireBoolArg(a, "on")
                    ?: return Built.Error("не указано состояние проекции на приборку")
                Built.Value(ActionDef(command = "cluster_projection", displayName = "Вывод на приборку",
                    kind = "cluster_projection", payload = if (on) "1" else "0"))
            }
            "speak" -> {
                val text = a.optString("text").trim()
                if (text.isEmpty()) return Built.Error("не задан текст для озвучки")
                Built.Value(ActionDef(command = "", displayName = "Озвучить текст", kind = "speak",
                    payload = JSONObject().put("text", text).toString()))
            }
            "agent_query" -> {
                val prompt = a.optString("prompt").trim()
                if (prompt.isEmpty()) return Built.Error("не задан запрос агенту")
                Built.Value(ActionDef(command = "", displayName = "Запрос агенту", kind = "agent_query",
                    payload = JSONObject().put("prompt", prompt).toString()))
            }
            "split_screen" -> {
                val narrowName = a.optString("narrow_app").trim()
                if (narrowName.isEmpty()) return Built.Error("не указано приложение 1/3 (поле narrow_app)")
                val wideName = a.optString("wide_app").trim()
                if (wideName.isEmpty()) return Built.Error("не указано приложение 2/3 (поле wide_app)")
                val (narrowLabel, narrowPkg) = when (val r = resolveLauncherApp(narrowName)) {
                    is Built.Error -> return r
                    is Built.Value -> r.value
                }
                val (wideLabel, widePkg) = when (val r = resolveLauncherApp(wideName)) {
                    is Built.Error -> return r
                    is Built.Value -> r.value
                }
                val side = if (a.optString("side").trim().lowercase() == "left") "left" else "right"
                Built.Value(ActionDef(
                    command = "", displayName = "Сплит: $narrowLabel + $wideLabel",
                    kind = "split_screen",
                    payload = JSONObject().put("narrow", narrowPkg).put("wide", widePkg)
                        .put("side", side).toString(),
                ))
            }
            // Both target the running session, so they carry no payload (mirrors
            // newSplitScreenCloseAction/newSplitScreenToggleAction in AutomationViewModel).
            "split_screen_close" -> Built.Value(ActionDef(
                command = "", displayName = "Закрыть разделённый экран",
                kind = "split_screen_close", payload = null,
            ))
            "split_screen_toggle" -> Built.Value(ActionDef(
                command = "", displayName = "Переключить разделённый экран",
                kind = "split_screen_toggle", payload = null,
            ))
            WaitConditionAction.KIND -> draftParser.waitCondition(a)
            else -> Built.Error("недопустимый тип действия: $kind")
        }
    }

    private fun actionErrorJson(err: ActionValidationError): String {
        val msg = when (err) {
            is ActionValidationError.CommandMissing -> "не указана команда (действие ${err.index})"
            is ActionValidationError.NotifTitleEmpty -> "не указан заголовок уведомления (действие ${err.index})"
            is ActionValidationError.AppNotSelected -> "не указано приложение (действие ${err.index})"
            is ActionValidationError.PhoneInvalid -> "некорректный номер телефона (действие ${err.index})"
            is ActionValidationError.NavDestMissing -> "не указан пункт назначения (действие ${err.index})"
            is ActionValidationError.UrlEmpty -> "не указана ссылка (действие ${err.index})"
            is ActionValidationError.UrlNoScheme ->
                "ссылка должна начинаться со схемы, например https:// (действие ${err.index})"
            is ActionValidationError.YandexMusicModeMissing -> "не указан режим Я.Музыки (действие ${err.index})"
            is ActionValidationError.MediaVolumeMissing -> "не указан уровень громкости (действие ${err.index})"
            is ActionValidationError.SentryInvalid ->
                "некорректное состояние охранного режима (действие ${err.index})"
            is ActionValidationError.HotspotInvalid ->
                "некорректное состояние точки доступа (действие ${err.index})"
            is ActionValidationError.ScreenInvalid ->
                "некорректное состояние экрана (действие ${err.index})"
            is ActionValidationError.MediaKeyInvalid ->
                "для media_key нужен key: play или pause (действие ${err.index})"
            is ActionValidationError.SpeakTextEmpty ->
                "не задан текст для озвучки (действие ${err.index})"
            is ActionValidationError.AgentQueryPromptEmpty ->
                "не задан запрос агенту (действие ${err.index})"
            is ActionValidationError.SplitScreenNarrowEmpty ->
                "не выбрано приложение 1/3 (действие ${err.index})"
            is ActionValidationError.SplitScreenWideEmpty ->
                "не выбрано приложение 2/3 (действие ${err.index})"
            is ActionValidationError.SplitScreenSamePackage ->
                "оба приложения должны быть разными (действие ${err.index})"
            is ActionValidationError.SplitScreenInvalidSide ->
                "неверная сторона split_screen (действие ${err.index})"
            is ActionValidationError.TelegramReportEmpty ->
                "в отчёте в Telegram не выбран ни один пункт (действие ${err.index})"
            is ActionValidationError.DelayInvalid ->
                "длительность паузы вне 0..${ActionDispatcher.MAX_DELAY_MS} мс (действие ${err.index})"
            is ActionValidationError.WaitConditionInvalid ->
                "не заполнено ожидание условия (действие ${err.index})"
        }
        return JSONObject().put("error", msg).toString()
    }

    // ActionDispatcher's reason is either a localized safety-gate/refusal message in any of the
    // app languages (including zh when backed by a trusted safety errorCode) or a raw CJK / Java /
    // Android technical error — pass through safe messages and localize fallbacks to VoiceLanguage.
    private fun dispatchJson(result: DispatchResult): String {
        if (result.success) return OK
        val trustedSafetyCode = result.errorCode?.takeIf { it in TRUSTED_SAFETY_ERROR_CODES }
        val safeReason = result.reason?.takeIf { isSafeDispatchReason(it, allowCjk = trustedSafetyCode != null) }
        val errorText = safeReason ?: VoiceOverlayText.actionFailedFallback(currentVoiceLanguage())
        val json = JSONObject().put("ok", false).put("error", errorText)
        val code = result.errorCode?.takeIf { it.isNotBlank() }
            ?: AgentToolErrorCode.of(json.toString())
                ?.takeUnless { it == AgentToolErrorCode.OTHER }
            ?: "failed"
        return json.put("code", code).toString()
    }

    private fun isSafeDispatchReason(reason: String, allowCjk: Boolean = false): Boolean {
        if (reason.isBlank()) return false
        if (!allowCjk && containsCjk(reason)) return false
        if (RAW_DISPATCH_ERROR_MARKERS.any { reason.contains(it) }) return false
        return !RAW_URI_SCHEME.containsMatchIn(reason)
    }

    private fun containsCjk(text: String): Boolean = text.any { it in '\u4E00'..'\u9FFF' }

    private fun containsCyrillic(text: String): Boolean = text.any { it in '\u0400'..'\u04FF' }

    // --- helpers ---

    private fun isHybrid(): Boolean = vehicleKindMonitor?.kind?.value == VehicleKind.HYBRID

    private data class HybridRange(val evKm: Int?, val fuelKm: Int?, val totalKm: Int?)

    private fun hybridDashboardRange(d: DiParsData): HybridRange? {
        val ev = d.evRangeKm?.takeIf { it >= 0 }
        val fuel = d.fuelRangeKm?.takeIf { it >= 0 }
        if (ev == null && fuel == null) return null
        val total = if (ev != null && fuel != null) ev + fuel else null
        return HybridRange(ev, fuel, total)
    }

    private fun round1(v: Double): Double = Math.round(v * 10.0) / 10.0

    companion object {
        /** Tools withheld from automation-origin sessions. run_automation reaches fireVoiceRule
         *  (which bypasses cooldown by design), so a rule whose agent_query action calls it could
         *  recurse into itself with no engine-level brake; the memory tools are withheld because
         *  such a session talks to a rule, not to the driver, and must not rewrite driver facts. */
        internal val AUTOMATION_TOOLS = setOf(
            "run_automation", "create_automation", "get_automation_builder_guide",
            "set_automation_enabled", "remember_fact", "forget_fact",
        )

        private const val DAY_MS = 24L * 3600_000
        private const val PERIOD_ERROR =
            """{"error":"укажи period (day/week/month) или даты from и to в формате ГГГГ-ММ-ДД"}"""
        private const val OK = """{"ok":true}"""
        private const val SEARCH_ERROR = """{"error":"поиск недоступен"}"""
        private const val MAX_AUTOMATIONS = 50
        // The display names buildTrigger gives a service_start and a Gear == 4 trigger.
        private val AGENT_POWER_LABELS = PowerStateRuleMigration.Labels("Запуск приложения", "Gear == D")
        private const val MAX_PLACES = 50
        private const val BAD_ARGS_ERROR = """{"error":"некорректные аргументы"}"""
        private const val INTERNAL_ERROR = """{"error":"внутренняя ошибка инструмента"}"""
        // Straight-line distance underestimates real road distance; this fudge factor
        // brings the estimate closer to typical highway/road routing.
        private const val ROAD_FACTOR = 1.25

        private const val TAG = "AgentTools"
        // where_am_i: villages within 15 km, towns within 50 km, at most five answers.
        private const val SETTLEMENT_RADIUS_M = 15_000
        private const val TOWN_RADIUS_M = 50_000
        private const val MAX_SETTLEMENTS = 5
        // where_am_i: a fix older than this gets fix_note so the model hedges.
        private const val FRESH_FIX_MS = 120_000L
        // find_chargers: the default radius around the car and the cap on the asked one.
        private const val CHARGER_RADIUS_KM = 30
        private const val MAX_CHARGER_RADIUS_KM = 100
        // find_chargers: occupancy imported longer ago than this is not "free now".
        private const val STALE_STATUS_MIN = 60L
        private val SETTLEMENT_TYPES = mapOf(
            "city" to "город", "town" to "город", "village" to "деревня или посёлок",
            "hamlet" to "деревня", "suburb" to "район города", "isolated_dwelling" to "хутор",
        )
        private val COMPASS_RU = listOf(
            "север", "северо-восток", "восток", "юго-восток", "юг", "юго-запад", "запад", "северо-запад",
        )
        private val RAW_DISPATCH_ERROR_MARKERS = listOf(
            "java.", "kotlin.", "android.", "Exception", "Error:", "Activity not found",
        )
        private val TRUSTED_SAFETY_ERROR_CODES = setOf(
            "park_required",
            "speed_unknown",
            "speed_limit",
            "forbidden",
            "forbidden_command",
            "drive_mode_speed",
            "state_blocked",
            "auto_wipers_on",
        )
        private val CYRILLIC_VOICE_LANGUAGES = setOf(VoiceLanguage.RU, VoiceLanguage.UK, VoiceLanguage.KK)
        private val DANGEROUS_TOGGLE_KEYS = mapOf(
            ActionDispatcher.TOGGLE_LOCKS to "toggle_locks",
            ActionDispatcher.TOGGLE_TRUNK to "toggle_trunk",
            ActionDispatcher.TOGGLE_FRONT_TRUNK to "toggle_front_trunk",
            ActionDispatcher.TOGGLE_SENTRY to "toggle_sentry",
        )
        private val RAW_URI_SCHEME = Regex("""\b(?:tel|mailto|content|intent|https?):""", RegexOption.IGNORE_CASE)
        private val HOME_WORDS = setOf(
            "дом", "домой", "до дома", "мой дом",
            "home", "my home",
            "casa", "a casa", "mi casa",
            "zuhause", "nach hause", "daheim",
            "dom", "do domu",
            "дім", "додому", "мій дім",
            "ev", "eve", "evim",
            "uy", "uyga", "uyim",
            "acasă", "acasa",
            "үй", "үйге",
            "البيت", "المنزل", "إلى البيت", "إلى المنزل",
        )
        private val WORK_WORDS = setOf(
            "работа", "работу", "на работу", "моя работа",
            "work", "my work", "office",
            "trabajo", "al trabajo", "mi trabajo",
            "arbeit", "zur arbeit",
            "praca", "do pracy",
            "робота", "на роботу", "роботу",
            "iş", "işe", "iş yerim", "is",
            "ish", "ishga", "ishxona",
            "serviciu", "la serviciu", "muncă", "munca",
            "жұмыс", "жұмысқа",
            "العمل", "إلى العمل", "الشغل",
        )

        // Any wheel below this is clearly deflated (Leopard 3 cold placard ~250 kPa).
        private const val TIRE_WARN_MIN_KPA = 210

        // Yandex Maps ships under several package names; reuse the navigation list so the
        // alias never drifts from the guidance-source set.
        private val YANDEX_MAPS_PACKAGES = NavPackages.YANDEX_MAPS.toList()

        /** The Maps.me family under one choice: Organic Maps first (it keeps the mapsme://
         *  route dialect), then the Google store/legacy builds (fleet cars differ). */
        private val MAPSME_PACKAGES = NavPackages.MAPSME_FAMILY.toList()

        /** Organic Maps on its own: a distinct alias for a distinct app. */
        private val ORGANIC_MAPS_PACKAGES = NavPackages.ORGANIC_MAPS.toList()

        // Bare "навигатор" is not in APP_ALIASES: it follows the route-navigator setting.
        private const val NAVIGATOR_ALIAS = "навигатор"

        /** Shortest spoken name the prefix fallback applies to; shorter ones must match exactly. */
        private const val ALIAS_PREFIX_MIN = 4

        /** Maps.me / Organic Maps keys eligible for inflected prefix matching. */
        private val MAPSME_INFLECTED_KEYS: Set<String> by lazy {
            APP_ALIASES.filterValues { it === MAPSME_PACKAGES || it === ORGANIC_MAPS_PACKAGES }.keys
        }

        // RU aliases for stock DiLink apps whose launcher labels are Chinese/English and thus
        // unreachable by label match. Values are candidate packages in priority order; an alias
        // fires only when one of them is actually installed on this car (fleet cars differ).
        // App store and fridge app are excluded deliberately (user decision, 2026-07-05).
        internal val APP_ALIASES: Map<String, List<String>> = mapOf(
            "яндекс навигатор" to listOf("ru.yandex.yandexnavi"),
            "яндекс карты" to YANDEX_MAPS_PACKAGES,
            "карты" to YANDEX_MAPS_PACKAGES,
            "мапс ми" to MAPSME_PACKAGES,
            "мапс.ми" to MAPSME_PACKAGES,
            "мапсми" to MAPSME_PACKAGES,
            "мэпс ми" to MAPSME_PACKAGES,
            "мэпс.ми" to MAPSME_PACKAGES,
            "мэпсми" to MAPSME_PACKAGES,
            "maps.me" to MAPSME_PACKAGES,
            "maps me" to MAPSME_PACKAGES,
            "mapsme" to MAPSME_PACKAGES,
            "мапс" to MAPSME_PACKAGES,
            "мэпс" to MAPSME_PACKAGES,
            "органик мап" to ORGANIC_MAPS_PACKAGES,
            "органик мапс" to ORGANIC_MAPS_PACKAGES,
            "органик мэп" to ORGANIC_MAPS_PACKAGES,
            "органик мэпс" to ORGANIC_MAPS_PACKAGES,
            "органикмап" to ORGANIC_MAPS_PACKAGES,
            "органикмапс" to ORGANIC_MAPS_PACKAGES,
            "органикмэп" to ORGANIC_MAPS_PACKAGES,
            "органикмэпс" to ORGANIC_MAPS_PACKAGES,
            "органик" to ORGANIC_MAPS_PACKAGES,
            "organic" to ORGANIC_MAPS_PACKAGES,
            "organicmap" to ORGANIC_MAPS_PACKAGES,
            "organic map" to ORGANIC_MAPS_PACKAGES,
            "organic maps" to ORGANIC_MAPS_PACKAGES,
            "organicmaps" to ORGANIC_MAPS_PACKAGES,
            "музыка" to listOf("ru.yandex.music"),
            "яндекс музыка" to listOf("ru.yandex.music"),
            "камера" to listOf("com.byd.avc"),
            "камеры" to listOf("com.byd.avc"),
            "видеорегистратор" to listOf("com.byd.cdr"),
            "регистратор" to listOf("com.byd.cdr"),
            "браузер" to listOf("com.android.chrome"),
            "хром" to listOf("com.android.chrome"),
            "ютуб" to listOf("anddea.youtube", "com.google.android.youtube"),
            "настройки машины" to listOf("com.byd.carsettings"),
            "настройки автомобиля" to listOf("com.byd.carsettings"),
            "файлы" to listOf("com.byd.filemanager"),
            "файловый менеджер" to listOf("com.byd.filemanager"),
            "режимы вождения" to listOf("com.byd.drivemode"),
            "режим вождения" to listOf("com.byd.drivemode"),
            "часовой" to listOf("com.byd.sentrymode"),
            "охрана" to listOf("com.byd.sentrymode"),
            "охранный режим" to listOf("com.byd.sentrymode"),
            "абрп" to listOf("com.iternio.abrpapp"),
            "маршрутный планировщик" to listOf("com.iternio.abrpapp"),
            "медиацентр" to listOf("com.byd.mediacenter"),
            "медиа центр" to listOf("com.byd.mediacenter"),
            "плеер" to listOf("com.byd.mediacenter"),
            "телефон" to listOf("com.byd.bluetoothcall"),
            "звонки" to listOf("com.byd.bluetoothcall"),
        )
    }
}

internal fun <T> Result<T>.rethrowCancellation(): Result<T> =
    onFailure { if (it is CancellationException) throw it }
