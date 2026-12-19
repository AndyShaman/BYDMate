package com.bydmate.app.data.trips

import com.bydmate.app.data.local.EnergyDataDeadDetector
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.dao.CounterSnapshotDao
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.CounterSnapshotEntity
import com.bydmate.app.data.local.entity.LastStateEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.Decoder
import com.bydmate.app.data.nativestack.ParamDecoder
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.remote.diParsData
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlin.math.abs
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for issue #492 (Song Plus DM-i 2025, DiLink 5.0):
 * a hybrid trip that opens in EV mode with `fuel_total = 0` must preserve 0.0 L as the start
 * counter so the fuel burned after switching to HEV (0.3 L) is not lost.
 */
class HybridFuelZeroStartTest {

    private fun fixtureLines(): List<String> {
        val stream = checkNotNull(
            javaClass.classLoader?.getResourceAsStream(FIXTURE_PATH),
        ) { "missing fixture $FIXTURE_PATH" }
        return stream.bufferedReader().readLines()
    }

    private fun decodedStartFuel(): Double? {
        val lines = fixtureLines()
        assertTrue(lines.any { it.contains("fuel_total[dev=1014 fid=1246760976 tx=7]=0") })
        return ParamDecoder.decodeFloat(0, Decoder.FLOAT_LITERS)
    }

    private fun decodedEndFuel(): Double? =
        ParamDecoder.decodeFloat(java.lang.Float.floatToRawIntBits(0.3f), Decoder.FLOAT_LITERS)

    private fun hybrid(
        powerState: Int? = 2,
        mileage: Double,
        fuel: Double?,
        hev: Int,
        rpm: Int = 0,
    ): DiParsData = diParsData(powerState = powerState, mileage = mileage, soc = 82)
        .copy(fuelTotalL = fuel, mileageHevKm = hev, mileageEvKm = 11526, engineRpm = rpm)

    @Test fun `issue 492 - CounterSnapshotWriter + TripFuel preserve 0_3 L when EV start has fuelTotal=0`() = runTest {
        val startFuel = decodedStartFuel()
        val midFuel = ParamDecoder.decodeFloat(java.lang.Float.floatToRawIntBits(0.2f), Decoder.FLOAT_LITERS)
        val endFuel = decodedEndFuel()

        val dao = mockk<CounterSnapshotDao>(relaxed = true)
        val rows = mutableListOf<CounterSnapshotEntity>()
        coEvery { dao.insert(capture(rows)) } returns 1L
        val writer = CounterSnapshotWriter(dao)

        writer.onTick(
            hybrid(powerState = 2, mileage = 18004.7, fuel = startFuel, hev = 6478, rpm = 1829),
            VehicleKind.HYBRID,
            1_000_000L,
        )
        writer.onTick(
            hybrid(powerState = 2, mileage = 18005.7, fuel = midFuel, hev = 6479, rpm = 1408),
            VehicleKind.HYBRID,
            1_060_000L,
        )
        writer.onTick(
            hybrid(powerState = 2, mileage = 18006.7, fuel = endFuel, hev = 6480, rpm = 0),
            VehicleKind.HYBRID,
            1_120_000L,
        )
        // Silent ticks to trigger ignition_off edge.
        writer.onTick(
            hybrid(powerState = 0, mileage = 18006.7, fuel = endFuel, hev = 6480, rpm = 0),
            VehicleKind.HYBRID,
            1_180_000L,
        )
        writer.onTick(
            hybrid(powerState = 0, mileage = 18006.7, fuel = endFuel, hev = 6480, rpm = 0),
            VehicleKind.HYBRID,
            1_240_000L,
        )

        val onRow = rows.first { it.reason == CounterSnapshotEntity.REASON_IGNITION_ON }
        val offRow = rows.first { it.reason == CounterSnapshotEntity.REASON_IGNITION_OFF }
        val liters = TripFuel.liters(onRow.fuelTotal, offRow.fuelTotal)
        assertNotNull("fuelLiters must not be null when trip starts at 0.0 L", liters)
        assertEquals(0.3, liters!!, 1e-9)
    }

