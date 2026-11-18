package com.bydmate.app.data.usage

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UsageExpiryTest {
    @Test fun `closed unmatched checkpoint expires exactly 48 hours after its recorded end`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val cp = UsageCheckpointEntity(driveId = "drive", legId = "leg", installationId = "install", generation = 1,
                startTs = 1000, endTs = 2000, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
                status = "CLOSED", recordingSource = "native", fuelOwnership = "CHECKPOINT", electricOwnership = "CHECKPOINT",
                engineDistanceProvenance = "unknown")
            db.usageCheckpointDao().upsert(cp)
            val expiry = UsageExpiry(db)
            expiry.expire(2000 + 48 * 60 * 60 * 1000L - 1)
            assertNotNull(db.usageCheckpointDao().get("drive", "leg"))
            expiry.expire(2000 + 48 * 60 * 60 * 1000L)
            assertNull(db.usageCheckpointDao().get("drive", "leg"))
            val gap = db.usageCoverageGapDao().forDrive("drive").single()
            assertEquals(1000L, gap.startTs)
            assertEquals(2000L, gap.endTs)
            assertNull(gap.profileId)
            db.usageCheckpointDao().insertOpen(cp.copy(status = "ACTIVE", endTs = null))
            assertNull(db.usageCheckpointDao().get("drive", "leg"))
            assertTrue(db.tripDao().getAllSnapshot().isEmpty())
        } finally { db.close() }
    }
    @Test fun `gap insertion and checkpoint removal roll back together`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val cp = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                profileId = "original", startTs = 1000, endTs = 2000, odometerStartKm = 10.0, odometerEndKm = 12.0, odometerStartProvenance = "observed", odometerEndProvenance = "observed", fuelKnownSubtotal = 1.0,
                status = "CLOSED", recordingSource = "native", fuelOwnership = "UNKNOWN", electricOwnership = "UNKNOWN", engineDistanceProvenance = "unknown")
            db.usageCheckpointDao().upsert(cp)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_checkpoint_delete BEFORE DELETE ON usage_checkpoints BEGIN SELECT RAISE(ABORT, 'test'); END")
            try { UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L); fail("expected failure") } catch (_: android.database.SQLException) { }
            assertEquals(cp, db.usageCheckpointDao().get("d", "l"))
            assertTrue(db.usageCoverageGapDao().forDrive("d").isEmpty())
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_checkpoint_delete")
            UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
            val gap = db.usageCoverageGapDao().forDrive("d").single()
            assertEquals("original", gap.profileId)
            assertEquals(10.0, gap.odometerStartKm!!, 0.0)
            assertEquals(12.0, gap.odometerEndKm!!, 0.0)
            assertEquals("observed", gap.odometerStartProvenance)
            assertEquals("observed", gap.odometerEndProvenance)
        } finally { db.close() }
    }
    @Test fun `measured unmatched checkpoint expires with an unknown gap and no fabricated trip`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val cp = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1000, endTs = 2000, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
                status = "CLOSED", recordingSource = "native", fuelOwnership = "CHECKPOINT", electricOwnership = "UNKNOWN",
                fuelKnownSubtotal = 0.0, fuelCoveredMs = 1000, engineDistanceProvenance = "unknown")
            db.usageCheckpointDao().upsert(cp)
            UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
            assertNull(db.usageCheckpointDao().get("d", "l"))
            assertEquals(7L, db.usageCoverageGapDao().forDrive("d").single().affectedMetrics)
            assertTrue(db.tripDao().getAllSnapshot().isEmpty())
        } finally { db.close() }
    }

    @Test fun `ambiguous overlapping trips remain untouched while checkpoint expires`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val cp = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1000, endTs = 2000, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
                status = "CLOSED", recordingSource = "native", fuelOwnership = "CHECKPOINT", electricOwnership = "UNKNOWN",
                fuelKnownSubtotal = 1.0, engineDistanceProvenance = "unknown")
            db.usageCheckpointDao().upsert(cp)
            db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 1000, endTs = 2100, source = "native_polling"))
            db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 1000, endTs = 2100, source = "native_polling"))
            val trips = db.tripDao().getAllSnapshot()
            UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
            assertNull(db.usageCheckpointDao().get("d", "l"))
            assertEquals(trips, db.tripDao().getAllSnapshot())
            assertEquals(7L, db.usageCoverageGapDao().forDrive("d").single().affectedMetrics)
        } finally { db.close() }
    }

}
