package com.bydmate.app.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DayNightHysteresisTest {

    @Test
    fun `default delay is 1800ms within 1500 to 2000ms range`() {
        assertTrue(DayNightHysteresis.DEFAULT_DELAY_MS in 1_500L..2_000L)
        assertEquals(1_800L, DayNightHysteresis.DEFAULT_DELAY_MS)
        assertEquals(1_800L, DayNightHysteresis().delayMs)
    }

    @Test
    fun `cold start commits initial day or night immediately without pending delay`() {
        val dayStart = DayNightHysteresis()
        val dayStep = dayStart.evaluate(desiredDark = false, immediate = false, nowMs = 0L)
        assertFalse(dayStart.isDark)
        assertFalse(dayStep is DayNightHysteresis.Step.Pending)

        val nightStart = DayNightHysteresis()
        val nightStep = nightStart.evaluate(desiredDark = true, immediate = false, nowMs = 0L)
        assertTrue(nightStart.isDark)
        assertFalse(nightStep is DayNightHysteresis.Step.Pending)
    }

    @Test
    fun `underpass flicker resets timer when signal reverts before delayMs`() {
        val h = DayNightHysteresis(delayMs = 1_800L, initialDark = false)

        // Enter underpass at t=0: starts pending transition to dark.
        assertEquals(
            DayNightHysteresis.Step.Pending(currentDark = false, targetDark = true, remainingMs = 1_800L),
            h.evaluate(desiredDark = true, immediate = false, nowMs = 0L)
        )
        assertFalse(h.isDark)

        // Still inside underpass at t=1000.
        assertEquals(
            DayNightHysteresis.Step.Pending(currentDark = false, targetDark = true, remainingMs = 800L),
            h.evaluate(desiredDark = true, immediate = false, nowMs = 1_000L)
        )
        assertFalse(h.isDark)

        // Exits underpass at t=1400 before 1800ms elapsed: cancels pending and stays day.
        assertEquals(
            DayNightHysteresis.Step.Stable(isDark = false),
            h.evaluate(desiredDark = false, immediate = false, nowMs = 1_400L)
        )
        assertFalse(h.isDark)

        // Second dark signal at t=2000 must start a fresh 1800ms timer from 2000 (not 0).
        assertEquals(
            DayNightHysteresis.Step.Pending(currentDark = false, targetDark = true, remainingMs = 1_800L),
            h.evaluate(desiredDark = true, immediate = false, nowMs = 2_000L)
        )
        assertEquals(
            DayNightHysteresis.Step.Pending(currentDark = false, targetDark = true, remainingMs = 1L),
            h.evaluate(desiredDark = true, immediate = false, nowMs = 3_799L)
        )
        assertFalse(h.isDark)

        // Switches exactly at 2000 + 1800 = 3800ms.
        assertEquals(
            DayNightHysteresis.Step.Switched(isDark = true),
            h.evaluate(desiredDark = true, immediate = false, nowMs = 3_800L)
        )
        assertTrue(h.isDark)
    }

    @Test
    fun `sustained change switches exactly when elapsed reaches delayMs`() {
        val h = DayNightHysteresis(delayMs = 1_800L, initialDark = true)

        assertEquals(
            DayNightHysteresis.Step.Pending(currentDark = true, targetDark = false, remainingMs = 1_800L),
            h.evaluate(desiredDark = false, immediate = false, nowMs = 10_000L)
        )
        assertEquals(
            DayNightHysteresis.Step.Pending(currentDark = true, targetDark = false, remainingMs = 1L),
            h.evaluate(desiredDark = false, immediate = false, nowMs = 11_799L)
        )
        assertTrue(h.isDark)

        assertEquals(
            DayNightHysteresis.Step.Switched(isDark = false),
            h.evaluate(desiredDark = false, immediate = false, nowMs = 11_800L)
        )
        assertFalse(h.isDark)

        // Subsequent evaluation at the same target is Stable.
        assertEquals(
            DayNightHysteresis.Step.Stable(isDark = false),
            h.evaluate(desiredDark = false, immediate = false, nowMs = 12_000L)
        )
    }

    @Test
    fun `immediate mode switches at t0 and cancels any pending transition`() {
        val h = DayNightHysteresis(delayMs = 1_800L, initialDark = true)

        // Start a pending auto switch to light at t=0.
        assertEquals(
            DayNightHysteresis.Step.Pending(currentDark = true, targetDark = false, remainingMs = 1_800L),
            h.evaluate(desiredDark = false, immediate = false, nowMs = 0L)
        )

        // Manual override keeps dark immediately and clears pending state.
        assertEquals(
            DayNightHysteresis.Step.Stable(isDark = true),
            h.evaluate(desiredDark = true, immediate = true, nowMs = 500L)
        )
        assertTrue(h.isDark)

        // Later auto signal at t=2500 must start a fresh timer rather than switching immediately.
        assertEquals(
            DayNightHysteresis.Step.Pending(currentDark = true, targetDark = false, remainingMs = 1_800L),
            h.evaluate(desiredDark = false, immediate = false, nowMs = 2_500L)
        )

        // Manual switch to light happens immediately without waiting 1800ms.
        assertEquals(
            DayNightHysteresis.Step.Switched(isDark = false),
            h.evaluate(desiredDark = false, immediate = true, nowMs = 2_600L)
        )
        assertFalse(h.isDark)
    }
}
