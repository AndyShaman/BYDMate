package com.bydmate.app.data.usage

import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import com.bydmate.app.domain.usage.*
import kotlin.math.abs

/** Producer clocks and counter readings from one observation; no receipt-time substitution. */
data class UsageObservationFrame(val observationRunId: String, val monotonicMs: Long, val wallMs: Long,
    val odometerKm: Double?, val fuelLitres: Double?, val electricKwh: Double?, val engineKm: Double?)
data class UsageCheckpointResult(val checkpoint: UsageCheckpointEntity, val snapshot: UsageSnapshot, val restoredBaseRevision: Long)

/** One instance per leg. Restore from a checkpoint after process death; no counter edge is bridged across instances.
 * The caller persists the returned checkpoint atomically and owns identity and concurrency management. */
class UsageCheckpointWriter(initial: UsageCheckpointEntity) {
    private val restoredBaseRevision = initial.frameRevision
    private val restoredBaseWriterId = initial.frameWriterId
    private val writerId = java.util.UUID.randomUUID().toString()
    private var cp = initial
    private var previous: UsageObservationFrame? = null
    private var lastResult: UsageCheckpointResult? = null
    private fun state(amount: Double?, km: Double?, ms: Long?, missing: Boolean, matched: Double?) =
        MetricCounterState(coverage = MetricCoverage(amount ?: 0.0, if (matched != null) km ?: 0.0 else 0.0,
            ms ?: 0, missing || (amount != null && matched == null), amountKnown = amount != null, distanceMatchedAmount = matched))
    private var fuel = state(cp.fuelKnownSubtotal, cp.fuelCoveredKm, cp.fuelCoveredMs, cp.fuelMissingInterval, cp.fuelDistanceMatchedAmount)
    private var electric = state(cp.electricKnownSubtotal, cp.electricCoveredKm, cp.electricCoveredMs, cp.electricMissingInterval, cp.electricDistanceMatchedAmount)
    private var engine = state(cp.engineDistanceAmount, cp.engineDistanceCoveredKm, cp.engineDistanceCoveredMs,
        cp.engineDistanceProvenance != "CONTINUOUS", cp.engineDistanceMatchedAmount)
    private fun valid(value: Double?) = value?.takeIf { it.isFinite() && it >= 0 }
    /** Update non-metric metadata without replacing the writer's counter state or producer clocks. */
    fun updateTemplate(template: UsageCheckpointEntity) {
        require(template.driveId == cp.driveId && template.legId == cp.legId &&
            template.installationId == cp.installationId && template.profileId == cp.profileId)
        cp = template.copy(lastProducerMs = cp.lastProducerMs, lastWallTs = cp.lastWallTs, frameRevision = cp.frameRevision, frameWriterId = cp.frameWriterId, frameBaseRevision = cp.frameBaseRevision, frameBaseWriterId = cp.frameBaseWriterId)
    }
    /** Record a fresh discontinuity without comparing producer clocks across the gap. */
    fun markDiscontinuity(template: UsageCheckpointEntity): UsageCheckpointEntity {
        updateTemplate(template)
        cp = cp.copy(frameRevision = Math.addExact(cp.frameRevision, 1), frameWriterId = writerId,
            frameBaseRevision = restoredBaseRevision, frameBaseWriterId = restoredBaseWriterId)
        previous = null
        lastResult = null
        return cp
    }
    fun observe(frame: UsageObservationFrame): UsageCheckpointResult {
        if (previous?.let { it.observationRunId == frame.observationRunId && frame.monotonicMs <= it.monotonicMs } == true) return lastResult!!
        val p = previous
        val dt = if (p == null) 0L else frame.monotonicMs - p.monotonicMs
        val continuous = p != null && p.observationRunId == frame.observationRunId && dt in 1..UsagePolicy.MAX_GAP_MS &&
            frame.wallMs >= p.wallMs && abs((frame.wallMs - p.wallMs) - dt) <= UsagePolicy.MAX_WALL_DISCONTINUITY_MS
        val start = valid(p?.odometerKm); val end = valid(frame.odometerKm)
        val distance = if (continuous && start != null && end != null) end - start else null
        val km = distance?.takeIf { it >= 0 && it <= 1.0 && it <= UsagePolicy.MAX_SPEED_KMH * dt / 3_600_000 + 0.2 }
        fun next(state: MetricCounterState, value: Double?, maxDelta: Double? = null): MetricCounterState {
            val v = valid(value)
            val delta = if (v != null && state.lastCounter != null) v - state.lastCounter else null
            val ok = continuous && (maxDelta == null || delta == null || delta <= maxDelta)
            return state.observe(v, km ?: 0.0, if (continuous) dt else 0, ok, km != null)
        }
        fuel = next(fuel, frame.fuelLitres, UsagePolicy.MAX_FUEL_LITRES)
        electric = next(electric, frame.electricKwh)
        engine = next(engine, frame.engineKm, 1.0)
        val restart = p == null && cp.lastProducerMs != null
        if (restart) { fuel = fuel.afterRestart(); electric = electric.afterRestart(); engine = engine.afterRestart()
            fuel = fuel.observe(valid(frame.fuelLitres), 0.0, 0); electric = electric.observe(valid(frame.electricKwh), 0.0, 0); engine = engine.observe(valid(frame.engineKm), 0.0, 0) }
        val distanceUnknown = cp.distanceMissingInterval || restart || (p != null && km == null)
        val durationUnknown = cp.durationMissingInterval || restart || (p != null && !continuous)
        val distanceTotal = if (km != null) (cp.distanceKnownSubtotal ?: 0.0) + km else cp.distanceKnownSubtotal
        val durationTotal = if (continuous) (cp.observedDurationMs ?: 0L) + dt else cp.observedDurationMs
        fun known(c: MetricCoverage) = c.amount.takeIf { c.amountKnown }
        cp = cp.copy(frameRevision = Math.addExact(cp.frameRevision, 1), frameWriterId = writerId, frameBaseRevision = restoredBaseRevision, frameBaseWriterId = restoredBaseWriterId, lastProducerMs = frame.monotonicMs, lastWallTs = frame.wallMs, observationRunId = frame.observationRunId,
            odometerStartKm = cp.odometerStartKm ?: end, odometerEndKm = end,
            odometerStartProvenance = if (cp.odometerStartKm == null && end != null) "OBSERVED" else cp.odometerStartProvenance,
            odometerEndProvenance = if (end != null) "OBSERVED" else "MISSING",
            distanceKnownSubtotal = distanceTotal, observedDurationMs = durationTotal,
            distanceMissingInterval = distanceUnknown, durationMissingInterval = durationUnknown,
            fuelFirstCounter = cp.fuelFirstCounter ?: valid(frame.fuelLitres), fuelLastCounter = fuel.lastCounter,
            fuelKnownSubtotal = known(fuel.coverage), fuelCoveredKm = fuel.coverage.coveredKm, fuelCoveredMs = fuel.coverage.coveredMs,
            fuelMissingInterval = fuel.coverage.hasUnknown || restart, fuelDistanceMatchedAmount = fuel.coverage.distanceMatchedAmount,
            electricFirstCounter = cp.electricFirstCounter ?: valid(frame.electricKwh), electricLastCounter = electric.lastCounter,
            electricKnownSubtotal = known(electric.coverage), electricCoveredKm = electric.coverage.coveredKm, electricCoveredMs = electric.coverage.coveredMs,
            electricMissingInterval = electric.coverage.hasUnknown || restart, electricDistanceMatchedAmount = electric.coverage.distanceMatchedAmount,
            engineDistanceStart = cp.engineDistanceStart ?: valid(frame.engineKm), engineDistanceEnd = engine.lastCounter,
            engineDistanceAmount = known(engine.coverage), engineDistanceCoveredKm = engine.coverage.coveredKm,
            engineDistanceCoveredMs = engine.coverage.coveredMs, engineDistanceMatchedAmount = engine.coverage.distanceMatchedAmount,
            engineDistanceProvenance = if (engine.coverage.hasUnknown || restart) "INFERRED" else "CONTINUOUS")
        val snapshot = UsageSnapshot(frame.wallMs, frame.monotonicMs, distanceTotal ?: 0.0, durationTotal ?: 0,
            fuel.coverage, electric.coverage, engine.coverage, distanceTotal != null, distanceUnknown, durationTotal != null, durationUnknown, cp.driveId, cp.legId, cp.observationRunId, cp.generation, cp.frameRevision, restoredBaseRevision)
        previous = frame
        return UsageCheckpointResult(cp, snapshot, restoredBaseRevision).also { lastResult = it }
    }
}
