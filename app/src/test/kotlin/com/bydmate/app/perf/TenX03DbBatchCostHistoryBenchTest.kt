package com.bydmate.app.perf

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.BydTripRecord
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.EnergyDataSummary
import com.bydmate.app.data.local.EnergyDataSyncSnapshot
import com.bydmate.app.data.local.HistoryImporter
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.InsightsManager
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.LastSessionRepository
import com.bydmate.app.data.repository.OdometerMarks
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.trips.CounterSnapshotWriter
import com.bydmate.app.domain.cost.BatteryPriceTimeline
import com.bydmate.app.domain.cost.CostCalculator
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX03DbBatchCostHistoryBenchTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class CountingTripDao(
        private val delegate: TripDao,
        val materializedTripRows: AtomicInteger = AtomicInteger(0),
    ) : TripDao by delegate {
        override suspend fun getAllSnapshot(): List<TripEntity> =
            delegate.getAllSnapshot().also { materializedTripRows.addAndGet(it.size) }

        override suspend fun getInRangeSnapshot(from: Long, to: Long): List<TripEntity> =
            delegate.getInRangeSnapshot(from, to).also { materializedTripRows.addAndGet(it.size) }

        override suspend fun getEnergyDataTripsWithoutOdometer(since: Long, sinceStart: Long): List<TripEntity> =
            delegate.getEnergyDataTripsWithoutOdometer(since, sinceStart).also { materializedTripRows.addAndGet(it.size) }
    }

    private fun openRoomDb(
        dbFile: File,
        queryCounter: AtomicInteger,
        writeCounter: AtomicInteger? = null,
    ): Pair<AppDatabase, ExecutorService> {
        val exec = Executors.newSingleThreadExecutor()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .setQueryCallback(
                { sql, _ ->
                    val trimmed = sql.trimStart()
                    if (isCountedSql(trimmed)) {
                        queryCounter.incrementAndGet()
                        if (isWriteSql(trimmed)) writeCounter?.incrementAndGet()
                    }
                },
                exec,
            )
            .build()
        return db to exec
    }

    @Test
    fun b03_costCalculatorRecalculate() = runBlocking {
        for (syncMode in listOf("FULL", "NORMAL")) {
            val dbFile = File(tmp.root, "b03_cost_$syncMode.db")
            val qCount = AtomicInteger(0)
            val writeCount = AtomicInteger(0)
            val (db, cExec) = openRoomDb(dbFile, qCount, writeCount)
            try {
                db.openHelper.writableDatabase.query("PRAGMA synchronous = $syncMode").use { it.moveToFirst() }
                seedCostDb(db, tripCount = 2000, chargeCount = 500)
                db.tariffPeriodDao().insert(
                    TariffPeriodEntity(
                        startTs = 0L,
                        homeRate = 0.25,
                        dcRate = 0.55,
                        tripRule = TariffPeriodEntity.TRIP_RULE_CHARGES,
                    )
                )
                val settingsRepo = SettingsRepository(db.settingsDao(), LocalePreferences(context))
                val calc = CostCalculator(db.tariffPeriodDao(), db.chargeDao(), db.tripDao(), settingsRepo, db)

                val emissions = AtomicInteger(0)
                val collectorJob = launch(Dispatchers.Default) {
                    db.tripDao().getAll().collect { emissions.incrementAndGet() }
                }
                Thread.sleep(100)
                val initialEmissions = emissions.get()
                qCount.set(0)
                writeCount.set(0)

                val t0 = System.nanoTime()
                val res = calc.recalculate(0L, Long.MAX_VALUE)
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                Thread.sleep(100)
                val recalcEmissions = emissions.get() - initialEmissions
                collectorJob.cancel()

                assertEquals(500, res.charges)
                assertEquals(2000, res.trips)
                assertTrue("Expected single-transaction Flow emission collapse, got $recalcEmissions", recalcEmissions <= 2)
                BaselineMetrics.emit("B03_COST_$syncMode", "recalculate_2000t_500c_ms", BaselineMetrics.fmt2(elapsedMs))
                BaselineMetrics.emit("B03_COST_$syncMode", "tripDao_getAll_flow_emissions", recalcEmissions)
                BaselineMetrics.emit("B03_COST_$syncMode", "sql_writes", writeCount.get())
                BaselineMetrics.emit("B03_COST_$syncMode", "sql_total_queries", qCount.get())
            } finally {
                db.close()
                cExec.shutdownNow()
            }
        }
    }

    @Test
    fun b03_batteryPriceTimeline() {
        val baseTs = 1_730_000_000_000L
        val charges1000 = List(1000) { i ->
            ChargeEntity(
                id = i + 1L,
                startTs = baseTs + i * 30_000_000L,
                endTs = baseTs + i * 30_000_000L + 3_600_000L,
                type = if (i % 4 == 0) "DC" else "AC",
                socStart = 30,
                socEnd = 90,
                kwhCharged = 40.0,
                cost = if (i % 4 == 0) 24.0 else 10.0,
            )
        }
        val tripTimestamps5000 = LongArray(5000) { i -> baseTs + i * 6_000_000L + 4_000_000L }
        val timeline = BatteryPriceTimeline(charges1000, 72.9)
        for (i in 0 until 100) timeline.priceAt(tripTimestamps5000[i])
        val t0 = System.nanoTime()
        var priceSum = 0.0
        for (ts in tripTimestamps5000) {
            priceSum += timeline.priceAt(ts)?.pricePerKwh ?: 0.0
        }
        val timelineMs = (System.nanoTime() - t0) / 1_000_000.0
        assertTrue(priceSum > 0.0)
        BaselineMetrics.emit("B03_TIMELINE", "priceAt_5000t_x_1000c_ms", BaselineMetrics.fmt2(timelineMs))
    }

    @Test
    fun b03_historyImporterAndInsights() = runBlocking {
        val histDbFile = File(tmp.root, "b03_hist.db")
        val qCount = AtomicInteger(0)
        val (db, hExec) = openRoomDb(histDbFile, qCount)
        try {
            val nowMs = System.currentTimeMillis()
            val yearMs = 365L * 86_400_000L
            val startYear = nowMs - yearMs
            val tripStep = yearMs / 3000L
            seedHistoryDb(db, startYear, yearMs, tripStep)
            val bydRecords3000 = buildBydRecords(startYear, tripStep)
            val energyReader = buildEnergyReaderMock(bydRecords3000)
            val countingTripDao = CountingTripDao(db.tripDao())
            val settingsRepo = SettingsRepository(db.settingsDao(), LocalePreferences(context))
            val odoMarks = OdometerMarks(context).apply { onReading(25_000.0, nowMs - 60_000L) }
            val importer = buildImporter(db, countingTripDao, energyReader, settingsRepo, odoMarks)

            measureRecalcConsumption(importer, qCount)
            measureOdometerFill(importer, countingTripDao, qCount)
            measureSteadySync(importer, countingTripDao, settingsRepo, energyReader, bydRecords3000, qCount)
            measureDedup(startYear, tripStep, energyReader)
            measureInsights(db, countingTripDao, settingsRepo, qCount)
        } finally {
            db.close()
            hExec.shutdownNow()
        }
    }

    private suspend fun measureRecalcConsumption(importer: HistoryImporter, qCount: AtomicInteger) {
        qCount.set(0)
        val t0 = System.nanoTime()
        importer.recalculateConsumptionFromEnergyData()
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        BaselineMetrics.emit("B03_HISTORY", "recalculateConsumption_3000x3000_ms", BaselineMetrics.fmt2(ms))
    }

    private suspend fun measureOdometerFill(
        importer: HistoryImporter,
        countingTripDao: CountingTripDao,
        qCount: AtomicInteger,
    ) {
        qCount.set(0)
        countingTripDao.materializedTripRows.set(0)
        val t0 = System.nanoTime()
        importer.fillOdometerFromMarks()
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        Thread.sleep(50)
        BaselineMetrics.emit("B03_HISTORY", "fillOdometerFromMarks_3000t_ms", BaselineMetrics.fmt2(ms))
        BaselineMetrics.emit("B03_HISTORY", "fillOdometerFromMarks_rows_loaded", countingTripDao.materializedTripRows.get())
    }

    @Suppress("LongParameterList")
    private suspend fun measureSteadySync(
        importer: HistoryImporter,
        countingTripDao: CountingTripDao,
        settingsRepo: SettingsRepository,
        energyReader: EnergyDataReader,
        bydRecords3000: List<BydTripRecord>,
        qCount: AtomicInteger,
    ) {
        val lastTsSec = bydRecords3000.maxOf { it.startTimestamp }
        settingsRepo.setLastEnergyImportTs(lastTsSec)
        every { energyReader.peekSourceChanged(any()) } returns true
        qCount.set(0)
        countingTripDao.materializedTripRows.set(0)
        val t0 = System.nanoTime()
        val syncRes = importer.syncFromEnergyData()
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        Thread.sleep(50)
        assertEquals(0, syncRes.trips)
        BaselineMetrics.emit("B03_HISTORY", "steady_sourceRecycled_sync_3000t_ms", BaselineMetrics.fmt2(ms))
        BaselineMetrics.emit("B03_HISTORY", "steady_sourceRecycled_rows_loaded", countingTripDao.materializedTripRows.get())
    }

    private suspend fun measureDedup(startYear: Long, tripStep: Long, energyReader: EnergyDataReader) {
        val dedupDbFile = File(tmp.root, "b03_dedup.db")
        val dedupQ = AtomicInteger(0)
        val (dedupDb, dExec) = openRoomDb(dedupDbFile, dedupQ)
        try {
            seedLiveTrips(dedupDb, startYear, tripStep)
            val dedupSettings = SettingsRepository(dedupDb.settingsDao(), LocalePreferences(context))
            val importer = buildImporter(dedupDb, dedupDb.tripDao(), energyReader, dedupSettings, OdometerMarks(context))
            val t0 = System.nanoTime()
            importer.deduplicateWithExisting()
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            BaselineMetrics.emit("B03_HISTORY", "deduplicateWithExisting_3000x3000_ms", BaselineMetrics.fmt2(ms))
        } finally {
            dedupDb.close()
            dExec.shutdownNow()
        }
    }

    private suspend fun measureInsights(
        db: AppDatabase,
        countingTripDao: CountingTripDao,
        settingsRepo: SettingsRepository,
        qCount: AtomicInteger,
    ) {
        val insights = InsightsManager(
            context = context,
            openRouterClient = mockk<OpenRouterClient>(relaxed = true),
            tripDao = countingTripDao,
            idleDrainDao = db.idleDrainDao(),
            chargeDao = db.chargeDao(),
            settingsRepository = settingsRepo,
            localePreferences = LocalePreferences(context),
        )
        qCount.set(0)
        countingTripDao.materializedTripRows.set(0)
        val t0 = System.nanoTime()
        val insightData = insights.refresh(7)
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        Thread.sleep(50)
        assertNotNull("InsightsManager.refresh(7) should return InsightData", insightData)
        BaselineMetrics.emit("B03_INSIGHTS", "refresh_7d_3000t_1000idle_ms", BaselineMetrics.fmt2(ms))
        BaselineMetrics.emit("B03_INSIGHTS", "refresh_7d_sql_queries", qCount.get())
        BaselineMetrics.emit("B03_INSIGHTS", "refresh_7d_trip_rows_materialized", countingTripDao.materializedTripRows.get())
    }

    private fun buildEnergyReaderMock(records: List<BydTripRecord>): EnergyDataReader {
        val fakeEnergyDir = tmp.newFolder("energydata_dir")
        val summary = EnergyDataSummary(
            count = records.size,
            maxId = records.maxOf { it.id },
            minStartTimestamp = records.minOf { it.startTimestamp },
        )
        return mockk<EnergyDataReader>(relaxed = true) {
            every { energyDataDir() } returns fakeEnergyDir
            coEvery { readTrips() } returns records
            coEvery { readTripsSince(any()) } answers {
                val since = firstArg<Long>()
                records.filter { it.startTimestamp > since }
            }
            coEvery { readSourceSummary() } returns summary
            coEvery { readSyncSnapshot(any(), any(), any(), any(), any()) } answers {
                val since = firstArg<Long>()
                EnergyDataSyncSnapshot(
                    summary = summary,
                    steadyStateVerified = true,
                    nextPrefixDigest = null,
                    incrementalRecords = records.filter { it.startTimestamp > since },
                    allRecords = null,
                )
            }
        }
    }

    private fun buildImporter(
        db: AppDatabase,
        tripDao: TripDao,
        energyReader: EnergyDataReader,
        settingsRepo: SettingsRepository,
        odoMarks: OdometerMarks,
    ): HistoryImporter {
        val tripRepo = TripRepository(tripDao, db.tripPointDao(), db.tripTombstoneDao(), db)
        val costCalc = CostCalculator(db.tariffPeriodDao(), db.chargeDao(), tripDao, settingsRepo, db)
        val kindMonitor = mockk<VehicleKindMonitor>(relaxed = true) {
            every { kind } returns kotlinx.coroutines.flow.MutableStateFlow(VehicleKind.EV)
        }
        return HistoryImporter(
            context = context,
            energyDataReader = energyReader,
            tripRepository = tripRepo,
            tripDao = tripDao,
            tripPointDao = db.tripPointDao(),
            idleDrainDao = db.idleDrainDao(),
            settingsRepository = settingsRepo,
            lastSessionRepository = LastSessionRepository(context),
            tripTombstoneDao = db.tripTombstoneDao(),
            costCalculator = costCalc,
            odometerMarks = odoMarks,
            vehicleKind = kindMonitor,
            counterSnapshotDao = db.counterSnapshotDao(),
            counterSnapshotWriter = mockk<CounterSnapshotWriter>(relaxed = true),
            lastStateDao = db.lastStateDao(),
            appDatabase = db,
        )
    }

    private fun buildBydRecords(startYear: Long, tripStep: Long): List<BydTripRecord> =
        List(3000) { idx ->
            val i = idx + 1
            val sSec = (startYear + (i - 1) * tripStep) / 1000L
            val km = 15.0 + (i % 30)
            BydTripRecord(
                id = i.toLong(),
                startTimestamp = sSec,
                endTimestamp = sSec + 1200L,
                duration = 1200L,
                tripKm = km,
                electricityKwh = km * 0.17,
            )
        }

    private fun seedHistoryDb(db: AppDatabase, startYear: Long, yearMs: Long, tripStep: Long) {
        val sqlDb = db.openHelper.writableDatabase
        sqlDb.beginTransaction()
        try {
            val tripStmt = sqlDb.compileStatement(
                "INSERT INTO trips (id, start_ts, end_ts, distance_km, kwh_consumed, kwh_per_100km, " +
                    "soc_start, soc_end, avg_speed_kmh, cost, exterior_temp, exterior_temp_end, source, byd_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
            )
            for (i in 1..3000) {
                val s = startYear + (i - 1) * tripStep
                val km = 15.0 + (i % 30)
                val kwh = km * 0.17
                tripStmt.bindLong(1, i.toLong())
                tripStmt.bindLong(2, s)
                tripStmt.bindLong(3, s + 1_200_000L)
                tripStmt.bindDouble(4, km)
                tripStmt.bindDouble(5, kwh)
                tripStmt.bindDouble(6, 17.0)
                tripStmt.bindLong(7, 80)
                tripStmt.bindLong(8, 70)
                tripStmt.bindDouble(9, 42.0)
                tripStmt.bindDouble(10, kwh * 0.25)
                tripStmt.bindLong(11, 14)
                tripStmt.bindLong(12, 15)
                tripStmt.bindString(13, "energydata")
                tripStmt.bindLong(14, i.toLong())
                tripStmt.executeInsert()
            }
            val idStmt = sqlDb.compileStatement(
                "INSERT INTO idle_drains (start_ts, end_ts, soc_start, soc_end, kwh_consumed) VALUES (?, ?, ?, ?, ?)"
            )
            val idStep = yearMs / 1000L
            for (i in 0 until 1000) {
                val s = startYear + i * idStep
                idStmt.bindLong(1, s)
                idStmt.bindLong(2, s + 3_600_000L)
                idStmt.bindLong(3, 70)
                idStmt.bindLong(4, 69)
                idStmt.bindDouble(5, 0.5)
                idStmt.executeInsert()
            }
            sqlDb.setTransactionSuccessful()
        } finally {
            sqlDb.endTransaction()
        }
    }

    private fun seedLiveTrips(db: AppDatabase, startYear: Long, tripStep: Long) {
        val dSql = db.openHelper.writableDatabase
        dSql.beginTransaction()
        try {
            val stmt = dSql.compileStatement(
                "INSERT INTO trips (start_ts, end_ts, distance_km, kwh_consumed, source) VALUES (?, ?, ?, ?, ?)"
            )
            for (i in 1..3000) {
                val s = startYear + (i - 1) * tripStep + 600_000L
                stmt.bindLong(1, s)
                stmt.bindLong(2, s + 900_000L)
                stmt.bindDouble(3, 12.0)
                stmt.bindDouble(4, 2.0)
                stmt.bindString(5, "live")
                stmt.executeInsert()
            }
            dSql.setTransactionSuccessful()
        } finally {
            dSql.endTransaction()
        }
    }

    private fun seedCostDb(db: AppDatabase, tripCount: Int, chargeCount: Int) {
        val nowMs = 1_760_000_000_000L
        val yearMs = 365L * 86_400_000L
        val startYear = nowMs - yearMs
        val sqlDb = db.openHelper.writableDatabase
        sqlDb.beginTransaction()
        try {
            val chStep = yearMs / chargeCount
            val chStmt = sqlDb.compileStatement(
                "INSERT INTO charges (start_ts, end_ts, type, soc_start, soc_end, kwh_charged, cost, status, merged_count, detection_source, cost_manual) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
            )
            for (i in 0 until chargeCount) {
                val s = startYear + i * chStep
                chStmt.bindLong(1, s)
                chStmt.bindLong(2, s + 3_600_000L)
                chStmt.bindString(3, if (i % 4 == 0) "DC" else "AC")
                chStmt.bindLong(4, 30)
                chStmt.bindLong(5, 90)
                chStmt.bindDouble(6, 40.0)
                chStmt.bindDouble(7, 1.0)
                chStmt.bindString(8, "COMPLETED")
                chStmt.bindLong(9, 0)
                chStmt.bindString(10, "autoservice")
                chStmt.bindLong(11, 0)
                chStmt.executeInsert()
            }
            val trStep = yearMs / tripCount
            val trStmt = sqlDb.compileStatement(
                "INSERT INTO trips (start_ts, end_ts, distance_km, kwh_consumed, cost, source) VALUES (?, ?, ?, ?, ?, ?)"
            )
            for (i in 0 until tripCount) {
                val s = startYear + i * trStep + 5_000_000L
                trStmt.bindLong(1, s)
                trStmt.bindLong(2, s + 1_200_000L)
                trStmt.bindDouble(3, 20.0)
                trStmt.bindDouble(4, 3.6)
                trStmt.bindDouble(5, 0.01)
                trStmt.bindString(6, "energydata")
                trStmt.executeInsert()
            }
            sqlDb.setTransactionSuccessful()
        } finally {
            sqlDb.endTransaction()
        }
    }
}

private fun isCountedSql(trimmed: String): Boolean {
    if (trimmed.contains("room_table_modification_log", ignoreCase = true)) return false
    return !trimmed.startsWith("BEGIN", ignoreCase = true) &&
        !trimmed.startsWith("COMMIT", ignoreCase = true) &&
        !trimmed.startsWith("END", ignoreCase = true) &&
        !trimmed.startsWith("SAVEPOINT", ignoreCase = true) &&
        !trimmed.startsWith("RELEASE", ignoreCase = true) &&
        !trimmed.startsWith("PRAGMA", ignoreCase = true)
}

private fun isWriteSql(trimmed: String): Boolean =
    trimmed.startsWith("INSERT", ignoreCase = true) ||
        trimmed.startsWith("UPDATE", ignoreCase = true) ||
        trimmed.startsWith("DELETE", ignoreCase = true) ||
        trimmed.startsWith("REPLACE", ignoreCase = true)
