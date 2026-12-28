package com.bydmate.app.ui.trips

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripPointEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.R
import com.bydmate.app.util.CalendarPeriods
import com.bydmate.app.util.appLanguageTag
import com.bydmate.app.util.appLocalizedContext
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.osmdroid.util.GeoPoint
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject

enum class TripPeriod { TODAY, WEEK, MONTH, YEAR, ALL }
enum class TripFilter { ALL, TRIPS_ONLY, STOPS_ONLY }

enum class ChartMetric { PER_100, KWH, COST }

data class ChartBar(
    val label: String,      // "08.04", "Мар", "09:36"
    val value: Double,      // metric value
    val tripCount: Int      // number of trips in this bar
)

data class MonthGroup(
    val yearMonth: String,     // "2026-03"
    val totalKm: Double,
    val totalKwh: Double,
    val avgConsumption: Double,
    val totalCost: Double,
    val days: List<DayGroup>,
    /** DM-i: litres of the month's trips, null when no trip carries a litre figure. */
    val totalLiters: Double? = null,
    /** DM-i: km of the month's trips that know their litres. */
    val litersKm: Double? = null,
    /** DM-i: period kWh/100, null when no trip in the month has a kWh reading (#458). */
    val kwhPer100: Double? = null,
)

data class DayGroup(
    val date: String,          // locale short date, e.g. "30.03" or "03.30"
    val totalKm: Double,
    val totalKwh: Double,
    val avgConsumption: Double,
    val totalCost: Double,
    val trips: List<TripEntity>,
    val totalLiters: Double? = null,
    val litersKm: Double? = null,
    val kwhPer100: Double? = null,
    val key: String = date,    // locale-independent ISO day key, e.g. "2026-12-05"
)

/** Precomputed off-main data for [TripDetailDialog], ready to render without main-thread stalls. */
class PreparedTripDetail(
    val tripId: Long,
    val tileSource: String,
    val scrubData: ScrubData?,
    val geoPoints: List<GeoPoint>,
    val movingTimeMs: Long?,
    val maxSpeedKmh: Double,
)

data class TripsUiState(
    val period: TripPeriod = TripPeriod.WEEK,
    val filter: TripFilter = TripFilter.ALL,
    val months: List<MonthGroup> = emptyList(),
    // True while the period itself has trips but the active type filter hides all of them.
    val hasTripsBeforeFilter: Boolean = false,
    val expandedMonths: Set<String> = emptySet(),
    val expandedDays: Set<String> = emptySet(),
    val selectedTrip: TripEntity? = null,
    val selectedTripPoints: List<TripPointEntity> = emptyList(),
    val selectedTripDetail: PreparedTripDetail? = null,
    val selectedTripForAction: TripEntity? = null,
    val deleteConfirmTrip: TripEntity? = null,
    val currencySymbol: String = "BYN",
    val chartMetric: ChartMetric = ChartMetric.PER_100,
    val chartBars: List<ChartBar> = emptyList(),
    /** Metric used to calculate [chartBars], or null while a newer chart is being computed. */
    val chartBarsMetric: ChartMetric? = ChartMetric.PER_100,
    val selectedBarIndex: Int? = null,
    // Legacy compat
    val trips: List<TripEntity> = emptyList(),
    val totalKm: Double = 0.0,
    val totalKwh: Double = 0.0,
    val avgConsumption: Double = 0.0,
    val totalCost: Double = 0.0,
    val mapTileSource: String = SettingsRepository.DEFAULT_MAP_TILE_SOURCE,
    val vehicleKind: VehicleKind = VehicleKind.UNKNOWN,
)

