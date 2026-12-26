package com.bydmate.app.domain.yearinreview

import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.local.TripEnergySanity
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.IdleDrainEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Pure domain calculator for the 2026 Year-in-Review ("Итоги 2026") card. */
object YearInReviewCalculator {

    private const val MIN_TRIP_DISTANCE_KM = 0.1
    private const val MAX_TRIP_DISTANCE_KM = 50_000.0
    private const val MIN_CHARGE_KWH = 0.05
    private const val MAX_CHARGE_KWH = 500.0
    private const val QUALIFIED_SOH_MIN = 97.0
    private const val QUALIFIED_SOH_MAX = 100.0
    private const val FULL_CYCLES_BONUS_MIN = 5.0
    private const val COMPACT_COST_DECIMAL_LIMIT = 20.0
    private const val DMI_HIGH_EV_SHARE = 0.50
    private const val MAX_FACTS = 2

    private const val SEDAN_ECO_DEFAULT = 15.0
    private const val SEDAN_HIGH_DEFAULT = 21.5
    private const val SUV_ECO_DEFAULT = 16.5
    private const val SUV_HIGH_DEFAULT = 23.0

    internal val SEDAN_HATCH_PRESETS = setOf(
        CarPresetId.SEAL,
        CarPresetId.SEAL_06_GT,
        CarPresetId.HAN,
        CarPresetId.DOLPHIN,
        CarPresetId.SEAGULL,
        CarPresetId.QIN_PLUS,
        CarPresetId.DENZA_Z9GT,
    )

    internal val NIGHT_HOURS = setOf(22, 23, 0, 1, 2, 3, 4, 5)
    private val MORNING_PEAK_HOURS = setOf(5, 6, 7, 8)

    private val roleRules: List<Pair<YearRole, (RoleEvalContext) -> Boolean>> = listOf(
        YearRole.FIRST_MILES to { it.trips.tripCount < 10 || it.trips.totalKm < 100.0 },
        YearRole.HYBRID_TRICKSTER to {
            it.isHybrid &&
                it.trips.hasHybridSplitData &&
                it.trips.totalKm >= 500.0 &&
                it.trips.evKmShare >= 0.75
        },
        YearRole.ALL_RANGE_TANK to {
            it.isHybrid &&
                it.trips.hasHybridSplitData &&
                it.trips.totalKm >= 5_000.0 &&
                it.trips.evKmShare in 0.20..0.65 &&
                it.trips.totalFuelLiters >= 100.0
        },
        YearRole.ECO_NINJA to {
            !it.isHybrid &&
                it.trips.totalKm >= 1_000.0 &&
                it.trips.avgConsKwhPer100 > 0.0 &&
                it.trips.avgConsKwhPer100 <= it.ecoThreshold
        },
        YearRole.KILOWATT_BOSS to {
            !it.isHybrid &&
                it.trips.totalKm >= 1_000.0 &&
                it.trips.avgConsKwhPer100 >= it.highThreshold
        },
        YearRole.HIGHWAY_VOYAGER to {
            it.trips.longTripsKmShare >= 0.20 ||
                (it.trips.longestTripKm >= 300.0 && it.trips.avgSpeedKmh >= 55.0)
        },
        YearRole.NIGHT_PHANTOM to {
            it.trips.nightTrips >= 15 &&
                (it.trips.nightShare >= 0.22 || (it.trips.peakHour != null && it.trips.peakHour in NIGHT_HOURS))
        },
        YearRole.DAWN_DRIVER to { it.trips.morningTrips >= 20 && it.trips.morningShare >= 0.30 },
        YearRole.WEEKEND_KING to { it.trips.tripCount >= 15 && it.trips.weekendKmShare >= 0.45 },
        YearRole.MOBILE_LOUNGE to {
            it.idle.idleHours >= 30.0 || (it.idle.idleKwhShare >= 0.10 && it.idle.idleHours >= 15.0)
        },
        YearRole.FAST_CHARGE_HUNTER to { it.charges.chargeCount >= 10 && it.charges.dcShare >= 0.55 },
        YearRole.HOME_CHARGER_ZEN to {
            it.charges.chargeCount >= 15 && it.charges.acShare >= 0.80 && it.charges.nightAcShare >= 0.50
        },
        YearRole.CITY_SPRINTER to {
            it.trips.tripCount >= 50 &&
                it.trips.shortTripsShare >= 0.70 &&
                it.trips.avgSpeedKmh > 0.0 &&
                it.trips.avgSpeedKmh < 32.0
        },
        YearRole.NONSTOP_DRIVER to {
            it.trips.totalKm >= 15_000.0 ||
                it.trips.avgKmPerActiveMonth >= 1_800.0 ||
                it.trips.maxDayStreak >= 30
        },
    )

