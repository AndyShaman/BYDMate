package com.bydmate.app.domain.usage

import com.bydmate.app.data.local.entity.TripEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RealRangeTripSeedTest {
    private fun base() = RealRangeRates.initial("p", RealRangeEstimates(80.0, 800.0), 30, 83.0, 3, 0L)

    @Suppress("LongParameterList") // test factory: every override is optional
    private fun trip(
        start: Long = 1_000L, km: Double? = 50.0, hev: Double? = 0.0, socStart: Int? = 80, socEnd: Int? = 60,
        fuel: Double? = null, temp: Int? = 5,
    ) = TripEntity(
        startTs = start, distanceKm = km, hevKm = hev, socStart = socStart, socEnd = socEnd,
        fuelLiters = fuel, exteriorTemp = temp,
    )

    @Test fun `electric trips need at most 5 percent engine km and 10 points of SoC`() {
        val ok = trip(km = 100.0, hev = 5.0, socStart = 80, socEnd = 60)
        val tooMuchEngine = trip(start = 2L, km = 100.0, hev = 6.0)
        val tooLittleSoc = trip(start = 3L, km = 50.0, hev = 0.0, socStart = 80, socEnd = 71)
        val r = seedFromTrips(base(), listOf(ok, tooMuchEngine, tooLittleSoc), 30)
        assertEquals(1, r.electricTrips)
        assertEquals(95.0, r.rates.electric.all.learnedKm, 1e-9)
        assertEquals(2, r.skippedTrips)
    }

    @Test fun `petrol trips must start at or below engine start plus 2 points with fuel used`() {
        val ok = trip(start = 1L, km = 60.0, hev = 60.0, socStart = 32, socEnd = 30, fuel = 5.0)
        val highSoc = trip(start = 2L, km = 60.0, hev = 60.0, socStart = 33, socEnd = 30, fuel = 5.0)
        val noFuel = trip(start = 3L, km = 60.0, hev = 60.0, socStart = 30, socEnd = 30, fuel = 0.0)
        val r = seedFromTrips(base(), listOf(ok, highSoc, noFuel), 30)
        assertEquals(1, r.petrolTrips)
        assertEquals(0, r.electricTrips)
        assertEquals(60.0, r.rates.petrol.all.learnedKm, 1e-9)
        assertEquals(2, r.skippedTrips)
    }

    @Test fun `trips missing fields are skipped and counted`() {
        val r = seedFromTrips(
            base(),
            listOf(trip(km = null), trip(start = 2L, hev = null), trip(start = 3L, socStart = null), trip(start = 4L, socEnd = null)),
            30,
        )
        assertEquals(4, r.skippedTrips)
        assertEquals(0, r.electricTrips)
        assertEquals(base().electric, r.rates.electric)
        assertNull(r.earliestTripMs)
    }

    @Test fun `trips replay oldest first`() {
        val ts = listOf(
            trip(start = 100L, socStart = 90, socEnd = 70, km = 40.0),
            trip(start = 200L, socStart = 80, socEnd = 70, km = 50.0),
            trip(start = 300L, socStart = 95, socEnd = 60, km = 70.0),
        )
        val sorted = seedFromTrips(base(), ts, 30)
        val shuffled = seedFromTrips(base(), listOf(ts[2], ts[0], ts[1]), 30)
        assertEquals(sorted, shuffled)
        assertEquals(100L, sorted.earliestTripMs)
        assertEquals(3, sorted.rates.learnedDrives)
    }

    @Test fun `seeded km moves evidence`() {
        val ts = listOf(trip(start = 1L, km = 100.0), trip(start = 2L, km = 100.0))
        val r = seedFromTrips(base(), ts, 30)
        assertEquals(200.0, r.rates.electric.all.learnedKm, 1e-9)
        assertEquals(2, r.electricTrips)
        assertTrue(r.rates.learnedWindowIds.isEmpty())
    }

    @Test fun `an outside temperature outside -50 to 70 is ignored`() {
        val r = seedFromTrips(base(), listOf(trip(temp = 99)), 30)
        assertTrue(r.rates.electric.bands.isEmpty())
        assertEquals(1, r.electricTrips)
        val ok = seedFromTrips(base(), listOf(trip(temp = 5)), 30)
        assertTrue(ok.rates.electric.bands.containsKey(TemperatureBand.ZERO_TO_10))
    }
}
