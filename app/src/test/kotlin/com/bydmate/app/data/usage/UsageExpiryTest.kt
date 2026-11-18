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

    @Test fun `bound partial evidence transfers atomically before expiry`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val cp = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1000, endTs = 2000, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
                status = "CLOSED", recordingSource = "native", fuelOwnership = "CHECKPOINT", electricOwnership = "UNKNOWN",
                fuelKnownSubtotal = 0.0, fuelCoveredMs = 1000, fuelMissingInterval = true, engineDistanceProvenance = "unknown")
            db.usageCheckpointDao().upsert(cp)
            val id = db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 1000, endTs = 2000,
                source = "native_polling", usageDriveId = "d", usageLegId = "l"))
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_checkpoint_delete BEFORE DELETE ON usage_checkpoints BEGIN SELECT RAISE(ABORT, 'test'); END")
            try { UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L); fail("expected failure") } catch (_: android.database.SQLException) { }
            assertNull(db.tripDao().getById(id)!!.observedEvidence)
            assertEquals(cp, db.usageCheckpointDao().get("d", "l"))
            assertTrue(db.usageCoverageGapDao().forDrive("d").isEmpty())
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_checkpoint_delete")
            UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
            val trip = db.tripDao().getById(id)!!
            assertEquals(0.0, trip.observedEvidence!!.fuelKnownSubtotal!!, 0.0)
            assertNull(trip.fuelLiters)
            assertNull(db.usageCheckpointDao().get("d", "l"))
            assertEquals(1, db.usageCoverageGapDao().forDrive("d").size)
        } finally { db.close() }
    }

    @Test fun `bound imported evidence leaves full counter attachment available`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val cp = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1000, endTs = 2000, odometerStartProvenance = "observed", odometerEndProvenance = "observed",
                status = "CLOSED", recordingSource = "passive", fuelOwnership = "CHECKPOINT", electricOwnership = "UNKNOWN",
                fuelKnownSubtotal = 0.2, fuelCoveredMs = 500, fuelMissingInterval = true, engineDistanceProvenance = "unknown")
            db.usageCheckpointDao().upsert(cp)
            val id = db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 1000, endTs = 2000,
                source = "energydata", usageDriveId = "d", usageLegId = "l"))
            UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
            val before = db.tripDao().getById(id)!!
            assertEquals(0.2, before.observedEvidence!!.fuelKnownSubtotal!!, 0.0)
            assertNull(before.fuelLiters)
            assertEquals(1, db.tripDao().attachCountersIfUnchanged(id, 1000, 2000, null, 2.0, null, 10.0, 12.0, null, null))
            val after = db.tripDao().getById(id)!!
            assertEquals(2.0, after.fuelLiters!!, 0.0)
            assertEquals(before.observedEvidence, after.observedEvidence)
        } finally { db.close() }
    }

    @Test fun `complete owned metrics do not create missing metric gaps`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val id = db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 1000, endTs = 2000,
                source = "native_polling", usageDriveId = "d", usageLegId = "l", fuelLiters = 0.0, fuelCoveredMs = 1000,
                kwhConsumed = 1.0, electricCoveredMs = 1000, hevKm = 0.0))
            val unrelated = db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 3000, endTs = 4000))
            val other = db.tripDao().getById(unrelated)
            db.usageCheckpointDao().upsert(UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1000, endTs = 2000, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
                status = "CLOSED", recordingSource = "native", fuelOwnership = "TRIP", fuelOwningTripId = id,
                electricOwnership = "TRIP", electricOwningTripId = id, engineDistanceProvenance = "unknown"))
            UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
            assertNull(db.usageCheckpointDao().get("d", "l"))
            assertEquals(0L, db.usageCoverageGapDao().forDrive("d").single().affectedMetrics)
            assertEquals(other, db.tripDao().getById(unrelated))
        } finally { db.close() }
    }

    @Test fun `unproven inferred overlap expires without changing any trip`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val cp = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1000, endTs = 2000, odometerStartKm = 10.0, odometerEndKm = 12.0,
                odometerStartProvenance = "observed", odometerEndProvenance = "observed", status = "CLOSED",
                recordingSource = "passive", fuelOwnership = "CHECKPOINT", electricOwnership = "UNKNOWN",
                fuelKnownSubtotal = 1.0, engineDistanceProvenance = "unknown")
            db.usageCheckpointDao().upsert(cp)
            db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 1000, endTs = 2000,
                source = "energydata", odometerStartKm = 10.0, odometerEndKm = 12.0,
                odometerStartProvenance = "inferred", odometerEndProvenance = "inferred"))
            db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 5000, endTs = 6000))
            val before = db.tripDao().getAllSnapshot()
            UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
            assertNull(db.usageCheckpointDao().get("d", "l"))
            assertEquals(before, db.tripDao().getAllSnapshot())
            val gap = db.usageCoverageGapDao().forDrive("d").single()
            assertEquals(7L, gap.affectedMetrics)
            assertEquals(10.0, gap.odometerStartKm!!, 0.0)
            assertNull(gap.relatedTripId)
        } finally { db.close() }
    }

    @Test fun `prior native and observed imported candidates bind at expiry preserving prior metric bundle`() = runBlocking {
        for (source in listOf("native_polling", "energydata")) {
            val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
            try {
                val old = com.bydmate.app.data.local.entity.ObservedTripEvidence(fuelKnownSubtotal = 0.4,
                    fuelCoveredKm = 3.0, fuelCoveredMs = 500, fuelMissingInterval = true, fuelDistanceMatchedAmount = 0.3)
                val id = db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 1000, endTs = 2000,
                    source = source, odometerStartKm = 10.0, odometerEndKm = 12.0,
                    odometerStartProvenance = "observed", odometerEndProvenance = "observed", observedEvidence = old))
                db.usageCheckpointDao().upsert(UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                    startTs = 1000, endTs = 2000, odometerStartKm = 10.0, odometerEndKm = 12.0,
                    odometerStartProvenance = "observed", odometerEndProvenance = "observed", status = "CLOSED",
                    recordingSource = if (source == "energydata") "passive" else "native", fuelOwnership = "UNKNOWN", electricOwnership = "CHECKPOINT",
                    electricKnownSubtotal = 1.2, electricCoveredMs = 800, electricMissingInterval = true, engineDistanceProvenance = "unknown"))
                UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
                val trip = db.tripDao().getById(id)!!
                assertEquals("d", trip.usageDriveId)
                assertEquals("l", trip.usageLegId)
                val evidence = trip.observedEvidence!!
                assertEquals(old.fuelKnownSubtotal, evidence.fuelKnownSubtotal)
                assertEquals(old.fuelCoveredKm, evidence.fuelCoveredKm)
                assertEquals(old.fuelCoveredMs, evidence.fuelCoveredMs)
                assertEquals(old.fuelMissingInterval, evidence.fuelMissingInterval)
                assertEquals(old.fuelDistanceMatchedAmount, evidence.fuelDistanceMatchedAmount)
                assertEquals(1.2, evidence.electricKnownSubtotal!!, 0.0)
                assertEquals(800L, evidence.electricCoveredMs)
                assertNull(trip.fuelLiters)
                assertNull(db.usageCheckpointDao().get("d", "l"))
                assertEquals(id, db.usageCoverageGapDao().forDrive("d").single().relatedTripId)
            } finally { db.close() }
        }
    }

    @Test fun `unfinished bound row stays unchanged when closed checkpoint expires`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val old = com.bydmate.app.data.local.entity.ObservedTripEvidence(fuelKnownSubtotal = 0.4, fuelCoveredMs = 500)
            val id = db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 1000, endTs = null,
                source = "native_polling", usageDriveId = "d", usageLegId = "l", observedEvidence = old))
            val before = db.tripDao().getById(id)
            db.usageCheckpointDao().upsert(UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1000, endTs = 2000, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
                status = "CLOSED", recordingSource = "native", fuelOwnership = "CHECKPOINT", electricOwnership = "UNKNOWN",
                fuelKnownSubtotal = 1.0, engineDistanceProvenance = "unknown"))
            UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
            assertEquals(before, db.tripDao().getById(id))
            assertNull(db.usageCheckpointDao().get("d", "l"))
            val gap = db.usageCoverageGapDao().forDrive("d").single()
            assertEquals(7L, gap.affectedMetrics)
            assertNull(gap.relatedTripId)
            db.usageCheckpointDao().insertOpen(UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 2,
                startTs = 1000, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
                status = "ACTIVE", recordingSource = "native", fuelOwnership = "UNKNOWN", electricOwnership = "UNKNOWN", engineDistanceProvenance = "unknown"))
            assertNull(db.usageCheckpointDao().get("d", "l"))
        } finally { db.close() }
    }

    @Test fun `conflicting owner cannot claim candidate during expiry`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val id = db.tripDao().insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 1000, endTs = 2000, source = "native_polling"))
            val before = db.tripDao().getById(id)
            db.usageCheckpointDao().upsert(UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1000, endTs = 2000, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
                status = "CLOSED", recordingSource = "native", fuelOwnership = "TRIP", fuelOwningTripId = id + 99,
                electricOwnership = "UNKNOWN", engineDistanceProvenance = "unknown"))
            UsageExpiry(db).expire(2000 + 48 * 60 * 60 * 1000L)
            assertEquals(before, db.tripDao().getById(id))
            assertNull(db.usageCheckpointDao().get("d", "l"))
            assertNull(db.usageCoverageGapDao().forDrive("d").single().relatedTripId)
        } finally { db.close() }
    }

}