    private val factBuilders: List<(FactEvalContext) -> YearFact?> = listOf(
        { ctx ->
            if (ctx.isHybrid && ctx.trips.maxZeroFuelStreak >= 10) {
                YearFact.ZeroFuelStreak(ctx.trips.maxZeroFuelStreak)
            } else {
                null
            }
        },
        { ctx ->
            val soh = ctx.qualifiedSoh
            if (ctx.bonusMetric != BonusMetricKind.HIGH_SOH && soh != null && ctx.trips.totalKm >= 3_000.0) {
                YearFact.HighSohCycles(ctx.fullCycles.roundToInt().coerceAtLeast(1), soh.roundToInt())
            } else {
                null
            }
        },
        { ctx ->
            val cost = ctx.trips.costPer100Km
            if (ctx.bonusMetric != BonusMetricKind.COST_PER_100 && cost != null) {
                YearFact.CostPer100(cost, ctx.currencySymbol)
            } else {
                null
            }
        },
        { ctx ->
            if (ctx.idle.idleHours >= 10.0) YearFact.IdleClimate(ctx.idle.idleHours.roundToInt()) else null
        },
        { ctx ->
            if (ctx.charges.acCount >= 1 && ctx.charges.acShare >= 0.75 && ctx.charges.nightAcShare >= 0.50) {
                YearFact.NightHomeCharging
            } else {
                null
            }
        },
        { ctx ->
            val maxKw = ctx.charges.maxChargePowerKw
            if (maxKw != null && maxKw >= 70.0) YearFact.PeakDcPower(maxKw.roundToInt()) else null
        },
        { ctx ->
            if (ctx.trips.longestTripKm >= 120.0) {
                YearFact.LongestTrip(ctx.trips.longestTripKm.roundToInt())
            } else {
                null
            }
        },
        { ctx ->
            if (ctx.trips.maxDayStreak >= 14) YearFact.DayStreak(ctx.trips.maxDayStreak) else null
        },
        { ctx ->
            val shownInMiddle = !ctx.usesHybridLayout && ctx.middleRightMetric == MiddleRightMetric.DRIVE_HOURS
            val shownInBottom = !(ctx.usesHybridLayout && ctx.trips.evKmShare >= DMI_HIGH_EV_SHARE)
            if (!shownInMiddle && !shownInBottom && ctx.trips.totalDurationHours >= 48.0) {
                val hours = ctx.trips.totalDurationHours.roundToInt()
                val days = (ctx.trips.totalDurationHours / 24.0).roundToInt().coerceAtLeast(1)
                YearFact.DriveHoursDays(hours = hours, days = days)
            } else {
                null
            }
        },
        { ctx ->
            ctx.trips.topMonth?.let { (month, km) -> YearFact.TopMonth(month, km.roundToInt()) }
        },
        { ctx ->
            val hour = ctx.trips.peakHour
            val expressiveHour = hour != null && (hour in NIGHT_HOURS || hour in MORNING_PEAK_HOURS)
            val suppressedByMiddle = !ctx.usesHybridLayout && ctx.middleRightMetric == MiddleRightMetric.PEAK_HOUR
            if (expressiveHour && !suppressedByMiddle) {
                YearFact.PeakHour(hour)
            } else {
                null
            }
        },
        { ctx ->
            ctx.trips.topWeekday?.let { YearFact.TopWeekday(it) }
        },
        { ctx ->
            if (ctx.activeRulesCount >= 3) YearFact.ActiveRules(ctx.activeRulesCount) else null
        },
    )

