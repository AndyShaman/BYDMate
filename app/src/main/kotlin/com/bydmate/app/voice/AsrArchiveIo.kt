package com.bydmate.app.voice

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * Low-level archive I/O for [GigaAmModelManager]: cancellable HTTP download with fsync,
 * tar.bz2 and gzip extraction with compressed-position progress, SHA-256 hashing, and atomic
 * manifest files.
 */
internal object AsrArchiveIo {

    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val HASH_BUFFER_BYTES = 1024 * 1024
    private const val READ_TIMEOUT_SEC = 60L

    /** Hex SHA-256 of [file], streamed. */
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(HASH_BUFFER_BYTES)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expected: String?, label: String) {
        if (expected == null) return
        val actual = sha256(file)
        check(actual.equals(expected, ignoreCase = true)) {
            "SHA-256 mismatch for $label: expected $expected, got $actual"
        }
    }

    fun readManifest(file: File): Map<String, String> =
        runCatching {
            file.takeIf(File::isFile)?.readLines().orEmpty()
                .mapNotNull { line -> line.trim().split(' ').takeIf { it.size == 2 }?.let { it[0] to it[1] } }
                .toMap()
        }.getOrDefault(emptyMap())

    /** Written beside, fsynced, then renamed: a power cut leaves either no manifest or a whole one. */
    fun writeManifest(target: File, hashes: Map<String, String>) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(hashes.entries.joinToString("") { "${it.key} ${it.value}\n" }.toByteArray())
            out.fd.sync()
        }
        check(tmp.renameTo(target)) { "failed to publish ${target.name}" }
    }

    suspend fun downloadToFile(
        http: OkHttpClient,
        url: String,
        dest: File,
        onProgress: (Int) -> Unit,
    ) {
        val downloadHttp = http.newBuilder()
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
        downloadHttp.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body ?: error("empty response body")
            streamToFile(body.byteStream(), body.contentLength(), dest, onProgress)
        }
    }

    private suspend fun streamToFile(
        input: InputStream,
        total: Long,
        dest: File,
        onProgress: (Int) -> Unit,
    ) {
        var read = 0L
        dest.parentFile?.mkdirs()
        dest.outputStream().use { out ->
            val buf = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                coroutineContext.ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                read += n
                if (total > 0) onProgress(((read * 100) / total).toInt())
            }
            // fsync before the caller's rename-publish: head units power off with the car, so a
            // rename whose data blocks never hit flash would leave a full-size file of garbage.
            out.fd.sync()
        }
    }

    /**
     * Unpacks a single-top-level-dir `.tar.bz2` archive into [target], dropping the top folder.
     * Enforces Tar Slip protection via [tarEntryFile] and reports monotonic 0..100 progress from
     * the compressed archive file position.
     */
    suspend fun untarFlatten(archive: File, target: File, onProgress: (Int) -> Unit = {}) {
        val canonicalTarget = target.canonicalFile
        val counting = progressStream(archive, onProgress)
        BZip2CompressorInputStream(BufferedInputStream(counting)).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                var entry = tar.nextEntry
                while (entry != null) {
                    coroutineContext.ensureActive()
                    extractTarEntry(tar, entry.name, entry.isDirectory, target, canonicalTarget)
                    entry = tar.nextEntry
                }
            }
        }
        onProgress(100)
    }

    /**
     * Gunzips a single compressed file (`.tzf.gz` or `silero_vad.onnx.gz`) into [dest] with
     * fsync and monotonic 0..100 progress from the compressed file position.
     */
    suspend fun gunzipToFile(archive: File, dest: File, onProgress: (Int) -> Unit = {}) {
        val counting = progressStream(archive, onProgress)
        dest.parentFile?.mkdirs()
        GZIPInputStream(BufferedInputStream(counting)).use { gz ->
            copyCancellableFsync(gz, dest)
        }
        onProgress(100)
    }

    private fun progressStream(archive: File, onProgress: (Int) -> Unit): CountingInputStream {
        val totalBytes = archive.length().coerceAtLeast(1L)
        var lastPct = -1
        return CountingInputStream(archive.inputStream()) { consumed ->
            val pct = ((consumed * 100) / totalBytes).toInt().coerceIn(0, 100)
            if (pct != lastPct) {
                lastPct = pct
                onProgress(pct)
            }
        }
    }

    private suspend fun extractTarEntry(
        tar: TarArchiveInputStream,
        name: String,
        isDirectory: Boolean,
        target: File,
        canonicalTarget: File,
    ) {
        val outFile = tarEntryFile(name.substringAfter('/'), target, canonicalTarget) ?: return
        if (isDirectory) outFile.mkdirs() else copyCancellableFsync(tar, outFile)
    }

    private suspend fun copyCancellableFsync(input: InputStream, outFile: File) {
        outFile.parentFile?.mkdirs()
        outFile.outputStream().use { out ->
            val buf = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                coroutineContext.ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.fd.sync()
        }
    }
}

/** Counts bytes pulled from [delegate] and reports the running total. */
private class CountingInputStream(
    private val delegate: InputStream,
    private val onCount: (Long) -> Unit,
) : InputStream() {
    private var count = 0L

    override fun read(): Int = delegate.read().also { if (it >= 0) bump(1) }

    override fun read(b: ByteArray, off: Int, len: Int): Int =
        delegate.read(b, off, len).also { if (it > 0) bump(it.toLong()) }

    override fun available(): Int = delegate.available()

    override fun close() = delegate.close()

    private fun bump(n: Long) {
        count += n
        onCount(count)
    }
}
