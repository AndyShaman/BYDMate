package com.bydmate.app.ui.widget

import com.bydmate.app.domain.usage.RateBasis
import com.bydmate.app.domain.usage.RealRange
import com.bydmate.app.domain.usage.RealRangeEvidence
import com.bydmate.app.domain.usage.RealRangePart
import com.bydmate.app.domain.usage.RealRangeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WidgetRealRangeTest {
    private fun part(km: Double) = RealRangePart(km, km, km, false, RealRangeEvidence.LEARNED, km, RateBasis.BAND, null)

    private fun range(status: RealRangeStatus = RealRangeStatus.LIVE) = RealRange(
        status = status,
        electric = part(28.2),
        petrol = part(634.6),
        combinedKm = 662.8,
        combinedLowKm = 631.0,
        combinedHighKm = 698.0,
        band = null,
        temperatureEffectPercent = null,
        lastKnownAtWallMs = null,
    )

    @Test
    fun `small widget leads with combined and lists parts`() {
        val lines = widgetRangeLines(range())
        assertEquals("660 km", lines.headline)
        assertEquals("28 battery · 635 petrol", lines.parts)
    }

    @Test
    fun `large widget shows band and parts`() {
        val lines = widgetRangeLines(range())
        assertEquals("likely 630–700", lines.band)
        assertEquals("Battery 28 km", lines.batteryLine)
        assertEquals("Petrol 635 km", lines.petrolLine)
    }

    @Test
    fun `missing range shows a dash`() {
        val lines = widgetRangeLines(null)
        assertEquals("~—", lines.valueText)
        assertEquals("—", lines.headline)
        assertNull(lines.parts)
        assertNull(lines.band)
        assertFalse(lines.lastKnown)
    }

    @Test
    fun `last known is marked`() {
        assertFalse(widgetRangeLines(range()).lastKnown)
        assertTrue(widgetRangeLines(range(RealRangeStatus.LAST_KNOWN)).lastKnown)
    }

    @Test
    fun `default templates match the string resources`() {
        val xml = File("src/main/res/values/strings_widget_range.xml").readText()
        val t = WidgetRangeTemplates.DEFAULT
        listOf(
            "widget_range_headline" to t.headline,
            "widget_range_parts" to t.parts,
            "widget_range_band" to t.band,
            "widget_range_battery" to t.battery,
            "widget_range_petrol" to t.petrol,
            "widget_range_last_known" to t.lastKnown,
        ).forEach { (name, text) -> assertTrue(name, xml.contains(">$text</string>") && xml.contains("name=\"$name\"")) }
    }
}
