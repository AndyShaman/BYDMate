package com.bydmate.app.ui.dashboard

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.DynamicMetric
import com.bydmate.app.data.remote.InsightsManager
import com.bydmate.app.data.repository.HybridUsageRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.trips.TripAutoResetMode
import com.bydmate.app.data.trips.TripCounterMath
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.trips.TripCounterUi
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.ConsumptionAggregator
import com.bydmate.app.domain.calculator.ConsumptionState
import com.bydmate.app.domain.calculator.Trend
import com.bydmate.app.domain.cost.TariffSchedule
import com.bydmate.app.service.TrackingService
import com.bydmate.app.util.CalendarPeriods
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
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
    val speed: Int? = null,
    val period: DashboardPeriod = DashboardPeriod.WEEK,
    val totalKm: Double = 0.0,
    val totalKwh: Double = 0.0,
    val avgConsumption: Double = 0.0,
    val totalCost: Double = 0.0,
    val tripCount: Int = 0,
    // Legacy aliases for backward compat
    val totalKmToday: Double = 0.0,
    val totalKwhToday: Double = 0.0,
    val lastTrip: TripEntity? = null,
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
    val currentLifetimeKm: Float? = null,
    val currentLifetimeKwh: Float? = null,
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
    val pendingTripReset: Int? = null,
    val trip2Expanded: Boolean = false,
    // Auto-reset after charging, per counter (#235).
    val trip1AutoReset: TripAutoResetMode = TripAutoResetMode.OFF,
    val trip2AutoReset: TripAutoResetMode = TripAutoResetMode.OFF,
    // DM-i hybrid (#184): every field below stays null on an EV and on an unconfirmed car.
    val vehicleKind: VehicleKind = VehicleKind.UNKNOWN,
    val fuelPercent: Int? = null,
    val fuelRangeKm: Int? = null,
    val evRangeKm: Int? = null,
    val engineRpm: Int? = null,
    val mileageHevKm: Int? = null,
    val mileageEvKm: Int? = null,
    val fuelTotalL: Double? = null,
    val fuelPricePerLiter: Double? = null,
    val currentPetrol: HybridPetrolPresentation? = null,
    val recordedPetrol: HybridPetrolPresentation? = null,
    val periodPetrol: HybridPetrolPresentation? = null,
    val periodHevKm: Double? = null,
    val periodElecCost: Double? = null,
)