    @Test fun `issue 492 - TripRecorder records 0_3 L when hybrid trip opens in EV mode at 0_0 L`() = runTest {
        val startFuel = decodedStartFuel()
        val endFuel = decodedEndFuel()

        val tripDao = mockk<TripDao>(relaxed = true)
        val lastState = mockk<LastStateDao>(relaxed = true).also {
            coEvery { it.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
        }
        var clock = 0L
        val recorder = TripRecorder(
            tripDao,
            lastState,
            mockk<EnergyDataReader> { every { isAvailable() } returns false },
            mockk<EnergyDataDeadDetector>(relaxed = true),
            batteryCapacityKwh = { 18.3 },
            now = { clock },
            kind = { VehicleKind.HYBRID },
        )

        clock = 0L
        recorder.consume(hybrid(powerState = 2, mileage = 18004.7, fuel = startFuel, hev = 6478))
        clock = 10_000L
        recorder.consume(hybrid(powerState = 2, mileage = 18006.7, fuel = endFuel, hev = 6480))
        clock = 20_000L
        recorder.consume(hybrid(powerState = 0, mileage = 18006.7, fuel = endFuel, hev = 6480))
        clock = 80_000L
        recorder.consume(hybrid(powerState = 0, mileage = 18006.7, fuel = endFuel, hev = 6480))
        clock = 120_000L
        recorder.consume(hybrid(powerState = 0, mileage = 18006.7, fuel = endFuel, hev = 6480))

        val trip = slot<TripEntity>()
        coVerify(exactly = 1) { tripDao.insert(capture(trip)) }
        assertEquals(0.0, trip.captured.fuelTotalStart!!, 1e-9)
        assertEquals(0.3, trip.captured.fuelTotalEnd!!, 1e-4)
        assertEquals(0.3, trip.captured.fuelLiters!!, 1e-9)
    }

    private fun inMemoryDao(rows: MutableList<CounterSnapshotEntity>): CounterSnapshotDao =
        mockk<CounterSnapshotDao>(relaxed = true).also { dao ->
            coEvery { dao.insert(any()) } answers {
                rows.add(firstArg())
                rows.size.toLong()
            }
            coEvery { dao.nearest(any(), any()) } answers {
                val ts = firstArg<Long>()
                val window = secondArg<Long>()
                rows.filter { abs(it.ts - ts) <= window }
                    .minWithOrNull(compareBy({ abs(it.ts - ts) }, { it.ts }))
            }
        }

    @Test fun `r1 f4 - cold start writes end snapshot for short 60s trip and does not duplicate`() = runTest {
        val rows = mutableListOf<CounterSnapshotEntity>()
        val dao = inMemoryDao(rows)
        val t0 = 1_000_000L
        val tEnd = 1_060_000L

        CounterSnapshotWriter(dao).onTick(
            hybrid(powerState = 2, mileage = 18004.7, fuel = 0.0, hev = 6478),
            VehicleKind.HYBRID,
            t0,
        )
        val state = LastStateEntity(
            id = 1,
            ts = 1_065_000L,
            mileage = 18005.5,
            onTs = tEnd,
            onFuelTotal = 0.3,
            onMileageHev = 6480.0,
        )

        CounterSnapshotWriter(dao).onColdStart(state, VehicleKind.HYBRID)
        CounterSnapshotWriter(dao).onColdStart(state, VehicleKind.HYBRID)

        val coldRows = rows.filter { it.reason == CounterSnapshotEntity.REASON_COLD_START }
        assertEquals(1, coldRows.size)
        assertEquals(tEnd, coldRows.single().ts)
        assertEquals(0.3, coldRows.single().fuelTotal!!, 1e-9)

        val start = dao.nearest(t0, CounterSnapshotWriter.COLD_START_WINDOW_MS)
        val end = dao.nearest(tEnd, CounterSnapshotWriter.COLD_START_WINDOW_MS)
        assertNotNull(start)
        assertNotNull(end)
        assertTrue(end!!.ts > start!!.ts)
        assertEquals(0.3, TripFuel.liters(start.fuelTotal, end.fuelTotal)!!, 1e-9)
    }

    @Test fun `r1 f4 - cold start skips zero-duration trip when onTs equals ignition_on`() = runTest {
        val rows = mutableListOf<CounterSnapshotEntity>()
        val dao = inMemoryDao(rows)
        val t0 = 1_000_000L

        CounterSnapshotWriter(dao).onTick(
            hybrid(powerState = 2, mileage = 18004.7, fuel = 0.0, hev = 6478),
            VehicleKind.HYBRID,
            t0,
        )
        val zeroDurationState = LastStateEntity(
            id = 1,
            ts = t0,
            mileage = 18004.7,
            onTs = t0,
            onFuelTotal = 0.0,
            onMileageHev = 6478.0,
        )

        CounterSnapshotWriter(dao).onColdStart(zeroDurationState, VehicleKind.HYBRID)

        assertEquals(0, rows.count { it.reason == CounterSnapshotEntity.REASON_COLD_START })
    }

    private companion object {
        const val FIXTURE_PATH = "native-stack-fixtures/hybrid-fuel-492-songplus-dmi.txt"
    }
}
