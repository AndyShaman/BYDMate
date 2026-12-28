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
private val HEX_CHARS = "0123456789abcdef".toCharArray()

private fun ByteArray.toHex(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = HEX_CHARS[v ushr 4]
        out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(out)
}

internal object AsrArchiveIo {

    internal const val COPY_BUFFER_BYTES = 64 * 1024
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
        return digest.digest().toHex()
    }

    /** Verifies a precomputed [actual] SHA-256 hex digest against [expected] without re-reading disk. */
    fun verifySha256Hash(actual: String, expected: String?, label: String) {
        if (expected == null) return
        check(actual.equals(expected, ignoreCase = true)) {
            "SHA-256 mismatch for $label: expected $expected, got $actual"
        }
    }

    fun verifySha256(file: File, expected: String?, label: String) {
        if (expected == null) return
        verifySha256Hash(sha256(file), expected, label)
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

    /** Downloads [url] into [dest] with fsync and returns the file's SHA-256 computed inline. */
    suspend fun downloadToFile(
        http: OkHttpClient,
        url: String,
        dest: File,
        onProgress: (Int) -> Unit,
    ): String {
        val downloadHttp = http.newBuilder()
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
        return downloadHttp.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body ?: error("empty response body")
            copyCancellableFsync(body.byteStream(), dest, body.contentLength(), onProgress)
        }
    }

    /**
     * Unpacks a single-top-level-dir `.tar.bz2` archive into [target], dropping the top folder.
     * Enforces Tar Slip protection via [tarEntryFile], reports monotonic 0..100 progress from the
     * compressed archive file position, and returns relative-path -> SHA-256 computed inline.
     */
    suspend fun untarFlatten(archive: File, target: File, onProgress: (Int) -> Unit = {}): Map<String, String> {
        val canonicalTarget = target.canonicalFile
        val counting = CountingInputStream(archive, onProgress)
        val hashes = HashMap<String, String>()
        BZip2CompressorInputStream(BufferedInputStream(counting, COPY_BUFFER_BYTES)).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                extractTarStream(tar, target, canonicalTarget, hashes)
            }
        }
        onProgress(100)
        return hashes
    }

    private suspend fun extractTarStream(
        tar: TarArchiveInputStream,
        target: File,
        canonicalTarget: File,
        hashes: MutableMap<String, String>,
    ) {
        var entry = tar.nextEntry
        while (entry != null) {
            coroutineContext.ensureActive()
            val outFile = tarEntryFile(entry.name.substringAfter('/'), target, canonicalTarget)
            when {
                outFile == null -> Unit
                entry.isDirectory -> outFile.mkdirs()
                else -> {
                    val sha = copyCancellableFsync(tar, outFile)
                    hashes[outFile.canonicalFile.relativeTo(canonicalTarget).path] = sha
                }
            }
            entry = tar.nextEntry
        }
    }

    /**
     * Gunzips a single compressed file (`.tzf.gz` or `silero_vad.onnx.gz`) into [dest] with
     * fsync, 64 KiB stream buffers, monotonic 0..100 progress from the compressed file position,
     * and returns the unpacked file's SHA-256 computed inline.
     */
    suspend fun gunzipToFile(archive: File, dest: File, onProgress: (Int) -> Unit = {}): String {
        val counting = CountingInputStream(archive, onProgress)
        val sha = GZIPInputStream(BufferedInputStream(counting, COPY_BUFFER_BYTES), COPY_BUFFER_BYTES).use { gz ->
            copyCancellableFsync(gz, dest)
        }
        onProgress(100)
        return sha
    }

    private suspend fun copyCancellableFsync(
        input: InputStream,
        outFile: File,
        totalBytes: Long = -1L,
        onProgress: ((Int) -> Unit)? = null,
    ): String {
        var read = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        outFile.parentFile?.mkdirs()
        outFile.outputStream().use { out ->
            val buf = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                coroutineContext.ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
                out.write(buf, 0, n)
                read += n
                if (totalBytes > 0 && onProgress != null) onProgress(((read * 100) / totalBytes).toInt())
            }
            // fsync before rename-publish: head units power off with the car, so blocks that
            // never hit flash would otherwise survive as full-size garbage.
            out.fd.sync()
        }
        return digest.digest().toHex()
    }
}

/** Counts bytes pulled from [archive] and emits monotonic 0..100 progress percentages. */
private class CountingInputStream(
    archive: File,
    private val onProgress: (Int) -> Unit,
) : InputStream() {
    private val delegate: InputStream = archive.inputStream()
    private val totalBytes = archive.length().coerceAtLeast(1L)
    private var count = 0L
    private var lastPct = -1

    override fun read(): Int = delegate.read().also { if (it >= 0) bump(1) }

    override fun read(b: ByteArray, off: Int, len: Int): Int =
        delegate.read(b, off, len).also { if (it > 0) bump(it.toLong()) }

    override fun available(): Int = delegate.available()

    override fun close() = delegate.close()

    private fun bump(n: Long) {
        count += n
        val pct = ((count * 100) / totalBytes).toInt().coerceIn(0, 100)
        if (pct != lastPct) {
            lastPct = pct
            onProgress(pct)
        }
    }
}
