package com.bydmate.app.domain.usage

data class MetricCoverage(val amount: Double, val coveredKm: Double, val coveredMs: Long, val hasUnknown: Boolean,
    val provenance: ReadingProvenance = ReadingProvenance.CONTINUOUS) {
    init { require(amount.isFinite() && amount >= 0 && coveredKm.isFinite() && coveredKm >= 0 && coveredMs >= 0) }
    fun per100Km(): Double? = if (coveredKm > 0) 100 * amount / coveredKm else null
    operator fun plus(other: MetricCoverage) = MetricCoverage(amount + other.amount, coveredKm + other.coveredKm,
        coveredMs + other.coveredMs, hasUnknown || other.hasUnknown,
        if (provenance == other.provenance) provenance else ReadingProvenance.INFERRED)
}

/** A cut has independently observed baselines; a missing metric never erases the others. */
data class ResetCut(val wallTimeMs: Long, val monotonicTimeMs: Long, val odometerKm: Double?,
    val fuelCounterLitres: Double?, val electricCounterKwh: Double?, val engineOdometerKm: Double?)

enum class Ownership { LIVE, HISTORY, PENDING }
data class MetricHandoff(val metric: MetricCoverage, val ownership: Ownership, val owningTripId: String?)

/** One metric owns its own counter edges and coverage, including a known zero. */
data class MetricCounterState(val lastCounter: Double? = null, val coverage: MetricCoverage = MetricCoverage(0.0, 0.0, 0, false),
    val initialized: Boolean = false) {
    fun observe(counter: Double?, distanceKm: Double, elapsedMs: Long, continuous: Boolean = true): MetricCounterState {
        require(distanceKm.isFinite() && distanceKm >= 0 && elapsedMs >= 0)
        val valid = counter?.takeIf { it.isFinite() && it >= 0 }
        if (!initialized) return copy(lastCounter = valid, initialized = true,
            coverage = coverage.copy(hasUnknown = coverage.hasUnknown || distanceKm > 0 || elapsedMs > 0))
        val delta = if (valid != null && lastCounter != null) valid - lastCounter else null
        if (!continuous || delta == null || delta < 0 || !delta.isFinite()) {
            return copy(lastCounter = valid, coverage = coverage.copy(hasUnknown = true))
        }
        return copy(lastCounter = valid, coverage = coverage + MetricCoverage(delta, distanceKm, elapsedMs, false))
    }
    fun afterRestart() = copy(lastCounter = null, initialized = false, coverage = coverage.copy(hasUnknown = true))
    fun handoff(tripId: String) = MetricHandoff(coverage, Ownership.HISTORY, tripId)
}

data class UsageCounterStates(val fuel: MetricCounterState, val electricity: MetricCounterState, val engineDistance: MetricCounterState) {
    companion object {
        fun atReset(cut: ResetCut) = UsageCounterStates(
            MetricCounterState().observe(cut.fuelCounterLitres, 0.0, 0),
            MetricCounterState().observe(cut.electricCounterKwh, 0.0, 0),
            MetricCounterState().observe(cut.engineOdometerKm, 0.0, 0),
        )
    }
}
