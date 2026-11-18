package com.bydmate.app.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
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

}