    fun calculate(input: YearInReviewInput): YearInReviewSummary {
        val window = YearInReviewWindow.startMs(input.zone)..YearInReviewWindow.queryEndMs(input.nowMs, input.zone)
        val isHybrid = input.vehicleKind == VehicleKind.HYBRID

        val trips = input.trips
            .filter { it.startTs in window && it.distanceKm.isValidDistance() }
            .sortedBy { it.startTs }
        val charges = input.charges.filter { charge ->
            val kwh = charge.kwhCharged
            charge.status == "COMPLETED" &&
                charge.startTs in window &&
                kwh != null &&
                kwh.isFinite() &&
                kwh in MIN_CHARGE_KWH..MAX_CHARGE_KWH
        }
        val idleDrains = input.idleDrains.filter { it.startTs in window }

        val tripMetrics = TripMetricsAggregator.aggregate(trips, input.zone, isHybrid)
        val chargeMetrics = EnergyMetricsAggregator.aggregateCharges(charges, input.zone)
        val idleMetrics = EnergyMetricsAggregator.aggregateIdle(idleDrains, tripMetrics.totalKwh)

        val (ecoThreshold, highThreshold) = resolveThresholds(input)
        val qualifiedSoh = input.latestSohIn2026?.takeIf { it.isFinite() && it in QUALIFIED_SOH_MIN..QUALIFIED_SOH_MAX }
        val fullCycles = if (input.batteryCapacityKwh.isFinite() && input.batteryCapacityKwh > 0.0) {
            tripMetrics.totalKwh / input.batteryCapacityKwh
        } else {
            0.0
        }

        val roleCtx = RoleEvalContext(isHybrid, tripMetrics, chargeMetrics, idleMetrics, ecoThreshold, highThreshold)
        val role = roleRules.firstOrNull { (_, predicate) -> predicate(roleCtx) }?.first ?: YearRole.STEADY_FORCE
        val middleRightMetric = resolveMiddleRightMetric(chargeMetrics, tripMetrics.peakHour)
        val bonusMetric = resolveBonusMetric(qualifiedSoh, tripMetrics.costPer100Km, fullCycles)

        val factCtx = FactEvalContext(
            isHybrid = isHybrid,
            trips = tripMetrics,
            charges = chargeMetrics,
            idle = idleMetrics,
            qualifiedSoh = qualifiedSoh,
            fullCycles = fullCycles,
            middleRightMetric = middleRightMetric,
            bonusMetric = bonusMetric,
            activeRulesCount = input.activeRulesCount,
            currencySymbol = input.currencySymbol,
        )
        val facts = factBuilders.mapNotNull { it(factCtx) }.take(MAX_FACTS)
        return assembleSummary(role, factCtx, facts)
    }

    /** Formats cost per 100 km neutrally across currencies (<20 -> 2 decimals, >=20 -> integer with space groups). */
    fun formatCompactCost(
        costPer100Km: Double,
        currencySymbol: String,
        useComma: Boolean = false,
    ): String {
        val formatted = if (costPer100Km < COMPACT_COST_DECIMAL_LIMIT) {
            val raw = String.format(Locale.US, "%.2f", costPer100Km)
            if (useComma) raw.replace('.', ',') else raw
        } else {
            formatSpaceGrouped(costPer100Km.roundToLong())
        }
        return "$formatted $currencySymbol"
    }

    private fun Double?.isValidDistance(): Boolean =
        this != null && isFinite() && this > MIN_TRIP_DISTANCE_KM && this < MAX_TRIP_DISTANCE_KM

    private fun resolveThresholds(input: YearInReviewInput): Pair<Double, Double> {
        val isSedan = input.carPreset in SEDAN_HATCH_PRESETS
        val defaultEco = if (isSedan) SEDAN_ECO_DEFAULT else SUV_ECO_DEFAULT
        val defaultHigh = if (isSedan) SEDAN_HIGH_DEFAULT else SUV_HIGH_DEFAULT
        val eco = input.customGoodThreshold?.takeIf { it.isFinite() && it > 0.0 } ?: defaultEco
        val high = input.customBadThreshold?.takeIf { it.isFinite() && it > 0.0 } ?: defaultHigh
        return if (eco < high) eco to high else defaultEco to defaultHigh
    }

    private fun resolveMiddleRightMetric(charges: ChargeMetrics, peakHour: Int?): MiddleRightMetric {
        val hasTypedCharges = charges.chargeCount >= 5 && (charges.acShare > 0.0 || charges.dcShare > 0.0)
        return when {
            hasTypedCharges && charges.acShare >= charges.dcShare -> MiddleRightMetric.AC_SHARE
            hasTypedCharges -> MiddleRightMetric.DC_SHARE
            peakHour != null -> MiddleRightMetric.PEAK_HOUR
            else -> MiddleRightMetric.DRIVE_HOURS
        }
    }

    private fun resolveBonusMetric(
        qualifiedSoh: Double?,
        costPer100Km: Double?,
        fullCycles: Double,
    ): BonusMetricKind = when {
        qualifiedSoh != null -> BonusMetricKind.HIGH_SOH
        costPer100Km != null -> BonusMetricKind.COST_PER_100
        fullCycles >= FULL_CYCLES_BONUS_MIN -> BonusMetricKind.FULL_CYCLES
        else -> BonusMetricKind.TOTAL_KWH
    }

