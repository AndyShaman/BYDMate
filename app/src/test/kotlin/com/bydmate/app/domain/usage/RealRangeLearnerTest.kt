package com.bydmate.app.domain.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp

class RealRangeLearnerTest {
    private val speed = SpeedVector(0.3, 0.5, 0.2)

    private fun base(): RealRangeRates =
        RealRangeRates.initial("p", RealRangeEstimates(80.0, 800.0), 30, 83.0, 3, 0L)

    @Suppress("LongParameterList") // test factory: every override is optional
    private fun electricWindow(
        id: String, km: Double = 10.0, socStart: Int = 80, socEnd: Int = 70, temp: Double? = 5.0,
        observedMs: Long = 600_000L, endMs: Long = 1_000L, profile: String = "p",
    ) = DrivingUsageWindow(
        id = id, driveId = "d-$id", source = UsageSource.ELECTRIC, startWallMs = endMs - 1, endWallMs = endMs,
        distanceKm = km, observedMs = observedMs, speed = speed, stationaryFraction = 0.1, temperatureC = temp,
        socStart = socStart, socEnd = socEnd, fuelLitres = 0.0, minSoc = socEnd, maxSoc = socStart, profileId = profile,
    )

    @Suppress("LongParameterList") // test factory: every override is optional
    private fun petrolWindow(
        id: String, km: Double = 30.0, litres: Double = 3.0, temp: Double? = 5.0, observedMs: Long = 1_800_000L,
        endMs: Long = 1_000L,
    ) = DrivingUsageWindow(
        id = id, driveId = "d-$id", source = UsageSource.PETROL, startWallMs = endMs - 1, endWallMs = endMs,
        distanceKm = km, observedMs = observedMs, speed = speed, stationaryFraction = 0.1, temperatureC = temp,
        socStart = 25, socEnd = 25, fuelLitres = litres, minSoc = 25, maxSoc = 25, profileId = "p",
    )

    @Test fun `alpha follows 1 minus exp of minus d over D`() {
        val r = LearnedRate(1.0, 0.0, 0.0, 0, 0)
        val u = RealRangeLearner.update(r, x = 2.0, d = 150.0, dScale = 150.0, updateVariance = true)
        val alpha = 1 - exp(-1.0)
        assertEquals(0.632, alpha, 1e-3)
        assertEquals(1.0 + alpha * 1.0, u.rate, 1e-9)
        assertEquals(150.0, u.learnedKm, 1e-9)
        assertEquals(1, u.windows)
        assertEquals(1, u.varianceWindows)
    }

    @Test fun `variance follows the exponentially weighted recurrence`() {
        val r0 = LearnedRate(1.0, 0.0, 0.0, 0, 0)
        val a = 1 - exp(-10.0 / 100.0)
        val r1 = RealRangeLearner.update(r0, 2.0, 10.0, 100.0, true)
        val d1 = 2.0 - 1.0
        assertEquals(1.0 + a * d1, r1.rate, 1e-12)
        assertEquals((1 - a) * (0.0 + a * d1 * d1), r1.variance, 1e-12)
        val r2 = RealRangeLearner.update(r1, 0.5, 10.0, 100.0, true)
        val d2 = 0.5 - r1.rate
        assertEquals(r1.rate + a * d2, r2.rate, 1e-12)
        assertEquals((1 - a) * (r1.variance + a * d2 * d2), r2.variance, 1e-12)
        assertEquals(2, r2.varianceWindows)
    }

    @Test fun `electric windows under 10 SoC points leave the variance unchanged`() {
        val rates = base().copy(
            electric = base().electric.copy(all = base().electric.all.copy(variance = 0.5)),
        )
        val out = RealRangeLearner.learnWindows(rates, listOf(electricWindow("a", socStart = 80, socEnd = 73)), emptySet())
        val all = out.electric.all
        assertEquals(0.5, all.variance, 1e-12)
        assertEquals(0, all.varianceWindows)
        assertEquals(1, all.windows)
        assertEquals(10.0, all.learnedKm, 1e-9)
    }

    @Test fun `electric windows of 10 SoC points or more update the variance`() {
        val out = RealRangeLearner.learnWindows(base(), listOf(electricWindow("a", socStart = 80, socEnd = 70)), emptySet())
        assertEquals(1, out.electric.all.varianceWindows)
        assertTrue(out.electric.all.variance > 0.0)
    }

