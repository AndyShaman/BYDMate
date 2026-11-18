package com.bydmate.app.data.usage

import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import org.junit.Assert.*
import org.junit.Test
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UsageCheckpointWriterTest {
    private fun checkpoint() = UsageCheckpointEntity("drive", "leg", "install", 7, 1000,
        odometerStartProvenance = "MISSING", odometerEndProvenance = "MISSING", status = "active",
        fuelOwnership = "LIVE", electricOwnership = "PENDING", engineDistanceProvenance = "MISSING", fuelOwningTripId = 42)
    private fun frame(time: Long, odo: Double?, fuel: Double?, electric: Double? = 1.0, run: String = "run") =
        UsageObservationFrame(run, time, time + 1000, odo, fuel, electric, 2.0)
    @Test fun frameRevisionSurvivesRecoveryAndIgnoresDuplicates() {
        val writer = UsageCheckpointWriter(checkpoint())
        val first = writer.observe(frame(0, 0.0, 10.0))
        val second = writer.observe(frame(1000, 0.1, 11.0))
        assertEquals(1L, first.checkpoint.frameRevision)
        assertEquals(2L, second.checkpoint.frameRevision)
        assertEquals(second, writer.observe(frame(1000, 0.1, 11.0)))
        val resumed = UsageCheckpointWriter(second.checkpoint).observe(frame(1, 0.2, 20.0, run = "new"))
        assertEquals(3L, resumed.checkpoint.frameRevision)
        assertEquals(2L, resumed.restoredBaseRevision)
        assertEquals(1.0, resumed.snapshot.fuel.amount, 0.0)
        assertTrue(resumed.snapshot.fuel.hasUnknown)
    }

    @Test fun missingMileageKeepsFuelTotalAndOnlyPairsObservedDistance() {
        val writer = UsageCheckpointWriter(checkpoint())
        writer.observe(frame(0, 0.0, 10.0))
        writer.observe(frame(1000, null, 11.0))
        writer.observe(frame(2000, 0.1, 12.0))
        val result = writer.observe(frame(3000, 0.2, 13.0))
        assertEquals(3.0, result.snapshot.fuel.amount, 0.0)
        assertEquals(1.0, result.snapshot.fuel.distanceMatchedAmount!!, 0.0)
        assertEquals(1000.0, result.snapshot.fuel.per100Km()!!, 1e-9)
        assertEquals(42L, result.checkpoint.fuelOwningTripId)
        assertEquals("PENDING", result.checkpoint.electricOwnership)
        assertTrue(result.snapshot.distanceHasUnknown)
    }
    @Test fun duplicateAndRestartNeverBridgeCounterEdges() {
        val writer = UsageCheckpointWriter(checkpoint())
        writer.observe(frame(0, 0.0, 10.0))
        val first = writer.observe(frame(1000, 0.1, 11.0))
        assertEquals(first, writer.observe(frame(1000, 0.1, 11.0)))
        val restarted = UsageCheckpointWriter(first.checkpoint)
        val resumed = restarted.observe(frame(2000, 0.2, 20.0, run = "new"))
        assertEquals(1.0, resumed.snapshot.fuel.amount, 0.0)
        assertTrue(resumed.snapshot.fuel.hasUnknown)
    }
    @Test fun missingElectricDoesNotEraseFuelAndClockGapsDoNotBridge() {
        val writer = UsageCheckpointWriter(checkpoint())
        writer.observe(frame(0, 0.0, 10.0))
        val partial = writer.observe(frame(1000, 0.1, 11.0, electric = null))
        assertEquals(1.0, partial.snapshot.fuel.amount, 0.0)
        assertFalse(partial.snapshot.electricity.amountKnown)
        val gap = writer.observe(frame(17001, 0.2, 20.0, electric = 2.0))
        assertEquals(1.0, gap.snapshot.fuel.amount, 0.0)
        assertTrue(gap.snapshot.durationHasUnknown)
        val wallJump = writer.observe(UsageObservationFrame("run", 18001, 100000, 0.3, 21.0, 2.0, 2.0))
        assertEquals(1.0, wallJump.snapshot.fuel.amount, 0.0)
    }
    @Test fun invalidAndGlitchCountersDoNotContribute() {
        val writer = UsageCheckpointWriter(checkpoint())
        writer.observe(frame(0, 0.0, 10.0))
        writer.observe(frame(1000, 0.1, Double.NaN))
        writer.observe(frame(2000, 0.2, 12.0))
        val bad = writer.observe(frame(3000, 0.3, 100.0))
        assertFalse(bad.snapshot.fuel.amountKnown)
        assertTrue(bad.snapshot.fuel.hasUnknown)
    }

    @Test fun staleBranchesCannotOverwriteCurrentFacts() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val dao = db.usageCheckpointDao()
            val writer = UsageCheckpointWriter(checkpoint())
            dao.insertOpen(checkpoint())
            val first = writer.observe(frame(0, 0.0, 10.0)).checkpoint
            val second = writer.observe(frame(1000, 0.1, 11.0)).checkpoint
            dao.updateObservation(second)
            assertFalse(dao.updateObservation(first))
            assertEquals(second, dao.get("drive", "leg"))
            assertFalse(dao.updateObservation(second.copy(fuelKnownSubtotal = 99.0)))
            assertEquals(second, dao.get("drive", "leg"))
            dao.updateObservation(second.copy(generation = 6, frameRevision = 3, fuelKnownSubtotal = 99.0))
            assertEquals(second, dao.get("drive", "leg"))
            dao.updateObservation(second.copy(frameWriterId = "rival", frameBaseRevision = 0, frameRevision = 3, fuelKnownSubtotal = 99.0))
            assertEquals(second, dao.get("drive", "leg"))
        } finally { db.close() }
    }

    @Test fun checkpointRoundTripsThroughRoom() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val writer = UsageCheckpointWriter(checkpoint())
            writer.observe(frame(0, 0.0, 10.0))
            val cp = writer.observe(frame(1000, 0.1, 11.0)).checkpoint
            db.usageCheckpointDao().upsert(cp)
            assertEquals(cp, db.usageCheckpointDao().get("drive", "leg"))
        } finally { db.close() }
    }

    @Test fun coarseEngineCounterAndNewRunRemainIndependent() {
        val writer = UsageCheckpointWriter(checkpoint())
        writer.observe(UsageObservationFrame("run", 0, 1000, 0.0, 10.0, 1.0, 100.0))
        val next = writer.observe(UsageObservationFrame("run", 1000, 2000, 0.1, 10.0, 1.0, 101.0))
        assertEquals(1.0, next.snapshot.engineDistance.amount, 0.0)
        assertEquals("drive", next.snapshot.driveId)
        assertEquals("leg", next.snapshot.legId)
        assertEquals(7L, next.snapshot.generation)
        val changed = writer.observe(UsageObservationFrame("next", 2000, 3000, 0.2, 20.0, 2.0, 110.0))
        assertEquals(0.0, changed.snapshot.fuel.amount, 0.0)
        assertEquals(1.0, changed.snapshot.engineDistance.amount, 0.0)
        assertTrue(changed.snapshot.fuel.hasUnknown)
    }

    @Test fun outOfOrderSamplesCannotCountTheSameIntervalTwice() {
        val writer = UsageCheckpointWriter(checkpoint())
        writer.observe(frame(0, 0.0, 10.0))
        val first = writer.observe(frame(2000, 0.1, 11.0))
        assertEquals(first, writer.observe(frame(1000, 0.05, 10.5)))
        val next = writer.observe(frame(3000, 0.2, 12.0))
        assertEquals(2.0, next.snapshot.fuel.amount, 0.0)
    }

    @Test fun backwardsWallClockCannotBridgeCounters() {
        val writer = UsageCheckpointWriter(checkpoint())
        writer.observe(UsageObservationFrame("run", 0, 1000, 0.0, 10.0, 1.0, 2.0))
        val result = writer.observe(UsageObservationFrame("run", 1000, 999, 0.1, 11.0, 1.0, 2.0))
        assertFalse(result.snapshot.fuel.amountKnown)
        assertTrue(result.snapshot.durationHasUnknown)
    }

}
