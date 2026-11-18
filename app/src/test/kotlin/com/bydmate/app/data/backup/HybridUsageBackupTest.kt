package com.bydmate.app.data.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.util.AppStrings
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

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
        db.execSQL("INSERT INTO driving_usage_windows (id,profile_id,drive_id,source,start_ts,end_ts,distance_km,observed_ms,low_km,medium_km,high_km,stationary_ms,moving_ms,temperature_ms,energy_provenance,quality_flags,policy_version) VALUES ('$tag','profile','$tag','test',1,2,3,4,1,1,1,0,4,0,'test',0,1)")
        db.execSQL("INSERT INTO usage_coverage_gaps (id,profile_id,drive_id,start_ts,end_ts,affected_metrics,reason) VALUES ('$tag','profile','$tag',1,2,1,'missing')")
        db.execSQL("INSERT INTO usage_checkpoints (drive_id,leg_id,installation_id,generation,start_ts,odometer_start_provenance,odometer_end_provenance,status,fuel_ownership,electric_ownership,engine_distance_provenance) VALUES ('$tag','leg','private',1,1,'unknown','unknown','active','unknown','unknown','unknown')")
    }
    private fun value(db: SQLiteDatabase, table: String) = BackupFixtures.text(db, "SELECT ${if (table == "usage_checkpoints") "drive_id" else "id"} FROM $table LIMIT 1")

    @Test fun `every export selection includes only selected history and never checkpoints`() {
        for (mask in 1..7) {
            val parts = BackupPart.entries.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet()
            val zip = manager().export(parts)
            val entry = if (parts == BackupPart.ALL) "bydmate.db" else "bydmate.part.db"
            BackupFixtures.withDb(BackupFixtures.openEntryDb(zip, entry, tmp.root)) { db ->
                for (table in listOf("driving_usage_windows", "usage_coverage_gaps"))
                    assertEquals("$parts $table", if (BackupPart.TABLES in parts) "live" else null, value(db, table))
                assertNull("$parts checkpoint", value(db, "usage_checkpoints"))
            }
        }
        BackupFixtures.withDb(live) { assertEquals("live", value(it, "usage_checkpoints")) }
        assertFalse("adaptive_usage_installation" in BackupManager.PREFS_FILES)
    }

    @Test fun `full and partial restores clear checkpoints and preserve unselected history`() {
        for (parts in listOf(BackupPart.ALL, setOf(BackupPart.TABLES), setOf(BackupPart.SETTINGS), setOf(BackupPart.KEYS))) {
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
                assertEquals(if (BackupPart.SETTINGS in parts) "archive" else "live", BackupFixtures.setting(db, "currency"))
            }
            // Reset the live state for the next selection.
            BackupDatabaseFiles.deleteWithSideFiles(live)
            live = BackupFixtures.createCurrentDb(context, "bydmate.db")
            BackupFixtures.withDb(live) { seed(it, "live", 1) }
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
        }
    }

    @Test fun `corrupt archive leaves checkpoint and history untouched`() {
        assertThrows(Exception::class.java) { manager().restore(BackupFixtures.archive(byteArrayOf(1, 2, 3), BackupPart.ALL), BackupPart.ALL) }
        BackupFixtures.withDb(live) { db ->
            assertEquals("live", value(db, "usage_checkpoints"))
            assertEquals("live", value(db, "driving_usage_windows"))
            assertEquals("live", value(db, "usage_coverage_gaps"))
        }
    }
}
