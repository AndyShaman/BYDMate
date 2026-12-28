package com.bydmate.app.ui.dashboard

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.car.ResolvedDashboardBg
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.DynamicMetric
import com.bydmate.app.data.remote.InsightsManager
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.trips.TripAutoResetMode
import com.bydmate.app.data.trips.TripCounterMath
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.trips.TripCounterUi
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.domain.BatteryThresholds
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.ConsumptionAggregator
import com.bydmate.app.domain.calculator.ConsumptionState
import com.bydmate.app.domain.calculator.Trend
import com.bydmate.app.domain.cost.CostCalculator
import com.bydmate.app.domain.cost.TariffSchedule
import com.bydmate.app.domain.yearinreview.YearInReviewWindow
import com.bydmate.app.service.TrackingService
import com.bydmate.app.ui.trips.litersKm
import com.bydmate.app.util.CalendarPeriods
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.util.Calendar
import javax.inject.Inject

/**
 * UI state for the Dashboard screen.
 * Combines live vehicle data from TrackingService with
 * today's aggregated trip/charge statistics from the database.
 */
enum class DashboardPeriod { TODAY, WEEK, MONTH, YEAR, ALL }

data class DashboardUiState(
    val soc: Int? = null,
    val odometer: Double? = null,
    val period: DashboardPeriod = DashboardPeriod.WEEK,
    val totalKm: Double = 0.0,
    val totalKwh: Double = 0.0,
    val avgConsumption: Double = 0.0,
    val totalCost: Double = 0.0,
    val tripCount: Int = 0,
    val recentTrips: List<TripEntity> = emptyList(),
    val isServiceRunning: Boolean = false,
    val currencySymbol: String = "BYN",
    val avgBatTemp: Int? = null,
    val cellVoltageMin: Double? = null,
    val cellVoltageMax: Double? = null,
    val cellVoltageDelta: Double? = null,
    val voltage12v: Double? = null,
    val insulationKohm: Int? = null,
    val exteriorTemp: Int? = null,
    val batteryHealthStatus: String = "ok",
    val voltage12vStatus: String = "ok",
    val insightTitle: String? = null,
    val insightSummary: String? = null,
    val insightDynamics: List<DynamicMetric> = emptyList(),
    val insightInsights: List<String> = emptyList(),
    val insightTone: String = "good",
    val effectiveInsightTone: String = "good",
    val insightDate: String? = null,
    val insightPeriodDays: Int = 7,
    val insightExpanded: Boolean = false,
    val estimatedRangeKm: Double? = null,
    val vehicleDataConnected: Boolean = true,
    // ADB control-channel verdict for the header; null = nothing to show.
    val adbVerdict: AdbVerdict? = null,
    val adbChecking: Boolean = false,
    val currentSoh: Float? = null,
    // Widget-style stats around SOC ring (mirror FloatingWidgetView bindings).
    val insideTemp: Int? = null,
    val tripDistanceKm: Double? = null,
    val sessionStartedAt: Long? = null,
    val consumption: Double? = null,
    val consumptionTrend: Trend = Trend.NONE,
    val isCharging: Boolean = false,
    // Resettable trip counters (TRIP 1 / TRIP 2 buttons).
    val trip1: TripCounterUi? = null,
    val trip2: TripCounterUi? = null,
    val trip1Expanded: Boolean = false,
    val trip2Expanded: Boolean = false,
    // Auto-reset after charging, per counter (#235).
    val trip1AutoReset: TripAutoResetMode = TripAutoResetMode.OFF,
    val trip2AutoReset: TripAutoResetMode = TripAutoResetMode.OFF,
    // DM-i hybrid (#184): every field below stays null on an EV and on an unconfirmed car.
    val vehicleKind: VehicleKind = VehicleKind.UNKNOWN,
    val fuelPercent: Int? = null,
    val fuelTankLiters: Double? = null,
    val fuelRangeKm: Int? = null,
    val evRangeKm: Int? = null,
    val engineRpm: Int? = null,
    val mileageHevKm: Int? = null,
    val mileageEvKm: Int? = null,
    val fuelTotalL: Double? = null,
    val fuelPricePerLiter: Double? = null,
    // Period sums over the selected period's trips, null when no trip carries the figure.
    val periodLiters: Double? = null,
    /** Km of the period trips that know their litres: what [periodLiters] per 100 divides by. */
    val periodLitersKm: Double? = null,
    val periodHevKm: Double? = null,
    val periodFuelCost: Double? = null,
    val periodElecCost: Double? = null,
    val dashboardBg: ResolvedDashboardBg = ResolvedDashboardBg.Preset(CarPresetId.GENERIC_SUV),
    val showSeasonal2026: Boolean = false,
)

