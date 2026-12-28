package com.bydmate.app.perf

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.DataThinningWorker
import com.bydmate.app.data.local.attachUnattachedGpsPoints
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.repository.TripRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX02DbIndexesBenchTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun openRoomDb(
        dbFile: File,
        queryCounter: AtomicInteger,
        writeCounter: AtomicInteger? = null,
    ): Pair<AppDatabase, java.util.concurrent.ExecutorService> {
        val exec = Executors.newSingleThreadExecutor()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .setQueryCallback(
                { sql, _ ->
                    val trimmed = sql.trimStart()
                    if (trimmed.contains("room_table_modification_log", ignoreCase = true)) return@setQueryCallback
                    if (!isControlSql(trimmed)) {
                        queryCounter.incrementAndGet()
                        if (isWriteSql(trimmed)) {
                            writeCounter?.incrementAndGet()
                        }
                    }
                },
                exec,
            )
            .build()
        return db to exec
    }

    private fun isControlSql(sql: String): Boolean =
        CONTROL_PREFIXES.any { sql.startsWith(it, ignoreCase = true) }

    private fun isWriteSql(sql: String): Boolean =
        WRITE_PREFIXES.any { sql.startsWith(it, ignoreCase = true) }

    companion object {
        private val CONTROL_PREFIXES = listOf("BEGIN", "COMMIT", "END", "SAVEPOINT", "RELEASE", "PRAGMA")
        private val WRITE_PREFIXES = listOf("INSERT", "UPDATE", "DELETE", "REPLACE")
    }

    private fun explain(db: AppDatabase, sql: String): String {
        val parts = mutableListOf<String>()
        db.openHelper.readableDatabase.query("EXPLAIN QUERY PLAN $sql").use { c ->
            val detailIdx = c.getColumnIndex("detail").takeIf { it >= 0 } ?: (c.columnCount - 1)
            while (c.moveToNext()) {
                parts.add(c.getString(detailIdx))
            }
        }
        return parts.joinToString(" -> ")
    }

    private fun assertNoUnindexedTableScan(name: String, plan: String) {
        val badStep = plan.split(" -> ")
            .map { it.trim() }
            .firstOrNull { step ->
                step.startsWith("SCAN ", ignoreCase = true) &&
                    !step.equals("SCAN CONSTANT ROW", ignoreCase = true) &&
                    !step.contains("USING ", ignoreCase = true)
            }
        assertNull("Expected index plan for $name, got unindexed step '$badStep' in: $plan", badStep)
    }

    @Suppress("LongMethod") // self-contained B02 dataset seeding + measurement harness
    @Test
    fun b02_dbIndexesAndHugeAccountQueries_after() = runBlocking {
        val dbFile = File(tmp.root, "b02_huge_after.db")
        val qCount = AtomicInteger(0)
        val wCount = AtomicInteger(0)
        val (db, qExec) = openRoomDb(dbFile, qCount, wCount)
        try {
            val nowMs = 1_760_000_000_000L
            val dayMs = 86_400_000L
            val yearMs = 365L * dayMs
            val startYear = nowMs - yearMs

            seedHugeDataset(db, startYear, yearMs, dayMs)

            val todayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(startYear + 364L * dayMs))
            val cutoff30d = nowMs - 30L * dayMs
            val cutoff7d = nowMs - 7L * dayMs
            val weekAgo = nowMs - 7L * dayMs
            val twoWeeksAgo = nowMs - 14L * dayMs
            val recentReset = nowMs - 3L * dayMs

            val eqpUnattachedRange = explain(
                db,
                "SELECT (SELECT MIN(timestamp) FROM trip_points WHERE trip_id = 0) AS minTs, " +
                    "(SELECT MAX(timestamp) FROM trip_points WHERE trip_id = 0) AS maxTs",
            )
            val eqpTripWindows = explain(
                db,
                "SELECT id, start_ts AS startTs, end_ts AS endTs FROM trips " +
                    "WHERE end_ts IS NOT NULL AND end_ts >= $startYear AND start_ts <= $nowMs ORDER BY start_ts DESC",
            )
            val eqpUnattachedTs = explain(
                db,
                "SELECT timestamp FROM trip_points WHERE trip_id = 0 ORDER BY timestamp ASC",
            )
            val eqpAttachToTrip = explain(
                db,
                "UPDATE trip_points SET trip_id = 1 WHERE timestamp BETWEEN $startYear AND $nowMs AND trip_id = 0",
            )
            val eqpSohLast = explain(
                db,
                "SELECT soh_percent FROM battery_snapshots " +
                    "WHERE soh_percent >= 50.0 AND soh_percent <= 100.0 ORDER BY timestamp DESC LIMIT 1",
            )
            val eqpSohRange = explain(
                db,
                "SELECT soh_percent FROM battery_snapshots " +
                    "WHERE timestamp >= $startYear AND timestamp <= $nowMs AND soh_percent IS NOT NULL " +
                    "ORDER BY timestamp DESC LIMIT 1",
            )
            val eqpCellDay = explain(
                db,
                "SELECT * FROM cell_snapshots WHERE day_key = '$todayKey' ORDER BY timestamp ASC",
            )
            val eqpCellHonest = explain(
                db,
                "SELECT * FROM cell_snapshots WHERE honest = 1 ORDER BY timestamp DESC LIMIT 14",
            )
            val eqpIdleKwh = explain(
                db,
                "SELECT COALESCE(SUM(kwh_consumed), 0.0) FROM idle_drains WHERE start_ts >= $weekAgo",
            )
            val eqpThinTp = explain(
                db,
                "DELETE FROM trip_points WHERE timestamp >= ${cutoff30d - dayMs} AND timestamp < $cutoff30d " +
                    "AND id NOT IN (SELECT MIN(id) FROM trip_points " +
                    "WHERE timestamp >= ${cutoff30d - dayMs} AND timestamp < $cutoff30d " +
                    "GROUP BY trip_id, (timestamp / 5000))",
            )
            val eqpThinCp = explain(
                db,
                "DELETE FROM charge_points WHERE timestamp >= ${cutoff7d - dayMs} AND timestamp < $cutoff7d " +
                    "AND id NOT IN (SELECT MIN(id) FROM charge_points " +
                    "WHERE timestamp >= ${cutoff7d - dayMs} AND timestamp < $cutoff7d " +
                    "GROUP BY charge_id, (timestamp / 15000))",
            )
            val eqpCounterStats = explain(
                db,
                "SELECT COALESCE(SUM(distance_km), 0.0) FROM trips " +
                    "WHERE end_ts >= $recentReset OR (end_ts IS NULL AND start_ts >= $recentReset) OR start_ts >= $nowMs",
            )
            val eqpLandedSession = explain(
                db,
                "SELECT COALESCE(SUM(distance_km), 0.0) FROM trips WHERE start_ts >= $recentReset",
            )
            val eqpWithoutCost = explain(
                db,
                "SELECT * FROM trips WHERE cost IS NULL AND kwh_consumed IS NOT NULL",
            )

            val plans = linkedMapOf(
                "unattachedRange" to eqpUnattachedRange,
                "getTripWindowsInRange" to eqpTripWindows,
                "getUnattachedTimestamps" to eqpUnattachedTs,
                "attachToTrip" to eqpAttachToTrip,
                "dailyBatterySnapshot_getLastValidSoh" to eqpSohLast,
                "dailyBatterySnapshot_getLatestSohInRange" to eqpSohRange,
                "cellSnapshot_getForDay" to eqpCellDay,
                "cellSnapshot_getRecentHonest" to eqpCellHonest,
                "idleDrain_getKwhSince" to eqpIdleKwh,
                "tripPoint_thinOldPointsInRange" to eqpThinTp,
                "chargePoint_thinOldPointsInRange" to eqpThinCp,
                "trip_observeCounterStats" to eqpCounterStats,
                "trip_getLandedSessionTotals" to eqpLandedSession,
                "trip_getTripsWithoutCost" to eqpWithoutCost,
            )
            for ((name, plan) in plans) {
                BaselineMetrics.emit("B02_AFTER_EQP", name, plan)
                assertNoUnindexedTableScan(name, plan)
            }
            assertTrue(
                "observeCounterStats should use MULTI-INDEX OR, got: $eqpCounterStats",
                eqpCounterStats.contains("MULTI-INDEX OR", ignoreCase = true),
            )

            val tripRepo = TripRepository(db.tripDao(), db.tripPointDao(), db.tripTombstoneDao(), db)

            // 1. attachUnattachedGpsPoints — Run 1 (10k unattached) & Run 2 (200 orphans)
            qCount.set(0)
            wCount.set(0)
            val tAttach1 = System.nanoTime()
            val ok1 = attachUnattachedGpsPoints(db.tripPointDao(), tripRepo)
            val attach1Ms = (System.nanoTime() - tAttach1) / 1_000_000.0
            Thread.sleep(50)
            val attach1Queries = qCount.get()
            val attach1Writes = wCount.get()
            assertTrue(ok1)

            qCount.set(0)
            wCount.set(0)
            val tAttach2 = System.nanoTime()
            val ok2 = attachUnattachedGpsPoints(db.tripPointDao(), tripRepo)
            val attach2Ms = (System.nanoTime() - tAttach2) / 1_000_000.0
            Thread.sleep(50)
            val attach2Queries = qCount.get()
            val attach2Writes = wCount.get()
            assertTrue(ok2)
            assertEquals("Run 2 with only 200 orphans must execute 0 UPDATEs", 0, attach2Writes)

            BaselineMetrics.emit("B02_AFTER_ATTACH", "run1_10k_unattached_ms", BaselineMetrics.fmt2(attach1Ms))
            BaselineMetrics.emit("B02_AFTER_ATTACH", "run1_sql_queries", attach1Queries)
            BaselineMetrics.emit("B02_AFTER_ATTACH", "run1_sql_writes", attach1Writes)
            BaselineMetrics.emit("B02_AFTER_ATTACH", "run2_200_orphans_ms", BaselineMetrics.fmt2(attach2Ms))
            BaselineMetrics.emit("B02_AFTER_ATTACH", "run2_sql_queries", attach2Queries)
            BaselineMetrics.emit("B02_AFTER_ATTACH", "run2_sql_writes", attach2Writes)

            // 2. dailyBatterySnapshotDao.getLastValidSoh() — warmup + median of 10 calls
            repeat(5) { db.dailyBatterySnapshotDao().getLastValidSoh() }
            Thread.sleep(20)
            qCount.set(0)
            val sohTimes = (1..10).map {
                val t0 = System.nanoTime()
                val soh = db.dailyBatterySnapshotDao().getLastValidSoh()
                val dt = (System.nanoTime() - t0) / 1_000_000.0
                assertNotNull(soh)
                dt
            }
            Thread.sleep(50)
            BaselineMetrics.emit("B02_AFTER_SOH", "getLastValidSoh_median_10_ms", BaselineMetrics.fmt3(BaselineMetrics.median(sohTimes)))
            BaselineMetrics.emit("B02_AFTER_SOH", "getLastValidSoh_total_10_ms", BaselineMetrics.fmt3(sohTimes.sum()))
            BaselineMetrics.emit("B02_AFTER_SOH", "getLastValidSoh_sql_queries_10", qCount.get())

            // 3. cellSnapshotDao.getForDay(todayKey) — warmup + median of 20 calls
            repeat(5) { db.cellSnapshotDao().getForDay(todayKey) }
            Thread.sleep(20)
            qCount.set(0)
            val cellDayTimes = (1..20).map {
                val t0 = System.nanoTime()
                val rows = db.cellSnapshotDao().getForDay(todayKey)
                val dt = (System.nanoTime() - t0) / 1_000_000.0
                assertTrue(rows.isNotEmpty())
                dt
            }
            Thread.sleep(50)
            BaselineMetrics.emit("B02_AFTER_CELLS", "getForDay_median_20_ms", BaselineMetrics.fmt3(BaselineMetrics.median(cellDayTimes)))
            BaselineMetrics.emit("B02_AFTER_CELLS", "getForDay_sql_queries_20", qCount.get())

            // 4. idleDrainDao 8-query InsightsManager burst — warmup + median of 10 bursts
            repeat(5) {
                val dao = db.idleDrainDao()
                dao.getKwhSince(weekAgo)
                dao.getHoursSince(weekAgo)
                dao.getSince(weekAgo)
                dao.getKwhBetween(twoWeeksAgo, weekAgo)
            }
            Thread.sleep(20)
            qCount.set(0)
            val idleBurstTimes = (1..10).map {
                val t0 = System.nanoTime()
                val dao = db.idleDrainDao()
                dao.getKwhSince(weekAgo)
                dao.getHoursSince(weekAgo)
                dao.getSince(weekAgo)
                dao.getKwhSince(weekAgo)
                dao.getHoursSince(weekAgo)
                dao.getKwhBetween(twoWeeksAgo, weekAgo)
                dao.getSince(weekAgo)
                dao.getKwhSince(weekAgo)
                (System.nanoTime() - t0) / 1_000_000.0
            }
            Thread.sleep(50)
            BaselineMetrics.emit("B02_AFTER_IDLE", "burst_8queries_median_10_ms", BaselineMetrics.fmt3(BaselineMetrics.median(idleBurstTimes)))
            BaselineMetrics.emit("B02_AFTER_IDLE", "burst_8queries_sql_queries_10", qCount.get())

            // 5. Watermarked thinOldPointsInRange (Run 1 + Run 2 consecutive day)
            val prefs = context.getSharedPreferences("b02_thin_bench_prefs", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()

            qCount.set(0)
            val tThin1 = System.nanoTime()
            val thinRes1 = DataThinningWorker.thin(db.tripPointDao(), db.chargePointDao(), nowMs, prefs)
            val thin1Ms = (System.nanoTime() - tThin1) / 1_000_000.0

            val tThin2 = System.nanoTime()
            val thinRes2 = DataThinningWorker.thin(db.tripPointDao(), db.chargePointDao(), nowMs + dayMs, prefs)
            val thin2Ms = (System.nanoTime() - tThin2) / 1_000_000.0
            Thread.sleep(50)

            BaselineMetrics.emit("B02_AFTER_THIN", "worker_run1_ms", BaselineMetrics.fmt2(thin1Ms))
            BaselineMetrics.emit("B02_AFTER_THIN", "worker_run1_trips_deleted", thinRes1.tripsDeleted)
            BaselineMetrics.emit("B02_AFTER_THIN", "worker_run1_charges_deleted", thinRes1.chargesDeleted)
            BaselineMetrics.emit("B02_AFTER_THIN", "worker_run2_nextday_ms", BaselineMetrics.fmt2(thin2Ms))
            BaselineMetrics.emit("B02_AFTER_THIN", "worker_run2_trips_deleted", thinRes2.tripsDeleted)
            BaselineMetrics.emit("B02_AFTER_THIN", "worker_run2_charges_deleted", thinRes2.chargesDeleted)

            // 6. observeCounterStats, getLandedSessionTotals & getTripsWithoutCost — warmup + median of 20 calls
            repeat(5) { db.tripDao().observeCounterStats(recentReset, Long.MAX_VALUE).first() }
            Thread.sleep(20)
            qCount.set(0)
            val counterTimes = (1..20).map {
                val t0 = System.nanoTime()
                val stats = db.tripDao().observeCounterStats(recentReset, Long.MAX_VALUE).first()
                val dt = (System.nanoTime() - t0) / 1_000_000.0
                assertTrue(stats.tripCount >= 0)
                dt
            }
            Thread.sleep(50)
            val counterQueries = qCount.get()

            repeat(5) { db.tripDao().getLandedSessionTotals(recentReset) }
            Thread.sleep(20)
            qCount.set(0)
            val landedTimes = (1..20).map {
                val t0 = System.nanoTime()
                val landed = db.tripDao().getLandedSessionTotals(recentReset)
                val dt = (System.nanoTime() - t0) / 1_000_000.0
                assertTrue(landed.km >= 0.0)
                dt
            }
            Thread.sleep(50)
            val landedQueries = qCount.get()

            repeat(5) { db.tripDao().getTripsWithoutCost() }
            Thread.sleep(20)
            qCount.set(0)
            val uncostedTimes = (1..20).map {
                val t0 = System.nanoTime()
                val rows = db.tripDao().getTripsWithoutCost()
                val dt = (System.nanoTime() - t0) / 1_000_000.0
                assertEquals(50, rows.size)
                dt
            }
            Thread.sleep(50)
            val uncostedQueries = qCount.get()

            BaselineMetrics.emit("B02_AFTER_TRIPS", "observeCounterStats_median_20_ms", BaselineMetrics.fmt3(BaselineMetrics.median(counterTimes)))
            BaselineMetrics.emit("B02_AFTER_TRIPS", "observeCounterStats_sql_queries_20", counterQueries)
            BaselineMetrics.emit("B02_AFTER_TRIPS", "getLandedSessionTotals_median_20_ms", BaselineMetrics.fmt3(BaselineMetrics.median(landedTimes)))
            BaselineMetrics.emit("B02_AFTER_TRIPS", "getLandedSessionTotals_sql_queries_20", landedQueries)
            BaselineMetrics.emit("B02_AFTER_TRIPS", "getTripsWithoutCost_median_20_ms", BaselineMetrics.fmt3(BaselineMetrics.median(uncostedTimes)))
            BaselineMetrics.emit("B02_AFTER_TRIPS", "getTripsWithoutCost_sql_queries_20", uncostedQueries)
        } finally {
            db.close()
            qExec.shutdownNow()
        }
    }

    private fun seedHugeDataset(db: AppDatabase, startYear: Long, yearMs: Long, dayMs: Long) {
        val sqlDb = db.openHelper.writableDatabase
        sqlDb.beginTransaction()
        try {
            val tripStep = yearMs / 3000L
            seedTrips(sqlDb, startYear, tripStep)
            seedTripPoints(sqlDb, startYear, tripStep)
            seedChargesAndPoints(sqlDb, startYear, yearMs)
            seedBatterySnapshots(sqlDb, startYear, yearMs)
            seedCellSnapshots(sqlDb, startYear, dayMs)
            seedIdleDrains(sqlDb, startYear, yearMs)
            sqlDb.setTransactionSuccessful()
        } finally {
            sqlDb.endTransaction()
        }
    }

    private fun seedTrips(
        sqlDb: androidx.sqlite.db.SupportSQLiteDatabase,
        startYear: Long,
        tripStep: Long,
    ) {
        val tripStmt = sqlDb.compileStatement(
            "INSERT INTO trips (id, start_ts, end_ts, distance_km, kwh_consumed, kwh_per_100km, " +
                "soc_start, soc_end, avg_speed_kmh, cost, exterior_temp, exterior_temp_end, source, byd_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )
        for (i in 1..3000) {
            val s = startYear + (i - 1) * tripStep
            val e = s + 1_500_000L
            val km = 12.0 + (i % 40)
            val kwh = km * 0.18
            tripStmt.bindLong(1, i.toLong())
            tripStmt.bindLong(2, s)
            tripStmt.bindLong(3, e)
            tripStmt.bindDouble(4, km)
            tripStmt.bindDouble(5, kwh)
            tripStmt.bindDouble(6, 18.0)
            tripStmt.bindLong(7, 80)
            tripStmt.bindLong(8, 72)
            tripStmt.bindDouble(9, 45.0)
            if (i % 60 == 0) tripStmt.bindNull(10) else tripStmt.bindDouble(10, kwh * 0.25)
            tripStmt.bindLong(11, 15)
            tripStmt.bindLong(12, 16)
            tripStmt.bindString(13, "energydata")
            tripStmt.bindLong(14, i.toLong())
            tripStmt.executeInsert()
        }
    }

    private fun seedTripPoints(
        sqlDb: androidx.sqlite.db.SupportSQLiteDatabase,
        startYear: Long,
        tripStep: Long,
    ) {
        val tpStmt = sqlDb.compileStatement(
            "INSERT INTO trip_points (trip_id, timestamp, lat, lon, speed_kmh) VALUES (?, ?, ?, ?, ?)",
        )
        for (i in 0 until 50_000) {
            val tid = (i % 3000) + 1
            val base = startYear + (tid - 1) * tripStep
            val ts = base + ((i / 3000) * 10_000L)
            tpStmt.bindLong(1, tid.toLong())
            tpStmt.bindLong(2, ts)
            tpStmt.bindDouble(3, 53.9 + (i % 100) * 0.0001)
            tpStmt.bindDouble(4, 27.56 + (i % 100) * 0.0001)
            tpStmt.bindDouble(5, 60.0)
            tpStmt.executeInsert()
        }
        for (i in 0 until 9_800) {
            val tid = (i % 3000) + 1
            val base = startYear + (tid - 1) * tripStep
            val ts = base + 60_000L + ((i / 3000) * 5_000L)
            tpStmt.bindLong(1, 0L)
            tpStmt.bindLong(2, ts)
            tpStmt.bindDouble(3, 53.91)
            tpStmt.bindDouble(4, 27.57)
            tpStmt.bindDouble(5, 50.0)
            tpStmt.executeInsert()
        }
        for (i in 0 until 200) {
            val tid = ((i * 15) % 2999) + 1
            val base = startYear + (tid - 1) * tripStep
            val ts = base + 2_500_000L
            tpStmt.bindLong(1, 0L)
            tpStmt.bindLong(2, ts)
            tpStmt.bindDouble(3, 53.92)
            tpStmt.bindDouble(4, 27.58)
            tpStmt.bindDouble(5, 0.0)
            tpStmt.executeInsert()
        }
    }

    private fun seedChargesAndPoints(
        sqlDb: androidx.sqlite.db.SupportSQLiteDatabase,
        startYear: Long,
        yearMs: Long,
    ) {
        val chargeStep = yearMs / 500L
        val chStmt = sqlDb.compileStatement(
            "INSERT INTO charges (id, start_ts, end_ts, type, soc_start, soc_end, kwh_charged, cost, status, merged_count, detection_source, cost_manual) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )
        for (i in 1..500) {
            val s = startYear + (i - 1) * chargeStep
            val e = s + 3_600_000L
            chStmt.bindLong(1, i.toLong())
            chStmt.bindLong(2, s)
            chStmt.bindLong(3, e)
            chStmt.bindString(4, if (i % 5 == 0) "DC" else "AC")
            chStmt.bindLong(5, 30)
            chStmt.bindLong(6, 90)
            chStmt.bindDouble(7, 40.0)
            chStmt.bindDouble(8, 12.0)
            chStmt.bindString(9, "COMPLETED")
            chStmt.bindLong(10, 0)
            chStmt.bindString(11, "autoservice")
            chStmt.bindLong(12, 0)
            chStmt.executeInsert()
        }

        val cpStmt = sqlDb.compileStatement(
            "INSERT INTO charge_points (charge_id, timestamp, power_kw, soc, bat_temp) VALUES (?, ?, ?, ?, ?)",
        )
        for (i in 1..500) {
            val s = startYear + (i - 1) * chargeStep
            for (j in 0 until 40) {
                cpStmt.bindLong(1, i.toLong())
                cpStmt.bindLong(2, s + j * 5_000L)
                cpStmt.bindDouble(3, 11.0)
                cpStmt.bindLong(4, 30L + j)
                cpStmt.bindLong(5, 25)
                cpStmt.executeInsert()
            }
        }
    }

    private fun seedBatterySnapshots(
        sqlDb: androidx.sqlite.db.SupportSQLiteDatabase,
        startYear: Long,
        yearMs: Long,
    ) {
        val bsStmt = sqlDb.compileStatement(
            "INSERT INTO battery_snapshots (timestamp, odometer_km, soc_start, soc_end, kwh_charged, soh_percent, voltage_12v) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
        )
        val bsStep = yearMs / 10_000L
        for (i in 0 until 10_000) {
            val ts = startYear + i * bsStep
            bsStmt.bindLong(1, ts)
            bsStmt.bindDouble(2, 10_000.0 + i * 2.5)
            bsStmt.bindLong(3, 40)
            bsStmt.bindLong(4, 80)
            bsStmt.bindDouble(5, 25.0)
            if (i % 10 == 0 && i < 9_950) bsStmt.bindDouble(6, 97.5) else bsStmt.bindNull(6)
            bsStmt.bindDouble(7, 12.8)
            bsStmt.executeInsert()
        }
    }

    private fun seedCellSnapshots(
        sqlDb: androidx.sqlite.db.SupportSQLiteDatabase,
        startYear: Long,
        dayMs: Long,
    ) {
        val csStmt = sqlDb.compileStatement(
            "INSERT INTO cell_snapshots (timestamp, day_key, slot, soc, bat_temp_avg, bat_temp_min, bat_temp_max, " +
                "cell_count, cells_mv_blob, temps_c_blob, min_mv, max_mv, median_mv, delta_mv, min_cell_idx, max_cell_idx, honest) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )
        val blob300 = ByteArray(300) { (it % 251).toByte() }
        val temps16 = ByteArray(16) { 25 }
        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val dayKeys = Array(365) { d -> dayFmt.format(Date(startYear + d * dayMs)) }
        for (i in 0 until 10_000) {
            val dayIdx = i % 365
            val ts = startYear + dayIdx * dayMs + (i / 365) * 60_000L
            csStmt.bindLong(1, ts)
            csStmt.bindString(2, dayKeys[dayIdx])
            csStmt.bindString(3, "REST")
            csStmt.bindLong(4, 60)
            csStmt.bindLong(5, 22)
            csStmt.bindLong(6, 20)
            csStmt.bindLong(7, 24)
            csStmt.bindLong(8, 150)
            csStmt.bindBlob(9, blob300)
            csStmt.bindBlob(10, temps16)
            csStmt.bindLong(11, 3280)
            csStmt.bindLong(12, 3305)
            csStmt.bindLong(13, 3295)
            csStmt.bindLong(14, 25)
            csStmt.bindLong(15, 12)
            csStmt.bindLong(16, 44)
            csStmt.bindLong(17, if (i % 3 == 0) 1 else 0)
            csStmt.executeInsert()
        }
    }

    private fun seedIdleDrains(
        sqlDb: androidx.sqlite.db.SupportSQLiteDatabase,
        startYear: Long,
        yearMs: Long,
    ) {
        val idStmt = sqlDb.compileStatement(
            "INSERT INTO idle_drains (start_ts, end_ts, soc_start, soc_end, kwh_consumed) VALUES (?, ?, ?, ?, ?)",
        )
        val idStep = yearMs / 5000L
        for (i in 0 until 5000) {
            val s = startYear + i * idStep
            idStmt.bindLong(1, s)
            idStmt.bindLong(2, s + 3_600_000L)
            idStmt.bindLong(3, 70)
            idStmt.bindLong(4, 69)
            idStmt.bindDouble(5, 0.4)
            idStmt.executeInsert()
        }
    }
}
