package com.bydmate.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.local.dao.BatterySnapshotDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.BatterySnapshotEntity
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.ChargePointEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripPointEntity
import com.bydmate.app.data.repository.BatteryHealthRepository
import com.bydmate.app.data.repository.TripRepository
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TenX02EquivalenceTest {

    private lateinit var ctx: Context
    private lateinit var db: AppDatabase
    private val updateQueries = AtomicInteger(0)
    private val queryExec = Executors.newSingleThreadExecutor()

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        updateQueries.set(0)
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback(
                { sql, _ ->
                    val trimmed = sql.trimStart()
                    if (trimmed.contains("room_table_modification_log", ignoreCase = true)) return@setQueryCallback
                    if (trimmed.startsWith("UPDATE trip_points", ignoreCase = true)) {
                        updateQueries.incrementAndGet()
                    }
                },
                queryExec,
            )
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        queryExec.shutdownNow()
    }

    @Test
    fun `attachUnattachedGpsPoints preserves overlap priority, skips shadowed trips, and runs 0 updates on orphans`() = runBlocking {
        val tripDao = db.tripDao()
        val tpDao = db.tripPointDao()
        val repo = TripRepository(tripDao, tpDao, db.tripTombstoneDao(), db)

        // Older trip [1000, 3000], newer overlapping trip [2000, 4000], fully shadowed trip [2200, 2800],
        // open trip (endTs = null) [5000, null], non-matching trip [6000, 7000]
        val olderId = tripDao.insert(TripEntity(startTs = 1_000L, endTs = 3_000L, source = "energydata"))
        val newerId = tripDao.insert(TripEntity(startTs = 2_000L, endTs = 4_000L, source = "energydata"))
        val shadowedId = tripDao.insert(TripEntity(startTs = 2_200L, endTs = 2_800L, source = "energydata"))
        tripDao.insert(TripEntity(startTs = 5_000L, endTs = null, source = "live"))
        val emptyTripId = tripDao.insert(TripEntity(startTs = 6_000L, endTs = 7_000L, source = "energydata"))

        tpDao.insertAll(
            listOf(
                TripPointEntity(tripId = 0L, timestamp = 1_500L, lat = 53.9, lon = 27.5), // only older
                TripPointEntity(tripId = 0L, timestamp = 2_500L, lat = 53.9, lon = 27.5), // shadowed (start 2200 > 2000 > 1000) wins!
                TripPointEntity(tripId = 0L, timestamp = 3_500L, lat = 53.9, lon = 27.5), // only newer
                TripPointEntity(tripId = 0L, timestamp = 5_500L, lat = 53.9, lon = 27.5), // open trip -> stays orphan
                TripPointEntity(tripId = 0L, timestamp = 9_000L, lat = 53.9, lon = 27.5), // outside all trips -> orphan
            ),
        )

        Thread.sleep(50)
        updateQueries.set(0)

        var txCalls = 0
        assertTrue(
            attachUnattachedGpsPoints(tpDao, repo) { block ->
                txCalls++
                repo.runInTransaction(block)
            },
        )
        Thread.sleep(50)

        assertEquals(listOf(1_500L), tpDao.getByTripId(olderId).map { it.timestamp })
        assertEquals(listOf(2_500L), tpDao.getByTripId(shadowedId).map { it.timestamp })
        assertEquals(listOf(3_500L), tpDao.getByTripId(newerId).map { it.timestamp })
        assertEquals(emptyList<Long>(), tpDao.getByTripId(emptyTripId).map { it.timestamp })
        assertEquals(listOf(5_500L, 9_000L), tpDao.getUnattachedTimestamps())
        // Only the 3 matching trips executed UPDATE, wrapped in a single transaction
        assertEquals(3, updateQueries.get())
        assertEquals(1, txCalls)

        // Second run with only orphans left must issue 0 UPDATEs and 0 transactions
        updateQueries.set(0)
        txCalls = 0
        assertTrue(
            attachUnattachedGpsPoints(tpDao, repo) { block ->
                txCalls++
                repo.runInTransaction(block)
            },
        )
        Thread.sleep(50)
        assertEquals(0, updateQueries.get())
        assertEquals(0, txCalls)
    }

    @Test
    fun `attachUnattachedGpsPoints skips older trip when all its points are claimed by newer overlapping trip`() = runBlocking {
        val tripDao = db.tripDao()
        val tpDao = db.tripPointDao()
        val repo = TripRepository(tripDao, tpDao, db.tripTombstoneDao(), db)

        val olderId = tripDao.insert(TripEntity(startTs = 1_000L, endTs = 3_000L, source = "energydata"))
        val newerId = tripDao.insert(TripEntity(startTs = 2_000L, endTs = 4_000L, source = "energydata"))

        tpDao.insertAll(
            listOf(
                TripPointEntity(tripId = 0L, timestamp = 2_500L, lat = 53.9, lon = 27.5),
            ),
        )

        Thread.sleep(50)
        updateQueries.set(0)

        assertTrue(attachUnattachedGpsPoints(tpDao, repo))
        Thread.sleep(50)

        assertEquals(emptyList<Long>(), tpDao.getByTripId(olderId).map { it.timestamp })
        assertEquals(listOf(2_500L), tpDao.getByTripId(newerId).map { it.timestamp })
        // Only newerId ran UPDATE; olderId was skipped because its only candidate was claimed by newerId
        assertEquals(1, updateQueries.get())
    }

    @Test
    fun `observeCounterStats handles end_ts null, straddling trips, and matches getLandedSessionTotals`() = runBlocking {
        val dao = db.tripDao()
        // 1. Ended before `from` (excluded)
        dao.insert(TripEntity(startTs = 1_000L, endTs = 2_000L, distanceKm = 50.0, kwhConsumed = 10.0, cost = 2.0))
        // 2. Straddling `from = 5_000L`
        dao.insert(TripEntity(startTs = 4_000L, endTs = 6_000L, distanceKm = 12.0, kwhConsumed = 2.4, cost = 0.6))
        // 3. Open trip (`end_ts IS NULL`) started BEFORE `from` (excluded)
        dao.insert(TripEntity(startTs = 3_000L, endTs = null, distanceKm = 7.0, kwhConsumed = 1.4, cost = 0.3))
        // 4. Open trip (`end_ts IS NULL`) started AT/AFTER `from` (included via end_ts IS NULL AND start_ts >= :from)
        dao.insert(TripEntity(startTs = 7_000L, endTs = null, distanceKm = 8.0, kwhConsumed = 1.6, cost = 0.4))
        // 5. Completed trip in live session (`start_ts >= 10_000L`)
        dao.insert(TripEntity(startTs = 10_000L, endTs = 12_000L, distanceKm = 20.0, kwhConsumed = 4.0, cost = 1.0))
        // 6. Idle row in live session (zero km -> not landed driving)
        dao.insert(TripEntity(startTs = 13_000L, endTs = 14_000L, distanceKm = 0.0, kwhConsumed = 0.5, cost = 0.1))

        val stats = dao.observeCounterStats(from = 5_000L, sessionStart = 10_000L).first()
        assertEquals(40.0, stats.totalKm, 1e-6)         // 12 + 8 + 20
        assertEquals(8.5, stats.totalKwh, 1e-6)         // 2.4 + 1.6 + 4.0 + 0.5
        assertEquals(2.1, stats.totalCost, 1e-6)        // 0.6 + 0.4 + 1.0 + 0.1
        assertEquals(3, stats.tripCount)                // rows 2, 4, 5
        assertEquals(4_000L, stats.drivingMs)           // (6000-4000) + (12000-10000); open row 4 excluded
        assertEquals(12.0, stats.straddlingKm, 1e-6)
        assertEquals(20.0, stats.landedSessionKm, 1e-6)
        assertEquals(4.0, stats.landedSessionKwh, 1e-6)
        assertEquals(2_000L, stats.landedSessionMs)

        val landed = dao.getLandedSessionTotals(sessionStart = 10_000L)
        assertEquals(stats.landedSessionKm, landed.km, 1e-6)
        assertEquals(stats.landedSessionKwh, landed.kwh, 1e-6)
        assertEquals(stats.landedSessionMs, landed.ms)

        // When sessionStart = Long.MAX_VALUE, landed totals are all zero
        val emptyLanded = dao.getLandedSessionTotals(Long.MAX_VALUE)
        assertEquals(0.0, emptyLanded.km, 1e-6)
        assertEquals(0.0, emptyLanded.kwh, 1e-6)
        assertEquals(0L, emptyLanded.ms)
    }

    @Test
    fun `thinOldPointsInRange with watermark aligns bucket boundaries and guards backward clock jumps`() = runBlocking {
        val tpDao = db.tripPointDao()
        val cpDao = db.chargePointDao()
        val chargeId = db.chargeDao().insert(
            ChargeEntity(
                startTs = 1_000L,
                endTs = 500_000L,
                socStart = 20,
                socEnd = 80,
                kwhCharged = 30.0,
                type = "AC",
                status = "COMPLETED",
            ),
        )
        val dayMs = 24L * 60 * 60 * 1000
        val baseCutoff = 100_000_000L // exact multiple of 5_000, 15_000, 60_000
        val cutoff1 = baseCutoff + 2_000L // mid-bucket! bucket [baseCutoff, baseCutoff+5000)
        val now1 = cutoff1 + 30L * dayMs
        val now2 = now1 + dayMs

        // Two trip points in the SAME 5s bucket straddling cutoff1: one before cutoff1, one after cutoff1
        tpDao.insertAll(
            listOf(
                TripPointEntity(tripId = 1L, timestamp = baseCutoff - 10_000L, lat = 1.0, lon = 1.0),
                TripPointEntity(tripId = 1L, timestamp = baseCutoff - 9_000L, lat = 1.0, lon = 1.0),
                TripPointEntity(tripId = 1L, timestamp = baseCutoff + 1_000L, lat = 1.0, lon = 1.0),
                TripPointEntity(tripId = 1L, timestamp = baseCutoff + 3_000L, lat = 1.0, lon = 1.0),
                TripPointEntity(tripId = 1L, timestamp = baseCutoff + 8_000L, lat = 1.0, lon = 1.0),
                TripPointEntity(tripId = 1L, timestamp = baseCutoff + 9_000L, lat = 1.0, lon = 1.0),
            ),
        )
        cpDao.insertAll(
            listOf(
                ChargePointEntity(chargeId = chargeId, timestamp = baseCutoff + 1_000L, powerKw = 11.0),
                ChargePointEntity(chargeId = chargeId, timestamp = baseCutoff + 4_000L, powerKw = 11.0),
            ),
        )

        val prefs = ctx.getSharedPreferences("thin_watermark_test_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        // Run 1: thins [0, cutoff1) -> keeps (baseCutoff-10000) and (baseCutoff+1000), deletes (baseCutoff-9000)
        val res1 = DataThinningWorker.thin(tpDao, cpDao, now1, prefs)
        assertEquals(1, res1.tripsDeleted)
        assertEquals(cutoff1, prefs.getLong(DataThinningWorker.KEY_TRIP_30D, 0L))

        // Backward clock jump: must skip without touching DB or regressing watermark
        val resBack = DataThinningWorker.thin(tpDao, cpDao, now1 - 10_000L, prefs)
        assertEquals(0, resBack.tripsDeleted)
        assertEquals(0, resBack.chargesDeleted)
        assertEquals(cutoff1, prefs.getLong(DataThinningWorker.KEY_TRIP_30D, 0L))

        // Run 2 (+1 day): bucket alignment starts at (cutoff1 / 5000) * 5000 = baseCutoff,
        // so it sees baseCutoff+1000 AND baseCutoff+3000 in the same bucket and deletes baseCutoff+3000,
        // plus deletes baseCutoff+9000 in the next bucket!
        val res2 = DataThinningWorker.thin(tpDao, cpDao, now2, prefs)
        assertEquals(2, res2.tripsDeleted)
        assertEquals(
            listOf(baseCutoff - 10_000L, baseCutoff + 1_000L, baseCutoff + 8_000L),
            tpDao.getByTripId(1L).map { it.timestamp },
        )

        // Watermark prefs must stay device-local (excluded from backup whitelists)
        assertFalse(DataThinningWorker.PREFS_NAME in BackupManager.PREFS_FILES)
        assertFalse(DataThinningWorker.PREFS_NAME in BackupManager.PREFS_FILES_ADDED_LATER)
    }

    @Test
    fun `dailyBatterySnapshotDao getLastValidSoh and getLatestSohInRange match legacy semantics via LIMIT 1`() = runBlocking {
        val bsDao = db.batterySnapshotDao()
        val dailyDao = db.dailyBatterySnapshotDao()

        assertNull(dailyDao.getLastValidSoh())
        assertNull(dailyDao.getLatestSohInRange(0L, 10_000L))

        bsDao.insert(BatterySnapshotEntity(timestamp = 1_000L, socStart = 20, socEnd = 80, kwhCharged = 40.0, sohPercent = 50.0))
        bsDao.insert(BatterySnapshotEntity(timestamp = 2_000L, socStart = 20, socEnd = 80, kwhCharged = 40.0, sohPercent = 96.4))
        bsDao.insert(BatterySnapshotEntity(timestamp = 3_000L, socStart = 20, socEnd = 80, kwhCharged = 40.0, sohPercent = 100.0))
        bsDao.insert(BatterySnapshotEntity(timestamp = 4_000L, socStart = 20, socEnd = 80, kwhCharged = 40.0, sohPercent = 49.9))
        bsDao.insert(BatterySnapshotEntity(timestamp = 5_000L, socStart = 20, socEnd = 80, kwhCharged = 40.0, sohPercent = 100.1))
        bsDao.insert(BatterySnapshotEntity(timestamp = 6_000L, socStart = 20, socEnd = 80, kwhCharged = 40.0, sohPercent = null))

        assertEquals(100.0, dailyDao.getLastValidSoh()!!, 1e-6)
        assertEquals(bsDao.getLastValidSoh()!!, dailyDao.getLastValidSoh()!!, 1e-6)

        // Range query returns newest non-null SoH within [from, to] inclusive
        assertEquals(96.4, dailyDao.getLatestSohInRange(1_000L, 2_000L)!!, 1e-6)
        assertEquals(100.1, dailyDao.getLatestSohInRange(1_000L, 6_000L)!!, 1e-6)
        assertNull(dailyDao.getLatestSohInRange(6_000L, 7_000L))

        // BatteryHealthRepository wired with DailyBatterySnapshotDao does NOT call BatterySnapshotDao.getAll()
        val unusedFullScanDao = mockk<BatterySnapshotDao>(relaxed = true)
        val repo = BatteryHealthRepository(unusedFullScanDao, dailyDao)
        assertEquals(100.0, repo.getLastSoh()!!, 1e-6)
        coVerify(exactly = 0) { unusedFullScanDao.getAll() }
    }
}
