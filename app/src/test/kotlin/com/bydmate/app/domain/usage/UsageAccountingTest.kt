package com.bydmate.app.domain.usage

import org.junit.Assert.*
import org.junit.Test

class UsageAccountingTest {
    @Test fun unmatchedFuelDoesNotInflateDistanceMatchedRate() {
        val state = MetricCounterState().observe(10.0, 0.0, 0)
            .observe(11.0, 0.0, 1000, distanceKnown = false)
            .observe(12.0, 0.0, 1000, distanceKnown = false)
            .observe(13.0, 10.0, 1000)
        assertEquals(3.0, state.coverage.amount, 0.0)
        assertEquals(1.0, state.coverage.distanceMatchedAmount!!, 0.0)
        assertEquals(10.0, state.coverage.per100Km()!!, 0.0)
        assertFalse(MetricCounterState().coverage.amountKnown)
        assertTrue(MetricCounterState().observe(1.0, 0.0, 0).observe(1.0, 0.0, 1).coverage.amountKnown)
    }
    @Test fun idleFuelContributesToNextDistanceRate() {
        val state = MetricCounterState().observe(10.0, 0.0, 0).observe(10.1, 0.0, 1000).observe(11.1, 10.0, 1000)
        assertEquals(11.0, state.coverage.per100Km()!!, 1e-9)
    }
    @Test fun syntheticPartialFuelUsesCoveredDistance() {
        val metric = MetricCoverage(amount = 5.0, coveredKm = 100.0, coveredMs = 10_000, hasUnknown = true)
        assertEquals(5.0, metric.per100Km()!!, 0.00001)
        assertTrue(metric.hasUnknown)
    }
    @Test fun syntheticPartialCounterHandoffKeepsKnownZeroDistinctFromMissingBaseline() {
        val known = MetricCounterState().observe(5.0, 0.0, 0).observe(5.0, 2.0, 60_000)
        val missing = MetricCounterState().observe(null, 0.0, 0).observe(5.0, 2.0, 60_000)
        assertEquals(0.0, known.coverage.amount, 0.0)
        assertEquals(2.0, known.coverage.coveredKm, 0.0)
        assertFalse(known.coverage.hasUnknown)
        assertTrue(missing.coverage.hasUnknown)
        assertEquals(0.0, missing.coverage.coveredKm, 0.0)
        val handed = known.handoff("trip")
        assertEquals(Ownership.HISTORY, handed.ownership)
        assertEquals(known.coverage, handed.metric)
    }
    @Test fun syntheticMissingResetBaselineDoesNotEraseOtherMetrics() {
        val cut = ResetCut(1, 1, 10.0, null, 3.0, null)
        val state = UsageCounterStates.atReset(cut)
        assertNull(state.fuel.lastCounter)
        assertEquals(3.0, state.electricity.lastCounter!!, 0.0)
    }
    @Test fun syntheticFirstCounterCannotCoverAnUnobservedInterval() {
        val metric = MetricCounterState().observe(5.0, 2.0, 60_000)
        assertTrue(metric.coverage.hasUnknown)
        assertEquals(0.0, metric.coverage.coveredKm, 0.0)
    }
    @Test fun syntheticRestartMarksUnknownTailAndDoesNotBridgeCounters() {
        val before = MetricCounterState().observe(10.0, 0.0, 0).observe(11.0, 5.0, 60_000)
        val after = before.afterRestart().observe(20.0, 2.0, 60_000)
        assertEquals(1.0, after.coverage.amount, 0.0)
        assertEquals(5.0, after.coverage.coveredKm, 0.0)
        assertTrue(after.coverage.hasUnknown)
    }
}
