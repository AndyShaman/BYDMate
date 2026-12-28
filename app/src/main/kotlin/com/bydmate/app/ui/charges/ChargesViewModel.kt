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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.zone.ZoneRules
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

/** Maximum points kept for mini health line charts after extrema-preserving decimation. */
internal const val MAX_CHART_POINTS = 180

/** The SoH range a BMS reading is trusted in (DailyBatteryRules.validBmsSoh). */
private const val SOH_CHART_MIN = 50.0
private const val SOH_CHART_MAX = 100.0

private const val SECONDS_PER_DAY = 86_400L
private const val MILLIS_PER_SECOND = 1_000L

/**
 * Local calendar epoch day for [ts] in [zone], matching `LocalDate.ofInstant(ts, zone).toEpochDay()`
 * without allocating `SimpleDateFormat` or `LocalDate` objects per snapshot.
 */
internal fun epochDay(ts: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
    ZoneOffsetCache(zone.rules).epochDay(ts)

/**
 * Caches the current half-open constant-offset interval `[T_k, T_{k+1})` from [ZoneRules] so
 * scanning thousands of timestamps in a single timezone pays at most 1-3 rule lookups total
 * instead of allocating an [Instant] per timestamp, while staying exact across DST boundaries.
 */
internal class ZoneOffsetCache(private val rules: ZoneRules) {
    private var validFromSec: Long = Long.MAX_VALUE
    private var validUntilSec: Long = Long.MIN_VALUE
    private var cachedOffsetSec: Int = 0

    init {
        if (rules.isFixedOffset) {
            cachedOffsetSec = rules.getOffset(Instant.EPOCH).totalSeconds
            validFromSec = Long.MIN_VALUE
            validUntilSec = Long.MAX_VALUE
        }
    }

    fun epochDay(tsMs: Long): Long {
        val epochSec = Math.floorDiv(tsMs, MILLIS_PER_SECOND)
        val offsetSec = if (epochSec in validFromSec until validUntilSec) {
            cachedOffsetSec
        } else {
            refreshWindow(epochSec)
        }
        return Math.floorDiv(epochSec + offsetSec, SECONDS_PER_DAY)
    }

    private fun refreshWindow(epochSec: Long): Int {
        val inst = Instant.ofEpochSecond(epochSec)
        val offset = rules.getOffset(inst).totalSeconds
        val prev = rules.previousTransition(Instant.ofEpochSecond(epochSec + 1L))
        val next = rules.nextTransition(inst)
        validFromSec = prev?.toEpochSecond() ?: Long.MIN_VALUE
        validUntilSec = next?.toEpochSecond() ?: Long.MAX_VALUE
        cachedOffsetSec = offset
        return offset
    }
}

/**
 * Decimates [series] to at most [maxPoints] values while preserving the first point,
 * the last point, and each bucket's local minimum and maximum in chronological order.
 */
internal fun decimateSeries(series: List<Float>, maxPoints: Int = MAX_CHART_POINTS): List<Float> {
    if (maxPoints <= 0 || series.isEmpty()) return emptyList()
    if (series.size <= maxPoints) return series
    val array = FloatArray(series.size) { series[it] }
    return decimateFloatArray(array, array.size, maxPoints)
}

private fun decimateFloatArray(
    series: FloatArray,
    size: Int,
    maxPoints: Int = MAX_CHART_POINTS,
): List<Float> {
    if (maxPoints <= 0 || size <= 0) return emptyList()
    if (size <= maxPoints) return List(size) { series[it] }
    if (maxPoints < 4) return decimateTinyArray(series, size, maxPoints)

    val interiorCount = size - 2
    val bucketCount = (maxPoints - 2) / 2
    val out = ArrayList<Float>(maxPoints)
    out.add(series[0])
    for (b in 0 until bucketCount) {
        val start = 1 + ((b.toLong() * interiorCount) / bucketCount).toInt()
        val end = 1 + (((b + 1L) * interiorCount) / bucketCount).toInt()
        if (start < end) {
            appendBucketExtrema(series, start, end, out)
        }
    }
    out.add(series[size - 1])
    return out
}

private fun decimateTinyArray(series: FloatArray, size: Int, maxPoints: Int): List<Float> = when (maxPoints) {
    1 -> listOf(series[0])
    2 -> listOf(series[0], series[size - 1])
    else -> listOf(series[0], series[size / 2], series[size - 1])
}

private fun appendBucketExtrema(series: FloatArray, start: Int, end: Int, out: MutableList<Float>) {
    var minIdx = start
    var maxIdx = start
    var minVal = series[start]
    var maxVal = series[start]
    for (i in (start + 1) until end) {
        val v = series[i]
        if (v < minVal) {
            minVal = v
            minIdx = i
        }
        if (v > maxVal) {
            maxVal = v
            maxIdx = i
        }
    }
    when {
        minIdx == maxIdx -> out.add(minVal)
        minIdx < maxIdx -> {
            out.add(minVal)
            out.add(maxVal)
        }
        else -> {
            out.add(maxVal)
            out.add(minVal)
        }
    }
}

private data class ComputedHealthSeries(
    val sohSeries: List<Float>,
    val sohOdometerRange: Pair<Double, Double>?,
    val v12DailySeries: List<Float>,
    val v12DateRange: Pair<Long, Long>?,
    val capacitySeries: List<Float>,
    val cellDeltaSeries: List<Float>,
    val batTempSeries: List<Float>,
)

private object HealthSeriesAggregator {
    fun compute(snapshots: List<BatterySnapshotEntity>): ComputedHealthSeries {
        val offsetCache = ZoneOffsetCache(ZoneId.systemDefault().rules)
        val count = snapshots.size
        val sohBuf = FloatArray(count)
        val capBuf = FloatArray(count)
        val deltaBuf = FloatArray(count)
        val tempBuf = FloatArray(count)
        var capCount = 0
        var deltaCount = 0
        var tempCount = 0
        val sohTrack = SohTracker(sohBuf)
        val v12Track = DailyMinV12Tracker()

        for (row in snapshots) {
            val day = resolveSnapshotDay(row, offsetCache)
            sohTrack.accept(row, day)
            v12Track.accept(row, day)
            row.calculatedCapacityKwh?.let { capBuf[capCount++] = it.toFloat() }
            row.cellDeltaV?.let { deltaBuf[deltaCount++] = it.toFloat() }
            row.batTempAvg?.let { tempBuf[tempCount++] = it.toFloat() }
        }

        val v12Days = v12Track.recentDays()
        return ComputedHealthSeries(
            sohSeries = decimateFloatArray(sohBuf, sohTrack.size),
            sohOdometerRange = sohTrack.odometerRange(),
            v12DailySeries = v12Days.mapNotNull { it.voltage12v?.toFloat() },
            v12DateRange = if (v12Days.isNotEmpty()) v12Days.first().timestamp to v12Days.last().timestamp else null,
            capacitySeries = decimateFloatArray(capBuf, capCount),
            cellDeltaSeries = decimateFloatArray(deltaBuf, deltaCount),
            batTempSeries = decimateFloatArray(tempBuf, tempCount),
        )
    }

    private fun resolveSnapshotDay(
        row: BatterySnapshotEntity,
        offsetCache: ZoneOffsetCache,
    ): Long {
        val needsDay = row.voltage12v != null ||
            (row.sohPercent != null && row.sohPercent in SOH_CHART_MIN..SOH_CHART_MAX)
        return if (needsDay) offsetCache.epochDay(row.timestamp) else Long.MIN_VALUE
    }

    private class DailyMinV12Tracker {
        private val orderedDays = ArrayList<BatterySnapshotEntity>(64)
        private var orderedDayKeys = LongArray(64)
        private var outOfOrderMap: HashMap<Long, BatterySnapshotEntity>? = null
        private var lastDay: Long = Long.MIN_VALUE
        private var lastMin: Double = Double.MAX_VALUE

        fun accept(row: BatterySnapshotEntity, day: Long) {
            val v12 = row.voltage12v ?: return
            val map = outOfOrderMap
            if (map != null) {
                acceptOutOfOrder(map, row, day, v12)
                return
            }
            when {
                day == lastDay -> {
                    if (v12 < lastMin) {
                        lastMin = v12
                        orderedDays[orderedDays.lastIndex] = row
                    }
                }
                day > lastDay -> appendOrdered(day, row, v12)
                else -> switchToMapFallback(row, day, v12)
            }
        }

        private fun appendOrdered(day: Long, row: BatterySnapshotEntity, v12: Double) {
            val idx = orderedDays.size
            if (idx == orderedDayKeys.size) {
                orderedDayKeys = orderedDayKeys.copyOf(orderedDayKeys.size * 2)
            }
            orderedDayKeys[idx] = day
            orderedDays.add(row)
            lastDay = day
            lastMin = v12
        }

        private fun switchToMapFallback(row: BatterySnapshotEntity, day: Long, v12: Double) {
            val fallback = HashMap<Long, BatterySnapshotEntity>(orderedDays.size * 2 + 1)
            for (i in orderedDays.indices) {
                fallback[orderedDayKeys[i]] = orderedDays[i]
            }
            outOfOrderMap = fallback
            acceptOutOfOrder(fallback, row, day, v12)
        }

        private fun acceptOutOfOrder(
            map: HashMap<Long, BatterySnapshotEntity>,
            row: BatterySnapshotEntity,
            day: Long,
            v12: Double,
        ) {
            val existing = map[day]
            if (existing == null || v12 < (existing.voltage12v ?: Double.MAX_VALUE)) {
                map[day] = row
            }
        }

        fun recentDays(): List<BatterySnapshotEntity> {
            val map = outOfOrderMap
            if (map == null) {
                val startIdx = (orderedDays.size - V12_DAYS).coerceAtLeast(0)
                return if (startIdx == 0) orderedDays else orderedDays.subList(startIdx, orderedDays.size)
            }
            val sorted = map.entries.sortedBy { it.key }
            val startIdx = (sorted.size - V12_DAYS).coerceAtLeast(0)
            return List(sorted.size - startIdx) { idx -> sorted[startIdx + idx].value }
        }
    }

    private class SohTracker(private val buffer: FloatArray) {
        var size: Int = 0
            private set
        private var first: BatterySnapshotEntity? = null
        private var last: BatterySnapshotEntity? = null
        private var prevValue: Double? = null
        private var prevDay: Long = Long.MIN_VALUE

        fun accept(row: BatterySnapshotEntity, day: Long) {
            val sohVal = row.sohPercent ?: return
            if (sohVal !in SOH_CHART_MIN..SOH_CHART_MAX) return
            if (prevValue == null || prevValue != sohVal || prevDay != day) {
                buffer[size++] = sohVal.toFloat()
                if (first == null) first = row
                last = row
                prevValue = sohVal
                prevDay = day
            }
        }

        fun odometerRange(): Pair<Double, Double>? {
            val lo = first?.odometerKm
            val hi = last?.odometerKm
            return if (lo != null && hi != null) lo to hi else null
        }
    }
}

private class MonthBucketBuilder(
    val yearMonth: Int,
    val yearMonthKey: String,
    val firstTs: Long,
) {
    val days = ArrayList<ChargesDayGroup>()
    var totalKwh: Double = 0.0
    var sessionCount: Int = 0
    var totalCost: Double = 0.0

    fun addDay(dayGroup: ChargesDayGroup) {
        days.add(dayGroup)
        totalKwh += dayGroup.totalKwh
        sessionCount += dayGroup.sessionCount
        totalCost += dayGroup.totalCost
    }

    fun build(monthLabelFmt: SimpleDateFormat, reusableDate: Date): ChargesMonthGroup {
        reusableDate.time = firstTs
        return ChargesMonthGroup(
            yearMonth = yearMonthKey,
            label = monthLabelFmt.format(reusableDate).replaceFirstChar { it.uppercase() },
            totalKwh = totalKwh,
            sessionCount = sessionCount,
            totalCost = totalCost,
            days = days,
        )
    }
}

@HiltViewModel
class ChargesViewModel @Suppress("LongParameterList") constructor(
    private val appContext: Context,
    private val chargeRepository: ChargeRepository,
    private val batterySnapshotDao: BatterySnapshotDao,
    private val settingsRepository: SettingsRepository,
    private val batteryStateRepository: BatteryStateRepository,
    private val costCalculator: CostCalculator,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    @Inject constructor(
        @ApplicationContext appContext: Context,
        chargeRepository: ChargeRepository,
        batterySnapshotDao: BatterySnapshotDao,
        settingsRepository: SettingsRepository,
        batteryStateRepository: BatteryStateRepository,
        costCalculator: CostCalculator,
    ) : this(
        appContext = appContext,
        chargeRepository = chargeRepository,
        batterySnapshotDao = batterySnapshotDao,
        settingsRepository = settingsRepository,
        batteryStateRepository = batteryStateRepository,
        costCalculator = costCalculator,
        computeDispatcher = Dispatchers.Default,
    )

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
                val (months, periodSummary) = withContext(computeDispatcher) {
                    val nonEmpty = rawCharges.filter { (it.kwhCharged ?: 0.0) >= 0.05 }
                    val filtered = when (typeFilter) {
                        ChargeTypeFilter.ALL -> nonEmpty
                        // gunState is the raw autoservice value and on Leopard 3 returns
                        // sentinel -10011 (FID_GUN_CONNECT_STATE closed). Filter by `type`
                        // which the classifier resolves correctly (gun→observed power→heuristic).
                        ChargeTypeFilter.AC -> nonEmpty.filter { it.type == "AC" }
                        ChargeTypeFilter.DC -> nonEmpty.filter { it.type == "DC" }
                    }

                    val grouped = groupChargesByMonthDay(filtered)
                    val summary = ChargeSummary(
                        sessionCount = filtered.size,
                        totalKwh = filtered.sumOf { it.kwhCharged ?: 0.0 },
                        totalCost = filtered.sumOf { it.cost ?: 0.0 }
                    )
                    grouped to summary
                }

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
        if (charges.isEmpty()) return emptyList()
        // @ApplicationContext is not localized — use the app-selected language so
        // weekday/month headers and today/yesterday labels match the app's locale.
        val ctx = appContext.appLocalizedContext()
        val appLocale = ctx.resources.configuration.locales[0]
        val dayOfWeekFmt = SimpleDateFormat("EEE", appLocale)
        val dayLabelFmt = SimpleDateFormat("dd MMM", appLocale)
        val monthLabelFmt = SimpleDateFormat("LLLL yyyy", appLocale)

        val offsetCache = ZoneOffsetCache(ZoneId.systemDefault().rules)
        val todayDay = offsetCache.epochDay(System.currentTimeMillis())
        val yesterdayDay = todayDay - 1L

        val dayBuckets = HashMap<Long, MutableList<ChargeEntity>>()
        for (charge in charges) {
            val day = offsetCache.epochDay(charge.startTs)
            dayBuckets.getOrPut(day) { ArrayList(2) }.add(charge)
        }

        val sortedDays = dayBuckets.entries.sortedByDescending { it.key }
        val reusableDate = Date(0L)
        val monthGroups = ArrayList<ChargesMonthGroup>()
        var currentMonth: MonthBucketBuilder? = null

        for ((day, dayCharges) in sortedDays) {
            val ld = LocalDate.ofEpochDay(day)
            val ym = ld.year * 100 + ld.monthValue
            if (currentMonth == null || currentMonth.yearMonth != ym) {
                currentMonth?.let { monthGroups.add(it.build(monthLabelFmt, reusableDate)) }
                val monthKey = "${ld.year}-${ld.monthValue.toString().padStart(2, '0')}"
                currentMonth = MonthBucketBuilder(ym, monthKey, dayCharges.first().startTs)
            }

            reusableDate.time = dayCharges.first().startTs
            val dow = dayOfWeekFmt.format(reusableDate)
            val dayLabel = when (day) {
                todayDay -> ctx.getString(R.string.charges_day_today, dow)
                yesterdayDay -> ctx.getString(R.string.charges_day_yesterday)
                else -> "${dayLabelFmt.format(reusableDate)} ($dow)"
            }
            val dayGroup = ChargesDayGroup(
                date = ld.toString(),
                label = dayLabel,
                dayOfWeek = dow,
                totalKwh = dayCharges.sumOf { it.kwhCharged ?: 0.0 },
                sessionCount = dayCharges.size,
                totalCost = dayCharges.sumOf { it.cost ?: 0.0 },
                charges = dayCharges,
            )
            currentMonth.addDay(dayGroup)
        }
        currentMonth?.let { monthGroups.add(it.build(monthLabelFmt, reusableDate)) }
        return monthGroups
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
            batterySnapshotDao.getAll().collect { raw ->
                val computed = withContext(computeDispatcher) {
                    HealthSeriesAggregator.compute(raw.reversed())
                }
                applyHealthSeries(computed)
            }
        }
    }

    internal fun publishHealthSeries(snapshots: List<BatterySnapshotEntity>) {
        applyHealthSeries(HealthSeriesAggregator.compute(snapshots))
    }

    private fun applyHealthSeries(computed: ComputedHealthSeries) {
        _uiState.update {
            it.copy(
                sohSeries = computed.sohSeries,
                sohOdometerRange = computed.sohOdometerRange,
                v12DailySeries = computed.v12DailySeries,
                v12DateRange = computed.v12DateRange,
                capacitySeries = computed.capacitySeries,
                cellDeltaSeries = computed.cellDeltaSeries,
                batTempSeries = computed.batTempSeries,
            )
        }
    }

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
