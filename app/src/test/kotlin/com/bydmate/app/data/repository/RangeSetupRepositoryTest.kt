package com.bydmate.app.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.DrivingUsageWindowEntity
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.domain.usage.RealRangeEstimates
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.initial
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RangeSetupRepositoryTest {
    private val install = "install-here"
    private val values = RangeSetupValues(engineStartPercent = 30, tankLitres = 83.0, fullBatteryKm = 80.0, fullTankKm = 800.0)

    private class Env(val db: AppDatabase, install: String) {
        val profiles = UsageProfileRepository(db)
        val rates = RealRangeRatesStore(db)
        val repo = RangeSetupRepository(db, profiles, rates, { install }, { 5_000L })
    }

    private fun env(block: suspend Env.() -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try { Env(db, install).block() } finally { db.close() }
    }

    private fun profile(installationId: String, confirmed: Boolean) = UsageProfile(
        UUID.randomUUID().toString(), installationId, 1, confirmed, 12, 80.0, 15, null, null, null, UsageConditions.AUTO,
    )

    private fun window(profileId: String) = DrivingUsageWindowEntity(
        id = "w1", profileId = profileId, driveId = "d1", source = "ELECTRIC", startTs = 1, endTs = 2,
        distanceKm = 5.0, observedMs = 1000, lowKm = 5.0, mediumKm = 0.0, highKm = 0.0, stationaryMs = 0,
        movingMs = 1000, temperatureMs = 0, energyProvenance = "MISSING", qualityFlags = 0,
        policyVersion = 1, driveCompleted = true,
    )

    private fun electricTrip(start: Long) = TripEntity(
        startTs = start, distanceKm = 50.0, hevKm = 0.0, socStart = 80, socEnd = 50, exteriorTemp = 15,
    )
    private fun petrolTrip(start: Long) = TripEntity(
        startTs = start, distanceKm = 50.0, hevKm = 50.0, socStart = 25, socEnd = 25, fuelLiters = 4.0, exteriorTemp = 15,
    )
    private fun uselessTrip(start: Long) = TripEntity(startTs = start, distanceKm = 3.0)

    @Test fun `none creates a confirmed approximate profile at revision 2`() = env {
        assertEquals(ProfileCase.NONE, repo.profileCase())
        repo.save(values, null)
        val p = profiles.get()!!
        assertEquals(2L, p.revision)
        assertTrue(p.confirmed)
        assertEquals(install, p.installationId)
        assertEquals(FuelGaugeEligibility.APPROXIMATE, p.gaugeEligibility)
        assertEquals(30, p.batteryReservePercent)
        assertEquals(83.0, p.usableTankLiters!!, 0.0)
        assertEquals(3, p.petrolReservePercent)
        assertEquals(ProfileCase.CONFIRMED_HERE, repo.profileCase())
        val row = rates.getFor(p.id)!!
        assertEquals(70.0 / 80.0, row.electric.all.rate, 1e-9)
        assertEquals(RealRangeEstimates(80.0, 800.0), row.estimates)
    }

    @Test fun `unconfirmed here confirms and keeps windows`() = env {
        val existing = profile(install, confirmed = false)
        profiles.save(existing)
        db.drivingUsageWindowDao().insert(window(existing.id))
        assertEquals(ProfileCase.UNCONFIRMED_HERE, repo.profileCase())
        repo.save(values, null)
        val p = profiles.get()!!
        assertTrue(p.confirmed)
        assertNotEquals(existing.id, p.id)
        assertEquals(2L, p.revision)
        assertEquals(30, p.batteryReservePercent)
        assertEquals(15, p.petrolReservePercent)
        assertEquals(1, db.drivingUsageWindowDao().completedForDrive(p.id, "d1").size)
        assertNotNull(rates.getFor(p.id))
    }

    @Test fun `other installation yes rebinds windows and keeps rates`() = env {
        val existing = profile("other-install", confirmed = true)
        profiles.save(existing)
        db.drivingUsageWindowDao().insert(window(existing.id))
        val learned = RealRangeRates.initial(existing.id, RealRangeEstimates(80.0, 800.0), 12, 80.0, 15, 1L)
        rates.update { learned.copy(learnedDrives = 7) }
        assertEquals(ProfileCase.OTHER_INSTALLATION, repo.profileCase())
        repo.save(values, true)
        val p = profiles.get()!!
        assertEquals(install, p.installationId)
        assertNotEquals(existing.id, p.id)
        assertEquals(1, db.drivingUsageWindowDao().completedForDrive(p.id, "d1").size)
        val row = rates.getFor(p.id)!!
        assertEquals(7, row.learnedDrives)
    }

    @Test fun `other installation no clears windows and rates then creates a new profile`() = env {
        val existing = profile("other-install", confirmed = true)
        profiles.save(existing)
        db.drivingUsageWindowDao().insert(window(existing.id))
        rates.update { RealRangeRates.initial(existing.id, RealRangeEstimates(80.0, 800.0), 12, 80.0, 15, 1L).copy(learnedDrives = 7) }
        repo.save(values, false)
        val p = profiles.get()!!
        assertNotEquals(existing.id, p.id)
        assertEquals(install, p.installationId)
        assertEquals(2L, p.revision)
        assertFalse(db.drivingUsageWindowDao().hasProfile(existing.id))
        assertFalse(db.drivingUsageWindowDao().hasProfile(p.id))
        val row = rates.getFor(p.id)!!
        assertEquals(0, row.learnedDrives)
        assertNull(rates.getFor(existing.id))
    }

    @Test fun `other installation without an answer is rejected`() = env {
        profiles.save(profile("other-install", confirmed = true))
        val result = runCatching { repo.save(values, null) }
        assertTrue(result.isFailure)
        assertEquals("other-install", profiles.get()!!.installationId)
    }

    @Test fun `different car at first save writes an empty seed marker and does not seed`() = env {
        profiles.save(profile("other-install", confirmed = true))
        db.tripDao().insert(electricTrip(100))
        db.tripDao().insert(petrolTrip(200))
        repo.save(values, false)
        val p = profiles.get()!!
        val row = rates.getFor(p.id)!!
        assertEquals(0, row.learnedDrives)
        assertEquals(70.0 / 80.0, row.electric.all.rate, 1e-9)
        assertEquals(0.0, row.electric.all.learnedKm, 0.0)
        val summary = repo.seedSummary()!!
        assertEquals(0, summary.electricTrips)
        assertEquals(0, summary.petrolTrips)
        assertEquals(0, summary.skippedTrips)
        assertEquals(5_000L, summary.atMs)
    }

    @Test fun `editing a confirmed profile bumps revision and keeps learned rates`() = env {
        repo.save(values, null)
        val first = profiles.get()!!
        rates.update { r ->
            val learned = r!!.electric.all.copy(rate = 0.9, learnedKm = 200.0, windows = 4)
            r.copy(electric = r.electric.copy(all = learned), learnedDrives = 4)
        }
        repo.save(values.copy(engineStartPercent = 40, tankLitres = 70.0, fullBatteryKm = 90.0, fullTankKm = 900.0), null)
        val p = profiles.get()!!
        assertEquals(first.id, p.id)
        assertEquals(first.revision + 1, p.revision)
        assertEquals(40, p.batteryReservePercent)
        assertEquals(70.0, p.usableTankLiters!!, 0.0)
        val row = rates.getFor(p.id)!!
        assertEquals(0.9, row.electric.all.rate, 0.0)
        assertEquals(200.0, row.electric.all.learnedKm, 0.0)
        assertEquals(RealRangeEstimates(90.0, 900.0), row.estimates)
        // petrol had no learning: its rate follows the new estimates, tank and reserve
        assertEquals(70.0 * 0.97 / 900.0, row.petrol.all.rate, 1e-9)
    }

    @Test fun `editing estimates before any learning re-derives the starting rate`() = env {
        repo.save(values, null)
        repo.save(values.copy(fullBatteryKm = 100.0), null)
        assertEquals(0.7, rates.get()!!.electric.all.rate, 1e-9)
    }

    @Test fun `first save seeds from trips once`() = env {
        db.tripDao().insert(electricTrip(100))
        db.tripDao().insert(petrolTrip(200))
        db.tripDao().insert(uselessTrip(300))
        repo.save(values, null)
        val first = repo.seedSummary()!!
        assertEquals(1, first.electricTrips)
        assertEquals(1, first.petrolTrips)
        assertEquals(1, first.skippedTrips)
        val row = rates.get()!!
        assertEquals(2, row.learnedDrives)
        assertEquals(100L, row.learningSinceMs)
        assertTrue(row.electric.all.learnedKm > 0.0)
        db.tripDao().insert(electricTrip(400))
        repo.save(values.copy(fullBatteryKm = 85.0), null)
        assertEquals(first, repo.seedSummary())
        assertEquals(2, rates.get()!!.learnedDrives)
    }

    @Test fun `seed summary reads the marker`() = env {
        assertNull(repo.seedSummary())
        db.settingsDao().set(SettingEntity("real_range_trip_seed_v1", " "))
        assertNull(repo.seedSummary())
        db.settingsDao().set(SettingEntity("real_range_trip_seed_v1",
            """{"atMs":9,"electricTrips":3,"petrolTrips":2,"skippedTrips":1}"""))
        assertEquals(SeedSummary(9L, 3, 2, 1), repo.seedSummary())
    }

    @Test fun `reset learning keeps estimates and does not re-seed`() = env {
        db.tripDao().insert(electricTrip(100))
        repo.save(values.copy(fullBatteryKm = 90.0), null)
        assertTrue(rates.get()!!.learnedDrives > 0)
        val summary = repo.seedSummary()
        repo.resetLearning()
        val row = rates.get()!!
        assertEquals(0, row.learnedDrives)
        assertEquals(0.0, row.electric.all.learnedKm, 0.0)
        assertEquals(70.0 / 90.0, row.electric.all.rate, 1e-9)
        assertEquals(RealRangeEstimates(90.0, 800.0), row.estimates)
        assertEquals(5_000L, row.learningSinceMs)
        assertEquals(summary, repo.seedSummary())
    }

    @Test fun `prompt is needed until save or dismiss`() = env {
        assertTrue(repo.observePromptNeeded().first())
        assertFalse(repo.observeSetupDone().first())
        repo.dismissPrompt()
        assertFalse(repo.observePromptNeeded().first())
        assertFalse(repo.observeSetupDone().first())
        repo.save(values, null)
        assertFalse(repo.observePromptNeeded().first())
        assertTrue(repo.observeSetupDone().first())
    }

    @Test fun `prompt is needed after save when not dismissed only before the save`() = env {
        assertTrue(repo.observePromptNeeded().first())
        repo.save(values, null)
        assertFalse(repo.observePromptNeeded().first())
    }

    @Test fun `current values use profile and rates estimates`() = env {
        assertEquals(values, repo.currentValues())
        repo.save(values.copy(engineStartPercent = 40, tankLitres = 70.0, fullBatteryKm = 90.0, fullTankKm = 900.0), null)
        assertEquals(RangeSetupValues(40, 70.0, 90.0, 900.0), repo.currentValues())
    }
}
