package com.bydmate.app.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripTombstoneEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.kindMonitor
import com.bydmate.app.data.repository.LastSessionRepository
import com.bydmate.app.data.repository.OdometerMarks
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.domain.cost.CostCalculator
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX03HistoryImporterPerfParityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var settings: SettingsRepository
    private lateinit var tripRepo: TripRepository
    private lateinit var energyReader: EnergyDataReader

    private val nowSec = System.currentTimeMillis() / 1000L
    private val baseSec = nowSec - 60L * 86_400L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("energydata_sync", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("last_session_soc", Context.MODE_PRIVATE).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        settings = SettingsRepository(db.settingsDao(), LocalePreferences(context))
        tripRepo = TripRepository(db.tripDao(), db.tripPointDao(), db.tripTombstoneDao(), db)
        energyReader = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun importer(
        reader: EnergyDataReader = energyReader,
        tripDao: TripDao = db.tripDao(),
        repo: TripRepository = tripRepo,
        lastSession: LastSessionRepository = LastSessionRepository(context),
        odoMarks: OdometerMarks = OdometerMarks(context),
    ): HistoryImporter =
        HistoryImporter(
            context = context,
            energyDataReader = reader,
            tripRepository = repo,
            tripDao = tripDao,
            tripPointDao = db.tripPointDao(),
            idleDrainDao = db.idleDrainDao(),
            settingsRepository = settings,
            lastSessionRepository = lastSession,
            tripTombstoneDao = db.tripTombstoneDao(),
            costCalculator = CostCalculator(db.tariffPeriodDao(), db.chargeDao(), db.tripDao(), settings, db),
            odometerMarks = odoMarks,
            vehicleKind = kindMonitor(VehicleKind.EV),
            counterSnapshotDao = db.counterSnapshotDao(),
            counterSnapshotWriter = mockk(relaxed = true),
            lastStateDao = db.lastStateDao(),
            appDatabase = db,
        )

    private fun rec(id: Long, startSec: Long, kwh: Double = 3.0) = BydTripRecord(
        id = id,
        startTimestamp = startSec,
        endTimestamp = startSec + 1200L,
        duration = 1200L,
        tripKm = 18.0,
        electricityKwh = kwh,
    )

    private fun writeEnergyDb(dir: File, records: List<BydTripRecord>): File {
        val dbFile = File(dir, "EC_database.db")
        if (dbFile.exists()) dbFile.delete()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sdb ->
            sdb.execSQL(
                """CREATE TABLE EnergyConsumption (
                    _id INTEGER PRIMARY KEY,
                    start_timestamp INTEGER,
                    end_timestamp INTEGER,
                    duration INTEGER,
                    trip REAL,
                    electricity REAL,
                    is_deleted INTEGER DEFAULT 0
                )"""
            )
            for (r in records) {
                sdb.execSQL(
                    "INSERT INTO EnergyConsumption (_id, start_timestamp, end_timestamp, duration, trip, electricity, is_deleted) " +
                        "VALUES (?, ?, ?, ?, ?, ?, 0)",
                    arrayOf<Any>(r.id, r.startTimestamp, r.endTimestamp, r.duration, r.tripKm, r.electricityKwh),
                )
            }
        }
        return dbFile
    }

    private fun realReader(dir: File, copyCount: AtomicInteger): EnergyDataReader =
        object : EnergyDataReader(context) {
            override fun energyDataDir(): File = dir
            override fun copyToLocal(source: File): File {
                copyCount.incrementAndGet()
                return super.copyToLocal(source)
            }
        }

    @Test
    fun `steady-state fast path copies DB once and skips full Room scan once prefix digest is verified`() = runBlocking {
        val dir = tmp.newFolder("energy_steady")
        val initial = (1L..50L).map { rec(it, baseSec + it * 3600L) }
        writeEnergyDb(dir, initial)

        val copyCount = AtomicInteger(0)
        val spyDao = spyk(db.tripDao())
        val spyRepo = TripRepository(spyDao, db.tripPointDao(), db.tripTombstoneDao(), db)
        val reader = realReader(dir, copyCount)

        // Sync 1 imports initial 50 rows and primes prefix digest
        val first = importer(reader = reader, tripDao = spyDao, repo = spyRepo).syncFromEnergyData()
        assertEquals(50, first.trips)
        assertNotNull(reader.loadPrefixDigest(context))

        // Append row 51 and force peekSourceChanged (new file size / mtime)
        val updated = initial + rec(51L, baseSec + 51L * 3600L)
        writeEnergyDb(dir, updated).setLastModified(System.currentTimeMillis() + 5_000L)

        io.mockk.clearMocks(spyDao, answers = false, recordedCalls = true)
        copyCount.set(0)
        val second = importer(reader = reader, tripDao = spyDao, repo = spyRepo).syncFromEnergyData()

        assertEquals(1, second.trips)
        assertFalse(settings.isEnergyIdsRecycled())
        assertEquals("Steady-state sync must open/copy BYD DB exactly once", 1, copyCount.get())
        coVerify(exactly = 0) { spyDao.getLinkedTripsProjection() }
        assertEquals(51, db.tripDao().getCount())
    }

    @Test
    fun `interior recycled ID inside monotonic count-max-min range is caught by prefix digest`() = runBlocking {
        val dir = tmp.newFolder("energy_interior_recycle")
        val t1 = baseSec + 10L * 3600L
        val t2 = baseSec + 11L * 3600L
        val t3 = baseSec + 12L * 3600L
        val initial = listOf(rec(1L, t1), rec(2L, t2), rec(3L, t3))
        writeEnergyDb(dir, initial)

        val copyCount = AtomicInteger(0)
        val reader = realReader(dir, copyCount)

        // Sync 1 imports IDs 1, 2, 3 and stores prefix digest at watermark = t3
        val first = importer(reader = reader).syncFromEnergyData()
        assertEquals(3, first.trips)
        assertFalse(settings.isEnergyIdsRecycled())

        // Source mutates interior ID 2 (11:00 -> 11:30, still <= watermark) AND adds ID 4 at 13:00:
        // count grows (3->4), maxId grows (3->4), minStartTimestamp stays at t1.
        val t2Recycled = t2 + 1800L
        val t4 = baseSec + 13L * 3600L
        val mutated = listOf(rec(1L, t1), rec(2L, t2Recycled, kwh = 4.5), rec(3L, t3), rec(4L, t4, kwh = 5.5))
        writeEnergyDb(dir, mutated).setLastModified(System.currentTimeMillis() + 10_000L)

        copyCount.set(0)
        val second = importer(reader = reader).syncFromEnergyData()

        assertEquals("Single DB copy even on fallback to full scan", 1, copyCount.get())
        assertTrue("Interior ID recycling must trigger #348 detection", settings.isEnergyIdsRecycled())
        assertEquals("Both recycled ID 2 and new ID 4 must be imported", 2, second.trips)
        val all = db.tripDao().getAllSnapshot()
        assertEquals(5, all.size)
        assertTrue(all.any { it.bydId == 2L && it.startTs == t2Recycled * 1000L && it.kwhConsumed == 4.5 })
        assertTrue(all.any { it.bydId == 4L && it.startTs == t4 * 1000L && it.kwhConsumed == 5.5 })
        assertTrue("Old trip from before recycling must stay unlinked", all.any { it.bydId == null && it.startTs == t2 * 1000L })
    }

    @Test
    fun `fast path falls back and catches #348 when MAX(_id) went backward`() = runBlocking {
        for (i in 1L..40L) {
            val s = baseSec - 100L * 86_400L + i * 3600L
            db.tripDao().insert(
                TripEntity(startTs = s * 1000L, endTs = (s + 1200L) * 1000L, distanceKm = 15.0, kwhConsumed = 2.5, source = "energydata", bydId = i)
            )
        }
        val recreated = (1L..10L).map { rec(it, baseSec + it * 3600L) }
        val watermark = recreated[8].startTimestamp
        settings.setLastEnergyImportTs(watermark)

        val dir = tmp.newFolder("energy_max_back")
        writeEnergyDb(dir, recreated)
        val reader = realReader(dir, AtomicInteger(0))

        val res = importer(reader = reader).syncFromEnergyData()

        assertEquals(10, res.trips)
        assertTrue(settings.isEnergyIdsRecycled())
        assertEquals(50, db.tripDao().getCount())
    }

    @Test
    fun `fast path falls back and catches #348 when minStartTimestamp jumped forward`() = runBlocking {
        for (i in 1L..10L) {
            val s = baseSec - 100L * 86_400L + i * 3600L
            db.tripDao().insert(
                TripEntity(startTs = s * 1000L, endTs = (s + 1200L) * 1000L, distanceKm = 15.0, kwhConsumed = 2.5, source = "energydata", bydId = i)
            )
        }
        val recreated = (1L..26L).map { rec(it, baseSec + it * 3600L) }
        for (i in 11..25) {
            val r = recreated[i - 1]
            db.tripDao().insert(
                TripEntity(startTs = r.startTimestamp * 1000L, endTs = r.endTimestamp * 1000L, distanceKm = 18.0, kwhConsumed = 3.0, source = "energydata", bydId = r.id)
            )
        }
        val watermark = recreated[24].startTimestamp
        settings.setLastEnergyImportTs(watermark)

        val dir = tmp.newFolder("energy_min_jump")
        writeEnergyDb(dir, recreated)
        val reader = realReader(dir, AtomicInteger(0))

        val res = importer(reader = reader).syncFromEnergyData()

        // Must import missing 1..10 plus new 26 = 11 trips.
        assertEquals(11, res.trips)
        assertTrue(settings.isEnergyIdsRecycled())
    }

    @Test
    fun `fallback caused by older local minStartTs still copies BYD DB only once`() = runBlocking {
        val dir = tmp.newFolder("energy_single_copy_local_older")
        val t1 = baseSec + 10L * 3600L
        val t2 = baseSec + 11L * 3600L
        val t3 = baseSec + 12L * 3600L
        val initial = listOf(rec(10L, t1), rec(11L, t2))
        writeEnergyDb(dir, initial)

        val copyCount = AtomicInteger(0)
        val reader = realReader(dir, copyCount)

        // Sync 1 imports 10..11 and primes prefix digest
        assertEquals(2, importer(reader = reader).syncFromEnergyData().trips)

        // Insert an older local linked trip (simulating older history before source minStartTs)
        db.tripDao().insert(
            TripEntity(
                startTs = (t1 - 86_400L) * 1000L,
                endTs = (t1 - 85_000L) * 1000L,
                distanceKm = 10.0,
                kwhConsumed = 2.0,
                source = "energydata",
                bydId = 1L,
            )
        )

        // Add row 12 -> prefix digest still matches 10..11, but localStats.minStartTs rejects steady-state
        writeEnergyDb(dir, initial + rec(12L, t3)).setLastModified(System.currentTimeMillis() + 5_000L)
        copyCount.set(0)
        val res = importer(reader = reader).syncFromEnergyData()

        assertEquals(1, res.trips)
        assertEquals("Even when localStats rejects steady-state, BYD DB must be copied exactly once", 1, copyCount.get())
    }

    @Test
    fun `batch rollback preserves LastSessionRepository SOC bookmarks for retry sync`() = runBlocking {
        val t1 = baseSec + 10_000L
        val t2 = baseSec + 20_000L
        val r1 = rec(1L, t1, kwh = 3.0)
        val r2 = rec(2L, t2, kwh = 3.5)

        val sessionRepo = LastSessionRepository(context)
        sessionRepo.onSessionStart(soc = 82, ts = r1.startTimestamp * 1000L, exteriorTemp = 12)
        sessionRepo.onSessionEnd(soc = 74, ts = r1.endTimestamp * 1000L, exteriorTemp = 11)

        val failingRepo = spyk(tripRepo)
        var failSecond = true
        coEvery { failingRepo.insertTrip(any()) } coAnswers {
            val entity = firstArg<TripEntity>()
            if (failSecond && entity.bydId == 2L) error("simulated SQLite failure")
            callOriginal()
        }

        every { energyReader.peekSourceChanged(any()) } returns true
        coEvery { energyReader.readTripsSince(any()) } returns listOf(r1, r2)

        val failedRes = importer(repo = failingRepo, lastSession = sessionRepo).syncFromEnergyData()
        assertTrue("First sync must fail due to simulated chunk error", failedRes.isError)
        assertEquals("Room transaction must roll back trip 1 too", 0, db.tripDao().getCount())
        assertNotNull("SOC bookmark must survive rolled-back transaction", sessionRepo.peekMatch(r1.endTimestamp * 1000L))

        // Retry sync succeeds and still enriches trip 1 with its exact SOC bookmark
        failSecond = false
        val retryRes = importer(repo = failingRepo, lastSession = sessionRepo).syncFromEnergyData()
        assertFalse(retryRes.isError)
        assertEquals(2, retryRes.trips)
        val imported1 = db.tripDao().getByBydId(1L)!!
        assertEquals(82, imported1.socStart)
        assertEquals(74, imported1.socEnd)
        assertNull("Bookmark must be consumed once transaction commits", sessionRepo.peekMatch(r1.endTimestamp * 1000L))
    }

    @Test
    fun `deduplicateWithExisting matches live trips once via path-compressed index and inserts unmatched`() = runBlocking {
        val t1 = baseSec + 10_000L
        val t2 = baseSec + 50_000L
        val live1Id = db.tripDao().insert(TripEntity(startTs = t1 * 1000L + 60_000L, distanceKm = 10.0, kwhConsumed = 1.5, socStart = 80, socEnd = 70, source = "live"))
        db.tripTombstoneDao().insert(TripTombstoneEntity(bydId = 3L, startTs = t2 * 1000L))

        val records = listOf(
            rec(1L, t1, kwh = 3.2),
            rec(2L, t1 + 120L, kwh = 3.4), // within ±5 min of live1, must NOT overwrite live1 a second time
            rec(3L, t2, kwh = 2.9),        // tombstoned -> skipped
            rec(4L, t2 + 10_000L, kwh = 4.1),
        )
        coEvery { energyReader.readTrips() } returns records

        importer().deduplicateWithExisting()

        val all = db.tripDao().getAllSnapshot()
        assertEquals(3, all.size)
        val merged = db.tripDao().getById(live1Id)!!
        assertEquals(1L, merged.bydId)
        assertEquals(3.2, merged.kwhConsumed!!, 1e-9)
        assertEquals(80, merged.socStart)
        assertEquals(setOf(1L, 2L, 4L), all.mapNotNull { it.bydId }.toSet())
    }

    @Test
    fun `deduplicateWithExisting matches adjacent live trips to nearest BYD record in DESC order without swapping`() = runBlocking {
        // Live trips at 12:00 (SOC 80->70) and 12:04 (SOC 70->60); BYD records arrive in
        // EnergyDataReader.readTrips() DESC order (12:04 first, then 12:00).
        val t1200 = baseSec + 12L * 3600L
        val t1204 = t1200 + 240L
        val live1200Id = db.tripDao().insert(
            TripEntity(startTs = t1200 * 1000L, distanceKm = 5.0, kwhConsumed = 1.0, socStart = 80, socEnd = 70, source = "live")
        )
        val live1204Id = db.tripDao().insert(
            TripEntity(startTs = t1204 * 1000L, distanceKm = 9.0, kwhConsumed = 1.5, socStart = 70, socEnd = 60, source = "live")
        )

        val descRecords = listOf(
            rec(2L, t1204, kwh = 5.1),
            rec(1L, t1200, kwh = 2.2),
        )
        coEvery { energyReader.readTrips() } returns descRecords

        importer().deduplicateWithExisting()

        val trip1200 = db.tripDao().getById(live1200Id)!!
        val trip1204 = db.tripDao().getById(live1204Id)!!
        assertEquals("Live 12:00 must keep BYD 12:00 (id=1)", 1L, trip1200.bydId)
        assertEquals(2.2, trip1200.kwhConsumed!!, 1e-9)
        assertEquals(80, trip1200.socStart)
        assertEquals("Live 12:04 must keep BYD 12:04 (id=2)", 2L, trip1204.bydId)
        assertEquals(5.1, trip1204.kwhConsumed!!, 1e-9)
        assertEquals(70, trip1204.socStart)
    }

    @Test
    fun `LiveTripIndex handles many identical timestamps in near-linear time without quadratic rescan`() {
        val ts = 1_700_000_000_000L
        val liveTrips = List(2_000) { i ->
            TripEntity(id = i.toLong() + 1L, startTs = ts, distanceKm = 5.0, source = "live")
        }
        val index = LiveTripIndex(liveTrips)
        val seen = HashSet<Long>(2_000)
        repeat(2_000) {
            val m = index.takeMatch(ts)
            assertNotNull(m)
            assertTrue(seen.add(m!!.id))
        }
        assertNull(index.takeMatch(ts))
    }

    @Test
    fun `recalculateConsumptionFromEnergyData preserves readTrips DESC firstOrNull order when two records fall in window`() = runBlocking {
        val dir = tmp.newFolder("recalc_energydata")
        val tNoon = baseSec + 12L * 3600L
        val tEarlier = tNoon - 120L // 11:58 (2 kWh)
        val tLater = tNoon + 120L   // 12:02 (5 kWh)
        val tById = baseSec + 10_000L

        val byIdTrip = db.tripDao().insert(
            TripEntity(startTs = tById * 1000L, distanceKm = 18.0, kwhConsumed = 1.0, cost = 5.0, source = "energydata", bydId = 10L)
        )
        val twoCandidateTrip = db.tripDao().insert(
            TripEntity(startTs = tNoon * 1000L, distanceKm = 18.0, kwhConsumed = 1.0, cost = 5.0, source = "live", bydId = null)
        )
        val recycledTrip = db.tripDao().insert(
            TripEntity(startTs = (tById - 50L * 86_400L) * 1000L, distanceKm = 18.0, kwhConsumed = 1.0, cost = 5.0, source = "energydata", bydId = 10L)
        )

        // EnergyDataReader.readTrips() returns ORDER BY start_timestamp DESC: 12:02 appears before 11:58.
        val descRecords = listOf(
            rec(12L, tLater, kwh = 5.0),
            rec(11L, tEarlier, kwh = 2.0),
            rec(10L, tById, kwh = 3.6),
        )
        every { energyReader.energyDataDir() } returns dir
        coEvery { energyReader.readTrips() } returns descRecords

        val updated = importer().recalculateConsumptionFromEnergyData()

        assertEquals(2, updated)
        assertEquals(3.6, db.tripDao().getById(byIdTrip)!!.kwhConsumed!!, 1e-9)
        assertNull(db.tripDao().getById(byIdTrip)!!.cost)
        assertEquals("DESC order must pick 12:02 (5.0 kWh) matching baseline firstOrNull", 5.0, db.tripDao().getById(twoCandidateTrip)!!.kwhConsumed!!, 1e-9)
        assertEquals(1.0, db.tripDao().getById(recycledTrip)!!.kwhConsumed!!, 1e-9)

        // Also check arbitrary/unsorted order parity with List.firstOrNull
        val unsorted = listOf(rec(20L, tNoon + 50L, kwh = 4.4), rec(21L, tNoon - 50L, kwh = 1.9), rec(22L, tNoon + 90L, kwh = 6.1))
        val targetTrip = TripEntity(startTs = tNoon * 1000L, distanceKm = 18.0, source = "live", bydId = null)
        assertEquals(20L, BydRecordIndex(unsorted).matchTrip(targetTrip)?.id)
    }
}