    private fun assembleSummary(
        role: YearRole,
        ctx: FactEvalContext,
        facts: List<YearFact>,
    ): YearInReviewSummary = YearInReviewSummary(
        role = role,
        palette = role.palette,
        isHybrid = ctx.isHybrid,
        tripCount = ctx.trips.tripCount,
        totalKm = ctx.trips.totalKm,
        totalKwh = ctx.trips.totalKwh,
        totalDurationHours = ctx.trips.totalDurationHours,
        activeDays = ctx.trips.activeDays,
        maxDayStreak = ctx.trips.maxDayStreak,
        avgConsKwhPer100 = ctx.trips.avgConsKwhPer100,
        bestEcoTripKwhPer100 = ctx.trips.bestEcoTripKwhPer100,
        longestTripKm = ctx.trips.longestTripKm,
        avgSpeedKmh = ctx.trips.avgSpeedKmh,
        peakHour = ctx.trips.peakHour,
        firstTripMonth = ctx.trips.firstTripMonth,
        lastTripMonth = ctx.trips.lastTripMonth,
        chargeCount = ctx.charges.chargeCount,
        acShare = ctx.charges.acShare,
        dcShare = ctx.charges.dcShare,
        nightAcShare = ctx.charges.nightAcShare,
        maxChargePowerKw = ctx.charges.maxChargePowerKw,
        idleHours = ctx.idle.idleHours,
        idleKwh = ctx.idle.idleKwh,
        qualifiedSoh = ctx.qualifiedSoh,
        costPer100Km = ctx.trips.costPer100Km,
        currencySymbol = ctx.currencySymbol,
        fullCycles = ctx.fullCycles,
        totalFuelLiters = ctx.trips.totalFuelLiters,
        totalHevKm = ctx.trips.totalHevKm,
        evKm = ctx.trips.evKm,
        evKmShare = ctx.trips.evKmShare,
        hybridLitersPer100 = ctx.trips.hybridLitersPer100,
        hybridKwhPer100 = ctx.trips.hybridKwhPer100,
        maxZeroFuelStreak = ctx.trips.maxZeroFuelStreak,
        middleRightMetric = ctx.middleRightMetric,
        bonusMetric = ctx.bonusMetric,
        facts = facts,
        hasHybridSplitData = ctx.trips.hasHybridSplitData,
    )

    private fun formatSpaceGrouped(value: Long): String {
        val raw = value.toString()
        val sign = if (raw.startsWith("-")) "-" else ""
        val digits = raw.removePrefix("-")
        if (digits.length <= 3) return raw
        return sign + buildString(digits.length + digits.length / 3) {
            for (i in digits.indices) {
                if (i > 0 && (digits.length - i) % 3 == 0) append(' ')
                append(digits[i])
            }
        }
    }
}

private fun Double?.validNonNegative(): Double? =
    if (this != null && isFinite() && this >= 0.0) this else null

private object TripMetricsAggregator {
    private const val MS_PER_HOUR = 3_600_000.0
    private const val MAX_TRIP_DURATION_MS = 72L * 3_600_000L
    private const val BEST_ECO_MIN_DISTANCE_KM = 10.0
    private const val SHORT_TRIP_MAX_KM = 12.0
    private const val LONG_TRIP_MIN_KM = 100.0
    private const val PRICED_KM_COVERAGE_MIN = 0.50
    private const val HYBRID_SPLIT_COVERAGE_MIN = 0.50

