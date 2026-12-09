package com.bydmate.app.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.DrivingUsageWindowEntity
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.usage.UsageDriveLifecycle
import com.bydmate.app.domain.usage.LastKnownPart
import com.bydmate.app.domain.usage.LastKnownRange
import com.bydmate.app.domain.usage.LearnedRate
import com.bydmate.app.domain.usage.RateBasis
import com.bydmate.app.domain.usage.RealRange
import com.bydmate.app.domain.usage.RealRangeEstimates
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.RealRangeStatus
import com.bydmate.app.domain.usage.SourceRates
import com.bydmate.app.domain.usage.TemperatureBand
import com.bydmate.app.domain.usage.initial
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class AdaptiveUsageRealRangeTest {
    private val pid = "00000000-0000-0000-0000-000000000001"
    private val drive = UsageDriveLifecycle("install").driveId(500)
    private lateinit var db: AppDatabase
    private lateinit var profiles: UsageProfileRepository
    private lateinit var store: RealRangeRatesStore
    private val ranges = mutableListOf<RealRange?>()
    private val ticks = Channel<Unit>(Channel.UNLIMITED)
    private var t = 1000L

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        profiles = UsageProfileRepository(db)
        store = RealRangeRatesStore(db)
    }

    @After fun tearDown() { db.close() }

    private suspend fun confirmedProfile() =
        profiles.save(UsageProfile(pid, "install", 1, true, 30, 83.0, 3, null, null, null, UsageConditions.AUTO))

    private fun rates(profileId: String = pid) =
        RealRangeRates.initial(profileId, RealRangeEstimates(80.0, 800.0), 30, 83.0, 3, 0)

    private fun TestScope.repo() = AdaptiveUsageRepository(db, profiles, { "install" }, { t }, { t + 100_000 }, backgroundScope,
        tick = { ticks.receive() }, rates = store, onRange = { ranges += it })

    private fun window(id: String, end: Long, km: Double, profileId: String = pid, completed: Boolean = false) = DrivingUsageWindowEntity(
        id = id, profileId = profileId, driveId = drive, source = "ELECTRIC", startTs = end - 30_000, endTs = end,
        startMonotonicMs = end - 30_000, endMonotonicMs = end, observationRunId = "run",
        distanceKm = km, observedMs = 600_000, lowKm = km, mediumKm = 0.0, highKm = 0.0, stationaryMs = 0, movingMs = 600_000,
        temperatureMs = 0, socStart = 80, socEnd = 74, minSoc = 74, maxSoc = 80, fuelLiters = 0.0,
        energyProvenance = "CONTINUOUS", qualityFlags = 0, policyVersion = 1, driveCompleted = completed)

    /** A non-passive frame; with no open leg it only feeds the live range inputs. */
    private suspend fun AdaptiveUsageRepository.frame(soc: Int, fuel: Int, outside: Int? = 15, ev: Int? = null, fuelKm: Int? = null) =
        sample(TimedSnapshot(diParsData(soc = soc, exteriorTemp = outside, chargeGunState = 1, powerState = 2)
            .copy(fuelPercent = fuel, evRangeKm = ev, fuelRangeKm = fuelKm), t, t + 100_000))

    /**
     * One timer tick of the running service: it publishes. The publish may wait on Room threads that
     * runCurrent does not cover, so take the repository lock once (retry) to wait for it to finish.
     */
    private suspend fun TestScope.tick(repo: AdaptiveUsageRepository) { ticks.send(Unit); runCurrent(); repo.retry() }

    @Test fun `closing a drive learns its completed windows`() = runTest {
        confirmedProfile(); store.update { rates() }
        val repo = repo()
        repo.startRun(); repo.openNative(500, 100_000)
        db.drivingUsageWindowDao().insert(window("w1", 50_000, 10.0))
        db.drivingUsageWindowDao().insert(window("w2", 90_000, 12.0))
        repo.closeDrive(500, 101_000)
        val learned = store.get()!!
        assertEquals(22.0, learned.electric.all.learnedKm, 1e-9)
        assertEquals(setOf("w1", "w2"), learned.learnedWindowIds)
        assertEquals(1, learned.learnedDrives)
        repo.stopRun()
    }

    @Test fun `the id guard stops a retried transaction from counting twice`() = runTest {
        store.update { rates() }
        db.drivingUsageWindowDao().insert(window("w1", 50_000, 10.0, completed = true))
        db.drivingUsageWindowDao().insert(window("w2", 90_000, 12.0, completed = true))
        learnFromCompletedDrive(db, store, pid, drive)
        val first = store.get()!!
        assertEquals(22.0, first.electric.all.learnedKm, 1e-9)
        learnFromCompletedDrive(db, store, pid, drive)
        val second = store.get()!!
        assertEquals(first.electric, second.electric)
        assertEquals(1, second.learnedDrives)
    }

    @Test fun `an injected failure rolls back the learner with the close`() = runTest {
        confirmedProfile(); store.update { rates() }
        val repo = repo()
        repo.startRun(); repo.openNative(500, 100_000)
        db.drivingUsageWindowDao().insert(window("w1", 50_000, 10.0))
        db.drivingUsageWindowDao().insert(window("w2", 90_000, 12.0))
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_rates BEFORE UPDATE ON settings WHEN NEW.key = 'real_range_rates_v1' BEGIN SELECT RAISE(ABORT, 'injected'); END")
        assertTrue(runCatching { repo.closeDrive(500, 101_000) }.isFailure)
        assertFalse(db.drivingUsageWindowDao().all().any { it.driveCompleted })
        assertEquals(0.0, store.get()!!.electric.all.learnedKm, 0.0)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_rates")
        repo.retry()
        assertTrue(db.drivingUsageWindowDao().all().all { it.driveCompleted })
        val learned = store.get()!!
        assertEquals(22.0, learned.electric.all.learnedKm, 1e-9)
        assertEquals(1, learned.learnedDrives)
        repo.stopRun()
    }

    @Test fun `windows of another profile do not teach`() = runTest {
        store.update { rates() }
        db.drivingUsageWindowDao().insert(window("other", 50_000, 10.0, profileId = "other-profile", completed = true))
        learnFromCompletedDrive(db, store, pid, drive)
        learnFromCompletedDrive(db, store, "other-profile", drive)
        assertEquals(rates(), store.get())

        store.update { rates("other-profile") }
        db.drivingUsageWindowDao().insert(window("mine", 90_000, 12.0, completed = true))
        learnFromCompletedDrive(db, store, pid, drive)
        assertEquals(rates("other-profile"), store.get())
    }

    @Test fun `a parked car without an open leg still publishes a live real range`() = runTest {
        confirmedProfile(); store.update { rates() }
        val repo = repo()
        repo.startRun()
        repo.frame(soc = 80, fuel = 50)
        tick(repo)
        val range = ranges.lastOrNull()
        assertEquals(RealRangeStatus.LIVE, range?.status)
        // (80 - 30) % at 70 % / 80 km.
        assertEquals(50.0 / (70.0 / 80.0), range!!.electric!!.km, 1e-9)
        repo.stopRun()
    }

    @Test fun `service start publishes the persisted last known range`() = runTest {
        confirmedProfile()
        store.update { rates().copy(lastKnown = LastKnownRange(LastKnownPart(40.0, 32.0, 48.0, true), LastKnownPart(600.0, 480.0, 720.0, true), 123L)) }
        val repo = repo()
        repo.startRun()
        val range = ranges.lastOrNull()
        assertEquals(RealRangeStatus.LAST_KNOWN, range?.status)
        assertEquals(640.0, range!!.combinedKm!!, 1e-9)
        assertEquals(123L, range.lastKnownAtWallMs)
        repo.stopRun()
    }

    @Test fun `last known is persisted at most once a minute and only when the rounded value changes`() = runTest {
        confirmedProfile(); store.update { rates() }
        val repo = repo()
        repo.startRun()
        assertNull(store.get()!!.lastKnown)
        t = 1_000; repo.frame(soc = 80, fuel = 50); tick(repo)
        val first = store.get()!!.lastKnown
        assertNotNull(first)
        assertEquals(101_000L, first!!.atWallMs)
        assertEquals(50.0 / (70.0 / 80.0), first.electric.km, 1e-9)
        // Rounded value changes, but less than a minute passed.
        t = 2_000; repo.frame(soc = 60, fuel = 50); tick(repo)
        assertEquals(first, store.get()!!.lastKnown)
        // A minute passed, but the rounded value is the persisted one.
        // Later frames come more than a minute after the earlier ones, so no publish can use stale inputs.
        t = 70_000; repo.frame(soc = 80, fuel = 50); tick(repo)
        assertEquals(first, store.get()!!.lastKnown)
        // A minute passed and the rounded value changed.
        t = 71_000; repo.frame(soc = 60, fuel = 50); tick(repo)
        val second = store.get()!!.lastKnown!!
        assertEquals(171_000L, second.atWallMs)
        assertEquals(30.0 / (70.0 / 80.0), second.electric.km, 1e-9)
        repo.stopRun()
    }

    @Test fun `petrol car full keeps the maximum seen at 97 percent or more`() = runTest {
        confirmedProfile(); store.update { rates() }
        val repo = repo()
        repo.startRun()
        repo.frame(soc = 100, fuel = 98, ev = 80, fuelKm = 700); tick(repo)
        assertEquals(80, store.get()!!.carFull.evFullKm); assertEquals(700, store.get()!!.carFull.fuelFullKm)
        t += 1_000; repo.frame(soc = 100, fuel = 99, ev = 75, fuelKm = 650); tick(repo)
        assertEquals(75, store.get()!!.carFull.evFullKm); assertEquals(700, store.get()!!.carFull.fuelFullKm)
        t += 1_000; repo.frame(soc = 90, fuel = 96, ev = 60, fuelKm = 900); tick(repo)
        assertEquals(75, store.get()!!.carFull.evFullKm); assertEquals(700, store.get()!!.carFull.fuelFullKm)
        t += 1_000; repo.frame(soc = 100, fuel = 97, ev = 75, fuelKm = 750); tick(repo)
        assertEquals(75, store.get()!!.carFull.evFullKm); assertEquals(750, store.get()!!.carFull.fuelFullKm)
        repo.stopRun()
    }

    @Test fun `an out-of-range outside temperature falls back to all temperatures`() = runTest {
        confirmedProfile()
        val base = rates()
        val warm = LearnedRate(0.5, 0.0, 40.0, 3, 0)
        store.update { base.copy(electric = SourceRates(base.electric.all, mapOf(TemperatureBand.ABOVE_20 to warm))) }
        val repo = repo()
        repo.startRun()
        repo.frame(soc = 80, fuel = 50, outside = 25); tick(repo)
        assertEquals(RateBasis.BAND, ranges.lastOrNull()?.electric?.basis)
        assertEquals(TemperatureBand.ABOVE_20, ranges.last()!!.band)
        t += 1_000; repo.frame(soc = 80, fuel = 50, outside = 100); tick(repo)
        assertEquals(RealRangeStatus.LIVE, ranges.last()!!.status)
        assertEquals(RateBasis.ALL_TEMPERATURES, ranges.last()!!.electric!!.basis)
        assertNull(ranges.last()!!.band)
        repo.stopRun()
    }

    @Test fun `a failing rates write does not break sampling`() = runTest {
        confirmedProfile()
        db.settingsDao().set(SettingEntity(RealRangeRatesStore.KEY, "{not json"))
        val repo = repo()
        repo.startRun()
        repo.frame(soc = 80, fuel = 50); tick(repo)
        assertEquals(RealRangeStatus.LIVE, ranges.lastOrNull()?.status)
        repo.stopRun()

        // A valid row whose every write is rejected.
        store.update { rates() }
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_rates BEFORE UPDATE ON settings WHEN NEW.key = 'real_range_rates_v1' BEGIN SELECT RAISE(ABORT, 'injected'); END")
        ranges.clear()
        t += 1_000
        repo.startRun()
        repo.frame(soc = 100, fuel = 98, ev = 80, fuelKm = 700); tick(repo)
        assertEquals(RealRangeStatus.LIVE, ranges.lastOrNull()?.status)
        t += 1_000; repo.frame(soc = 90, fuel = 98); tick(repo)
        assertEquals(RealRangeStatus.LIVE, ranges.last()!!.status)
        repo.stopRun()
        assertNull(store.get()!!.lastKnown)
    }
}
