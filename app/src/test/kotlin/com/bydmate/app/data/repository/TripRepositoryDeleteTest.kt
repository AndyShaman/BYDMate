package com.bydmate.app.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import com.bydmate.app.data.local.entity.DrivingUsageWindowEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric tests for TripRepository.deleteTrip().
 * Uses a real in-memory Room DB so withTransaction semantics are real
 * (no MockK extension-function workaround needed).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TripRepositoryDeleteTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: TripRepository

    @Before fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = TripRepository(db.tripDao(), db.tripPointDao(), db.tripTombstoneDao(), db)
    }

    @After fun teardown() { db.close() }

    @Test fun `delete of energydata trip writes tombstone and removes trip`() = runBlocking {
        val id = db.tripDao().insert(TripEntity(startTs = 1000L, bydId = 42L))
        repo.deleteTrip(TripEntity(id = id, startTs = 1000L, bydId = 42L))
        assertNull("trip must be gone after delete", db.tripDao().getById(id))
        assertTrue("tombstone must exist for bydId=42", db.tripTombstoneDao().exists(42L))
    }

    @Test fun `delete of live trip without bydId removes trip and writes no tombstone`() = runBlocking {
        val id = db.tripDao().insert(TripEntity(startTs = 2000L, bydId = null))
        repo.deleteTrip(TripEntity(id = id, startTs = 2000L, bydId = null))
        assertNull("trip must be gone after delete", db.tripDao().getById(id))
        // bydId=0 is the sentinel for "no bydId" in TripTombstoneEntity — must NOT be inserted.
        assertFalse("no tombstone must be written for a live trip", db.tripTombstoneDao().exists(0L))
    }

    @Test fun `delete uses current promoted identity instead of stale UI copy`() = runBlocking {
        val stale = TripEntity(startTs = 2500L, source = "live")
        val id = db.tripDao().insert(stale)
        db.tripDao().update(stale.copy(id = id, source = "energydata", bydId = 84L))

        repo.deleteTrip(stale.copy(id = id))

        assertNull(db.tripDao().getById(id))
        assertTrue("promoted car identity must be tombstoned", db.tripTombstoneDao().exists(84L))
    }

    @Test fun `tombstone is present and trip is gone after atomic delete`() = runBlocking {
        val id = db.tripDao().insert(TripEntity(startTs = 3000L, bydId = 99L))
        // Insert a trip, then delete atomically. End state: trip gone, tombstone present.
        repo.deleteTrip(TripEntity(id = id, startTs = 3000L, bydId = 99L))
        assertNull("trip entity must not exist", db.tripDao().getById(id))
        assertTrue("tombstone for bydId=99 must exist", db.tripTombstoneDao().exists(99L))
    }
    @Test fun `delete suppresses only the bound checkpoint and queued updates cannot revive it`() = runBlocking {
        fun checkpoint(leg: String) = UsageCheckpointEntity(
            driveId = "drive", legId = leg, installationId = "install", generation = 1,
            startTs = 1000, endTs = 2000, odometerStartProvenance = "observed",
            odometerEndProvenance = "observed", status = "ACTIVE", fuelOwnership = "unknown",
            electricOwnership = "unknown", engineDistanceProvenance = "missing")
        val bound = checkpoint("bound")
        db.usageCheckpointDao().upsert(bound)
        db.usageCheckpointDao().upsert(checkpoint("other"))
        val id = db.tripDao().insert(TripEntity(startTs = 1000, usageDriveId = "drive", usageLegId = "bound"))

        repo.deleteTrip(TripEntity(id = id, startTs = 1000))
        db.usageCheckpointDao().updateObservation(bound)

        org.junit.Assert.assertEquals("SUPPRESSED", db.usageCheckpointDao().get("drive", "bound")?.status)
        org.junit.Assert.assertEquals("ACTIVE", db.usageCheckpointDao().get("drive", "other")?.status)
    }

    @Test fun `deletion removes only overlapping windows and blocks queued insertion`() = runBlocking {
        val checkpoint = UsageCheckpointEntity(driveId = "drive", legId = "leg", installationId = "i", generation = 1,
            startTs = 1000, endTs = 2000, odometerStartProvenance = "observed", odometerEndProvenance = "observed",
            status = "CLOSED", fuelOwnership = "unknown", electricOwnership = "unknown", engineDistanceProvenance = "missing")
        fun window(id: String, drive: String, start: Long, end: Long) = DrivingUsageWindowEntity(
            id = id, profileId = "p", driveId = drive, source = "fuel", startTs = start, endTs = end,
            distanceKm = 1.0, observedMs = 100, lowKm = 1.0, mediumKm = 0.0, highKm = 0.0,
            stationaryMs = 0, movingMs = 100, temperatureMs = 0, energyProvenance = "observed", qualityFlags = 0, policyVersion = 1)
        db.usageCheckpointDao().upsert(checkpoint)
        val bound = window("bound", "drive", 1200, 1800)
        val later = window("later", "drive", 2000, 2500)
        val other = window("other", "other", 1200, 1800)
        assertTrue(db.drivingUsageWindowDao().insert(bound))
        assertTrue(db.drivingUsageWindowDao().insert(later))
        assertTrue(db.drivingUsageWindowDao().insert(other))
        val id = db.tripDao().insert(TripEntity(startTs = 1000, usageDriveId = "drive", usageLegId = "leg"))
        repo.deleteTrip(TripEntity(id = id, startTs = 1000))
        assertFalse(db.drivingUsageWindowDao().insert(bound))
        org.junit.Assert.assertEquals(setOf("later", "other"), db.drivingUsageWindowDao().all().map { it.id }.toSet())
    }

    @Test fun `failed tombstone rolls back checkpoint suppression`() = runBlocking {
        val checkpoint = UsageCheckpointEntity(driveId = "drive", legId = "leg", installationId = "i", generation = 1,
            startTs = 1000, endTs = 2000, odometerStartProvenance = "observed", odometerEndProvenance = "observed",
            status = "CLOSED", fuelOwnership = "unknown", electricOwnership = "unknown", engineDistanceProvenance = "missing")
        db.usageCheckpointDao().upsert(checkpoint)
        val window = DrivingUsageWindowEntity(id = "rollback", profileId = "p", driveId = "drive", source = "fuel",
            startTs = 1200, endTs = 1800, distanceKm = 1.0, observedMs = 100, lowKm = 1.0, mediumKm = 0.0,
            highKm = 0.0, stationaryMs = 0, movingMs = 100, temperatureMs = 0, energyProvenance = "observed", qualityFlags = 0, policyVersion = 1)
        assertTrue(db.drivingUsageWindowDao().insert(window))
        val id = db.tripDao().insert(TripEntity(startTs = 1000, bydId = 42, usageDriveId = "drive", usageLegId = "leg"))
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_tombstone BEFORE INSERT ON trip_tombstones BEGIN SELECT RAISE(ABORT, 'failure'); END")
        try { repo.deleteTrip(TripEntity(id = id, startTs = 1000)); org.junit.Assert.fail("delete must fail") } catch (_: android.database.SQLException) { }
        org.junit.Assert.assertEquals("CLOSED", db.usageCheckpointDao().get("drive", "leg")?.status)
        org.junit.Assert.assertEquals(listOf("rollback"), db.drivingUsageWindowDao().all().map { it.id })
        assertTrue(db.tripDao().getById(id) != null)
    }

    @Test fun `overlap with another leg does not delete an ambiguous window`() = runBlocking {
        fun checkpoint(leg: String, start: Long, end: Long) = UsageCheckpointEntity(driveId = "drive", legId = leg,
            installationId = "i", generation = 1, startTs = start, endTs = end, odometerStartProvenance = "observed",
            odometerEndProvenance = "observed", status = "CLOSED", fuelOwnership = "unknown", electricOwnership = "unknown", engineDistanceProvenance = "missing")
        db.usageCheckpointDao().upsert(checkpoint("bound", 1000, 2000))
        db.usageCheckpointDao().upsert(checkpoint("other", 1500, 2500))
        val window = DrivingUsageWindowEntity(id = "ambiguous", profileId = "p", driveId = "drive", source = "fuel",
            startTs = 1600, endTs = 1800, distanceKm = 1.0, observedMs = 100, lowKm = 1.0, mediumKm = 0.0,
            highKm = 0.0, stationaryMs = 0, movingMs = 100, temperatureMs = 0, energyProvenance = "observed", qualityFlags = 0, policyVersion = 1)
        assertTrue(db.drivingUsageWindowDao().insert(window))
        val id = db.tripDao().insert(TripEntity(startTs = 1000, usageDriveId = "drive", usageLegId = "bound"))
        repo.deleteTrip(TripEntity(id = id, startTs = 1000))
        assertTrue(db.drivingUsageWindowDao().all().isEmpty())
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM driving_usage_windows WHERE id = 'ambiguous'").use {
            assertTrue(it.moveToFirst())
            org.junit.Assert.assertEquals(1, it.getInt(0))
        }
    }

    @Test fun `expired bound trip deletion keeps terminal guard and rejects late writes`() = runBlocking {
        val cp = UsageCheckpointEntity(driveId = "drive", legId = "leg", installationId = "i", generation = 1,
            startTs = 1000, endTs = 2000, odometerStartProvenance = "observed", odometerEndProvenance = "observed",
            status = "CLOSED", fuelOwnership = "unknown", electricOwnership = "unknown", engineDistanceProvenance = "missing")
        fun window(id: String, start: Long, end: Long) = DrivingUsageWindowEntity(id = id, profileId = "p", driveId = "drive", source = "fuel",
            startTs = start, endTs = end, distanceKm = 1.0, observedMs = 100, lowKm = 1.0, mediumKm = 0.0,
            highKm = 0.0, stationaryMs = 0, movingMs = 100, temperatureMs = 0, energyProvenance = "observed", qualityFlags = 0, policyVersion = 1)
        db.usageCheckpointDao().upsert(cp)
        val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, bydId = 42, usageDriveId = "drive", usageLegId = "leg"))
        assertTrue(db.drivingUsageWindowDao().insert(window("bound", 1200, 1800)))
        db.usageCheckpointDao().upsert(cp.copy(legId = "other", startTs = 2100, endTs = 2500, status = "ACTIVE"))
        assertTrue(db.drivingUsageWindowDao().insert(window("other", 2100, 2500)))
        com.bydmate.app.data.usage.UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
        assertNull(db.usageCheckpointDao().get("drive", "leg"))
        repo.deleteTrip(TripEntity(id = id, startTs = 1000))
        assertNull(db.tripDao().getById(id))
        org.junit.Assert.assertEquals(listOf("other"), db.drivingUsageWindowDao().all().map { it.id })
        assertFalse(db.drivingUsageWindowDao().insert(window("late", 1300, 1700)))
        db.usageCheckpointDao().insertOpen(cp.copy(status = "ACTIVE", endTs = null))
        assertNull(db.usageCheckpointDao().get("drive", "leg"))
        val lateId = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, source = "native_polling",
            usageDriveId = "drive", usageLegId = "leg", fuelLiters = 1.0, fuelTotalStart = 5.0, fuelTotalEnd = 6.0))
        com.bydmate.app.data.usage.UsageGapResolver(db).resolve(lateId, "i", "p")
        val gap = db.usageCoverageGapDao().forDrive("drive").single()
        org.junit.Assert.assertEquals("trip_deleted", gap.reason)
        org.junit.Assert.assertEquals(0L, gap.affectedMetrics)
    }

    @Test fun `failed tombstone restores expired guard and window`() = runBlocking {
        val cp = UsageCheckpointEntity(driveId = "drive", legId = "leg", installationId = "i", generation = 1,
            startTs = 1000, endTs = 2000, odometerStartProvenance = "observed", odometerEndProvenance = "observed",
            status = "CLOSED", fuelOwnership = "unknown", electricOwnership = "unknown", engineDistanceProvenance = "missing")
        val window = DrivingUsageWindowEntity(id = "bound", profileId = "p", driveId = "drive", source = "fuel",
            startTs = 1200, endTs = 1800, distanceKm = 1.0, observedMs = 100, lowKm = 1.0, mediumKm = 0.0,
            highKm = 0.0, stationaryMs = 0, movingMs = 100, temperatureMs = 0, energyProvenance = "observed", qualityFlags = 0, policyVersion = 1)
        db.usageCheckpointDao().upsert(cp)
        val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, bydId = 42, usageDriveId = "drive", usageLegId = "leg"))
        assertTrue(db.drivingUsageWindowDao().insert(window))
        com.bydmate.app.data.usage.UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
        val before = db.usageCoverageGapDao().forDrive("drive").single()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_tombstone BEFORE INSERT ON trip_tombstones BEGIN SELECT RAISE(ABORT, 'failure'); END")
        try { repo.deleteTrip(TripEntity(id = id, startTs = 1000)); org.junit.Assert.fail("delete must fail") } catch (_: android.database.SQLException) { }
        org.junit.Assert.assertEquals(before, db.usageCoverageGapDao().forDrive("drive").single())
        org.junit.Assert.assertEquals(listOf("bound"), db.drivingUsageWindowDao().all().map { it.id })
        assertTrue(db.tripDao().getById(id) != null)
    }

    @Test fun `deleting unbound trip does not claim unrelated overlapping expired gap`() = runBlocking {
        val gap = com.bydmate.app.data.local.entity.UsageCoverageGapEntity(
            id = "unbound", profileId = "p", driveId = "drive", legId = "leg", startTs = 1000, endTs = 2000,
            affectedMetrics = 7, reason = "checkpoint_expired")
        db.usageCoverageGapDao().insert(gap)
        val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, bydId = 42))
        repo.deleteTrip(TripEntity(id = id, startTs = 1000))
        assertNull(db.tripDao().getById(id))
        org.junit.Assert.assertEquals(gap, db.usageCoverageGapDao().forDrive("drive").single())
    }

    @Test fun `expired other leg keeps ambiguous window stored and excludes it while adjacent windows remain visible`() = runBlocking {
        fun checkpoint(leg: String, start: Long, end: Long) = UsageCheckpointEntity(
            driveId = "drive", legId = leg, installationId = "i", generation = 1, startTs = start, endTs = end,
            odometerStartProvenance = "observed", odometerEndProvenance = "observed", status = "CLOSED",
            fuelOwnership = "unknown", electricOwnership = "unknown", engineDistanceProvenance = "missing")
        fun window(id: String, start: Long, end: Long) = DrivingUsageWindowEntity(
            id = id, profileId = "p", driveId = "drive", source = "fuel", startTs = start, endTs = end,
            distanceKm = 1.0, observedMs = 100, lowKm = 1.0, mediumKm = 0.0, highKm = 0.0,
            stationaryMs = 0, movingMs = 100, temperatureMs = 0, energyProvenance = "observed", qualityFlags = 0, policyVersion = 1)
        db.usageCheckpointDao().upsert(checkpoint("deleted", 1000, 2000))
        db.usageCheckpointDao().upsert(checkpoint("other", 1500, 2500))
        val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, usageDriveId = "drive", usageLegId = "deleted"))
        assertTrue(db.drivingUsageWindowDao().insert(window("ambiguous", 1600, 1800)))
        assertTrue(db.drivingUsageWindowDao().insert(window("touching", 2000, 2100)))
        assertTrue(db.drivingUsageWindowDao().insert(window("other", 2100, 2300)))
        com.bydmate.app.data.usage.UsageExpiry(db).expire(2500 + 48 * 60 * 60 * 1000L)
        assertNull(db.usageCheckpointDao().get("drive", "deleted"))
        assertNull(db.usageCheckpointDao().get("drive", "other"))
        repo.deleteTrip(TripEntity(id = id, startTs = 1000))
        org.junit.Assert.assertEquals(setOf("touching", "other"), db.drivingUsageWindowDao().all().map { it.id }.toSet())
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM driving_usage_windows WHERE id = 'ambiguous'").use {
            assertTrue(it.moveToFirst())
            org.junit.Assert.assertEquals(1, it.getInt(0))
        }
        org.junit.Assert.assertEquals("checkpoint_expired", db.usageCoverageGapDao().forDrive("drive").single { it.legId == "other" }.reason)
    }

}
