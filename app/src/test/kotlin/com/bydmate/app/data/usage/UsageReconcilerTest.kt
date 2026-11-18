package com.bydmate.app.data.usage

import com.bydmate.app.domain.usage.MetricCoverage
import org.junit.Assert.*
import org.junit.Test

class UsageReconcilerTest {
    private fun edge(km: Double?, observed: Boolean = true) = OdometerEdge(km, observed)
    private fun record(id: String, start: Long, end: Long, a: Double? = 0.0, b: Double? = 10.0,
        source: ReconciliationSource = ReconciliationSource.NATIVE, observed: Boolean = true,
        metrics: Map<UsageMetric, MetricCoverage> = emptyMap()) =
        ReconciliationRecord(id, source, start, end, edge(a, observed), edge(b, observed), metrics)
    private val reconciler = UsageReconciler()

    @Test fun matchingRequiresBothObservedEdgesAndInclusiveTolerance() {
        val checkpoint = record("c", 100_000, 200_000)
        val row = record("r", 190_000, 290_000, 1.0, 11.0, ReconciliationSource.CAR)
        assertEquals(BindingDecision.Bound("c"), reconciler.matchImported(row, listOf(checkpoint)))
        assertEquals(BindingDecision.NoMatch, reconciler.matchImported(row.copy(endMs = 290_001), listOf(checkpoint)))
        assertEquals(BindingDecision.NoMatch, reconciler.matchImported(row.copy(endOdometer = edge(null)), listOf(checkpoint)))
        assertEquals(BindingDecision.NoMatch, reconciler.matchImported(row.copy(startOdometer = edge(1.0, false)), listOf(checkpoint)))
        assertEquals(BindingDecision.Ambiguous, reconciler.matchImported(row, listOf(checkpoint, checkpoint.copy(id = "c2"))))
    }

    @Test fun authoritativeFullRowSuppressesBothFragments() {
        val car = record("car", 0, 100, source = ReconciliationSource.CAR)
        val result = reconciler.select(listOf(record("n1", 0, 50), record("n2", 50, 100), car))
        assertEquals(setOf("car"), result.includedIds)
        assertEquals(setOf("n1", "n2"), result.suppressedIds)
        assertTrue(result.reasons.isEmpty())
    }

    @Test fun straddlingAndOverlappingCarsAreWithheldWithoutPicking() {
        val native = record("n", 0, 100)
        val car = record("car", 25, 75, source = ReconciliationSource.CAR)
        val result = reconciler.select(listOf(native, car))
        assertEquals(setOf("car"), result.includedIds)
        assertEquals(setOf("n"), result.suppressedIds)
        assertTrue(ReconciliationReason.AMBIGUOUS_PARTITION in result.reasons)
        val cars = reconciler.select(listOf(car, car.copy(id = "car2", startMs = 50, endMs = 125)))
        assertTrue(cars.includedIds.isEmpty())
        assertEquals(setOf("car", "car2"), cars.suppressedIds)
        assertTrue(ReconciliationReason.AMBIGUOUS_AUTHORITATIVE_OVERLAP in cars.reasons)
    }

    @Test fun touchingDisjointAndIdleFuelSurvive() {
        val fuel = MetricCoverage(0.2, 0.0, 100, false)
        val idle = record("idle", 100, 200, 10.0, 10.0, metrics = mapOf(UsageMetric.FUEL to fuel))
        val rows = listOf(record("car", 0, 100, source = ReconciliationSource.CAR), idle, record("later", 200, 300))
        assertEquals(setOf("car", "idle", "later"), reconciler.select(rows).includedIds)
        assertEquals(fuel, reconciler.select(rows).metrics.getValue("idle").getValue(UsageMetric.FUEL))
    }

    @Test fun metricOwnershipPrefersKnownHistoryAndRetainsPendingFuel() {
        val distance = MetricCoverage(10.0, 10.0, 100, false)
        val fuel = MetricCoverage(1.0, 10.0, 100, false)
        val result = reconciler.handoff("row", mapOf(UsageMetric.DISTANCE to distance), mapOf(UsageMetric.FUEL to fuel))
        assertEquals("row", result.getValue(UsageMetric.DISTANCE).owningTripId)
        assertEquals(com.bydmate.app.domain.usage.Ownership.PENDING, result.getValue(UsageMetric.FUEL).ownership)
    }
}
