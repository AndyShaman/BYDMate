package com.bydmate.app.ui.components

import androidx.compose.ui.graphics.Color
import com.bydmate.app.ui.theme.DarkBydColors
import com.bydmate.app.ui.theme.LightBydColors
import org.junit.Assert.assertEquals
import org.junit.Test

class SocColorTest {

    @Test
    fun `green from 20, yellow from 10 to 19, red below 10`() {
        class Case(val label: String, val soc: Int, val expected: Color)
        val cases = listOf(
            Case("20% is green", 20, DarkBydColors.socGreen),
            Case("19% is yellow", 19, DarkBydColors.socYellow),
            Case("10% is yellow", 10, DarkBydColors.socYellow),
            Case("9% is red", 9, DarkBydColors.socRed),
        )
        for (c in cases) {
            assertEquals("case: ${c.label}", c.expected, socColor(c.soc))
        }
    }

    @Test
    fun `light palette uses LightBydColors soc tokens`() {
        class Case(val label: String, val soc: Int, val expected: Color)
        val cases = listOf(
            Case("20% is light green", 20, LightBydColors.socGreen),
            Case("19% is light yellow", 19, LightBydColors.socYellow),
            Case("10% is light yellow", 10, LightBydColors.socYellow),
            Case("9% is light red", 9, LightBydColors.socRed),
        )
        for (c in cases) {
            assertEquals("case: ${c.label}", c.expected, socColor(c.soc, colors = LightBydColors))
        }
    }
}