/** Fuel sums of a period's trips (DM-i); a sum no trip contributes to is null, never 0. */
internal data class HybridPeriodTotals(
    val liters: Double?,
    val litersKm: Double?,
    val hevKm: Double?,
    val fuelCost: Double?,
    val elecCost: Double?,
)

/** Sums the trips; a trip's electricity part is its cost minus the fuel part when both are known, else the cost. */
internal fun hybridPeriodTotals(trips: List<TripEntity>): HybridPeriodTotals {
    fun sumOrNull(values: List<Double?>): Double? = values.filterNotNull().takeIf { it.isNotEmpty() }?.sum()
    return HybridPeriodTotals(
        liters = sumOrNull(trips.map { it.fuelLiters }),
        litersKm = litersKm(trips),
        hevKm = sumOrNull(trips.map { it.hevKm }),
        fuelCost = sumOrNull(trips.map { it.fuelCost }),
        elecCost = sumOrNull(trips.map { t ->
            val cost = t.cost
            val fuel = t.fuelCost
            if (cost != null && fuel != null) cost - fuel else cost
        }),
    )
}

/** Litres per 100 km over [km], the km of the trips that know their litres; null without litres or km. */
internal fun periodLitersPer100(liters: Double?, km: Double?): Double? =
    if (liters != null && km != null && km > 0.0) liters / km * 100.0 else null

