package com.bydmate.app.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.bydmate.app.data.local.dao.LinkedTripStats
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

data class BydTripRecord(
    val id: Long,
    val startTimestamp: Long,
    val endTimestamp: Long,
    val duration: Long,       // seconds
    val tripKm: Double,       // distance
    val electricityKwh: Double // BYD's own estimate
)

/** Cheap aggregate over BYD's EnergyConsumption table for steady-state sync checks. */
data class EnergyDataSummary(
    val count: Int,
    val maxId: Long?,
    val minStartTimestamp: Long? = null,
)

/** Cryptographic digest of all `(id, start_timestamp)` rows at or below [watermarkSec]. */
data class EnergyDataPrefixDigest(
    val watermarkSec: Long,
    val rowCount: Int,
    val sha256Hex: String,
)

/** Result of a single-copy snapshot read of BYD's energydata DB during incremental sync. */
data class EnergyDataSyncSnapshot(
    val summary: EnergyDataSummary,
    val steadyStateVerified: Boolean,
    val nextPrefixDigest: EnergyDataPrefixDigest?,
    val incrementalRecords: List<BydTripRecord>,
    val allRecords: List<BydTripRecord>?,
    val loaded: Boolean = true,
)

/**
 * Reads BYD trip history from the energydata directory.
 *
 * /storage/emulated/0/energydata is a DIRECTORY containing .db files.
 * On DiLink, the main file is typically EC_database.db.
 *
 * Strategy:
 * 1. Try listFiles() to find .db files
 * 2. If listFiles() returns null (permission issue on Android 11+),
 *    try known filenames directly (EC_database.db)
 * 3. Copy to app-local storage to avoid locking BYD's database
 * 4. Read EnergyConsumption table from the local copy
 */
