package com.bydmate.app.data.trips

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.EnergyDataDeadDetector
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.service.TrackingService
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Multi-leg session TRIP reset regression (F6):
 * Leg 1 lands before the reset; Leg 2 is in progress when the driver resets mid-drive;
 * after Leg 2 lands and the session ends, post-reset distance/energy (5 km / 1 kWh)
 * must survive instead of being wiped out by Leg 1's already-excluded 10 km / 2 kWh.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TripCounterMultiLegResetTest {

    private lateinit var db: AppDatabase
    private lateinit var settings: SettingsRepository

    private fun sessionFlow(name: String): MutableStateFlow<Any?> {
        @Suppress("UNCHECKED_CAST")
        return TrackingService::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(null) as MutableStateFlow<Any?>
    }

    private fun setSessionState(
        startedAt: Long?,
        distanceKm: Double?,
        kwhConsumed: Double?,
        wholeSession: Boolean,
    ) {
        sessionFlow("_sessionStartedAt").value = startedAt
        sessionFlow("_tripDistanceKm").value = distanceKm
        sessionFlow("_tripKwhConsumed").value = kwhConsumed
        sessionFlow("_liveWholeSession").value = wholeSession
    }

    private fun passiveRecorder(
        tripDao: TripDao,
        kind: () -> VehicleKind = { VehicleKind.UNKNOWN },
        now: () -> Long,
    ): TripRecorder {
        val energy = mockk<EnergyDataReader> { every { isAvailable() } returns true }
        val deadDetector = mockk<EnergyDataDeadDetector>(relaxed = true) { every { isDead() } returns false }
        return TripRecorder(
            tripDao = tripDao,
            lastStateDao = mockk<LastStateDao>(relaxed = true),
            energyDataReader = energy,
            deadDetector = deadDetector,
            batteryCapacityKwh = { 72.9 },
            now = now,
            kind = kind,
        )
    }

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        settings = SettingsRepository(FakeSettingsDao(), mockk<LocalePreferences>(relaxed = true))
        setSessionState(startedAt = null, distanceKm = null, kwhConsumed = null, wholeSession = true)
        sessionFlow("_lastData").value = null
    }

    @After
    fun tearDown() {
        setSessionState(startedAt = null, distanceKm = null, kwhConsumed = null, wholeSession = true)
        sessionFlow("_lastData").value = null
        db.close()
    }

    private suspend fun computeUi(
        resetState: TripResetState,
        liveKm: Double?,
        liveKwh: Double?,
        sessionStartedAt: Long?,
        nowMs: Long,
    ): TripCounterUi {
        val stats = db.tripDao().observeCounterStats(
            from = resetState.resetTs,
            sessionStart = sessionStartedAt ?: Long.MAX_VALUE,
        ).first()
        return TripCounterMath.compute(
            stats = stats,
            reset = resetState,
            liveKm = liveKm,
            liveKwh = liveKwh,
            sessionStartedAt = sessionStartedAt,
            liveWholeSession = sessionStartedAt != null,
            nowMs = nowMs,
            tariff = 0.2,
        )
    }

    @Test
    fun `mid-leg reset in a 2-leg session preserves post-reset distance and energy after session ends`() = runBlocking {
        val tripDao = db.tripDao()
        val sessionStart = 1_000L

        // 1-2. Session starts at 1_000L; Leg 1 (10 km, 2 kWh) lands in Room while session stays active.
        tripDao.insert(
            TripEntity(
                startTs = sessionStart,
                endTs = 2_000L,
                distanceKm = 10.0,
                kwhConsumed = 2.0,
                source = TripSource.NATIVE_POLLING,
            )
        )

        // 3. On Leg 2 after +5 km / +1 kWh (live 15 km / 3 kWh), driver hits TRIP 1 reset at now = 3_000L.
        setSessionState(startedAt = sessionStart, distanceKm = 15.0, kwhConsumed = 3.0, wholeSession = true)
        val resets = TripCounterResets(settings, tripDao)
        resets.reset(1, now = 3_000L)
        val resetState = resets.state(1).value!!

        // 4a. Right after reset (live = 15.0 km, 3.0 kWh): 0.0 km, 0.0 kWh.
        val uiRightAfterReset = computeUi(resetState, 15.0, 3.0, sessionStart, 3_000L)
        assertEquals(0.0, uiRightAfterReset.km, 0.001)
        assertEquals(0.0, uiRightAfterReset.kwh, 0.001)

        // 4b. After driving +5 km / +1 kWh more (live = 20.0 km, 4.0 kWh, Leg 2 not landed yet): 5.0 km, 1.0 kWh.
        val uiMidLeg2 = computeUi(resetState, 20.0, 4.0, sessionStart, 3_500L)
        assertEquals(5.0, uiMidLeg2.km, 0.001)
        assertEquals(1.0, uiMidLeg2.kwh, 0.001)

        // 5a. Leg 2 lands (start=2_000L, end=4_000L, 10 km, 2 kWh) while session is still active.
        tripDao.insert(
            TripEntity(
                startTs = 2_000L,
                endTs = 4_000L,
                distanceKm = 10.0,
                kwhConsumed = 2.0,
                source = TripSource.NATIVE_POLLING,
            )
        )
        val uiLeg2Active = computeUi(resetState, 20.0, 4.0, sessionStart, 4_000L)
        assertEquals(5.0, uiLeg2Active.km, 0.001)
        assertEquals(1.0, uiLeg2Active.kwh, 0.001)

        // 5b. After session ends (no live session): post-reset 5.0 km / 1.0 kWh must be preserved!
        val uiEnded = computeUi(resetState, null, null, null, 5_000L)
        assertEquals(5.0, uiEnded.km, 0.001)
        assertEquals(1.0, uiEnded.kwh, 0.001)
    }

    @Test
    fun `mid-leg reset after null-kWh Leg 1 excludes Leg 1 distance from consumption denominator`() = runBlocking {
        val tripDao = db.tripDao()
        val sessionStart = 1_000L

        tripDao.insert(
            TripEntity(
                startTs = sessionStart,
                endTs = 2_000L,
                distanceKm = 10.0,
                kwhConsumed = null,
                source = TripSource.NATIVE_POLLING,
            )
        )

        setSessionState(startedAt = sessionStart, distanceKm = 15.0, kwhConsumed = 3.0, wholeSession = true)
        val resets = TripCounterResets(settings, tripDao)
        resets.reset(1, now = 3_000L)
        val resetState = resets.state(1).value!!

        val ui = computeUi(resetState, 20.0, 4.0, sessionStart, 3_500L)
        assertEquals(5.0, ui.km, 0.001)
        assertEquals(1.0, ui.kwh, 0.001)
        assertEquals(5.0, ui.consumptionKm, 0.001)
        assertEquals(1.0, ui.consumptionKwh, 0.001)
        assertEquals(20.0, ui.avgConsumptionPer100!!, 0.001)
    }

    @Test
    fun `mid-leg reset after ACC pause preserves post-reset driving time before and after Leg 2 lands`() = runBlocking {
        val tripDao = db.tripDao()
        val sessionStart = 0L

        tripDao.insert(
            TripEntity(
                startTs = sessionStart,
                endTs = 600_000L,
                distanceKm = 10.0,
                kwhConsumed = 2.0,
                source = TripSource.NATIVE_POLLING,
            )
        )

        setSessionState(startedAt = sessionStart, distanceKm = 15.0, kwhConsumed = 3.0, wholeSession = true)
        val resets = TripCounterResets(settings, tripDao, openTripStartTs = { 1_200_000L })
        resets.reset(1, now = 1_500_000L)
        val resetState = resets.state(1).value!!

        val uiAtReset = computeUi(resetState, 15.0, 3.0, sessionStart, 1_500_000L)
        assertEquals(0L, uiAtReset.drivingMs)

        val uiMidLeg2 = computeUi(resetState, 18.0, 3.6, sessionStart, 1_680_000L)
        assertEquals(180_000L, uiMidLeg2.drivingMs)

        tripDao.insert(
            TripEntity(
                startTs = 1_200_000L,
                endTs = 1_800_000L,
                distanceKm = 10.0,
                kwhConsumed = 2.0,
                source = TripSource.NATIVE_POLLING,
            )
        )

        val uiLeg2Active = computeUi(resetState, 20.0, 4.0, sessionStart, 1_800_000L)
        assertEquals(300_000L, uiLeg2Active.drivingMs)

        val uiEnded = computeUi(resetState, null, null, null, 1_800_000L)
        assertEquals(300_000L, uiEnded.drivingMs)
    }

    @Test
    fun `mid-leg reset after null-kWh Leg 1 preserves Leg 2 energy after session ends`() = runBlocking {
        val tripDao = db.tripDao()
        val sessionStart = 1_000L
        var nowMs = sessionStart
        val recorder = passiveRecorder(tripDao) { nowMs }

        recorder.consume(diParsData(powerState = 2, soc = 80, mileage = 100.0, totalElecConsumption = 500.0))
        nowMs = 2_000L
        recorder.consume(diParsData(powerState = 1, soc = 78, mileage = 110.0, totalElecConsumption = 502.0))
        tripDao.insert(
            TripEntity(
                startTs = sessionStart,
                endTs = 2_000L,
                distanceKm = 10.0,
                kwhConsumed = null,
                source = TripSource.ENERGYDATA,
            )
        )
        recorder.consume(diParsData(powerState = 2, soc = 78, mileage = 110.0, totalElecConsumption = 502.0))
        nowMs = 3_000L
        val resetSnapshot = diParsData(powerState = 2, soc = 77, mileage = 115.0, totalElecConsumption = 503.0)
        recorder.consume(resetSnapshot)
        sessionFlow("_lastData").value = resetSnapshot

        setSessionState(startedAt = sessionStart, distanceKm = 15.0, kwhConsumed = 3.0, wholeSession = true)
        val resets = TripCounterResets(settings, tripDao, recorder)
        resets.reset(1, now = 3_000L)
        val resetState = resets.state(1).value!!

        // 1. Right after reset (liveKm = 15.0, liveKwh = 3.0): 0.0 km, 0.0 kWh.
        val uiRightAfterReset = computeUi(resetState, 15.0, 3.0, sessionStart, 3_000L)
        assertEquals(0.0, uiRightAfterReset.km, 0.001)
        assertEquals(0.0, uiRightAfterReset.kwh, 0.001)

        // 2. Mid-Leg 2 (liveKm = 20.0, liveKwh = 4.0): 5.0 km, 1.0 kWh, 20.0 kWh/100km.
        val uiMidLeg2 = computeUi(resetState, 20.0, 4.0, sessionStart, 3_500L)
        assertEquals(5.0, uiMidLeg2.km, 0.001)
        assertEquals(1.0, uiMidLeg2.kwh, 0.001)
        assertEquals(5.0, uiMidLeg2.consumptionKm, 0.001)
        assertEquals(1.0, uiMidLeg2.consumptionKwh, 0.001)
        assertEquals(20.0, uiMidLeg2.avgConsumptionPer100!!, 0.001)

        // 3. Leg 2 lands (startTs = 2_000L, endTs = 4_000L, 10 km, 2 kWh), session still active.
        tripDao.insert(
            TripEntity(
                startTs = 2_000L,
                endTs = 4_000L,
                distanceKm = 10.0,
                kwhConsumed = 2.0,
                source = TripSource.ENERGYDATA,
            )
        )
        val uiLeg2Active = computeUi(resetState, 20.0, 4.0, sessionStart, 4_000L)
        assertEquals(5.0, uiLeg2Active.km, 0.001)
        assertEquals(1.0, uiLeg2Active.kwh, 0.001)

        // 4. Session ends: 5.0 km / 1.0 kWh must be preserved (NOT 0.0).
        val uiEnded = computeUi(resetState, null, null, null, 5_000L)
        assertEquals(5.0, uiEnded.km, 0.001)
        assertEquals(1.0, uiEnded.kwh, 0.001)
    }

    @Test
    fun `passive energydata car tracks live leg across ACC pause for drivingMs reset`() = runBlocking {
        val tripDao = db.tripDao()
        val sessionStart = 0L
        var nowMs = sessionStart
        val recorder = passiveRecorder(tripDao) { nowMs }

        // Leg 1 DRIVE (0..600_000L), then ACC pause, Leg 1 lands in Room.
        recorder.consume(diParsData(powerState = 2, soc = 80, mileage = 100.0, totalElecConsumption = 500.0))
        nowMs = 600_000L
        recorder.consume(diParsData(powerState = 1, soc = 76, mileage = 110.0, totalElecConsumption = 502.0))
        tripDao.insert(
            TripEntity(
                startTs = sessionStart,
                endTs = 600_000L,
                distanceKm = 10.0,
                kwhConsumed = 2.0,
                source = TripSource.ENERGYDATA,
            )
        )

        // Leg 2 DRIVE starts at 1_200_000L; open stays null because energydata is active.
        nowMs = 1_200_000L
        recorder.consume(diParsData(powerState = 2, soc = 76, mileage = 110.0, totalElecConsumption = 502.0))
        assertNull(recorder.open)

        nowMs = 1_500_000L
        val atReset = diParsData(powerState = 2, soc = 75, mileage = 115.0, totalElecConsumption = 503.0)
        recorder.consume(atReset)
        sessionFlow("_lastData").value = atReset
        setSessionState(startedAt = sessionStart, distanceKm = 15.0, kwhConsumed = 3.0, wholeSession = true)

        val resets = TripCounterResets(settings, tripDao, recorder)
        resets.reset(1, now = 1_500_000L)
        val resetState = resets.state(1).value!!
        assertEquals(300_000L, resetState.corrMs)

        tripDao.insert(
            TripEntity(
                startTs = 1_200_000L,
                endTs = 1_800_000L,
                distanceKm = 10.0,
                kwhConsumed = 2.0,
                source = TripSource.ENERGYDATA,
            )
        )
        val uiEnded = computeUi(resetState, null, null, null, 1_800_000L)
        assertEquals(300_000L, uiEnded.drivingMs)
    }

    @Test
    fun singleLegEnergyDataRestartMidDriveKeepsFullSessionCorrection() = runBlocking {
        val tripDao = db.tripDao()
        val sessionStart = 0L
        var nowMs = 600_000L
        val recorder = passiveRecorder(tripDao) { nowMs }

        // Process restarts at minute 10 during a single continuous drive; fresh recorder opens liveLeg at 600_000L.
        recorder.consume(diParsData(powerState = 2, soc = 76, mileage = 110.0, totalElecConsumption = 502.0))
        assertNull(recorder.open)

        // At minute 15, driver resets TRIP 1 while sessionStartedAt=0L and liveWholeSession=true.
        nowMs = 900_000L
        val atReset = diParsData(powerState = 2, soc = 75, mileage = 115.0, totalElecConsumption = 503.0)
        recorder.consume(atReset)
        sessionFlow("_lastData").value = atReset
        setSessionState(startedAt = sessionStart, distanceKm = 15.0, kwhConsumed = 3.0, wholeSession = true)

        val resets = TripCounterResets(settings, tripDao, recorder)
        resets.reset(1, now = 900_000L)
        val resetState = resets.state(1).value!!
        assertEquals(900_000L, resetState.corrMs)
        assertEquals(3.0, resetState.corrKwh, 0.001)

        // Full 20-minute trip (0..1_200_000L, 20 km, 4 kWh) lands in Room and session ends.
        tripDao.insert(
            TripEntity(
                startTs = sessionStart,
                endTs = 1_200_000L,
                distanceKm = 20.0,
                kwhConsumed = 4.0,
                source = TripSource.ENERGYDATA,
            )
        )
        val uiEnded = computeUi(resetState, null, null, null, 1_200_000L)
        assertEquals(300_000L, uiEnded.drivingMs)
        assertEquals(1.0, uiEnded.kwh, 0.001)
    }

    @Test
    fun accThenFirstDriveLegResetPreservesPostResetDuration() = runBlocking {
        val tripDao = db.tripDao()
        val sessionStart = 0L
        var nowMs = sessionStart
        val recorder = passiveRecorder(tripDao) { nowMs }

        recorder.consume(diParsData(powerState = 1, soc = 80, mileage = 100.0, totalElecConsumption = 500.0))
        nowMs = 600_000L
        recorder.consume(diParsData(powerState = 2, soc = 80, mileage = 100.0, totalElecConsumption = 500.0))
        assertNull(recorder.open)

        nowMs = 900_000L
        val atReset = diParsData(powerState = 2, soc = 79, mileage = 105.0, totalElecConsumption = 501.0)
        recorder.consume(atReset)
        sessionFlow("_lastData").value = atReset
        setSessionState(startedAt = sessionStart, distanceKm = 5.0, kwhConsumed = 1.0, wholeSession = true)

        val resets = TripCounterResets(settings, tripDao, recorder)
        resets.reset(1, now = 900_000L)
        val resetState = resets.state(1).value!!
        assertEquals(300_000L, resetState.corrMs)

        tripDao.insert(
            TripEntity(
                startTs = 600_000L,
                endTs = 1_200_000L,
                distanceKm = 10.0,
                kwhConsumed = 2.0,
                source = TripSource.ENERGYDATA,
            )
        )
        val uiEnded = computeUi(resetState, null, null, null, 1_200_000L)
        assertEquals(300_000L, uiEnded.drivingMs)
    }

    @Test
    fun nullPowerStateColdTicksAfterRestartDoNotFakeAccToDriveEdge() = runBlocking {
        val tripDao = db.tripDao()
        val sessionStart = 0L
        var nowMs = 600_000L
        val recorder = passiveRecorder(tripDao) { nowMs }

        recorder.consume(diParsData(powerState = null, mileage = 110.0, totalElecConsumption = 502.0))
        nowMs = 601_000L
        recorder.consume(diParsData(powerState = null, mileage = 110.0, totalElecConsumption = 502.0))
        nowMs = 602_000L
        recorder.consume(diParsData(powerState = 2, mileage = 110.0, totalElecConsumption = 502.0))
        assertNull(recorder.open)

        nowMs = 900_000L
        val atReset = diParsData(powerState = 2, mileage = 115.0, totalElecConsumption = 503.0)
        recorder.consume(atReset)
        sessionFlow("_lastData").value = atReset
        setSessionState(startedAt = sessionStart, distanceKm = 15.0, kwhConsumed = 3.0, wholeSession = true)

        val resets = TripCounterResets(settings, tripDao, recorder)
        resets.reset(1, now = 900_000L)
        val resetState = resets.state(1).value!!
        assertEquals(900_000L, resetState.corrMs)
        assertEquals(3.0, resetState.corrKwh, 0.001)
    }

    @Test
    fun hybridMovingColdTickWithNullPowerStateDoesNotFakeAccToDriveEdge() = runBlocking {
        val tripDao = db.tripDao()
        val sessionStart = 0L
        var nowMs = 600_000L
        val recorder = passiveRecorder(tripDao, kind = { VehicleKind.HYBRID }) { nowMs }

        recorder.consume(
            diParsData(
                powerState = null,
                speed = 60,
                mileage = 110.0,
                totalElecConsumption = 502.0,
            ).copy(engineRpm = null)
        )
        nowMs = 602_000L
        recorder.consume(
            diParsData(
                powerState = 2,
                speed = 60,
                mileage = 110.1,
                totalElecConsumption = 502.0,
            )
        )
        assertNull(recorder.open)

        nowMs = 900_000L
        val atReset = diParsData(
            powerState = 2,
            speed = 60,
            mileage = 115.0,
            totalElecConsumption = 503.0,
        )
        recorder.consume(atReset)
        sessionFlow("_lastData").value = atReset
        setSessionState(startedAt = sessionStart, distanceKm = 15.0, kwhConsumed = 3.0, wholeSession = true)

        val resets = TripCounterResets(settings, tripDao, recorder)
        resets.reset(1, now = 900_000L)
        val resetState = resets.state(1).value!!
        assertEquals(900_000L, resetState.corrMs)
        assertEquals(3.0, resetState.corrKwh, 0.001)
    }
}