internal fun recordedElectricityCost(trips: List<TripEntity>): Double? =
    trips.mapNotNull { trip -> trip.cost?.let { it - (trip.fuelCost ?: 0.0) } }
        .takeIf { it.isNotEmpty() }
        ?.sum()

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
    private val hybridUsageRepository: HybridUsageRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DashboardUiState())
    val uiState: StateFlow<DashboardUiState> = _uiState.asStateFlow()

    private val periodBounds = MutableStateFlow(periodRange(_uiState.value.period))
    private var periodSummaryJob: Job? = null

    init {
        cleanupBadIdleDrainData()
        observeLiveData()
        observeLastTrip()
        observeRecentTrips()
        loadCurrency()
        loadInsight()
        loadPeriodSummary()
        viewModelScope.launch { loadAutoserviceFlag() }
        observeTripCounters()
        observeVehicleKind()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeVehicleKind() {
        viewModelScope.launch {
            vehicleKindMonitor.kind.collect { kind ->
                if (_uiState.value.vehicleKind == kind) return@collect
                _uiState.update {
                    it.copy(vehicleKind = kind, currentPetrol = null, recordedPetrol = null,
                        periodPetrol = null, periodHevKm = null, periodElecCost = null, fuelPricePerLiter = null)
                }
                loadPeriodSummary()
            }
        }
        viewModelScope.launch {
            vehicleKindMonitor.kind.flatMapLatest { kind ->
                if (kind == VehicleKind.HYBRID) hybridUsageRepository.observe() else flowOf(null)
            }.collect { snapshot ->
                _uiState.update { state ->
                    if (state.vehicleKind != VehicleKind.HYBRID) state else state.copy(
                        currentPetrol = snapshot?.currentDrive.livePetrolPresentation(),
                        recordedPetrol = snapshot?.recorded?.metrics?.petrolPresentation(),
                    )
                }
            }
        }
        viewModelScope.launch {
            combine(vehicleKindMonitor.kind, periodBounds) { kind, bounds -> kind to bounds }
                .flatMapLatest { (kind, bounds) ->
                    if (kind == VehicleKind.HYBRID && bounds.second != Long.MAX_VALUE) {
                        hybridUsageRepository.observe(bounds.first, bounds.second).map { bounds to it.recorded }
                    } else flowOf(bounds to null)
                }.collect { (bounds, usage) ->
                    _uiState.update { state ->
                        if (state.vehicleKind != VehicleKind.HYBRID || bounds != periodBounds.value) state
                        else state.copy(periodPetrol = usage?.metrics?.petrolPresentation())
                    }
                }
        }
    }

    fun setPeriod(period: DashboardPeriod) {
        _uiState.update { if (it.period == period) it else it.copy(period = period, periodPetrol = null) }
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
            combine(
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
            }.collect { snapshot ->
                val data = snapshot.data
                val running = snapshot.running
                val connected = snapshot.connected
                val rangeKm = snapshot.rangeKm

                _uiState.update { current ->
                    val newSoc = data?.soc ?: current.soc
                    current.copy(
                        soc = newSoc,
                        speed = data?.speed ?: current.speed,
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

    /** Observe the most recent trip from the database. */
    private fun observeLastTrip() {
        viewModelScope.launch {
            tripRepository.getLastTrip().collect { trip ->
                _uiState.update { it.copy(lastTrip = trip) }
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
        val state = _uiState.value
        val period = state.period
        val (from, until) = periodRange(period)
        if (periodBounds.value != (from to until)) {
            _uiState.update { it.copy(periodPetrol = null) }
            periodBounds.value = from to until
        }
        periodSummaryJob?.cancel()
        periodSummaryJob = viewModelScope.launch {
            // Keep the existing battery summary bounds. The factual scope stays open through
            // the end of its calendar period so newer checkpoints can enter it.
            val to = if (period == DashboardPeriod.TODAY) until - 1 else System.currentTimeMillis()
            val summary = tripRepository.getPeriodSummary(maxOf(0L, from), to)
            val avg = if (summary.totalKm > 0) summary.totalKwh / summary.totalKm * 100.0 else 0.0
            val hybrid = state.vehicleKind == VehicleKind.HYBRID
            val hybridTrips = if (hybrid) tripRepository.getTripsByDateRange(maxOf(0L, from), to).first() else null
            val electricCost = hybridTrips?.let(::recordedElectricityCost)
            val engineKm = hybridTrips?.mapNotNull { it.hevKm }?.takeIf { it.isNotEmpty() }?.sum()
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
                    totalKmToday = if (period == DashboardPeriod.TODAY) summary.totalKm else it.totalKmToday,
                    totalKwhToday = if (period == DashboardPeriod.TODAY) summary.totalKwh else it.totalKwhToday,
                    periodHevKm = engineKm,
                    periodElecCost = electricCost,
                    fuelPricePerLiter = fuelPrice,
                )
            }
        }
    }

    private fun periodRange(period: DashboardPeriod): Pair<Long, Long> {
        if (period == DashboardPeriod.ALL) return Long.MIN_VALUE to Long.MAX_VALUE
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val from = when (period) {
            DashboardPeriod.TODAY -> Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                .atStartOfDay(zone).toInstant().toEpochMilli()
            DashboardPeriod.WEEK -> CalendarPeriods.startOfWeek(now)
            DashboardPeriod.MONTH -> CalendarPeriods.startOfMonth(now)
            DashboardPeriod.YEAR -> CalendarPeriods.startOfYear(now)
            DashboardPeriod.ALL -> error("Handled above")
        }
        val date = Instant.ofEpochMilli(from).atZone(zone).toLocalDate()
        val end = when (period) {
            DashboardPeriod.TODAY -> date.plusDays(1)
            DashboardPeriod.WEEK -> date.plusWeeks(1)
            DashboardPeriod.MONTH -> date.plusMonths(1)
            DashboardPeriod.YEAR -> date.plusYears(1)
            DashboardPeriod.ALL -> error("Handled above")
        }
        return from to end.atStartOfDay(zone).toInstant().toEpochMilli()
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
                    // it doesn't show a stale "Month" selection over weekly data.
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
        viewModelScope.launch { loadAutoserviceFlag() }
    }

    private suspend fun loadAutoserviceFlag() {
        val state = runCatching { batteryStateRepository.refresh() }.getOrNull()
        if (state == null) return
        _uiState.update {
            it.copy(
                currentSoh = state.sohPercent,
                currentLifetimeKm = state.lifetimeKm,
                currentLifetimeKwh = state.lifetimeKwh,
            )
        }
    }

    private fun observeTripCounters() {
        viewModelScope.launch {
            tripCounterResets.load()
            val tariff = settingsRepository.getTripCostTariff()
            launch { collectTripCounter(1, tripCounterResets.state(1), tariff) }
            launch { collectTripCounter(2, tripCounterResets.state(2), tariff) }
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

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun collectTripCounter(n: Int, resetFlow: StateFlow<TripResetState?>, tariff: Double) {
        resetFlow.filterNotNull().flatMapLatest { reset ->
            val factual = vehicleKindMonitor.kind.flatMapLatest { kind ->
                if (kind == VehicleKind.HYBRID) hybridUsageRepository.observeTripCounter(reset) else flowOf(null)
            }
            legacyTripCounter(reset, tariff).combine(factual) { legacy, usage ->
                legacy.copy(
                    usageMetrics = usage?.usageMetrics.orEmpty(),
                    fuelCost = usage?.fuelCost,
                    fuelCostPartial = usage?.fuelCostPartial == true,
                )
            }
        }.collect { ui ->
            _uiState.update { if (n == 1) it.copy(trip1 = ui) else it.copy(trip2 = ui) }
        }
    }

    /** Re-query landed rows on each session change so the live contribution is counted once. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun legacyTripCounter(reset: TripResetState, tariff: Double) =
        TrackingService.sessionStartedAt.flatMapLatest { sessionStart ->
            combine(
                tripRepository.observeCounterStats(reset.resetTs, sessionStart ?: Long.MAX_VALUE),
                TrackingService.tripDistanceKm,
                TrackingService.tripKwhConsumed,
                TrackingService.sessionStartedAt,
                TrackingService.liveWholeSession,
            ) { stats, liveKm, liveKwh, sessionStartInner, liveWholeSession ->
                TripCounterMath.compute(stats, reset, liveKm, liveKwh, sessionStartInner,
                    liveWholeSession, System.currentTimeMillis(), tariff)
            }
        }

    /** Manual UI request only. Automatic resets still use TripCounterResets directly. */
    fun requestTripReset(n: Int) {
        require(n in 1..2) { "trip counter must be 1 or 2, was $n" }
        _uiState.update { it.copy(pendingTripReset = n, trip1Expanded = false, trip2Expanded = false) }
    }

    fun cancelTripReset() {
        _uiState.update { it.copy(pendingTripReset = null) }
    }

    /** Consume the request before launching I/O, so repeated confirmation cannot reset twice. */
    fun confirmTripReset() {
        val counter = _uiState.getAndUpdate { it.copy(pendingTripReset = null) }.pendingTripReset ?: return
        viewModelScope.launch { tripCounterResets.reset(counter) }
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
        return when {
            (delta != null && delta >= 0.090) || (temp != null && (temp < 5 || temp > 50)) -> "critical"
            (delta != null && delta >= 0.050) || (temp != null && (temp < 5 || temp > 45)) -> "warning"
            else -> "ok"
        }
    }

    private fun calculate12vStatus(voltage: Double?): String {
        if (voltage == null) return "ok"
        return when {
            voltage < 11.8 -> "critical"
            voltage < 12.4 -> "warning"
            else -> "ok"
        }
    }
}
