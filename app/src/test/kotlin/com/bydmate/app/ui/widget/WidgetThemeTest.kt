package com.bydmate.app.ui.widget

import com.bydmate.app.ui.theme.DarkBydColors
import com.bydmate.app.ui.theme.DarkWidgetCalmColors
import com.bydmate.app.ui.theme.LightBydColors
import com.bydmate.app.ui.theme.LightWidgetCalmColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WidgetThemeTest {

    @Test
    fun `theme keys are unique and resolve back`() {
        assertEquals(WidgetTheme.entries.size, WidgetTheme.entries.map { it.key }.toSet().size)
        for (theme in WidgetTheme.entries) assertEquals(theme, WidgetTheme.fromKey(theme.key))
        assertNull(WidgetTheme.fromKey("bogus"))
        assertNull(WidgetTheme.fromKey(null))
    }

    @Test
    fun `classic always shows the status border, the snake while listening`() {
        for (status in Status.entries) {
            assertEquals(WidgetOutline.STATUS_STATIC, widgetOutline(WidgetTheme.CLASSIC, status, listening = false))
            assertEquals(WidgetOutline.STATUS_SNAKE, widgetOutline(WidgetTheme.CLASSIC, status, listening = true))
        }
    }

    @Test
    fun `calm has no outline until the status is critical`() {
        assertEquals(WidgetOutline.NONE, widgetOutline(WidgetTheme.CALM, Status.OK, listening = false))
        assertEquals(WidgetOutline.NONE, widgetOutline(WidgetTheme.CALM, Status.WARN, listening = false))
        assertEquals(WidgetOutline.NONE, widgetOutline(WidgetTheme.CALM, Status.NO_DATA, listening = false))
        assertEquals(WidgetOutline.CRITICAL, widgetOutline(WidgetTheme.CALM, Status.CRIT, listening = false))
    }

    @Test
    fun `calm pulses while listening whatever the status`() {
        for (status in Status.entries) {
            assertEquals(WidgetOutline.LISTENING_PULSE, widgetOutline(WidgetTheme.CALM, status, listening = true))
        }
    }

    @Test
    fun `soc and 12V report their own status`() {
        assertEquals(Status.NO_DATA, socStatus(null))
        assertEquals(Status.OK, socStatus(20))
        assertEquals(Status.WARN, socStatus(19))
        assertEquals(Status.WARN, socStatus(10))
        assertEquals(Status.CRIT, socStatus(9))
        assertEquals(Status.NO_DATA, v12Status(null))
        assertEquals(Status.OK, v12Status(12.5))
        assertEquals(Status.WARN, v12Status(12.49))
        assertEquals(Status.WARN, v12Status(12.0))
        assertEquals(Status.CRIT, v12Status(11.99))
    }

    @Test
    fun `classic colours soc by status and leaves the 12V value plain`() {
        val style = widgetStyle(WidgetTheme.CLASSIC, DarkBydColors)
        assertEquals(DarkBydColors.socGreen, style.socColor(80))
        assertEquals(DarkBydColors.socRed, style.socColor(5))
        assertEquals(DarkBydColors.textMuted, style.socColor(null))
        assertEquals(DarkBydColors.textPrimary, style.v12Color(11.0))
        assertEquals(DarkBydColors.textMuted, style.v12IconColor(11.0))
    }

    @Test
    fun `calm colours only the value that is out of range`() {
        val style = widgetStyle(WidgetTheme.CALM, DarkBydColors)
        val calm = DarkWidgetCalmColors
        assertEquals(calm.text, style.socColor(80))
        assertEquals(DarkBydColors.socYellow, style.socColor(15))
        assertEquals(DarkBydColors.socRed, style.socColor(5))
        assertEquals(calm.text, style.v12Color(13.6))
        assertEquals(calm.icon, style.v12IconColor(13.6))
        assertEquals(DarkBydColors.socYellow, style.v12Color(12.2))
        assertEquals(DarkBydColors.socYellow, style.v12IconColor(12.2))
        assertEquals(calm.text, style.v12Color(null))
    }

    @Test
    fun `opacity fades the whole classic widget but only the calm card`() {
        assertEquals(0.5f, widgetStyle(WidgetTheme.CLASSIC, DarkBydColors, 0.5f).contentAlpha, 0.001f)
        assertEquals(1f, widgetStyle(WidgetTheme.CALM, DarkBydColors, 0.5f).contentAlpha, 0.001f)
    }

    @Test
    fun `calm fill is as designed at the default, solid at 100 percent and thinner below`() {
        val default = WidgetTheme.CALM.defaultAlpha
        assertEquals(0.5f, calmFillAlpha(0.5f, default), 0.001f)
        assertEquals(1f, calmFillAlpha(0.5f, 1f), 0.001f)
        assertEquals(0.25f, calmFillAlpha(0.5f, default / 2), 0.001f)
    }

    @Test
    fun `calm backs a warning with a denser card, a critical value with a solid one`() {
        assertEquals(0f, widgetAlphaFloor(WidgetTheme.CALM, Status.OK), 0f)
        assertEquals(0f, widgetAlphaFloor(WidgetTheme.CALM, Status.NO_DATA), 0f)
        assertEquals(0.9f, widgetAlphaFloor(WidgetTheme.CALM, Status.WARN), 0f)
        assertEquals(1f, widgetAlphaFloor(WidgetTheme.CALM, Status.CRIT), 0f)
        for (status in Status.entries) assertEquals(0f, widgetAlphaFloor(WidgetTheme.CLASSIC, status), 0f)
    }

    @Test
    fun `calm follows the light theme`() {
        assertEquals(LightWidgetCalmColors.text, widgetStyle(WidgetTheme.CALM, LightBydColors).text)
        assertEquals(DarkWidgetCalmColors.text, widgetStyle(WidgetTheme.CALM, DarkBydColors).text)
    }
}