    fun aggregate(trips: List<TripEntity>, zone: ZoneId, isHybrid: Boolean): TripMetrics {
        val tripCount = trips.size
        val zonedStarts = trips.map { Instant.ofEpochMilli(it.startTs).atZone(zone) }
        val totalKm = trips.sumOf { it.distanceKm ?: 0.0 }
        val totalKwh = trips.sumOf(::validTripKwh)
        val totalDurationHours = trips.sumOf(::tripDurationHours)
        val uniqueDates = zonedStarts.map { it.toLocalDate() }.distinct().sorted()
        val activeMonths = zonedStarts.map { it.month }.distinct().size
        val buckets = collectTimeBuckets(trips, zonedStarts)
        val hybrid = aggregateHybrid(trips, totalKm, totalKwh, isHybrid)

        val shortTrips = trips.count { (it.distanceKm ?: 0.0) < SHORT_TRIP_MAX_KM }
        val longTripsKm = trips.sumOf { km ->
            val d = km.distanceKm ?: 0.0
            if (d >= LONG_TRIP_MIN_KM) d else 0.0
        }

        return TripMetrics(
            tripCount = tripCount,
            totalKm = totalKm,
            totalKwh = totalKwh,
            totalDurationHours = totalDurationHours,
            activeDays = uniqueDates.size,
            maxDayStreak = PatternMetricsAggregator.computeMaxDayStreak(uniqueDates),
            avgKmPerActiveMonth = ratio(totalKm, activeMonths.toDouble()),
            avgConsKwhPer100 = ratio(totalKwh * 100.0, totalKm),
            bestEcoTripKwhPer100 = findBestEcoTrip(trips, isHybrid),
            longestTripKm = trips.maxOfOrNull { it.distanceKm ?: 0.0 } ?: 0.0,
            avgSpeedKmh = resolveAvgSpeed(trips, totalKm, totalDurationHours),
            peakHour = PatternMetricsAggregator.findPeakHour(buckets.hourCounts, tripCount),
            firstTripMonth = zonedStarts.firstOrNull()?.month,
            lastTripMonth = zonedStarts.lastOrNull()?.month,
            nightTrips = buckets.nightTrips,
            nightShare = ratio(buckets.nightTrips.toDouble(), tripCount.toDouble()),
            morningTrips = buckets.morningTrips,
            morningShare = ratio(buckets.morningTrips.toDouble(), tripCount.toDouble()),
            weekendKmShare = ratio(buckets.weekendKm, totalKm),
            shortTripsShare = ratio(shortTrips.toDouble(), tripCount.toDouble()),
            longTripsKmShare = ratio(longTripsKm, totalKm),
            topWeekday = PatternMetricsAggregator.findTopWeekday(buckets.weekdayKm, tripCount, totalKm),
            topMonth = PatternMetricsAggregator.findTopMonth(buckets.monthKm, activeMonths),
            costPer100Km = computeCostPer100Km(trips, totalKm),
            hasHybridSplitData = hybrid.hasHybridSplitData,
            totalFuelLiters = hybrid.totalFuelLiters,
            totalHevKm = hybrid.totalHevKm,
            evKm = hybrid.evKm,
            evKmShare = hybrid.evKmShare,
            hybridLitersPer100 = hybrid.hybridLitersPer100,
            hybridKwhPer100 = hybrid.hybridKwhPer100,
            maxZeroFuelStreak = hybrid.maxZeroFuelStreak,
        )
    }

    private fun validTripKwh(trip: TripEntity): Double {
        val kwh = trip.kwhConsumed ?: return 0.0
        return if (TripEnergySanity.isPlausible(kwh, trip.distanceKm)) kwh else 0.0
    }

    private fun collectTimeBuckets(trips: List<TripEntity>, zonedStarts: List<ZonedDateTime>): TimeBuckets {
        var weekendKm = 0.0
        var nightTrips = 0
        var morningTrips = 0
        val weekdayKm = DoubleArray(DayOfWeek.entries.size)
        val monthKm = DoubleArray(Month.entries.size)
        val hourCounts = IntArray(24)

        for (i in trips.indices) {
            val km = trips[i].distanceKm ?: 0.0
            val zdt = zonedStarts[i]
            if (zdt.dayOfWeek == DayOfWeek.SATURDAY || zdt.dayOfWeek == DayOfWeek.SUNDAY) weekendKm += km
            if (zdt.hour in YearInReviewCalculator.NIGHT_HOURS) nightTrips++
            if (zdt.hour in 5..7 || (zdt.hour == 8 && zdt.minute < 30)) morningTrips++
            weekdayKm[zdt.dayOfWeek.ordinal] += km
            monthKm[zdt.month.ordinal] += km
            hourCounts[zdt.hour]++
        }
        return TimeBuckets(weekendKm, nightTrips, morningTrips, weekdayKm, monthKm, hourCounts)
    }

