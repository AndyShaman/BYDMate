package com.bydmate.app.domain.usage

import kotlin.math.abs

/** Initial engineering policy; these values are not vehicle specifications. */
object UsagePolicy {
    const val MAX_SAMPLE_AGE_MS = 15_000L
    const val MAX_GAP_MS = 15_000L
    const val MAX_WALL_DISCONTINUITY_MS = 30_000L
    const val MAX_SPEED_KMH = 200.0
    const val MAX_ELECTRIC_KM = 30.0
    const val MAX_ELECTRIC_MS = 60 * 60_000L
    const val MAX_PETROL_KM = 80.0
    const val MAX_PETROL_MS = 90 * 60_000L
    const val MAX_FUEL_LITRES = 60.0
    const val ELECTRIC_MIN_KM = 5.0
    const val ELECTRIC_MIN_SOC = 5
    const val PETROL_MIN_KM = 20.0
    const val PETROL_MIN_LITRES = 1.0
    const val MAX_SOC_ENDPOINT_DIFFERENCE = 1
    const val MAX_SOC_SPAN = 5
    const val MAX_HISTORY_AGE_DAYS = 90
    const val MAX_HISTORY_WINDOWS = 2000
    const val HALF_LIFE_DAYS = 14.0
    const val MATCH_SPEED_DISTANCE = 0.8
    const val MATCH_TEMPERATURE_C = 15.0
    const val HISTORICAL_INFLUENCE_CAP = 0.4
    const val MIN_HISTORICAL_INFLUENCE = 0.05
    const val SPEED_LOW_LIMIT = 50.0
    const val SPEED_HIGH_START = 90.0
    const val LOW_CLASS_FRACTION = 0.7
    const val HIGH_CLASS_FRACTION = 0.6
    const val TEMPERATURE_MIN_C = -50.0
    const val TEMPERATURE_MAX_C = 70.0
    const val MIN_TEMPERATURE_COVERAGE = 0.8
    const val AUTO_LOOKBACK_KM = 5.0
    const val AUTO_MIN_KM = 1.0
    const val AUTO_MIN_MS = 60_000L
    const val AUTO_SWITCH_KM = 2.0
    const val AUTO_EXPIRY_MS = 86_400_000L
    const val SPEED_WEIGHT_EXPONENT = 3.0
    const val STOP_WEIGHT_EXPONENT = 2.0
    const val TEMPERATURE_WEIGHT_SCALE = 10.0
    const val DISTANCE_WEIGHT_KM = 20.0
    const val MIN_HISTORY_WINDOWS = 3
    const val MIN_HISTORY_DRIVES = 2
    const val COMPARABLE_WINDOWS = 5
    const val COMPARABLE_DRIVES = 3
    const val COMPARABLE_ELECTRIC_KM = 25.0
    const val COMPARABLE_PETROL_KM = 100.0
    const val MAX_COMPARABLE_AGE_DAYS = 14
    const val MAX_VARIATION_RATIO = 1.5
    const val SHORT_CURRENT_CAP = 0.25
    const val LONG_CURRENT_CAP = 0.5
    const val CURRENT_MATCHED_KM = 10.0
    const val CAP_MAX_PASSES = 1000
    const val CAP_TOLERANCE = 1e-9
    const val EVALUATION_INTERVAL_MS = 5_000L
    const val SMOOTHING_TIME_MS = 60_000.0
    const val POLICY_VERSION = 1
    fun electricQualifies(km: Double, socDrop: Int) = km.isFinite() && km >= ELECTRIC_MIN_KM && socDrop >= ELECTRIC_MIN_SOC
    fun petrolQualifies(km: Double, litres: Double, start: Int, end: Int, min: Int, max: Int) =
        km.isFinite() && litres.isFinite() && km >= PETROL_MIN_KM && litres >= PETROL_MIN_LITRES &&
            abs(end - start) <= MAX_SOC_ENDPOINT_DIFFERENCE && max - min <= MAX_SOC_SPAN
}

enum class UsageSource { ELECTRIC, PETROL }
enum class ReadingProvenance { CONTINUOUS, TRIP_BOUNDARIES, INFERRED, MISSING }
enum class WithholdingReason { LEARNING, MISSING_CONFIGURATION, INVALID_READING, STALE_READING, DISABLED_GAUGE, INVALID_HISTORY, CAP_DID_NOT_CONVERGE }
enum class Evidence { LEARNING, LIMITED_HISTORY, COMPARABLE_DRIVING }
enum class ConditionsBasis { MATCHED, ALL_CONDITIONS }

data class SpeedVector(val low: Double, val medium: Double, val high: Double) {
    fun isValid() = listOf(low, medium, high).all { it.isFinite() && it in 0.0..1.0 } && abs(low + medium + high - 1.0) < 1e-6
    fun distance(other: SpeedVector) = abs(low - other.low) + abs(medium - other.medium) + abs(high - other.high)
}
data class PredictionConditions(val speed: SpeedVector, val stationaryFraction: Double? = null, val temperatureC: Double? = null)
data class DrivingUsageWindow(
    val id: String, val driveId: String, val source: UsageSource, val startWallMs: Long, val endWallMs: Long,
    val distanceKm: Double, val observedMs: Long, val speed: SpeedVector, val stationaryFraction: Double,
    val temperatureC: Double?, val socStart: Int, val socEnd: Int, val fuelLitres: Double,
    val minSoc: Int, val maxSoc: Int, val movingMs: Long = observedMs, val electricKwh: Double? = null,
    val energyProvenance: ReadingProvenance = ReadingProvenance.MISSING,
    val policyVersion: Int = UsagePolicy.POLICY_VERSION,
    val temperatureSumCMs: Double = 0.0, val temperatureMs: Long = 0,
    val startMonotonicMs: Long = 0, val endMonotonicMs: Long = 0,
    val profileId: String = "", val qualityFlags: Set<WindowRejection> = emptySet(), val meanMovingSpeedKmh: Double? = null, val driveCompleted: Boolean = false,
)
data class UsageSnapshot(val wallTimeMs: Long, val monotonicTimeMs: Long, val distanceKm: Double,
    val durationMs: Long, val fuel: MetricCoverage, val electricity: MetricCoverage,
    val engineDistance: MetricCoverage, val distanceKnown: Boolean = true, val distanceHasUnknown: Boolean = false,
    val durationKnown: Boolean = true, val durationHasUnknown: Boolean = false,
    val driveId: String? = null, val legId: String? = null, val observationRunId: String? = null, val generation: Long? = null, val frameRevision: Long? = null, val restoredBaseRevision: Long? = null)