@HiltViewModel
@Suppress("LongParameterList") // Hilt-injected dependencies
class DashboardViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val tripRepository: TripRepository,
    private val settingsRepository: SettingsRepository,
    private val idleDrainDao: IdleDrainDao,
    private val insightsManager: InsightsManager,
    private val batteryStateRepository: BatteryStateRepository,
    private val adbVerdictMonitor: AdbVerdictMonitor,
    private val tripCounterResets: TripCounterResets,
    private val vehicleKindMonitor: VehicleKindMonitor,
    private val tariffPeriodDao: TariffPeriodDao,
    private val costCalculator: CostCalculator,
    private val dashboardBackgroundStore: DashboardBackgroundStore,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DashboardUiState())
    val uiState: StateFlow<DashboardUiState> = _uiState.asStateFlow()

    // Pauses 1 Hz live snapshot collection while DashboardScreen is stopped (backgrounded or
    // another screen is active). Defaults to true so unit tests without a UI lifecycle still observe.
    private val screenVisible = MutableStateFlow(true)

    fun setScreenVisible(visible: Boolean) {
        screenVisible.value = visible
    }

    private var seasonal2026Job: Job? = null

    init {
        cleanupBadIdleDrainData()
        observeLiveData()
        observeRecentTrips()
        loadCurrency()
        loadInsight()
        loadPeriodSummary()
        viewModelScope.launch { loadAutoserviceFlag() }
        observeTripCounters()
        observeVehicleKind()
        observeFuelTankLiters()
        observeDashboardBackground()
        observeSeasonal2026Visibility()
    }

    private fun observeFuelTankLiters() {
        viewModelScope.launch {
            settingsRepository.observeString(SettingsRepository.KEY_FUEL_TANK_LITERS)
                .catch { /* keep default null on read error */ }
                .collect { raw ->
                    val tank = com.bydmate.app.domain.calculator.FuelTankMath.parseTankLiters(raw)
                    _uiState.update { it.copy(fuelTankLiters = tank) }
                }
        }
    }

    private fun observeDashboardBackground() {
        viewModelScope.launch {
            dashboardBackgroundStore.state.collect { bgState ->
                _uiState.update { it.copy(dashboardBg = bgState.resolvedVisual()) }
            }
        }
    }

    /** The period cards read fuel sums only on a hybrid, so a kind change reloads them. */
    private fun observeVehicleKind() {
        viewModelScope.launch {
            vehicleKindMonitor.kind.collect { kind ->
                if (_uiState.value.vehicleKind == kind) return@collect
                _uiState.update { it.copy(vehicleKind = kind) }
                loadPeriodSummary()
            }
        }
    }

    fun setPeriod(period: DashboardPeriod) {
        _uiState.update { it.copy(period = period) }
        loadPeriodSummary()
    }

    /** Recompute both the dynamics table and the generated text for a 7- or
     *  30-day window (dialog toggle). InsightsManager caches per period/day,
     *  so re-toggling within the same day is served from cache. On failure
     *  (unguarded Room/derived-text errors) leave state untouched: chip stays
     *  on the old period, no label/data mismatch. */
    fun setInsightPeriod(days: Int) {
        viewModelScope.launch {
            val insight = runCatching {
                insightsManager.getDisplayInsight(days) ?: insightsManager.refreshIfNeeded(days)
            }.getOrNull() ?: return@launch
            _uiState.update { current -> current.copy(
                insightPeriodDays = days,
                insightTitle = insight.title,
                insightSummary = insight.summary,
                insightDynamics = insight.dynamics,
                insightInsights = insight.insights,
                insightTone = insight.tone,
                effectiveInsightTone = com.bydmate.app.data.automation.InsightToneLogic.worst(
                    insight.tone,
                    com.bydmate.app.data.automation.InsightToneLogic.voltage12vTone(current.voltage12v),
                    com.bydmate.app.data.automation.InsightToneLogic.cellDeltaTone(current.cellVoltageMax, current.cellVoltageMin, current.soc)
                ),
                insightDate = insightsManager.getCachedDate(days)
            ) }
        }
    }

    /**
     * Collect live DiPars data and service running status
     * from TrackingService companion StateFlows.
     * Range is read directly from TrackingService.lastRangeKm (single source of truth).
     */
    private data class LiveSnapshot(
        val data: com.bydmate.app.data.remote.DiParsData?,
        val running: Boolean,
        val connected: Boolean,
        val rangeKm: Double?,
        val sessionStartedAt: Long?,
        val tripDistanceKm: Double?,
        val consumption: ConsumptionState,
    )

    private fun observeLiveData() {
        viewModelScope.launch {
            combine(adbVerdictMonitor.verdict, adbVerdictMonitor.checking) { v, c -> v to c }
                .collect { (verdict, checking) ->
                    _uiState.update { it.copy(adbVerdict = verdict, adbChecking = checking) }
                }
        }
        viewModelScope.launch {
            // combine() is typed only up to 5 flows — bundle data+connected and
            // session+tripKm to stay under the limit (mirrors WidgetController).
            val dataConnFlow = TrackingService.lastData.combine(TrackingService.vehicleDataConnected) { d, c -> d to c }
            val tripFlow = TrackingService.sessionStartedAt.combine(TrackingService.tripDistanceKm) { s, t -> s to t }
            val liveFlow = combine(
                dataConnFlow,
                TrackingService.isRunning,
                TrackingService.lastRangeKm,
                tripFlow,
                ConsumptionAggregator.state,
            ) { dataConn, running, rangeKm, trip, consumption ->
                LiveSnapshot(
                    data = dataConn.first,
                    connected = dataConn.second,
                    running = running,
                    rangeKm = rangeKm,
                    sessionStartedAt = trip.first,
                    tripDistanceKm = trip.second,
                    consumption = consumption,
                )
            }
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            screenVisible.flatMapLatest { visible ->
                if (visible) liveFlow else kotlinx.coroutines.flow.emptyFlow()
            }.collect { snapshot ->
                val data = snapshot.data
                val running = snapshot.running
                val connected = snapshot.connected
                val rangeKm = snapshot.rangeKm

                _uiState.update { current ->
                    val newSoc = data?.soc ?: current.soc
                    current.copy(
                        soc = newSoc,
                        odometer = data?.mileage ?: current.odometer,
                        isServiceRunning = running,
                        avgBatTemp = data?.avgBatTemp ?: current.avgBatTemp,
                        cellVoltageMin = data?.minCellVoltage ?: current.cellVoltageMin,
                        cellVoltageMax = data?.maxCellVoltage ?: current.cellVoltageMax,
                        cellVoltageDelta = if (data?.maxCellVoltage != null && data.minCellVoltage != null)
                            data.maxCellVoltage - data.minCellVoltage else current.cellVoltageDelta,
                        voltage12v = data?.voltage12v ?: current.voltage12v,
                        insulationKohm = data?.insulationKohm ?: current.insulationKohm,
                        exteriorTemp = data?.exteriorTemp ?: current.exteriorTemp,
                        batteryHealthStatus = calculateBatteryStatus(data, current),
                        voltage12vStatus = calculate12vStatus(data?.voltage12v ?: current.voltage12v),
                        effectiveInsightTone = com.bydmate.app.data.automation.InsightToneLogic.worst(
                            current.insightTone,
                            com.bydmate.app.data.automation.InsightToneLogic.voltage12vTone(
                                data?.voltage12v ?: current.voltage12v
                            ),
                            com.bydmate.app.data.automation.InsightToneLogic.cellDeltaTone(
                                data?.maxCellVoltage ?: current.cellVoltageMax,
                                data?.minCellVoltage ?: current.cellVoltageMin,
                                data?.soc ?: current.soc
                            )
                        ),
                        estimatedRangeKm = rangeKm ?: current.estimatedRangeKm,
                        vehicleDataConnected = connected,
                        insideTemp = data?.insideTemp ?: current.insideTemp,
                        tripDistanceKm = snapshot.tripDistanceKm,
                        sessionStartedAt = snapshot.sessionStartedAt,
                        consumption = snapshot.consumption.displayValue,
                        consumptionTrend = snapshot.consumption.trend,
                        // Bolt = "energy is flowing into the battery right now."
                        // chargeGunState semantics differ from BMS chargingStatus codes
                        // across firmwares; the only universally truthful signal is
                        // gun-connected AND negative motor power. Regen has gun=0, so
                        // it's filtered. Gun pull → gunState=0 within ≤3s → bolt off.
                        isCharging = data?.chargeGunState == 2 && (data.power ?: 0.0) < -0.3,
                        // DM-i: the newest reading as it is, a missing one included; an old
                        // rpm or range shown as current would be a guess.
                        fuelPercent = data?.fuelPercent,
                        fuelRangeKm = data?.fuelRangeKm,
                        evRangeKm = data?.evRangeKm,
                        engineRpm = data?.engineRpm,
                        mileageHevKm = data?.mileageHevKm,
                        mileageEvKm = data?.mileageEvKm,
                        fuelTotalL = data?.fuelTotalL,
                    )
                }
            }
        }
    }

    private fun observeRecentTrips() {
        viewModelScope.launch {
            tripRepository.getRecentTrips(7).collect { trips ->
                _uiState.update { it.copy(recentTrips = trips) }
            }
        }
    }

    /**
     * Load today's trip summary (total km, total kWh, trip count)
     * using Calendar to compute start/end of the current day in millis.
     */
    private fun loadCurrency() {
        viewModelScope.launch {
            val symbol = settingsRepository.getCurrencySymbol()
            _uiState.update {
                it.copy(
                    currencySymbol = symbol
                )
            }
        }
    }

    private fun loadPeriodSummary() {
        viewModelScope.launch {
            val period = _uiState.value.period
            val (from, to) = periodRange(period)
            val summary = tripRepository.getPeriodSummary(from, to)
            val avg = if (summary.kwhKm > 0) summary.knownDistKwh / summary.kwhKm * 100.0 else 0.0
            // Fuel sums are read only on a hybrid: an EV keeps exactly the one summary query.
            val hybrid = _uiState.value.vehicleKind == VehicleKind.HYBRID
            val totals = if (hybrid) hybridPeriodTotals(tripRepository.getTripsByDateRange(from, to).first()) else null
            // The litre price of the tariff period in force today.
            val fuelPrice = if (hybrid) {
                TariffSchedule(tariffPeriodDao.getAllAsc()).periodAt(System.currentTimeMillis())?.fuelPricePerLiter
            } else null

            _uiState.update {
                it.copy(
                    totalKm = summary.totalKm,
                    totalKwh = summary.totalKwh,
                    avgConsumption = avg,
                    totalCost = summary.totalCost,
                    tripCount = summary.tripCount,
                    periodLiters = totals?.liters,
                    periodLitersKm = totals?.litersKm,
                    periodHevKm = totals?.hevKm,
                    periodFuelCost = totals?.fuelCost,
                    periodElecCost = totals?.elecCost,
                    fuelPricePerLiter = fuelPrice,
                )
            }
        }
    }

    private fun periodRange(period: DashboardPeriod): Pair<Long, Long> {
        val now = System.currentTimeMillis()
        return when (period) {
            DashboardPeriod.TODAY -> todayRange()
            DashboardPeriod.WEEK -> CalendarPeriods.startOfWeek(now) to now
            DashboardPeriod.MONTH -> CalendarPeriods.startOfMonth(now) to now
            DashboardPeriod.YEAR -> CalendarPeriods.startOfYear(now) to now
            DashboardPeriod.ALL -> 0L to now
        }
    }

    /** Returns start and end timestamps (millis) for today. */
    private fun todayRange(): Pair<Long, Long> {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val dayStart = cal.timeInMillis

        cal.set(Calendar.HOUR_OF_DAY, 23)
        cal.set(Calendar.MINUTE, 59)
        cal.set(Calendar.SECOND, 59)
        cal.set(Calendar.MILLISECOND, 999)
        val dayEnd = cal.timeInMillis

        return Pair(dayStart, dayEnd)
    }

    // One-time cleanup: BatCapacity method produced inflated values in v1.0.0–1.0.4
    private fun cleanupBadIdleDrainData() {
        viewModelScope.launch {
            if (settingsRepository.isIdleDrainCleanupDone()) return@launch
            val count = idleDrainDao.getCount()
            if (count > 0) {
                idleDrainDao.deleteAll()
                android.util.Log.i("DashboardVM", "Cleared $count bad idle drain records (BatCapacity bug)")
            }
            settingsRepository.setIdleDrainCleanupDone()
        }
    }

    private fun loadInsight() {
        viewModelScope.launch {
            var cached = insightsManager.getDisplayInsight()
            if (cached == null) cached = insightsManager.refreshIfNeeded()
            if (cached != null) {
                _uiState.update { current -> current.copy(
                    insightTitle = cached.title,
                    insightSummary = cached.summary,
                    insightDynamics = cached.dynamics,
                    // Cached insight dynamics are always weekly — reset the chip so
                    // it doesn't show a stale "Месяц" selection over weekly data.
                    insightPeriodDays = 7,
                    insightInsights = cached.insights,
                    insightTone = cached.tone,
                    effectiveInsightTone = com.bydmate.app.data.automation.InsightToneLogic.worst(
                        cached.tone,
                        com.bydmate.app.data.automation.InsightToneLogic.voltage12vTone(current.voltage12v),
                        com.bydmate.app.data.automation.InsightToneLogic.cellDeltaTone(current.cellVoltageMax, current.cellVoltageMin, current.soc)
                    ),
                    insightDate = insightsManager.getCachedDate()
                ) }
            }
        }
    }

    val adbRestoreEnabled: Boolean get() = adbVerdictMonitor.isRestoreEnabled()

    val adbRestoreSupported: Boolean get() = adbVerdictMonitor.isRestoreSupported()

    fun recheckAdb() = adbVerdictMonitor.recheck("dashboard")

    fun enableAdbRestore() = adbVerdictMonitor.enableRestoreAndRecheck()

    /** Refresh today's summary, can be called on pull-to-refresh or screen resume. */
    fun refresh() {
        loadPeriodSummary()
        loadInsight()
        observeSeasonal2026Visibility()
        viewModelScope.launch { loadAutoserviceFlag() }
    }

    private fun observeSeasonal2026Visibility() {
        seasonal2026Job?.cancel()
        seasonal2026Job = null
        val nowMs = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        if (!YearInReviewWindow.isSeasonalWindowOpen(nowMs, zone)) {
            _uiState.update { it.copy(showSeasonal2026 = false) }
            return
        }
        val from = YearInReviewWindow.startMs(zone)
        val endCap = YearInReviewWindow.endCapMs(zone)
        seasonal2026Job = viewModelScope.launch {
            val hasTripFlow = runCatching {
                tripRepository.observeHasDrivingTripInRange(from, endCap, SEASONAL_2026_MIN_TRIP_KM)
            }.getOrNull()
            if (hasTripFlow == null) {
                _uiState.update { it.copy(showSeasonal2026 = false) }
                return@launch
            }
            hasTripFlow
                .catch { emit(false) }
                .collect { hasTripIn2026 ->
                    val showNow = if (!hasTripIn2026) {
                        false
                    } else {
                        val liveTo = YearInReviewWindow.queryEndMs(System.currentTimeMillis(), zone)
                        liveTo >= from && runCatching {
                            tripRepository.observeHasDrivingTripInRange(
                                from,
                                liveTo,
                                SEASONAL_2026_MIN_TRIP_KM,
                            ).first()
                        }.getOrDefault(true)
                    }
                    _uiState.update { it.copy(showSeasonal2026 = showNow) }
                }
        }
    }

    private suspend fun loadAutoserviceFlag() {
        val state = runCatching { batteryStateRepository.refresh() }.getOrNull()
        if (state == null) return
        _uiState.update {
            it.copy(
                currentSoh = state.sohPercent,
            )
        }
    }

    private fun observeTripCounters() {
        viewModelScope.launch {
            tripCounterResets.load()
            launch { collectTripCounter(1, tripCounterResets.state(1)) }
            launch { collectTripCounter(2, tripCounterResets.state(2)) }
        }
        viewModelScope.launch {
            settingsRepository.observeTripAutoResetMode(1).collect { mode ->
                _uiState.update { it.copy(trip1AutoReset = mode) }
            }
        }
        viewModelScope.launch {
            settingsRepository.observeTripAutoResetMode(2).collect { mode ->
                _uiState.update { it.copy(trip2AutoReset = mode) }
            }
        }
    }

    /** Room aggregate re-queries on every reset (flatMapLatest) and re-emits on any
     *  trips-table change; the live-session flows tick while driving, keeping the
     *  button values fresh mid-trip. The flatMapLatest key is the pair (reset, sessionStart):
     *  a new session invalidates the landed-row query. The DAO receives sessionStart so only
     *  rows within the current session window are subtracted from the live delta.
     *  liveWholeSession from TrackingService guards coverage: when false (baseline gap after
     *  a restart) compute() suppresses live km/kWh to avoid unknown-window inflation.
     *  The live trip is priced at the rate of its session start (no session: now), re-read
     *  after every re-pricing (a tariff or charge edit). */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun collectTripCounter(n: Int, resetFlow: StateFlow<TripResetState?>) {
        val counterFlow = resetFlow.filterNotNull()
            .combine(TrackingService.sessionStartedAt) { reset, sessionStart -> reset to sessionStart }
            .combine(costCalculator.pricingVersion) { key, _ -> key }
            .flatMapLatest { (reset, sessionStart) ->
                val landedFrom = sessionStart ?: Long.MAX_VALUE
                val tariff = costCalculator.tripRateAt(sessionStart ?: System.currentTimeMillis())
                combine(
                    tripRepository.observeCounterStats(reset.resetTs, landedFrom),
                    TrackingService.tripDistanceKm,
                    TrackingService.tripKwhConsumed,
                    TrackingService.sessionStartedAt,
                    TrackingService.liveWholeSession,
                ) { stats, liveKm, liveKwh, sessionStartInner, liveWholeSession ->
                    TripCounterMath.compute(stats, reset, liveKm, liveKwh, sessionStartInner,
                        liveWholeSession, System.currentTimeMillis(), tariff)
                }
            }
        screenVisible.flatMapLatest { visible ->
            if (visible) counterFlow else kotlinx.coroutines.flow.emptyFlow()
        }.collect { ui ->
            _uiState.update { if (n == 1) it.copy(trip1 = ui) else it.copy(trip2 = ui) }
        }
    }

    /** Long-press reset; the anchor logic lives in [TripCounterResets.reset]. */
    fun resetTripCounter(n: Int) {
        viewModelScope.launch { tripCounterResets.reset(n) }
    }

    /** Chip tap in the TRIP popup; the observed setting updates the state. */
    fun setTripAutoReset(n: Int, mode: TripAutoResetMode) {
        viewModelScope.launch { settingsRepository.setTripAutoResetMode(n, mode) }
    }

    fun toggleTripExpanded(n: Int) {
        _uiState.update {
            val t1 = n == 1 && !it.trip1Expanded
            val t2 = n == 2 && !it.trip2Expanded
            it.copy(trip1Expanded = t1, trip2Expanded = t2, insightExpanded = false)
        }
    }

    fun toggleInsightExpanded() {
        _uiState.update { it.copy(
            insightExpanded = !it.insightExpanded,
            trip1Expanded = false,
            trip2Expanded = false,
        ) }
    }

    private fun calculateBatteryStatus(
        data: com.bydmate.app.data.remote.DiParsData?,
        current: DashboardUiState
    ): String {
        val maxV = data?.maxCellVoltage ?: current.cellVoltageMax
        val minV = data?.minCellVoltage ?: current.cellVoltageMin
        val soc = data?.soc ?: current.soc
        val hasCellData = maxV != null && minV != null
        // Delta is diagnostic only on the LFP plateau (SOC 20-80%, BYD's check band);
        // near full charge cells naturally diverge, so outside the band it must not
        // paint the card red (#113). Out-of-band is "gated", not "missing data".
        val delta = if (hasCellData && soc != null && soc in 20..80)
            Math.round((maxV!! - minV!!) * 1000.0) / 1000.0 else null
        val temp = data?.avgBatTemp ?: current.avgBatTemp
        if (!hasCellData && temp == null) return current.batteryHealthStatus
        // Cold is a warning at most (BatteryThresholds): 4 degrees on a winter morning is no fault.
        val tempSeverity = temp?.let { BatteryThresholds.batTempSeverity(it) } ?: 0
        return when {
            (delta != null && delta >= 0.090) || tempSeverity == 2 -> "critical"
            (delta != null && delta >= 0.050) || tempSeverity == 1 -> "warning"
            else -> "ok"
        }
    }

    private fun calculate12vStatus(voltage: Double?): String {
        if (voltage == null) return "ok"
        return when {
            voltage < BatteryThresholds.V12_CRIT -> "critical"
            voltage < BatteryThresholds.V12_WARN -> "warning"
            else -> "ok"
        }
    }

    private companion object {
        const val SEASONAL_2026_MIN_TRIP_KM = 0.1
    }
}
