package com.bydmate.app.ui.charges

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.domain.battery.BatteryState
import com.bydmate.app.R
import com.bydmate.app.data.charging.AutoserviceChargingDetector
import com.bydmate.app.data.local.dao.BatterySnapshotDao
import com.bydmate.app.data.local.dao.ChargeSummary
import com.bydmate.app.data.local.entity.BatterySnapshotEntity
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.repository.ChargeRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.cost.CostCalculator
import com.bydmate.app.domain.cost.TariffSchedule
import com.bydmate.app.data.repository.equivalentFullCycles
import com.bydmate.app.data.repository.fullCycleKwh
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.util.CalendarPeriods
import com.bydmate.app.util.appLocalizedContext
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject

enum class ChargesPeriod { TODAY, WEEK, MONTH, YEAR, ALL }
enum class ChargeTypeFilter { ALL, AC, DC }

data class ChargesMonthGroup(
    val yearMonth: String,
    val label: String,
    val totalKwh: Double,
    val sessionCount: Int,
    val totalCost: Double,
    val days: List<ChargesDayGroup>
)

data class ChargesDayGroup(
    val date: String,
    val label: String,
    val dayOfWeek: String,
    val totalKwh: Double,
    val sessionCount: Int,
    val totalCost: Double,
    val charges: List<ChargeEntity>
)

data class ChargesUiState(
    val period: ChargesPeriod = ChargesPeriod.MONTH,
    val typeFilter: ChargeTypeFilter = ChargeTypeFilter.ALL,
    val months: List<ChargesMonthGroup> = emptyList(),
    val expandedMonths: Set<String> = emptySet(),
    val expandedDays: Set<String> = emptySet(),
    val periodSummary: ChargeSummary = ChargeSummary(0, 0.0, 0.0),
    val currencySymbol: String = "BYN",
    val initialAutoserviceCheckDone: Boolean = false,
    val autoserviceConnected: Boolean = false,
    val autoserviceAllSentinel: Boolean = false,
    val hasLegacyCharges: Boolean = false,
    val lifetimeAcKwh: Double = 0.0,
    val lifetimeDcKwh: Double = 0.0,
    val lifetimeTotalKwh: Double = 0.0,
    val nominalCapacityKwh: Double = 72.9,
    // BMS-reported SOH as a 0..1 factor; 1.0 when unavailable or implausible (#28)
    val sohFactor: Double = 1.0,
    // Raw BMS SoH for the full-cycle divisor, as «Техника» passes it; fullCycleCapacityKwh
    // alone decides whether it is usable (#224)
    val sohPercent: Float? = null,
    val sohSeries: List<Float> = emptyList(),
    /** Odometer at the first and the last SoH point, for the chart's km axis. */
    val sohOdometerRange: Pair<Double, Double>? = null,
    /** Lowest confirmed 12 V per day, oldest first, the last [V12_DAYS] days that have one. */
    val v12DailySeries: List<Float> = emptyList(),
    val v12DateRange: Pair<Long, Long>? = null,
    val capacitySeries: List<Float> = emptyList(),
    // BMS lifetime from autoservice — distinct from sum across our charge rows
    val bmsLifetimeKm: Double? = null,
    val bmsLifetimeKwh: Double? = null,
    /** Last positive BMS counter remembered; the cycles use it while the live read is empty. */
    val bmsLifetimeKwhLastKnown: Double? = null,
    // Snapshot dynamics (collected at vehicle wake-up; populated by Phase 5 write-path)
    val cellDeltaSeries: List<Float> = emptyList(),
    val batTempSeries: List<Float> = emptyList(),
    val selectedChargeForAction: ChargeEntity? = null,
    val editingCharge: ChargeEntity? = null,
    val deleteConfirmCharge: ChargeEntity? = null,
    /** Tariff periods, so the edit dialog prices a backdated session by the right rate. */
    val tariffSchedule: TariffSchedule = TariffSchedule(emptyList()),
) {
    /** SOC→kWh conversions use the aged capacity, not the nominal one (#28). */
    val effectiveCapacityKwh: Double get() = nominalCapacityKwh * sohFactor

    /**
     * Full pack cycles, from the BMS lifetime counter when the car reports one and from our own
     * charging sum otherwise — the same source the «Техника» screen divides, so the two screens
     * cannot disagree. Derived rather than stored: the BMS read and the database sum land in
     * this state from two independent coroutines, and whichever arrives last must be counted.
     */
    val equivCycles: Double
        get() {
            val bms = bmsLifetimeKwh?.takeIf { it >= BatteryState.MIN_COUNTER_KWH } ?: bmsLifetimeKwhLastKnown
            return fullCycleKwh(bms, lifetimeTotalKwh)
                ?.let {
                    equivalentFullCycles(
                        it, nominalCapacityKwh,
                        sohPercent = sohPercent,
                        lifetimeSource = bms != null && bms > 0.0,
                    )
                } ?: 0.0
        }
}