data class RangeEvidence(val evidence: Evidence, val basis: ConditionsBasis, val windows: Int, val drives: Int, val coveredKm: Double)
data class RangeEstimate(val kilometres: Double?, val consumption: Double?, val evidence: RangeEvidence?, val reason: WithholdingReason?, val historicalVariationKm: ClosedFloatingPointRange<Double>? = null)

enum class SpeedClass { LOW, MIXED, HIGH }
data class AutoConditions(val speedClass: SpeedClass, val conditions: PredictionConditions)

/** Rolling observed distance, with time retained proportionally when clipping the oldest interval. */
class AutoConditionsTracker {
    private data class Segment(var km: Double, var ms: Double, val speed: Double)
    private val segments = mutableListOf<Segment>()
    private var selected: SpeedClass? = null
    private var pending: SpeedClass? = null
    private var pendingKm = 0.0
    fun add(distanceKm: Double, elapsedMs: Long, speedKmh: Double): AutoConditions? {
        require(distanceKm.isFinite() && distanceKm >= 0 && elapsedMs >= 0 && speedKmh.isFinite() && speedKmh in 0.0..200.0)
        segments += Segment(distanceKm, elapsedMs.toDouble(), speedKmh)
        var excess = segments.sumOf { it.km } - UsagePolicy.AUTO_LOOKBACK_KM
        while (excess > 0 && segments.isNotEmpty()) {
            val first = segments.first()
            if (first.km <= excess) { excess -= first.km; segments.removeAt(0) }
            else { val fraction = excess / first.km; first.km -= excess; first.ms *= 1 - fraction; excess = 0.0 }
        }
        val km = segments.sumOf { it.km }; val ms = segments.sumOf { it.ms }
        if (km < UsagePolicy.AUTO_MIN_KM || ms < UsagePolicy.AUTO_MIN_MS) return null
        val speed = SpeedVector(segments.filter { it.speed < UsagePolicy.SPEED_LOW_LIMIT }.sumOf { it.km } / km,
            segments.filter { it.speed >= UsagePolicy.SPEED_LOW_LIMIT && it.speed < UsagePolicy.SPEED_HIGH_START }.sumOf { it.km } / km,
            segments.filter { it.speed >= UsagePolicy.SPEED_HIGH_START }.sumOf { it.km } / km)
        val candidate = when { speed.low >= UsagePolicy.LOW_CLASS_FRACTION -> SpeedClass.LOW; speed.high >= UsagePolicy.HIGH_CLASS_FRACTION -> SpeedClass.HIGH; else -> SpeedClass.MIXED }
        if (selected == null) selected = candidate
        else if (selected == candidate) { pending = null; pendingKm = 0.0 }
        else {
            if (pending != candidate) { pending = candidate; pendingKm = 0.0 }
            pendingKm += distanceKm
            if (pendingKm >= UsagePolicy.AUTO_SWITCH_KM) { selected = candidate; pending = null; pendingKm = 0.0 }
        }
        val stop = segments.filter { it.speed == 0.0 }.sumOf { it.ms } / ms
        return AutoConditions(selected!!, PredictionConditions(speed, stop))
    }
}

/** Installation-local runtime state; persistence belongs to the runtime adapter. */
data class StoredAutoConditions(val installationId: String, val observedWallMs: Long, val conditions: AutoConditions) {
    fun restore(currentInstallationId: String, nowWallMs: Long): AutoConditions? =
        conditions.takeIf { installationId == currentInstallationId && nowWallMs - observedWallMs in 0..UsagePolicy.AUTO_EXPIRY_MS }
}

enum class ExplicitScenario {
    LOW, MIXED, HIGH;
    fun conditions(temperatureC: Double? = null): PredictionConditions = PredictionConditions(
        when (this) {
            LOW -> SpeedVector(1.0, 0.0, 0.0)
            MIXED -> SpeedVector(0.3, 0.5, 0.2)
            HIGH -> SpeedVector(0.0, 0.0, 1.0)
        }, temperatureC = temperatureC,
    )
}

object UsageHistoryRetention {
    fun retain(windows: List<DrivingUsageWindow>, nowWallMs: Long): List<DrivingUsageWindow> = windows
        .filter { it.endWallMs <= nowWallMs && nowWallMs - it.endWallMs <= UsagePolicy.MAX_HISTORY_AGE_DAYS * 86_400_000L }
        .sortedWith(compareByDescending<DrivingUsageWindow> { it.endWallMs }.thenBy { it.id })
        .take(UsagePolicy.MAX_HISTORY_WINDOWS)
}
