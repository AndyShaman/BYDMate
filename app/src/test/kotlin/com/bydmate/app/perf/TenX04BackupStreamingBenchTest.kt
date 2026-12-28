package com.bydmate.app.perf

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.backup.BackupDatabaseFiles
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.backup.BackupPart
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.util.AppStrings
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX04BackupStreamingBenchTest {

    private data class StepMetrics(val ms: Double, val allocMb: Double, val heapDeltaMb: Double)

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private inline fun <T> measureStep(block: () -> T): Pair<T, StepMetrics> {
        val heapBefore = BaselineMetrics.usedHeapMb()
        val allocBefore = BaselineMetrics.threadAllocatedBytes()
        val t0 = System.nanoTime()
        val result = block()
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        val allocMb = (BaselineMetrics.threadAllocatedBytes() - allocBefore) / (1024.0 * 1024.0)
        val heapDeltaMb = (BaselineMetrics.usedHeapMb() - heapBefore).coerceAtLeast(0.0)
        return result to StepMetrics(ms, allocMb, heapDeltaMb)
    }

    private fun emitStep(name: String, m: StepMetrics) {
        BaselineMetrics.emit("B04_BACKUP", "${name}_ms", BaselineMetrics.fmt2(m.ms))
        BaselineMetrics.emit("B04_BACKUP", "${name}_alloc_mb", BaselineMetrics.fmt2(m.allocMb))
        BaselineMetrics.emit("B04_BACKUP", "${name}_heap_delta_mb", BaselineMetrics.fmt2(m.heapDeltaMb))
    }

    /** Warms up Robolectric classloading/shadows on an empty DB so measurements isolate DB-size cost. */
    private fun warmupBackupStack(strings: AppStrings) {
        val dbFile = context.getDatabasePath(AppDatabase.FILE_NAME)
        BackupDatabaseFiles.deleteWithSideFiles(dbFile)
        val warmDb = Room.databaseBuilder(context, AppDatabase::class.java, AppDatabase.FILE_NAME)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()
        try {
            warmDb.openHelper.writableDatabase
            warmDb.query("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            val warmMgr = BackupManager(context, warmDb, strings, listOf("automation"))
            val warmTrim = BackupDatabaseFiles.trimmedCopy(dbFile, BackupPart.ALL, strings, tempDir = context.cacheDir)
            BackupDatabaseFiles.deleteWithSideFiles(warmTrim)
            val warmZip = warmMgr.export(BackupPart.ALL)
            val warmRead = File(context.cacheDir, "warm_read.db")
            warmZip.inputStream().use { BackupManager.readBackupEntries(it, warmRead, strings) }
            BackupDatabaseFiles.deleteWithSideFiles(warmRead)
            warmMgr.restore(warmZip, BackupPart.ALL)
            warmZip.delete()
        } finally {
            runCatching { warmDb.close() }
            BackupDatabaseFiles.deleteWithSideFiles(dbFile)
        }
    }

    private fun populateLargeDb(db: AppDatabase, dbFile: File): Long {
        val sqlDb = db.openHelper.writableDatabase
        val targetBytes = 30L * 1024L * 1024L
        var insertedRows = 0L
        val stmt = sqlDb.compileStatement(
            "INSERT INTO trip_points (trip_id, timestamp, lat, lon, speed_kmh, altitude, battery_power_w, battery_energy_wh, energy_run) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
        )
        val baseTs = 1_750_000_000_000L
        while (dbFile.length() < targetBytes) {
            sqlDb.beginTransaction()
            try {
                for (k in 0 until 25_000) {
                    val idx = insertedRows + k
                    stmt.bindLong(1, (idx % 1000) + 1)
                    stmt.bindLong(2, baseTs + idx * 1000L)
                    stmt.bindDouble(3, 53.9 + (idx % 1000) * 0.0001)
                    stmt.bindDouble(4, 27.56 + (idx % 1000) * 0.0001)
                    stmt.bindDouble(5, 65.5)
                    stmt.bindDouble(6, 210.5)
                    stmt.bindDouble(7, 14_500.0)
                    stmt.bindDouble(8, idx * 4.2)
                    stmt.bindLong(9, 1L)
                    stmt.executeInsert()
                }
                sqlDb.setTransactionSuccessful()
                insertedRows += 25_000
            } finally {
                sqlDb.endTransaction()
            }
            db.query("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        }
        return insertedRows
    }

    @Test
    fun b04_backupManagerStreamingHeapAndLockDuration() {
        val strings = AppStrings(context)
        warmupBackupStack(strings)

        val dbFile = context.getDatabasePath(AppDatabase.FILE_NAME)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, AppDatabase.FILE_NAME)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()

        try {
            val insertedRows = populateLargeDb(db, dbFile)
            val dbSizeMb = dbFile.length() / (1024.0 * 1024.0)
            assertTrue("DB must be >= 30 MB, got $dbSizeMb MB", dbSizeMb >= 30.0)

            val manager = BackupManager(context, db, strings, listOf("automation"))

            val (trimmed, trim) = measureStep {
                BackupDatabaseFiles.trimmedCopy(dbFile, BackupPart.ALL, strings, tempDir = context.cacheDir)
            }
            assertTrue(trimmed.length() > 0L)
            BackupDatabaseFiles.deleteWithSideFiles(trimmed)

            val (zipFile, export) = measureStep { manager.export(BackupPart.ALL) }
            val zipSizeMb = zipFile.length() / (1024.0 * 1024.0)

            val readDest = File(context.cacheDir, "bench_read.db")
            val (entries, read) = measureStep {
                zipFile.inputStream().use { BackupManager.readBackupEntries(it, readDest, strings) }
            }
            assertTrue(entries.dbSizeBytes > 0L && readDest.length() == entries.dbSizeBytes)
            BackupDatabaseFiles.deleteWithSideFiles(readDest)

            val (_, restore) = measureStep { manager.restore(zipFile, BackupPart.ALL) }
            zipFile.delete()

            BaselineMetrics.emit("B04_BACKUP", "db_size_mb", BaselineMetrics.fmt2(dbSizeMb))
            BaselineMetrics.emit("B04_BACKUP", "trip_points_rows", insertedRows)
            BaselineMetrics.emit("B04_BACKUP", "zip_size_mb", BaselineMetrics.fmt2(zipSizeMb))
            emitStep("trimmedCopy", trim)
            emitStep("export", export)
            emitStep("readBackupEntries", read)
            emitStep("restore", restore)
            BaselineMetrics.emit("B04_BACKUP", "export_plus_restore_ms", BaselineMetrics.fmt2(export.ms + restore.ms))

            assertTrue("trimmedCopy alloc too high: ${trim.allocMb} MB", trim.allocMb < 5.0)
            assertTrue("export alloc too high: ${export.allocMb} MB", export.allocMb < 5.0)
            assertTrue("readBackupEntries alloc too high: ${read.allocMb} MB", read.allocMb < 5.0)
            assertTrue("restore alloc too high: ${restore.allocMb} MB", restore.allocMb < 5.0)
            assertTrue("cacheDir leaked backup temp files", context.cacheDir.list().orEmpty().none { it.startsWith("backup_") })
            assertTrue("db dir leaked .tmp files", dbFile.parentFile?.list().orEmpty().none { it.contains(".tmp") })
        } finally {
            runCatching { db.close() }
            BackupDatabaseFiles.deleteWithSideFiles(dbFile)
        }
    }
}
