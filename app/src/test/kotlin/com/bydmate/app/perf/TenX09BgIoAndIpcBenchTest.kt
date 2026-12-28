package com.bydmate.app.perf

import android.content.Context
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.local.EnergyDataDeadDetector
import com.bydmate.app.data.local.EnergyDataLivenessStorePrefs
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity
import com.bydmate.app.data.loop.SharedAdaptiveLoop
import com.bydmate.app.data.nativestack.ParsReader
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.telegram.PowerOffArmState
import com.bydmate.app.data.telegram.PowerOffReport
import com.bydmate.app.data.telegram.ReportField
import com.bydmate.app.data.telegram.TelegramReporter
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.trips.TripRecorder
import com.bydmate.app.domain.cost.CostCalculator
import com.bydmate.app.navdata.NavA11yExtractor
import com.bydmate.app.navdata.NavA11yFeed
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.util.AppStrings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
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
class TenX09BgIoAndIpcBenchTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        BaselineMetrics.setTrackingLastData(null)
        BaselineMetrics.setTrackingSessionStartedAt(null)
        NavA11yFeed.enabled = false
        NavA11yFeed.clock = System::currentTimeMillis
        NavA11yExtractor.resetForTest()
        NavGuidanceHub.reset()
    }

    private fun openRoomDb(
        dbFile: File,
        selects: AtomicInteger,
        writes: AtomicInteger,
    ): Pair<AppDatabase, ExecutorService> {
        val exec = Executors.newSingleThreadExecutor()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .setQueryCallback(
                { sql, _ ->
                    val t = sql.trimStart()
                    if (t.contains("room_table_modification_log", ignoreCase = true)) return@setQueryCallback
                    when {
                        t.startsWith("SELECT", ignoreCase = true) -> selects.incrementAndGet()
                        t.startsWith("INSERT", ignoreCase = true) ||
                            t.startsWith("UPDATE", ignoreCase = true) ||
                            t.startsWith("DELETE", ignoreCase = true) ||
                            t.startsWith("REPLACE", ignoreCase = true) -> writes.incrementAndGet()
                    }
                },
                exec,
            )
            .build()
        return db to exec
    }

    @Test
    fun b09_backgroundDbAndA11yStorms_after() = runBlocking {
        measureDrivingDbStorm()
        measureTelegramPowerOffStorm(withTripCost = false, metricTag = "B09_TGREPORT")
        measureTelegramPowerOffStorm(withTripCost = true, metricTag = "B09_TGREPORT_WITH_COST")
        measureA11yFreeDriveStorm()
    }

    private fun buildDriveTick(tick: Int) = diParsData(
        soc = 60 - (tick / 120),
        speed = 50,
        powerState = 2,
        gear = 4,
        mileage = 10_000.0 + (tick / 7) * 0.1,
        totalElecConsumption = 500.0 + (tick / 5) * 0.1,
    ).copy(
        fuelTotalL = 120.0 + (tick / 15) * 0.05,
        mileageHevKm = 4000 + (tick / 30),
    )

    private suspend fun measureDrivingDbStorm() {
        val dbFile = File(tmp.root, "b09_drive_after.db")
        val selects = AtomicInteger(0)
        val writes = AtomicInteger(0)
        val (db, driveExec) = openRoomDb(dbFile, selects, writes)
        try {
            val energyReader = mockk<EnergyDataReader>(relaxed = true) {
                every { isAvailable() } returns false
                every { sourceFingerprint() } returns null
                every { sourceLastModifiedMs() } returns null
            }
            var simNow = 1_760_000_000_000L
            val loop = SharedAdaptiveLoop(
                parsReader = mockk<ParsReader>(relaxed = true),
                lastStateDao = db.lastStateDao(),
                energyDataReader = energyReader,
            ).apply { wallNow = { simNow } }
            val persistMethod = SharedAdaptiveLoop::class.java.declaredMethods
                .first { it.name == "persistSnapshot" }.apply { isAccessible = true }
            val livenessStore = EnergyDataLivenessStorePrefs(
                context.getSharedPreferences("b09_after_liveness_prefs", Context.MODE_PRIVATE),
            )
            val recorder = TripRecorder(
                tripDao = db.tripDao(),
                lastStateDao = db.lastStateDao(),
                energyDataReader = energyReader,
                deadDetector = EnergyDataDeadDetector(energyReader, livenessStore),
                batteryCapacityKwh = { 18.3 },
                now = { simNow },
                kind = { VehicleKind.HYBRID },
            )

            selects.set(0)
            writes.set(0)
            val tDrive0 = System.nanoTime()
            for (tick in 0 until 1800) {
                simNow += 1000L
                val data = buildDriveTick(tick)
                kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                    persistMethod.invoke(loop, data, cont)
                }
                recorder.consume(data)
            }
            val driveMs = (System.nanoTime() - tDrive0) / 1_000_000.0
            Thread.sleep(100)

            BaselineMetrics.emit("B09_DRIVE", "ticks_1hz_30min", 1800)
            BaselineMetrics.emit("B09_DRIVE", "sqlite_select_queries", selects.get())
            BaselineMetrics.emit("B09_DRIVE", "sqlite_write_queries", writes.get())
            BaselineMetrics.emit("B09_DRIVE", "sqlite_total_queries", selects.get() + writes.get())
            BaselineMetrics.emit("B09_DRIVE", "total_ms", BaselineMetrics.fmt2(driveMs))

            assertTrue("Expected <= 1 SELECT, got ${selects.get()}", selects.get() <= 1)
            assertTrue("Expected <= 250 WRITEs, got ${writes.get()}", writes.get() <= 250)
        } finally {
            db.close()
            driveExec.shutdownNow()
        }
    }

    private fun seedTelegramBenchDb(tgDb: AppDatabase, nowMs: Long) {
        val yearMs = 365L * 86_400_000L
        val startYear = nowMs - yearMs
        val sqlDb = tgDb.openHelper.writableDatabase
        sqlDb.beginTransaction()
        try {
            val chStmt = sqlDb.compileStatement(
                "INSERT INTO charges (start_ts, end_ts, type, soc_start, soc_end, kwh_charged, cost, status, merged_count, detection_source, cost_manual) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            )
            for (i in 0 until 300) {
                val s = startYear + i * (yearMs / 300L)
                chStmt.bindLong(1, s)
                chStmt.bindLong(2, s + 3_600_000L)
                chStmt.bindString(3, if (i % 4 == 0) "DC" else "AC")
                chStmt.bindLong(4, 30)
                chStmt.bindLong(5, 90)
                chStmt.bindDouble(6, 40.0)
                chStmt.bindDouble(7, 12.0)
                chStmt.bindString(8, "COMPLETED")
                chStmt.bindLong(9, 0)
                chStmt.bindString(10, "autoservice")
                chStmt.bindLong(11, 0)
                chStmt.executeInsert()
            }
            val trStmt = sqlDb.compileStatement(
                "INSERT INTO trips (start_ts, end_ts, distance_km, kwh_consumed, cost, source) VALUES (?, ?, ?, ?, ?, ?)",
            )
            for (i in 0 until 1000) {
                val s = startYear + i * (yearMs / 1000L)
                trStmt.bindLong(1, s)
                trStmt.bindLong(2, s + 1_200_000L)
                trStmt.bindDouble(3, 18.0)
                trStmt.bindDouble(4, 3.2)
                trStmt.bindDouble(5, 0.9)
                trStmt.bindString(6, "energydata")
                trStmt.executeInsert()
            }
            sqlDb.setTransactionSuccessful()
        } finally {
            sqlDb.endTransaction()
        }
    }

    private suspend fun buildTelegramBenchReporter(
        tgDb: AppDatabase,
        nowMs: Long,
        withTripCost: Boolean,
        timelineBuilds: AtomicInteger,
    ): TelegramReporter {
        tgDb.tariffPeriodDao().insert(
            TariffPeriodEntity(startTs = 0L, homeRate = 0.25, dcRate = 0.55, tripRule = TariffPeriodEntity.TRIP_RULE_CHARGES),
        )
        val settingsRepo = SettingsRepository(tgDb.settingsDao(), LocalePreferences(context))
        settingsRepo.setTgReportOffEnabled(true)
        settingsRepo.saveTgBackup("12345:FAKE_TOKEN", "bot", 999_999L, "chat")
        val fields = buildSet {
            add(ReportField.SOC); add(ReportField.TRIP)
            if (withTripCost) add(ReportField.TRIP_COST)
            add(ReportField.TRIP1); add(ReportField.TRIP2)
        }
        settingsRepo.setTgReportOffFields(fields)
        val resets = TripCounterResets(settingsRepo)
        resets.reset(1, nowMs - 7L * 86_400_000L)
        resets.reset(2, nowMs - 30L * 86_400_000L)

        val realChargeDao = tgDb.chargeDao()
        val countingChargeDao = object : ChargeDao by realChargeDao {
            override suspend fun getCompletedForPricing(upToTs: Long): List<ChargeEntity> {
                timelineBuilds.incrementAndGet()
                return realChargeDao.getCompletedForPricing(upToTs)
            }
        }
        val costCalc = CostCalculator(tgDb.tariffPeriodDao(), countingChargeDao, tgDb.tripDao(), settingsRepo)
        return TelegramReporter(
            context = context,
            sink = mockk<TelegramBackupSink>(relaxed = true),
            settings = settingsRepo,
            tripDao = tgDb.tripDao(),
            tripCounterResets = resets,
            appStrings = AppStrings(context),
            offState = PowerOffArmState(mockk(relaxed = true)),
            costCalculator = costCalc,
        )
    }

    private suspend fun measureTelegramPowerOffStorm(withTripCost: Boolean, metricTag: String) {
        val dbFile = File(tmp.root, "${metricTag.lowercase()}.db")
        val tgSelects = AtomicInteger(0)
        val tgWrites = AtomicInteger(0)
        val (tgDb, tgExec) = openRoomDb(dbFile, tgSelects, tgWrites)
        try {
            val nowMs = 1_760_000_000_000L
            seedTelegramBenchDb(tgDb, nowMs)
            val timelineBuilds = AtomicInteger(0)
            val reporter = buildTelegramBenchReporter(tgDb, nowMs, withTripCost, timelineBuilds)
            var tgNow = nowMs
            reporter.clock = { tgNow }
            reporter.language = { "ru" }
            BaselineMetrics.setTrackingLastData(diParsData(soc = 70, speed = 40, exteriorTemp = 15))
            BaselineMetrics.setTrackingSessionStartedAt(nowMs - 600_000L)

            tgSelects.set(0)
            tgWrites.set(0)
            timelineBuilds.set(0)
            var prev: PowerOffReport? = null
            val tTg0 = System.nanoTime()
            for (tick in 0 until 60) {
                tgNow += 10_000L
                prev = reporter.powerOffReport(prev)
                assertNotNull(prev)
            }
            val tgMs = (System.nanoTime() - tTg0) / 1_000_000.0
            Thread.sleep(100)

            BaselineMetrics.emit(metricTag, "ticks_10min", 60)
            BaselineMetrics.emit(metricTag, "sqlite_select_queries", tgSelects.get())
            BaselineMetrics.emit(metricTag, "sqlite_write_queries", tgWrites.get())
            BaselineMetrics.emit(metricTag, "batteryPriceTimeline_builds", timelineBuilds.get())
            BaselineMetrics.emit(metricTag, "total_ms", BaselineMetrics.fmt2(tgMs))

            assertTrue("$metricTag: expected <= 18 SELECTs, got ${tgSelects.get()}", tgSelects.get() <= 18)
            assertTrue("$metricTag: expected <= 2 timeline builds, got ${timelineBuilds.get()}", timelineBuilds.get() <= 2)
        } finally {
            tgDb.close()
            tgExec.shutdownNow()
        }
    }

    private fun measureA11yFreeDriveStorm() {
        NavA11yExtractor.resetForTest()
        NavGuidanceHub.reset()

        val ipcCalls = AtomicInteger(0)
        val freeDriveRoot = mockk<AccessibilityNodeInfo>(relaxed = true) {
            every { packageName } returns "ru.yandex.yandexnavi"
            every { findAccessibilityNodeInfosByViewId(any()) } answers {
                ipcCalls.incrementAndGet()
                emptyList()
            }
        }
        val readResult = NavA11yExtractor.read(freeDriveRoot)
        val ipcsPerTick = ipcCalls.get()
        assertEquals(NavA11yExtractor.ReadResult.NoGuidance(hasGuidanceWidgets = false), readResult)

        // Simulate steady-state free-drive with 2 Hz CONTENT_CHANGED events through NavA11yFeed
        var feedClock = 1_000_000L
        NavA11yFeed.clock = { feedClock }
        NavA11yFeed.enabled = false
        NavA11yFeed.enabled = true
        NavA11yFeed.lastProcessMs = 0L

        val service = mockk<SteeringWheelKeyService> {
            every { findNavigatorRoot() } returns freeDriveRoot
        }
        val event = mockk<AccessibilityEvent>(relaxed = true) {
            every { packageName } returns "ru.yandex.yandexnavi"
            every { eventType } returns AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        }

        // Warm up free-drive streak (2 consecutive empty reads)
        repeat(4) {
            NavA11yFeed.onEvent(service, event)
            feedClock += 500L
        }

        // Measure 1 full steady-state minute at 2 Hz (120 events)
        ipcCalls.set(0)
        repeat(120) {
            NavA11yFeed.onEvent(service, event)
            feedClock += 500L
        }
        val ipcsPerMinAt2Hz = ipcCalls.get()

        BaselineMetrics.emit("B09_A11Y", "free_drive_ipcs_per_tick", ipcsPerTick)
        BaselineMetrics.emit("B09_A11Y", "free_drive_ipcs_per_min_at_2hz", ipcsPerMinAt2Hz)

        assertTrue("Expected <= 5 IPCs/tick, got $ipcsPerTick", ipcsPerTick <= 5)
        assertTrue("Expected <= 150 IPCs/min at 2 Hz, got $ipcsPerMinAt2Hz", ipcsPerMinAt2Hz <= 150)
    }
}
