package com.bydmate.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import com.bydmate.app.ui.components.CapsuleTouchTargetMin
import com.bydmate.app.ui.components.SocGaugeArcStroke
import com.bydmate.app.ui.components.SocGaugeStroke
import com.bydmate.app.ui.components.SocGaugeTrackStroke
import com.bydmate.app.ui.components.socUsesHealthyGradient
import com.bydmate.app.ui.trips.chartBarGradientColors
import com.bydmate.app.ui.trips.isPer100MetricEnabled
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

        val cardBg = polish.glassBottom.compositeOver(colors.navyDeep)
        assertReadable("$name textPrimary on wellBackground", colors.textPrimary, polish.wellBackground, cardBg)
        assertReadable("$name textSecondary on wellBackground", colors.textSecondary, polish.wellBackground, cardBg)
        assertReadable("$name accentGreen on wellBackground", colors.accentGreen, polish.wellBackground, cardBg)
        assertReadable("$name socYellow on wellBackground", colors.socYellow, polish.wellBackground, cardBg)
        if (colors.isLight) {
            assertReadable("$name textMuted on wellBackground", colors.textMuted, polish.wellBackground, cardBg)
        }
        assertReadable("$name textPrimary on warning TyreTile", colors.textPrimary, colors.socYellowBg, cardBg)
    }

    @Test
    fun `chartBarGradientColors preserves vertical fade and readable top contrast in dark and light`() {
        assertChartBarGradient("Dark", DarkBydColors, DarkBydPolishColors)
        assertChartBarGradient("Light", LightBydColors, LightBydPolishColors)
    }

    private fun assertChartBarGradient(name: String, colors: BydColors, polish: BydPolishColors) {
        val wellBg = polish.wellBackground.compositeOver(colors.navyDeep)
        val stateAlphas = listOf(0.90f, 1.0f, 0.35f)
        for (alpha in stateAlphas) {
            val (top, bottom) = chartBarGradientColors(polish, alpha)
            assertNotEquals("$name bar gradient collapsed at alpha=$alpha", top, bottom)
            if (colors.isLight) {
                assertTrue(
                    "$name bar top alpha (${top.alpha}) must be >= bottom (${bottom.alpha}) at alpha=$alpha",
                    top.alpha >= bottom.alpha,
                )
            } else {
                assertTrue(
                    "$name bar top alpha (${top.alpha}) must exceed bottom (${bottom.alpha}) at alpha=$alpha",
                    top.alpha > bottom.alpha,
                )
            }
            val minTopContrast = if (alpha >= 0.90f) 3.0f else 1.6f
            val topRatio = contrastRatio(top.compositeOver(wellBg), wellBg)
            assertTrue(
                "$name bar top contrast $topRatio < $minTopContrast at alpha=$alpha",
                topRatio >= minTopContrast,
            )
        }
    }

    @Test
    fun `socUsesHealthyGradient keeps warning and critical levels pure semantic color`() {
        assertFalse(socUsesHealthyGradient(-5))
        assertFalse(socUsesHealthyGradient(0))
        assertFalse(socUsesHealthyGradient(9))
        assertFalse(socUsesHealthyGradient(19))
        assertTrue(socUsesHealthyGradient(20))
        assertTrue(socUsesHealthyGradient(74))
        assertTrue(socUsesHealthyGradient(100))
        assertTrue(socUsesHealthyGradient(120))
    }

    @Test
    fun `isPer100MetricEnabled disables per-100 consumption tab for stops-only filter`() {
        assertFalse(isPer100MetricEnabled(stopsOnly = true))
        assertTrue(isPer100MetricEnabled(stopsOnly = false))
    }

    @Test
    fun `soc gauge track stays within clearance stroke and capsule touch targets meet 48 dp`() {
        assertEquals(SocGaugeStroke, SocGaugeTrackStroke)
        assertTrue(SocGaugeArcStroke <= SocGaugeTrackStroke)
        assertTrue(CapsuleTouchTargetMin >= 48.dp)
    }
}
