package com.bydmate.app.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RedesignTokensTest {

    @Test fun `pxToDp divides by the given density`() {
        assertEquals(117.33f, pxToDp(176, 1.5f).value, 0.01f)
        assertEquals(88f, pxToDp(176, 2.0f).value, 0.0f)
        assertEquals(176f, pxToDp(176, 1.0f).value, 0.0f)
    }

    @Test fun `pxToSp divides by density only`() {
        assertEquals(16f, pxToSp(24, 1.5f).value, 0.0f)
        assertEquals(12f, pxToSp(24, 2.0f).value, 0.0f)
    }

    @Test fun `every spacing and radius token is a whole multiple of the 4 px grid`() {
        listOf(RedesignPx.GRID, RedesignPx.CARD_RADIUS, RedesignPx.CARD_PADDING, RedesignPx.GAP).forEach {
            assertTrue("$it is not on the 4 px grid", it % 4 == 0)
        }
    }
}
