package com.bydmate.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BydColorsContrastTest {

    private fun contrastRatio(fg: Color, bg: Color): Float {
        val l1 = fg.luminance()
        val l2 = bg.luminance()
        val maxL = maxOf(l1, l2)
        val minL = minOf(l1, l2)
        return (maxL + 0.05f) / (minL + 0.05f)
    }

    private fun assertWcagAa(label: String, fg: Color, bg: Color) {
        val ratio = contrastRatio(fg, bg)
        assertTrue(
            "$label contrast ratio $ratio is below WCAG AA 4.5:1",
            ratio >= 4.5f
        )
    }

    @Test
    fun `dark and light palettes match approved mock anchors`() {
        assertFalse(DarkBydColors.isLight)
        assertTrue(LightBydColors.isLight)

        assertEquals(Color(0xFF0A1628), DarkBydColors.navyDark)
        assertEquals(Color(0xFFE8EEF5), LightBydColors.navyDark)
        assertEquals(Color(0xFFFFFFFF), LightBydColors.cardSurface)
        assertEquals(Color(0xFF4ADE80), DarkBydColors.accentGreen)
        assertEquals(Color(0xFF15803D), LightBydColors.accentGreen)
    }

    @Test
    fun `dark palette satisfies WCAG AA 4_5 contrast invariants`() {
        assertPaletteContrast("Dark", DarkBydColors)
    }

    @Test
    fun `light palette satisfies WCAG AA 4_5 contrast invariants`() {
        assertPaletteContrast("Light", LightBydColors)
    }

    private fun assertPaletteContrast(paletteName: String, colors: BydColors) {
        assertWcagAa("$paletteName onAccent on accentGreen", colors.onAccent, colors.accentGreen)
        assertWcagAa("$paletteName onDanger on socRed", colors.onDanger, colors.socRed)
        assertWcagAa("$paletteName textPrimary on cardSurface", colors.textPrimary, colors.cardSurface)
        assertWcagAa("$paletteName textPrimary on cardSurfaceElevated", colors.textPrimary, colors.cardSurfaceElevated)
        assertWcagAa("$paletteName textPrimary on navyDark", colors.textPrimary, colors.navyDark)
        assertWcagAa("$paletteName textSecondary on cardSurface", colors.textSecondary, colors.cardSurface)
        assertWcagAa("$paletteName textSecondary on cardSurfaceElevated", colors.textSecondary, colors.cardSurfaceElevated)
        assertWcagAa("$paletteName accentGreen on cardSurface", colors.accentGreen, colors.cardSurface)
    }
}
