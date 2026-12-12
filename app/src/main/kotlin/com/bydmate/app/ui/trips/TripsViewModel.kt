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
    val selectedTripForAction: TripEntity? = null,
    val deleteConfirmTrip: TripEntity? = null,
    val currencySymbol: String = "BYN",
    val chartMetric: ChartMetric = ChartMetric.PER_100,
    val chartBars: List<ChartBar> = emptyList(),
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
class TripsViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val tripRepository: TripRepository,
    private val tripPointDao: TripPointDao,
    private val settingsRepository: SettingsRepository,
    private val vehicleKindMonitor: VehicleKindMonitor,
) : ViewModel() {

    private val _uiState = MutableStateFlow(TripsUiState())
    val uiState: StateFlow<TripsUiState> = _uiState.asStateFlow()
    private var loadJob: Job? = null
    private val localePrefs = appContext.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE)
    private val localeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == LocalePreferences.KEY_LANG) refreshLocalizedDates()
    }

    init {
        localePrefs.registerOnSharedPreferenceChangeListener(localeListener)
        viewModelScope.launch {
            val symbol = settingsRepository.getCurrencySymbol()
            val tileSource = settingsRepository.getMapTileSource()
            _uiState.update { it.copy(currencySymbol = symbol, mapTileSource = tileSource) }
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
        _uiState.update { it.copy(period = period) }
        loadTrips()
    }

    fun setFilter(filter: TripFilter) {
        _uiState.update { state ->
            val newMetric = if (filter == TripFilter.STOPS_ONLY && state.chartMetric == ChartMetric.PER_100)
                ChartMetric.KWH else state.chartMetric
            state.copy(filter = filter, chartMetric = newMetric)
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
        _uiState.update { it.copy(selectedTrip = trip, selectedTripPoints = emptyList()) }
        viewModelScope.launch {
            val points = tripPointDao.getByTripId(trip.id)
            _uiState.update { state ->
                if (state.selectedTrip?.id == trip.id) state.copy(selectedTripPoints = points)
                else state
            }
        }
    }

    fun clearSelectedTrip() {
        _uiState.update { it.copy(selectedTrip = null, selectedTripPoints = emptyList()) }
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
        _uiState.update { it.copy(chartMetric = metric, selectedBarIndex = null) }
        rebuildChart()
    }

    fun selectBar(index: Int?) {
        _uiState.update { it.copy(selectedBarIndex = index) }
    }

    private fun loadTrips() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val (from, to) = dateRangeFor(_uiState.value.period)

            tripRepository.getTripsByDateRange(from, to).collect { allTrips ->
                val currentFilter = _uiState.value.filter
                val filtered = when (currentFilter) {
                    TripFilter.ALL -> allTrips
                    TripFilter.TRIPS_ONLY -> allTrips.filter { (it.distanceKm ?: 0.0) > 0 }
                    TripFilter.STOPS_ONLY -> allTrips.filter { (it.distanceKm ?: 0.0) == 0.0 }
                }

                val months = groupIntoMonths(filtered)
                val totalKm = filtered.sumOf { it.distanceKm ?: 0.0 }
                val totalKwh = filtered.sumOf { it.kwhConsumed ?: 0.0 }
                val avgConsumption = if (totalKm > 0) totalKwh / totalKm * 100.0 else 0.0
                val totalCost = filtered.sumOf { it.cost ?: 0.0 }

                // Auto-expand first month and first day
                val autoExpandMonth = months.firstOrNull()?.yearMonth
                val autoExpandDay = months.firstOrNull()?.days?.firstOrNull()?.key

                _uiState.update { s ->
                    s.copy(
                        months = months,
                        hasTripsBeforeFilter = allTrips.isNotEmpty(),
                        trips = filtered,
                        totalKm = totalKm,
                        totalKwh = totalKwh,
                        avgConsumption = avgConsumption,
                        totalCost = totalCost,
                        expandedMonths = if (s.expandedMonths.isEmpty() && autoExpandMonth != null)
                            setOf(autoExpandMonth) else s.expandedMonths,
                        expandedDays = if (s.expandedDays.isEmpty() && autoExpandDay != null)
                            setOf(autoExpandDay) else s.expandedDays
                    )
                }
                rebuildChart()
            }
        }
    }

    private fun rebuildChart() {
        val state = _uiState.value
        val bars = buildChartBars(state.trips, state.period, state.chartMetric, state.filter)
        _uiState.update { it.copy(chartBars = bars, selectedBarIndex = null) }
    }

    private fun refreshLocalizedDates() {
        _uiState.update { state ->
            if (state.trips.isEmpty()) state
            else state.copy(
                months = groupIntoMonths(state.trips),
                chartBars = buildChartBars(state.trips, state.period, state.chartMetric, state.filter),
            )
        }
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

        val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
        val dayFmt = SimpleDateFormat(shortDatePattern(), Locale.US)
        val monthShortFmt = SimpleDateFormat("MMM", Locale.forLanguageTag(appContext.appLanguageTag()))
        val monthYearFmt = SimpleDateFormat("MM.yy", Locale.US)
        val monthKeyFmt = SimpleDateFormat("yyyy-MM", Locale.US)
        val dayKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        val effectiveMetric = if (filter == TripFilter.STOPS_ONLY && metric == ChartMetric.PER_100)
            ChartMetric.KWH else metric

        data class Group(val label: String, val sortKey: String, val trips: MutableList<TripEntity>)

        val groups = linkedMapOf<String, Group>()

        when (period) {
            TripPeriod.TODAY -> {
                for (trip in trips) {
                    val key = trip.id.toString()
                    val label = timeFmt.format(Date(trip.startTs))
                    groups[key] = Group(label, trip.startTs.toString(), mutableListOf(trip))
                }
            }
            TripPeriod.WEEK, TripPeriod.MONTH -> {
                for (trip in trips) {
                    val d = Date(trip.startTs)
                    val key = dayKeyFmt.format(d)
                    val label = dayFmt.format(d)
                    groups.getOrPut(key) { Group(label, key, mutableListOf()) }.trips.add(trip)
                }
            }
            TripPeriod.YEAR, TripPeriod.ALL -> {
                for (trip in trips) {
                    val d = Date(trip.startTs)
                    val key = monthKeyFmt.format(d)
                    val label = if (period == TripPeriod.YEAR)
                        monthShortFmt.format(d).replaceFirstChar { it.uppercase() }
                    else monthYearFmt.format(d)
                    groups.getOrPut(key) { Group(label, key, mutableListOf()) }.trips.add(trip)
                }
            }
        }

        return groups.values
            .sortedBy { it.sortKey }
            .map { group ->
                val totalKm = group.trips.sumOf { it.distanceKm ?: 0.0 }
                val totalKwh = group.trips.sumOf { it.kwhConsumed ?: 0.0 }
                val totalCost = group.trips.sumOf { it.cost ?: 0.0 }
                val value = when (effectiveMetric) {
                    ChartMetric.PER_100 -> if (totalKm > 0) totalKwh / totalKm * 100.0 else 0.0
                    ChartMetric.KWH -> totalKwh
                    ChartMetric.COST -> totalCost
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
                DayGroup(
                    date = dayDisplayFmt.format(Date(dayTrips.first().startTs)),
                    totalKm = km,
                    totalKwh = kwh,
                    avgConsumption = if (km > 0) kwh / km * 100.0 else 0.0,
                    totalCost = dayTrips.sumOf { it.cost ?: 0.0 },
                    trips = dayTrips,
                    totalLiters = sumLiters(dayTrips),
                    litersKm = litersKm(dayTrips),
                    kwhPer100 = periodKwhPer100(dayTrips),
                    key = dayKey,
                )
            }

            val km = monthTrips.sumOf { it.distanceKm ?: 0.0 }
            val kwh = monthTrips.sumOf { it.kwhConsumed ?: 0.0 }
            MonthGroup(
                yearMonth = monthKey,
                totalKm = km,
                totalKwh = kwh,
                avgConsumption = if (km > 0) kwh / km * 100.0 else 0.0,
                totalCost = monthTrips.sumOf { it.cost ?: 0.0 },
                days = days,
                totalLiters = sumLiters(monthTrips),
                litersKm = litersKm(monthTrips),
                kwhPer100 = periodKwhPer100(monthTrips),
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
