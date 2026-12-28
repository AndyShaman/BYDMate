package com.bydmate.app.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.domain.battery.AvgSocCalculator
import com.bydmate.app.domain.battery.AvgSocProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX03ChargeAndSocParityTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `ChargeRepository getLifetimeStats SQL aggregate matches full-scan Kotlin computation`() = runBlocking {
        val repo = ChargeRepository(db.chargeDao())
        // Empty table returns zeros.
        assertEquals(LifetimeChargingStats(0.0, 0.0, 0.0, 0), repo.getLifetimeStats())

        db.chargeDao().insert(ChargeEntity(startTs = 1000L, type = "AC", kwhCharged = 22.5, detectionSource = "autoservice_live"))
        db.chargeDao().insert(ChargeEntity(startTs = 2000L, type = "AC", kwhCharged = 10.0, detectionSource = "autoservice_catchup"))
        db.chargeDao().insert(ChargeEntity(startTs = 3000L, type = "DC", kwhCharged = 45.0, detectionSource = "autoservice_live"))
        db.chargeDao().insert(ChargeEntity(startTs = 4000L, type = null, kwhCharged = 5.0, detectionSource = "autoservice_live"))
        db.chargeDao().insert(ChargeEntity(startTs = 5000L, type = "AC", kwhCharged = null, detectionSource = "autoservice_live"))
        // Non-autoservice rows must be excluded.
        db.chargeDao().insert(ChargeEntity(startTs = 6000L, type = "DC", kwhCharged = 99.0, detectionSource = "manual"))
        db.chargeDao().insert(ChargeEntity(startTs = 7000L, type = "AC", kwhCharged = 88.0, detectionSource = null))

        val stats = repo.getLifetimeStats()
        assertEquals(32.5, stats.acKwh, 1e-9)
        assertEquals(45.0, stats.dcKwh, 1e-9)
        assertEquals(77.5, stats.totalKwhAdded, 1e-9)
        assertEquals(5, stats.sessionCount)
    }

    @Test
    fun `AvgSocProvider narrow SOC projections skip null-SOC rows and match full-entity AvgSocCalculator`() = runBlocking {
        val t0 = 1_750_000_000_000L
        // 50 energydata trips with NULL socStart & socEnd -> must be filtered out in SQL.
        for (i in 1..50) {
            db.tripDao().insert(TripEntity(startTs = t0 + i * 1000L, endTs = t0 + i * 1000L + 500L, socStart = null, socEnd = null))
        }
        db.tripDao().insert(TripEntity(startTs = t0 + 100_000L, endTs = t0 + 200_000L, socStart = 80, socEnd = 60))
        db.tripDao().insert(TripEntity(startTs = t0 + 300_000L, endTs = t0 + 400_000L, socStart = 60, socEnd = 40))
        db.chargeDao().insert(ChargeEntity(startTs = t0 + 50_000L, endTs = t0 + 80_000L, socStart = 30, socEnd = 80, status = "COMPLETED"))
        db.chargeDao().insert(ChargeEntity(startTs = t0 + 60_000L, endTs = t0 + 70_000L, socStart = null, socEnd = null, status = "COMPLETED"))

        assertEquals(2, db.tripDao().getSocSpans().size)
        assertEquals(1, db.chargeDao().getSocSpans().size)

        val nowMs = t0 + 1_000_000L
        val tripRepo = TripRepository(db.tripDao(), db.tripPointDao(), db.tripTombstoneDao(), db)
        val provider = AvgSocProvider(tripRepo, db.chargeDao())
        val actual = provider.compute(nowMs)

        // Compare against legacy full-entity path.
        val allTrips = db.tripDao().getAll().first()
        val allCharges = db.chargeDao().getAll().first()
        val legacyPoints = AvgSocCalculator.buildPoints(allTrips, allCharges)
        val expectedAllTime = AvgSocCalculator.averageSince(legacyPoints, legacyPoints.first().ts, nowMs)
        val lastChargeEnd = allCharges.filter { it.status == "COMPLETED" && it.endTs != null && it.socEnd != null }
            .maxByOrNull { it.endTs!! }?.endTs
        val expectedSinceCharge = lastChargeEnd?.let { AvgSocCalculator.averageSince(legacyPoints, it, nowMs) }

        assertEquals(expectedAllTime, actual.allTime)
        assertEquals(expectedSinceCharge, actual.sinceCharge)
    }
}
