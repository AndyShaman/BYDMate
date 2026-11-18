package com.bydmate.app.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.*
import com.bydmate.app.data.usage.UsageMetric
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HybridUsageRepositoryTest {
    @Test fun `trip owned finalized fuel wins over checkpoint and observed candidates`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, usageDriveId = "d", usageLegId = "l",
                fuelLiters = 3.0, observedEvidence = ObservedTripEvidence(fuelKnownSubtotal = 2.0)))
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelOwnership = "TRIP", fuelOwningTripId = id, fuelKnownSubtotal = 1.0))
            assertEquals(3.0, HybridUsageRepository(db).recordedOverall().metrics.getValue(UsageMetric.FUEL).amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `checkpoint known zero wins over observed fuel`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, usageDriveId = "d", usageLegId = "l",
                observedEvidence = ObservedTripEvidence(fuelKnownSubtotal = 2.0)))
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelKnownSubtotal = 0.0))
            val fuel = HybridUsageRepository(db).recordedOverall().metrics.getValue(UsageMetric.FUEL)
            assertTrue(fuel.amountKnown)
            assertEquals(0.0, fuel.amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `observed fuel survives checkpoint electricity without double counting`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, usageDriveId = "d", usageLegId = "l",
                observedEvidence = ObservedTripEvidence(fuelKnownSubtotal = 1.5, fuelCoveredKm = 5.0,
                    fuelCoveredMs = 500, fuelDistanceMatchedAmount = 1.0, fuelMissingInterval = true)))
            db.usageCheckpointDao().upsert(checkpoint().copy(electricKnownSubtotal = 2.0))
            val result = HybridUsageRepository(db).recordedOverall()
            val fuel = result.metrics.getValue(UsageMetric.FUEL)
            assertTrue(fuel.amountKnown)
            assertEquals(1.5, fuel.amount, 0.0)
            assertEquals(20.0, fuel.per100Km()!!, 0.0)
            assertTrue(fuel.hasUnknown)
            assertEquals(2.0, result.metrics.getValue(UsageMetric.ELECTRICITY).amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `recorded history returns measured zero fuel`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, fuelLiters = 0.0))
            val fuel = HybridUsageRepository(db).recordedOverall().metrics.getValue(UsageMetric.FUEL)
            assertTrue(fuel.amountKnown)
            assertEquals(0.0, fuel.amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `pending checkpoint fuel survives finalized car distance and electricity`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, source = "energydata", distanceKm = 10.0, kwhConsumed = 2.0, usageDriveId = "d", usageLegId = "l"))
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelKnownSubtotal = 1.0, fuelCoveredKm = 10.0, fuelCoveredMs = 1000, fuelDistanceMatchedAmount = 1.0))
            val result = HybridUsageRepository(db).recordedOverall()
            assertEquals(1.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            assertEquals(10.0, result.metrics.getValue(UsageMetric.DISTANCE).amount, 0.0)
            assertEquals(2.0, result.metrics.getValue(UsageMetric.ELECTRICITY).amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `stored matched numerator controls rate and raw and observed are alternatives`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, fuelLiters = 4.0, fuelCoveredKm = 10.0,
                fuelDistanceMatchedAmount = 1.0, observedEvidence = ObservedTripEvidence(fuelKnownSubtotal = 3.0)))
            val fuel = HybridUsageRepository(db).recordedOverall().metrics.getValue(UsageMetric.FUEL)
            assertEquals(4.0, fuel.amount, 0.0)
            assertEquals(10.0, fuel.per100Km()!!, 0.0)
        } finally { db.close() }
    }
    @Test fun `crossing row is partial and touching row is excluded`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, fuelLiters = 1.0))
            db.tripDao().insert(TripEntity(startTs = 2000, endTs = 3000, fuelLiters = 2.0))
            val fuel = HybridUsageRepository(db).recorded(1500, 2000).metrics.getValue(UsageMetric.FUEL)
            assertFalse(fuel.amountKnown)
            assertTrue(fuel.hasUnknown)
        } finally { db.close() }
    }
    @Test fun `expired evidence remains and gap affects only its metric`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, observedEvidence = ObservedTripEvidence(
                fuelKnownSubtotal = 0.0, fuelCoveredMs = 1000, fuelMissingInterval = false,
                engineDistanceAmount = 2.0, engineDistanceProvenance = "CONTINUOUS")))
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity("g", null, "d", 1000, 2000, 2, "checkpoint_expired"))
            val result = HybridUsageRepository(db).recordedOverall()
            assertTrue(result.metrics.getValue(UsageMetric.FUEL).amountKnown)
            assertEquals(0.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            assertEquals(2.0, result.metrics.getValue(UsageMetric.ENGINE_DISTANCE).amount, 0.0)
            assertTrue(result.metrics.getValue(UsageMetric.ELECTRICITY).hasUnknown)
        } finally { db.close() }
    }
    @Test fun `deleted guard and terminal checkpoints cannot resurrect fuel`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelKnownSubtotal = 1.0))
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity("g", null, "d", 1000, 2000, 0, "trip_deleted", legId = "l"))
            val result = HybridUsageRepository(db).recordedOverall()
            assertFalse(result.metrics.containsKey(UsageMetric.FUEL))
        } finally { db.close() }
    }
    @Test fun `missing owning trip remains unknown`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelOwnership = "TRIP", fuelOwningTripId = 99))
            val fuel = HybridUsageRepository(db).recordedOverall().metrics.getValue(UsageMetric.FUEL)
            assertFalse(fuel.amountKnown)
            assertTrue(fuel.hasUnknown)
        } finally { db.close() }
    }
    @Test fun `idle fuel keeps matched zero distance while missing electricity stays unknown`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelKnownSubtotal = 0.4, fuelCoveredKm = 0.0,
                fuelCoveredMs = 1000, fuelDistanceMatchedAmount = 0.4))
            val result = HybridUsageRepository(db).recordedOverall()
            val fuel = result.metrics.getValue(UsageMetric.FUEL)
            assertEquals(0.4, fuel.amount, 0.0)
            assertNull(fuel.per100Km())
            assertFalse(result.metrics.getValue(UsageMetric.ELECTRICITY).amountKnown)
        } finally { db.close() }
    }
    @Test fun `suppressed checkpoints do not contribute`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.usageCheckpointDao().upsert(checkpoint().copy(status = "SUPPRESSED", fuelKnownSubtotal = 1.0))
            assertFalse(HybridUsageRepository(db).recordedOverall().metrics.containsKey(UsageMetric.FUEL))
        } finally { db.close() }
    }
    @Test fun `engine distance is independent of fuel ownership`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, fuelLiters = 1.0,
                usageDriveId = "d", usageLegId = "l"))
            db.usageCheckpointDao().upsert(checkpoint().copy(engineDistanceAmount = 3.0,
                engineDistanceProvenance = "CONTINUOUS"))
            val result = HybridUsageRepository(db).recordedOverall()
            assertEquals(1.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            assertEquals(3.0, result.metrics.getValue(UsageMetric.ENGINE_DISTANCE).amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `final native metrics and checkpoint are counted once`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, source = "native_polling", distanceKm = 10.0,
                kwhConsumed = 2.0, usageDriveId = "d", usageLegId = "l"))
            db.usageCheckpointDao().upsert(checkpoint().copy(distanceKnownSubtotal = 10.0,
                electricKnownSubtotal = 2.0, fuelKnownSubtotal = 1.0))
            val result = HybridUsageRepository(db).recordedOverall()
            assertEquals(10.0, result.metrics.getValue(UsageMetric.DISTANCE).amount, 0.0)
            assertEquals(2.0, result.metrics.getValue(UsageMetric.ELECTRICITY).amount, 0.0)
            assertEquals(1.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
        } finally { db.close() }
    }
    private fun checkpoint() = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
        startTs = 1000, endTs = 2000, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
        status = "CLOSED", recordingSource = "native", fuelOwnership = "CHECKPOINT", electricOwnership = "CHECKPOINT", engineDistanceProvenance = "unknown")
}