    private fun aggregateHybrid(
        trips: List<TripEntity>,
        totalKm: Double,
        totalKwh: Double,
        isHybrid: Boolean,
    ): HybridMetrics {
        val totals = accumulateHybridTrips(trips)
        val hasHybridSplitData = isHybrid &&
            totalKm > 0.0 &&
            totals.unmeasuredFuelKm == 0.0 &&
            totals.measuredHybridKm / totalKm >= HYBRID_SPLIT_COVERAGE_MIN
        val evKm = when {
            !isHybrid -> maxOf(0.0, totalKm - totals.totalHevKm)
            hasHybridSplitData -> totals.measuredEvKm
            else -> 0.0
        }
        val evKmShare = if (hasHybridSplitData) ratio(totals.measuredEvKm, totals.measuredHybridKm) else 0.0
        return HybridMetrics(
            hasHybridSplitData = hasHybridSplitData,
            totalFuelLiters = totals.totalFuelLiters,
            totalHevKm = totals.totalHevKm,
            evKm = evKm,
            evKmShare = evKmShare,
            hybridLitersPer100 = ratio(totals.totalFuelLiters * 100.0, totalKm),
            hybridKwhPer100 = ratio(totalKwh * 100.0, totalKm),
            maxZeroFuelStreak = if (isHybrid) PatternMetricsAggregator.computeMaxZeroFuelStreak(trips) else 0,
        )
    }

    private fun tripDurationHours(trip: TripEntity): Double {
        val end = trip.endTs ?: return 0.0
        if (end <= trip.startTs) return 0.0
        val durationMs = end - trip.startTs
        return if (durationMs <= MAX_TRIP_DURATION_MS) durationMs / MS_PER_HOUR else 0.0
    }

    private fun resolveAvgSpeed(trips: List<TripEntity>, totalKm: Double, totalDurationHours: Double): Double {
        if (totalDurationHours > 0.0) return totalKm / totalDurationHours
        val speeds = trips.mapNotNull { it.avgSpeedKmh?.takeIf { spd -> spd.isFinite() && spd > 0.0 } }
        return if (speeds.isNotEmpty()) speeds.average() else 0.0
    }

    private fun findBestEcoTrip(trips: List<TripEntity>, isHybrid: Boolean): Double? =
        trips.mapNotNull { trip ->
            val km = trip.distanceKm ?: return@mapNotNull null
            val fuelZero = !isHybrid || (trip.fuelLiters != null && trip.fuelLiters == 0.0)
            if (km < BEST_ECO_MIN_DISTANCE_KM || !fuelZero) {
                null
            } else {
                val rate = trip.kwhPer100km
                    ?: trip.kwhConsumed?.takeIf { TripEnergySanity.isPlausible(it, km) }?.let { it / km * 100.0 }
                rate?.takeIf { it.isFinite() && it > 0.0 && it <= TripEnergySanity.MAX_KWH_PER_100KM }
            }
        }.minOrNull()

    private fun computeCostPer100Km(trips: List<TripEntity>, totalKm: Double): Double? {
        if (totalKm <= 0.0) return null
        val pricedTrips = trips.filter(::isCompletelyPriced)
        val pricedCost = pricedTrips.sumOf { it.cost!! }
        val pricedKm = pricedTrips.sumOf { it.distanceKm ?: 0.0 }
        return if (pricedCost > 0.0 && pricedKm > 0.0 && pricedKm / totalKm >= PRICED_KM_COVERAGE_MIN) {
            pricedCost / pricedKm * 100.0
        } else {
            null
        }
    }

    private fun isCompletelyPriced(trip: TripEntity): Boolean {
        val cost = trip.cost
        if (cost == null || !cost.isFinite() || cost < 0.0) return false
        val fuel = trip.fuelLiters
        if (fuel != null && (!fuel.isFinite() || fuel > 0.0)) {
            val fuelCost = trip.fuelCost
            if (fuelCost == null || !fuelCost.isFinite() || fuelCost < 0.0) return false
        }
        return true
    }

    private fun ratio(numerator: Double, denominator: Double): Double =
        if (denominator > 0.0) numerator / denominator else 0.0
}

private object PatternMetricsAggregator {
    private const val TOP_WEEKDAY_MIN_TRIPS = 7
    private const val TOP_WEEKDAY_MULTIPLIER = 1.20
    private const val TOP_MONTH_MIN_ACTIVE_MONTHS = 3

    fun findPeakHour(hourCounts: IntArray, tripCount: Int): Int? {
        if (tripCount == 0) return null
        var bestHour = 0
        for (hour in 1 until hourCounts.size) {
            if (hourCounts[hour] > hourCounts[bestHour]) bestHour = hour
        }
        return bestHour
    }

