package com.bydmate.app.ui.components

import androidx.compose.ui.graphics.Color
import com.bydmate.app.ui.theme.DarkBydColors
import com.bydmate.app.ui.theme.LightBydColors
import org.junit.Assert.assertEquals
import org.junit.Test

class ConsumptionColorTest {

    private class Case(val label: String, val value: Double, val good: Double, val bad: Double, val expected: Color)

    @Test
    fun `default thresholds 20-30 pick Good, Mid and Bad, good exclusive and bad inclusive`() {
        val cases = listOf(
            Case("value below good returns Good", 15.0, 20.0, 30.0, DarkBydColors.consumptionGood),
            // good is exclusive (<), so 20.0 itself falls into Mid
            Case("value at good boundary returns Mid", 20.0, 20.0, 30.0, DarkBydColors.consumptionMid),
            // bad is inclusive (<=), so 30.0 itself is Mid
            Case("value at bad boundary returns Mid", 30.0, 20.0, 30.0, DarkBydColors.consumptionMid),
            Case("value above bad returns Bad", 35.0, 20.0, 30.0, DarkBydColors.consumptionBad),
        )
        for (c in cases) {
            assertEquals("case: ${c.label}", c.expected, consumptionColor(c.value, good = c.good, bad = c.bad))
        }
    }

    // Custom user thresholds: with the old hardcoded 20/30 logic each of these would have another colour.
    @Test
    fun `custom user thresholds drive the colour instead of the hardcoded 20-30`() {
        val cases = listOf(
            Case("tightened 15-22: 18 is Mid not Good", 18.0, 15.0, 22.0, DarkBydColors.consumptionMid),
            Case("tightened 15-22: 25 is Bad not Mid", 25.0, 15.0, 22.0, DarkBydColors.consumptionBad),
            Case("relaxed 25-40: 22 is Good not Mid", 22.0, 25.0, 40.0, DarkBydColors.consumptionGood),
            Case("relaxed 25-40: 35 is Mid not Bad", 35.0, 25.0, 40.0, DarkBydColors.consumptionMid),
        )
        for (c in cases) {
            assertEquals("case: ${c.label}", c.expected, consumptionColor(c.value, good = c.good, bad = c.bad))
        }
    }

    @Test
    fun `light palette uses LightBydColors consumption tokens`() {
        val cases = listOf(
            Case("below good returns light Good", 15.0, 20.0, 30.0, LightBydColors.consumptionGood),
            Case("at good boundary returns light Mid", 20.0, 20.0, 30.0, LightBydColors.consumptionMid),
            Case("at bad boundary returns light Mid", 30.0, 20.0, 30.0, LightBydColors.consumptionMid),
            Case("above bad returns light Bad", 35.0, 20.0, 30.0, LightBydColors.consumptionBad),
        )
        for (c in cases) {
            assertEquals(
                "case: ${c.label}",
                c.expected,
                consumptionColor(c.value, good = c.good, bad = c.bad, colors = LightBydColors)
            )
        }
    }
}
