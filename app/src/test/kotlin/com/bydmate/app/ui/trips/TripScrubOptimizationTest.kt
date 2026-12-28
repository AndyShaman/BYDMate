package com.bydmate.app.ui.trips

import com.bydmate.app.data.local.entity.TripPointEntity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TripScrubOptimizationTest {

    private fun refConsumptionColors(
        points: List<TripPointEntity>,
        dist: DoubleArray,
        halfWindowM: Double = TripScrub.TRACK_WINDOW_M,
        minSpeedKmh: Double = TripScrub.TRACK_MIN_KMH,
    ): IntArray = IntArray(points.size) { i ->
        TripScrub.consumptionColor(TripScrub.localConsumption(points, dist, i, halfWindowM, minSpeedKmh))
    }

    @Suppress("LongParameterList")
    private fun pt(
        metres: Double = 0.0,
        ts: Long = 0L,
        speed: Double? = 40.0,
        power: Double? = 10_000.0,
        energy: Double? = 0.0,
        run: Long? = 1L,
        altitude: Double? = 200.0,
    ) = TripPointEntity(
        tripId = 1L,
        timestamp = ts,
        lat = 53.0 + metres / 111_195.0,
        lon = 27.0,
        speedKmh = speed,
        altitude = altitude,
        batteryPowerW = power,
        batteryEnergyWh = energy,
        energyRun = run,
    )

    @Test
    fun `trackConsumptionColors matches reference on empty, single, and short tracks`() {
        for (points in listOf(
            emptyList(),
            listOf(pt(0.0, 0L)),
            listOf(pt(0.0, 0L, energy = 0.0), pt(50.0, 5_000L, energy = 10.0)),
            listOf(pt(0.0, 0L, energy = 0.0), pt(120.0, 10_000L, energy = 25.0)),
        )) {
            val dist = TripScrub.cumulativeDistanceM(points)
            assertArrayEquals(refConsumptionColors(points, dist), TripScrub.trackConsumptionColors(points, dist))
        }
    }

    @Test
    fun `trackConsumptionColors matches reference across gaps, run transitions, nulls, and stops`() {
        val points = buildEdgeCaseTrack()
        val dist = TripScrub.cumulativeDistanceM(points)
        assertArrayEquals(
            refConsumptionColors(points, dist),
            TripScrub.trackConsumptionColors(points, dist),
        )
    }

    private fun buildEdgeCaseTrack(): List<TripPointEntity> {
        var m = 0.0
        var ts = 0L
        var e = 0.0
        var run = 1L
        return List(200) { i ->
            ts += edgeCaseDt(i)
            if (i == 130) {
                run = 2L
                e = 0.0
            }
            m += edgeCaseStepM(i)
            e += if (i % 17 == 0) -12.0 else 5.5
            pt(
                metres = m,
                ts = ts,
                speed = edgeCaseSpeed(i),
                energy = if (i == 150) null else e,
                run = if (i == 165) null else run,
            )
        }
    }

    private fun edgeCaseDt(i: Int): Long = when (i) {
        90 -> TripScrub.MAX_GAP_MS + 1L
        110 -> TripScrub.MAX_GAP_MS
        else -> 5_000L
    }

    private fun edgeCaseStepM(i: Int): Double = when (i) {
        in 30..50 -> 0.0
        in 51..60 -> 4.0
        else -> 25.0
    }

    private fun edgeCaseSpeed(i: Int): Double? = when (i) {
        175 -> null
        in 30..50 -> 0.0
        in 51..60 -> 3.0
        else -> 50.0
    }

    @Test
    fun `trackConsumptionColors is bit-identical to localConsumption across randomized fuzz tracks`() {
        val seeds = listOf(1L, 42L, 1337L, 99999L, 20261228L)
        for (seed in seeds) {
            val points = buildRandomTrack(Random(seed))
            val dist = TripScrub.cumulativeDistanceM(points)
            for (halfWindow in listOf(0.0, 50.0, 150.0, 400.0)) {
                val expected = refConsumptionColors(points, dist, halfWindowM = halfWindow)
                val actual = TripScrub.trackConsumptionColors(points, dist, halfWindowM = halfWindow)
                assertArrayEquals("Mismatch for seed=$seed halfWindow=$halfWindow", expected, actual)
            }
        }
    }

    private fun buildRandomTrack(rng: Random): List<TripPointEntity> {
        val n = rng.nextInt(150, 450)
        var m = 0.0
        var ts = 1_700_000_000_000L
        var e = 100.0
        var run = 1L
        return List(n) {
            ts += randomDt(rng)
            if (rng.nextDouble() < 0.04) {
                run++
                e = rng.nextDouble(-50.0, 50.0)
            }
            val stop = rng.nextDouble() < 0.2
            m += if (stop) 0.0 else rng.nextDouble(0.0, 90.0)
            e += rng.nextDouble(-40.0, 80.0)
            pt(
                metres = m,
                ts = ts,
                speed = randomSpeed(rng, stop),
                power = if (rng.nextDouble() < 0.1) null else rng.nextDouble(-35_000.0, 60_000.0),
                energy = if (rng.nextDouble() < 0.04) null else e,
                run = if (rng.nextDouble() < 0.04) null else run,
                altitude = if (rng.nextDouble() < 0.1) null else rng.nextDouble(100.0, 500.0),
            )
        }
    }

    private fun randomDt(rng: Random): Long {
        val r = rng.nextDouble()
        return when {
            r < 0.03 -> TripScrub.MAX_GAP_MS + rng.nextLong(1, 30_000)
            r < 0.05 -> TripScrub.MAX_GAP_MS
            else -> rng.nextLong(500, 15_000)
        }
    }

    private fun randomSpeed(rng: Random, stop: Boolean): Double? = when {
        rng.nextDouble() < 0.05 -> null
        stop -> 0.0
        else -> rng.nextDouble(0.0, 150.0)
    }

    @Test
    fun `ScrubData derived arrays and metadata match TripScrub reference helpers`() {
        val points = listOf(
            pt(0.0, 1000L, speed = 10.0, power = 4_000.0, energy = 0.0, run = 1L, altitude = 100.0),
            pt(80.0, 6000L, speed = 85.0, power = null, energy = 20.0, run = 1L, altitude = null),
            pt(160.0, 11000L, speed = 85.0, power = -18_000.0, energy = 15.0, run = 1L, altitude = 110.0),
            pt(240.0, 16000L, speed = null, power = -25_000.0, energy = 10.0, run = 1L, altitude = 105.0),
        )
        val data = ScrubData(points)
        assertEquals(TripScrub.hasPower(points), data.hasPower)
        assertEquals(TripScrub.maxSpeedIndex(points), data.maxSpeedIndex)
        assertEquals(TripScrub.maxRegenIndex(points), data.maxRegenIndex)
        assertEquals(3, data.withPower)
        assertEquals(3, data.withAltitude)
        for (i in points.indices) {
            assertEquals(TripScrub.fractionOfIndex(points, i), data.fractions[i], 0f)
            assertEquals(TripScrub.speedColor(points[i].speedKmh ?: 0.0), data.speedColors[i])
            val refPower = TripScrub.smoothedPowerKw(points, i)
            if (refPower == null) {
                assertTrue(data.powerKw[i].isNaN())
                assertEquals(null, data.powerKwAt(i))
            } else {
                assertEquals(refPower, data.powerKw[i], 0.0)
                assertEquals(refPower, data.powerKwAt(i)!!, 0.0)
            }
        }
    }

    @Test
    fun `decimateChartRange keeps all points when small and caps to 2x widthPx with exact column extrema when huge`() {
        val smallN = 100
        val smallFrac = FloatArray(smallN) { it.toFloat() / (smallN - 1) }
        val smallOut = mutableListOf<Int>()
        decimateChartRange(smallFrac, 0 until smallN, widthPx = 400, valueAt = { it.toDouble() }) { smallOut.add(it) }
        assertEquals(smallN, smallOut.size)

        val hugeN = 50_000
        val widthPx = 900
        val hugeFrac = FloatArray(hugeN) { it.toFloat() / (hugeN - 1) }
        val values = DoubleArray(hugeN) { i ->
            when (i) {
                12_345 -> 199.0 // sharp peak
                12_348 -> -42.0 // sharp valley in the same pixel column
                else -> (i % 60).toDouble()
            }
        }
        val hugeOut = mutableListOf<Int>()
        decimateChartRange(hugeFrac, 0 until hugeN, widthPx = widthPx, valueAt = { values[it] }) { hugeOut.add(it) }

        assertTrue("Expected <= ${widthPx * 2} vertices, got ${hugeOut.size}", hugeOut.size <= widthPx * 2)
        assertTrue("Peak vertex must be preserved", 12_345 in hugeOut)
        assertTrue("Valley vertex must be preserved", 12_348 in hugeOut)
        // Output indices must stay strictly increasing (chronological order)
        for (k in 1 until hugeOut.size) {
            assertTrue("Indices must remain chronological", hugeOut[k] > hugeOut[k - 1])
        }
    }
}
