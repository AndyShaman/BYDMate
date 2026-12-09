package com.bydmate.app.data.local.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.DrivingUsageWindowEntity
import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import com.bydmate.app.data.local.entity.UsageCoverageGapEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DrivingUsageWindowQueriesTest {
    @Suppress("LongParameterList") // test factory: every override is optional
    private fun window(id: String, profile: String = "p", drive: String = "d", source: String = "electric",
                       start: Long = 0, end: Long = 10, completed: Boolean = false) =
        DrivingUsageWindowEntity(id = id, profileId = profile, driveId = drive, source = source, startTs = start, endTs = end,
            distanceKm = 1.0, observedMs = 1000, lowKm = 1.0, mediumKm = 0.0, highKm = 0.0, stationaryMs = 0, movingMs = 1000,
            temperatureMs = 0, energyProvenance = "observed", qualityFlags = 0, policyVersion = 1, driveCompleted = completed)

    private fun newDb() = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()

    @Test fun `completedForDrive excludes open, other-profile, suppressed and trip-deleted windows`() = runBlocking {
        val db = newDb()
        try {
            val dao = db.drivingUsageWindowDao()
            // kept: completed, right profile and drive
            dao.insert(window("keep2", start = 20, end = 30)); dao.insert(window("keep1", start = 0, end = 10))
            // open (not completed): second drive id completes only some windows, so use another drive for the "open" row
            dao.insert(window("open", drive = "open-drive"))
            dao.insert(window("otherProfile", profile = "other", drive = "d", start = 100, end = 110))
            dao.insert(window("suppressed", start = 200, end = 210))
            dao.insert(window("deleted", start = 300, end = 310))
            dao.markDriveCompleted("p", "d")
            dao.markDriveCompleted("other", "d")
            db.usageCheckpointDao().upsert(UsageCheckpointEntity(
                driveId = "d", legId = "leg", installationId = "i", generation = 1, startTs = 195, endTs = 215,
                odometerStartProvenance = "observed", odometerEndProvenance = "observed", status = "SUPPRESSED",
                fuelOwnership = "unknown", electricOwnership = "unknown", engineDistanceProvenance = "missing"))
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity("g", null, "d", 295, 315, 0, "trip_deleted"))

            assertEquals(listOf("keep1", "keep2"), dao.completedForDrive("p", "d").map { it.id })
            assertEquals(setOf("keep1", "keep2", "open", "otherProfile", "suppressed", "deleted"), dao.allIds().toSet())
        } finally { db.close() }
    }

    @Test fun `windowCounts groups by source and completion`() = runBlocking {
        val db = newDb()
        try {
            val dao = db.drivingUsageWindowDao()
            dao.insert(window("e1", source = "electric", start = 0, end = 10))
            dao.insert(window("e2", source = "electric", start = 10, end = 25))
            dao.insert(window("f1", source = "fuel", drive = "d2", start = 0, end = 40))
            dao.insert(window("x", profile = "other", start = 0, end = 99))
            dao.markDriveCompleted("p", "d")
            val rows = dao.windowCounts("p").associateBy { it.source to it.completed }
            assertEquals(2, rows.size)
            assertEquals(UsageWindowCount("electric", true, 2, 25), rows.getValue("electric" to true))
            assertEquals(UsageWindowCount("fuel", false, 1, 40), rows.getValue("fuel" to false))
        } finally { db.close() }
    }
}