    @Test fun `petrol windows always update the variance`() {
        val out = RealRangeLearner.learnWindows(base(), listOf(petrolWindow("p1")), emptySet())
        assertEquals(1, out.petrol.all.varianceWindows)
        assertEquals(30.0, out.petrol.all.learnedKm, 1e-9)
        val alpha = 1 - exp(-30.0 / 600.0)
        val delta = 0.1 - base().petrol.all.rate
        assertEquals(base().petrol.all.rate + alpha * delta, out.petrol.all.rate, 1e-12)
    }

    @Test fun `a window already learned is not counted twice`() {
        val w = electricWindow("a")
        val once = RealRangeLearner.learnWindows(base(), listOf(w), setOf("a"))
        assertEquals(setOf("a"), once.learnedWindowIds)
        assertEquals(1, once.learnedDrives)
        val twice = RealRangeLearner.learnWindows(once, listOf(w), setOf("a"))
        assertEquals(once, twice)
    }

    @Test fun `pruned ids drop out of learnedWindowIds`() {
        val rates = base().copy(learnedWindowIds = setOf("old", "kept"))
        val out = RealRangeLearner.learnWindows(rates, listOf(electricWindow("new")), setOf("kept", "new"))
        assertEquals(setOf("kept", "new"), out.learnedWindowIds)
    }

    @Test fun `a new band starts from the all-temperature rate, not the estimate`() {
        val seeded = base().copy(
            electric = base().electric.copy(all = LearnedRate(1.5, 0.04, 100.0, 3, 2)),
        )
        val w = electricWindow("a", km = 10.0, socStart = 80, socEnd = 70, temp = 5.0)
        val out = RealRangeLearner.learnWindows(seeded, listOf(w), emptySet())
        val band = out.electric.bands.getValue(TemperatureBand.ZERO_TO_10)
        val alpha = 1 - exp(-10.0 / 150.0)
        assertEquals(1.5 + alpha * (1.0 - 1.5), band.rate, 1e-12)
        assertEquals(out.electric.all.rate, band.rate, 1e-12)
        assertEquals(10.0, band.learnedKm, 1e-9)
        assertEquals(1, band.windows)
        assertEquals(1, band.varianceWindows)
    }

    @Test fun `a window without temperature updates only the all-temperature rate`() {
        val out = RealRangeLearner.learnWindows(base(), listOf(electricWindow("a", temp = null)), emptySet())
        assertTrue(out.electric.bands.isEmpty())
        assertEquals(1, out.electric.all.windows)
    }

    @Test fun `a non-qualifying or other-profile window is ignored`() {
        val ws = listOf(
            electricWindow("small", km = 2.0),
            electricWindow("tiny-soc", socStart = 80, socEnd = 77),
            electricWindow("other", profile = "someone-else"),
        )
        val out = RealRangeLearner.learnWindows(base(), ws, emptySet())
        assertEquals(base().electric, out.electric)
        assertEquals(0, out.learnedDrives)
        assertTrue(out.learnedWindowIds.isEmpty())
    }

    @Test fun `windows over the estimator caps are ignored`() {
        assertFalse(RealRangeLearner.qualifies(electricWindow("e", km = 31.0)))
        assertFalse(RealRangeLearner.qualifies(electricWindow("e", observedMs = 0L)))
        assertFalse(RealRangeLearner.qualifies(petrolWindow("p", km = 40.0, litres = 61.0)))
        assertFalse(RealRangeLearner.qualifies(petrolWindow("p", observedMs = 0L)))
        assertTrue(RealRangeLearner.qualifies(electricWindow("e")))
        assertTrue(RealRangeLearner.qualifies(petrolWindow("p")))
    }

    @Test fun `windows are processed in end time then id order`() {
        val a = electricWindow("b", socStart = 80, socEnd = 70, endMs = 100L)
        val b = electricWindow("a", socStart = 90, socEnd = 70, endMs = 200L)
        assertEquals(
            RealRangeLearner.learnWindows(base(), listOf(a, b), emptySet()),
            RealRangeLearner.learnWindows(base(), listOf(b, a), emptySet()),
        )
    }

    @Test fun `apply with null temperature leaves bands untouched`() {
        val out = RealRangeLearner.apply(
            base().electric, RealRangeLearner.RateSample(1.0, 10.0, null, true), 150.0,
        )
        assertNull(out.bands[TemperatureBand.ZERO_TO_10])
    }
}
