package com.bydmate.app.ui.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ceil

class WidgetFitScaleTest {

    @Test
    fun `content that already fits stays at full scale with a single probe`() {
        var probes = 0
        val scale = resolveWidgetFitScale(
            availableWidthPx = 232,
            availableHeightPx = 92,
        ) { s ->
            probes++
            WidgetContentMeasurement(
                rowWidthsPx = listOf((198 * s).toInt(), (205 * s).toInt(), (165 * s).toInt()),
                totalHeightPx = (78 * s).toInt(),
            )
        }
        assertEquals(1f, scale, 0.0001f)
        assertEquals(1, probes)
    }

    @Test
    fun `horizontal overflow on any single row scales the whole widget symmetrically`() {
        val scale = computeWidgetFitScale(
            availableWidthPx = 232,
            availableHeightPx = 92,
            rowWidthsPx = listOf(260, 200, 170),
            totalContentHeightPx = 78,
        )
        assertEquals(232f / 260f, scale, 0.0001f)
    }

    @Test
    fun `vertical overflow shrinks symmetrically by height ratio`() {
        val scale = computeWidgetFitScale(
            availableWidthPx = 232,
            availableHeightPx = 92,
            rowWidthsPx = listOf(190, 210, 160),
            totalContentHeightPx = 115,
        )
        assertEquals(92f / 115f, scale, 0.0001f)
    }

    @Test
    fun `when both width and height overflow the tighter ratio wins`() {
        val scale = computeWidgetFitScale(
            availableWidthPx = 232,
            availableHeightPx = 92,
            rowWidthsPx = listOf(250, 240, 180), // width ratio = 0.928
            totalContentHeightPx = 115,          // height ratio = 0.800
        )
        assertEquals(92f / 115f, scale, 0.0001f)
    }

    @Test
    fun `hinting overshoot on small widget scale is refined until measured width fits`() {
        // Simulate FreeType integer glyph advance snapping: each of 24 monospace glyphs rounds up
        // to the next integer pixel, so a linear ratio from 1f can still overshoot by several px.
        val availableH = 96
        fun hintedWidth(scale: Float): Int {
            val glyphPx = ceil(9.8f * scale).toInt()
            val fixedIconsAndGapsPx = ceil(48f * scale).toInt()
            return 24 * glyphPx + fixedIconsAndGapsPx
        }
        for (availableW in listOf(243, 223)) {
            val scale = resolveWidgetFitScale(
                availableWidthPx = availableW,
                availableHeightPx = availableH,
            ) { s ->
                WidgetContentMeasurement(
                    rowWidthsPx = listOf(hintedWidth(s), (200 * s).toInt(), (170 * s).toInt()),
                    totalHeightPx = (78 * s).toInt(),
                )
            }
            assertTrue("scale should shrink below 1f for $availableW, got $scale", scale < 1f)
            assertTrue(
                "refined scale $scale must fit hinted row width (${hintedWidth(scale)}px <= ${availableW}px)",
                hintedWidth(scale) <= availableW,
            )
        }
    }

    @Test
    fun `extreme overflow clamps at minimum scale without extra probes`() {
        var probes = 0
        val scale = resolveWidgetFitScale(
            availableWidthPx = 100,
            availableHeightPx = 40,
        ) { _ ->
            probes++
            WidgetContentMeasurement(rowWidthsPx = listOf(500), totalHeightPx = 200)
        }
        assertEquals(WIDGET_FIT_SCALE_MIN, scale, 0.0001f)
        assertEquals(1, probes)
    }

    @Test
    fun `non-positive container bounds fail soft to full scale without probing`() {
        var probes = 0
        val scale = resolveWidgetFitScale(
            availableWidthPx = 0,
            availableHeightPx = 92,
        ) { _ ->
            probes++
            WidgetContentMeasurement(rowWidthsPx = listOf(300), totalHeightPx = 80)
        }
        assertEquals(1f, scale, 0.0001f)
        assertEquals(0, probes)
    }
}
