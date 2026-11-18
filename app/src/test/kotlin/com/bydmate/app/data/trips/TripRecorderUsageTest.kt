package com.bydmate.app.data.trips

import com.bydmate.app.data.local.EnergyDataDeadDetector
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.LastStateEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.usage.UsageLegIdentity
import io.mockk.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TripRecorderUsageTest {
    @Test fun `native callbacks use recorded edges and identity`() = runTest {
        val trips = mockk<TripDao>(relaxed = true)
        val state = mockk<LastStateDao>(relaxed = true)
        coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
        var now = 1_000L
        val rec = TripRecorder(trips, state, mockk<EnergyDataReader> { every { isAvailable() } returns false },
            mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { now }, { VehicleKind.HYBRID })
        val calls = mutableListOf<String>()
        val hooks = object : TripRecorder.UsageHooks {
            override suspend fun open(startMs: Long, resumed: Boolean): UsageLegIdentity {
                calls += "open:$startMs:$resumed"
                return UsageLegIdentity("drive", "leg", startMs, false)
            }
            override suspend fun close(startMs: Long, endMs: Long) { calls += "close:$startMs:$endMs" }
        }
        val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60).copy(fuelTotalL = 10.0, mileageHevKm = 100, totalElecConsumption = 100.0)
        rec.consume(on, hooks)
        now = 11_000; rec.consume(on, hooks)
        now = 102_000; rec.consume(on.copy(powerState = 0), hooks)
        val row = slot<TripEntity>()
        coVerify(exactly = 1) { trips.insert(capture(row)) }
        assertEquals(listOf("open:1000:false", "close:1000:11000"), calls)
        assertEquals(1_000L, row.captured.startTs)
        assertEquals(11_000L, row.captured.endTs)
        assertEquals("drive", row.captured.usageDriveId)
        assertEquals("leg", row.captured.usageLegId)
    }
    @Test fun `source switch finalizes native row at last native tick and reopens later`() = runTest {
        val trips = mockk<TripDao>(relaxed = true)
        val state = mockk<LastStateDao>(relaxed = true)
        coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
        var available = false
        val energy = mockk<EnergyDataReader> { every { isAvailable() } answers { available } }
        var now = 1_000L
        val rec = TripRecorder(trips, state, energy, mockk<EnergyDataDeadDetector>(relaxed = true),
            { 72.9 }, { now }, { VehicleKind.HYBRID })
        var number = 0
        val hooks = object : TripRecorder.UsageHooks {
            override suspend fun open(startMs: Long, resumed: Boolean) =
                UsageLegIdentity("drive", "leg${++number}", startMs, false)
            override suspend fun close(startMs: Long, endMs: Long) = Unit
        }
        val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60).copy(fuelTotalL = 10.0, mileageHevKm = 100, totalElecConsumption = 100.0)
        rec.consume(on, hooks)
        now = 2_000; rec.consume(on.copy(fuelTotalL = 11.0, totalElecConsumption = 102.0, soc = 55), hooks)
        available = true; now = 3_000; rec.consume(on.copy(fuelTotalL = 99.0, totalElecConsumption = 109.0, soc = 40), hooks)
        available = false; now = 4_000; rec.consume(on, hooks)
        val rows = mutableListOf<TripEntity>()
        coVerify(exactly = 1) { trips.insert(capture(rows)) }
        assertEquals(2_000L, rows.single().endTs)
        assertEquals("leg1", rows.single().usageLegId)
        assertEquals(11.0, rows.single().fuelTotalEnd!!, 0.0)
        assertEquals(2.0, rows.single().kwhConsumed!!, 0.0)
        assertEquals(55, rows.single().socEnd)
        assertEquals(4_000L, rec.open?.startTs)
    }

    @Test fun `callback failures leave identity unknown and do not suppress native row`() = runTest {
        val trips = mockk<TripDao>(relaxed = true)
        val state = mockk<LastStateDao>(relaxed = true)
        coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
        var now = 1000L
        val rec = TripRecorder(trips, state, mockk<EnergyDataReader> { every { isAvailable() } returns false },
            mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { now }, { VehicleKind.HYBRID })
        val hooks = object : TripRecorder.UsageHooks {
            override suspend fun open(startMs: Long, resumed: Boolean): UsageLegIdentity? = error("open failure")
            override suspend fun close(startMs: Long, endMs: Long) { error("close failure") }
        }
        val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60).copy(fuelTotalL = 10.0)
        rec.consume(on, hooks)
        now = 100_000; rec.consume(on.copy(powerState = 0), hooks)
        val row = slot<TripEntity>()
        coVerify(exactly = 1) { trips.insert(capture(row)) }
        assertNull(row.captured.usageDriveId)
        assertNull(row.captured.usageLegId)
    }

    @Test fun `completed cold row uses prior identity without opening current session`() = runTest {
        val trips = mockk<TripDao>(relaxed = true)
        val state = mockk<LastStateDao>(relaxed = true)
        coEvery { state.getCurrent() } returns LastStateEntity(ts = 10_000, openTripId = 1, tripStartTs = 1_000, onTs = 9_000)
        var opens = 0
        val rec = TripRecorder(trips, state, mockk<EnergyDataReader> { every { isAvailable() } returns false }, mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { 400_000 }, { VehicleKind.HYBRID })
        val hooks = object : TripRecorder.UsageHooks {
            override suspend fun open(startMs: Long, resumed: Boolean): UsageLegIdentity? { opens++; return null }
            override suspend fun close(startMs: Long, endMs: Long) = Unit
            override suspend fun prior(startMs: Long) = UsageLegIdentity("old-drive", "old-leg", startMs, true)
        }
        rec.reconcileColdStart(hooks)
        val row = slot<TripEntity>(); coVerify { trips.insert(capture(row)) }
        assertEquals("old-drive", row.captured.usageDriveId)
        assertEquals("old-leg", row.captured.usageLegId)
        assertEquals(0, opens)
    }

    @Test fun `resumed trip switching to passive closes at saved native edge`() = runTest {
        val trips = mockk<TripDao>(relaxed = true)
        val state = mockk<LastStateDao>(relaxed = true)
        coEvery { state.getCurrent() } returns LastStateEntity(ts = 10_000, soc = 60, mileage = 1010.0, openTripId = 1,
            tripStartTs = 1_000, tripStartMileage = 1000.0, onTs = 9_000, onFuelTotal = 11.0, onMileage = 1010.0)
        var available = false
        val energy = mockk<EnergyDataReader> { every { isAvailable() } answers { available } }
        val rec = TripRecorder(trips, state, energy, mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { 11_000 }, { VehicleKind.HYBRID })
        val hooks = object : TripRecorder.UsageHooks {
            override suspend fun open(startMs: Long, resumed: Boolean): UsageLegIdentity? = UsageLegIdentity("drive", "leg", startMs, true)
            override suspend fun close(startMs: Long, endMs: Long) = Unit
        }
        rec.reconcileColdStart()
        available = true
        rec.consume(diParsData(powerState = 2, mileage = 9999.0).copy(fuelTotalL = 99.0), hooks)
        val row = slot<TripEntity>(); coVerify(exactly = 1) { trips.insert(capture(row)) }
        assertEquals(9_000L, row.captured.endTs)
        assertEquals(11.0, row.captured.fuelTotalEnd!!, 0.0)
        assertEquals("leg", row.captured.usageLegId)
    }

    @Test fun `missing or older resumed edge retires open state without a phantom trip`() = runTest {
        for (savedOn in listOf<Long?>(null, 500L)) {
            val trips = mockk<TripDao>(relaxed = true)
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.getCurrent() } returns LastStateEntity(ts = 10_000, openTripId = 1, tripStartTs = 1_000, onTs = savedOn)
            coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
            var available = false
            var now = 11_000L
            val rec = TripRecorder(trips, state, mockk<EnergyDataReader> { every { isAvailable() } answers { available } },
                mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { now }, { VehicleKind.HYBRID })
            var abandoned = 0
            val hooks = object : TripRecorder.UsageHooks {
                override suspend fun open(startMs: Long, resumed: Boolean) = UsageLegIdentity("drive", "leg", startMs, resumed)
                override suspend fun close(startMs: Long, endMs: Long) = Unit
                override suspend fun abandon(startMs: Long) { abandoned++ }
            }
            rec.reconcileColdStart()
            available = true
            rec.consume(diParsData(powerState = 2, mileage = 100.0), hooks)
            coVerify(exactly = 0) { trips.insert(any()) }
            coVerify(exactly = 1) { state.clearOpenTrip() }
            assertNull(rec.open)
            assertEquals(1, abandoned)
            available = false; now = 12_000
            rec.consume(diParsData(powerState = 2, mileage = 100.0), hooks)
            assertEquals(12_000L, rec.open?.startTs)
        }
    }

    @Test fun `late session context marks the already open native interval missing`() = runTest {
        val trips = mockk<TripDao>(relaxed = true)
        val state = mockk<LastStateDao>(relaxed = true)
        coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
        var now = 1000L
        val rec = TripRecorder(trips, state, mockk<EnergyDataReader> { every { isAvailable() } returns false }, mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { now }, { VehicleKind.HYBRID })
        val on = diParsData(powerState = 2, mileage = 100.0)
        rec.consume(on)
        val calls = mutableListOf<Boolean>()
        val hooks = object : TripRecorder.UsageHooks {
            override suspend fun open(startMs: Long, resumed: Boolean): UsageLegIdentity? { calls += resumed; return null }
            override suspend fun close(startMs: Long, endMs: Long) = Unit
        }
        now = 2000; rec.consume(on, hooks)
        assertEquals(listOf(true), calls)
    }

}
