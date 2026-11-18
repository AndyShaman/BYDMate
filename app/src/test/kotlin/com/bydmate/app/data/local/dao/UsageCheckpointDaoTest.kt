package com.bydmate.app.data.local.dao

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
class UsageCheckpointDaoTest {
    @Test fun `observation merges current ownership and never resurrects terminal or deleted rows`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val dao = db.usageCheckpointDao()
            val original = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
                startTs = 10, odometerStartProvenance = "MISSING", odometerEndProvenance = "MISSING", status = "ACTIVE",
                fuelOwnership = "CHECKPOINT", electricOwnership = "CHECKPOINT", engineDistanceProvenance = "MISSING")
            dao.upsert(original.copy(fuelOwnership = "TRIP", fuelOwningTripId = 7, electricOwnership = "TRIP", electricOwningTripId = 8))
            dao.updateObservation(original.copy(fuelKnownSubtotal = 2.0))
            val merged = dao.get("d", "l")!!
            assertEquals(2.0, merged.fuelKnownSubtotal!!, 0.0)
            assertEquals("TRIP", merged.fuelOwnership)
            assertEquals(7L, merged.fuelOwningTripId)
            assertEquals(8L, merged.electricOwningTripId)
            for (status in listOf("SUPPRESSED", "ABANDONED", "CLOSED")) {
                dao.upsert(merged.copy(status = status))
                dao.updateObservation(original.copy(fuelKnownSubtotal = 3.0))
                assertEquals(status, dao.get("d", "l")!!.status)
                assertEquals(2.0, dao.get("d", "l")!!.fuelKnownSubtotal!!, 0.0)
            }
            dao.upsert(merged.copy(status = "ACTIVE"))
            dao.closeObservation(original.copy(status = "CLOSED", endTs = 50, fuelKnownSubtotal = 4.0))
            val closed = dao.get("d", "l")!!
            assertEquals("CLOSED", closed.status)
            assertEquals(50L, closed.endTs)
            assertEquals(4.0, closed.fuelKnownSubtotal!!, 0.0)
            assertEquals(7L, closed.fuelOwningTripId)
            dao.updateObservation(original.copy(fuelKnownSubtotal = 5.0))
            assertEquals(closed, dao.get("d", "l"))
            dao.delete("d", "l")
            dao.updateObservation(original)
            assertNull(dao.get("d", "l"))
        } finally { db.close() }
    }
    @Test fun `recovery returns at most two exact open matches for this installation`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val dao = db.usageCheckpointDao()
            fun checkpoint(id: String, installation: String = "i", start: Long = 10, end: Long? = null) = UsageCheckpointEntity(driveId = id, legId = "l", installationId = installation, generation = 1, startTs = start, endTs = end, odometerStartProvenance = "missing", odometerEndProvenance = "missing", status = "active", fuelOwnership = "unknown", electricOwnership = "unknown", engineDistanceProvenance = "missing", freshRpmCount = 3, rejectionCountsJson = "{\"GAP\":2}", observationRunId = "run", recordingSource = "native")
            dao.upsert(checkpoint("unknown").copy(recordingSource = "unknown")); dao.upsert(checkpoint("passive").copy(recordingSource = "passive"))
            dao.upsert(checkpoint("a")); dao.upsert(checkpoint("foreign", "other")); dao.upsert(checkpoint("wrong", start = 11)); dao.upsert(checkpoint("closed", end = 20))
            assertEquals(listOf("a"), dao.findNativeOpenForInstallationAndStart("i", 10).map { it.driveId })
            assertEquals("native", dao.get("a", "l")!!.recordingSource)
            assertEquals(3, dao.get("a", "l")!!.freshRpmCount)
            assertEquals("{\"GAP\":2}", dao.get("a", "l")!!.rejectionCountsJson)
            assertEquals("run", dao.get("a", "l")!!.observationRunId)
            dao.upsert(checkpoint("b")); dao.upsert(checkpoint("c"))
            assertEquals(2, dao.findNativeOpenForInstallationAndStart("i", 10).size)
            assertTrue(dao.findNativeOpenForInstallationAndStart("missing", 10).isEmpty())
        } finally { db.close() }
    }
}
