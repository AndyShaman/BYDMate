package com.bydmate.app.data.local

import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.kindMonitor
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.LastSessionRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.trips.TripEnergySource
import com.bydmate.app.data.trips.TripRecorder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class TripEnergySourceImportTest {

    @Suppress("LongParameterList") // test factory exposing the 6 collaborators under test
    private fun newImporter(
        energyDataReader: EnergyDataReader,
        tripRepository: TripRepository,
        tripDao: TripDao,
        settingsRepository: SettingsRepository,
        lastSessionRepository: LastSessionRepository,
        sohPercentProvider: suspend () -> Double? = { 95.0 },
    ) = HistoryImporter(
        context = mockk(relaxed = true),
        energyDataReader = energyDataReader,
        tripRepository = tripRepository,
        tripDao = tripDao,
        tripPointDao = mockk(relaxed = true),
        idleDrainDao = mockk(relaxed = true),
        settingsRepository = settingsRepository,
        lastSessionRepository = lastSessionRepository,
        tripTombstoneDao = mockk(relaxed = true),
        costCalculator = mockk(relaxed = true),
        odometerMarks = mockk(relaxed = true),
        vehicleKind = kindMonitor(),
        counterSnapshotDao = mockk(relaxed = true),
        counterSnapshotWriter = mockk(relaxed = true),
        lastStateDao = mockk(relaxed = true),
        sohPercentProvider = sohPercentProvider,
    )

    @Test fun `plausible energydata trip gets ENERGYDATA energySource`() = runTest {
        val energyDataReader = mockk<EnergyDataReader>(relaxed = true)
        val tripRepository = mockk<TripRepository>(relaxed = true)
        val tripDao = mockk<TripDao>(relaxed = true)
        val settingsRepository = mockk<SettingsRepository>(relaxed = true)
        val lastSessionRepository = mockk<LastSessionRepository>(relaxed = true)

        val record = BydTripRecord(
            id = 101L,
            startTimestamp = 1_700_000_000L,
            endTimestamp = 1_700_001_800L,
            duration = 1800L,
            tripKm = 30.0,
            electricityKwh = 5.4,
        )
        coEvery { energyDataReader.peekSourceChanged(any()) } returns true
        coEvery { energyDataReader.readTripsSince(any()) } returns listOf(record)
        coEvery { settingsRepository.getBatteryCapacity() } returns 80.6
        coEvery { tripDao.getByBydId(101L) } returns null
        coEvery { tripDao.getSameTripByTime(any(), any()) } returns null

        val inserted = slot<TripEntity>()
        newImporter(
            energyDataReader, tripRepository, tripDao, settingsRepository, lastSessionRepository,
        ).syncFromEnergyData()

        coVerify(exactly = 1) { tripRepository.insertTrip(capture(inserted)) }
        assertEquals(5.4, inserted.captured.kwhConsumed!!, 1e-9)
        assertEquals(TripEnergySource.ENERGYDATA, inserted.captured.energySource)
    }

    @Test fun `implausible energydata trip falls back to SOC times capacity times SoH and tags SOC_ESTIMATE`() = runTest {
        val energyDataReader = mockk<EnergyDataReader>(relaxed = true)
        val tripRepository = mockk<TripRepository>(relaxed = true)
        val tripDao = mockk<TripDao>(relaxed = true)
        val settingsRepository = mockk<SettingsRepository>(relaxed = true)
        val lastSessionRepository = mockk<LastSessionRepository>(relaxed = true)

        val record = BydTripRecord(
            id = 102L,
            startTimestamp = 1_700_000_000L,
            endTimestamp = 1_700_001_800L,
            duration = 1800L,
            tripKm = 38.2,
            electricityKwh = 54681.2,
        )
        coEvery { energyDataReader.peekSourceChanged(any()) } returns true
        coEvery { energyDataReader.readTripsSince(any()) } returns listOf(record)
        coEvery { settingsRepository.getBatteryCapacity() } returns 80.6
        coEvery { tripDao.getByBydId(102L) } returns null
        coEvery { tripDao.getSameTripByTime(any(), any()) } returns null
        every { lastSessionRepository.takeMatch(any()) } returns LastSessionRepository.Snapshot(
            startSoc = 90,
            endSoc = 80,
            startTs = 1_700_000_000_000L,
            endTs = 1_700_001_800_000L,
        )

        val inserted = slot<TripEntity>()
        newImporter(
            energyDataReader, tripRepository, tripDao, settingsRepository, lastSessionRepository,
            sohPercentProvider = { 95.0 },
        ).syncFromEnergyData()

        coVerify(exactly = 1) { tripRepository.insertTrip(capture(inserted)) }
        assertEquals(0.10 * 80.6 * 0.95, inserted.captured.kwhConsumed!!, 1e-9)
        assertEquals(TripEnergySource.SOC_ESTIMATE, inserted.captured.energySource)
    }

    @Test fun `TripRecorder tags BMS_COUNTER when totalElecConsumption delta is valid`() = runTest {
        val tripDao = mockk<TripDao>(relaxed = true)
        val lastState = mockk<LastStateDao>(relaxed = true)
        coEvery { lastState.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
        val energy = mockk<EnergyDataReader> { every { isAvailable() } returns false }
        val clock = mutableListOf(1_000L, 2_000L)
        val recorder = TripRecorder(
            tripDao = tripDao,
            lastStateDao = lastState,
            energyDataReader = energy,
            deadDetector = mockk(relaxed = true),
            batteryCapacityKwh = { 80.6 },
            now = { clock.removeAt(0) },
            sohPercentProvider = { 95.0 },
        )

        recorder.consume(diParsData(powerState = 2, soc = 90, mileage = 100.0, totalElecConsumption = 1000.0))
        recorder.consume(diParsData(powerState = 1, soc = 80, mileage = 120.0, totalElecConsumption = 1004.2))

        val captured = slot<TripEntity>()
        coVerify(exactly = 1) { tripDao.insert(capture(captured)) }
        assertEquals(4.2, captured.captured.kwhConsumed!!, 1e-9)
        assertEquals(TripEnergySource.BMS_COUNTER, captured.captured.energySource)
    }

    @Test fun `TripRecorder applies SoH on SOC fallback and tags SOC_ESTIMATE`() = runTest {
        val tripDao = mockk<TripDao>(relaxed = true)
        val lastState = mockk<LastStateDao>(relaxed = true)
        coEvery { lastState.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
        val energy = mockk<EnergyDataReader> { every { isAvailable() } returns false }
        val clock = mutableListOf(1_000L, 2_000L)
        val recorder = TripRecorder(
            tripDao = tripDao,
            lastStateDao = lastState,
            energyDataReader = energy,
            deadDetector = mockk(relaxed = true),
            batteryCapacityKwh = { 80.6 },
            now = { clock.removeAt(0) },
            sohPercentProvider = { 95.0 },
        )

        recorder.consume(diParsData(powerState = 2, soc = 90, mileage = 100.0, totalElecConsumption = null))
        recorder.consume(diParsData(powerState = 1, soc = 80, mileage = 120.0, totalElecConsumption = null))

        val captured = slot<TripEntity>()
        coVerify(exactly = 1) { tripDao.insert(capture(captured)) }
        assertEquals(0.10 * 80.6 * 0.95, captured.captured.kwhConsumed!!, 1e-9)
        assertEquals(TripEnergySource.SOC_ESTIMATE, captured.captured.energySource)
    }
}
