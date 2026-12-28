package com.bydmate.app.data.backup

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.backup.BackupFixtures.count
import com.bydmate.app.data.backup.BackupFixtures.setting
import com.bydmate.app.data.backup.BackupFixtures.text
import com.bydmate.app.data.local.DataThinningWorker
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.util.AppStrings
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Verifies streaming backup/restore round-trip integrity, lock duration, and temp-file cleanup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BackupStreamingSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val appDatabase = mockk<AppDatabase>(relaxed = true)
    private val supportDb = mockk<SupportSQLiteDatabase>(relaxed = true)
    private val strings get() = AppStrings(context)
    private lateinit var liveDb: File

    private fun manager() =
        BackupManager(context, appDatabase, strings, BackupManager.PREFS_FILES, BackupManager.EXCLUDED_PREFS_KEYS)

    @Before
    fun setUp() {
        every { appDatabase.openHelper.writableDatabase } returns supportDb
        every { appDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)", null) } answers { BackupFixtures.checkpointCursor() }
        liveDb = BackupFixtures.createCurrentDb(context, "bydmate.db")
        BackupFixtures.withDb(liveDb) { BackupFixtures.seedCurrent(it, "origin", 11L, token = "secret-origin-token") }
        context.getSharedPreferences("automation", Context.MODE_PRIVATE).edit().putString("pref_key", "origin_val").commit()
        context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun assertNoLeakedTempFiles() {
        val leakedCache = context.cacheDir.list().orEmpty().filter { it.startsWith("backup_") }
        val leakedDbTmp = liveDb.parentFile?.list().orEmpty().filter { it.contains(".tmp") }
        assertEquals("Leaked cacheDir temp files", emptyList<String>(), leakedCache)
        assertEquals("Leaked DB dir temp files", emptyList<String>(), leakedDbTmp)
    }

    @Test
    fun `full streaming round-trip export and restore preserves all data without temp leaks`() {
        val zip = manager().export(BackupPart.ALL)
        assertNoLeakedTempFiles()

        // Overwrite live DB and prefs with different state, then restore from the exported zip.
        BackupFixtures.withDb(liveDb) { db ->
            db.execSQL("DELETE FROM trips")
            db.execSQL("DELETE FROM settings")
            BackupFixtures.setSetting(db, "currency", "overwritten")
        }
        context.getSharedPreferences("automation", Context.MODE_PRIVATE).edit().putString("pref_key", "overwritten").commit()

        manager().restore(zip, BackupPart.ALL)

        BackupFixtures.withDb(liveDb) { db ->
            assertEquals("origin", text(db, "SELECT source FROM trips WHERE id = 11"))
            assertEquals("origin", setting(db, "currency"))
            assertEquals("secret-origin-token", setting(db, "tg_backup_token"))
            assertNull(setting(db, "last_known_soc"))
            assertEquals(0, count(db, "last_state"))
        }
        assertEquals("origin_val", context.getSharedPreferences("automation", Context.MODE_PRIVATE).getString("pref_key", null))
        assertNoLeakedTempFiles()
        zip.delete()
    }

    @Test
    fun `partial export settings and streaming mergeAndSwap scrubs secrets and preserves history`() {
        val zip = manager().export(setOf(BackupPart.SETTINGS))
        assertNoLeakedTempFiles()

        // Verify raw archive and extracted DB hold zero trace of the secret token (secure_delete + VACUUM).
        val tokenBytes = "secret-origin-token".toByteArray()
        assertFalse(zip.readBytes().containsSequence(tokenBytes))
        assertFalse(BackupFixtures.entryBytes(zip, "bydmate.part.db")!!.containsSequence(tokenBytes))

        // Mutate live DB to a distinct state, then merge only SETTINGS from the partial zip.
        BackupFixtures.withDb(liveDb) { db ->
            db.execSQL("UPDATE trips SET source = 'live_history'")
            db.execSQL("UPDATE places SET name = 'live_place'")
            BackupFixtures.setSetting(db, "currency", "live_currency")
            BackupFixtures.setSetting(db, "tg_backup_token", "live-secret-token")
        }
        context.getSharedPreferences("automation", Context.MODE_PRIVATE).edit().putString("pref_key", "live_pref").commit()

        manager().restore(zip, setOf(BackupPart.SETTINGS))

        BackupFixtures.withDb(liveDb) { db ->
            assertEquals("origin", text(db, "SELECT name FROM places"))
            assertEquals("origin", setting(db, "currency"))
            assertEquals("live_history", text(db, "SELECT source FROM trips"))
            assertEquals("live-secret-token", setting(db, "tg_backup_token"))
        }
        assertEquals("origin_val", context.getSharedPreferences("automation", Context.MODE_PRIVATE).getString("pref_key", null))
        assertNoLeakedTempFiles()
        zip.delete()
    }

    @Test
    fun `export releases live DB write transaction before trimming and zipping`() {
        var txActive = false
        var endedCount = 0
        var txActiveDuringTrim: Boolean? = null
        every { supportDb.beginTransaction() } answers { txActive = true }
        every { supportDb.endTransaction() } answers {
            txActive = false
            endedCount++
        }

        mockkObject(BackupDatabaseFiles)
        try {
            every { BackupDatabaseFiles.trimmedCopy(any(), any(), any(), any()) } answers {
                txActiveDuringTrim = txActive
                callOriginal()
            }

            val zip = manager().export(BackupPart.ALL)

            assertFalse("Write transaction must already be closed when trimmedCopy starts", txActiveDuringTrim ?: true)
            assertFalse(txActive)
            assertEquals(1, endedCount)
            assertNoLeakedTempFiles()
            zip.delete()
        } finally {
            unmockkObject(BackupDatabaseFiles)
        }
    }

    @Test
    fun `restore clears thinning watermarks and energydata sync state so unchanged source still re-syncs`() {
        val zip = manager().export(BackupPart.ALL)
        val thinPrefs = context.getSharedPreferences(DataThinningWorker.PREFS_NAME, Context.MODE_PRIVATE)
        thinPrefs.edit()
            .putLong(DataThinningWorker.KEY_TRIP_30D, 999_999_999_000L)
            .putLong(DataThinningWorker.KEY_CHARGE_7D, 999_999_999_000L)
            .commit()

        val fakeEnergyDir = tmp.newFolder("energy_unchanged_after_restore")
        File(fakeEnergyDir, "EC_database.db").writeBytes(ByteArray(64) { 1 })
        val reader = object : EnergyDataReader(context) {
            override fun energyDataDir(): File = fakeEnergyDir
        }
        reader.markSourceProcessed(context)
        context.getSharedPreferences("energydata_sync", Context.MODE_PRIVATE).edit()
            .putLong("prefixWatermark", 1_700_000_000L)
            .putInt("prefixCount", 50)
            .putString("prefixDigest", "deadbeef")
            .commit()
        assertFalse("Before restore, unchanged BYD source file reports no change", reader.peekSourceChanged(context))

        manager().restore(zip, BackupPart.ALL)

        assertEquals(0L, thinPrefs.getLong(DataThinningWorker.KEY_TRIP_30D, 0L))
        assertEquals(0L, thinPrefs.getLong(DataThinningWorker.KEY_CHARGE_7D, 0L))
        assertNull(reader.loadPrefixDigest(context))
        assertTrue("After restore, unchanged BYD source file must re-trigger sync", reader.peekSourceChanged(context))
        zip.delete()
    }

    @Test
    fun `failed export leaves zero temp files in cacheDir`() {
        every { appDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)", null) } answers {
            BackupFixtures.checkpointCursor(busy = 1)
        }

        assertThrows(IllegalStateException::class.java) { manager().export(BackupPart.ALL) }

        assertNoLeakedTempFiles()
    }

    @Test
    fun `failed restore on malformed prefs deletes streamed tmpDbFile and side files`() {
        val zip = File(tmp.root, "bad_prefs.zip")
        ZipOutputStream(FileOutputStream(zip)).use { z ->
            z.putNextEntry(ZipEntry("bydmate.db"))
            z.write(liveDb.readBytes())
            z.closeEntry()
            z.putNextEntry(ZipEntry("prefs.json"))
            z.write("not-valid-json".toByteArray())
            z.closeEntry()
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write("""{"appVersionCode":1,"dbSchemaVersion":${AppDatabase.SCHEMA_VERSION},"createdAt":0}""".toByteArray())
            z.closeEntry()
        }
        val liveBefore = liveDb.readBytes()

        assertThrows(Exception::class.java) { manager().restore(zip, BackupPart.ALL) }

        assertEquals(liveBefore.size, liveDb.readBytes().size)
        assertNoLeakedTempFiles()
    }

    @Test
    fun `trimmedCopy cleans up temp copy on corrupt source file`() {
        val corrupt = File(tmp.root, "corrupt.db").apply { writeText("not a sqlite database") }

        assertThrows(Exception::class.java) {
            BackupDatabaseFiles.trimmedCopy(corrupt, BackupPart.ALL, strings, tempDir = context.cacheDir)
        }

        assertNoLeakedTempFiles()
    }

    private fun ByteArray.containsSequence(needle: ByteArray): Boolean =
        (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }
}
