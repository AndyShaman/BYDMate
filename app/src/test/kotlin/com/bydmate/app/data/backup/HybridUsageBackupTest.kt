package com.bydmate.app.data.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.DrivingUsageWindowEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.repository.AdaptiveUsageRepository
import com.bydmate.app.data.repository.HybridUsageRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.UsageConditions
import com.bydmate.app.data.repository.UsageLiveBridge
import com.bydmate.app.data.repository.UsageProfile
import com.bydmate.app.data.repository.UsageProfileRepository
import com.bydmate.app.data.repository.UsageCutBaseline
import com.bydmate.app.data.trips.HybridTripReset
import com.bydmate.app.data.trips.ResetFrame
import com.bydmate.app.data.trips.ResetMetric
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.data.trips.TripSource
import com.bydmate.app.data.usage.UsageMetric
import com.bydmate.app.domain.usage.MetricCoverage
import com.bydmate.app.domain.usage.WithholdingReason
import com.bydmate.app.service.SessionPersistence
import com.bydmate.app.util.AppStrings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HybridUsageBackupTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val migration = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java)
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val appDb = mockk<AppDatabase>(relaxed = true)
    private lateinit var live: File
    private fun manager() = BackupManager(context, appDb, AppStrings(context), BackupManager.PREFS_FILES, BackupManager.EXCLUDED_PREFS_KEYS)

    @Before fun setup() {
        every { appDb.openHelper.writableDatabase } returns mockk<SupportSQLiteDatabase>(relaxed = true)
        every { appDb.query("PRAGMA wal_checkpoint(TRUNCATE)", null) } answers { BackupFixtures.checkpointCursor() }
        live = BackupFixtures.createCurrentDb(context, "bydmate.db")
        BackupFixtures.withDb(live) { seed(it, "live", 1) }
    }

    private fun seed(db: SQLiteDatabase, tag: String, id: Long) {
        BackupFixtures.seedCurrent(db, tag, id)
        BackupFixtures.setSetting(db, "usage_profile_v1", profileSetting(tag))
        db.execSQL("UPDATE tariff_periods SET fuel_price_per_liter = ?", arrayOf(if (tag == "live") 1.43 else 2.17))
        for (n in 1..2) {
            for (key in SettingsRepository.tripResetKeys(n)) BackupFixtures.setSetting(db, key, "$tag/$key")
            BackupFixtures.setSetting(db, "trip${n}_auto_reset", tag)
        }
        db.execSQL("INSERT INTO driving_usage_windows (id,profile_id,drive_id,source,start_ts,end_ts,distance_km,observed_ms,low_km,medium_km,high_km,stationary_ms,moving_ms,temperature_ms,energy_provenance,quality_flags,policy_version) VALUES ('$tag','profile','$tag','test',1,2,3,4,1,1,1,0,4,0,'test',0,1)")
        db.execSQL("INSERT INTO usage_coverage_gaps (id,profile_id,drive_id,start_ts,end_ts,affected_metrics,reason) VALUES ('$tag','profile','$tag',1,2,1,'missing')")
        db.execSQL("INSERT INTO usage_checkpoints (drive_id,leg_id,installation_id,generation,start_ts,odometer_start_provenance,odometer_end_provenance,status,fuel_ownership,electric_ownership,engine_distance_provenance) VALUES ('$tag','leg','private',1,1,'unknown','unknown','active','unknown','unknown','unknown')")
    }
    private fun profileSetting(owner: String) =
        """{"id":"00000000-0000-0000-0000-000000000001","installationId":"$owner","revision":1,"confirmed":true,"batteryReservePercent":12,"conditions":"LOW"}"""

    private fun value(db: SQLiteDatabase, table: String) = BackupFixtures.text(db, "SELECT ${if (table == "usage_checkpoints") "drive_id" else "id"} FROM $table LIMIT 1")

    @Test fun `every export selection includes only selected history and never checkpoints`() {
        for (mask in 1..7) {
            val parts = BackupPart.entries.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet()
            val zip = manager().export(parts)
            val entry = if (parts == BackupPart.ALL) "bydmate.db" else "bydmate.part.db"
            BackupFixtures.withDb(BackupFixtures.openEntryDb(zip, entry, tmp.root)) { db ->
                for (table in listOf("driving_usage_windows", "usage_coverage_gaps"))
                    assertEquals("$parts $table", if (BackupPart.TABLES in parts) "live" else null, value(db, table))
                for (n in 1..2) {
                    for (key in SettingsRepository.tripResetKeys(n)) {
                        assertEquals("$parts $key", "live/$key".takeIf { BackupPart.TABLES in parts }, BackupFixtures.setting(db, key))
                    }
                    assertEquals("live".takeIf { BackupPart.SETTINGS in parts }, BackupFixtures.setting(db, "trip${n}_auto_reset"))
                }
                assertEquals(profileSetting("live").takeIf { BackupPart.SETTINGS in parts },
                    BackupFixtures.setting(db, "usage_profile_v1"))
                assertNull("$parts checkpoint", value(db, "usage_checkpoints"))
            }
        }
        BackupFixtures.withDb(live) { assertEquals("live", value(it, "usage_checkpoints")) }
        assertFalse("adaptive_usage_installation" in BackupManager.PREFS_FILES)
    }

    @Test fun `full and partial restores clear checkpoints and preserve unselected history`() {
        for (mask in 1..7) {
            val parts = BackupPart.entries.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet()
            BackupFixtures.withDb(live) { db ->
                db.execSQL("DELETE FROM usage_checkpoints")
                db.execSQL("INSERT INTO usage_checkpoints (drive_id,leg_id,installation_id,generation,start_ts,odometer_start_provenance,odometer_end_provenance,status,fuel_ownership,electric_ownership,engine_distance_provenance) VALUES ('live','leg','private',1,1,'unknown','unknown','active','unknown','unknown','unknown')")
            }
            BackupDatabaseFiles.deleteWithSideFiles(context.getDatabasePath("hybrid-source.db"))
            val source = BackupFixtures.createCurrentDb(context, "hybrid-source.db")
            BackupFixtures.withDb(source) { seed(it, "archive", 7) }
            manager().restore(BackupFixtures.archive(source.readBytes(), BackupPart.ALL), parts)
            BackupFixtures.withDb(live) { db ->
                assertNull("$parts", value(db, "usage_checkpoints"))
                val expected = if (BackupPart.TABLES in parts) "archive" else "live"
                assertEquals(expected, value(db, "driving_usage_windows"))
                assertEquals(expected, value(db, "usage_coverage_gaps"))
                for (n in 1..2) {
                    for (key in SettingsRepository.tripResetKeys(n)) {
                        assertEquals("$parts $key", "$expected/$key", BackupFixtures.setting(db, key))
                    }
                    assertEquals(if (BackupPart.SETTINGS in parts) "archive" else "live", BackupFixtures.setting(db, "trip${n}_auto_reset"))
                }
                val configured = if (BackupPart.SETTINGS in parts) "archive" else "live"
                assertEquals(configured, BackupFixtures.setting(db, "currency"))
                assertEquals(profileSetting(configured), BackupFixtures.setting(db, "usage_profile_v1"))
                assertEquals(if (configured == "live") 1.43 else 2.17,
                    BackupFixtures.text(db, "SELECT fuel_price_per_liter FROM tariff_periods")!!.toDouble(), 0.0)
            }
            // Reset the live state for the next selection.
            BackupDatabaseFiles.deleteWithSideFiles(live)
            live = BackupFixtures.createCurrentDb(context, "bydmate.db")
            BackupFixtures.withDb(live) { seed(it, "live", 1) }
        }
    }

    @Test fun `real Room restore stops publication before swap and restart loads both restored anchors`() = runBlocking(Dispatchers.IO) {
        val sourceName = "restore-sequence.db"
        val source = context.getDatabasePath(sourceName)
        val cut = HybridTripReset(
            wallMs = 20_100, monotonicMs = 1_000, observationRunId = "archived-run",
            frame = ResetFrame("archived-drive", "archived-leg", "installation", null, "native", 15_000,
                1, "archived-writer", 0, null),
            metrics = UsageMetric.entries.associateWith { metric ->
                if (metric == UsageMetric.FUEL) ResetMetric(UsageCutBaseline.CHECKPOINT, 8.0,
                    MetricCoverage(1.0, 3.0, 5_000, false))
                else ResetMetric(UsageCutBaseline.UNAVAILABLE, null, null)
            },
        )
        val archived = listOf(
            TripResetState(20_000, 2.0, 0.5, 42, true, lastChargeId = "77", lastChargeEndMs = 19_000,
                usageResetTs = 20_100, usageWholeDriveId = "archived-drive"),
            TripResetState(20_100, 1.0, 0.3, 17, false, hybridCut = cut, lastChargeId = "88", lastChargeEndMs = 19_000),
        )
        fun open(name: String) = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        fun settings(db: AppDatabase) = SettingsRepository(db.settingsDao(), LocalePreferences(context))
        val sourceRoom = open(sourceName)
        try {
            archived.forEachIndexed { i, state -> settings(sourceRoom).setTripResetState(i + 1, state) }
            sourceRoom.tripDao().insert(TripEntity(startTs = 15_000, endTs = 25_000,
                source = TripSource.NATIVE_POLLING, usageDriveId = "archived-drive", usageLegId = "archived-leg",
                distanceKm = 6.0, fuelLiters = 2.0))
        } finally {
            sourceRoom.close()
        }
        val oldRoom = open("bydmate.db")
        val oldHelper = oldRoom.openHelper
        val oldResets = TripCounterResets(settings(oldRoom))
        val previous = TripResetState(10_000, 4.0, 0.9, 60, false)
        settings(oldRoom).setTripResetState(1, previous)
        settings(oldRoom).setString("currency", "local-currency")
        settings(oldRoom).setString("home_tariff", "0.43")
        oldResets.load()
        val oldSession = SessionPersistence(context)
        oldSession.save(1000, 2000, 45.0, 4.0)
        val bridge = UsageLiveBridge()
        val oldRun = bridge.newServiceRun().also { it.start() }
        val oldRunNeverStarted = bridge.newServiceRun()
        val oldScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val oldUsage = AdaptiveUsageRepository(oldRoom, UsageProfileRepository(oldRoom), { "installation" },
            { 1_000 }, { 100_000 }, oldScope, onLive = oldRun::publish)
        oldUsage.startRun()
        val oldLeg = oldUsage.openNative(3_000, 90_000)
        assertNotNull(oldRoom.usageCheckpointDao().get(oldLeg.driveId, oldLeg.legId))
        val events = mutableListOf<String>()
        val manager = BackupManager(context, oldRoom, AppStrings(context), BackupManager.PREFS_FILES,
            BackupManager.EXCLUDED_PREFS_KEYS, bridge)
        val zip = BackupFixtures.archive(source.readBytes(), BackupPart.ALL)
        try {
            manager.restoreAndRestart(zip, setOf(BackupPart.TABLES), stopTracking = {
                events += "stop"
                assertTrue(oldRoom.isOpen)
                assertSame(oldRun, bridge.publications.value?.owner)
                runBlocking { oldScope.coroutineContext[Job]!!.cancelAndJoin() }
            }, restart = {
                events += "restart"
                assertFalse(oldRoom.isOpen)
                oldRun.start()
                oldRun.publish(null)
                oldRunNeverStarted.start()
                assertNull(bridge.publications.value)
                assertEquals(previous, oldResets.state(1).value)
                assertThrows(CancellationException::class.java) {
                    oldHelper.writableDatabase.execSQL("DELETE FROM settings")
                }
                oldSession.save(1000, 9000, 45.0, 4.0)
                assertNull(SessionPersistence(context).load())
                val restored = open("bydmate.db")
                try {
                    assertEquals("local-currency", runBlocking { settings(restored).getString("currency", "") })
                    assertEquals("0.43", runBlocking { settings(restored).getString("home_tariff", "") })
                    assertNull(runBlocking { restored.usageCheckpointDao().get("live", "leg") })
                    assertNull(runBlocking { restored.usageCheckpointDao().get(oldLeg.driveId, oldLeg.legId) })
                    assertNull(runBlocking { restored.lastStateDao().getCurrent() }?.openTripId)
                    val fresh = TripCounterResets(settings(restored))
                    runBlocking { fresh.load() }
                    assertEquals(archived, (1..2).map { fresh.state(it).value })
                    val restoredUsage = HybridUsageRepository(restored)
                    val crossing = runBlocking { restoredUsage.tripCounter(fresh.state(2).value!!) }
                    assertNull(crossing.fuelLitres)
                    assertTrue(crossing.usageMetrics.getValue(UsageMetric.FUEL).hasUnknown)
                    val freshBridge = UsageLiveBridge()
                    val nextRun = freshBridge.newServiceRun().also { it.start() }
                    assertSame(nextRun, freshBridge.publications.value?.owner)
                } finally {
                    restored.close()
                }
            })
            assertEquals(listOf("stop", "restart"), events)
        } finally {
            oldScope.cancel()
            oldRoom.close()
        }
    }

    @Test fun `full restore checks installation identity and explicit confirmation rebinds learning`() = runBlocking(Dispatchers.IO) {
        val localId = AdaptiveUsageRepository.installationId(context)
        val sourceName = "profile-source.db"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            for ((index, owner) in listOf(localId, "foreign-installation", localId).withIndex()) {
                val confirmed = index != 2
                val source = Room.databaseBuilder(context, AppDatabase::class.java, sourceName).build()
                val profile = UsageProfile(UUID.randomUUID().toString(), owner, 1, confirmed, 12,
                    80.0, 9, null, null, null, UsageConditions.LOW)
                try {
                    UsageProfileRepository(source).save(profile)
                    source.drivingUsageWindowDao().insert(DrivingUsageWindowEntity(
                        id = "observed", profileId = profile.id, driveId = "past-drive", source = "ELECTRIC",
                        startTs = 2_000, endTs = 502_000, startMonotonicMs = 1_000, endMonotonicMs = 501_000,
                        observationRunId = "archive-run", distanceKm = 5.0, observedMs = 500_000, lowKm = 5.0,
                        mediumKm = 0.0, highKm = 0.0, stationaryMs = 0, movingMs = 500_000, temperatureMs = 0,
                        socStart = 80, socEnd = 75, minSoc = 75, maxSoc = 80, driveCompleted = true, fuelLiters = 0.0,
                        energyProvenance = "CONTINUOUS", qualityFlags = 0, policyVersion = 1,
                    ))
                } finally {
                    source.close()
                }
                val file = context.getDatabasePath(sourceName)
                val zip = BackupFixtures.archive(file.readBytes(), BackupPart.ALL, prefs = mapOf(
                    "adaptive_usage_installation" to mapOf("id" to "archive-identity"),
                ))
                BackupDatabaseFiles.deleteWithSideFiles(file)
                manager().restore(zip)
                assertEquals(localId, AdaptiveUsageRepository.installationId(context))
                val room = Room.databaseBuilder(context, AppDatabase::class.java, "bydmate.db").build()
                try {
                    val profiles = UsageProfileRepository(room)
                    assertEquals(profile, profiles.get())
                    val usage = AdaptiveUsageRepository(room, profiles, { localId }, { 1_000 }, { 600_000 }, scope)
                    usage.startRun()
                    assertEquals(owner != localId, usage.state.value.installationMismatch)
                    val evidenceAge = usage.state.value.electric?.latestCompletedWindowAgeMs
                    assertEquals(if (index == 0) 98_000L else null, evidenceAge)
                    if (!confirmed) assertEquals(WithholdingReason.MISSING_CONFIGURATION, usage.state.value.electric?.reason)
                    usage.stopRun()
                    if (index == 1) {
                        val rebound = profiles.confirmSameVehicle(localId, profile, profile.id)
                        assertEquals(12, rebound.batteryReservePercent)
                        usage.startRun()
                        assertFalse(usage.state.value.installationMismatch)
                        assertEquals(98_000L, usage.state.value.electric?.latestCompletedWindowAgeMs)
                        usage.stopRun()
                    }
                } finally {
                    room.close()
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun `schema 23 full archive restores without usage tables`() {
        migration.createDatabase("hybrid-old.db", 23).use { it.execSQL("INSERT INTO settings (key,value) VALUES ('currency','old')") }
        manager().restore(BackupFixtures.archive(context.getDatabasePath("hybrid-old.db").readBytes(), null, schema = 23), BackupPart.ALL)
        BackupDatabaseFiles.migrate(context, live, AppStrings(context))
        BackupFixtures.withDb(live) { db ->
            assertEquals("old", BackupFixtures.setting(db, "currency"))
            assertNull(value(db, "usage_checkpoints"))
            assertNull(value(db, "driving_usage_windows"))
            for (n in 1..2) {
                assertNull(BackupFixtures.setting(db, "trip${n}_usage_cut_v1"))
                assertNull(BackupFixtures.setting(db, "trip${n}_usage_whole_drive_id"))
            }
        }
    }

    @Test fun `corrupt archive leaves checkpoint and history untouched`() {
        val zip = BackupFixtures.archive(byteArrayOf(1, 2, 3), BackupPart.ALL)
        assertThrows(Exception::class.java) {
            manager().restoreAndRestart(zip, BackupPart.ALL, stopTracking = { fail("Stopped for an invalid archive") },
                restart = { fail("Restarted for an invalid archive") })
        }
        BackupFixtures.withDb(live) { db ->
            assertEquals("live", value(db, "usage_checkpoints"))
            assertEquals("live", value(db, "driving_usage_windows"))
            assertEquals("live", value(db, "usage_coverage_gaps"))
        }
    }
}