@HiltViewModel
class TripsViewModel @Suppress("LongParameterList") constructor(
    private val appContext: Context,
    private val tripRepository: TripRepository,
    private val tripPointDao: TripPointDao,
    private val settingsRepository: SettingsRepository,
    private val vehicleKindMonitor: VehicleKindMonitor,
    private val computeDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default,
) : ViewModel() {

    @Inject constructor(
        @ApplicationContext appContext: Context,
        tripRepository: TripRepository,
        tripPointDao: TripPointDao,
        settingsRepository: SettingsRepository,
        vehicleKindMonitor: VehicleKindMonitor,
    ) : this(
        appContext = appContext,
        tripRepository = tripRepository,
        tripPointDao = tripPointDao,
        settingsRepository = settingsRepository,
        vehicleKindMonitor = vehicleKindMonitor,
        computeDispatcher = kotlinx.coroutines.Dispatchers.Default,
    )

    private val _uiState = MutableStateFlow(TripsUiState())
    val uiState: StateFlow<TripsUiState> = _uiState.asStateFlow()
    private var loadJob: Job? = null
    private var chartJob: Job? = null
    private var localeJob: Job? = null
    private var selectTripJob: Job? = null
    // True while loadTrips() has not yet emitted trips for the active period/filter;
    // prevents setChartMetric() from rebuilding bars out of the previous query's trips.
    private var awaitingTripsLoad: Boolean = false
    private val chartRevision = java.util.concurrent.atomic.AtomicLong(0L)
    private val localeRevision = java.util.concurrent.atomic.AtomicLong(0L)
    private val localePrefs = appContext.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE)
    private val localeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == LocalePreferences.KEY_LANG) refreshLocalizedDates()
    }

    init {
        localePrefs.registerOnSharedPreferenceChangeListener(localeListener)
        viewModelScope.launch {
            val symbol = settingsRepository.getCurrencySymbol()
            val tileSource = settingsRepository.getMapTileSource()
            _uiState.update { it.copy(currencySymbol = symbol) }
            updateMapTileSource(tileSource)
        }
        loadTrips()
        viewModelScope.launch {
            vehicleKindMonitor.kind.collect { kind -> _uiState.update { it.copy(vehicleKind = kind) } }
        }
    }

    override fun onCleared() {
        localePrefs.unregisterOnSharedPreferenceChangeListener(localeListener)
        super.onCleared()
    }

    fun setPeriod(period: TripPeriod) {
        chartRevision.incrementAndGet()
        _uiState.update { it.copy(period = period, chartBarsMetric = null, selectedBarIndex = null) }
        loadTrips()
    }

    fun setFilter(filter: TripFilter) {
        chartRevision.incrementAndGet()
        _uiState.update { state ->
            val newMetric = if (filter == TripFilter.STOPS_ONLY && state.chartMetric == ChartMetric.PER_100)
                ChartMetric.KWH else state.chartMetric
            state.copy(filter = filter, chartMetric = newMetric, chartBarsMetric = null, selectedBarIndex = null)
        }
        loadTrips()
    }

    fun toggleMonth(yearMonth: String) {
        _uiState.update { state ->
            val expanded = state.expandedMonths.toMutableSet()
            if (yearMonth in expanded) expanded.remove(yearMonth) else expanded.add(yearMonth)
            state.copy(expandedMonths = expanded)
        }
    }

    fun toggleDay(date: String) {
        _uiState.update { state ->
            val expanded = state.expandedDays.toMutableSet()
            if (date in expanded) expanded.remove(date) else expanded.add(date)
            state.copy(expandedDays = expanded)
        }
    }

    fun selectTrip(trip: TripEntity) {
        selectTripJob?.cancel()
        _uiState.update {
            it.copy(
                selectedTrip = trip,
                selectedTripPoints = emptyList(),
                selectedTripDetail = null,
            )
        }
        selectTripJob = viewModelScope.launch {
            val points = tripPointDao.getByTripId(trip.id)
            val tileSource = settingsRepository.getMapTileSource()
            val prepared = kotlinx.coroutines.withContext(computeDispatcher) {
                buildPreparedTripDetail(trip, points, tileSource)
            }
            _uiState.update { state ->
                if (state.selectedTrip?.id == trip.id) {
                    state.copy(
                        mapTileSource = tileSource,
                        selectedTripPoints = points,
                        selectedTripDetail = prepared,
                    )
                } else {
                    state
                }
            }
        }
    }

    fun clearSelectedTrip() {
        selectTripJob?.cancel()
        _uiState.update {
            it.copy(
                selectedTrip = null,
                selectedTripPoints = emptyList(),
                selectedTripDetail = null,
            )
        }
    }

    internal fun updateMapTileSource(tileSource: String) {
        var rebuildTarget: Pair<TripEntity, List<TripPointEntity>>? = null
        var existingDetail: PreparedTripDetail? = null
        _uiState.update { state ->
            val detail = state.selectedTripDetail
            if (state.selectedTrip != null && detail != null && detail.tileSource != tileSource) {
                rebuildTarget = state.selectedTrip to state.selectedTripPoints
                existingDetail = detail
            }
            state.copy(mapTileSource = tileSource)
        }
        rebuildTarget?.let { (trip, points) ->
            selectTripJob?.cancel()
            selectTripJob = viewModelScope.launch {
                val rebuilt = kotlinx.coroutines.withContext(computeDispatcher) {
                    val prev = existingDetail
                    if (prev != null && prev.tripId == trip.id) {
                        PreparedTripDetail(
                            tripId = trip.id,
                            tileSource = tileSource,
                            scrubData = prev.scrubData,
                            geoPoints = if (points.size >= 2) buildTripGeoPoints(points, tileSource) else emptyList(),
                            movingTimeMs = prev.movingTimeMs,
                            maxSpeedKmh = prev.maxSpeedKmh,
                        )
                    } else {
                        buildPreparedTripDetail(trip, points, tileSource)
                    }
                }
                _uiState.update { state ->
                    if (state.selectedTrip?.id == trip.id && state.mapTileSource == tileSource) {
                        state.copy(selectedTripDetail = rebuilt)
                    } else {
                        state
                    }
                }
            }
        }
    }

    fun onLongPressTrip(trip: TripEntity) {
        _uiState.update { it.copy(selectedTripForAction = trip) }
    }

    fun onDismissActionSheet() {
        _uiState.update { it.copy(selectedTripForAction = null) }
    }

    fun onConfirmDeletePrompt() {
        _uiState.update { it.copy(deleteConfirmTrip = it.selectedTripForAction, selectedTripForAction = null) }
    }

    fun onDismissDeleteConfirm() {
        _uiState.update { it.copy(deleteConfirmTrip = null) }
    }

    fun onConfirmDelete() {
        viewModelScope.launch {
            val trip = _uiState.value.deleteConfirmTrip ?: return@launch
            tripRepository.deleteTrip(trip)
            _uiState.update { it.copy(deleteConfirmTrip = null) }
        }
    }

    fun setChartMetric(metric: ChartMetric) {
        chartRevision.incrementAndGet()
        _uiState.update { it.copy(chartMetric = metric, chartBarsMetric = null, selectedBarIndex = null) }
        rebuildChart()
    }

    fun selectBar(index: Int?) {
        _uiState.update { it.copy(selectedBarIndex = index) }
    }

    private fun loadTrips() {
        loadJob?.cancel()
        chartJob?.cancel()
        localeJob?.cancel()
        awaitingTripsLoad = true
        loadJob = viewModelScope.launch {
            val period = _uiState.value.period
            val (from, to) = dateRangeFor(period)

            tripRepository.getTripsByDateRange(from, to).collect { allTrips ->
                chartJob?.cancel()
                localeJob?.cancel()
                val stateSnap = _uiState.value
                val chartRevBefore = chartRevision.get()
                val localeRevBefore = localeRevision.get()
                val computed = kotlinx.coroutines.withContext(computeDispatcher) {
                    val filtered = filterTripsByType(allTrips, stateSnap.filter)
                    val months = groupIntoMonths(filtered)
                    val bars = buildChartBars(filtered, period, stateSnap.chartMetric, stateSnap.filter)
                    buildComputedTripsState(filtered, months, bars, stateSnap.chartMetric)
                }

                val localeStale = localeRevision.get() != localeRevBefore
                val chartStale = localeStale || chartRevision.get() != chartRevBefore
                _uiState.update { applyComputedTripsState(it, computed, allTrips.isNotEmpty(), chartStale) }
                awaitingTripsLoad = false
                if (localeStale) {
                    refreshLocalizedDates()
                } else if (chartStale) {
                    rebuildChart()
                }
            }
        }
    }

    private fun rebuildChart() {
        chartJob?.cancel()
        val rev = chartRevision.incrementAndGet()
        if (awaitingTripsLoad) return
        val state = _uiState.value
        chartJob = viewModelScope.launch {
            val bars = kotlinx.coroutines.withContext(computeDispatcher) {
                buildChartBars(state.trips, state.period, state.chartMetric, state.filter)
            }
            if (chartRevision.get() == rev) {
                _uiState.update {
                    it.copy(chartBars = bars, chartBarsMetric = state.chartMetric, selectedBarIndex = null)
                }
            }
        }
    }

    private fun refreshLocalizedDates() {
        localeJob?.cancel()
        val locRev = localeRevision.incrementAndGet()
        val state = _uiState.value
        if (awaitingTripsLoad || state.trips.isEmpty()) return
        // Reformat list months on its own job so setChartMetric() never cancels locale refresh,
        // and trigger rebuildChart() so bar labels always match both the latest locale and metric.
        localeJob = viewModelScope.launch {
            val months = kotlinx.coroutines.withContext(computeDispatcher) {
                groupIntoMonths(state.trips)
            }
            if (localeRevision.get() == locRev) {
                _uiState.update { it.copy(months = months) }
            }
        }
        rebuildChart()
    }

    /**
     * Short date pattern for the trip rows and the WEEK/MONTH chart labels. Resolved through
     * the app-selected language, not the system locale: a head unit in Chinese must read
     * `12.05`, while the app's other languages keep `05.12` (#513).
     */
    private fun shortDatePattern(): String =
        appContext.appLocalizedContext().getString(R.string.trip_row_date_pattern)

    private fun buildChartBars(
        trips: List<TripEntity>,
        period: TripPeriod,
        metric: ChartMetric,
        filter: TripFilter
    ): List<ChartBar> {
        if (trips.isEmpty()) return emptyList()

        val effectiveMetric = if (filter == TripFilter.STOPS_ONLY && metric == ChartMetric.PER_100)
            ChartMetric.KWH else metric

        data class Group(val label: String, val sortKey: String, val trips: MutableList<TripEntity>)

        val groups = linkedMapOf<String, Group>()

        when (period) {
            TripPeriod.TODAY -> {
                val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
                for (trip in trips) {
                    val key = trip.id.toString()
                    val label = timeFmt.format(Date(trip.startTs))
                    groups[key] = Group(label, trip.startTs.toString(), mutableListOf(trip))
                }
            }
            TripPeriod.WEEK, TripPeriod.MONTH -> {
                val dayFmt = SimpleDateFormat(shortDatePattern(), Locale.US)
                val dayKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                for (trip in trips) {
                    val d = Date(trip.startTs)
                    val key = dayKeyFmt.format(d)
                    val label = dayFmt.format(d)
                    groups.getOrPut(key) { Group(label, key, mutableListOf()) }.trips.add(trip)
                }
            }
            TripPeriod.YEAR, TripPeriod.ALL -> {
                val monthKeyFmt = SimpleDateFormat("yyyy-MM", Locale.US)
                val labelFmt = if (period == TripPeriod.YEAR) {
                    SimpleDateFormat("MMM", Locale.forLanguageTag(appContext.appLanguageTag()))
                } else {
                    SimpleDateFormat("MM.yy", Locale.US)
                }
                for (trip in trips) {
                    val d = Date(trip.startTs)
                    val key = monthKeyFmt.format(d)
                    val label = if (period == TripPeriod.YEAR) {
                        labelFmt.format(d).replaceFirstChar { it.uppercase() }
                    } else {
                        labelFmt.format(d)
                    }
                    groups.getOrPut(key) { Group(label, key, mutableListOf()) }.trips.add(trip)
                }
            }
        }

        return groups.values
            .sortedBy { it.sortKey }
            .map { group ->
                val value = when (effectiveMetric) {
                    ChartMetric.PER_100 -> periodKwhPer100(group.trips) ?: 0.0
                    ChartMetric.KWH -> group.trips.sumOf { it.kwhConsumed ?: 0.0 }
                    ChartMetric.COST -> group.trips.sumOf { it.cost ?: 0.0 }
                }
                ChartBar(
                    label = group.label,
                    value = value,
                    tripCount = group.trips.size
                )
            }
    }

    private fun groupIntoMonths(trips: List<TripEntity>): List<MonthGroup> {
        val monthKeyFmt = SimpleDateFormat("yyyy-MM", Locale.US)
        val dayKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val dayDisplayFmt = SimpleDateFormat(shortDatePattern(), Locale.US)
        // Weekday / month labels are formatted in the UI layer (DayHeader / MonthHeader)
        // from the trip timestamps, so they recompose on an in-place language switch.

        val monthMap = linkedMapOf<String, MutableList<TripEntity>>()
        for (trip in trips) {
            val key = monthKeyFmt.format(Date(trip.startTs))
            monthMap.getOrPut(key) { mutableListOf() }.add(trip)
        }

        return monthMap.map { (monthKey, monthTrips) ->
            val dayMap = linkedMapOf<String, MutableList<TripEntity>>()
            for (trip in monthTrips) {
                val dayKey = dayKeyFmt.format(Date(trip.startTs))
                dayMap.getOrPut(dayKey) { mutableListOf() }.add(trip)
            }

            val days = dayMap.map { (dayKey, dayTrips) ->
                val km = dayTrips.sumOf { it.distanceKm ?: 0.0 }
                val kwh = dayTrips.sumOf { it.kwhConsumed ?: 0.0 }
                val kwhPer100 = periodKwhPer100(dayTrips)
                DayGroup(
                    date = dayDisplayFmt.format(Date(dayTrips.first().startTs)),
                    totalKm = km,
                    totalKwh = kwh,
                    avgConsumption = kwhPer100 ?: 0.0,
                    totalCost = dayTrips.sumOf { it.cost ?: 0.0 },
                    trips = dayTrips,
                    totalLiters = sumLiters(dayTrips),
                    litersKm = litersKm(dayTrips),
                    kwhPer100 = kwhPer100,
                    key = dayKey,
                )
            }

            val km = monthTrips.sumOf { it.distanceKm ?: 0.0 }
            val kwh = monthTrips.sumOf { it.kwhConsumed ?: 0.0 }
            val kwhPer100 = periodKwhPer100(monthTrips)
            MonthGroup(
                yearMonth = monthKey,
                totalKm = km,
                totalKwh = kwh,
                avgConsumption = kwhPer100 ?: 0.0,
                totalCost = monthTrips.sumOf { it.cost ?: 0.0 },
                days = days,
                totalLiters = sumLiters(monthTrips),
                litersKm = litersKm(monthTrips),
                kwhPer100 = kwhPer100,
            )
        }
    }

    private fun dateRangeFor(period: TripPeriod): Pair<Long, Long> {
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance()
        return when (period) {
            TripPeriod.TODAY -> {
                cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0)
                cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
                cal.timeInMillis to now
            }
            TripPeriod.WEEK -> CalendarPeriods.startOfWeek(now) to now
            TripPeriod.MONTH -> CalendarPeriods.startOfMonth(now) to now
            TripPeriod.YEAR -> CalendarPeriods.startOfYear(now) to now
            TripPeriod.ALL -> 0L to now
        }
    }
}

