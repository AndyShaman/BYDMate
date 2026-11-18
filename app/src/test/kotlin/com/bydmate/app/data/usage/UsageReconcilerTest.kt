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
    @Test fun canonicalMetricsKeepPendingFuelUntilCarFuelArrives() {
        val distance = MetricCoverage(100.0, 100.0, 100, false)
        val electricity = MetricCoverage(12.0, 90.0, 90, false, distanceMatchedAmount = 11.0)
        val fuel1 = MetricCoverage(2.0, 40.0, 50, false)
        val fuel2 = MetricCoverage(3.0, 50.0, 50, true)
        val car = record("car", 0, 100, source = ReconciliationSource.CAR, metrics = mapOf(UsageMetric.DISTANCE to distance, UsageMetric.ELECTRICITY to electricity))
        val n1 = record("n1", 0, 50, metrics = mapOf(UsageMetric.DISTANCE to distance, UsageMetric.FUEL to fuel1))
        val n2 = record("n2", 50, 100, metrics = mapOf(UsageMetric.FUEL to fuel2))
        val selected = reconciler.selectMetrics(listOf(car, n1, n2))
        assertEquals(mapOf("car" to distance), selected.contributions.getValue(UsageMetric.DISTANCE))
        assertEquals(mapOf("car" to electricity), selected.contributions.getValue(UsageMetric.ELECTRICITY))
        assertEquals(mapOf("n1" to fuel1, "n2" to fuel2), selected.contributions.getValue(UsageMetric.FUEL))
        val fuel = MetricCoverage(5.0, 90.0, 100, false)
        val late = reconciler.selectMetrics(listOf(car.copy(metrics = car.metrics + (UsageMetric.FUEL to fuel)), n1, n2))
        assertEquals(mapOf("car" to fuel), late.contributions.getValue(UsageMetric.FUEL))
    }

    @Test fun canonicalMetricsWithholdAmbiguityAndKeepKnownZero() {
        val zero = MetricCoverage(0.0, 0.0, 100, false)
        val unknown = MetricCoverage(0.0, 0.0, 100, true, amountKnown = false)
        val car = record("car", 25, 75, source = ReconciliationSource.CAR, metrics = mapOf(UsageMetric.FUEL to zero))
        val native = record("native", 0, 100, metrics = mapOf(UsageMetric.FUEL to zero, UsageMetric.ELECTRICITY to unknown))
        val result = reconciler.selectMetrics(listOf(car, native))
        assertEquals(mapOf("car" to zero), result.contributions.getValue(UsageMetric.FUEL))
        assertTrue(ReconciliationReason.AMBIGUOUS_PARTITION in result.reasons.getValue(UsageMetric.FUEL))
        assertFalse(result.contributions.containsKey(UsageMetric.ELECTRICITY))
        assertNull(zero.per100Km())
        val fullCar = car.copy(startMs = 0, endMs = 100)
        assertEquals(mapOf("car" to zero), reconciler.selectMetrics(listOf(fullCar, native)).contributions.getValue(UsageMetric.FUEL))
        val unknownCar = fullCar.copy(metrics = mapOf(UsageMetric.FUEL to unknown))
        assertEquals(mapOf("native" to zero), reconciler.selectMetrics(listOf(unknownCar, native)).contributions.getValue(UsageMetric.FUEL))
        val overlap = reconciler.selectMetrics(listOf(car, car.copy(id = "car2", startMs = 50, endMs = 125)))
        assertTrue(overlap.contributions[UsageMetric.FUEL].isNullOrEmpty())
        assertTrue(ReconciliationReason.AMBIGUOUS_AUTHORITATIVE_OVERLAP in overlap.reasons.getValue(UsageMetric.FUEL))
    }

    @Test fun canonicalMetricsChooseFinalizedNativeForExplicitSameLeg() {
        val checkpointFuel = MetricCoverage(1.0, 10.0, 100, false)
        val rowFuel = MetricCoverage(2.0, 10.0, 100, false)
        val checkpoint = record("checkpoint", 0, 100, metrics = mapOf(UsageMetric.FUEL to checkpointFuel)).copy(legId = "leg")
        val row = record("row", 0, 100, metrics = mapOf(UsageMetric.FUEL to rowFuel)).copy(legId = "leg", finalized = true)
        assertEquals(mapOf("row" to rowFuel), reconciler.selectMetrics(listOf(checkpoint, row)).contributions.getValue(UsageMetric.FUEL))
    }

}
