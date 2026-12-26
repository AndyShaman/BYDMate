package com.bydmate.app.perf

import com.bydmate.app.data.local.HistoryImporter
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.CachingRuleDao
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.local.dao.PlaceDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.dao.UnattachedPointRange
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.historyImporter
import com.bydmate.app.data.nativestack.BatchMode
import com.bydmate.app.data.nativestack.BatchReadGate
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.ui.widget.quantizeTenths
import com.bydmate.app.ui.widget.quantizeWhole
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Wave1PerfTest {

    @Test
    fun `CachingRuleDao caches getEnabled and invalidates synchronously on every write`() = runTest {
        val delegate = mockk<RuleDao>(relaxed = true)
        val r1 = RuleEntity(id = 1L, name = "r1", triggers = "[]", actions = "[]", enabled = true)
        val r2 = RuleEntity(id = 2L, name = "r2", triggers = "[]", actions = "[]", enabled = true)
        coEvery { delegate.getEnabled() } returns listOf(r1)

        val cached = CachingRuleDao(delegate)
        assertEquals(listOf(r1), cached.getEnabled())
        assertEquals(listOf(r1), cached.getEnabled())
        coVerify(exactly = 1) { delegate.getEnabled() }

        coEvery { delegate.getEnabled() } returns listOf(r1, r2)
        cached.insert(r2)
        assertEquals(listOf(r1, r2), cached.getEnabled())
        coVerify(exactly = 2) { delegate.getEnabled() }

        cached.setEnabled(2L, false)
        coEvery { delegate.getEnabled() } returns listOf(r1)
        assertEquals(listOf(r1), cached.getEnabled())
        coVerify(exactly = 3) { delegate.getEnabled() }

        cached.updateLastTriggered(1L, 1234L)
        cached.getEnabled()
        coVerify(exactly = 4) { delegate.getEnabled() }

        cached.update(r1)
        cached.getEnabled()
        coVerify(exactly = 5) { delegate.getEnabled() }

        cached.delete(r1)
        cached.getEnabled()
        coVerify(exactly = 6) { delegate.getEnabled() }
    }

    @Test
    fun `PlaceRepository caches getAllSnapshot and invalidates on insert update delete`() = runTest {
        val placeDao = mockk<PlaceDao>(relaxed = true)
        val ruleDao = mockk<RuleDao>(relaxed = true)
        val home = PlaceEntity(id = 1L, name = "Home", lat = 53.9, lon = 27.5, radiusM = 100)
        coEvery { placeDao.getAllSnapshot() } returns listOf(home)

        val repo = PlaceRepository(placeDao, ruleDao)
        assertEquals(listOf(home), repo.getAllSnapshot())
        assertEquals(listOf(home), repo.getAllSnapshot())
        coVerify(exactly = 1) { placeDao.getAllSnapshot() }

        repo.insert(home)
        repo.getAllSnapshot()
        coVerify(exactly = 2) { placeDao.getAllSnapshot() }

        repo.update(home)
        repo.getAllSnapshot()
        coVerify(exactly = 3) { placeDao.getAllSnapshot() }

        repo.delete(home)
        repo.getAllSnapshot()
        coVerify(exactly = 4) { placeDao.getAllSnapshot() }
    }

    @Test
    fun `BatchReadGate retries validation after cooldown instead of staying OFF forever`() = runTest {
        val settings = SettingsRepository(FakeSettingsDao(), mockk<LocalePreferences>(relaxed = true))
        var nowMs = 1_000L
        val gate = BatchReadGate(settings, elapsedNow = { nowMs })

        repeat(BatchReadGate.UNAVAILABLE_SESSION_LIMIT) { gate.recordBatchUnavailable() }
        assertEquals(BatchMode.OFF, gate.mode())

        nowMs += BatchReadGate.UNAVAILABLE_RETRY_COOLDOWN_MS - 1L
        assertEquals(BatchMode.OFF, gate.mode())

        nowMs += 1L
        assertEquals(BatchMode.VALIDATING, gate.mode())
    }

    @Test
    fun `HistoryImporter attachGpsPoints skips all trip updates when no unattached points exist`() = runTest {
        val tripPointDao = mockk<TripPointDao>(relaxed = true)
        coEvery { tripPointDao.unattachedRange() } returns UnattachedPointRange(null, null)
        val tripRepository = mockk<TripRepository>(relaxed = true)
        val importer = historyImporter(tripPointDao = tripPointDao, tripRepository = tripRepository)

        importer.attachGpsPoints()

        coVerify(exactly = 0) { tripRepository.getAllTrips() }
        coVerify(exactly = 0) { tripPointDao.attachToTrip(any(), any(), any()) }
    }

    @Test
    fun `HistoryImporter attachGpsPoints only updates trips overlapping unattached timestamp range`() = runTest {
        val tripPointDao = mockk<TripPointDao>(relaxed = true)
        coEvery { tripPointDao.unattachedRange() } returns UnattachedPointRange(minTs = 2_000L, maxTs = 3_000L)
        coEvery { tripPointDao.attachToTrip(any(), any(), any()) } returns 1
        val trips = listOf(
            TripEntity(id = 1L, startTs = 100L, endTs = 1_000L),
            TripEntity(id = 2L, startTs = 1_500L, endTs = 2_500L),
            TripEntity(id = 3L, startTs = 4_000L, endTs = 5_000L),
        )
        val tripRepository = mockk<TripRepository>(relaxed = true)
        every { tripRepository.getAllTrips() } returns flowOf(trips)
        val importer = historyImporter(tripPointDao = tripPointDao, tripRepository = tripRepository)

        importer.attachGpsPoints()

        coVerify(exactly = 0) { tripPointDao.attachToTrip(1L, any(), any()) }
        coVerify(exactly = 1) { tripPointDao.attachToTrip(2L, 1_500L, 2_500L) }
        coVerify(exactly = 0) { tripPointDao.attachToTrip(3L, any(), any()) }
    }

    @Test
    fun `HistoryImporter runSync coalesces duplicate startup calls while manual runSync always runs`() = runTest {
        val tripPointDao = mockk<TripPointDao>(relaxed = true)
        coEvery { tripPointDao.unattachedRange() } returns null
        val importer = historyImporter(tripPointDao = tripPointDao)

        importer.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        val second = importer.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        assertEquals("skipped (recent sync)", second.details)
        coVerify(exactly = 1) { tripPointDao.unattachedRange() }

        // Manual runSync (minIntervalMs = 0L) is never skipped.
        importer.runSync()
        coVerify(exactly = 2) { tripPointDao.unattachedRange() }
    }

    @Test
    fun `HistoryImporter runSync does not throttle retry when the previous sync returned an error`() = runTest {
        val reader = mockk<com.bydmate.app.data.local.EnergyDataReader>(relaxed = true)
        io.mockk.every { reader.peekSourceChanged(any()) } throws IllegalStateException("storage not mounted")
        val tripPointDao = mockk<TripPointDao>(relaxed = true)
        coEvery { tripPointDao.unattachedRange() } returns null
        val importer = historyImporter(energyDataReader = reader, tripPointDao = tripPointDao)

        val first = importer.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        assertEquals(true, first.isError)

        // Second call within 30 s must NOT be skipped after an error.
        io.mockk.every { reader.peekSourceChanged(any()) } returns false
        val second = importer.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        assertEquals(false, second.isError)
        assertEquals("Без изменений", second.details)
    }

    @Test
    fun `SettingsRepository getTgBackupConfig always reads an atomic getMany snapshot from DAO`() = runTest {
        val dao = mockk<com.bydmate.app.data.local.dao.SettingsDao>(relaxed = true)
        coEvery { dao.getMany(any()) } returns listOf(
            com.bydmate.app.data.local.entity.SettingEntity(SettingsRepository.KEY_TG_BACKUP_TOKEN, "tok1"),
            com.bydmate.app.data.local.entity.SettingEntity(SettingsRepository.KEY_TG_BACKUP_CHAT_ID, "111"),
        )
        val repo = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
        repo.saveTgBackup("tok1", "bot1", 111L, "chat1")

        val cfg = repo.getTgBackupConfig()
        assertEquals("tok1", cfg.token)
        assertEquals(111L, cfg.chatId)
        coVerify(exactly = 1) { dao.getMany(any()) }
    }

    @Test
    fun `widget quantization rounds to display precision and rejects non-finite values`() {
        assertEquals(384.0, quantizeWhole(384.12)!!, 0.0)
        assertEquals(385.0, quantizeWhole(384.6)!!, 0.0)
        assertNull(quantizeWhole(Double.NaN))
        assertNull(quantizeWhole(Double.POSITIVE_INFINITY))

        assertEquals(18.4, quantizeTenths(18.41)!!, 0.0)
        assertEquals(18.5, quantizeTenths(18.46)!!, 0.0)
        assertNull(quantizeTenths(Double.NaN))
    }
}