/**
 * Empty-list text for the trip list. TODAY/WEEK are calendar based, so right after midnight
 * or Monday there are genuinely no finished trips yet, even if the current one is running.
 * Only applies when the period itself is empty; if a type filter hides an otherwise
 * non-empty period, the generic "no data" text stays.
 */
fun emptyTripsStringRes(period: TripPeriod, hasTripsBeforeFilter: Boolean): Int {
    if (hasTripsBeforeFilter) return R.string.trips_empty
    return when (period) {
        TripPeriod.TODAY -> R.string.trips_empty_today
        TripPeriod.WEEK -> R.string.trips_empty_week
        TripPeriod.MONTH, TripPeriod.YEAR, TripPeriod.ALL -> R.string.trips_empty
    }
}

private data class ComputedTripsState(
    val months: List<MonthGroup>,
    val filtered: List<TripEntity>,
    val totalKm: Double,
    val totalKwh: Double,
    val avgConsumption: Double,
    val totalCost: Double,
    val chartBars: List<ChartBar>,
    val chartMetric: ChartMetric,
    val autoExpandMonth: String?,
    val autoExpandDay: String?,
)

private fun filterTripsByType(allTrips: List<TripEntity>, filter: TripFilter): List<TripEntity> =
    when (filter) {
        TripFilter.ALL -> allTrips
        TripFilter.TRIPS_ONLY -> allTrips.filter { (it.distanceKm ?: 0.0) > 0 }
        TripFilter.STOPS_ONLY -> allTrips.filter { it.distanceKm != null && it.distanceKm <= 0.0 }
    }