/** Days of daily 12 V minimums the «Зарядки» chart shows. */
private const val V12_DAYS = 60

/** The SoH range a BMS reading is trusted in (DailyBatteryRules.validBmsSoh). */
private const val SOH_CHART_MIN = 50.0
private const val SOH_CHART_MAX = 100.0

@HiltViewModel
class ChargesViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val chargeRepository: ChargeRepository,
    private val batterySnapshotDao: BatterySnapshotDao,
    private val settingsRepository: SettingsRepository,
    private val batteryStateRepository: BatteryStateRepository,
    private val costCalculator: CostCalculator
) : ViewModel() {

    private val _uiState = MutableStateFlow(ChargesUiState())
    val uiState: StateFlow<ChargesUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            val symbol = settingsRepository.getCurrencySymbol()
            val nominal = settingsRepository.getBatteryCapacity()
            val schedule = costCalculator.schedule()
            _uiState.update {
                it.copy(
                    currencySymbol = symbol,
                    nominalCapacityKwh = nominal,
                    tariffSchedule = schedule,
                )
            }
        }
        loadAutoserviceState()
        loadAll()
        loadLifetimeStats()
        loadHealthSeries()
    }

    fun setPeriod(period: ChargesPeriod) {
        _uiState.update {
            it.copy(period = period, expandedMonths = emptySet(), expandedDays = emptySet())
        }
        loadAll(period = period)
    }

    fun setTypeFilter(filter: ChargeTypeFilter) {
        _uiState.update {
            it.copy(typeFilter = filter, expandedMonths = emptySet(), expandedDays = emptySet())
        }
        loadAll(typeFilter = filter)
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

    private fun loadAll(
        period: ChargesPeriod = _uiState.value.period,
        typeFilter: ChargeTypeFilter = _uiState.value.typeFilter
    ) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val (from, to) = dateRangeFor(period)

            chargeRepository.getChargesByDateRange(from, to).collect { rawCharges ->
                val nonEmpty = rawCharges.filter { (it.kwhCharged ?: 0.0) >= 0.05 }
                val filtered = when (typeFilter) {
                    ChargeTypeFilter.ALL -> nonEmpty
                    // gunState is the raw autoservice value and on Leopard 3 returns
                    // sentinel -10011 (FID_GUN_CONNECT_STATE closed). Filter by `type`
                    // which the classifier resolves correctly (gun→observed power→heuristic).
                    ChargeTypeFilter.AC -> nonEmpty.filter { it.type == "AC" }
                    ChargeTypeFilter.DC -> nonEmpty.filter { it.type == "DC" }
                }

                val months = groupChargesByMonthDay(filtered)

                val periodSummary = ChargeSummary(
                    sessionCount = filtered.size,
                    totalKwh = filtered.sumOf { it.kwhCharged ?: 0.0 },
                    totalCost = filtered.sumOf { it.cost ?: 0.0 }
                )

                val autoExpandMonth = months.firstOrNull()?.yearMonth
                val autoExpandDay = months.firstOrNull()?.days?.firstOrNull()?.date

                _uiState.update { s ->
                    s.copy(
                        months = months,
                        periodSummary = periodSummary,
                        expandedMonths = if (s.expandedMonths.isEmpty() && autoExpandMonth != null)
                            setOf(autoExpandMonth) else s.expandedMonths,
                        expandedDays = if (s.expandedDays.isEmpty() && autoExpandDay != null)
                            setOf(autoExpandDay) else s.expandedDays
                    )
                }
            }
        }
    }

    internal fun groupChargesByMonthDay(charges: List<ChargeEntity>): List<ChargesMonthGroup> {
        // @ApplicationContext is not localized — use the app-selected language so
        // weekday/month headers and today/yesterday labels match the app's locale.
        val ctx = appContext.appLocalizedContext()
        val appLocale = ctx.resources.configuration.locales[0]
        val monthKeyFmt = SimpleDateFormat("yyyy-MM", Locale.US)
        val dayKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val dayOfWeekFmt = SimpleDateFormat("EEE", appLocale)
        val monthLabelFmt = SimpleDateFormat("LLLL yyyy", appLocale)

        val todayCal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val todayKey = dayKeyFmt.format(todayCal.time)
        val yesterdayCal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, -1)
        }
        val yesterdayKey = dayKeyFmt.format(yesterdayCal.time)

        val monthMap = linkedMapOf<String, MutableList<ChargeEntity>>()
        for (charge in charges) {
            val key = monthKeyFmt.format(Date(charge.startTs))
            monthMap.getOrPut(key) { mutableListOf() }.add(charge)
        }

        return monthMap.entries
            .sortedByDescending { it.key }
            .map { (monthKey, monthCharges) ->
                val dayMap = linkedMapOf<String, MutableList<ChargeEntity>>()
                for (charge in monthCharges) {
                    val dk = dayKeyFmt.format(Date(charge.startTs))
                    dayMap.getOrPut(dk) { mutableListOf() }.add(charge)
                }

                val days = dayMap.entries
                    .sortedByDescending { it.key }
                    .map { (dayKey, dayCharges) ->
                        val dow = dayOfWeekFmt.format(Date(dayCharges.first().startTs))
                        val dayLabel = when (dayKey) {
                            todayKey -> ctx.getString(R.string.charges_day_today, dow)
                            yesterdayKey -> ctx.getString(R.string.charges_day_yesterday)
                            else -> {
                                val ddMmm = SimpleDateFormat("dd MMM", appLocale).format(Date(dayCharges.first().startTs))
                                "$ddMmm ($dow)"
                            }
                        }
                        ChargesDayGroup(
                            date = dayKey,
                            label = dayLabel,
                            dayOfWeek = dow,
                            totalKwh = dayCharges.sumOf { it.kwhCharged ?: 0.0 },
                            sessionCount = dayCharges.size,
                            totalCost = dayCharges.sumOf { it.cost ?: 0.0 },
                            charges = dayCharges
                        )
                    }

                val firstTs = monthCharges.first().startTs
                ChargesMonthGroup(
                    yearMonth = monthKey,
                    label = monthLabelFmt.format(Date(firstTs)).replaceFirstChar { it.uppercase() },
                    totalKwh = monthCharges.sumOf { it.kwhCharged ?: 0.0 },
                    sessionCount = monthCharges.size,
                    totalCost = monthCharges.sumOf { it.cost ?: 0.0 },
                    days = days
                )
            }
    }

    private fun loadAutoserviceState() {
        viewModelScope.launch {
            // Phase 1: fast read from Room — no Binder probe yet.
            // Setting initialAutoserviceCheckDone = true immediately suppresses the
            // OnboardingEmptyState flash that was visible during the ~1-2 s Binder probe.
            val legacyExists = chargeRepository.hasLegacyCharges()
            _uiState.update {
                it.copy(
                    hasLegacyCharges = legacyExists,
                    initialAutoserviceCheckDone = true,
                )
            }

            // Phase 2: slow Binder probe — updates connection / sentinel / BMS lifetime fields.
            val disconnectedDefault = com.bydmate.app.domain.battery.BatteryState(
                socNow = null, sohPercent = null,
                lifetimeKm = null, lifetimeKwh = null, autoserviceAvailable = false
            )
            val state = runCatching { batteryStateRepository.refresh() }
                .getOrDefault(disconnectedDefault)

            val connected = state.autoserviceAvailable
            val allSentinel = connected &&
                    state.socNow == null && state.lifetimeKm == null && state.lifetimeKwh == null

            _uiState.update {
                it.copy(
                    autoserviceConnected = connected,
                    autoserviceAllSentinel = allSentinel,
                    bmsLifetimeKm = state.lifetimeKm?.toDouble(),
                    bmsLifetimeKwh = state.lifetimeKwh?.toDouble(),
                    bmsLifetimeKwhLastKnown = state.lifetimeKwhLastKnown?.toDouble(),
                    sohFactor = state.sohPercent?.toDouble()
                        ?.takeIf { soh -> soh in AutoserviceChargingDetector.SOH_SANITY_MIN..100.0 }
                        ?.div(100.0) ?: 1.0,
                    sohPercent = state.sohPercent?.toFloat(),
                )
            }
        }
    }

    private fun loadLifetimeStats() {
        viewModelScope.launch {
            val stats = runCatching { chargeRepository.getLifetimeStats() }.getOrNull()
                ?: return@launch
            _uiState.update {
                it.copy(
                    lifetimeAcKwh = stats.acKwh,
                    lifetimeDcKwh = stats.dcKwh,
                    lifetimeTotalKwh = stats.totalKwhAdded,
                )
            }
        }
    }

    private fun loadHealthSeries() {
        viewModelScope.launch {
            batterySnapshotDao.getAll().collect { raw -> publishHealthSeries(raw.reversed()) }
        }
    }

    private fun publishHealthSeries(snapshots: List<BatterySnapshotEntity>) {
        val sohPoints = sohPoints(snapshots)
        val soh = sohPoints.mapNotNull { it.sohPercent?.toFloat() }
        // The axis labels belong to the edge points; one without an odometer leaves the axis unlabelled.
        val firstOdo = sohPoints.firstOrNull()?.odometerKm
        val lastOdo = sohPoints.lastOrNull()?.odometerKm
        val v12Days = snapshots
            .filter { it.voltage12v != null }
            .groupBy { dayKey(it.timestamp) }
            .toSortedMap()
            .values
            .map { day -> day.minBy { it.voltage12v ?: Double.MAX_VALUE } }
            .takeLast(V12_DAYS)
        val cap = snapshots.mapNotNull { it.calculatedCapacityKwh?.toFloat() }
        val cellDelta = snapshots.mapNotNull { it.cellDeltaV?.toFloat() }
        val batTemp = snapshots.mapNotNull { it.batTempAvg?.toFloat() }
        _uiState.update {
            it.copy(
                sohSeries = soh,
                sohOdometerRange = if (firstOdo != null && lastOdo != null) firstOdo to lastOdo else null,
                v12DailySeries = v12Days.mapNotNull { it.voltage12v?.toFloat() },
                v12DateRange = if (v12Days.isNotEmpty()) v12Days.first().timestamp to v12Days.last().timestamp else null,
                capacitySeries = cap,
                cellDeltaSeries = cellDelta,
                batTempSeries = batTemp,
            )
        }
    }

    /**
     * BMS SoH points, oldest first: one per day, plus every change within a day, so the daily
     * rows of a steady SoH do not flood the chart while a real step stays visible.
     */
    private fun sohPoints(oldestFirst: List<BatterySnapshotEntity>): List<BatterySnapshotEntity> {
        val out = mutableListOf<BatterySnapshotEntity>()
        for (row in oldestFirst.filter { it.sohPercent?.let { soh -> soh in SOH_CHART_MIN..SOH_CHART_MAX } == true }) {
            val prev = out.lastOrNull()
            if (prev == null || prev.sohPercent != row.sohPercent || dayKey(prev.timestamp) != dayKey(row.timestamp)) out += row
        }
        return out
    }

    private fun dayKey(ts: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ts))

    private fun dateRangeFor(period: ChargesPeriod): Pair<Long, Long> {
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance()
        return when (period) {
            ChargesPeriod.TODAY -> {
                cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0)
                cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
                cal.timeInMillis to now
            }
            ChargesPeriod.WEEK -> CalendarPeriods.startOfWeek(now) to now
            ChargesPeriod.MONTH -> CalendarPeriods.startOfMonth(now) to now
            ChargesPeriod.YEAR -> CalendarPeriods.startOfYear(now) to now
            ChargesPeriod.ALL -> 0L to now
        }
    }

    fun onLongPressCharge(charge: ChargeEntity) {
        _uiState.update { it.copy(selectedChargeForAction = charge) }
    }

    fun onDismissActionSheet() {
        _uiState.update { it.copy(selectedChargeForAction = null) }
    }

    fun onEditCharge() {
        _uiState.update { it.copy(editingCharge = it.selectedChargeForAction, selectedChargeForAction = null) }
    }

    fun onDismissEdit() {
        _uiState.update { it.copy(editingCharge = null) }
    }

    fun onCreateNewCharge() {
        val now = System.currentTimeMillis()
        val draft = ChargeEntity(
            id = 0L,
            startTs = now,
            endTs = now + 3_600_000L,
            type = "AC",
            gunState = 2,
            detectionSource = "manual",
        )
        _uiState.update { it.copy(editingCharge = draft) }
    }

    fun onSaveEdit(updated: ChargeEntity) {
        viewModelScope.launch {
            // Moving a session to another date changes the pack price on both sides of the
            // move, so the re-pricing has to start at the earlier of the two dates.
            val previousStart = chargeRepository.getChargeById(updated.id)?.startTs
            if (updated.id == 0L) {
                chargeRepository.insertCharge(updated)
            } else {
                chargeRepository.updateCharge(updated)
            }
            // A meter reading changes what a kWh in the pack cost, so every trip after this
            // session has to be re-priced when the `charges` rule is in force.
            costCalculator.recalculate(minOf(updated.startTs, previousStart ?: updated.startTs), Long.MAX_VALUE)
            _uiState.update { it.copy(editingCharge = null) }
            loadAll()
            loadLifetimeStats()
        }
    }

    fun onConfirmDeletePrompt() {
        _uiState.update { it.copy(deleteConfirmCharge = it.selectedChargeForAction, selectedChargeForAction = null) }
    }

    fun onDismissDeleteConfirm() {
        _uiState.update { it.copy(deleteConfirmCharge = null) }
    }

    fun onConfirmDelete() {
        viewModelScope.launch {
            val charge = _uiState.value.deleteConfirmCharge ?: return@launch
            chargeRepository.deleteCharge(charge)
            // The `charges` rule prices trips from the weighted average of the sessions before
            // them, so removing a session changes the price of every later trip — the same
            // re-pricing the edit path does.
            costCalculator.recalculate(charge.startTs, Long.MAX_VALUE)
            _uiState.update { it.copy(deleteConfirmCharge = null) }
            loadAll()
            loadLifetimeStats()
        }
    }
}
