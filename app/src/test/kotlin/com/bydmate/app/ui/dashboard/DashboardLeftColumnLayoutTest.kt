package com.bydmate.app.ui.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardLeftColumnLayoutTest {

    @Test
    fun `when height has spare room rows sit above lower cards and separated below gauge`() {
        val placement = computeLeftColumnPlacement(
            width = 400,
            targetHeight = 560,
            minGaugePx = 120,
            maxGaugePx = 180,
            rowsHeight = 96,
            cardsHeight = 170,
            rowsToCardsGapPx = 12,
        )

        assertEquals(180, placement.gaugeSize)
        assertEquals(390, placement.cardsY)
        assertEquals(282, placement.rowsY)
        assertTrue(
            "expected visual air between gauge (${placement.gaugeSize}) and rows (${placement.rowsY})",
            placement.rowsY > placement.gaugeSize,
        )
        assertEquals(560, placement.totalHeight)
    }

    @Test
    fun `gauge yields to width when column is narrower than maxGaugePx`() {
        val placement = computeLeftColumnPlacement(
            width = 150,
            targetHeight = 560,
            minGaugePx = 120,
            maxGaugePx = 180,
            rowsHeight = 96,
            cardsHeight = 170,
            rowsToCardsGapPx = 12,
        )

        assertTrue("gaugeSize (${placement.gaugeSize}) must not exceed width", placement.gaugeSize <= 150)
        assertEquals(150, placement.gaugeSize)
        assertEquals(390, placement.cardsY)
        assertEquals(282, placement.rowsY)
        assertTrue(placement.rowsY > placement.gaugeSize)
        assertEquals(560, placement.totalHeight)
    }

    @Test
    fun `when height is tight gauge yields without overlapping rows or cards`() {
        val rowsHeight = 130
        val cardsHeight = 200
        val placement = computeLeftColumnPlacement(
            width = 400,
            targetHeight = 460,
            minGaugePx = 120,
            maxGaugePx = 180,
            rowsHeight = rowsHeight,
            cardsHeight = cardsHeight,
            rowsToCardsGapPx = 12,
        )

        assertEquals(130, placement.gaugeSize)
        assertTrue(placement.gaugeSize in 120..180)
        assertTrue(
            "rows (${placement.rowsY}) must never overlap gauge (${placement.gaugeSize})",
            placement.rowsY >= placement.gaugeSize,
        )
        assertTrue(
            "cards (${placement.cardsY}) must never overlap rows (${placement.rowsY} + $rowsHeight)",
            placement.cardsY >= placement.rowsY + rowsHeight,
        )
        assertEquals(460, placement.totalHeight)
    }

    @Test
    fun `when content overflows even at minGaugePx column grows cleanly with zero overlap`() {
        val minGaugePx = 120
        val rowsHeight = 130
        val cardsHeight = 200
        val placement = computeLeftColumnPlacement(
            width = 400,
            targetHeight = 360,
            minGaugePx = minGaugePx,
            maxGaugePx = 180,
            rowsHeight = rowsHeight,
            cardsHeight = cardsHeight,
            rowsToCardsGapPx = 12,
        )

        assertEquals(minGaugePx, placement.gaugeSize)
        assertEquals(minGaugePx, placement.rowsY)
        assertEquals(minGaugePx + rowsHeight, placement.cardsY)
        assertEquals(minGaugePx + rowsHeight + cardsHeight, placement.totalHeight)
    }
}
