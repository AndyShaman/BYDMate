package com.bydmate.app.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.DrivingUsageWindowEntity
import com.bydmate.app.data.local.entity.UsageCoverageGapEntity
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UsageProfileRepositoryTest {
    @Test fun `absence differs from zero and invalid inputs are rejected`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repository = UsageProfileRepository(db)
            assertNull(repository.get())
            val profile = UsageProfile(UUID.randomUUID().toString(), "installation", 1, true, 0, null, null, null, null, null, UsageConditions.AUTO)
            repository.save(profile)
            assertEquals(0, repository.get()!!.batteryReservePercent)
            for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.0, 201.0)) {
                assertTrue(runCatching { repository.save(profile.copy(revision = 2, usableTankLiters = bad)) }.isFailure)
            }
            assertTrue(runCatching { repository.save(profile.copy(revision = 2, petrolReservePercent = 100)) }.isFailure)
            assertTrue(runCatching { repository.save(profile.copy(revision = 2, batteryReservePercent = -1)) }.isFailure)
            assertEquals(profile, repository.get())
            val approximate = profile.copy(revision = 2, usableTankLiters = 80.0, gaugeEligibility = FuelGaugeEligibility.APPROXIMATE)
            assertTrue(runCatching { repository.save(approximate) }.isFailure)
            repository.save(approximate, acceptApproximateGauge = true)
            val disabled = approximate.copy(revision = 3, gaugeEligibility = FuelGaugeEligibility.DISABLED, gaugeDisabledReason = "unstable")
            repository.save(disabled)
            assertEquals(FuelGaugeEligibility.DISABLED, repository.get()!!.gaugeEligibility)
            val changedCapacity = disabled.copy(revision = 4, usableTankLiters = 90.0)
            repository.save(changedCapacity)
            assertEquals(changedCapacity, repository.get())
            assertEquals(FuelGaugeEligibility.DISABLED, repository.get()!!.gaugeEligibility)
            assertTrue(runCatching { repository.save(approximate.copy(revision = 5)) }.isFailure)
        } finally { db.close() }
    }
    @Test fun `concurrent reads never mix profile revisions`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repository = UsageProfileRepository(db)
            val base = UsageProfile(UUID.randomUUID().toString(), "installation", 1, true, 1, 2.0, 1, null, null, null, UsageConditions.AUTO)
            repository.save(base)
            val writer = async(Dispatchers.Default) {
                for (revision in 2..40) repository.save(base.copy(revision = revision.toLong(), batteryReservePercent = revision, usableTankLiters = revision + 1.0, petrolReservePercent = revision))
            }
            val reader = async(Dispatchers.Default) {
                repeat(100) {
                    val current = repository.get()!!
                    assertEquals(current.revision.toInt(), current.batteryReservePercent)
                    assertEquals(current.revision.toInt(), current.petrolReservePercent)
                    assertEquals(current.revision + 1.0, current.usableTankLiters!!, 0.0)
                }
            }
            writer.await(); reader.await()
        } finally { db.close() }
    }

    @Test fun `ordinary edits cannot confirm an unverified profile`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val repository = UsageProfileRepository(db)
            val profile = UsageProfile(UUID.randomUUID().toString(), "installation", 1, false, 10, null, null, null, null, null, UsageConditions.AUTO)
            repository.save(profile)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { repository.save(profile.copy(revision = 2, confirmed = true)) }
            }
            assertEquals(profile, repository.get())
        } finally { db.close() }
    }

    @Test fun `same vehicle binds only the chosen complete history and new vehicle clears learning and configuration`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val profiles = UsageProfileRepository(db)
            val foreign = UsageProfile(UUID.randomUUID().toString(), "foreign", 1, true, 12, 80.0, 15,
                FuelGaugeEligibility.APPROXIMATE, null, 100L, UsageConditions.LOW)
            val otherId = UUID.randomUUID().toString()
            profiles.save(foreign, acceptApproximateGauge = true)
            val rows = db.drivingUsageWindowDao()
            fun window(id: String, profileId: String, complete: Boolean) = DrivingUsageWindowEntity(
                id = id, profileId = profileId, driveId = id, source = "ELECTRIC", startTs = 1, endTs = 2,
                distanceKm = 5.0, observedMs = 1000, lowKm = 5.0, mediumKm = 0.0, highKm = 0.0, stationaryMs = 0,
                movingMs = 1000, temperatureMs = 0, energyProvenance = "MISSING", qualityFlags = 0,
                policyVersion = 1, driveCompleted = complete,
            )
            rows.insert(window("selected", foreign.id, true))
            rows.insert(window("unfinished", foreign.id, false))
            rows.insert(window("other", otherId, true))
            val gap = UsageCoverageGapEntity("gap", foreign.id, "selected", 1, 2, 1, "MODE_CHANGE")
            db.usageCoverageGapDao().insert(gap)
            val local = profiles.confirmSameVehicle("local", foreign, foreign.id)
            assertNotEquals(foreign.id, local.id)
            assertEquals("local", local.installationId)
            assertTrue(local.confirmed)
            assertEquals(12, local.batteryReservePercent)
            assertEquals(80.0, local.usableTankLiters)
            assertEquals(15, local.petrolReservePercent)
            assertNull(local.gaugeEligibility)
            assertNull(local.gaugeValidatedAt)
            assertEquals(mapOf("selected" to local.id, "other" to otherId, "unfinished" to foreign.id),
                rows.all().associate { it.id to it.profileId })
            assertEquals(gap, db.usageCoverageGapDao().all().single())
            assertTrue(runCatching { profiles.confirmNewVehicle(foreign) }.isFailure)
            assertEquals(local, profiles.get())
            profiles.confirmNewVehicle(local)
            assertNull(profiles.get())
            assertTrue(rows.all().isEmpty())
            assertEquals(gap, db.usageCoverageGapDao().all().single())
        } finally { db.close() }
    }

}
