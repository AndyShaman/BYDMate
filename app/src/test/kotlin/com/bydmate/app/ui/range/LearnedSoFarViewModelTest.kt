package com.bydmate.app.ui.range

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.DrivingUsageWindowEntity
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.RangeSetupRepository
import com.bydmate.app.data.repository.RangeSetupValues
import com.bydmate.app.data.repository.RealRangeRatesStore
import com.bydmate.app.data.repository.UsageProfileRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LearnedSoFarViewModelTest {
    private val values = RangeSetupValues(30, 83.0, 80.0, 800.0)
    private val screen = ScreenMetrics(1920, 1080, 1.0f, 160, 1.0f)

    private class Env(val db: AppDatabase) {
        val profiles = UsageProfileRepository(db)
        val rates = RealRangeRatesStore(db)
        var clock = 9_000L
        val setup = RangeSetupRepository(db, profiles, rates, { "install" }, { clock })
        val monitor: VehicleKindMonitor = mockk { every { kind } returns MutableStateFlow(VehicleKind.HYBRID) }
        fun vm() = LearnedSoFarViewModel(rates, setup, profiles, db, monitor)
    }

    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun env(block: suspend Env.() -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try { Env(db).block() } finally { db.close() }
    }

    private fun window(profileId: String, id: String, source: String, completed: Boolean, endTs: Long) = DrivingUsageWindowEntity(
        id = id, profileId = profileId, driveId = "d-$id", source = source, startTs = 1, endTs = endTs,
        distanceKm = 5.0, observedMs = 1000, lowKm = 5.0, mediumKm = 0.0, highKm = 0.0, stationaryMs = 0,
        movingMs = 1000, temperatureMs = 0, energyProvenance = "MISSING", qualityFlags = 0,
        policyVersion = 1, driveCompleted = completed,
    )

    @Test fun `learned so far sums km and drives since the first learning`() = env {
        setup.save(values, null)
        val id = profiles.get()!!.id
        rates.update {
            it!!.copy(
                learnedDrives = 46,
                learningSinceMs = 1_000L,
                electric = it.electric.copy(all = it.electric.all.copy(learnedKm = 400.0, rate = 1.0 / 0.82)),
                petrol = it.petrol.copy(all = it.petrol.all.copy(learnedKm = 840.0, rate = 0.098)),
            )
        }
        val learned = vm().load().learned
        assertNotNull(learned)
        assertEquals(1240, learned!!.km)
        assertEquals(46, learned.drives)
        assertEquals(1_000L, learned.sinceMs)
        assertEquals(0.82, learned.batteryKmPerPercent!!, 1e-9)
        assertEquals(9.8, learned.petrolLitresPer100Km!!, 1e-9)
        assertEquals(id, rates.get()!!.profileId)
    }

    @Test fun `seed line hidden when the marker has zero counts`() = env {
        setup.save(values, null)
        // save() on an empty trips table stores a marker with zero counts.
        assertNull(vm().load().seedTrips)
        db.settingsDao().set(
            SettingEntity("real_range_trip_seed_v1", """{"atMs":9000,"electricTrips":20,"petrolTrips":17,"skippedTrips":3}"""),
        )
        assertEquals(37, vm().load().seedTrips)
    }

    @Test fun `seed line hidden after reset learning`() = env {
        setup.save(values, null)
        db.settingsDao().set(
            SettingEntity("real_range_trip_seed_v1", """{"atMs":9000,"electricTrips":20,"petrolTrips":17,"skippedTrips":3}"""),
        )
        val vm = vm()
        assertEquals(37, vm.load().seedTrips)
        clock = 20_000L
        vm.resetLearning().join()
        assertNull(vm.load().seedTrips)
    }

    @Test fun `reset learning keeps estimates and clears learned km`() = env {
        setup.save(values, null)
        rates.update {
            it!!.copy(
                learnedDrives = 5,
                electric = it.electric.copy(all = it.electric.all.copy(learnedKm = 400.0)),
                petrol = it.petrol.copy(all = it.petrol.all.copy(learnedKm = 100.0)),
            )
        }
        val vm = vm()
        assertEquals(500, vm.load().learned!!.km)
        vm.resetLearning().join()
        val after = vm.load().learned!!
        assertEquals(0, after.km)
        assertEquals(0, after.drives)
        assertEquals(80.0, rates.get()!!.estimates.fullBatteryKm, 0.0)
        assertEquals(800.0, rates.get()!!.estimates.fullTankKm, 0.0)
    }

    @Test fun `diagnostics list window counts by source`() = env {
        setup.save(values, null)
        val id = profiles.get()!!.id
        val dao = db.drivingUsageWindowDao()
        dao.insert(window(id, "e1", "ELECTRIC", true, 100))
        dao.insert(window(id, "e2", "ELECTRIC", true, 200))
        dao.insert(window(id, "p1", "PETROL", false, 300))
        val lines = vm().load().diagnostics(screen, nowWallMs = 400_000L)
        assertTrue(lines.toString(), lines.any { it.startsWith("windows electric: 2 completed, 0 open") })
        assertTrue(lines.toString(), lines.any { it.startsWith("windows petrol: 0 completed, 1 open") })
        assertTrue(lines.toString(), lines.any { it.startsWith("screen: 1920x1080") })
    }
}
