package com.bydmate.app.ui.range

import com.bydmate.app.data.local.dao.UsageWindowCount
import com.bydmate.app.data.repository.ProfileCase
import com.bydmate.app.data.repository.SeedSummary
import com.bydmate.app.domain.usage.RealRangeEstimates
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.initial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LearningDiagnosticsTest {

    private val screen = ScreenMetrics(widthPx = 1920, heightPx = 1080, density = 1.5f, densityDpi = 240, fontScale = 1.0f)
    private val now = 1_765_300_000_000L

    @Test fun `no windows says zero and seed not run`() {
        val lines = LearningDiagnostics.format(ProfileCase.NONE, null, emptyList(), null, null, screen, now)
        assertTrue(lines.toString(), "profile: NONE rev -" in lines)
        assertTrue(lines.toString(), "windows electric: 0 completed, 0 open, latest none" in lines)
        assertTrue(lines.toString(), "windows petrol: 0 completed, 0 open, latest none" in lines)
        assertTrue(lines.toString(), "seed: not run" in lines)
        assertTrue(lines.toString(), "learned window ids: 0" in lines)
    }

    @Test fun `counts are split by source and completion`() {
        val counts = listOf(
            UsageWindowCount("ELECTRIC", true, 12, now - 3_600_000L),
            UsageWindowCount("ELECTRIC", false, 2, now - 60_000L),
            UsageWindowCount("PETROL", true, 3, now - 2 * 86_400_000L),
        )
        val rates = RealRangeRates.initial("p1", RealRangeEstimates(80.0, 800.0), 30, 83.0, 3, now)
            .copy(learnedWindowIds = setOf("a", "b", "c"))
        val seed = SeedSummary(atMs = now, electricTrips = 41, petrolTrips = 7, skippedTrips = 5)
        val lines = LearningDiagnostics.format(ProfileCase.CONFIRMED_HERE, 2L, counts, rates, seed, screen, now)
        assertTrue(lines.toString(), "profile: CONFIRMED_HERE rev 2" in lines)
        assertTrue(lines.toString(), "windows electric: 12 completed, 2 open, latest 1 min ago" in lines)
        assertTrue(lines.toString(), "windows petrol: 3 completed, 0 open, latest 2 d ago" in lines)
        assertTrue(lines.toString(), "learned window ids: 3" in lines)
        assertTrue(lines.toString(), lines.any { it.startsWith("seed: 41 electric, 7 petrol, 5 skipped trips at ") })
        assertTrue(lines.toString(), "electric rate: 1.14 km per 1% (0 km)" in lines)
        assertTrue(lines.toString(), "petrol rate: 10.1 L/100 km (0 km)" in lines)
    }

    @Test fun `screen line shows px density and dpi`() {
        val lines = LearningDiagnostics.format(ProfileCase.NONE, null, emptyList(), null, null, screen, now)
        assertEquals("screen: 1920x1080 px, density 1.5 (240 dpi), font scale 1.0", lines.last())
    }
}
