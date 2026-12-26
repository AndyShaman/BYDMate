package com.bydmate.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class PerfMetricsTest {

    @Before fun reset() {
        PerfMetrics.resetForTest(nowElapsedMs = 1_000L)
    }

    @Test fun `aggregates window counters, formats summary and resets for next window`() {
        PerfMetrics.markProcessStart(1_000L)
        PerfMetrics.markFirstSnapshot(2_450L)
        PerfMetrics.recordPollFetch(10L, PerfMetrics.PollTransport.BATCH)
        PerfMetrics.recordPollFetch(50L, PerfMetrics.PollTransport.ADB)
        PerfMetrics.recordTickProcess(4L)
        PerfMetrics.recordTickProcess(16L)
        PerfMetrics.recordSqlRead(7)
        PerfMetrics.recordSqlWrite(2)
        PerfMetrics.recordPushBurst(5)
        PerfMetrics.recordPushApplied()
        PerfMetrics.recordPushApplied()

        val emitted = mutableListOf<String>()
        // Before 60 s window elapses: nothing emitted, counters kept.
        assertNull(PerfMetrics.maybeEmitSummary(60_999L, emitted::add))
        assertEquals(0, emitted.size)

        val line = PerfMetrics.maybeEmitSummary(61_000L, emitted::add)
        assertEquals(
            "perf 60s: firstData=1450ms polls=2(batch=1 adb=1 val=0 nil=0) " +
                "fetch=30/50ms tick=10/16ms sql=7r/2w(3.5r/tick) push=1b/5e/2a",
            line,
        )
        assertEquals(listOf(line), emitted)

        // Next window with zero activity emits nothing.
        assertNull(PerfMetrics.maybeEmitSummary(121_000L, emitted::add))
        assertEquals(1, emitted.size)

        // First-data latency stays latched across windows while counters reset cleanly.
        PerfMetrics.recordPollFetch(8L, PerfMetrics.PollTransport.VALIDATING)
        val second = PerfMetrics.maybeEmitSummary(181_000L, emitted::add)
        assertEquals(
            "perf 60s: firstData=1450ms polls=1(batch=0 adb=0 val=1 nil=0) " +
                "fetch=8/8ms tick=0/0ms sql=0r/0w(0.0r/tick) push=0b/0e/0a",
            second,
        )
    }

    @Test fun `markFirstSnapshot latches only the first snapshot after process start`() {
        PerfMetrics.markProcessStart(5_000L)
        PerfMetrics.markFirstSnapshot(5_800L)
        PerfMetrics.markFirstSnapshot(9_900L)
        PerfMetrics.recordPollFetch(5L, PerfMetrics.PollTransport.BATCH)

        val line = PerfMetrics.maybeEmitSummary(65_000L) {}
        assertEquals(
            "perf 60s: firstData=800ms polls=1(batch=1 adb=0 val=0 nil=0) " +
                "fetch=5/5ms tick=0/0ms sql=0r/0w(0.0r/tick) push=0b/0e/0a",
            line,
        )
    }
}