    fun findTopWeekday(weekdayKm: DoubleArray, tripCount: Int, totalKm: Double): DayOfWeek? {
        if (tripCount < TOP_WEEKDAY_MIN_TRIPS || totalKm <= 0.0) return null
        var bestIdx = 0
        for (i in 1 until weekdayKm.size) {
            if (weekdayKm[i] > weekdayKm[bestIdx]) bestIdx = i
        }
        val threshold = totalKm / DayOfWeek.entries.size * TOP_WEEKDAY_MULTIPLIER
        return if (weekdayKm[bestIdx] >= threshold) DayOfWeek.entries[bestIdx] else null
    }

    fun findTopMonth(monthKm: DoubleArray, activeMonths: Int): Pair<Month, Double>? {
        if (activeMonths < TOP_MONTH_MIN_ACTIVE_MONTHS) return null
        var bestIdx = 0
        for (i in 1 until monthKm.size) {
            if (monthKm[i] > monthKm[bestIdx]) bestIdx = i
        }
        return if (monthKm[bestIdx] > 0.0) Month.entries[bestIdx] to monthKm[bestIdx] else null
    }

    fun computeMaxDayStreak(sortedDates: List<LocalDate>): Int {
        if (sortedDates.isEmpty()) return 0
        var best = 1
        var current = 1
        for (i in 1 until sortedDates.size) {
            if (sortedDates[i] == sortedDates[i - 1].plusDays(1)) {
                current++
                if (current > best) best = current
            } else {
                current = 1
            }
        }
        return best
    }

    fun computeMaxZeroFuelStreak(trips: List<TripEntity>): Int {
        var best = 0
        var current = 0
        for (trip in trips) {
            if (trip.fuelLiters != null && trip.fuelLiters == 0.0) {
                current++
                if (current > best) best = current
            } else {
                current = 0
            }
        }
        return best
    }
}

private object EnergyMetricsAggregator {
    private const val MS_PER_HOUR = 3_600_000.0
    private const val MAX_IDLE_DURATION_MS = 30L * 24L * 3_600_000L
    private const val MAX_IDLE_KWH = 500.0
    private const val MIN_CHARGE_POWER_KW = 0.001
    private const val MAX_CHARGE_POWER_KW = 1_000.0
    private val NIGHT_AC_HOURS = setOf(20, 21, 22, 23, 0, 1, 2, 3, 4, 5, 6)

    fun aggregateCharges(charges: List<ChargeEntity>, zone: ZoneId): ChargeMetrics {
        val acCharges = charges.filter { it.type.equals("AC", ignoreCase = true) }
        val dcCharges = charges.filter { it.type.equals("DC", ignoreCase = true) }
        val acKwh = acCharges.sumOf { it.kwhCharged!! }
        val dcKwh = dcCharges.sumOf { it.kwhCharged!! }
        val totalChargeKwh = charges.sumOf { it.kwhCharged!! }
        val nightAcCount = acCharges.count {
            Instant.ofEpochMilli(it.startTs).atZone(zone).hour in NIGHT_AC_HOURS
        }
        return ChargeMetrics(
            chargeCount = charges.size,
            acCount = acCharges.size,
            acShare = if (totalChargeKwh > 0.0) acKwh / totalChargeKwh else 0.0,
            dcShare = if (totalChargeKwh > 0.0) dcKwh / totalChargeKwh else 0.0,
            nightAcShare = if (acCharges.isNotEmpty()) nightAcCount.toDouble() / acCharges.size else 0.0,
            maxChargePowerKw = dcCharges
                .mapNotNull { it.maxPowerKw?.takeIf { kw -> kw.isFinite() && kw in MIN_CHARGE_POWER_KW..MAX_CHARGE_POWER_KW } }
                .maxOrNull(),
        )
    }

    fun aggregateIdle(idleDrains: List<IdleDrainEntity>, totalKwh: Double): IdleMetrics {
        val idleHours = idleDrains.sumOf { drain ->
            val end = drain.endTs
            if (end != null && end > drain.startTs) {
                val durationMs = end - drain.startTs
                if (durationMs <= MAX_IDLE_DURATION_MS) durationMs / MS_PER_HOUR else 0.0
            } else {
                0.0
            }
        }
        val idleKwh = idleDrains.sumOf { drain ->
            val kwh = drain.kwhConsumed
            if (kwh != null && kwh.isFinite() && kwh in 0.0..MAX_IDLE_KWH) kwh else 0.0
        }
        val combinedKwh = totalKwh + idleKwh
        return IdleMetrics(
            idleHours = idleHours,
            idleKwh = idleKwh,
            idleKwhShare = if (combinedKwh > 0.0) idleKwh / combinedKwh else 0.0,
        )
    }
}

