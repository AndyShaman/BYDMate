package com.bydmate.app.data.usage

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UsageGapResolutionTest {
    @Test fun `native writer withholds for unconfirmed or foreign profile`() = runBlocking {
        for (variant in listOf("missing", "unconfirmed", "foreign")) {
            val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
            try {
                val profile = "00000000-0000-0000-0000-000000000001"
                if (variant != "missing") com.bydmate.app.data.repository.UsageProfileRepository(db).save(
                    com.bydmate.app.data.repository.UsageProfile(profile, if (variant == "foreign") "other" else "i", 1,
                        variant != "unconfirmed", null, null, null, null, null, null, com.bydmate.app.data.repository.UsageConditions.AUTO))
                db.usageCoverageGapDao().insert(UsageCoverageGapEntity("g", profile, "d", 1000, 2000, 7, "checkpoint_expired", legId = "l", recordingSource = "native", installationId = "i"))
                UsageTripWriter(db) { "i" }.insert(TripEntity(startTs = 1000, endTs = 2000, source = "native_polling",
                    usageDriveId = "d", usageLegId = "l", fuelLiters = 1.0, fuelTotalStart = 10.0, fuelTotalEnd = 11.0))
                assertEquals(variant, 7L, db.usageCoverageGapDao().forDrive("d").single().affectedMetrics)
            } finally { db.close() }
        }
    }
    @Test fun `native writer resolves expired gap in its transaction`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val profileId = "00000000-0000-0000-0000-000000000001"
            com.bydmate.app.data.repository.UsageProfileRepository(db).save(
                com.bydmate.app.data.repository.UsageProfile(profileId, "i", 1, true, null, null, null, null, null, null,
                    com.bydmate.app.data.repository.UsageConditions.AUTO))
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity("g", profileId, "d", 1000, 2000, 7, "checkpoint_expired", legId = "l", recordingSource = "native", installationId = "i"))
            val row = TripEntity(startTs = 1000, endTs = 2000, source = "native_polling", usageDriveId = "d", usageLegId = "l",
                fuelLiters = 1.0, fuelTotalStart = 10.0, fuelTotalEnd = 11.0, hevKm = 2.0, mileageHevStart = 4.0, mileageHevEnd = 6.0)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_writer_gap BEFORE UPDATE ON usage_coverage_gaps BEGIN SELECT RAISE(ABORT, 'test'); END")
            try { UsageTripWriter(db) { "i" }.insert(row); fail("expected failure") } catch (_: android.database.SQLException) { }
            assertTrue(db.tripDao().getAllSnapshot().isEmpty())
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_writer_gap")
            UsageTripWriter(db) { "i" }.insert(row)
            assertEquals(2L, db.usageCoverageGapDao().forDrive("d").single().affectedMetrics)
        } finally { db.close() }
    }
    @Test fun `late native counter resolves fuel only and preserves guard`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val cp = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1000, endTs = 2000, odometerStartProvenance = "missing", odometerEndProvenance = "missing", status = "CLOSED", recordingSource = "native",
                fuelOwnership = "UNKNOWN", electricOwnership = "UNKNOWN", engineDistanceProvenance = "unknown")
            db.usageCheckpointDao().upsert(cp)
            UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
            val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, source = "native_polling",
                usageDriveId = "d", usageLegId = "l", fuelLiters = 0.0, fuelTotalStart = 10.0, fuelTotalEnd = 10.0))
            UsageGapResolver(db).resolve(id, "i", null)
            assertEquals(6L, db.usageCoverageGapDao().forDrive("d").single().affectedMetrics)
            db.usageCheckpointDao().insertOpen(cp.copy(status = "ACTIVE", endTs = null))
            assertNull(db.usageCheckpointDao().get("d", "l"))
        } finally { db.close() }
    }
    @Test fun `imported matching requires observed unique edges and confirmed profile`() = runBlocking {
        for (variant in listOf("valid", "inferred", "missing", "foreign", "ambiguous")) {
            val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
            try {
                val gap = UsageCoverageGapEntity("gap", "p", "d", 1000, 2000, 7, "checkpoint_expired", legId = "l",
                    recordingSource = "passive", installationId = "i", odometerStartKm = 10.0, odometerEndKm = 12.0,
                    odometerStartProvenance = "observed", odometerEndProvenance = "observed")
                db.usageCoverageGapDao().insert(gap)
                val row = TripEntity(startTs = 1000, endTs = 2000, source = "energydata", odometerStartKm = 10.0,
                    odometerEndKm = if (variant == "missing") null else 12.0,
                    odometerStartProvenance = if (variant == "inferred") "inferred" else "observed", odometerEndProvenance = "observed",
                    fuelLiters = 1.0, fuelTotalStart = 10.0, fuelTotalEnd = 11.0)
                val id = db.tripDao().insert(row)
                if (variant == "ambiguous") db.tripDao().insert(row)
                UsageGapResolver(db).resolve(id, "i", if (variant == "foreign") "foreign" else "p")
                assertEquals(variant, if (variant == "valid") 6L else 7L, db.usageCoverageGapDao().forDrive("d").single().affectedMetrics)
            } finally { db.close() }
        }
    }

    @Test fun `invalid counter and raw coverage do not clear gaps`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity("g", null, "d", 1000, 2000, 7, "checkpoint_expired", legId = "l", recordingSource = "native", installationId = "i"))
            val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, source = "native_polling", usageDriveId = "d", usageLegId = "l",
                fuelLiters = 1.0, fuelTotalStart = 10.0, fuelTotalEnd = 9.0, fuelCoveredMs = 1000, kwhConsumed = 1.0, electricCoveredMs = 1000))
            UsageGapResolver(db).resolve(id, "i", null)
            assertEquals(7L, db.usageCoverageGapDao().forDrive("d").single().affectedMetrics)
        } finally { db.close() }
    }

    @Test fun `update failure rolls back and fully resolved guard blocks reopening`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity("g", null, "d", 1000, 2000, 1, "checkpoint_expired", legId = "l", recordingSource = "native", installationId = "i"))
            val cp = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1000, status = "ACTIVE", recordingSource = "native", odometerStartProvenance = "missing", odometerEndProvenance = "missing",
                fuelOwnership = "UNKNOWN", electricOwnership = "UNKNOWN", engineDistanceProvenance = "unknown")
            val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, source = "native_polling", usageDriveId = "d", usageLegId = "l",
                fuelLiters = 0.0, fuelTotalStart = 10.0, fuelTotalEnd = 10.0))
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_gap_update BEFORE UPDATE ON usage_coverage_gaps BEGIN SELECT RAISE(ABORT, 'test'); END")
            try { UsageGapResolver(db).resolve(id, "i", null); fail("expected failure") } catch (_: android.database.SQLException) { }
            assertEquals(1L, db.usageCoverageGapDao().forDrive("d").single().affectedMetrics)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_gap_update")
            UsageGapResolver(db).resolve(id, "i", null)
            assertEquals(0L, db.usageCoverageGapDao().forDrive("d").single().affectedMetrics)
            db.usageCheckpointDao().insertOpen(cp)
            assertNull(db.usageCheckpointDao().get("d", "l"))
        } finally { db.close() }
    }
    @Test fun `native without ids requires original installation and native source`() = runBlocking {
        for (variant in listOf("valid", "foreign", "unknown", "passive")) {
            val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
            try {
                db.usageCoverageGapDao().insert(UsageCoverageGapEntity("g", null, "d", 1000, 2000, 7, "checkpoint_expired", legId = "l",
                    recordingSource = if (variant == "passive") "passive" else "native", installationId = if (variant == "unknown") null else "i"))
                val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, source = "native_polling",
                    fuelLiters = 0.0, fuelTotalStart = 4.0, fuelTotalEnd = 4.0))
                UsageGapResolver(db).resolve(id, if (variant == "foreign") "other" else "i", null)
                assertEquals(variant, if (variant == "valid") 6L else 7L, db.usageCoverageGapDao().forDrive("d").single().affectedMetrics)
            } finally { db.close() }
        }
    }
}