@Singleton
open class EnergyDataReader @Inject constructor(
    @ApplicationContext private val context: Context
) {

    companion object {
        private const val TAG = "EnergyDataReader"
        private const val SYNC_PREFS = "energydata_sync"
        private const val KEY_PREFIX_WATERMARK = "prefixWatermark"
        private const val KEY_PREFIX_COUNT = "prefixCount"
        private const val KEY_PREFIX_DIGEST = "prefixDigest"
        private const val ENERGY_DIR_PATH = "/storage/emulated/0/energydata"
        private const val LOCAL_DB_NAME = "vehicle_ec.db"
        private const val AVAILABILITY_CACHE_TTL_MS = 5_000L
        // Known BYD energy database filenames
        private val KNOWN_DB_NAMES = listOf(
            "EC_database.db",
            "energydata.db",
            "energy.db",
            "EnergyConsumption.db"
        )

        /**
         * Clears both the source-file change fingerprint and the verified prefix digest so
         * after a backup restore the next sync runs even if the BYD DB file has not changed
         * on disk since before the restore, and performs a full #348 scan.
         */
        internal fun clearSyncState(context: Context, synchronous: Boolean = false): Boolean {
            val editor = context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE).edit()
                .remove("lastModified")
                .remove("fileSize")
                .remove("filePath")
                .remove(KEY_PREFIX_WATERMARK)
                .remove(KEY_PREFIX_COUNT)
                .remove(KEY_PREFIX_DIGEST)
            return if (synchronous) editor.commit() else { editor.apply(); true }
        }
    }

    /**
     * Read-only change detector. Does NOT mutate watermark — caller must invoke
     * [markSourceProcessed] only after a successful sync, so a failed import
     * does not silently skip the next event.
     */
    fun peekSourceChanged(context: Context): Boolean {
        availabilityCache = null
        val prefs = context.getSharedPreferences("energydata_sync", Context.MODE_PRIVATE)
        val dir = energyDataDir()
        if (!dir.exists()) return false

        val sourceDb = findSourceDb(dir) ?: return false
        // WAL-aware (AC-04): a live DB may keep new trips wal-only for a long time —
        // the main file alone can read as "unchanged". Same formula as sourceFingerprint().
        val (modified, size) = fingerprintOf(dir, sourceDb)

        val storedModified = prefs.getLong("lastModified", 0L)
        val storedSize = prefs.getLong("fileSize", 0L)
        val storedPath = prefs.getString("filePath", "") ?: ""

        return modified != storedModified ||
            size != storedSize ||
            sourceDb.absolutePath != storedPath
    }

    /** Persist current source-file fingerprint. Call only after successful import. */
    fun markSourceProcessed(context: Context) {
        availabilityCache = null
        val dir = energyDataDir()
        if (!dir.exists()) return
        val sourceDb = findSourceDb(dir) ?: return
        val (modified, size) = fingerprintOf(dir, sourceDb)
        context.getSharedPreferences("energydata_sync", Context.MODE_PRIVATE).edit()
            .putLong("lastModified", modified)
            .putLong("fileSize", size)
            .putString("filePath", sourceDb.absolutePath)
            .apply()
    }

    /** Force re-detection on next [peekSourceChanged]. Used by one-shot recovery flows. */
    fun resetWatermark(context: Context) {
        availabilityCache = null
        clearSyncState(context, synchronous = false)
    }

    /** Loads the last verified prefix digest of BYD's EnergyConsumption table, if present. */
    fun loadPrefixDigest(context: Context): EnergyDataPrefixDigest? {
        val prefs = context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
        val hex = prefs.getString(KEY_PREFIX_DIGEST, null) ?: return null
        val watermark = prefs.getLong(KEY_PREFIX_WATERMARK, -1L)
        val count = prefs.getInt(KEY_PREFIX_COUNT, -1)
        if (watermark < 0L || count < 0) return null
        return EnergyDataPrefixDigest(watermarkSec = watermark, rowCount = count, sha256Hex = hex)
    }

    /** Persists the verified prefix digest after a sync commits cleanly. */
    fun savePrefixDigest(context: Context, digest: EnergyDataPrefixDigest) {
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_PREFIX_WATERMARK, digest.watermarkSec)
            .putInt(KEY_PREFIX_COUNT, digest.rowCount)
            .putString(KEY_PREFIX_DIGEST, digest.sha256Hex)
            .apply()
    }

    /**
     * Single-copy sync reader: copies BYD's DB + WAL sidecars once, verifies whether every
     * `(id, start_timestamp)` at or below [sinceTimestampSec] matches [expectedPrefix], and
     * reads either incremental rows (`steadyStateVerified == true`) or all rows from the same
     * open SQLite snapshot.
     */
    open suspend fun readSyncSnapshot(
        sinceTimestampSec: Long,
        expectedPrefix: EnergyDataPrefixDigest?,
        localStats: LinkedTripStats?,
        maxKnownId: Long,
        nowSec: Long,
    ): EnergyDataSyncSnapshot? = withContext(Dispatchers.IO) {
        val energyDir = energyDataDir()
        val sourceDb = if (energyDir.exists()) findSourceDb(energyDir) else null
        if (sourceDb == null) return@withContext emptySyncSnapshot()
        val localDb = copyToLocal(sourceDb)
        SQLiteDatabase.openDatabase(localDb.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            buildSyncSnapshot(database, sinceTimestampSec, expectedPrefix, localStats, maxKnownId, nowSec)
        }
    }

    /**
     * Cheap single-row summary (COUNT, MAX(_id), MIN(start_timestamp)) over live rows in BYD's DB.
     * Used by [HistoryImporter] to confirm steady-state without reading the whole table.
     */
    open suspend fun readSourceSummary(): EnergyDataSummary? = withContext(Dispatchers.IO) {
        val energyDir = energyDataDir()
        if (!energyDir.exists()) return@withContext null
        val sourceDb = findSourceDb(energyDir) ?: return@withContext null
        val localDb = copyToLocal(sourceDb)
        val db = SQLiteDatabase.openDatabase(localDb.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        db.use { database ->
            database.rawQuery(
                """SELECT COUNT(*), MAX(_id), MIN(start_timestamp)
                   FROM EnergyConsumption
                   WHERE is_deleted = 0""",
                null,
            ).use { c ->
                if (!c.moveToFirst()) return@use null
                EnergyDataSummary(
                    count = c.getInt(0),
                    maxId = if (c.isNull(1)) null else c.getLong(1),
                    minStartTimestamp = if (c.isNull(2)) null else c.getLong(2),
                )
            }
        }
    }

    suspend fun readTripsSince(sinceTimestampSec: Long): List<BydTripRecord> = withContext(Dispatchers.IO) {
        val energyDir = energyDataDir()
        if (!energyDir.exists()) {
            Log.i(TAG, "readTripsSince($sinceTimestampSec): directory ${energyDir.path} missing — empty")
            return@withContext emptyList()
        }

        val sourceDb = findSourceDb(energyDir)
            ?: run {
                Log.i(TAG, "readTripsSince: no .db files in ${energyDir.path} (Song / non-Leopard?) — empty")
                return@withContext emptyList()
            }
        Log.i(TAG, "readTripsSince($sinceTimestampSec): source=${sourceDb.name} size=${sourceDb.length()}B")

        val localDb = copyToLocal(sourceDb)
        // READWRITE on our private copy: read-only open cannot replay the -wal sidecar.
        val db = SQLiteDatabase.openDatabase(localDb.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        db.use { database ->
            val results = queryTripsSince(database, sinceTimestampSec)
            val zeroKm = results.count { it.tripKm <= 0.0 }
            Log.i(TAG, "readTripsSince: ${results.size} rows (${zeroKm} zero-km / idle drain)")
            results
        }
    }

    suspend fun readTrips(): List<BydTripRecord> = withContext(Dispatchers.IO) {
        val energyDir = energyDataDir()
        if (!energyDir.exists()) {
            Log.w(TAG, "readTrips: directory ${energyDir.path} missing — throwing")
            throw EnergyDataException("Директория energydata не найдена: ${energyDir.path}")
        }

        val sourceDb = findSourceDb(energyDir)
            ?: run {
                Log.w(TAG, "readTrips: no .db files in ${energyDir.path} — throwing")
                throw EnergyDataException("Не найдены файлы БД в ${energyDir.path}")
            }
        Log.i(TAG, "readTrips: source=${sourceDb.name} size=${sourceDb.length()}B")

        val localDb = copyToLocal(sourceDb)
        val results = readTripsFromDb(localDb)
        val zeroKm = results.count { it.tripKm <= 0.0 }
        Log.i(TAG, "readTrips: ${results.size} rows (${zeroKm} zero-km / idle drain)")
        results
    }

    /** Hook for tests to swap the dir. Default points at the real ENERGY_DIR_PATH. */
    internal open fun energyDataDir(): File = File(ENERGY_DIR_PATH)

    @Volatile private var availabilityCache: Triple<String, Long, Boolean>? = null

    /**
     * Phase 1.5 mode switch: does the BYD energydata directory hold a readable trips DB?
     * Cached for [AVAILABILITY_CACHE_TTL_MS] per directory path so 1 Hz ticks in TripRecorder
     * do not stat the flash filesystem every second.
     */
    fun isAvailable(): Boolean {
        val dir = energyDataDir()
        val now = com.bydmate.app.diagnostics.PerfMetrics.elapsedMs
        availabilityCache?.let { (cachedPath, cachedAt, cachedVal) ->
            if (cachedPath == dir.path && now >= cachedAt && now - cachedAt < AVAILABILITY_CACHE_TTL_MS) {
                return cachedVal
            }
        }
        val available = dir.exists() && dir.isDirectory &&
            findSourceDb(dir)?.let { it.canRead() && it.length() >= 16 } == true
        availabilityCache = Triple(dir.path, now, available)
        return available
    }

    /**
     * Fingerprint (lastModified, length) of the energydata DB currently on disk, or null
     * when no DB is present. Consumed by the dead-leftover detector (issue #63).
     *
     * The SQLite WAL sidecar is folded in (summed) so a live DB whose checkpoint is
     * deferred — main file frozen, all writes landing in -wal — still reads as changing.
     * An absent -wal contributes zeros, keeping the plain-file fingerprint intact.
     */
    fun sourceFingerprint(): Pair<Long, Long>? {
        val dir = energyDataDir()
        if (!dir.exists() || !dir.isDirectory) return null
        val db = findSourceDb(dir) ?: return null
        return fingerprintOf(dir, db)
    }

    /**
     * Wall-clock mtime of the energydata DB on disk (the newer of the main file and its WAL
     * sidecar), or null when no DB is present. Consumed by the dead-leftover detector (#148).
     *
     * Deliberately separate from [sourceFingerprint]: that pair's first component is the SUM of the
     * two mtimes — a fine change marker, but meaningless against System.currentTimeMillis(), so it
     * must never be used to judge how old the file is.
     *
     * File.lastModified() answers 0 when the stat fails (and for an absent -wal), which as a
     * timestamp means 1970 — an unknown mtime would read as the oldest file imaginable. Hence 0 is
     * reported as null ("age unknown"), never as a date.
     */
    fun sourceLastModifiedMs(): Long? {
        val dir = energyDataDir()
        if (!dir.exists() || !dir.isDirectory) return null
        val db = findSourceDb(dir) ?: return null
        val wal = File(dir, db.name + "-wal")
        return maxOf(db.lastModified(), wal.lastModified()).takeIf { it > 0L }
    }

    private fun findSourceDb(dir: File): File? = findDbViaListFiles(dir) ?: findDbViaKnownNames(dir)

    /** (mtime sum, length sum) of [db] and its -wal sidecar; an absent -wal adds zeros. */
    private fun fingerprintOf(dir: File, db: File): Pair<Long, Long> {
        val wal = File(dir, db.name + "-wal")
        return (db.lastModified() + wal.lastModified()) to (db.length() + wal.length())
    }

    private fun findDbViaListFiles(dir: File): File? {
        val allFiles = dir.listFiles() ?: return null
        return allFiles
            .filter { it.isFile && (it.name.endsWith(".db", true) || it.name.endsWith(".sqlite", true)) }
            .maxByOrNull { it.lastModified() }
    }

    private fun findDbViaKnownNames(dir: File): File? {
        return KNOWN_DB_NAMES
            .map { File(dir, it) }
            .firstOrNull { it.exists() && it.length() > 0 }
    }

    internal open fun copyToLocal(source: File): File {
        val extDir = context.getExternalFilesDir(null)
            ?: throw EnergyDataException("ExternalFilesDir не доступен")
        val localFile = File(extDir, LOCAL_DB_NAME)
        copyFile(source, localFile)
        // WAL may hold committed trips the main file does not have yet (AC-04):
        // copy the sidecars (or drop stale local ones) so SQLite replays them.
        // A torn -wal copy is safe: replay stops at the first bad frame checksum.
        for (suffix in listOf("-wal", "-shm")) {
            val sidecar = File(source.parentFile, source.name + suffix)
            val localSidecar = File(extDir, LOCAL_DB_NAME + suffix)
            if (sidecar.exists()) copyFile(sidecar, localSidecar) else localSidecar.delete()
        }
        return localFile
    }

    private fun copyFile(from: File, to: File) {
        FileInputStream(from).use { input ->
            FileOutputStream(to).use { output -> input.copyTo(output) }
        }
    }

    private fun readTripsFromDb(dbFile: File): List<BydTripRecord> {
        // READWRITE on our private copy: read-only open cannot replay the -wal sidecar.
        val db = SQLiteDatabase.openDatabase(
            dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE
        )
        return db.use { database ->
            val cursor = database.rawQuery(
                """SELECT _id, start_timestamp, end_timestamp, duration, trip, electricity
                   FROM EnergyConsumption
                   WHERE is_deleted = 0
                   ORDER BY start_timestamp DESC""",
                null
            )
            val results = mutableListOf<BydTripRecord>()
            cursor.use { c ->
                val colId = c.getColumnIndexOrThrow("_id")
                val colStart = c.getColumnIndexOrThrow("start_timestamp")
                val colEnd = c.getColumnIndexOrThrow("end_timestamp")
                val colDuration = c.getColumnIndexOrThrow("duration")
                val colTrip = c.getColumnIndexOrThrow("trip")
                val colElectricity = c.getColumnIndexOrThrow("electricity")

                while (c.moveToNext()) {
                    results.add(
                        BydTripRecord(
                            id = c.getLong(colId),
                            startTimestamp = c.getLong(colStart),
                            endTimestamp = c.getLong(colEnd),
                            duration = c.getLong(colDuration),
                            tripKm = c.getDouble(colTrip),
                            electricityKwh = c.getDouble(colElectricity)
                        )
                    )
                }
            }
            results
        }
    }
}

/** Thrown when BYD energy data is unavailable or unreadable. */
class EnergyDataException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

private data class EnergyIndexScan(
    val summary: EnergyDataSummary,
    val prefixCount: Int,
    val prefixHex: String,
    val allNonFutureCount: Int,
    val allNonFutureHex: String,
    val maxNonFutureTs: Long,
    val hasFutureRow: Boolean,
    val hasNewRowIdCollision: Boolean,
)

private fun queryTripsSince(database: SQLiteDatabase, sinceTimestampSec: Long): List<BydTripRecord> {
    val cursor = database.rawQuery(
        """SELECT _id, start_timestamp, end_timestamp, duration, trip, electricity
           FROM EnergyConsumption
           WHERE is_deleted = 0 AND start_timestamp > ?
           ORDER BY start_timestamp""",
        arrayOf(sinceTimestampSec.toString()),
    )
    val results = mutableListOf<BydTripRecord>()
    cursor.use { c ->
        while (c.moveToNext()) {
            results.add(
                BydTripRecord(
                    id = c.getLong(0),
                    startTimestamp = c.getLong(1),
                    endTimestamp = c.getLong(2),
                    duration = c.getLong(3),
                    tripKm = c.getDouble(4),
                    electricityKwh = c.getDouble(5),
                )
            )
        }
    }
    return results
}

private fun emptySyncSnapshot(): EnergyDataSyncSnapshot = EnergyDataSyncSnapshot(
    summary = EnergyDataSummary(0, null, null),
    steadyStateVerified = false,
    nextPrefixDigest = null,
    incrementalRecords = emptyList(),
    allRecords = emptyList(),
)

@Suppress("LongParameterList") // single-copy snapshot decision helper
private fun buildSyncSnapshot(
    database: SQLiteDatabase,
    sinceTimestampSec: Long,
    expectedPrefix: EnergyDataPrefixDigest?,
    localStats: LinkedTripStats?,
    maxKnownId: Long,
    nowSec: Long,
): EnergyDataSyncSnapshot {
    val scan = scanEnergyIndex(database, sinceTimestampSec, maxKnownId, nowSec + HistoryImporter.FUTURE_SKEW_SEC)
    val prefixMatches = expectedPrefix != null &&
        expectedPrefix.watermarkSec == sinceTimestampSec &&
        expectedPrefix.rowCount == scan.prefixCount &&
        expectedPrefix.sha256Hex == scan.prefixHex
    val summarySteady = localStats != null &&
        HistoryImporterBatchSupport.isSummarySteadyState(scan.summary, localStats, maxKnownId)
    val steadyState = prefixMatches && !scan.hasNewRowIdCollision && summarySteady
    val nextDigest = if (!scan.hasFutureRow) {
        EnergyDataPrefixDigest(
            watermarkSec = maxOf(sinceTimestampSec, scan.maxNonFutureTs),
            rowCount = scan.allNonFutureCount,
            sha256Hex = scan.allNonFutureHex,
        )
    } else {
        null
    }
    if (steadyState) {
        return EnergyDataSyncSnapshot(
            summary = scan.summary,
            steadyStateVerified = true,
            nextPrefixDigest = nextDigest,
            incrementalRecords = queryTripsSince(database, sinceTimestampSec),
            allRecords = null,
        )
    }
    val all = queryTripsSince(database, 0L)
    return EnergyDataSyncSnapshot(
        summary = scan.summary,
        steadyStateVerified = false,
        nextPrefixDigest = nextDigest,
        incrementalRecords = all.filter { it.startTimestamp > sinceTimestampSec },
        allRecords = all,
    )
}

private class EnergyIndexAccumulator(
    private val sinceTimestampSec: Long,
    private val maxKnownId: Long,
    private val maxAllowedSec: Long,
) {
    private val prefixMd = MessageDigest.getInstance("SHA-256")
    private val allMd = MessageDigest.getInstance("SHA-256")
    private val pairBuf = ByteArray(16)
    private var count = 0
    private var maxId: Long? = null
    private var minStart: Long? = null
    private var prefixCount = 0
    private var allNonFutureCount = 0
    private var maxNonFutureTs = 0L
    private var hasFutureRow = false
    private var hasNewRowIdCollision = false

    fun accept(id: Long, startTs: Long) {
        count++
        if (maxId == null || id > maxId!!) maxId = id
        if (minStart == null || startTs < minStart!!) minStart = startTs
        putLongPairBe(pairBuf, id, startTs)
        if (startTs <= sinceTimestampSec) {
            prefixMd.update(pairBuf)
            prefixCount++
        }
        if (startTs > maxAllowedSec) {
            hasFutureRow = true
            return
        }
        allMd.update(pairBuf)
        allNonFutureCount++
        if (startTs > maxNonFutureTs) maxNonFutureTs = startTs
        if (startTs > sinceTimestampSec && id <= maxKnownId) hasNewRowIdCollision = true
    }

    fun finish(): EnergyIndexScan = EnergyIndexScan(
        summary = EnergyDataSummary(count = count, maxId = maxId, minStartTimestamp = minStart),
        prefixCount = prefixCount,
        prefixHex = digestHex(prefixMd),
        allNonFutureCount = allNonFutureCount,
        allNonFutureHex = digestHex(allMd),
        maxNonFutureTs = maxNonFutureTs,
        hasFutureRow = hasFutureRow,
        hasNewRowIdCollision = hasNewRowIdCollision,
    )
}

private fun scanEnergyIndex(
    database: SQLiteDatabase,
    sinceTimestampSec: Long,
    maxKnownId: Long,
    maxAllowedSec: Long,
): EnergyIndexScan {
    val acc = EnergyIndexAccumulator(sinceTimestampSec, maxKnownId, maxAllowedSec)
    database.rawQuery(
        "SELECT _id, start_timestamp FROM EnergyConsumption WHERE is_deleted = 0 ORDER BY _id",
        null,
    ).use { c ->
        while (c.moveToNext()) acc.accept(c.getLong(0), c.getLong(1))
    }
    return acc.finish()
}

private fun putLongPairBe(buf: ByteArray, a: Long, b: Long) {
    for (i in 0 until 8) {
        val shift = (7 - i) * 8
        buf[i] = (a ushr shift).toByte()
        buf[i + 8] = (b ushr shift).toByte()
    }
}

private fun digestHex(md: MessageDigest): String {
    val bytes = md.digest()
    val hex = CharArray(bytes.size * 2)
    val digits = "0123456789abcdef"
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xFF
        hex[i * 2] = digits[v ushr 4]
        hex[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(hex)
}
