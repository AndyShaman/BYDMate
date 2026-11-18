package com.bydmate.app.data.usage

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.repository.AdaptiveUsageRepository
import com.bydmate.app.data.repository.UsageProfileRepository
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.remote.diParsData
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import io.mockk.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UsageTrackingCoordinatorTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `full coordinator rejects a sample and waits to retain the boundary`() = runTest {
        val repo = mockk<AdaptiveUsageRepository>(relaxed = true)
        var failing = true
        var completedDisconnects = 0
        coEvery { repo.disconnect() } coAnswers {
            if (failing) throw IllegalStateException("injected")
            completedDisconnects++
        }
        val coordinator = UsageTrackingCoordinator(repo) { 1000 }
        coordinator.startRun()
        val sample = TimedSnapshot(diParsData(powerState = 2), 1000, 101_000)
        repeat(256) { coordinator.disconnect() }
        assertTrue(runCatching { coordinator.sample(sample, 500, false) }.isFailure)
        val boundary = launch { coordinator.disconnect() }
        runCurrent()
        assertFalse(boundary.isCompleted)
        failing = false
        advanceTimeBy(1000); runCurrent()
        assertTrue(boundary.isCompleted)
        assertEquals(258, completedDisconnects) // queued boundaries, overflow gap, requested boundary
        coordinator.stopRun()
    }
    @Test fun `passive to native retains drive and closes passive without completing drive`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { t })
            coordinator.startRun()
            val data = diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2)
            coordinator.sample(TimedSnapshot(data, t, 101_000), 500, passive = true)
            val passive = db.usageCheckpointDao().findOpenForInstallationAndStart("install", 101_000).single()
            t = 2000
            val hooks = coordinator.hooks(500, TimedSnapshot(data, t, 102_000))
            val native = checkNotNull(hooks.open(102_000, false))
            val closed = checkNotNull(db.usageCheckpointDao().get(passive.driveId, passive.legId))
            assertEquals("CLOSED", closed.status)
            assertEquals(native.driveId, passive.driveId)
            assertNotEquals(native.legId, passive.legId)
            coordinator.stopRun()
        } finally { db.close() }
    }
    @Test fun `prior identity requires one exact same installation checkpoint`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000 }, { 101_000 }, backgroundScope)
            repo.startRun()
            val old = repo.openNative(500, 101_000)
            repo.closeNative(101_000, 102_000)
            assertEquals(old.legId, repo.priorNativeIdentity(101_000)?.legId)
            assertEquals(old.legId, UsageTrackingCoordinator(repo, { 1000 }).priorHooks().prior(101_000)?.legId)
            assertNull(repo.priorNativeIdentity(100_999))
            repo.stopRun()
        } finally { db.close() }
    }

    @Test fun `pre-run native edge is withheld and later recovery marks missing coverage`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { t })
            coordinator.startRun()
            val data = diParsData(powerState = 2, mileage = 100.0)
            assertNull(coordinator.hooks(500, TimedSnapshot(data, 999, 100_999)).open(100_999, false))
            assertTrue(db.usageCheckpointDao().findOpenForInstallationAndStart("install", 100_999).isEmpty())
            t++
            val recovered = checkNotNull(coordinator.hooks(500, TimedSnapshot(data, t, 101_001)).open(100_999, false))
            assertTrue(checkNotNull(db.usageCheckpointDao().get(recovered.driveId, recovered.legId)).fuelMissingInterval)
            coordinator.stopRun()
        } finally { db.close() }
    }

    @Test fun `failed native open retries the same identity before close`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000 }, { 101_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { 1000 })
            coordinator.startRun()
            val hooks = coordinator.hooks(500, TimedSnapshot(diParsData(powerState = 2), 1000, 101_000))
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_open BEFORE INSERT ON usage_checkpoints BEGIN SELECT RAISE(ABORT, 'injected'); END")
            assertNull(hooks.open(101_000, false))
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_open")
            val identity = checkNotNull(hooks.open(101_000, false))
            hooks.close(101_000, 102_000)
            val saved = checkNotNull(db.usageCheckpointDao().get(identity.driveId, identity.legId))
            assertEquals("CLOSED", saved.status)
            assertEquals(102_000L, saved.endTs)
            assertEquals(1, db.usageCheckpointDao().findForInstallationAndStart("install", 101_000).size)
            coordinator.stopRun()
        } finally { db.close() }
    }

    @Test fun `native to passive mode switch preserves gap until next observation`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val profiles = UsageProfileRepository(db)
            profiles.save(com.bydmate.app.data.repository.UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, com.bydmate.app.data.repository.UsageConditions.AUTO))
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { t })
            coordinator.startRun()
            val data = diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2)
            val first = TimedSnapshot(data, t, 101_000)
            val hooks = coordinator.hooks(500, first)
            val native = checkNotNull(hooks.open(101_000, false))
            coordinator.sample(first, 500, passive = false)
            hooks.sourceChanged(101_000, 101_000)
            t = 3000
            coordinator.sample(TimedSnapshot(data, t, 103_000), 500, passive = true)
            val gap = db.usageCoverageGapDao().forDrive(native.driveId).single()
            assertEquals(101_000L, gap.startTs)
            assertEquals(103_000L, gap.endTs)
            assertEquals("MODE_CHANGE", gap.reason)
            assertTrue(checkNotNull(db.usageCheckpointDao().get(native.driveId, native.legId)).fuelMissingInterval)
            coordinator.stopRun()
        } finally { db.close() }
    }

    @Test fun `cold recovery rejects passive unknown and ambiguous native checkpoints`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000 }, { 101_000 }, backgroundScope)
            repo.startRun()
            val data = diParsData(powerState = 2, mileage = 100.0)
            repo.sample(TimedSnapshot(data, 1000, 101_000), 500, passive = true)
            val passive = db.usageCheckpointDao().findOpenForInstallationAndStart("install", 101_000).single()
            assertEquals("passive", passive.recordingSource)
            assertNull(repo.priorNativeIdentity(101_000))
            repo.closePassive()
            db.usageCheckpointDao().upsert(passive.copy(driveId = "unknown", recordingSource = "unknown"))
            assertNull(repo.priorNativeIdentity(101_000))
            val native = repo.openNative(500, 101_000, resumed = true)
            assertNotEquals(passive.legId, native.legId)
            val first = checkNotNull(db.usageCheckpointDao().get(native.driveId, native.legId))
            db.usageCheckpointDao().upsert(first.copy(legId = "another-native"))
            assertNull(repo.priorNativeIdentity(101_000))
            repo.stopRun()
        } finally { db.close() }
    }

    @Test fun `failed checkpoint writes do not block or replay subsequent samples`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var now = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { now }, { now + 100_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { now })
            coordinator.startRun()
            val first = TimedSnapshot(diParsData(powerState = 2, soc = 80, mileage = 100.0), now, now + 100_000)
            val leg = coordinator.hooks(500, first).open(101_000, false)!!
            coordinator.sample(first, 500, passive = false)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_sample BEFORE UPDATE ON usage_checkpoints BEGIN SELECT RAISE(ABORT, 'injected'); END")
            now = 31_000
            coordinator.sample(TimedSnapshot(first.data, now, now + 100_000), 500, passive = false)
            now = 32_000
            coordinator.sample(TimedSnapshot(first.data, now, now + 100_000), 500, passive = false)
            assertEquals(3, repo.state.value.diagnostics?.freshSocCount)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_sample")
            coordinator.flush()
            assertEquals(32_000L, db.usageCheckpointDao().get(leg.driveId, leg.legId)!!.lastProducerMs)
            assertNull(repo.state.value.diagnostics?.rejectionCounts?.get("NON_INCREASING"))
            coordinator.stopRun()
        } finally { db.close() }
    }

    @Test fun `callback received before run cannot be replayed into the new run`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { t })
            val old = TimedSnapshot(diParsData(powerState = 2), t, 101_000)
            assertNull(coordinator.hooks(500, old).open(101_000, false))
            t = 2000
            coordinator.startRun()
            coordinator.flush()
            assertTrue(db.usageCheckpointDao().findOpenForInstallationAndStart("install", 101_000).isEmpty())
            coordinator.stopRun()
        } finally { db.close() }
    }

    @Test fun `restart gap ends at next producer observation rather than receipt clock`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val profiles = UsageProfileRepository(db)
            profiles.save(com.bydmate.app.data.repository.UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, com.bydmate.app.data.repository.UsageConditions.AUTO))
            val data = diParsData(soc = 80, powerState = 2, mileage = 100.0)
            val first = AdaptiveUsageRepository(db, profiles, { "install" }, { t }, { 900_000 }, backgroundScope)
            first.startRun()
            val identity = first.openNative(500, 100_000)
            first.sample(TimedSnapshot(data, t, 101_000))
            first.stopRun()
            t = 2000
            val second = AdaptiveUsageRepository(db, profiles, { "install" }, { t }, { 900_000 }, backgroundScope)
            second.startRun()
            second.openNative(500, 100_000, resumed = true)
            assertTrue(db.usageCoverageGapDao().forDrive(identity.driveId).isEmpty())
            t = 3000
            second.sample(TimedSnapshot(data, t, 103_000))
            val gap = db.usageCoverageGapDao().forDrive(identity.driveId).single()
            assertEquals(101_000L, gap.startTs)
            assertEquals(103_000L, gap.endTs)
            assertEquals("RESTART", gap.reason)
            second.stopRun()
        } finally { db.close() }
    }

    @Test fun `two native legs have distinct IDs in one service drive`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { t })
            coordinator.startRun()
            val data = diParsData(powerState = 2, mileage = 100.0)
            val firstHooks = coordinator.hooks(500, TimedSnapshot(data, t, 101_000))
            val first = checkNotNull(firstHooks.open(101_000, false))
            firstHooks.close(101_000, 101_500)
            t = 2000
            val secondHooks = coordinator.hooks(500, TimedSnapshot(data, t, 102_000))
            val second = checkNotNull(secondHooks.open(102_000, false))
            assertEquals(first.driveId, second.driveId)
            assertNotEquals(first.legId, second.legId)
            secondHooks.close(102_000, 102_500)
            coordinator.closeDrive(500, 102_500)
            coordinator.flush()
            coordinator.stopRun()
        } finally { db.close() }
    }

    @Test fun `same native start in later drive never reuses prior identity`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000 }, { 101_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { 1000 })
            coordinator.startRun()
            val snapshot = TimedSnapshot(diParsData(powerState = 2), 1000, 101_000)
            val firstHooks = coordinator.hooks(500, snapshot)
            val first = checkNotNull(firstHooks.open(101_000, false))
            firstHooks.close(101_000, 102_000)
            coordinator.closeDrive(500, 102_000)
            val second = checkNotNull(coordinator.hooks(600, snapshot).open(101_000, false))
            assertNotEquals(first.driveId, second.driveId)
            assertNotEquals(first.legId, second.legId)
            coordinator.stopRun()
        } finally { db.close() }
    }

    @Test fun `real recorder boundaries and collector use one ordered stream`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            var available = false
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { t })
            val trips = io.mockk.mockk<com.bydmate.app.data.local.dao.TripDao>(relaxed = true)
            val last = io.mockk.mockk<com.bydmate.app.data.local.dao.LastStateDao>(relaxed = true)
            io.mockk.coEvery { last.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
            val energy = io.mockk.mockk<com.bydmate.app.data.local.EnergyDataReader>()
            io.mockk.every { energy.isAvailable() } answers { available }
            val rec = com.bydmate.app.data.trips.TripRecorder(trips, last, energy,
                io.mockk.mockk<com.bydmate.app.data.local.EnergyDataDeadDetector>(relaxed = true), { 72.9 },
                { t + 100_000 }, { com.bydmate.app.data.nativestack.VehicleKind.HYBRID })
            coordinator.startRun()
            val data = diParsData(powerState = 2, soc = 80, mileage = 100.0).copy(fuelTotalL = 10.0)
            var sample = TimedSnapshot(data, t, t + 100_000)
            assertEquals(com.bydmate.app.data.trips.TripRecorder.Source.NATIVE, rec.consume(data, coordinator.hooks(500, sample)))
            coordinator.sample(sample, 500, passive = false)
            t = 2000; sample = TimedSnapshot(data.copy(fuelTotalL = 11.0), t, t + 100_000)
            rec.consume(sample.data, coordinator.hooks(500, sample)); coordinator.sample(sample, 500, passive = false)
            t = 3000; available = true; sample = TimedSnapshot(data.copy(fuelTotalL = 99.0), t, t + 100_000)
            assertEquals(com.bydmate.app.data.trips.TripRecorder.Source.PASSIVE, rec.consume(sample.data, coordinator.hooks(500, sample)))
            coordinator.sample(sample, 500, passive = true)
            val captured = io.mockk.slot<com.bydmate.app.data.local.entity.TripEntity>()
            io.mockk.coVerify(exactly = 1) { trips.insert(capture(captured)) }
            val row = captured.captured
            assertEquals(101_000L, row.startTs); assertEquals(102_000L, row.endTs)
            assertEquals(11.0, row.fuelTotalEnd!!, 0.0)
            val cp = checkNotNull(db.usageCheckpointDao().get(checkNotNull(row.usageDriveId), checkNotNull(row.usageLegId)))
            assertEquals("native", cp.recordingSource); assertEquals("CLOSED", cp.status)
            io.mockk.verify(exactly = 3) { energy.isAvailable() }
            coordinator.stopRun()
        } finally { db.close() }
    }

    @Test fun `whole drive completion preserves the closed native edge`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000 }, { 101_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { 1000 })
            coordinator.startRun()
            val hooks = coordinator.hooks(500, TimedSnapshot(diParsData(powerState = 2), 1000, 101_000))
            val identity = checkNotNull(hooks.open(101_000, false))
            hooks.close(101_000, 102_000)
            coordinator.closeDrive(500, 103_000)
            coordinator.flush()
            assertEquals(102_000L, checkNotNull(db.usageCheckpointDao().get(identity.driveId, identity.legId)).endTs)
            coordinator.stopRun()
        } finally { db.close() }
    }

    @Test fun `abandoned native checkpoint stays unknown until passive producer edge`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val profiles = UsageProfileRepository(db)
            profiles.save(com.bydmate.app.data.repository.UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, com.bydmate.app.data.repository.UsageConditions.AUTO))
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { t })
            coordinator.startRun()
            val data = diParsData(powerState = 2, soc = 80, mileage = 100.0)
            val sample = TimedSnapshot(data, t, 101_000)
            val hooks = coordinator.hooks(500, sample)
            val identity = checkNotNull(hooks.open(101_000, false))
            coordinator.sample(sample, 500, passive = false)
            hooks.abandon(101_000)
            val abandoned = checkNotNull(db.usageCheckpointDao().get(identity.driveId, identity.legId))
            assertEquals("ABANDONED", abandoned.status)
            assertNull(abandoned.endTs)
            assertTrue(abandoned.fuelMissingInterval)
            assertTrue(abandoned.electricMissingInterval)
            t = 3000
            coordinator.sample(TimedSnapshot(data, t, 103_000), 500, passive = true)
            val gap = db.usageCoverageGapDao().forDrive(identity.driveId).single()
            assertEquals(103_000L, gap.endTs)
            coordinator.stopRun()
        } finally { db.close() }
    }

    @Test fun `empty drive completion does not block later observations`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000 }, { 101_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { 1000 })
            coordinator.startRun()
            coordinator.closeDrive(500, 100_500)
            val hooks = coordinator.hooks(600, TimedSnapshot(diParsData(powerState = 2), 1000, 101_000))
            assertNotNull(hooks.open(101_000, false))
            coordinator.flush()
            coordinator.stopRun()
        } finally { db.close() }
    }

    @Test fun `native sample with missing wall cannot continue passive checkpoint`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val coordinator = UsageTrackingCoordinator(repo, { t })
            coordinator.startRun()
            val data = diParsData(powerState = 2, soc = 80, mileage = 100.0)
            coordinator.sample(TimedSnapshot(data, t, 101_000), 500, passive = true)
            val old = db.usageCheckpointDao().findOpenForInstallationAndStart("install", 101_000).single()
            t = 2000
            val noWall = TimedSnapshot(data, t, null)
            assertNull(coordinator.hooks(500, noWall).open(102_000, false))
            coordinator.sample(noWall, 500, passive = false)
            val closed = checkNotNull(db.usageCheckpointDao().get(old.driveId, old.legId))
            assertEquals("CLOSED", closed.status)
            assertEquals(101_000L, closed.endTs)
            assertTrue(closed.fuelMissingInterval)
            coordinator.stopRun()
        } finally { db.close() }
    }

}
