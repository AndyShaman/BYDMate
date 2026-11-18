package com.bydmate.app.service

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.EnergyDataDeadDetector
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.LastStateEntity
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.AdaptiveUsageRepository
import com.bydmate.app.data.repository.UsageProfileRepository
import com.bydmate.app.data.trips.TripRecorder
import com.bydmate.app.data.usage.UsageTrackingCoordinator
import io.mockk.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UsageTrackingServiceBindingTest {
    @Test fun `only confirmed hybrid enables usage tracking`() {
        assertTrue(UsageTrackingServiceBinding.enabled(VehicleKind.HYBRID))
        assertFalse(UsageTrackingServiceBinding.enabled(VehicleKind.EV))
        assertFalse(UsageTrackingServiceBinding.enabled(VehicleKind.UNKNOWN))
    }

    @Test fun `service session overlap keeps native identity and closes at last ignition edge`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var elapsed = 999L; var wall = 101000L
            val trips = mockk<TripDao>(relaxed = true)
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.getCurrent() } returns null
            coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
            val recorder = TripRecorder(trips, state, mockk<EnergyDataReader> { every { isAvailable() } returns false },
                mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { wall }, { VehicleKind.HYBRID })
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { elapsed }, { wall }, backgroundScope)
            val errors = mutableListOf<Exception>()
            val binding = UsageTrackingServiceBinding(recorder, UsageTrackingCoordinator(repo) { elapsed }, errors::add)
            binding.coldStart(VehicleKind.HYBRID)
            elapsed++
            val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60).copy(fuelTotalL = 10.0)
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on, elapsed, wall), 500, null)
            val native = db.usageCheckpointDao().findForInstallationAndStart("install", wall).single()
            elapsed += 11000; wall += 11000
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on.copy(powerState = 0), elapsed, wall), null, 500)
            assertEquals("ACTIVE", db.usageCheckpointDao().get(native.driveId, native.legId)!!.status)
            elapsed += 1000; wall += 1000
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on, elapsed, wall), 600, null)
            elapsed += 91000; val lastOn = wall; wall += 91000
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on.copy(powerState = 0), elapsed, wall), null, 600)
            val row = slot<TripEntity>(); coVerify { trips.insert(capture(row)) }
            assertEquals(native.driveId, row.captured.usageDriveId)
            assertEquals(native.legId, row.captured.usageLegId)
            assertEquals(lastOn, row.captured.endTs)
            val closed = db.usageCheckpointDao().get(native.driveId, native.legId)!!
            assertEquals("CLOSED", closed.status)
            assertEquals(lastOn, closed.endTs)
            assertTrue(errors.toString(), errors.isEmpty())
            binding.stop()
        } finally { db.close() }
    }
    @Test fun `passive drive closes at last genuine ignition edge not confirmation tick`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var elapsed = 999L; var wall = 101000L
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.getCurrent() } returns null
            val recorder = TripRecorder(mockk<TripDao>(relaxed = true), state,
                mockk<EnergyDataReader> { every { isAvailable() } returns true },
                mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { wall }, { VehicleKind.HYBRID })
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { elapsed }, { wall }, backgroundScope)
            val errors = mutableListOf<Exception>()
            val binding = UsageTrackingServiceBinding(recorder, UsageTrackingCoordinator(repo) { elapsed }, errors::add)
            binding.coldStart(VehicleKind.HYBRID)
            elapsed++
            val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60)
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on, elapsed, wall), 500, null)
            val leg = db.usageCheckpointDao().findOpenForInstallationAndStart("install", wall).single()
            elapsed += 11000; wall += 11000
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on.copy(powerState = 0), elapsed, wall), null, 500)
            elapsed += 80000; wall += 80000
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on.copy(powerState = 0), elapsed, wall), null, null)
            val closed = db.usageCheckpointDao().get(leg.driveId, leg.legId)!!
            assertEquals("CLOSED", closed.status)
            assertEquals(101000L, closed.endTs)
            assertTrue(errors.toString(), errors.isEmpty())
            binding.stop()
        } finally { db.close() }
    }

    @Test fun `grace samples keep diagnostics but do not extend measured drive`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var elapsed = 999L; var wall = 101000L
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.getCurrent() } returns null
            coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
            val recorder = TripRecorder(mockk<TripDao>(relaxed = true), state,
                mockk<EnergyDataReader> { every { isAvailable() } returns false },
                mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { wall }, { VehicleKind.HYBRID })
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { elapsed }, { wall }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo) { elapsed }
            val binding = UsageTrackingServiceBinding(recorder, coordinator) { throw it }
            binding.coldStart(VehicleKind.HYBRID)
            elapsed++
            val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60).copy(fuelTotalL = 10.0)
            suspend fun tick(data: com.bydmate.app.data.remote.DiParsData) {
                binding.consume(VehicleKind.HYBRID, TimedSnapshot(data, elapsed, wall), 500, null)
                elapsed += 1000; wall += 1000
            }
            tick(on)
            val leg = db.usageCheckpointDao().findForInstallationAndStart("install", 101000).single()
            tick(on.copy(fuelTotalL = 10.1))
            tick(on.copy(powerState = 0, fuelTotalL = 11.0))
            tick(on.copy(powerState = 0, fuelTotalL = 12.0))
            coordinator.flush()
            val grace = db.usageCheckpointDao().get(leg.driveId, leg.legId)!!
            assertEquals(0.1, grace.fuelKnownSubtotal!!, 0.00001)
            assertEquals(1000L, grace.observedDurationMs)
            assertEquals(4, grace.freshFuelCount)
            tick(on.copy(fuelTotalL = 12.1))
            tick(on.copy(fuelTotalL = 12.2))
            coordinator.flush()
            val resumed = db.usageCheckpointDao().get(leg.driveId, leg.legId)!!
            assertEquals(0.2, resumed.fuelKnownSubtotal!!, 0.00001)
            assertEquals(2000L, resumed.observedDurationMs)
            assertTrue(resumed.fuelMissingInterval)
            assertTrue(resumed.durationMissingInterval)
            binding.stop()
        } finally { db.close() }
    }

    @Test fun `pre run replay stays unknown then a fresh sample opens missing coverage`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var elapsed = 2000L; var wall = 102000L
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.getCurrent() } returns null
            coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
            val recorder = TripRecorder(mockk<TripDao>(relaxed = true), state,
                mockk<EnergyDataReader> { every { isAvailable() } returns false },
                mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { wall }, { VehicleKind.HYBRID })
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { elapsed }, { wall }, backgroundScope)
            val errors = mutableListOf<Exception>()
            val binding = UsageTrackingServiceBinding(recorder, UsageTrackingCoordinator(repo) { elapsed }, errors::add)
            binding.coldStart(VehicleKind.HYBRID)
            val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60)
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on, 2000, 101999), 500, null)
            assertTrue(db.usageCheckpointDao().findForInstallationAndStart("install", wall).isEmpty())
            elapsed++; wall++
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on, elapsed, wall), 500, null)
            assertEquals(elapsed, repo.state.value.current!!.elapsedMs)
            assertEquals(wall, repo.state.value.current!!.wallMs)
            val row = db.usageCheckpointDao().findForInstallationAndStart("install", 102000).single()
            assertTrue(row.fuelMissingInterval)
            binding.disconnect()
            assertTrue(db.usageCheckpointDao().get(row.driveId, row.legId)!!.electricMissingInterval)
            assertNull(repo.state.value.current)
            assertTrue(errors.toString(), errors.isEmpty())
            binding.stop()
        } finally { db.close() }
    }

    @Test fun `persistence failure does not stop recorder and retry keeps native identity`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var elapsed = 999L; var wall = 101000L
            val trips = mockk<TripDao>(relaxed = true)
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.getCurrent() } returns null
            coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
            val recorder = TripRecorder(trips, state, mockk<EnergyDataReader> { every { isAvailable() } returns false },
                mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { wall }, { VehicleKind.HYBRID })
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { elapsed }, { wall }, backgroundScope)
            val binding = UsageTrackingServiceBinding(recorder, UsageTrackingCoordinator(repo) { elapsed }) { }
            binding.coldStart(VehicleKind.HYBRID)
            elapsed++
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_open BEFORE INSERT ON usage_checkpoints BEGIN SELECT RAISE(ABORT, 'injected'); END")
            val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60).copy(fuelTotalL = 10.0)
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on, elapsed, wall), 500, null)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_open")
            elapsed++; wall++
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on, elapsed, wall), 500, null)
            val open = db.usageCheckpointDao().findForInstallationAndStart("install", 101000).single()
            elapsed += 91000; wall += 91000
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on.copy(powerState = 0), elapsed, wall), null, 500)
            val row = slot<TripEntity>(); coVerify { trips.insert(capture(row)) }
            assertEquals(open.driveId, row.captured.usageDriveId)
            assertEquals(open.legId, row.captured.usageLegId)
            assertEquals("CLOSED", db.usageCheckpointDao().get(open.driveId, open.legId)!!.status)
            binding.stop()
        } finally { db.close() }
    }

    @Test fun `source switch follows recorder ignition grace even when clocks differ`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var elapsed = 999L; var wall = 101000L; var available = false
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.getCurrent() } returns null
            coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
            val reader = mockk<EnergyDataReader> { every { isAvailable() } answers { available } }
            val recorder = TripRecorder(mockk<TripDao>(relaxed = true), state, reader,
                mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { wall }, { VehicleKind.HYBRID })
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { elapsed }, { wall }, backgroundScope)
            val binding = UsageTrackingServiceBinding(recorder, UsageTrackingCoordinator(repo) { elapsed }) { throw it }
            binding.coldStart(VehicleKind.HYBRID)
            elapsed++
            val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60).copy(fuelTotalL = 10.0)
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on, elapsed, wall), 500, null)
            val native = db.usageCheckpointDao().findForInstallationAndStart("install", wall).single()
            available = true; elapsed += 91000; wall += 1000
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on.copy(powerState = 0), elapsed, wall), null, 500)
            val passive = db.usageCheckpointDao().findOpenForInstallationAndStart("install", wall).single()
            assertEquals(native.driveId, passive.driveId)
            assertEquals("CLOSED", db.usageCheckpointDao().get(native.driveId, native.legId)!!.status)
            binding.stop()
        } finally { db.close() }
    }

    @Test fun `two native legs separated by passive retain one drive`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var elapsed = 999L; var wall = 101000L; var available = false
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.getCurrent() } returns null
            coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
            val reader = mockk<EnergyDataReader> { every { isAvailable() } answers { available } }
            val trips = mockk<TripDao>(relaxed = true)
            val recorder = TripRecorder(trips, state, reader, mockk<EnergyDataDeadDetector>(relaxed = true),
                { 72.9 }, { wall }, { VehicleKind.HYBRID })
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { elapsed }, { wall }, backgroundScope)
            val binding = UsageTrackingServiceBinding(recorder, UsageTrackingCoordinator(repo) { elapsed }) { throw it }
            binding.coldStart(VehicleKind.HYBRID)
            elapsed++
            val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60).copy(fuelTotalL = 10.0)
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on, elapsed, wall), 500, null)
            val first = db.usageCheckpointDao().findForInstallationAndStart("install", wall).single()
            available = true; elapsed += 1000; wall += 1000
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on, elapsed, wall), null, 500)
            available = false; elapsed += 1000; wall += 1000
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on, elapsed, wall), 600, null)
            val second = db.usageCheckpointDao().findForInstallationAndStart("install", wall).single()
            assertEquals(first.driveId, second.driveId)
            assertNotEquals(first.legId, second.legId)
            elapsed += 91000; wall += 91000
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(on.copy(powerState = 0), elapsed, wall), null, 600)
            val rows = mutableListOf<TripEntity>()
            coVerify(exactly = 2) { trips.insert(capture(rows)) }
            assertEquals(listOf(first.legId, second.legId), rows.map { it.usageLegId })
            assertEquals("CLOSED", db.usageCheckpointDao().get(second.driveId, second.legId)!!.status)
            binding.stop()
        } finally { db.close() }
    }

    @Test fun `bounded shutdown cancels a suspended persistence retry`() = runTest {
        val state = mockk<LastStateDao>(relaxed = true)
        coEvery { state.getCurrent() } returns null
        val recorder = TripRecorder(mockk<TripDao>(relaxed = true), state,
            mockk<EnergyDataReader> { every { isAvailable() } returns false },
            mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { 101000 }, { VehicleKind.HYBRID })
        val repo = mockk<AdaptiveUsageRepository>(relaxed = true)
        coEvery { repo.retry() } coAnswers { awaitCancellation() }
        val binding = UsageTrackingServiceBinding(recorder, UsageTrackingCoordinator(repo) { 1000 }) { throw it }
        binding.coldStart(VehicleKind.HYBRID)
        val completed = withTimeoutOrNull(4000) { binding.stop(); true }
        assertNull(completed)
        coVerify(exactly = 1) { repo.retry() }
    }

    @Test fun `cold finalization uses only the old native identity after a fresh run`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var elapsed = 999L; var wall = 101000L
            val oldRepo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { elapsed }, { wall }, backgroundScope)
            val oldCoordinator = UsageTrackingCoordinator(oldRepo) { elapsed }
            oldCoordinator.startRun()
            val old = oldCoordinator.hooks(500, TimedSnapshot(diParsData(powerState = 2), elapsed, wall)).open(wall, false)!!
            oldCoordinator.stopRun()
            elapsed += 400000; wall += 400000
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.getCurrent() } returns LastStateEntity(ts = 101000, openTripId = 1, tripStartTs = 101000, onTs = 101000)
            val trips = mockk<TripDao>(relaxed = true)
            val recorder = TripRecorder(trips, state, mockk<EnergyDataReader> { every { isAvailable() } returns false },
                mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { wall }, { VehicleKind.HYBRID })
            val newRepo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { elapsed }, { wall }, backgroundScope)
            val binding = UsageTrackingServiceBinding(recorder, UsageTrackingCoordinator(newRepo) { elapsed }) { throw it }
            binding.coldStart(VehicleKind.HYBRID)
            val saved = slot<TripEntity>(); coVerify { trips.insert(capture(saved)) }
            assertEquals(old.driveId, saved.captured.usageDriveId)
            assertEquals(old.legId, saved.captured.usageLegId)
            assertEquals("ACTIVE", db.usageCheckpointDao().get(old.driveId, old.legId)!!.status)
            binding.stop()
        } finally { db.close() }
    }

    @Test fun `EV consumes the original recorder path without starting usage`() = runTest {
        val state = mockk<LastStateDao>(relaxed = true)
        coEvery { state.getCurrent() } returns null
        coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
        val recorder = TripRecorder(mockk<TripDao>(relaxed = true), state,
            mockk<EnergyDataReader> { every { isAvailable() } returns false },
            mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { 101000 }, { VehicleKind.EV })
        val repo = mockk<AdaptiveUsageRepository>(relaxed = true)
        val binding = UsageTrackingServiceBinding(recorder, UsageTrackingCoordinator(repo) { 1000 }) { throw it }
        binding.coldStart(VehicleKind.EV)
        binding.consume(VehicleKind.EV, TimedSnapshot(diParsData(powerState = 2, mileage = 1000.0), 1000, 101000), 500, null)
        coVerify(exactly = 1) { state.openTrip(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { repo.startRun() }
        binding.stop()
    }

    @Test fun `failed startup retries without stopping the recorder`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.drivingUsageWindowDao().insert(com.bydmate.app.data.local.entity.DrivingUsageWindowEntity(
                id = "old", profileId = "profile", driveId = "drive", source = "ELECTRIC", startTs = 1, endTs = 2,
                distanceKm = 1.0, observedMs = 1, lowKm = 1.0, mediumKm = 0.0, highKm = 0.0,
                stationaryMs = 0, movingMs = 1, temperatureMs = 0, energyProvenance = "UNKNOWN", qualityFlags = 0, policyVersion = 1))
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_prune BEFORE DELETE ON driving_usage_windows BEGIN SELECT RAISE(ABORT, 'injected'); END")
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.getCurrent() } returns null
            val recorder = TripRecorder(mockk<TripDao>(relaxed = true), state,
                mockk<EnergyDataReader> { every { isAvailable() } returns true },
                mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { 100000000000 }, { VehicleKind.HYBRID })
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000 }, { 100000000000 }, backgroundScope)
            val errors = mutableListOf<Exception>()
            val binding = UsageTrackingServiceBinding(recorder, UsageTrackingCoordinator(repo) { 1000 }, errors::add)
            binding.coldStart(VehicleKind.HYBRID)
            assertEquals(1, errors.size)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_prune")
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(diParsData(powerState = 2), 1001, 100000000001), null, null)
            assertEquals(1, errors.size)
            assertNotNull(repo.state.value.diagnostics)
            binding.stop()
        } finally { db.close() }
    }

}
