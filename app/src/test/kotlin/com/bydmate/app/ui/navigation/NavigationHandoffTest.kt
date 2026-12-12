package com.bydmate.app.ui.navigation

import com.bydmate.app.ui.charges.ChargesPeriod
import com.bydmate.app.ui.dashboard.DashboardPeriod
import com.bydmate.app.ui.trips.TripPeriod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationHandoffTest {

    @Test
    fun `VERTICAL_RAIL_MIN_WIDTH_DP is 720`() {
        assertEquals(720, VERTICAL_RAIL_MIN_WIDTH_DP)
    }

    @Test
    fun `useVerticalNavRail returns true at or above 720 dp`() {
        val wideWidths = listOf(720, 840, 1280, 1920)
        for (widthDp in wideWidths) {
            assertTrue("expected vertical rail at $widthDp dp", useVerticalNavRail(widthDp))
        }
    }

    @Test
    fun `useVerticalNavRail returns false below 720 dp`() {
        val narrowWidths = listOf(719, 600, 420, 0, -1)
        for (widthDp in narrowWidths) {
            assertFalse("expected bottom bar at $widthDp dp", useVerticalNavRail(widthDp))
        }
    }

    @Test
    fun `toTripPeriod maps all DashboardPeriod entries 1 to 1`() {
        assertEquals(5, DashboardPeriod.entries.size)
        assertEquals(5, TripPeriod.entries.size)

        val expected = mapOf(
            DashboardPeriod.TODAY to TripPeriod.TODAY,
            DashboardPeriod.WEEK to TripPeriod.WEEK,
            DashboardPeriod.MONTH to TripPeriod.MONTH,
            DashboardPeriod.YEAR to TripPeriod.YEAR,
            DashboardPeriod.ALL to TripPeriod.ALL,
        )
        for (period in DashboardPeriod.entries) {
            assertEquals("period $period", expected.getValue(period), period.toTripPeriod())
        }
    }

    @Test
    fun `toChargesPeriod maps all DashboardPeriod entries 1 to 1`() {
        assertEquals(5, DashboardPeriod.entries.size)
        assertEquals(5, ChargesPeriod.entries.size)

        val expected = mapOf(
            DashboardPeriod.TODAY to ChargesPeriod.TODAY,
            DashboardPeriod.WEEK to ChargesPeriod.WEEK,
            DashboardPeriod.MONTH to ChargesPeriod.MONTH,
            DashboardPeriod.YEAR to ChargesPeriod.YEAR,
            DashboardPeriod.ALL to ChargesPeriod.ALL,
        )
        for (period in DashboardPeriod.entries) {
            assertEquals("period $period", expected.getValue(period), period.toChargesPeriod())
        }
    }
}
