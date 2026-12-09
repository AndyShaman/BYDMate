package com.bydmate.app.ui.stats

import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.AccentOrange
import com.bydmate.app.ui.theme.CardSurface
import com.bydmate.app.ui.widget.contrastRatio
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsChartColorsTest {
    private val pairs = listOf(
        "battery" to (StatsChartColors.batteryBarMuted to AccentGreen),
        "petrol" to (StatsChartColors.petrolBarMuted to AccentOrange),
    )

    @Test fun `muted bars reach 3 to 1 graphics contrast on the card surface`() {
        pairs.forEach { (name, colours) ->
            val ratio = contrastRatio(colours.first, CardSurface)
            assertTrue("$name muted bar is $ratio:1 on CardSurface", ratio >= 3.0)
        }
    }

    @Test fun `muted bars stay clearly dimmer than the current-band bar`() {
        pairs.forEach { (name, colours) ->
            val ratio = contrastRatio(colours.second, colours.first)
            assertTrue("$name current bar is only $ratio:1 against the muted bar", ratio >= 2.0)
        }
    }
}
