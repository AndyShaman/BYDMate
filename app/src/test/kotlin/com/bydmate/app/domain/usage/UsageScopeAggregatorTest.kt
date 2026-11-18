package com.bydmate.app.domain.usage

import com.bydmate.app.data.usage.*
import org.junit.Assert.*
import org.junit.Test

class UsageScopeAggregatorTest {
    private fun c(amount: Double, km: Double = 10.0, matched: Double? = amount) = MetricCoverage(amount, km, 1000, false, distanceMatchedAmount = matched)
    private fun record(id: String, source: ReconciliationSource, start: Long, end: Long, leg: String, metrics: Map<UsageMetric, MetricCoverage>) =
        ScopeRecord(ReconciliationRecord(id, source, start, end, OdometerEdge(null, false), OdometerEdge(null, false), metrics, leg), "drive", generation = 1)
    @Test fun perMetricSelectionKeepsPendingFuelAndUsesMatchedRate() {
        val native = record("n", ReconciliationSource.NATIVE, 0, 10, "leg", mapOf(UsageMetric.DISTANCE to c(10.0), UsageMetric.FUEL to c(2.0)))
        val car = record("c", ReconciliationSource.CAR, 0, 10, "leg", mapOf(UsageMetric.DISTANCE to c(10.0), UsageMetric.ELECTRICITY to c(3.0)))
        val other = record("o", ReconciliationSource.NATIVE, 10, 20, "other", mapOf(UsageMetric.FUEL to c(5.0, 0.0, null)))
        val result = UsageScopeAggregator().aggregate(listOf(native, car, other))
        assertEquals(10.0, result.metrics.getValue(UsageMetric.DISTANCE).amount, 0.0)
        assertEquals(7.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
        assertEquals(20.0, result.metrics.getValue(UsageMetric.FUEL).per100Km()!!, 0.0)
        assertEquals(3.0, result.metrics.getValue(UsageMetric.ELECTRICITY).amount, 0.0)
        val late = car.copy(record = car.record.copy(metrics = car.record.metrics + (UsageMetric.FUEL to c(1.0))))
        assertEquals(6.0, UsageScopeAggregator().aggregate(listOf(native, late, other)).metrics.getValue(UsageMetric.FUEL).amount, 0.0)
    }
    @Test fun boundariesGapsAndTerminalDeletion() {
        val a = record("a", ReconciliationSource.NATIVE, 0, 10, "a", mapOf(UsageMetric.FUEL to c(0.0, 0.0)))
        val b = record("b", ReconciliationSource.NATIVE, 10, 20, "b", mapOf(UsageMetric.FUEL to c(2.0)))
        val result = UsageScopeAggregator().aggregate(listOf(a, b), fromMs = 5, toMs = 20, gaps = listOf(ScopeGap(10, 20, setOf(UsageMetric.ELECTRICITY))), deletedLegIds = setOf("b"))
        assertTrue(result.metrics.getValue(UsageMetric.FUEL).hasUnknown)
        assertFalse(result.metrics.getValue(UsageMetric.FUEL).amountKnown)
        assertTrue(result.metrics.getValue(UsageMetric.ELECTRICITY).hasUnknown)
        assertEquals(setOf("b"), result.excludedLegIds)
        assertNull(UsageScopeAggregator().aggregate(listOf(a)).metrics.getValue(UsageMetric.FUEL).per100Km())
        assertTrue(UsageScopeAggregator().aggregate(listOf(a)).metrics.getValue(UsageMetric.FUEL).amountKnown)
    }
    @Test fun currentDriveKeepsLegMetadata() {
        val a = record("a", ReconciliationSource.NATIVE, 0, 10, "a", mapOf(UsageMetric.FUEL to c(1.0)))
        val b = record("b", ReconciliationSource.NATIVE, 10, 20, "b", mapOf(UsageMetric.FUEL to c(2.0)))
        val result = UsageScopeAggregator().aggregate(listOf(a, b), driveId = "drive")
        assertEquals(3.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
        assertEquals(listOf("a", "b"), result.records.map { it.record.legId })
        assertEquals(listOf(1L, 1L), result.records.map { it.generation })
    }
    @Test fun idleAndUnmatchedAmountsRetainTheirCoverage() {
        val idle = record("idle", ReconciliationSource.NATIVE, 0, 10, "idle", mapOf(UsageMetric.FUEL to c(1.0, 0.0)))
        val moving = record("moving", ReconciliationSource.NATIVE, 10, 20, "moving", mapOf(UsageMetric.FUEL to c(2.0, 10.0).copy(hasUnknown = true)))
        val fuel = UsageScopeAggregator().aggregate(listOf(idle, moving), gaps = listOf(ScopeGap(0, 20, emptySet()))).metrics.getValue(UsageMetric.FUEL)
        assertEquals(3.0, fuel.amount, 0.0)
        assertEquals(30.0, fuel.per100Km()!!, 0.0)
        assertTrue(fuel.hasUnknown)
        assertFalse(UsageScopeAggregator().aggregate(listOf(idle), gaps = listOf(ScopeGap(0, 10, emptySet()))).metrics.getValue(UsageMetric.FUEL).hasUnknown)
    }
    @Test fun touchingBoundariesAndIndependentEngineCoverage() {
        val before = record("before", ReconciliationSource.NATIVE, 0, 10, "a", mapOf(UsageMetric.FUEL to c(9.0)))
        val inside = record("inside", ReconciliationSource.NATIVE, 10, 20, "b", mapOf(UsageMetric.ENGINE_DISTANCE to c(4.0)))
        val after = record("after", ReconciliationSource.NATIVE, 20, 30, "c", mapOf(UsageMetric.FUEL to c(9.0)))
        val result = UsageScopeAggregator().aggregate(listOf(before, inside, after), fromMs = 10, toMs = 20)
        assertFalse(result.metrics.containsKey(UsageMetric.FUEL))
        assertEquals(4.0, result.metrics.getValue(UsageMetric.ENGINE_DISTANCE).amount, 0.0)
    }

    @Test fun explicitLiveAuthorityReplacesOnlyProvenCheckpointMetrics() {
        val checkpoint = record("cp", ReconciliationSource.NATIVE, 0, 10, "leg", mapOf(UsageMetric.DISTANCE to c(10.0), UsageMetric.FUEL to c(1.0)))
        val live = record("live", ReconciliationSource.NATIVE, 0, 15, "leg", mapOf(UsageMetric.DISTANCE to c(15.0), UsageMetric.ELECTRICITY to c(3.0)))
            .copy(supersedes = mapOf(UsageMetric.DISTANCE to setOf("cp")))
        val result = UsageScopeAggregator().aggregate(listOf(checkpoint, live))
        assertEquals(15.0, result.metrics.getValue(UsageMetric.DISTANCE).amount, 0.0)
        assertEquals(1.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
        assertEquals(3.0, result.metrics.getValue(UsageMetric.ELECTRICITY).amount, 0.0)
    }

}
