package com.bydmate.app.data.automation

import android.location.Location
import com.bydmate.app.perf.BaselineMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SunTimeCalculatorTest {

    private fun locationAt(lat: Double, lon: Double): Location = Location("gps").apply {
        latitude = lat
        longitude = lon
        accuracy = 10f
    }

    @Test
    fun `normal day produces exact DAWN DAY DUSK NIGHT phases around sunrise and sunset`() {
        val minsk = locationAt(53.90, 27.56)
        val zone = ZoneId.of("Europe/Minsk")
        // Minsk on 2025-06-15: sunrise ~04:38, sunset ~21:43.
        assertEquals(TimeOfDay.NIGHT, SunTimeCalculator.currentPhase(minsk, ZonedDateTime.of(2025, 6, 15, 2, 0, 0, 0, zone)))
        assertEquals(TimeOfDay.DAWN, SunTimeCalculator.currentPhase(minsk, ZonedDateTime.of(2025, 6, 15, 4, 15, 0, 0, zone)))
        assertEquals(TimeOfDay.DAWN, SunTimeCalculator.currentPhase(minsk, ZonedDateTime.of(2025, 6, 15, 5, 0, 0, 0, zone)))
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(minsk, ZonedDateTime.of(2025, 6, 15, 12, 0, 0, 0, zone)))
        assertEquals(TimeOfDay.DUSK, SunTimeCalculator.currentPhase(minsk, ZonedDateTime.of(2025, 6, 15, 21, 20, 0, 0, zone)))
        assertEquals(TimeOfDay.DUSK, SunTimeCalculator.currentPhase(minsk, ZonedDateTime.of(2025, 6, 15, 22, 5, 0, 0, zone)))
        assertEquals(TimeOfDay.NIGHT, SunTimeCalculator.currentPhase(minsk, ZonedDateTime.of(2025, 6, 15, 23, 30, 0, 0, zone)))
    }

    @Test
    fun `polar day returns DAY and polar night returns NIGHT`() {
        val svalbard = locationAt(78.22, 15.65)
        val zone = ZoneId.of("Arctic/Longyearbyen")
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(svalbard, ZonedDateTime.of(2025, 6, 21, 0, 30, 0, 0, zone)))
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(svalbard, ZonedDateTime.of(2025, 6, 21, 12, 0, 0, 0, zone)))
        assertEquals(TimeOfDay.NIGHT, SunTimeCalculator.currentPhase(svalbard, ZonedDateTime.of(2025, 12, 21, 12, 0, 0, 0, zone)))
        assertEquals(TimeOfDay.NIGHT, SunTimeCalculator.currentPhase(svalbard, ZonedDateTime.of(2025, 12, 21, 23, 0, 0, 0, zone)))
    }

    @Test
    fun `white nights single-rise day separates pre-rise night and post-rise day`() {
        val murmansk = locationAt(68.97, 33.07)
        val zone = ZoneId.of("Europe/Moscow")
        // 2025-05-19 in Murmansk: sunrise ~01:33, no sunset on that calendar day.
        assertEquals(TimeOfDay.NIGHT, SunTimeCalculator.currentPhase(murmansk, ZonedDateTime.of(2025, 5, 19, 0, 15, 0, 0, zone)))
        assertEquals(TimeOfDay.DAWN, SunTimeCalculator.currentPhase(murmansk, ZonedDateTime.of(2025, 5, 19, 1, 30, 0, 0, zone)))
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(murmansk, ZonedDateTime.of(2025, 5, 19, 14, 0, 0, 0, zone)))
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(murmansk, ZonedDateTime.of(2025, 5, 19, 23, 30, 0, 0, zone)))
    }

    @Test
    fun `cached currentPhase does zero heavy allocations across repeated calls on same day and grid`() {
        val minsk = locationAt(53.901, 27.561)
        val nearby = locationAt(53.902, 27.562) // < 200 m away, same 5.5 km grid bucket
        val zone = ZoneId.of("Europe/Minsk")
        val now = ZonedDateTime.of(2025, 6, 15, 14, 30, 0, 0, zone)

        // Warm cache and thread-alloc measurement helper (avoids first-use JDK reflection inflation)
        repeat(20) {
            SunTimeCalculator.currentPhase(minsk, now)
            BaselineMetrics.threadAllocatedBytes()
        }

        val computesBefore = SunTimeCalculator.computeCount.get()
        val allocBefore = BaselineMetrics.threadAllocatedBytes()
        repeat(200) { i ->
            val loc = if (i % 2 == 0) minsk else nearby
            assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(loc, now))
        }
        val allocBytes = BaselineMetrics.threadAllocatedBytes() - allocBefore
        assertEquals("200 cached calls must trigger 0 SunTimes recomputes", computesBefore, SunTimeCalculator.computeCount.get())
        // Allow small Robolectric shadow dispatch overhead (~96 B/call under full suite),
        // while staying >100x below uncached 12.3 MB allocations.
        assertTrue("Expected < 100 KB allocated for 200 cached calls, got $allocBytes bytes", allocBytes < 100_000L)
    }

    @Test
    fun `different dates timezones and distant coordinates produce accurate distinct phases`() {
        val minsk = locationAt(53.90, 27.56)
        val zoneMinsk = ZoneId.of("Europe/Minsk")
        // 19:00 in June is DAY in Minsk, 19:00 in December is NIGHT in Minsk
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(minsk, ZonedDateTime.of(2025, 6, 15, 19, 0, 0, 0, zoneMinsk)))
        assertEquals(TimeOfDay.NIGHT, SunTimeCalculator.currentPhase(minsk, ZonedDateTime.of(2025, 12, 15, 19, 0, 0, 0, zoneMinsk)))

        // Same local clock 08:00 in UTC vs Asia/Tokyo at Tokyo coordinates
        val tokyo = locationAt(35.68, 139.69)
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(tokyo, ZonedDateTime.of(2025, 6, 15, 8, 0, 0, 0, ZoneId.of("Asia/Tokyo"))))
        assertEquals(TimeOfDay.NIGHT, SunTimeCalculator.currentPhase(tokyo, ZonedDateTime.of(2025, 6, 15, 15, 0, 0, 0, ZoneId.of("UTC"))))
    }

    @Test
    fun `cache hits on same day zone and grid and invalidates on date zone and over 6 km moves`() {
        SunTimeCalculator.clearCache()
        val zoneMinsk = ZoneId.of("Europe/Minsk")
        val base = locationAt(53.901, 27.551)
        val sameBucket = locationAt(53.920, 27.570) // within same 0.05 deg bucket (latBucket=1078, lonBucket=551)
        val day1Morning = ZonedDateTime.of(2025, 6, 15, 9, 0, 0, 0, zoneMinsk)
        val day1Evening = ZonedDateTime.of(2025, 6, 15, 21, 30, 0, 0, zoneMinsk)

        // First call computes once
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(base, day1Morning))
        assertEquals(1, SunTimeCalculator.computeCount.get())

        // Same day, zone, and grid bucket -> cache hit (0 new computes)
        assertEquals(TimeOfDay.DUSK, SunTimeCalculator.currentPhase(sameBucket, day1Evening))
        assertEquals(1, SunTimeCalculator.computeCount.get())

        // Date change -> cache miss (+1 compute)
        val day2 = day1Morning.plusDays(1)
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(base, day2))
        assertEquals(2, SunTimeCalculator.computeCount.get())

        // Timezone change -> cache miss (+1 compute)
        val utcDay1 = ZonedDateTime.of(2025, 6, 15, 10, 0, 0, 0, ZoneId.of("UTC"))
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(base, utcDay1))
        assertEquals(3, SunTimeCalculator.computeCount.get())

        // > 6 km movement north (~0.06 deg = ~6.7 km) -> cache miss (+1 compute)
        val movedNorth = locationAt(53.965, 27.551)
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(movedNorth, day1Morning))
        assertEquals(4, SunTimeCalculator.computeCount.get())

        // Earlier entry (base, day1Morning) is still in the 4-entry LRU -> hit!
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(base, day1Morning))
        assertEquals(4, SunTimeCalculator.computeCount.get())

        // > 6 km movement east (~0.10 deg at 53.9N = ~6.5 km) -> 5th distinct bucket evicts oldest
        val movedEast = locationAt(53.901, 27.660)
        assertEquals(TimeOfDay.DAY, SunTimeCalculator.currentPhase(movedEast, day1Morning))
        assertEquals(5, SunTimeCalculator.computeCount.get())
    }
}