private fun buildComputedTripsState(
    filtered: List<TripEntity>,
    months: List<MonthGroup>,
    bars: List<ChartBar>,
    chartMetric: ChartMetric,
): ComputedTripsState = ComputedTripsState(
    months = months,
    filtered = filtered,
    totalKm = filtered.sumOf { it.distanceKm ?: 0.0 },
    totalKwh = filtered.sumOf { it.kwhConsumed ?: 0.0 },
    avgConsumption = periodKwhPer100(filtered) ?: 0.0,
    totalCost = filtered.sumOf { it.cost ?: 0.0 },
    chartBars = bars,
    chartMetric = chartMetric,
    autoExpandMonth = months.firstOrNull()?.yearMonth,
    autoExpandDay = months.firstOrNull()?.days?.firstOrNull()?.key,
)

private fun applyComputedTripsState(
    s: TripsUiState,
    computed: ComputedTripsState,
    hasTripsBeforeFilter: Boolean,
    chartStale: Boolean,
): TripsUiState = s.copy(
    months = computed.months,
    hasTripsBeforeFilter = hasTripsBeforeFilter,
    trips = computed.filtered,
    totalKm = computed.totalKm,
    totalKwh = computed.totalKwh,
    avgConsumption = computed.avgConsumption,
    totalCost = computed.totalCost,
    chartBars = if (chartStale) s.chartBars else computed.chartBars,
    chartBarsMetric = if (chartStale) null else computed.chartMetric,
    selectedBarIndex = if (chartStale) s.selectedBarIndex else null,
    expandedMonths = if (s.expandedMonths.isEmpty() && computed.autoExpandMonth != null)
        setOf(computed.autoExpandMonth) else s.expandedMonths,
    expandedDays = if (s.expandedDays.isEmpty() && computed.autoExpandDay != null)
        setOf(computed.autoExpandDay) else s.expandedDays,
)

private fun buildPreparedTripDetail(
    trip: TripEntity,
    points: List<TripPointEntity>,
    tileSource: String,
): PreparedTripDetail {
    val scrub = if (points.size >= 2) ScrubData(points) else null
    val geoPoints = if (points.size >= 2) buildTripGeoPoints(points, tileSource) else emptyList()
    val moving = TripDetailStats.movingTimeMs(points, trip.startTs, trip.endTs)
    val maxSpeed = scrub?.maxSpeedIndex?.let { points[it].speedKmh ?: 0.0 }
        ?: points.maxOfOrNull { it.speedKmh ?: 0.0 }
        ?: 0.0
    return PreparedTripDetail(
        tripId = trip.id,
        tileSource = tileSource,
        scrubData = scrub,
        geoPoints = geoPoints,
        movingTimeMs = moving,
        maxSpeedKmh = maxSpeed,
    )
}
