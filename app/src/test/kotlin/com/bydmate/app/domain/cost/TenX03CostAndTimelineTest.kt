package com.bydmate.app.domain.cost

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity.Companion.TRIP_RULE_CHARGES
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.repository.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX03CostAndTimelineTest {

    private lateinit var db: AppDatabase
    private lateinit var settings: SettingsRepository
    private lateinit var calculator: CostCalculator

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.settingsDao().set(SettingEntity(SettingsRepository.KEY_BATTERY_CAPACITY, "100.0"))
        settings = SettingsRepository(db.settingsDao(), LocalePreferences(context))
        calculator = CostCalculator(db.tariffPeriodDao(), db.chargeDao(), db.tripDao(), settings, db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `BatteryPriceTimeline priceAt returns the LAST element on duplicate timestamps`() {
        val timeline = BatteryPriceTimeline(
            charges = listOf(
                ChargeEntity(startTs = 1000L, endTs = 2000L, socStart = 0, kwhCharged = 50.0, cost = 50.0, type = "AC"),
                ChargeEntity(startTs = 1500L, endTs = 2000L, socStart = 0, kwhCharged = 50.0, cost = 100.0, type = "AC"),
                ChargeEntity(startTs = 1800L, endTs = 2000L, socStart = 0, kwhCharged = 50.0, cost = 150.0, type = "DC"),
                ChargeEntity(startTs = 2500L, endTs = 4000L, socStart = 0, kwhCharged = 50.0, cost = 200.0, type = "DC"),
            ),
            capacityKwh = 100.0,
        )
        assertNull(timeline.priceAt(1999L))
        // All three charges ended at 2000L; the last one set pricePerKwh = 3.0.
        assertEquals(3.0, timeline.priceAt(2000L)!!.pricePerKwh, 1e-9)
        assertEquals(3.0, timeline.priceAt(3999L)!!.pricePerKwh, 1e-9)
        assertEquals(4.0, timeline.priceAt(4000L)!!.pricePerKwh, 1e-9)
        assertEquals(4.0, timeline.priceAt(9999L)!!.pricePerKwh, 1e-9)
    }

    @Test
    fun `TariffSchedule periodAt returns the LAST period on duplicate startTs`() {
        val p1 = TariffPeriodEntity(id = 1, startTs = 1000L, homeRate = 0.10, dcRate = 0.50)
        val p2 = TariffPeriodEntity(id = 2, startTs = 1000L, homeRate = 0.20, dcRate = 0.60)
        val p3 = TariffPeriodEntity(id = 3, startTs = 1000L, homeRate = 0.30, dcRate = 0.70)
        val p4 = TariffPeriodEntity(id = 4, startTs = 5000L, homeRate = 0.40, dcRate = 0.80)
        val schedule = TariffSchedule(listOf(p1, p2, p3, p4))

        assertEquals(p1.id, schedule.periodAt(500L)!!.id)
        assertEquals(p3.id, schedule.periodAt(1000L)!!.id)
        assertEquals(p3.id, schedule.periodAt(4999L)!!.id)
        assertEquals(p4.id, schedule.periodAt(5000L)!!.id)
    }

    private suspend fun seedRecalcDataset() {
        db.tariffPeriodDao().insert(
            TariffPeriodEntity(
                startTs = 0L,
                homeRate = 0.25,
                dcRate = 0.60,
                acLossPct = 0.0,
                dcLossPct = 0.0,
                tripRule = TRIP_RULE_CHARGES,
                fuelPricePerLiter = 2.0,
            )
        )
        val baseTs = 1_750_000_000_000L
        db.chargeDao().insert(
            ChargeEntity(
                startTs = baseTs, endTs = baseTs + 1000L, socStart = 0, socEnd = 80,
                kwhCharged = 40.0, type = "AC", cost = 99.0, costManual = true,
            )
        )
        for (i in 1..20) {
            db.chargeDao().insert(
                ChargeEntity(
                    startTs = baseTs + i * 100_000L, endTs = baseTs + i * 100_000L + 1000L,
                    socStart = 20, socEnd = 80, kwhCharged = 40.0, type = "AC", cost = 1.0,
                )
            )
        }
        for (i in 1..150) {
            db.tripDao().insert(
                TripEntity(
                    startTs = baseTs + i * 20_000L + 5000L, endTs = baseTs + i * 20_000L + 15_000L,
                    distanceKm = 15.0, kwhConsumed = 3.0,
                    fuelLiters = if (i % 10 == 0) 1.5 else null, cost = 0.01, source = "energydata",
                )
            )
        }
    }

    @Test
    fun `recalculate collapses trip Flow emissions to a single transaction commit`() = runBlocking {
        seedRecalcDataset()
        val emissions = AtomicInteger(0)
        val collector = launch(Dispatchers.Default) {
            db.tripDao().getAll().collect { emissions.incrementAndGet() }
        }
        Thread.sleep(80)
        val before = emissions.get()
        val versionBefore = calculator.pricingVersion.value

        val result = calculator.recalculate(0L, Long.MAX_VALUE)
        Thread.sleep(100)
        val recalcEmissions = emissions.get() - before
        collector.cancel()

        assertEquals(20, result.charges)
        assertEquals(1, result.skippedManual)
        assertEquals(150, result.trips)
        assertEquals(versionBefore + 1, calculator.pricingVersion.value)
        assertEquals("Single Room transaction must emit trip Flow once", 1, recalcEmissions)
        val manual = db.chargeDao().getInRangeAsc(0L, Long.MAX_VALUE).first { it.costManual }
        assertEquals(99.0, manual.cost!!, 1e-9)
        val hybridTrips = db.tripDao().getAllSnapshot().filter { it.fuelLiters != null }
        assertTrue(hybridTrips.all { it.fuelCost == 3.0 && it.cost!! > 3.0 })
    }

    @Test
    fun `priceUncostedTrips batches updates in a single transaction`() = runBlocking {
        db.tariffPeriodDao().insert(
            TariffPeriodEntity(startTs = 0L, homeRate = 0.20, dcRate = 0.50, acLossPct = 0.0, dcLossPct = 0.0)
        )
        val baseTs = 1_750_000_000_000L
        for (i in 1..100) {
            db.tripDao().insert(
                TripEntity(startTs = baseTs + i * 10_000L, distanceKm = 10.0, kwhConsumed = 2.0, source = "energydata")
            )
        }
        val uncosted = db.tripDao().getTripsWithoutCost()
        val emissions = AtomicInteger(0)
        val collector = launch(Dispatchers.Default) {
            db.tripDao().getAll().collect { emissions.incrementAndGet() }
        }
        Thread.sleep(80)
        val before = emissions.get()

        val priced = calculator.priceUncostedTrips(uncosted)
        Thread.sleep(100)
        val batchEmissions = emissions.get() - before
        collector.cancel()

        assertEquals(100, priced)
        assertEquals(1, batchEmissions)
        assertTrue(db.tripDao().getTripsWithoutCost().isEmpty())
    }
}
