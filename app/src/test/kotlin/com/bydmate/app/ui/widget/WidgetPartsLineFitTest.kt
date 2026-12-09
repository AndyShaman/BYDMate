package com.bydmate.app.ui.widget

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetPartsLineFitTest {
    @Test
    fun keepsPartsLineWhenAllRowsFit() {
        assertTrue(widgetRowsFit(listOf(40, 1, 80, 1, 40), maxHeight = 162))
        assertTrue(widgetRowsFit(listOf(40, 1, 80, 1, 40), maxHeight = 200))
    }

    @Test
    fun dropsPartsLineWhenRowsAreTooTall() {
        assertFalse(widgetRowsFit(listOf(40, 1, 80, 1, 40), maxHeight = 161))
    }
}
