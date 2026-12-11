package com.bydmate.app.domain.yearinreview

import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.IdleDrainEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId

/** Collectible card color palette derived automatically from [YearRole]. */
enum class YearPalette {
    LIME,
    AMBER,
    CYAN,
}

/** Driver archetype for the 2026 Year-in-Review card, paired with its collectible palette. */
enum class YearRole(val palette: YearPalette) {
    FIRST_MILES(YearPalette.LIME),
    HYBRID_TRICKSTER(YearPalette.LIME),
    ALL_RANGE_TANK(YearPalette.AMBER),
    ECO_NINJA(YearPalette.LIME),
    KILOWATT_BOSS(YearPalette.AMBER),
    HIGHWAY_VOYAGER(YearPalette.AMBER),
    NIGHT_PHANTOM(YearPalette.CYAN),
    DAWN_DRIVER(YearPalette.CYAN),
    WEEKEND_KING(YearPalette.AMBER),
    MOBILE_LOUNGE(YearPalette.CYAN),
    FAST_CHARGE_HUNTER(YearPalette.CYAN),
    HOME_CHARGER_ZEN(YearPalette.LIME),
    CITY_SPRINTER(YearPalette.CYAN),
    NONSTOP_DRIVER(YearPalette.AMBER),
    STEADY_FORCE(YearPalette.LIME),
}

/** Metric displayed in the middle-right tile of the EV Year-in-Review card. */
enum class MiddleRightMetric {
    AC_SHARE,
    DC_SHARE,
    PEAK_HOUR,
    DRIVE_HOURS,
}

/** Automatic bonus metric displayed in slot 3 of the bottom triple bar. */
enum class BonusMetricKind {
    HIGH_SOH,
    COST_PER_100,
    FULL_CYCLES,
    TOTAL_KWH,
}

/** Highlight fact selected for the bottom two rows of the Year-in-Review card. */
sealed interface YearFact {
    data class DriveHoursDays(val hours: Int, val days: Int) : YearFact
    data class IdleClimate(val hours: Int) : YearFact
    data class CostPer100(val costPer100Km: Double, val currencySymbol: String) : YearFact
    data object NightHomeCharging : YearFact
    data class PeakDcPower(val maxKw: Int) : YearFact
    data class LongestTrip(val km: Int) : YearFact
    data class PeakHour(val hour: Int) : YearFact
    data class TopWeekday(val dayOfWeek: DayOfWeek) : YearFact
    data class TopMonth(val month: Month, val km: Int) : YearFact
    data class DayStreak(val days: Int) : YearFact
    data class HighSohCycles(val cycles: Int, val sohPercent: Int) : YearFact
    data class ZeroFuelStreak(val trips: Int) : YearFact
    data class ActiveRules(val count: Int) : YearFact
}

/** Calendar boundaries and seasonal visibility window for the 2026 Year-in-Review card. */
object YearInReviewWindow {
    private const val REVIEW_YEAR = 2026
    private const val NEXT_YEAR = 2027
    private const val SEASONAL_END_DAY_EXCLUSIVE = 15

    fun startMs(zone: ZoneId): Long =
        LocalDate.of(REVIEW_YEAR, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli()

    fun endCapMs(zone: ZoneId): Long =
        LocalDate.of(NEXT_YEAR, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L

    fun queryEndMs(nowMs: Long, zone: ZoneId): Long =
        minOf(nowMs, endCapMs(zone))

    fun isSeasonalWindowOpen(nowMs: Long, zone: ZoneId): Boolean {
        val seasonalEndMs = LocalDate.of(NEXT_YEAR, 1, SEASONAL_END_DAY_EXCLUSIVE)
            .atStartOfDay(zone)
            .toInstant()
            .toEpochMilli() - 1L
        return nowMs in startMs(zone)..seasonalEndMs
    }
}

/** Pure input bundle consumed by [YearInReviewCalculator.calculate]. */
@Suppress("LongParameterList") // immutable flat snapshot of Room rows and settings for pure calculation
data class YearInReviewInput(
    val trips: List<TripEntity>,
    val charges: List<ChargeEntity> = emptyList(),
    val idleDrains: List<IdleDrainEntity> = emptyList(),
    val latestSohIn2026: Double? = null,
    val vehicleKind: VehicleKind = VehicleKind.EV,
    val carPreset: CarPresetId = CarPresetId.LEOPARD_3,
    val batteryCapacityKwh: Double = 72.9,
    val customGoodThreshold: Double? = null,
    val customBadThreshold: Double? = null,
    val currencySymbol: String = "BYN",
    val activeRulesCount: Int = 0,
    val nowMs: Long = YearInReviewWindow.endCapMs(ZoneId.systemDefault()),
    val zone: ZoneId = ZoneId.systemDefault(),
)

/** Computed summary ready for rendering on the 2026 Year-in-Review card and preview UI. */
@Suppress("LongParameterList") // flat render-ready summary produced by YearInReviewCalculator
data class YearInReviewSummary(
    val role: YearRole,
    val palette: YearPalette,
    val isHybrid: Boolean,
    val tripCount: Int,
    val totalKm: Double,
    val totalKwh: Double,
    val totalDurationHours: Double,
    val activeDays: Int,
    val maxDayStreak: Int,
    val avgConsKwhPer100: Double,
    val bestEcoTripKwhPer100: Double?,
    val longestTripKm: Double,
    val avgSpeedKmh: Double,
    val peakHour: Int?,
    val firstTripMonth: Month?,
    val lastTripMonth: Month?,
    val chargeCount: Int,
    val acShare: Double,
    val dcShare: Double,
    val nightAcShare: Double,
    val maxChargePowerKw: Double?,
    val idleHours: Double,
    val idleKwh: Double,
    val qualifiedSoh: Double?,
    val costPer100Km: Double?,
    val currencySymbol: String,
    val fullCycles: Double,
    val totalFuelLiters: Double,
    val totalHevKm: Double,
    val evKm: Double,
    val evKmShare: Double,
    val hybridLitersPer100: Double,
    val hybridKwhPer100: Double,
    val maxZeroFuelStreak: Int,
    val middleRightMetric: MiddleRightMetric,
    val bonusMetric: BonusMetricKind,
    val facts: List<YearFact>,
    val hasHybridSplitData: Boolean = isHybrid && (totalHevKm > 0.0 || totalFuelLiters > 0.0 || maxZeroFuelStreak > 0),
)
