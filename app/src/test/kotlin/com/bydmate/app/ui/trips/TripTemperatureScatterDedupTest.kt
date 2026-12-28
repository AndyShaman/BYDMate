package com.bydmate.app.ui.trips

import androidx.compose.ui.graphics.Color
import com.bydmate.app.domain.trips.TripTemperatureStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TripTemperatureScatterDedupTest {

    private val defaultBounds = ScatterPlotBounds(
        leftPad = 60f,
        topPad = 9f,
        plotWidth = 800f,
        plotHeight = 400f,
    )

    @Test
    fun `empty points or degenerate bounds produce empty output`() {
        val emptyStats = TripTemperatureStats(emptyList())
        assertTrue(deduplicateScatterDots(emptyStats, emptyList(), defaultBounds).isEmpty())

        val stats = TripTemperatureStats(
            listOf(TripTemperatureStats.Trip(tempC = 10.0, kwhPer100km = 18.0, km = 12.0))
        )
        val zeroBounds = defaultBounds.copy(plotWidth = 0f)
        assertTrue(deduplicateScatterDots(stats, listOf(Color.Green), zeroBounds).isEmpty())
    }

    @Test
    fun `overlapping points in same 2px cell collapse and preserve big flag`() {
        // Two trips with identical temperature and consumption: one short (big=false), one long (big=true).
        val tripsSmallThenBig = listOf(
            TripTemperatureStats.Trip(tempC = 10.0, kwhPer100km = 18.0, km = 10.0),
            TripTemperatureStats.Trip(tempC = 10.0, kwhPer100km = 18.0, km = 35.0),
        )
        val stats1 = TripTemperatureStats(tripsSmallThenBig)
        val dots1 = deduplicateScatterDots(
            stats = stats1,
            pointColors = listOf(Color.Green, Color.Blue),
            bounds = defaultBounds,
        )
        assertEquals(1, dots1.size)
        assertTrue("Long trip must upgrade cell to big=true", dots1[0].big)

        // Reverse order: big first, then small must still stay big=true.
        val tripsBigThenSmall = listOf(
            TripTemperatureStats.Trip(tempC = 10.0, kwhPer100km = 18.0, km = 35.0),
            TripTemperatureStats.Trip(tempC = 10.0, kwhPer100km = 18.0, km = 10.0),
        )
        val stats2 = TripTemperatureStats(tripsBigThenSmall)
        val dots2 = deduplicateScatterDots(
            stats = stats2,
            pointColors = listOf(Color.Blue, Color.Green),
            bounds = defaultBounds,
        )
        assertEquals(1, dots2.size)
        assertTrue("Small trip must not downgrade an existing big=true cell", dots2[0].big)
    }

    @Test
    fun `distinct coordinates remain separate dots with original small or big flags`() {
        val trips = listOf(
            TripTemperatureStats.Trip(tempC = -10.0, kwhPer100km = 28.0, km = 10.0),
            TripTemperatureStats.Trip(tempC = 20.0, kwhPer100km = 16.0, km = 30.0),
        )
        val stats = TripTemperatureStats(trips)
        val dots = deduplicateScatterDots(
            stats = stats,
            pointColors = listOf(Color.Red, Color.Green),
            bounds = defaultBounds,
        )
        assertEquals(2, dots.size)
        assertFalse(dots[0].big)
        assertTrue(dots[1].big)
    }

    @Test
    fun `5000 dense trips reduce drawCircle count by at least 5x`() {
        val trips = List(5000) { i ->
            TripTemperatureStats.Trip(
                tempC = -15.0 + (i % 50),
                kwhPer100km = 14.0 + (i % 18) * 0.7,
                km = 6.0 + (i % 45),
            )
        }
        val stats = TripTemperatureStats(trips)
        val colors = List(stats.points.size) { Color.Green }
        val dots = deduplicateScatterDots(stats, colors, defaultBounds)
        assertEquals(5000, stats.points.size)
        assertTrue("Expected <= 800 deduplicated dots, got ${dots.size}", dots.size <= 800)
        assertTrue("Expected >= 5x reduction", stats.points.size / dots.size >= 5)
    }
}
