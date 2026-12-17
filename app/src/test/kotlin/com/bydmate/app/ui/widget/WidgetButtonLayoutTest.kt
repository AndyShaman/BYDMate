package com.bydmate.app.ui.widget

import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetButtonLayoutTest {

    @Test fun `expanded window keeps width and adds one pocket to height`() {
        val box = WidgetButtonLayout.expandedWindow(
            collapsedX = 800, collapsedY = 400,
            panelWpx = 260, panelHpx = 108,
            buttonPx = 50, gapPx = 12,
            screenW = 1920, screenH = 1200,
        )
        assertEquals(260, box.width)
        assertEquals(108 + 62, box.height)
    }

    @Test fun `expanded window keeps x and y fixed so panel stays put`() {
        val box = WidgetButtonLayout.expandedWindow(
            collapsedX = 800, collapsedY = 400,
            panelWpx = 260, panelHpx = 108,
            buttonPx = 50, gapPx = 12,
            screenW = 1920, screenH = 1200,
        )
        assertEquals(800, box.x)
        assertEquals(400, box.y)
    }

    @Test fun `near the left edge x is unchanged since the window does not grow left`() {
        val box = WidgetButtonLayout.expandedWindow(
            collapsedX = 20, collapsedY = 400,
            panelWpx = 260, panelHpx = 108,
            buttonPx = 50, gapPx = 12,
            screenW = 1920, screenH = 1200,
        )
        assertEquals(20, box.x)
        assertEquals(260, box.width)
    }

    @Test fun `near the bottom edge the expanded window is clamped to fit`() {
        val box = WidgetButtonLayout.expandedWindow(
            collapsedX = 800, collapsedY = 1160,
            panelWpx = 260, panelHpx = 108,
            buttonPx = 50, gapPx = 12,
            screenW = 1920, screenH = 1200,
        )
        assertEquals(1200 - (108 + 62), box.y)
    }

    @Test fun `scaledPx matches Compose roundToPx without double truncation or float order drift`() {
        // 260dp at density 1.75, scale 0.7 -> 318.5 -> 319 (double toInt gave 318)
        assertEquals(319, WidgetButtonLayout.scaledPx(dp = 260, density = 1.75f, scale = 0.7f))
        // 260dp at density 1.25, scale 1.3 -> Compose computes 260 * (1.25f * 1.3f) = 422.5 -> 423
        assertEquals(423, WidgetButtonLayout.scaledPx(dp = 260, density = 1.25f, scale = 1.3f))
        // 50dp at density 1.5, scale 0.75 -> 56.25 -> 56 (truncating 50*0.75 first gave 55)
        assertEquals(56, WidgetButtonLayout.scaledPx(dp = 50, density = 1.5f, scale = 0.75f))
        // Expanded total height rounds once over 170dp (1.25 * 0.7 = 0.875 -> 148.75 -> 149, not 95+44+11=150)
        assertEquals(149, WidgetButtonLayout.expandedHeightPx(density = 1.25f, scale = 0.7f))
        // Never returns 0 even for degenerate inputs
        assertEquals(1, WidgetButtonLayout.scaledPx(dp = 1, density = 0.1f, scale = 0.1f))
    }
}
