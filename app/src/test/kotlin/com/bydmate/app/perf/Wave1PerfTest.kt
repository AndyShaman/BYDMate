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
import kotlinx.coroutines.launch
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
        coEvery { tripPointDao.getUnattachedTimestamps() } returns listOf(2_000L, 2_250L, 3_000L)
        coEvery { tripPointDao.attachToTrip(any(), any(), any()) } returns 1
        val windows = listOf(
            com.bydmate.app.data.local.dao.TripWindow(id = 2L, startTs = 1_500L, endTs = 2_500L),
        )
        val tripRepository = mockk<TripRepository>(relaxed = true)
        coEvery { tripRepository.getTripWindowsInRange(2_000L, 3_000L) } returns windows
        coEvery { tripRepository.runInTransaction(any<suspend () -> Unit>()) } coAnswers {
            firstArg<suspend () -> Unit>().invoke()
        }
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
    fun `HistoryImporter does not coalesce startup sync when energydata changed`() = runTest {
        val reader = mockk<com.bydmate.app.data.local.EnergyDataReader>(relaxed = true)
        var sourceChanged = false
        every { reader.peekSourceChanged(any()) } answers { sourceChanged }
        val tripPointDao = mockk<TripPointDao>(relaxed = true)
        coEvery { tripPointDao.unattachedRange() } returns null
        val importer = historyImporter(energyDataReader = reader, tripPointDao = tripPointDao)

        importer.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        sourceChanged = true
        val second = importer.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)

        assertEquals(false, second.details == "skipped (recent sync)")
        // The first sync checks inside syncFromEnergyData; the changed second sync checks once
        // before the coalesce decision and once again inside syncFromEnergyData.
        io.mockk.verify(exactly = 3) { reader.peekSourceChanged(any()) }
        coVerify(exactly = 2) { tripPointDao.unattachedRange() }
    }

    @Test
    fun `HistoryImporter runSync resets throttle after an error following a prior success or GPS failure`() = runTest {
        val reader = mockk<com.bydmate.app.data.local.EnergyDataReader>(relaxed = true)
        io.mockk.every { reader.peekSourceChanged(any()) } returns false
        val tripPointDao = mockk<TripPointDao>(relaxed = true)
        coEvery { tripPointDao.unattachedRange() } returns null
        val importer = historyImporter(energyDataReader = reader, tripPointDao = tripPointDao)

        // 1) Initial sync succeeds -> sets recent-sync watermark.
        val ok1 = importer.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        assertEquals(false, ok1.isError)

        // 2) Manual sync hits a read error -> must clear the recent-sync watermark.
        io.mockk.every { reader.peekSourceChanged(any()) } throws IllegalStateException("storage vanished")
        val err = importer.runSync()
        assertEquals(true, err.isError)

        // 3) Next startup-throttled sync within 30 s must NOT be skipped.
        io.mockk.every { reader.peekSourceChanged(any()) } returns false
        val recovered = importer.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        assertEquals(false, recovered.isError)
        assertEquals("Без изменений", recovered.details)

        // 4) If GPS attach fails on a manual run, next throttled sync must NOT skip either.
        coEvery { tripPointDao.unattachedRange() } throws IllegalStateException("db busy")
        importer.runSync()
        coEvery { tripPointDao.unattachedRange() } returns null
        val afterGpsErr = importer.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        assertEquals("Без изменений", afterGpsErr.details)

        // 5) If a step inside runSync throws an uncaught exception after a prior success,
        //    the prior success watermark must already be cleared so the next startup sync retries.
        val throwingSettings = mockk<SettingsRepository>(relaxed = true)
        coEvery { throwingSettings.isIdleDrainV2CleanupDone() } returns true
        val throwingImporter = historyImporter(
            energyDataReader = reader,
            tripPointDao = tripPointDao,
            settingsRepository = throwingSettings,
        )
        throwingImporter.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        coEvery { throwingSettings.isIdleDrainV2CleanupDone() } throws IllegalStateException("prefs boom")
        runCatching { throwingImporter.runSync() }
        coEvery { throwingSettings.isIdleDrainV2CleanupDone() } returns true
        val afterThrow = throwingImporter.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        assertEquals("Без изменений", afterThrow.details)

        // 6) Caught failure inside calculateMissingCosts() must not mark sync as completed.
        val failingTripDao = mockk<com.bydmate.app.data.local.dao.TripDao>(relaxed = true)
        coEvery { failingTripDao.getTripsWithoutCost() } throws IllegalStateException("cost query failed")
        val costFailImporter = historyImporter(
            energyDataReader = reader,
            tripPointDao = tripPointDao,
            tripDao = failingTripDao,
        )
        costFailImporter.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        coEvery { failingTripDao.getTripsWithoutCost() } returns emptyList()
        val afterCostFail = costFailImporter.runSync(minIntervalMs = HistoryImporter.STARTUP_SYNC_COALESCE_MS)
        assertEquals("Без изменений", afterCostFail.details)
    }

    @Test
    fun `OdometerConsumptionBuffer keeps in-memory window consistent when caller cancels mid-insert`() = runTest {
        val inserted = mutableListOf<com.bydmate.app.data.local.entity.OdometerSampleEntity>()
        val dao = mockk<com.bydmate.app.data.local.dao.OdometerSampleDao>(relaxed = true)
        coEvery { dao.windowFrom(any()) } answers { inserted.toList() }
        coEvery { dao.insert(any()) } answers {
            inserted += firstArg<com.bydmate.app.data.local.entity.OdometerSampleEntity>()
            inserted.size.toLong()
        }
        val buffer = com.bydmate.app.domain.calculator.OdometerConsumptionBuffer(dao) { 18.0 }
        buffer.onSample(mileage = 100.0, totalElec = 50.0, socPercent = 80, sessionId = 1L)

        val secondEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseSecond = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { dao.insert(any()) } coAnswers {
            val row = firstArg<com.bydmate.app.data.local.entity.OdometerSampleEntity>()
            secondEntered.complete(Unit)
            releaseSecond.await()
            inserted += row
            inserted.size.toLong()
        }
        val job = launch { buffer.onSample(mileage = 105.0, totalElec = 51.0, socPercent = 79, sessionId = 1L) }
        secondEntered.await()
        job.cancel()
        releaseSecond.complete(Unit)
        job.join()

        assertEquals(2, buffer.status().rowCount)
        assertEquals(105.0, buffer.status().newestMileageKm!!, 0.001)
    }

    @Test
    fun `SettingsRepository getTgBackupConfig always reads an atomic getMany snapshot from DAO over cache`() = runTest {
        val dao = mockk<com.bydmate.app.data.local.dao.SettingsDao>(relaxed = true)
        val repo = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
        // Seed in-memory cache with older values.
        repo.saveTgBackup("staleTok", "botOld", 999L, "chatOld")
        // DAO returns newer atomic pair.
        coEvery { dao.getMany(any()) } returns listOf(
            com.bydmate.app.data.local.entity.SettingEntity(SettingsRepository.KEY_TG_BACKUP_TOKEN, "freshTok"),
            com.bydmate.app.data.local.entity.SettingEntity(SettingsRepository.KEY_TG_BACKUP_CHAT_ID, "222"),
        )

        val cfg = repo.getTgBackupConfig()
        assertEquals("freshTok", cfg.token)
        assertEquals(222L, cfg.chatId)
        coVerify(exactly = 1) { dao.getMany(any()) }
    }

    @Test
    fun `SettingsRepository and PlaceRepository keep cache consistent when caller is cancelled mid-write`() = runTest {
        val daoEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseDao = kotlinx.coroutines.CompletableDeferred<Unit>()
        val settingsDao = mockk<com.bydmate.app.data.local.dao.SettingsDao>(relaxed = true)
        coEvery { settingsDao.get("gps_share") } returns "true"
        coEvery { settingsDao.set(any()) } coAnswers {
            daoEntered.complete(Unit)
            releaseDao.await()
        }
        val repo = SettingsRepository(settingsDao, mockk<LocalePreferences>(relaxed = true))
        assertEquals("true", repo.getString("gps_share", "false"))

        val writeJob = launch { repo.setString("gps_share", "false") }
        daoEntered.await()
        writeJob.cancel()
        releaseDao.complete(Unit)
        writeJob.join()
        assertEquals("cache must update even if caller cancelled mid-write", "false", repo.getString("gps_share", "true"))

        val placeEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releasePlace = kotlinx.coroutines.CompletableDeferred<Unit>()
        val p1 = PlaceEntity(id = 1L, name = "Home", lat = 53.9, lon = 27.5, radiusM = 100)
        val p2 = PlaceEntity(id = 2L, name = "Work", lat = 53.8, lon = 27.6, radiusM = 100)
        val placeDao = mockk<PlaceDao>(relaxed = true)
        coEvery { placeDao.getAllSnapshot() } returns listOf(p1)
        coEvery { placeDao.insert(p2) } coAnswers {
            placeEntered.complete(Unit)
            releasePlace.await()
            2L
        }
        val placeRepo = PlaceRepository(placeDao, mockk(relaxed = true))
        assertEquals(listOf(p1), placeRepo.getAllSnapshot())

        val placeJob = launch { placeRepo.insert(p2) }
        placeEntered.await()
        placeJob.cancel()
        coEvery { placeDao.getAllSnapshot() } returns listOf(p1, p2)
        releasePlace.complete(Unit)
        placeJob.join()
        assertEquals(listOf(p1, p2), placeRepo.getAllSnapshot())
    }

    @Test
    fun `WidgetController applyVisibleSnapshot preserves raw 12V thresholds and 0_1 range precision`() {
        val baseLook = com.bydmate.app.ui.widget.WidgetLook(
            com.bydmate.app.ui.widget.WidgetTheme.CLASSIC,
            com.bydmate.app.ui.widget.WidgetTheme.CLASSIC.defaultAlpha,
        )
        val snapCrit = com.bydmate.app.ui.widget.WidgetSnapshot(
            data = com.bydmate.app.data.remote.diParsData(soc = 80, voltage12v = 11.96),
            range = 384.64,
            sessionStartedAt = null,
            tripDistanceKm = 12.34,
            consumption = com.bydmate.app.domain.calculator.ConsumptionState(
                displayValue = null,
                trend = com.bydmate.app.domain.calculator.Trend.NONE,
            ),
            look = baseLook,
            scale = 1.0f,
            hideOverlay = null,
        )
        com.bydmate.app.ui.widget.WidgetController.applyVisibleSnapshot(snapCrit)
        assertEquals(
            "11.96 V must remain CRIT (not rounded to 12.0 WARN)",
            com.bydmate.app.ui.widget.Status.CRIT,
            com.bydmate.app.ui.widget.widgetStatus(soc = 80, v12 = com.bydmate.app.ui.widget.WidgetController.voltsState.value),
        )
        assertEquals(384.6, com.bydmate.app.ui.widget.WidgetController.rangeState.value!!, 0.0001)

        val snapWarn = snapCrit.copy(data = com.bydmate.app.data.remote.diParsData(soc = 80, voltage12v = 12.46))
        com.bydmate.app.ui.widget.WidgetController.applyVisibleSnapshot(snapWarn)
        assertEquals(
            "12.46 V must remain WARN (not rounded to 12.5 OK)",
            com.bydmate.app.ui.widget.Status.WARN,
            com.bydmate.app.ui.widget.widgetStatus(soc = 80, v12 = com.bydmate.app.ui.widget.WidgetController.voltsState.value),
        )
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
