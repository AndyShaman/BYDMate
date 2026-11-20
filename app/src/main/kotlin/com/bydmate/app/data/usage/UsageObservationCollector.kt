package com.bydmate.app.data.usage

import com.bydmate.app.diagnostics.DiagnosticSummary
import com.bydmate.app.diagnostics.expandedSession
import com.bydmate.app.diagnostics.submitHybridCount
import com.bydmate.app.diagnostics.DiagnosticLogCapture
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.domain.usage.*
import java.util.UUID
import kotlin.math.abs

data class UsageDiagnostics(val runId: String, val freshRpmCount: Int = 0, val freshFuelCount: Int = 0, val freshSocCount: Int = 0, val freshHevCount: Int = 0, val samplingGapCount: Int = 0, val rejectionCounts: Map<String, Int> = emptyMap())
/** Reports accepted deltas of the existing run totals. The repository serializes calls. */
internal class UsageSamplingDiagnostics(
    private val capture: DiagnosticLogCapture,
    private val elapsed: () -> Long,
    private val wall: () -> Long,
) {
    private data class Counter(val outcome: String, val category: String)

    private var session: DiagnosticLogCapture.Session? = null
    private var run: String? = null
    private var intervalStart = 0L
    private var reported = mutableMapOf<Counter, Long>()

    fun begin(totals: UsageDiagnostics): DiagnosticLogCapture.Session? {
        val current = capture.expandedSession()
        if (current !== session || run != totals.runId) {
            session = current
            run = totals.runId
            intervalStart = elapsed()
            reported = if (current == null) mutableMapOf() else counters(totals)
        } else {
            report(totals)
        }
        return current
    }

    fun report(totals: UsageDiagnostics, force: Boolean = false) {
        val active = session ?: return
        val now = elapsed()
        if (!force && now >= intervalStart && now - intervalStart < INTERVAL_MS) return
        val atMs = wall()
        var acceptedAll = true
        for ((counter, total) in counters(totals)) {
            val previous = reported[counter] ?: 0
            val delta = total - previous
            if (delta <= 0) continue
            val accepted = capture.submitHybridCount(active,
                DiagnosticSummary("hybrid.summary", "sampling", counter.outcome, counter.category), delta, atMs)
            reported[counter] = previous + accepted
            if (accepted != delta) acceptedAll = false
        }
        if (acceptedAll) intervalStart = now
    }

    private fun counters(totals: UsageDiagnostics): MutableMap<Counter, Long> = mutableMapOf(
        Counter("available", "fresh_rpm") to totals.freshRpmCount.toLong(),
        Counter("available", "fresh_fuel") to totals.freshFuelCount.toLong(),
        Counter("available", "fresh_soc") to totals.freshSocCount.toLong(),
        Counter("available", "fresh_hev") to totals.freshHevCount.toLong(),
        Counter("gap", "sampling_gap") to totals.samplingGapCount.toLong(),
    ).apply {
        totals.rejectionCounts.forEach { (reason, count) ->
            rejectionCategories[reason]?.let { put(Counter("rejected", it), count.toLong()) }
        }
    }

    private companion object {
        const val INTERVAL_MS = 60_000L
        val rejectionCategories =
            (WindowRejection.entries.map { it.name } + listOf("PRE_RUN", "NON_INCREASING", "EXPIRED"))
                .associateWith { it.lowercase() }
    }
}

data class UsageCurrentReading(val elapsedMs: Long, val wallMs: Long?, val soc: Int?, val fuelPercent: Int?, val rpm: Int?, val fuelLitres: Double?, val hevKm: Int?)
data class UsageCollectorUpdate(val fresh: Boolean, val windows: List<DrivingUsageWindow> = emptyList(), val condition: AutoConditions? = null, val rejections: Set<String> = emptySet())

