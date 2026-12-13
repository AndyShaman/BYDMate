package com.bydmate.app.domain.calculator

import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.trips.TripEnergySource
import org.junit.Assert.assertEquals
import org.junit.Test

class RangeHistoryMathTest {

    @Suppress("LongParameterList") // test fixture builder with sensible defaults
    private fun trip(
        index: Int,
        distanceKm: Double?,
        kwhConsumed: Double?,
        socStart: Int? = 80,
        socEnd: Int? = 70,
        exteriorTemp: Int? = null,
        energySource: String? = TripEnergySource.ENERGYDATA,
    ): TripEntity {
        val start = 1_000_000L + index * 100_000L
        return TripEntity(
            startTs = start,
            endTs = start + 50_000L,
            distanceKm = distanceKm,
            kwhConsumed = kwhConsumed,
            socStart = socStart,
            socEnd = socEnd,
            exteriorTemp = exteriorTemp,
            energySource = energySource,
        )
    }

    @Test fun `effectiveCapacityKwh falls back to nominal times sohFactor when fewer than 5 qualifying trips`() {
        val fourTrips = (0 until 4).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 6.2)
        }
        assertEquals(
            72.9 * 0.95,
            RangeHistoryMath.effectiveCapacityKwh(fourTrips, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )
        assertEquals(
            72.9,
            RangeHistoryMath.effectiveCapacityKwh(fourTrips, nominalCapacityKwh = 72.9, sohPercent = null),
            1e-6,
        )
    }

    @Test fun `effectiveCapacityKwh calibrates from 5 or more qualifying measured trips`() {
        val trips = (0 until 6).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 6.2, socStart = 80, socEnd = 70)
        }
        assertEquals(
            62.0,
            RangeHistoryMath.effectiveCapacityKwh(trips, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )
    }

    @Test fun `effectiveCapacityKwh excludes SOC_ESTIMATE trips to avoid circular loop`() {
        val socOnly = (0 until 6).map { i ->
            trip(
                i,
                distanceKm = 20.0,
                kwhConsumed = 5.5,
                socStart = 80,
                socEnd = 70,
                energySource = TripEnergySource.SOC_ESTIMATE,
            )
        }
        assertEquals(
            72.9 * 0.95,
            RangeHistoryMath.effectiveCapacityKwh(socOnly, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )
    }

    @Test fun `effectiveCapacityKwh excludes legacy null energySource trips and accepts BMS_COUNTER`() {
        val metered = (0 until 5).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 6.2, socStart = 80, socEnd = 70, energySource = TripEnergySource.ENERGYDATA)
        }
        val legacy = (5 until 10).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 7.29, socStart = 80, socEnd = 70, energySource = null)
        }
        assertEquals(
            62.0,
            RangeHistoryMath.effectiveCapacityKwh(metered + legacy, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )

        val bms = (0 until 5).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 6.2, socStart = 80, socEnd = 70, energySource = TripEnergySource.BMS_COUNTER)
        }
        assertEquals(
            62.0,
            RangeHistoryMath.effectiveCapacityKwh(bms, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )

        assertEquals(
            72.9 * 0.95,
            RangeHistoryMath.effectiveCapacityKwh(legacy, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )
    }

    @Test fun `effectiveCapacityKwh excludes trips under 10 km or SOC delta under 5`() {
        val qualifying = (0 until 5).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 6.2, socStart = 80, socEnd = 70)
        }
        val shortAndSmallDelta = listOf(
            trip(5, distanceKm = 9.9, kwhConsumed = 4.0, socStart = 80, socEnd = 70),
            trip(6, distanceKm = 20.0, kwhConsumed = 2.0, socStart = 80, socEnd = 76),
        )
        assertEquals(
            62.0,
            RangeHistoryMath.effectiveCapacityKwh(qualifying + shortAndSmallDelta, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )
        assertEquals(
            72.9 * 0.95,
            RangeHistoryMath.effectiveCapacityKwh(shortAndSmallDelta, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )
    }

    @Test fun `effectiveCapacityKwh uses only the last 20 qualifying trips`() {
        val oldSummer = (0 until 20).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 6.8, socStart = 80, socEnd = 70)
        }
        val recentWinter = (20 until 40).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 6.2, socStart = 80, socEnd = 70)
        }
        assertEquals(
            62.0,
            RangeHistoryMath.effectiveCapacityKwh(oldSummer + recentWinter, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )
    }

    @Test fun `effectiveCapacityKwh clamps raw capacity to 75 to 100 percent of nominal times SoH`() {
        val lowRaw = (0 until 6).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 4.0, socStart = 80, socEnd = 70)
        }
        assertEquals(
            0.75 * 72.9 * 0.95,
            RangeHistoryMath.effectiveCapacityKwh(lowRaw, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )

        val highRaw = (0 until 6).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 8.5, socStart = 80, socEnd = 70)
        }
        assertEquals(
            1.00 * 72.9 * 0.95,
            RangeHistoryMath.effectiveCapacityKwh(highRaw, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )
    }

    @Test fun `effectiveCapacityKwh treats invalid SoH as factor 1_0`() {
        val lowRaw = (0 until 6).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 4.0, socStart = 80, socEnd = 70)
        }
        for (badSoh in listOf(49.9, 105.0, Double.NaN, null)) {
            assertEquals(
                72.9,
                RangeHistoryMath.effectiveCapacityKwh(emptyList(), nominalCapacityKwh = 72.9, sohPercent = badSoh),
                1e-6,
            )
            assertEquals(
                0.75 * 72.9,
                RangeHistoryMath.effectiveCapacityKwh(lowRaw, nominalCapacityKwh = 72.9, sohPercent = badSoh),
                1e-6,
            )
        }
    }

    @Test fun `seasonalGrossConsumption includes confirmed idle stops and excludes null rows`() {
        val trips = (0 until 5).map { i -> trip(i, distanceKm = 30.0, kwhConsumed = 6.0) } +
            listOf(
                trip(5, distanceKm = 0.0, kwhConsumed = 1.5),
                trip(6, distanceKm = 0.0, kwhConsumed = 1.5),
                trip(7, distanceKm = 20.0, kwhConsumed = null),
                trip(8, distanceKm = null, kwhConsumed = 5.0),
            )
        assertEquals(
            22.0,
            RangeHistoryMath.seasonalGrossConsumption(trips, exteriorTempC = null, fallback = 18.0),
            0.01,
        )
    }

    @Test fun `seasonalGrossConsumption ignores older trips beyond 150 km recent window`() {
        val oldSummer = (0 until 10).map { i -> trip(i, distanceKm = 30.0, kwhConsumed = 4.5) }
        val recentWinter = (10 until 15).map { i -> trip(i, distanceKm = 30.0, kwhConsumed = 8.4) }
        assertEquals(
            28.0,
            RangeHistoryMath.seasonalGrossConsumption(oldSummer + recentWinter, exteriorTempC = null, fallback = 18.0),
            0.01,
        )
    }

    @Test fun `seasonalGrossConsumption under 30 km returns fallback or driving average without idle blowup`() {
        val idleOnly = listOf(trip(0, distanceKm = 0.0, kwhConsumed = 3.0))
        assertEquals(
            18.0,
            RangeHistoryMath.seasonalGrossConsumption(idleOnly, exteriorTempC = null, fallback = 18.0),
            0.01,
        )

        val dayOne = listOf(
            trip(0, distanceKm = 15.0, kwhConsumed = 3.3),
            trip(1, distanceKm = 0.0, kwhConsumed = 3.0),
        )
        assertEquals(
            22.0,
            RangeHistoryMath.seasonalGrossConsumption(dayOne, exteriorTempC = null, fallback = 18.0),
            0.01,
        )
    }

    @Test fun `seasonalGrossConsumption blends seasonal plus-minus 5C trips with recent idle overhead`() {
        val oldWinter = (0 until 15).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 5.6, exteriorTemp = -2)
        }
        val recentMild = (15 until 20).map { i ->
            trip(i, distanceKm = 30.0, kwhConsumed = 5.4, exteriorTemp = 15)
        }
        val recentIdle = listOf(
            trip(20, distanceKm = 0.0, kwhConsumed = 0.9),
            trip(21, distanceKm = 0.0, kwhConsumed = 0.9),
        )
        val allTrips = oldWinter + recentMild + recentIdle

        // exteriorTempC = -1: 15 matching trips -> conf = 0.40, tGross = 28.0 * (1 + 1.8/27) = 29.8667
        // expected = 0.60 * 19.2 + 0.40 * 29.8667 = 23.4667
        assertEquals(
            23.4667,
            RangeHistoryMath.seasonalGrossConsumption(allTrips, exteriorTempC = -1, fallback = 18.0),
            0.05,
        )

        // exteriorTempC = +15: 5 matching trips -> conf = 5/30, tGross = 18.0 * 1.0667 = 19.2 -> 19.2
        assertEquals(
            19.2,
            RangeHistoryMath.seasonalGrossConsumption(allTrips, exteriorTempC = 15, fallback = 18.0),
            0.05,
        )

        // exteriorTempC = -20: < 5 matching trips -> returns recentGross unchanged (19.2)
        assertEquals(
            19.2,
            RangeHistoryMath.seasonalGrossConsumption(allTrips, exteriorTempC = -20, fallback = 18.0),
            0.01,
        )
    }

    @Test fun `seasonalGrossConsumption caps idle multiplier at 1_25`() {
        val oldWinter = (0 until 15).map { i ->
            trip(i, distanceKm = 20.0, kwhConsumed = 5.6, exteriorTemp = -2)
        }
        val recentMild = (15 until 20).map { i ->
            trip(i, distanceKm = 30.0, kwhConsumed = 6.0, exteriorTemp = 15)
        }
        // eIdle = 15.0, eDrive = 30.0 -> eIdle / eDrive = 0.50 -> capped at 1.25.
        val heavyIdle = listOf(
            trip(20, distanceKm = 0.0, kwhConsumed = 7.5),
            trip(21, distanceKm = 0.0, kwhConsumed = 7.5),
        )
        val allTrips = oldWinter + recentMild + heavyIdle

        // recentGross = (30 + 15) / 150 * 100 = 30.0; tGross = 28.0 * 1.25 = 35.0; conf = 0.40
        // expected = 0.60 * 30.0 + 0.40 * 35.0 = 32.0 (uncapped would be 34.8)
        assertEquals(
            32.0,
            RangeHistoryMath.seasonalGrossConsumption(allTrips, exteriorTempC = -1, fallback = 18.0),
            0.05,
        )
    }
}
