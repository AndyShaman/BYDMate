package com.bydmate.app.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.trips.TripEnergySource
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TripRepositoryRangeHistoryTest {

    private lateinit var db: AppDatabase
    private lateinit var countingDao: CountingTripDao
    private var clock: Long = 1_000_000L
    private lateinit var repo: TripRepository

    @Before fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        countingDao = CountingTripDao(db.tripDao())
        clock = 1_000_000L
        repo = TripRepository(
            tripDao = countingDao,
            tripPointDao = db.tripPointDao(),
            tripTombstoneDao = db.tripTombstoneDao(),
            db = db,
            nowMs = { clock },
        )
    }

    @After fun teardown() {
        db.close()
    }

    @Test
    fun `getEffectiveCapacityKwh and getSeasonalGrossHistoricalAvg cache results across ticks and invalidate on insertTrip and TTL expiry`() = runBlocking {
        // Seed 10 cold trips (-2C, 28 kWh/100km) and 5 mild trips (+20C, 18 kWh/100km) directly in Room.
        for (i in 0 until 10) {
            val ts = 1_000_000L + i * 10_000L
            db.tripDao().insert(
                TripEntity(
                    startTs = ts,
                    endTs = ts + 5_000L,
                    distanceKm = 20.0,
                    kwhConsumed = 5.6,
                    socStart = 80,
                    socEnd = 70,
                    exteriorTemp = -2,
                    energySource = TripEnergySource.ENERGYDATA,
                )
            )
        }
        for (i in 0 until 5) {
            val ts = 2_000_000L + i * 10_000L
            db.tripDao().insert(
                TripEntity(
                    startTs = ts,
                    endTs = ts + 5_000L,
                    distanceKm = 30.0,
                    kwhConsumed = 5.4,
                    socStart = 80,
                    socEnd = 70,
                    exteriorTemp = 20,
                    energySource = TripEnergySource.ENERGYDATA,
                )
            )
        }

        // 10 calls within 10 seconds -> only 1 getAllSnapshot() query.
        var avgCold = 0.0
        for (tick in 0 until 10) {
            clock += 1_000L
            avgCold = repo.getSeasonalGrossHistoricalAvg(exteriorTempC = -2)
        }
        assertEquals(1, countingDao.getAllSnapshotCalls)
        assertEquals(21.333, avgCold, 0.05)

        // Changing exteriorTempC recomputes seasonal average without hitting DB again while TTL is fresh.
        val avgWarm = repo.getSeasonalGrossHistoricalAvg(exteriorTempC = 20)
        assertEquals(1, countingDao.getAllSnapshotCalls)
        assertEquals(18.0, avgWarm, 0.05)

        // Calling getEffectiveCapacityKwh while snapshot TTL is fresh also reuses the cached snapshot.
        val capInitial = repo.getEffectiveCapacityKwh(72.9, sohPercent = 95.0)
        assertEquals(1, countingDao.getAllSnapshotCalls)
        assertTrue("expected calibrated capacity in 53..57, got $capInitial", capInitial in 53.0..57.0)

        // insertTrip immediately invalidates cache -> next call picks up the new trip.
        repo.insertTrip(
            TripEntity(
                startTs = 3_000_000L,
                endTs = 3_005_000L,
                distanceKm = 30.0,
                kwhConsumed = 12.0,
                socStart = 80,
                socEnd = 70,
                exteriorTemp = -30,
                energySource = TripEnergySource.ENERGYDATA,
            )
        )
        val afterInsert = repo.getSeasonalGrossHistoricalAvg(exteriorTempC = 20)
        assertEquals(2, countingDao.getAllSnapshotCalls)
        assertTrue("expected avg after insert ($afterInsert) > warm avg ($avgWarm)", afterInsert > avgWarm + 1.0)

        // Direct DAO insert (simulating TripRecorder) is picked up after advancing clock past 60s TTL.
        db.tripDao().insert(
            TripEntity(
                startTs = 4_000_000L,
                endTs = 4_005_000L,
                distanceKm = 30.0,
                kwhConsumed = 15.0,
                socStart = 80,
                socEnd = 70,
                exteriorTemp = -30,
                energySource = TripEnergySource.ENERGYDATA,
            )
        )
        // Still within 60s TTL -> cached value returned, no DB hit.
        clock += 5_000L
        assertEquals(afterInsert, repo.getSeasonalGrossHistoricalAvg(exteriorTempC = 20), 1e-6)
        assertEquals(2, countingDao.getAllSnapshotCalls)

        // Advance past 60s TTL -> refreshes cache and picks up the new trip.
        clock += 61_000L
        val afterTtl = repo.getSeasonalGrossHistoricalAvg(exteriorTempC = 20)
        assertEquals(3, countingDao.getAllSnapshotCalls)
        assertTrue("expected avg after TTL ($afterTtl) > afterInsert ($afterInsert)", afterTtl > afterInsert + 1.0)
    }

    @Test
    fun `getEffectiveCapacityKwh excludes SOC_ESTIMATE rows persisted in Room`() = runBlocking {
        for (i in 0 until 6) {
            val ts = 1_000_000L + i * 10_000L
            repo.insertTrip(
                TripEntity(
                    startTs = ts,
                    endTs = ts + 5_000L,
                    distanceKm = 20.0,
                    kwhConsumed = 5.5,
                    socStart = 80,
                    socEnd = 70,
                    energySource = TripEnergySource.SOC_ESTIMATE,
                )
            )
        }
        assertEquals(
            72.9 * 0.95,
            repo.getEffectiveCapacityKwh(72.9, sohPercent = 95.0),
            1e-6,
        )

        for (i in 0 until 5) {
            val ts = 2_000_000L + i * 10_000L
            repo.insertTrip(
                TripEntity(
                    startTs = ts,
                    endTs = ts + 5_000L,
                    distanceKm = 20.0,
                    kwhConsumed = 6.2,
                    socStart = 80,
                    socEnd = 70,
                    energySource = TripEnergySource.ENERGYDATA,
                )
            )
        }
        assertEquals(
            62.0,
            repo.getEffectiveCapacityKwh(72.9, sohPercent = 95.0),
            1e-6,
        )
    }
}

private class CountingTripDao(private val delegate: TripDao) : TripDao by delegate {
    var getAllSnapshotCalls: Int = 0
        private set

    override suspend fun getAllSnapshot(): List<TripEntity> {
        getAllSnapshotCalls++
        return delegate.getAllSnapshot()
    }
}
