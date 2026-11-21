package com.bydmate.app.ui.widget

import com.bydmate.app.data.nativestack.VehicleKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import com.bydmate.app.data.usage.UsageMetric
import com.bydmate.app.domain.usage.MetricCoverage
import com.bydmate.app.ui.dashboard.petrolPresentation
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetHybridSlotsTest {

    /**
     * FloatingWidgetView's kind defaults to EV (a Composable cannot be reflected on, so the default
     * is pinned through the gate it feeds): EV and an unconfirmed car keep km/% and the consumption.
     */
    @Test
    fun `only a confirmed hybrid swaps the right slots for fuel`() {
        assertFalse(widgetShowsFuel(VehicleKind.EV))
        assertFalse(widgetShowsFuel(VehicleKind.UNKNOWN))
        assertTrue(widgetShowsFuel(VehicleKind.HYBRID))
    }

    @Test
    fun `the tank slot shows the car's percent or a dash`() {
        assertEquals("54%", widgetFuelPercentText(54))
        assertEquals("0%", widgetFuelPercentText(0))
        assertEquals("—", widgetFuelPercentText(null))
    }

    @Test
    fun `the fuel range slot shows bare km or a dash`() {
        assertEquals("512", widgetFuelRangeText(512))
        assertEquals("—", widgetFuelRangeText(null))
    }

    @Test
    fun `idle litres keep their value without a rate`() {
        val usage = mapOf(UsageMetric.FUEL to MetricCoverage(0.6, 0.0, 1000L, false)).petrolPresentation()!!
        assertEquals(0.6, usage.litres, 0.0)
        assertNull(usage.litresPer100Km)
        assertFalse(usage.litresPartial)
    }

    @Test
    fun `known zero differs from missing and gives zero rate if paired with distance`() {
        val known = MetricCoverage(0.0, 25.0, 1000L, false)
        val usage = mapOf(UsageMetric.FUEL to known).petrolPresentation()!!
        assertEquals(0.0, usage.litres, 0.0)
        assertEquals(0.0, usage.litresPer100Km!!, 0.0)
        assertNull(mapOf(UsageMetric.FUEL to known.copy(amountKnown = false)).petrolPresentation())
        assertNull(emptyMap<UsageMetric, MetricCoverage>().petrolPresentation())
    }

    @Test
    fun `missing distance can make the rate partial even with a complete litre subtotal`() {
        val fuel = MetricCoverage(3.0, 40.0, 1000L, false, distanceMatchedAmount = 2.0)
        val usage = mapOf(UsageMetric.FUEL to fuel).petrolPresentation()!!
        assertEquals(3.0, usage.litres, 0.0)
        assertEquals(5.0, usage.litresPer100Km!!, 0.0)
        assertFalse(usage.litresPartial)
        assertTrue(usage.ratePartial)
    }
}
