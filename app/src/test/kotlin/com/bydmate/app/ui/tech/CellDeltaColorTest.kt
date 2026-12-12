package com.bydmate.app.ui.tech

import androidx.compose.ui.graphics.Color
import com.bydmate.app.ui.theme.DarkBydColors
import com.bydmate.app.ui.theme.LightBydColors
import org.junit.Assert.assertEquals
import org.junit.Test

class CellDeltaColorTest {

    // --- Inside the LFP diagnostic band (SOC 20-80%) ---

    @Test
    fun `in band the delta is green below 50 mV, yellow from 50 to just under 90, red from 90`() {
        class Case(val label: String, val delta: Double, val expected: Color)
        val cases = listOf(
            Case("delta below 50 mV is green", 0.049, DarkBydColors.accentGreen),
            Case("delta at 50 mV is yellow", 0.050, DarkBydColors.socYellow),
            Case("delta just below 90 mV is yellow", 0.089, DarkBydColors.socYellow),
            Case("delta at 90 mV is red", 0.090, DarkBydColors.socRed),
        )
        for (c in cases) {
            assertEquals("case: ${c.label}", c.expected, cellDeltaColor(c.delta, soc = 50))
        }
    }

    @Test
    fun `real voltage subtraction hits exact boundaries despite fp noise`() {
        // The panel feeds max-min directly: 3.43 - 3.34 = 0.0899999… in IEEE 754,
        // which without rounding would misread a true 90 mV delta as yellow.
        assertEquals(DarkBydColors.socRed, cellDeltaColor(3.43 - 3.34, soc = 50))
        assertEquals(DarkBydColors.socYellow, cellDeltaColor(3.39 - 3.34, soc = 50))
        assertEquals(DarkBydColors.accentGreen, cellDeltaColor(3.384 - 3.34, soc = 50))
    }

    @Test
    fun `band boundaries 20 and 80 are inclusive`() {
        assertEquals(DarkBydColors.socRed, cellDeltaColor(0.350, soc = 20))
        assertEquals(DarkBydColors.socRed, cellDeltaColor(0.350, soc = 80))
    }

    // --- Outside the band: neutral, no warnings (issue #113) ---

    @Test
    fun `at full charge a large delta is neutral`() {
        // 350 mV near 100% SOC is normal LFP top-of-charge divergence, not a defect.
        assertEquals(DarkBydColors.textPrimary, cellDeltaColor(0.350, soc = 100))
    }

    @Test
    fun `just outside the band is neutral`() {
        assertEquals(DarkBydColors.textPrimary, cellDeltaColor(0.350, soc = 19))
        assertEquals(DarkBydColors.textPrimary, cellDeltaColor(0.350, soc = 81))
    }

    @Test
    fun `unknown soc is neutral`() {
        assertEquals(DarkBydColors.textPrimary, cellDeltaColor(0.350, soc = null))
    }

    @Test
    fun `unknown delta is neutral`() {
        assertEquals(DarkBydColors.textPrimary, cellDeltaColor(null, soc = 50))
    }

    @Test
    fun `light palette uses LightBydColors tokens`() {
        assertEquals(LightBydColors.accentGreen, cellDeltaColor(0.049, soc = 50, colors = LightBydColors))
        assertEquals(LightBydColors.socYellow, cellDeltaColor(0.050, soc = 50, colors = LightBydColors))
        assertEquals(LightBydColors.socRed, cellDeltaColor(0.090, soc = 50, colors = LightBydColors))
        assertEquals(LightBydColors.textPrimary, cellDeltaColor(0.350, soc = 100, colors = LightBydColors))
        assertEquals(LightBydColors.textPrimary, cellDeltaColor(null, soc = 50, colors = LightBydColors))
    }
}