/** Serialized producer observations only. Recreate after process death; never restore candidates. */
class UsageObservationCollector(private val start: Long, runId: String, private val profileId: String, private val nextId: () -> String = { UUID.randomUUID().toString() }) {
    var diagnostics = UsageDiagnostics(runId); private set
    var currentReading: UsageCurrentReading? = null; private set
    var currentCondition: AutoConditions? = null; private set
    private var lastElapsed: Long? = null
    private var lastWall: Long? = null
    private var lastOdometer: Double? = null
    private var leg: UsageLegIdentity? = null
    private var accumulator: DrivingWindowAccumulator? = null
    private var conditions = AutoConditionsTracker()
    private var clockElapsed = start
    private fun resetCandidates() { accumulator = null; lastOdometer = null; currentCondition = null; conditions = AutoConditionsTracker() }
    private fun reject(reason: String, clear: Boolean = true): UsageCollectorUpdate {
        diagnostics = diagnostics.copy(rejectionCounts = diagnostics.rejectionCounts + (reason to ((diagnostics.rejectionCounts[reason] ?: 0) + 1)), samplingGapCount = diagnostics.samplingGapCount + if (reason == "GAP") 1 else 0)
        if (clear) { resetCandidates(); currentReading = null; lastWall = null }
        return UsageCollectorUpdate(false, rejections = setOf(reason))
    }
    fun accept(s: TimedSnapshot, nowElapsed: Long, nowWall: Long, leg: UsageLegIdentity): UsageCollectorUpdate {
        clockElapsed = nowElapsed
        val t = s.measuredAtElapsedMs
        if (t < start) return reject("PRE_RUN", false)
        if (nowElapsed - t !in 0..UsagePolicy.MAX_SAMPLE_AGE_MS) return reject("STALE")
        val previous = lastElapsed
        if (previous != null && t <= previous) return reject("NON_INCREASING")
        if (this.leg != leg) { resetCandidates(); lastWall = null; lastElapsed = null; this.leg = leg }
        else if (previous != null && t - previous > UsagePolicy.MAX_GAP_MS) { reject("GAP"); lastElapsed = null }
        val priorElapsed = lastElapsed
        val wall = s.measuredAtWallMs
        if (wall != null && lastWall != null && priorElapsed != null && abs((wall - lastWall!!) - (t - priorElapsed)) > UsagePolicy.MAX_WALL_DISCONTINUITY_MS) {
            lastElapsed = t; return reject("WALL_DISCONTINUITY")
        }
        val d = s.data
        lastElapsed = t; lastWall = wall
        diagnostics = diagnostics.copy(freshRpmCount = diagnostics.freshRpmCount + if (d.engineRpm != null) 1 else 0,
            freshFuelCount = diagnostics.freshFuelCount + if (d.fuelTotalL != null) 1 else 0,
            freshSocCount = diagnostics.freshSocCount + if (d.soc != null) 1 else 0,
            freshHevCount = diagnostics.freshHevCount + if (d.mileageHevKm != null) 1 else 0)
        currentReading = UsageCurrentReading(t, wall, d.soc, d.fuelPercent, d.engineRpm, d.fuelTotalL, d.mileageHevKm)
        if (wall == null) { resetCandidates(); return UsageCollectorUpdate(true) }
        if (accumulator == null) accumulator = DrivingWindowAccumulator(leg.driveId, { clockElapsed }, nextId, profileId)
        val result = accumulator!!.accept(DrivingSample(wall, t, d.mileage, d.speed?.toDouble(), d.soc, d.fuelTotalL, d.mileageHevKm?.toDouble(), d.engineRpm, d.exteriorTemp?.toDouble(), d.chargeGunState, true))
        result.rejected.forEach { reason -> diagnostics = diagnostics.copy(rejectionCounts = diagnostics.rejectionCounts + (reason.name to ((diagnostics.rejectionCounts[reason.name] ?: 0) + 1)), samplingGapCount = diagnostics.samplingGapCount + if (reason == WindowRejection.GAP) 1 else 0) }
        val odometer = d.mileage
        val oldOdometer = lastOdometer
        val speed = d.speed?.toDouble()
        if (result.rejected.isEmpty() && priorElapsed != null && odometer != null && oldOdometer != null && speed != null && odometer >= oldOdometer && speed in 0.0..200.0) currentCondition = conditions.add(odometer - oldOdometer, t - priorElapsed, speed) ?: currentCondition
        if (result.rejected.isNotEmpty()) { conditions = AutoConditionsTracker(); currentCondition = null }
        lastOdometer = if (result.rejected.isEmpty()) odometer else null
        return UsageCollectorUpdate(true, result.windows, currentCondition, result.rejected.map { it.name }.toSet())
    }
    fun disconnect() { currentReading = null; resetCandidates(); lastWall = null }
    fun clock(nowElapsed: Long, nowWall: Long): UsageCollectorUpdate {
        clockElapsed = nowElapsed
        val reading = currentReading ?: return UsageCollectorUpdate(false)
        if (nowElapsed - reading.elapsedMs !in 0..UsagePolicy.MAX_SAMPLE_AGE_MS || (reading.wallMs != null && abs((nowWall - reading.wallMs) - (nowElapsed - reading.elapsedMs)) > UsagePolicy.MAX_WALL_DISCONTINUITY_MS)) return reject("EXPIRED")
        return UsageCollectorUpdate(true, condition = currentCondition)
    }
}
