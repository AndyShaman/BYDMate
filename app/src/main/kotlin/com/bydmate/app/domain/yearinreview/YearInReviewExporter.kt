package com.bydmate.app.domain.yearinreview

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** Exports rendered Year-in-Review PNG bytes to the local share cache or device Downloads. */
@Singleton
class YearInReviewExporter @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /**
     * Writes [pngBytes] atomically into an isolated `cacheDir/year_in_review/s-<nano>-<seq>/<fileName>`
     * path so concurrent QR / Telegram exports never clobber one another.
     */
    fun writeShareCachePng(
        pngBytes: ByteArray,
        fileName: String = DEFAULT_FILE_NAME,
    ): File {
        val safeName = sanitizeFileName(fileName)
        val rootDir = File(context.cacheDir, SHARE_CACHE_DIR).apply { mkdirs() }
        pruneStaleShareDirs(rootDir)
        val sessionDir = File(
            rootDir,
            "$SHARE_SESSION_PREFIX${System.nanoTime()}-${shareSeq.incrementAndGet()}",
        ).apply { mkdirs() }
        val target = File(sessionDir, safeName)
        writeAtomic(sessionDir, target, pngBytes)
        return target
    }

    /**
     * Saves [pngBytes] into Downloads via [MediaStore.Downloads], falling back to the public
     * Downloads directory. Always inserts a new unique timestamped entry rather than overwriting
     * an existing file so multiple user exports coexist cleanly.
     */
    fun saveToDownloads(
        pngBytes: ByteArray,
        fileName: String = DEFAULT_FILE_NAME,
    ): Result<String> {
        val safeName = sanitizeFileName(fileName)
        return try {
            val savedViaMediaStore = trySaveWithMediaStore(pngBytes, safeName)
            if (savedViaMediaStore != null) {
                Result.success(savedViaMediaStore)
            } else {
                Result.success(saveToLegacyDownloads(pngBytes, safeName))
            }
        } catch (e: IOException) {
            Result.failure(e)
        } catch (e: SecurityException) {
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            Result.failure(e)
        } catch (e: IllegalStateException) {
            Result.failure(e)
        }
    }

    private fun pruneStaleShareDirs(rootDir: File) {
        val nowMs = System.currentTimeMillis()
        runCatching {
            rootDir.listFiles()?.forEach { child ->
                if (
                    child.isDirectory &&
                    child.name.startsWith(SHARE_SESSION_PREFIX) &&
                    nowMs - child.lastModified() > STALE_SHARE_DIR_MAX_AGE_MS
                ) {
                    child.deleteRecursively()
                }
            }
        }
    }

    private fun trySaveWithMediaStore(pngBytes: ByteArray, safeName: String): String? {
        val resolver = context.contentResolver
        return try {
            insertPendingMediaStore(resolver, pngBytes, safeName)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IllegalStateException) {
            null
        }
    }

    private fun insertPendingMediaStore(
        resolver: ContentResolver,
        pngBytes: ByteArray,
        safeName: String,
    ): String? {
        val pendingValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME_PNG)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, pendingValues) ?: return null
        var committed = false
        try {
            val stream = resolver.openOutputStream(uri)
                ?: throw IOException("Unable to open MediaStore output stream")
            stream.use { it.write(pngBytes) }
            val readyValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(uri, readyValues, null, null) <= 0) {
                throw IOException("Failed to publish pending MediaStore entry")
            }
            committed = true
            val actualName = queryDisplayName(resolver, uri, safeName)
            return "${Environment.DIRECTORY_DOWNLOADS}/$actualName"
        } finally {
            if (!committed) {
                runCatching { resolver.delete(uri, null, null) }
            }
        }
    }

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri, fallback: String): String =
        runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getString(0)?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                }
        }.getOrNull() ?: fallback

    @Suppress("DEPRECATION") // Fallback for DiLink/AOSP builds where MediaStore.Downloads is unavailable
    private fun saveToLegacyDownloads(pngBytes: ByteArray, safeName: String): String {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        downloadsDir.mkdirs()
        val target = uniqueLegacyTarget(downloadsDir, safeName)
        writeAtomic(downloadsDir, target, pngBytes)
        return target.absolutePath
    }

    private fun uniqueLegacyTarget(dir: File, safeName: String): File {
        val initial = File(dir, safeName)
        if (!initial.exists()) return initial
        val stem = safeName.removeSuffix(".png")
        var idx = 2
        while (idx <= MAX_UNIQUE_SUFFIX) {
            val candidate = File(dir, "$stem-$idx.png")
            if (!candidate.exists()) return candidate
            idx++
        }
        return File(dir, "$stem-${System.nanoTime()}.png")
    }

    private fun writeAtomic(dir: File, target: File, bytes: ByteArray) {
        val stamp = System.nanoTime()
        val tmp = File(dir, "${target.name}.$stamp.tmp")
        var moved = false
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
            }
            if (!tmp.renameTo(target)) {
                replaceWithBackup(dir, target, tmp, stamp)
            }
            moved = true
        } finally {
            if (!moved && tmp.exists()) {
                tmp.delete()
            }
        }
    }

    private fun replaceWithBackup(dir: File, target: File, tmp: File, stamp: Long) {
        val replaced = if (!target.exists()) {
            tmp.renameTo(target)
        } else {
            val backup = File(dir, "${target.name}.$stamp.bak")
            if (!target.renameTo(backup)) {
                false
            } else if (tmp.renameTo(target)) {
                backup.delete()
                true
            } else {
                backup.renameTo(target)
                false
            }
        }
        if (!replaced) {
            throw IOException("Failed to rename temp PNG to ${target.absolutePath}")
        }
    }

    companion object {
        const val DEFAULT_FILE_NAME = "BYDMate-BYD-2026.png"
        internal const val SHARE_CACHE_DIR = "year_in_review"
        internal const val SHARE_SESSION_PREFIX = "s-"
        private const val MIME_PNG = "image/png"
        private const val REVIEW_YEAR = 2026
        private const val MAX_UNIQUE_SUFFIX = 99
        private const val STALE_SHARE_DIR_MAX_AGE_MS = 60L * 60L * 1000L
        private val FILE_STAMP_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
        private val NON_ALNUM_RUNS = Regex("[^A-Za-z0-9]+")
        private val SAFE_NAME_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,120}\\.png$")
        private val shareSeq = AtomicLong(0L)

        /**
         * Builds a marketing + unique timestamped filename for the card:
         * `BYDMate-BYD-<Model>-2026-YYYYMMDD-HHmmss.png` (or `BYDMate-BYD-2026-YYYYMMDD-HHmmss.png`
         * when model name is blank or generic).
         */
        fun buildFileName(
            modelName: String,
            nowMs: Long = System.currentTimeMillis(),
            zone: ZoneId = ZoneId.systemDefault(),
        ): String {
            val stamp = FILE_STAMP_FMT.format(Instant.ofEpochMilli(nowMs).atZone(zone))
            val cleaned = modelName
                .trim()
                .replace(Regex("^byd\\s+", RegexOption.IGNORE_CASE), "")
                .replace(NON_ALNUM_RUNS, "-")
                .trim('-')
            val modelSlug = if (
                cleaned.isEmpty() ||
                cleaned.equals("BYD", ignoreCase = true) ||
                cleaned.equals("Generic-SUV", ignoreCase = true)
            ) {
                null
            } else {
                cleaned.take(36).trimEnd('-')
            }
            return if (modelSlug.isNullOrEmpty()) {
                "BYDMate-BYD-$REVIEW_YEAR-$stamp.png"
            } else {
                "BYDMate-BYD-$modelSlug-$REVIEW_YEAR-$stamp.png"
            }
        }

        internal fun sanitizeFileName(raw: String): String {
            val trimmed = raw.trim()
            return if (SAFE_NAME_RE.matches(trimmed)) trimmed else DEFAULT_FILE_NAME
        }
    }
}
