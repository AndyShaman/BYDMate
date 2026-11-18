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
