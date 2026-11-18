package com.bydmate.app.data.local.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.DrivingUsageWindowEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DrivingUsageWindowDaoTest {
    @Test fun `retention follows model tie ordering`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val dao = db.drivingUsageWindowDao()
            fun window(id: String) = DrivingUsageWindowEntity(id = id, profileId = "p", driveId = id, source = "ELECTRIC", startTs = 0, endTs = 10, distanceKm = 5.0, observedMs = 1000, lowKm = 5.0, mediumKm = 0.0, highKm = 0.0, stationaryMs = 0, movingMs = 1000, temperatureMs = 0, energyProvenance = "MISSING", qualityFlags = 0, policyVersion = 1)
            dao.insert(window("a")); dao.insert(window("b")); dao.retain(0, 1)
            assertEquals(listOf("a"), dao.all().map { it.id })
        } finally { db.close() }
    }
    @Test fun `duplicates and overlaps are rejected and retention removes oldest deterministically`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val trips = db.tripDao()
            val tripId = trips.insert(com.bydmate.app.data.local.entity.TripEntity(startTs = 0, distanceKm = 12.0))
            assertEquals(1, trips.attachUsageCoverage(tripId, "d", "leg", 10.0, 1000, null, null, 1))
            assertEquals(10.0, trips.getById(tripId)!!.fuelCoveredKm!!, 0.0)
            assertEquals(0, trips.attachUsageCoverage(tripId, "other", "leg", 1.0, 100, null, null, 1))
            assertEquals(12.0, trips.getById(tripId)!!.distanceKm!!, 0.0)
            val dao = db.drivingUsageWindowDao()
            fun window(id: String, start: Long, end: Long) = DrivingUsageWindowEntity(id = id, profileId = "p", driveId = "d", source = "electric", startTs = start, endTs = end, distanceKm = 5.0, observedMs = 1000, lowKm = 5.0, mediumKm = 0.0, highKm = 0.0, stationaryMs = 0, movingMs = 1000, temperatureMs = 0, energyProvenance = "observed", qualityFlags = 0, policyVersion = 1)
            assertTrue(dao.insert(window("a", 0, 10)))
            assertFalse(dao.insert(window("a", 0, 10)))
            assertFalse(dao.insert(window("overlap", 5, 15)))
            assertTrue(dao.insert(window("b", 10, 20)))
            assertTrue(dao.insert(window("c", 20, 30)))
            dao.retain(0, 2)
            assertEquals(listOf("b", "c"), dao.all().map { it.id })
            dao.retain(25, 2)
            assertEquals(listOf("c"), dao.all().map { it.id })
        } finally { db.close() }
    }
    @Test fun `completion is scoped to profile and drive and speed round trips`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val dao = db.drivingUsageWindowDao()
            fun window(id: String, profile: String, drive: String) = DrivingUsageWindowEntity(id = id, profileId = profile, driveId = drive, source = "electric", startTs = 0, endTs = 10, distanceKm = 1.0, observedMs = 1000, lowKm = 1.0, mediumKm = 0.0, highKm = 0.0, stationaryMs = 0, movingMs = 1000, temperatureMs = 0, energyProvenance = "observed", qualityFlags = 0, policyVersion = 1, meanMovingSpeedKmh = 42.5)
            dao.insert(window("a", "p", "d")); dao.insert(window("b", "other", "d")); dao.insert(window("c", "p", "other"))
            assertEquals(1, dao.markDriveCompleted("p", "d"))
            val rows = dao.all().associateBy { it.id }
            assertTrue(rows.getValue("a").driveCompleted)
            assertFalse(rows.getValue("b").driveCompleted); assertFalse(rows.getValue("c").driveCompleted)
            assertEquals(42.5, rows.getValue("a").meanMovingSpeedKmh!!, 0.0)
        } finally { db.close() }
    }

}
