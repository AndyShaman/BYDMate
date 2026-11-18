package com.bydmate.app.domain.usage

/** Both timestamps come from the producer; the clock supplies the current monotonic time. */
data class DrivingSample(val wallMs: Long, val monotonicMs: Long, val odometerKm: Double?, val speedKmh: Double?,
    val soc: Int?, val fuelLitres: Double?, val engineOdometerKm: Double?, val rpm: Int?,
    val outsideTemperatureC: Double?, val gunState: Int?, val ignitionOn: Boolean)

enum class WindowRejection { STALE, GAP, TIME_ROLLBACK, WALL_DISCONTINUITY, MISSING, OUT_OF_BOUNDS, COUNTER_ROLLBACK, COUNTER_JUMP, CHARGING, IGNITION_BOUNDARY, ENGINE_EVIDENCE, WINDOW_LIMIT }
data class WindowUpdate(val windows: List<DrivingUsageWindow>, val rejected: Set<WindowRejection>)

/** A process restart creates a new accumulator; candidates are intentionally never restored. */
class DrivingWindowAccumulator(private val driveId: String, private val nowMonotonicMs: () -> Long,
    private val nextId: () -> String, private val profileId: String = "") {
    private data class Candidate(val start: DrivingSample, var last: DrivingSample, var minSoc: Int, var maxSoc: Int,
        var low: Double = 0.0, var medium: Double = 0.0, var high: Double = 0.0,
        var stationaryMs: Long = 0, var movingMs: Long = 0, var movingSpeedSum: Double = 0.0, var tempSum: Double = 0.0, var tempMs: Long = 0,
        var engineActivityObserved: Boolean = false)
    private var previous: DrivingSample? = null
    private var electric: Candidate? = null
    private var petrol: Candidate? = null
    fun accept(s: DrivingSample): WindowUpdate {
        val rejected = mutableSetOf<WindowRejection>()
        val p = previous
        fun stop(reason: WindowRejection): WindowUpdate { previous = null; electric = null; petrol = null; return WindowUpdate(emptyList(), setOf(reason)) }
        if (nowMonotonicMs() - s.monotonicMs !in 0..UsagePolicy.MAX_SAMPLE_AGE_MS) return stop(WindowRejection.STALE)
        if (!s.ignitionOn) return stop(WindowRejection.IGNITION_BOUNDARY)
        if (s.gunState == null || s.odometerKm == null || s.speedKmh == null || s.soc == null || s.fuelLitres == null) return stop(WindowRejection.MISSING)
        if (s.gunState >= 2) return stop(WindowRejection.CHARGING)
        if (!s.odometerKm.isFinite() || s.odometerKm < 0 || !s.speedKmh.isFinite() || s.speedKmh !in 0.0..UsagePolicy.MAX_SPEED_KMH || s.soc !in 0..100 || !s.fuelLitres.isFinite() || s.fuelLitres < 0 || (s.engineOdometerKm != null && (!s.engineOdometerKm.isFinite() || s.engineOdometerKm < 0)) || (s.rpm != null && s.rpm !in 0..10_000)) return stop(WindowRejection.OUT_OF_BOUNDS)
        if (p != null) {
            val dt = s.monotonicMs - p.monotonicMs
            if (dt <= 0) return stop(WindowRejection.TIME_ROLLBACK)
            if (dt > UsagePolicy.MAX_GAP_MS) return stop(WindowRejection.GAP)
            if (kotlin.math.abs((s.wallMs - p.wallMs) - dt) > UsagePolicy.MAX_WALL_DISCONTINUITY_MS) return stop(WindowRejection.WALL_DISCONTINUITY)
            val distance = s.odometerKm - p.odometerKm!!
            if (distance < 0 || s.fuelLitres < p.fuelLitres!! || (s.engineOdometerKm != null && p.engineOdometerKm != null && s.engineOdometerKm < p.engineOdometerKm)) return stop(WindowRejection.COUNTER_ROLLBACK)
            if (distance > 1.0 || distance > UsagePolicy.MAX_SPEED_KMH * dt / 3_600_000 + 0.2 || s.fuelLitres - p.fuelLitres > UsagePolicy.MAX_FUEL_LITRES) return stop(WindowRejection.COUNTER_JUMP)
        }
        fun candidate(at: DrivingSample = s) = Candidate(at, at, at.soc!!, at.soc, engineActivityObserved = at.rpm != null && at.rpm > 0)
        if (petrol == null) petrol = candidate()
        if (electric == null && s.rpm == 0 && s.engineOdometerKm != null) electric = candidate()
        if (electric != null && (s.rpm != 0 || s.fuelLitres != electric!!.start.fuelLitres || s.engineOdometerKm != electric!!.start.engineOdometerKm)) {
            electric = null; rejected += WindowRejection.ENGINE_EVIDENCE
        }
        val previousPetrol = petrol
        if (p != null && previousPetrol != null) {
            val firstObservedUse = !previousPetrol.engineActivityObserved && (s.rpm?.let { it > 0 } == true || s.fuelLitres > p.fuelLitres!!)
            val noFuelUsed = p.fuelLitres == previousPetrol.start.fuelLitres
            val discharged = previousPetrol.start.soc!! - p.soc!! > UsagePolicy.MAX_SOC_ENDPOINT_DIFFERENCE
            if (firstObservedUse && noFuelUsed && discharged) petrol = candidate(p)
            if (s.rpm?.let { it > 0 } == true || s.fuelLitres > p.fuelLitres!!) petrol?.engineActivityObserved = true
        }
        val result = mutableListOf<DrivingUsageWindow>()
        fun advance(c: Candidate, source: UsageSource): Boolean {
            val dt = s.monotonicMs - c.last.monotonicMs
            val d = s.odometerKm - c.last.odometerKm!!
            when { s.speedKmh < UsagePolicy.SPEED_LOW_LIMIT -> c.low += d; s.speedKmh < UsagePolicy.SPEED_HIGH_START -> c.medium += d; else -> c.high += d }
            if (s.speedKmh == 0.0) c.stationaryMs += dt else { c.movingMs += dt; c.movingSpeedSum += s.speedKmh * dt }
            s.outsideTemperatureC?.takeIf { it.isFinite() && it in UsagePolicy.TEMPERATURE_MIN_C..UsagePolicy.TEMPERATURE_MAX_C }?.let { c.tempSum += it * dt; c.tempMs += dt }
            c.minSoc = minOf(c.minSoc, s.soc); c.maxSoc = maxOf(c.maxSoc, s.soc); c.last = s
            val km = s.odometerKm - c.start.odometerKm!!; val elapsed = s.monotonicMs - c.start.monotonicMs
            val fuel = s.fuelLitres - c.start.fuelLitres!!
            val qualifies = if (source == UsageSource.ELECTRIC) UsagePolicy.electricQualifies(km, c.start.soc!! - s.soc) else UsagePolicy.petrolQualifies(km, fuel, c.start.soc!!, s.soc, c.minSoc, c.maxSoc)
            val exceeded = if (source == UsageSource.ELECTRIC) km > UsagePolicy.MAX_ELECTRIC_KM || elapsed > UsagePolicy.MAX_ELECTRIC_MS else km > UsagePolicy.MAX_PETROL_KM || elapsed > UsagePolicy.MAX_PETROL_MS
            if (exceeded) { rejected += WindowRejection.WINDOW_LIMIT; return true }
            if (fuel > UsagePolicy.MAX_FUEL_LITRES) { rejected += WindowRejection.COUNTER_JUMP; return true }
            if (qualifies) {
                result += DrivingUsageWindow(nextId(), driveId, source, c.start.wallMs, s.wallMs, km, elapsed,
                    SpeedVector(c.low / km, c.medium / km, c.high / km), c.stationaryMs.toDouble() / elapsed,
                    if (c.tempMs >= elapsed * UsagePolicy.MIN_TEMPERATURE_COVERAGE && c.tempMs > 0) c.tempSum / c.tempMs else null,
                    c.start.soc!!, s.soc, fuel, c.minSoc, c.maxSoc, c.movingMs,
                    temperatureSumCMs = c.tempSum, temperatureMs = c.tempMs,
                    startMonotonicMs = c.start.monotonicMs, endMonotonicMs = s.monotonicMs,
                    profileId = profileId, meanMovingSpeedKmh = if (c.movingMs > 0) c.movingSpeedSum / c.movingMs else null)
                return true
            }
            return false
        }
        electric?.let { if (advance(it, UsageSource.ELECTRIC)) electric = candidate() }
        petrol?.let { if (advance(it, UsageSource.PETROL)) petrol = candidate() }
        previous = s
        return WindowUpdate(result, rejected)
    }
}
