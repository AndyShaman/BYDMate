package com.bydmate.app.data.usage

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UsageRoomReconciliationTest {
    @Test fun `direct identity hands off electricity before late fuel without losing checkpoint fuel`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.usageCheckpointDao().upsert(UsageCheckpointEntity(driveId = "drive", legId = "leg", installationId = "install", generation = 1,
                startTs = 1000, endTs = 61000, odometerStartKm = 10.0, odometerEndKm = 20.0,
                odometerStartProvenance = "observed", odometerEndProvenance = "observed", status = "CLOSED", recordingSource = "native",
                fuelKnownSubtotal = 1.5, fuelCoveredKm = 10.0, fuelDistanceMatchedAmount = 1.5,
                fuelOwnership = "CHECKPOINT", electricOwnership = "CHECKPOINT", engineDistanceProvenance = "unknown"))
            val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 61000, source = "live", usageDriveId = "drive", usageLegId = "leg", distanceKm = 10.0,
                odometerStartKm = 10.0, odometerEndKm = 20.0, odometerStartProvenance = "observed", odometerEndProvenance = "observed", kwhConsumed = 2.0,
                electricCoveredKm = 10.0, electricCoveredMs = 60000, electricDistanceMatchedAmount = 2.0))
            val reconciler = UsageRoomReconciler(db)
            val first = reconciler.reconcileTrip(id, "install")!!
            assertEquals(1.5, first.checkpoint.fuelKnownSubtotal!!, 0.0)
            assertEquals(1.5, first.checkpoint.fuelDistanceMatchedAmount!!, 0.0)
            assertEquals("drive", db.tripDao().getById(id)!!.usageDriveId)
            assertEquals("CHECKPOINT", db.usageCheckpointDao().get("drive", "leg")!!.fuelOwnership)
            assertEquals("TRIP", db.usageCheckpointDao().get("drive", "leg")!!.electricOwnership)
            db.tripDao().update(db.tripDao().getById(id)!!.copy(fuelLiters = 1.5, fuelTotalStart = 10.0, fuelTotalEnd = 11.5,
                fuelCoveredKm = 10.0, fuelCoveredMs = 60000, fuelDistanceMatchedAmount = 1.5))
            reconciler.reconcileTrip(id, "install")
            val trip = db.tripDao().getById(id)!!
            val checkpoint = db.usageCheckpointDao().get("drive", "leg")!!
            assertEquals(10.0, trip.distanceKm!!, 0.0)
            assertEquals(2.0, trip.kwhConsumed!!, 0.0)
            assertEquals("TRIP", checkpoint.fuelOwnership)
            assertEquals(id, checkpoint.fuelOwningTripId)
            assertEquals(checkpoint, reconciler.reconcileTrip(id, "install")!!.checkpoint)
            assertEquals(1.5, trip.fuelDistanceMatchedAmount!!, 0.0)
        } finally { db.close() }
    }
    @Test fun `coverage and terminal guards and outer transaction rollback`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val dao = db.usageCheckpointDao()
            val cp = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
                status = "CLOSED", recordingSource = "native", fuelOwnership = "CHECKPOINT",
                electricOwnership = "CHECKPOINT", engineDistanceProvenance = "unknown")
            dao.upsert(cp)
            val id = db.tripDao().insert(TripEntity(startTs = 1, usageDriveId = "d", usageLegId = "l",
                fuelLiters = 1.0, fuelCoveredKm = 10.0, kwhConsumed = 2.0))
            val reconciler = UsageRoomReconciler(db)
            try {
                db.withTransaction {
                    assertEquals("TRIP", reconciler.reconcileTrip(id, "i")!!.checkpoint.fuelOwnership)
                    throw IllegalStateException("rollback")
                }
            } catch (_: IllegalStateException) { }
            assertEquals(cp, dao.get("d", "l"))
            val result = reconciler.reconcileTrip(id, "i")!!
            assertEquals("CHECKPOINT", result.checkpoint.electricOwnership)
            assertNull(result.trip.fuelDistanceMatchedAmount)
            for (status in listOf("SUPPRESSED", "ABANDONED")) {
                dao.upsert(cp.copy(status = status))
                assertNull(reconciler.reconcileTrip(id, "i"))
                assertEquals(status, dao.get("d", "l")!!.status)
            }
            dao.upsert(cp)
            db.tripDao().deleteById(id)
            assertNull(reconciler.reconcileTrip(id, "i"))
            assertEquals(cp, dao.get("d", "l"))
        } finally { db.close() }
    }

}
