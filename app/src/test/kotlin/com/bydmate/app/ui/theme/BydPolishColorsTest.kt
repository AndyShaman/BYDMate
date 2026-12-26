package com.bydmate.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies contrast and non-degeneracy invariants of the Design System v5.2 polish tokens
 * across both Dark and Light palettes so text on glass cards, trip rows, and active capsule pills
 * stays readable at a glance.
 */
class BydPolishColorsTest {

    private fun contrastRatio(fg: Color, bg: Color): Float {
        val l1 = fg.luminance()
        val l2 = bg.luminance()
        return (maxOf(l1, l2) + 0.05f) / (minOf(l1, l2) + 0.05f)
    }

    private fun assertReadable(label: String, fg: Color, bg: Color, backdrop: Color, minRatio: Float = 4.5f) {
        val flattened = bg.compositeOver(backdrop)
        val ratio = contrastRatio(fg, flattened)
        assertTrue("$label contrast $ratio < $minRatio", ratio >= minRatio)
    }

    @Test
    fun `bydPolishColors resolves distinct dark and light sets`() {
        assertEquals(DarkBydPolishColors, bydPolishColors(isLight = false))
        assertEquals(LightBydPolishColors, bydPolishColors(isLight = true))
        assertTrue(LightBydPolishColors.glassTop.luminance() > DarkBydPolishColors.glassTop.luminance())
        assertTrue(LightBydPolishColors.wellBackground.luminance() > DarkBydPolishColors.wellBackground.luminance())
    }

    @Test
    fun `dark polish surfaces keep text and active accents WCAG AA readable`() {
        assertPolishContrast("Dark", DarkBydColors, DarkBydPolishColors)
    }

    @Test
    fun `light polish surfaces keep text and active accents WCAG AA readable`() {
        assertPolishContrast("Light", LightBydColors, LightBydPolishColors)
    }

    private fun assertPolishContrast(name: String, colors: BydColors, polish: BydPolishColors) {
        assertReadable("$name textPrimary on glassTop", colors.textPrimary, polish.glassTop, colors.navyDark)
        assertReadable("$name textPrimary on glassBottom", colors.textPrimary, polish.glassBottom, colors.navyDeep)
        assertReadable("$name textSecondary on glassTop", colors.textSecondary, polish.glassTop, colors.navyDark)
        assertReadable("$name textPrimary on rowGlassTop", colors.textPrimary, polish.rowGlassTop, colors.navyDark)
        assertReadable("$name textPrimary on rowGlassBottom", colors.textPrimary, polish.rowGlassBottom, colors.navyDeep)
        assertReadable("$name accentGreen on glassBottom", colors.accentGreen, polish.glassBottom, colors.navyDeep)
        assertReadable("$name accentGreen on pillActiveTop", colors.accentGreen, polish.pillActiveTop, colors.navyDark)
        assertReadable("$name accentGreen on pillActiveBottom", colors.accentGreen, polish.pillActiveBottom, colors.navyDark)
        assertReadable("$name textPrimary on wellBackground", colors.textPrimary, polish.wellBackground, colors.navyDark)
    }
}
