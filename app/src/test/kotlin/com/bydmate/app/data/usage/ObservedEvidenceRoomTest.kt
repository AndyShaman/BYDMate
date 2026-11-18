package com.bydmate.app.data.usage

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import com.bydmate.app.data.local.entity.toObservedTripEvidence
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ObservedEvidenceRoomTest {
    @Test fun `checkpoint evidence round trips independently of raw counters`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val cp = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 1, endTs = 2, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
                status = "CLOSED", fuelOwnership = "CHECKPOINT", electricOwnership = "CHECKPOINT", engineDistanceProvenance = "INFERRED",
                fuelKnownSubtotal = 0.0, fuelCoveredKm = 0.0, fuelCoveredMs = 1000, fuelDistanceMatchedAmount = 0.0,
                fuelMissingInterval = true, electricKnownSubtotal = 3.0, electricCoveredKm = 4.0, electricCoveredMs = 900,
                electricDistanceMatchedAmount = null, engineDistanceAmount = 2.0, engineDistanceCoveredKm = 4.0,
                engineDistanceCoveredMs = 800, engineDistanceMatchedAmount = 1.0, distanceKnownSubtotal = 4.0,
                observedDurationMs = 1000, distanceMissingInterval = true, durationMissingInterval = true)
            val evidence = cp.toObservedTripEvidence()
            val id = db.tripDao().insert(TripEntity(startTs = 1, endTs = 2, usageDriveId = "d", usageLegId = "l", observedEvidence = evidence))
            val stored = db.tripDao().getById(id)!!
            assertEquals(evidence, stored.observedEvidence)
            assertNull(stored.fuelLiters)
            assertEquals(0.0, stored.observedEvidence!!.fuelKnownSubtotal!!, 0.0)
            assertEquals(0.0, stored.observedEvidence!!.fuelDistanceMatchedAmount!!, 0.0)
            assertNull(stored.observedEvidence!!.electricDistanceMatchedAmount)
            assertEquals("INFERRED", stored.observedEvidence!!.engineDistanceProvenance)
        } finally { db.close() }
    }
    @Test fun `stale repository update preserves observed evidence`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val id = db.tripDao().insert(TripEntity(startTs = 1))
            val stale = db.tripDao().getById(id)!!
            val evidence = com.bydmate.app.data.local.entity.ObservedTripEvidence(fuelKnownSubtotal = 1.0)
            db.tripDao().update(stale.copy(observedEvidence = evidence))
            val repo = com.bydmate.app.data.repository.TripRepository(db.tripDao(), db.tripPointDao(), db.tripTombstoneDao(), db)
            repo.updateTrip(stale.copy(endTs = 2))
            assertEquals(evidence, db.tripDao().getById(id)!!.observedEvidence)
        } finally { db.close() }
    }

}
