package com.bydmate.app.data.trips

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.EnergyDataDeadDetector
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.LastStateEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.TripRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Both TripRecorder save paths (close on ignition OFF and reconcileColdStart on stale recovery)
 * invoke onTripSaved so TripRepository caches reflect new trips immediately without waiting 60s (F7).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TripRecorderCacheInvalidationTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: TripRepository
    private var clockMs: Long = 10_000_000L

    private val energyUnavailable: EnergyDataReader =
        mockk { every { isAvailable() } returns false }

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        clockMs = 10_000_000L
        repo = TripRepository(
            tripDao = db.tripDao(),
            tripPointDao = db.tripPointDao(),
            tripTombstoneDao = db.tripTombstoneDao(),
            db = db,
            nowMs = { clockMs },
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun seedWarmBaselineTrips() {
        for (i in 0 until 6) {
            val ts = 1_000_000L + i * 20_000L
            repo.insertTrip(
                TripEntity(
                    startTs = ts,
                    endTs = ts + 10_000L,
                    distanceKm = 20.0,
                    kwhConsumed = 6.0, // 30 kWh/100km, 10% SOC => 60 kWh calibrated (above 57 kWh floor)
                    socStart = 80,
                    socEnd = 70,
                    exteriorTemp = 20,
                    energySource = TripEnergySource.BMS_COUNTER,
                )
            )
        }
    }

    @Test
    fun `close on ignition OFF invokes onTripSaved and invalidates TripRepository caches immediately`() = runBlocking {
        seedWarmBaselineTrips()
        val initialCap = repo.getEffectiveCapacityKwh(80.0, sohPercent = 95.0)
        val initialSeasonal = repo.getSeasonalGrossHistoricalAvg(exteriorTempC = 20)
        val initialWeighted = repo.getWeightedHistoricalAvg()
        val initialEma = repo.getEmaConsumption()

        var savedCallbacks = 0
        var recorderNow = 5_000_000L
        val recorder = TripRecorder(
            tripDao = db.tripDao(),
            lastStateDao = db.lastStateDao(),
            energyDataReader = energyUnavailable,
            deadDetector = mockk<EnergyDataDeadDetector>(relaxed = true),
            batteryCapacityKwh = { 80.0 },
            now = { recorderNow },
            onTripSaved = {
                savedCallbacks++
                repo.invalidateCaches()
            },
        )

        recorder.consume(
            diParsData(
                powerState = 2,
                soc = 80,
                mileage = 100.0,
                totalElecConsumption = 500.0,
                exteriorTemp = 20,
            )
        )
        recorderNow = 5_010_000L
        // High energy draw (10 kWh over 20 km = 50 kWh/100km, 10% SOC => 100 kWh implied) shifts all metrics.
        recorder.consume(
            diParsData(
                powerState = 1,
                soc = 70,
                mileage = 120.0,
                totalElecConsumption = 510.0,
                exteriorTemp = 20,
            )
        )

        assertEquals(1, savedCallbacks)
        // Same clockMs (within 60s TTL): caches must already reflect the newly saved trip.
        val updatedCap = repo.getEffectiveCapacityKwh(80.0, sohPercent = 95.0)
        val updatedSeasonal = repo.getSeasonalGrossHistoricalAvg(exteriorTempC = 20)
        val updatedWeighted = repo.getWeightedHistoricalAvg()
        val updatedEma = repo.getEmaConsumption()
        assertTrue("effective capacity must reflect new trip (was $initialCap, got $updatedCap)", updatedCap > initialCap + 1.0)
        assertTrue("seasonal avg must reflect new trip (was $initialSeasonal, got $updatedSeasonal)", updatedSeasonal > initialSeasonal + 1.0)
        assertTrue("weighted avg must reflect new trip (was $initialWeighted, got $updatedWeighted)", updatedWeighted > initialWeighted + 1.0)
        assertTrue("EMA consumption must reflect new trip (was $initialEma, got $updatedEma)", updatedEma > initialEma + 1.0)
    }

    @Test
    fun `reconcileColdStart invokes onTripSaved and invalidates TripRepository caches immediately`() = runBlocking {
        seedWarmBaselineTrips()
        val initialCap = repo.getEffectiveCapacityKwh(80.0, sohPercent = 95.0)
        val initialSeasonal = repo.getSeasonalGrossHistoricalAvg(exteriorTempC = 20)
        val initialWeighted = repo.getWeightedHistoricalAvg()
        val initialEma = repo.getEmaConsumption()

        db.lastStateDao().upsert(
            LastStateEntity(
                id = 1,
                ts = 5_000_000L,
                soc = 70,
                mileage = 120.0,
                totalElec = 510.0,
                openTripId = 1L,
                tripStartTs = 4_990_000L,
                tripStartSoc = 80,
                tripStartMileage = 100.0,
                tripStartTotalElec = 500.0,
                tripStartExteriorTemp = 20,
            )
        )

        var savedCallbacks = 0
        val recorder = TripRecorder(
            tripDao = db.tripDao(),
            lastStateDao = db.lastStateDao(),
            energyDataReader = energyUnavailable,
            deadDetector = mockk<EnergyDataDeadDetector>(relaxed = true),
            batteryCapacityKwh = { 80.0 },
            now = { 5_000_000L + 10 * 60_000L },
            onTripSaved = {
                savedCallbacks++
                repo.invalidateCaches()
            },
        )

        recorder.reconcileColdStart()

        assertEquals(1, savedCallbacks)
        // Same clockMs (within 60s TTL): caches must already reflect the cold-start recovered trip.
        val updatedCap = repo.getEffectiveCapacityKwh(80.0, sohPercent = 95.0)
        val updatedSeasonal = repo.getSeasonalGrossHistoricalAvg(exteriorTempC = 20)
        val updatedWeighted = repo.getWeightedHistoricalAvg()
        val updatedEma = repo.getEmaConsumption()
        assertTrue("effective capacity must reflect recovered trip (was $initialCap, got $updatedCap)", updatedCap > initialCap + 1.0)
        assertTrue("seasonal avg must reflect recovered trip (was $initialSeasonal, got $updatedSeasonal)", updatedSeasonal > initialSeasonal + 1.0)
        assertTrue("weighted avg must reflect recovered trip (was $initialWeighted, got $updatedWeighted)", updatedWeighted > initialWeighted + 1.0)
        assertTrue("EMA consumption must reflect recovered trip (was $initialEma, got $updatedEma)", updatedEma > initialEma + 1.0)
    }
}