private class TimeBuckets(
    val weekendKm: Double,
    val nightTrips: Int,
    val morningTrips: Int,
    val weekdayKm: DoubleArray,
    val monthKm: DoubleArray,
    val hourCounts: IntArray,
)

private data class HybridMetrics(
    val hasHybridSplitData: Boolean,
    val totalFuelLiters: Double,
    val totalHevKm: Double,
    val evKm: Double,
    val evKmShare: Double,
    val hybridLitersPer100: Double,
    val hybridKwhPer100: Double,
    val maxZeroFuelStreak: Int,
)

@Suppress("LongParameterList") // internal aggregate bundle passed between pure helpers
private data class TripMetrics(
    val tripCount: Int,
    val totalKm: Double,
    val totalKwh: Double,
    val totalDurationHours: Double,
    val activeDays: Int,
    val maxDayStreak: Int,
    val avgKmPerActiveMonth: Double,
    val avgConsKwhPer100: Double,
    val bestEcoTripKwhPer100: Double?,
    val longestTripKm: Double,
    val avgSpeedKmh: Double,
    val peakHour: Int?,
    val firstTripMonth: Month?,
    val lastTripMonth: Month?,
    val nightTrips: Int,
    val nightShare: Double,
    val morningTrips: Int,
    val morningShare: Double,
    val weekendKmShare: Double,
    val shortTripsShare: Double,
    val longTripsKmShare: Double,
    val topWeekday: DayOfWeek?,
    val topMonth: Pair<Month, Double>?,
    val costPer100Km: Double?,
    val hasHybridSplitData: Boolean,
    val totalFuelLiters: Double,
    val totalHevKm: Double,
    val evKm: Double,
    val evKmShare: Double,
    val hybridLitersPer100: Double,
    val hybridKwhPer100: Double,
    val maxZeroFuelStreak: Int,
)

private data class ChargeMetrics(
    val chargeCount: Int,
    val acCount: Int,
    val acShare: Double,
    val dcShare: Double,
    val nightAcShare: Double,
    val maxChargePowerKw: Double?,
)

private data class IdleMetrics(
    val idleHours: Double,
    val idleKwh: Double,
    val idleKwhShare: Double,
)

private data class RoleEvalContext(
    val isHybrid: Boolean,
    val trips: TripMetrics,
    val charges: ChargeMetrics,
    val idle: IdleMetrics,
    val ecoThreshold: Double,
    val highThreshold: Double,
)

@Suppress("LongParameterList") // internal context for declarative fact selection
private data class FactEvalContext(
    val isHybrid: Boolean,
    val trips: TripMetrics,
    val charges: ChargeMetrics,
    val idle: IdleMetrics,
    val qualifiedSoh: Double?,
    val fullCycles: Double,
    val middleRightMetric: MiddleRightMetric,
    val bonusMetric: BonusMetricKind,
    val activeRulesCount: Int,
    val currencySymbol: String,
) {
    val usesHybridLayout: Boolean get() = isHybrid && trips.hasHybridSplitData
}

private data class HybridTripTotals(
    val totalFuelLiters: Double,
    val totalHevKm: Double,
    val measuredHybridKm: Double,
    val measuredEvKm: Double,
    val unmeasuredFuelKm: Double,
)

private fun accumulateHybridTrips(trips: List<TripEntity>): HybridTripTotals {
    var totalFuelLiters = 0.0
    var totalHevKm = 0.0
    var measuredHybridKm = 0.0
    var measuredEvKm = 0.0
    var unmeasuredFuelKm = 0.0
    for (trip in trips) {
        val km = trip.distanceKm ?: 0.0
        val validFuel = trip.fuelLiters.validNonNegative()
        val validHev = trip.hevKm.validNonNegative()
        totalFuelLiters += validFuel ?: 0.0
        if (validHev != null || validFuel == 0.0) {
            val tripHev = (validHev ?: 0.0).coerceAtMost(km)
            totalHevKm += tripHev
            measuredEvKm += (km - tripHev).coerceAtLeast(0.0)
            measuredHybridKm += km
        } else if ((validFuel ?: 0.0) > 0.0) {
            unmeasuredFuelKm += km
        }
    }
    return HybridTripTotals(totalFuelLiters, totalHevKm, measuredHybridKm, measuredEvKm, unmeasuredFuelKm)
}
