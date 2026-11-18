package com.bydmate.app.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.DrivingUsageWindowEntity
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.domain.usage.WithholdingReason
import com.bydmate.app.data.usage.UsageDriveLifecycle
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AdaptiveUsageRepositoryTest {
    @Test fun `checkpoint close reconciles a finalized row already written`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000L }, { 101000L }, backgroundScope)
            repo.startRun()
            val leg = repo.openNative(500, 100000)
            val id = db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(
                startTs = 100000, endTs = 102000, source = "native_polling", usageDriveId = leg.driveId,
                usageLegId = leg.legId, fuelLiters = 1.0, fuelCoveredMs = 2000))
            repo.closeNative(100000, 102000)
            val cp = checkNotNull(db.usageCheckpointDao().get(leg.driveId, leg.legId))
            assertEquals("TRIP", cp.fuelOwnership)
            assertEquals(id, cp.fuelOwningTripId)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `failed checkpoint handoff rolls close back and retries without replay`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000L }, { 101000L }, backgroundScope)
            repo.startRun()
            val leg = repo.openNative(500, 100000)
            val id = db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(
                startTs = 100000, endTs = 102000, source = "native_polling", usageDriveId = leg.driveId,
                usageLegId = leg.legId, fuelLiters = 1.0, fuelCoveredMs = 2000))
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_handoff BEFORE UPDATE ON usage_checkpoints WHEN NEW.fuel_ownership = 'TRIP' BEGIN SELECT RAISE(ABORT, 'injected'); END")
            try { repo.closeNative(100000, 102000); fail("expected failure") } catch (_: android.database.sqlite.SQLiteException) { }
            assertEquals("ACTIVE", db.usageCheckpointDao().get(leg.driveId, leg.legId)!!.status)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_handoff")
            repo.retry()
            val cp = checkNotNull(db.usageCheckpointDao().get(leg.driveId, leg.legId))
            assertEquals("CLOSED", cp.status)
            assertEquals(id, cp.fuelOwningTripId)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `queued native close retries gap resolution after its original checkpoint expires`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val profiles = UsageProfileRepository(db)
            val profileId = "00000000-0000-0000-0000-000000000001"
            profiles.save(UsageProfile(profileId, "install", 1, true, 10, null, null, null, null, null, UsageConditions.LOW))
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { 1000L }, { 101000L }, backgroundScope)
            repo.startRun()
            val leg = repo.openNative(500, 100000)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_close BEFORE UPDATE ON usage_checkpoints BEGIN SELECT RAISE(ABORT, 'injected'); END")
            assertTrue(runCatching { repo.closeNative(100000, 102000) }.isFailure)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_close")
            val original = db.usageCheckpointDao().get(leg.driveId, leg.legId)!!
            db.usageCheckpointDao().upsert(original.copy(status = "CLOSED", endTs = 102000))
            com.bydmate.app.data.usage.UsageExpiry(db).expire(102000 + 48 * 60 * 60 * 1000L)
            assertNull(db.usageCheckpointDao().get(leg.driveId, leg.legId))
            val id = db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 100000, endTs = 102000,
                source = "native_polling", usageDriveId = leg.driveId, usageLegId = leg.legId,
                fuelLiters = 1.0, fuelTotalStart = 5.0, fuelTotalEnd = 6.0))
            repo.retry()
            assertNotNull(db.tripDao().getById(id))
            assertNull(db.usageCheckpointDao().get(leg.driveId, leg.legId))
            assertEquals(6L, db.usageCoverageGapDao().forDrive(leg.driveId).single().affectedMetrics)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `observations coalesce after failed writes and flush at thirty seconds`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { t }, { t + 100_000 }, backgroundScope)
            repo.startRun()
            val id = repo.openNative(500, 100_000)
            fun frame() = TimedSnapshot(diParsData(soc = 80, speed = 36, mileage = t / 10_000.0, chargeGunState = 1, powerState = 2).copy(engineRpm = 0, fuelTotalL = 0.0), t, t + 100_000)
            t = 2000; repo.sample(frame())
            assertNull(db.usageCheckpointDao().get(id.driveId, id.legId)!!.lastProducerMs)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_checkpoint BEFORE UPDATE ON usage_checkpoints BEGIN SELECT RAISE(ABORT, 'injected'); END")
            t = 31_000; repo.sample(frame())
            t = 32_000; repo.sample(frame())
            t = 33_000; repo.sample(frame())
            assertEquals(33_000L, repo.state.value.live!!.currentLeg!!.monotonicTimeMs)
            val liveRevision = repo.state.value.live!!.legs.single().checkpoint.frameRevision
            assertTrue(liveRevision > db.usageCheckpointDao().get(id.driveId, id.legId)!!.frameRevision)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_checkpoint")
            repo.retry()
            assertEquals(33_000L, db.usageCheckpointDao().get(id.driveId, id.legId)!!.lastProducerMs)
            assertEquals(liveRevision, db.usageCheckpointDao().get(id.driveId, id.legId)!!.frameRevision)
            t = 34_000; repo.sample(frame())
            repo.closeNative(100_000, 134_000)
            val closed = db.usageCheckpointDao().get(id.driveId, id.legId)!!
            assertEquals(34_000L, closed.lastProducerMs)
            assertEquals("CLOSED", closed.status)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `passive leg closes before native leg without completing drive`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val data = diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2)
            repo.startRun()
            repo.sample(TimedSnapshot(data, t, t + 100_000), 500, passive = true)
            val passive = checkNotNull(repo.closePassive())
            t += 1000
            val native = repo.openNative(500, 102_000)
            assertEquals(UsageDriveLifecycle("install").driveId(500), native.driveId)
            val closed = checkNotNull(db.usageCheckpointDao().get(passive.driveId, passive.legId))
            assertEquals("CLOSED", closed.status)
            assertTrue(closed.fuelMissingInterval)
            assertTrue(closed.electricMissingInterval)
            assertEquals(passive.driveId, native.driveId)
            assertNotEquals(passive.legId, native.legId)
            assertNull(repo.closePassive())
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `passive to native handoff records unknown coverage between observed edges`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val profiles = UsageProfileRepository(db)
            profiles.save(UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, UsageConditions.AUTO))
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val data = diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2)
            repo.startRun()
            repo.sample(TimedSnapshot(data, t, t + 100_000), 500, passive = true)
            val passive = checkNotNull(repo.closePassive())
            t = 5000
            repo.openNative(500, 105_000)
            repo.sample(TimedSnapshot(data, t, t + 100_000))
            val gap = db.usageCoverageGapDao().forDrive(passive.driveId).single()
            assertEquals(101_000L, gap.startTs)
            assertEquals(105_000L, gap.endTs)
            assertEquals("MODE_CHANGE", gap.reason)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `passive close retains last observed wall boundary after null wall sample`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val data = diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2)
            repo.startRun()
            repo.sample(TimedSnapshot(data, t, 101_000), 500, passive = true)
            t = 2000
            repo.sample(TimedSnapshot(data, t, null), 500, passive = true)
            val leg = checkNotNull(repo.closePassive())
            val checkpoint = checkNotNull(db.usageCheckpointDao().get(leg.driveId, leg.legId))
            assertEquals("CLOSED", checkpoint.status)
            assertEquals(101_000L, checkpoint.endTs)
            assertTrue(checkpoint.fuelMissingInterval)
            assertTrue(checkpoint.electricMissingInterval)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `whole drive close clears passive retry identity`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000 }, { 101_000 }, backgroundScope)
            val data = diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2)
            repo.startRun()
            repo.sample(TimedSnapshot(data, 1000, 101_000), 500, passive = true)
            repo.closePassive()
            repo.closeDrive(500, 101_000)
            assertNull(repo.closePassive())
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `failed passive close returns the same identity after retry`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000 }, { 101_000 }, backgroundScope)
            val data = diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2)
            repo.startRun()
            repo.sample(TimedSnapshot(data, 1000, 101_000), 500, passive = true)
            val original = db.usageCheckpointDao().findOpenForInstallationAndStart("install", 101_000).single()
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_passive_close BEFORE UPDATE ON usage_checkpoints BEGIN SELECT RAISE(ABORT, 'injected'); END")
            assertTrue(runCatching { repo.closePassive() }.isFailure)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_passive_close")
            repo.retry()
            assertEquals(original.legId, repo.closePassive()?.legId)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `disconnect records missing coverage through the next producer wall time`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val profiles = UsageProfileRepository(db)
            profiles.save(UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, UsageConditions.AUTO))
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val data = diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2).copy(engineRpm = 0)
            repo.startRun(); val leg = repo.openNative(500, 100_000)
            repo.sample(TimedSnapshot(data, t, t + 100_000)); repo.disconnect()
            assertTrue(db.usageCheckpointDao().get(leg.driveId, leg.legId)!!.fuelMissingInterval)
            t = 3000; repo.sample(TimedSnapshot(data, t, t + 100_000))
            val gap = db.usageCoverageGapDao().forDrive(leg.driveId).single()
            assertEquals(101_000L, gap.startTs); assertEquals(103_000L, gap.endTs); assertEquals("DISCONNECT", gap.reason)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `failed native open returns same identity after retry`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 1000 }, { 101_000 }, backgroundScope)
            repo.startRun()
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_checkpoint BEFORE INSERT ON usage_checkpoints BEGIN SELECT RAISE(ABORT, 'injected'); END")
            assertTrue(runCatching { repo.openNative(500, 100_000) }.isFailure)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_checkpoint")
            repo.retry()
            val leg = repo.openNative(500, 100_000)
            assertEquals(leg.legId, db.usageCheckpointDao().get(leg.driveId, leg.legId)!!.legId)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_close BEFORE UPDATE ON usage_checkpoints BEGIN SELECT RAISE(ABORT, 'injected'); END")
            assertTrue(runCatching { repo.closeNative(100_000, 101_000) }.isFailure)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_close")
            repo.retry()
            assertEquals(leg.legId, repo.closeNative(100_000, 101_000)!!.legId)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `drive completion requires its checkpoint`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val profiles = UsageProfileRepository(db)
            val p = UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, UsageConditions.AUTO)
            profiles.save(p)
            val drive = UsageDriveLifecycle("install").driveId(500)
            db.drivingUsageWindowDao().insert(DrivingUsageWindowEntity(id = "orphan", profileId = p.id, driveId = drive, source = "ELECTRIC", startTs = 1, endTs = 2, distanceKm = 5.0, observedMs = 1000, lowKm = 5.0, mediumKm = 0.0, highKm = 0.0, stationaryMs = 0, movingMs = 1000, temperatureMs = 0, energyProvenance = "MISSING", qualityFlags = 0, policyVersion = 1))
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { 1000 }, { 100_000 }, backgroundScope)
            repo.startRun()
            assertTrue(runCatching { repo.closeDrive(500, 100_000) }.isFailure)
            assertFalse(db.drivingUsageWindowDao().all().single().driveCompleted)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `checkpoint signal counts belong to each leg`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val data = diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2).copy(engineRpm = 0)
            repo.startRun(); val first = repo.openNative(500, 100_000)
            repo.sample(TimedSnapshot(data, t, t + 100_000)); t += 1000
            repo.sample(TimedSnapshot(data, t, t + 100_000)); repo.closeNative(100_000, 102_000)
            val second = repo.openNative(500, 102_000); t += 1000
            repo.sample(TimedSnapshot(data, t, t + 100_000))
            repo.retry()
            assertEquals(2, db.usageCheckpointDao().get(first.driveId, first.legId)!!.freshSocCount)
            assertEquals(1, db.usageCheckpointDao().get(second.driveId, second.legId)!!.freshSocCount)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `null wall passive sample remains diagnostic without an invented boundary`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var elapsed = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { elapsed }, { elapsed + 100_000 }, backgroundScope)
            repo.startRun()
            val data = diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2).copy(engineRpm = 0)
            repo.sample(TimedSnapshot(data, elapsed, null), 500, true)
            assertEquals(80, repo.state.value.current!!.soc); assertNull(repo.state.value.current!!.wallMs)
            assertTrue(db.usageCheckpointDao().findOpenForInstallationAndStart("install", 101_000).isEmpty())
            elapsed += 1000
            repo.sample(TimedSnapshot(data, elapsed, 102_000), 500, true)
            val checkpoint = db.usageCheckpointDao().findOpenForInstallationAndStart("install", 102_000).single()
            assertTrue(checkpoint.fuelMissingInterval); assertTrue(checkpoint.electricMissingInterval)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `unconfirmed profile requires setup even with a reserve`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val profiles = UsageProfileRepository(db)
            profiles.save(UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, false, 10, null, null, null, null, null, UsageConditions.LOW))
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { 1000 }, { 101_000 }, backgroundScope)
            repo.startRun(); val leg = repo.openNative(500, 100_000)
            repo.sample(TimedSnapshot(diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2).copy(engineRpm = 0), 1000, 101_000))
            assertEquals(WithholdingReason.MISSING_CONFIGURATION, repo.state.value.electric!!.reason)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `petrol window survives recreation and duplicate emission is rejected`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 0L
            val profiles = UsageProfileRepository(db)
            profiles.save(UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, UsageConditions.AUTO))
            fun repository() = AdaptiveUsageRepository(db, profiles, { "install" }, { t }, { t + 100_000 }, backgroundScope)
            val repo = repository(); repo.startRun(); repo.openNative(500, 100_000)
            for (i in 0..260) {
                t = i * 10_000L
                val soc = if (i <= 50) 80 - i / 10 else 75
                val fuel = if (i <= 50) 0.0 else (i - 50) / 200.0
                val snapshot = TimedSnapshot(diParsData(soc = soc, speed = 36, mileage = i / 10.0, chargeGunState = 1, powerState = 2).copy(engineRpm = if (i <= 50) 0 else null, fuelTotalL = fuel, mileageHevKm = 0), t, t + 100_000)
                repo.sample(snapshot)
                if (i == 260) repo.sample(snapshot)
            }
            assertEquals(setOf("ELECTRIC", "PETROL"), db.drivingUsageWindowDao().all().map { it.source }.toSet())
            val rows = db.drivingUsageWindowDao().all()
            assertTrue(rows.all { it.observationRunId == repo.state.value.diagnostics!!.runId })
            assertEquals(1, repo.state.value.diagnostics!!.rejectionCounts["NON_INCREASING"])
            repo.stopRun(); val next = repository(); next.startRun()
            assertEquals(rows, db.drivingUsageWindowDao().all()); next.stopRun()
        } finally { db.close() }
    }
    @Test fun `profile revision updates as one state and installation stays bound`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val profiles = UsageProfileRepository(db)
            val initial = UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, UsageConditions.LOW)
            profiles.save(initial)
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { 1000 }, { 101_000 }, repoScope)
            repo.startRun(); repo.openNative(500, 100_000)
            repo.sample(TimedSnapshot(diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2).copy(engineRpm = 0), 1000, 101_000))
            profiles.save(initial.copy(revision = 2, batteryReservePercent = 20, conditions = UsageConditions.HIGH))
            val state = withTimeout(5_000) { repo.state.first { it.profile?.revision == 2L } }
            assertEquals(20, state.profile!!.batteryReservePercent); assertEquals(UsageConditions.HIGH, state.profile!!.conditions)
            assertTrue(runCatching { profiles.save(initial.copy(installationId = "other", revision = 3)) }.isFailure)
            assertEquals("install", profiles.get()!!.installationId)
            repo.stopRun()
        } finally { repoScope.cancel(); db.close() }
    }
    @Test fun `drive completion and checkpoint close roll back together`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 0L
            val profiles = UsageProfileRepository(db)
            profiles.save(UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, UsageConditions.AUTO))
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { t }, { t + 100_000 }, backgroundScope)
            repo.startRun(); val leg = repo.openNative(500, 100_000)
            for (i in 0..50) { t = i * 10_000L; repo.sample(TimedSnapshot(diParsData(soc = 80 - i / 10, speed = 36, mileage = i / 10.0, chargeGunState = 1, powerState = 2).copy(engineRpm = 0, fuelTotalL = 0.0, mileageHevKm = 0), t, t + 100_000)) }
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_completion BEFORE UPDATE OF drive_completed ON driving_usage_windows BEGIN SELECT RAISE(ABORT, 'injected'); END")
            assertTrue(runCatching { repo.closeDrive(500, 600_000) }.isFailure)
            assertNull(db.usageCheckpointDao().get(leg.driveId, leg.legId)!!.endTs)
            assertFalse(db.drivingUsageWindowDao().all().single().driveCompleted)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_completion")
            repo.retry()
            assertEquals(600_000L, db.usageCheckpointDao().get(leg.driveId, leg.legId)!!.endTs)
            assertTrue(db.drivingUsageWindowDao().all().single().driveCompleted)
            repo.closeDrive(500, 600_000)
            t += 10_000
            repo.sample(TimedSnapshot(diParsData(soc = 75, speed = 36, mileage = 5.1, chargeGunState = 1, powerState = 2).copy(engineRpm = 0, fuelTotalL = 0.0, mileageHevKm = 0), t, t + 100_000))
            assertEquals(600_000L, db.usageCheckpointDao().get(leg.driveId, leg.legId)!!.endTs)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `pre run replay cannot create a passive leg`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { 10_000 }, { 110_000 }, backgroundScope)
            repo.startRun()
            val replay = TimedSnapshot(diParsData(soc = 80, speed = 20, mileage = 1.0, chargeGunState = 1, powerState = 2), 9_999, 109_999)
            repo.sample(replay, sessionStartMs = 500, passive = true)
            assertNull(db.usageCheckpointDao().findOpenForInstallationAndStart("install", 109_999).firstOrNull())
            repo.stopRun()
        } finally { db.close() }
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `startup and daily retention remove old and excess windows`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val now = 100L * 86_400_000
            val dao = db.drivingUsageWindowDao()
            fun window(id: Int, end: Long) = DrivingUsageWindowEntity(id = "$id", profileId = "p", driveId = "$id", source = "ELECTRIC", startTs = end - 1, endTs = end, distanceKm = 5.0, observedMs = 1000, lowKm = 5.0, mediumKm = 0.0, highKm = 0.0, stationaryMs = 0, movingMs = 1000, temperatureMs = 0, energyProvenance = "MISSING", qualityFlags = 0, policyVersion = 1)
            repeat(2001) { dao.insert(window(it, now - 2001 + it)) }
            dao.insert(window(9999, now - 91L * 86_400_000))
            val profiles = UsageProfileRepository(db)
            val ticks = Channel<Unit>(Channel.UNLIMITED)
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { testScheduler.currentTime }, { now + testScheduler.currentTime }, backgroundScope, { ticks.receive() })
            repo.startRun(); assertEquals(2000, dao.all().size); assertFalse(dao.all().any { it.id == "9999" || it.id == "0" })
            dao.insert(window(9998, now - 90L * 86_400_000 + 1000))
            runCurrent(); advanceTimeBy(86_401_000); ticks.send(Unit); runCurrent()
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                withTimeout(5_000) { while (dao.all().any { it.id == "9998" }) kotlinx.coroutines.delay(10) }
            }
            assertFalse(dao.all().any { it.id == "9998" })
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `private installation id is stable and restored profile cannot claim it`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val id = AdaptiveUsageRepository.installationId(context)
        assertEquals(id, AdaptiveUsageRepository.installationId(context))
        assertFalse(com.bydmate.app.data.backup.BackupManager.PREFS_FILES.contains("adaptive_usage_installation"))
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val profiles = UsageProfileRepository(db)
            profiles.save(UsageProfile("00000000-0000-0000-0000-000000000001", "other-install", 1, true, 10, null, null, null, null, null, UsageConditions.LOW))
            val repo = AdaptiveUsageRepository(db, profiles, { id }, { 0 }, { 100_000 }, backgroundScope)
            repo.startRun(); assertTrue(repo.state.value.installationMismatch); assertNull(repo.state.value.electric); repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `failed insert retries the same accepted window exactly once`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var t = 0L
            val profiles = UsageProfileRepository(db)
            profiles.save(UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, UsageConditions.AUTO))
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { t }, { t + 100_000 }, backgroundScope)
            repo.startRun(); repo.openNative(500, 100_000)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_window BEFORE INSERT ON driving_usage_windows BEGIN SELECT RAISE(ABORT, 'injected'); END")
            for (i in 0..49) {
                t = i * 10_000L
                repo.sample(TimedSnapshot(diParsData(soc = 80 - i / 10, speed = 36, mileage = i / 10.0, chargeGunState = 1, powerState = 2).copy(engineRpm = 0, fuelTotalL = 0.0, mileageHevKm = 0), t, t + 100_000))
            }
            t = 500_000
            repo.sample(TimedSnapshot(diParsData(soc = 75, speed = 36, mileage = 5.0, chargeGunState = 1, powerState = 2).copy(engineRpm = 0, fuelTotalL = 0.0, mileageHevKm = 0), t, t + 100_000))
            assertTrue(db.drivingUsageWindowDao().all().isEmpty())
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_window")
            repo.retry(); repo.retry()
            assertEquals(1, db.drivingUsageWindowDao().all().size)
            repo.stopRun()
        } finally { db.close() }
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `timer expires readings without further samples and disconnect clears them`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val profiles = UsageProfileRepository(db)
            profiles.save(UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, UsageConditions.LOW))
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { testScheduler.currentTime }, { 100_000 + testScheduler.currentTime }, backgroundScope)
            repo.startRun(); val leg = repo.openNative(500, 100_000)
            fun sample() = TimedSnapshot(diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2).copy(engineRpm = 0, fuelTotalL = 0.0, mileageHevKm = 0), testScheduler.currentTime, 100_000 + testScheduler.currentTime)
            repo.sample(sample()); assertEquals(80, repo.state.value.current!!.soc)
            runCurrent(); advanceTimeBy(15_001); runCurrent()
            repo.retry(); assertNull(repo.state.value.current)
            withTimeout(5_000) { repo.state.first { it.current == null } }
            repo.retry()
            assertEquals(1, repo.state.value.diagnostics!!.rejectionCounts["EXPIRED"])
            assertEquals("EXPIRED", db.usageCheckpointDao().get(leg.driveId, leg.legId)!!.lastRejectionReason)
            repo.sample(sample()); assertEquals(80, repo.state.value.current!!.soc)
            repo.disconnect(); assertNull(repo.state.value.current)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `resume requires exactly one matching open checkpoint`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val profiles = UsageProfileRepository(db)
            profiles.save(UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, UsageConditions.AUTO))
            fun repository() = AdaptiveUsageRepository(db, profiles, { "install" }, { 10_000 }, { 200_000 }, backgroundScope)
            val first = repository(); first.startRun()
            val original = first.openNative(500, 100_000); first.stopRun()
            val second = repository(); second.startRun()
            assertEquals(original.legId, second.openNative(500, 100_000, true).legId)
            second.stopRun()
            val existing = db.usageCheckpointDao().get(original.driveId, original.legId)!!
            db.usageCheckpointDao().upsert(existing.copy(driveId = "other-drive", legId = "other-leg"))
            val third = repository(); third.startRun()
            assertNotEquals(original.legId, third.openNative(500, 100_000, true).legId)
            third.stopRun()
            val missing = repository(); missing.startRun()
            assertFalse(missing.openNative(500, 150_000, true).recovered)
            missing.stopRun()
            val foreign = AdaptiveUsageRepository(db, profiles, { "other" }, { 10_000 }, { 200_000 }, backgroundScope)
            foreign.startRun(); assertFalse(foreign.openNative(500, 100_000, true).recovered); foreign.stopRun()
        } finally { db.close() }
    }
    @Test fun `producer edges survive recreation and drive closes only at drive end`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var elapsed = 1000L
            val profiles = UsageProfileRepository(db)
            val profile = UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1, true, 10, null, null, null, null, null, UsageConditions.AUTO)
            profiles.save(profile)
            val repo = AdaptiveUsageRepository(db, profiles, { "install" }, { elapsed }, { elapsed + 100_000 }, backgroundScope)
            repo.startRun()
            repo.openNative(500, 100_000)
            fun sample(t: Long, km: Double, soc: Int) = TimedSnapshot(diParsData(soc = soc, speed = 36, mileage = km, chargeGunState = 1, powerState = 2).copy(engineRpm = 0, fuelTotalL = 0.0, mileageHevKm = 0), t, t + 100_000)
            repo.sample(sample(999, 0.0, 80))
            assertEquals(1, repo.state.value.diagnostics!!.rejectionCounts["PRE_RUN"])
            for (i in 0..50) { elapsed = 1000L + i * 10_000L; repo.sample(sample(elapsed, i / 10.0, 80 - i / 10)) }
            val row = db.drivingUsageWindowDao().all().single()
            assertEquals(1000L, row.startMonotonicMs); assertEquals(501000L, row.endMonotonicMs)
            assertEquals(101_000L, row.startTs); assertEquals(601_000L, row.endTs); assertEquals("ELECTRIC", row.source)
            assertEquals(repo.state.value.diagnostics!!.runId, row.observationRunId)
            repo.closeNative(100_000, 601_000)
            assertFalse(db.drivingUsageWindowDao().all().single().driveCompleted)
            val secondLeg = repo.openNative(500, 700_000)
            assertEquals(row.driveId, secondLeg.driveId)
            repo.closeNative(700_000, 701_000)
            assertFalse(db.drivingUsageWindowDao().all().single().driveCompleted)
            repo.closeDrive(500, 701_000)
            assertTrue(db.drivingUsageWindowDao().all().single().driveCompleted)
            elapsed += 5_000; repo.retry()
            assertEquals(5_000L, repo.state.value.electric!!.latestCompletedWindowAgeMs)
            repo.stopRun()
            val next = AdaptiveUsageRepository(db, profiles, { "install" }, { elapsed }, { elapsed + 100_000 }, backgroundScope)
            next.startRun()
            assertEquals(1, db.drivingUsageWindowDao().all().size)
            next.stopRun()
        } finally { db.close() }
    }
}
