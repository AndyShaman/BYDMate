package com.bydmate.app.voice

import android.content.Context
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Downloads and unpacks a GigaAM ASR model described by [spec] (sherpa-onnx nemo-ctc archive:
 *  model.int8.onnx + tokens.txt under one top-level dir) plus the shared standalone silero VAD
 *  .onnx file, into filesDir/asr/. Same staging + atomic-rename shape as TtsModelManager. */
class GigaAmModelManager(
    private val context: Context,
    private val http: OkHttpClient,
    /** Free bytes on the volume backing filesDir and cacheDir -- the same /data partition
     *  on every DiLink head unit. Injectable so unit tests never depend on the host disk. */
    private val usableSpace: () -> Long = { context.filesDir.usableSpace },
    val spec: AsrModelSpec = AsrModelSpec.GIGAAM_V3_RU,
) {
    /** Which stage of [download] a reported percentage belongs to. The unpack of a ~153 MiB
     *  bzip2 archive takes minutes on a DiLink 3 and pulls nothing over the network, so the
     *  UI must be able to label it as something other than "Downloading" (issue: progress
     *  appears stuck at 99% on Song Plus / DiLink 3.0). */
    enum class Phase { DOWNLOAD, UNPACK, VAD }

    /** Thrown by [download] when the storage precheck refuses to start. Carries both numbers
     *  so the UI can tell the user how much needs freeing instead of just "failed". */
    class InsufficientStorageException(
        val requiredBytes: Long,
        val availableBytes: Long,
    ) : IOException("needs $requiredBytes free bytes, only $availableBytes available")

    private val isV3: Boolean get() = spec.dirName == AsrModelSpec.GIGAAM_V3_RU.dirName

    private fun baseDir() = File(context.filesDir, "asr/${spec.dirName}")

    private fun stagingDir() = File(context.filesDir, "asr/.staging-${spec.dirName}")

    /** v2 model dir left behind by pre-v3.7 installs; swept on the next v3 download/delete. */
    private fun legacyDir() = File(context.filesDir, "asr/gigaam-v2-ru")

    /** v2-era staging dir orphaned by a download killed mid-unpack; swept alongside legacyDir(). */
    private fun legacyStagingDir() = File(context.filesDir, "asr/.staging-gigaam-v2-ru")

    private fun vadFile() = File(context.filesDir, "asr/silero_vad.onnx")

    /** SHA-256 of model.int8.onnx and tokens.txt, inside the model dir so it is published and
     *  deleted together with the files it describes. */
    private fun modelManifest(dir: File = baseDir()) = File(dir, MODEL_MANIFEST)

    /** Marker written inside the model dir after the native recognizer loads it successfully, so
     *  delete() and a fresh publish drop it automatically. */
    private fun loadedOkMarker(dir: File = baseDir()) = File(dir, LOADED_OK_MARKER)

    private fun vadManifest() = File(context.filesDir, "asr/silero_vad.onnx.sha256")

    /** Marker: a tripped load guard once kept files it could not verify (see [markUnverifiedKept]). */
    private fun unverifiedMarker() = File(
        context.filesDir,
        if (isV3) "asr/.unverified_kept" else "asr/.unverified_kept-${spec.dirName}",
    )

    /** Marker for VAD-only recovery (online languages with no offline recognition model). */
    private fun vadUnverifiedMarker() = File(context.filesDir, "asr/.unverified_kept-vad")

    fun modelPath(): String = File(baseDir(), MODEL_FILE).absolutePath

    fun encoderPath(): String = File(baseDir(), ENCODER_FILE).absolutePath

    fun decoderPath(): String = File(baseDir(), DECODER_FILE).absolutePath

    fun tokensPath(): String = File(baseDir(), TOKENS_FILE).absolutePath

    fun isCanary(): Boolean = spec.isCanary

    fun vadPath(): String = vadFile().absolutePath

    private fun requiredModelFiles(): List<String> =
        if (spec.isCanary) listOf(ENCODER_FILE, DECODER_FILE, TOKENS_FILE)
        else listOf(MODEL_FILE, TOKENS_FILE)

    private fun isModelComplete(dir: File): Boolean =
        requiredModelFiles().all { name ->
            File(dir, name).let { it.isFile && it.length() > 0 }
        }

    private fun isVadComplete(): Boolean = vadFile().let { it.isFile && it.length() > 0 }

    fun isModelReady(): Boolean = isModelComplete(baseDir())

    fun isVadReady(): Boolean = isVadComplete()

    fun isReady(): Boolean = isModelReady() && isVadReady()

    /** True once this model dir has loaded successfully in native sherpa-onnx at least once. */
    fun hasLoadedOk(): Boolean = loadedOkMarker().isFile

    /** True when any directory for this spec (model, staging, or v2 leftovers for v3) exists on disk. */
    fun hasFilesOnDisk(): Boolean =
        baseDir().exists() ||
            stagingDir().exists() ||
            (isV3 && (legacyDir().exists() || legacyStagingDir().exists()))

    /** Serializes all disk mutations under filesDir/asr/ across every spec manager instance:
     *  a delete can never interleave with download's commit (unpack / rename) sections, and
     *  two spec managers can never race on the shared VAD file. */
    internal val diskMutex: Mutex
        get() = sharedDiskMutex

    /** Removes this spec's recognition model (and v2 leftovers for V3), keeping the shared VAD. */
    suspend fun delete() {
        diskMutex.withLock {
            baseDir().deleteRecursively()
            stagingDir().deleteRecursively()
            if (isV3) {
                legacyDir().deleteRecursively()
                legacyStagingDir().deleteRecursively()
            }
            unverifiedMarker().delete()
        }
    }

    /** Removes the shared VAD file and its manifest (used by [AsrGuardRecovery] when VAD is corrupt). */
    suspend fun deleteVad() {
        diskMutex.withLock {
            vadFile().delete()
            vadManifest().delete()
            vadUnverifiedMarker().delete()
        }
    }

    /** What [verifyIntegrity] found. */
    enum class Integrity {
        /** Every file is there and matches the hash taken when it was known good. */
        INTACT,
        /** A file is missing, empty or differs from its recorded hash. */
        CORRUPT,
        /** The files are there, but at least one has no recorded hash to compare with. */
        UNVERIFIED,
    }

    /**
     * Compares this spec's model, tokens and the shared VAD file with the SHA-256 recorded when
     * they were known good: at download, or after their first successful load on installs older
     * than the hashes. Reads ~150-230 MB, so it runs only when the load guard tripped.
     */
    suspend fun verifyIntegrity(): Integrity = withContext(Dispatchers.IO) {
        diskMutex.withLock {
            if (!isReady()) return@withLock Integrity.CORRUPT
            val dir = baseDir()
            val expected = readManifest(modelManifest(dir)) +
                (readManifest(vadManifest())[VAD_KEY]?.let { mapOf(VAD_KEY to it) } ?: emptyMap())
            val files = buildMap {
                for (name in requiredModelFiles()) put(name, File(dir, name))
                put(VAD_KEY, vadFile())
            }
            var unknown = false
            for ((key, file) in files) {
                val want = expected[key]
                if (want == null) { unknown = true; continue }
                if (sha256(file) != want) return@withLock Integrity.CORRUPT
            }
            if (unknown) Integrity.UNVERIFIED else Integrity.INTACT
        }
    }

    /** Checks only the shared VAD file against its recorded SHA-256 (for online languages). */
    suspend fun verifyVadIntegrity(): Integrity = withContext(Dispatchers.IO) {
        diskMutex.withLock {
            if (!isVadComplete()) return@withLock Integrity.CORRUPT
            val want = readManifest(vadManifest())[VAD_KEY] ?: return@withLock Integrity.UNVERIFIED
            if (sha256(vadFile()) != want) Integrity.CORRUPT else Integrity.INTACT
        }
    }

    /** Which recorded hashes exist, for the diagnostic dump: "model=yes vad=no". */
    fun manifestState(): String =
        "model=${if (modelManifest().isFile) "yes" else "no"} vad=${if (vadManifest().isFile) "yes" else "no"} " +
            "unverified_kept=${unverifiedMarker().isFile}"

    /** True when a tripped guard already kept unverifiable files once and they tripped again. */
    fun unverifiedKeptBefore(): Boolean = unverifiedMarker().isFile

    /** True when a tripped VAD-only guard already kept an unverifiable VAD once. */
    fun vadUnverifiedKeptBefore(): Boolean = vadUnverifiedMarker().isFile

    /** Records that a tripped guard kept files it could not verify: the next unverifiable trip
     *  deletes them. Cleared once one process loaded both the recognizer and the VAD, by a newly recorded hash, and by [delete]. */
    suspend fun markUnverifiedKept() {
        withContext(Dispatchers.IO) {
            diskMutex.withLock {
                runCatching {
                    unverifiedMarker().parentFile?.mkdirs()
                    unverifiedMarker().createNewFile()
                }
            }
        }
    }

    /** Records that a tripped VAD-only guard kept an unverifiable VAD once. */
    suspend fun markVadUnverifiedKept() {
        withContext(Dispatchers.IO) {
            diskMutex.withLock {
                runCatching {
                    vadUnverifiedMarker().parentFile?.mkdirs()
                    vadUnverifiedMarker().createNewFile()
                }
            }
        }
    }

    /**
     * After the recognizer ([model] true) or the VAD loaded: records the loaded files' SHA-256
     * when none is recorded yet (installs that predate the hashes). A file the native loader just
     * accepted is the best reference there is for the next tripped guard. Never throws.
     */
    private val loadedThisProcess = mutableSetOf<Boolean>()

    suspend fun recordIntegrityIfMissing(model: Boolean) {
        withContext(Dispatchers.IO) {
            runCatching {
                diskMutex.withLock {
                    if (model) {
                        val dir = baseDir()
                        if (isModelComplete(dir)) {
                            if (!modelManifest(dir).isFile) writeModelManifest(dir)
                            val marker = loadedOkMarker(dir)
                            if (!marker.isFile) marker.createNewFile()
                        }
                    } else {
                        if (isVadComplete() && !vadManifest().isFile) {
                            writeManifest(vadManifest(), mapOf(VAD_KEY to sha256(vadFile())))
                        }
                        vadUnverifiedMarker().delete()
                    }
                    // A kept trip is settled once this process loaded both kinds of files: a
                    // recognizer that loads cannot clear the mark of a VAD that keeps crashing.
                    loadedThisProcess += model
                    if (loadedThisProcess.size == 2) unverifiedMarker().delete()
                }
            }
        }
    }

    private fun writeModelManifest(dir: File) {
        val hashes = requiredModelFiles().associateWith { sha256(File(dir, it)) }
        writeManifest(modelManifest(dir), hashes)
    }

    /** Written beside, fsynced, then renamed: a power cut leaves either no manifest or a whole one. */
    private fun writeManifest(target: File, hashes: Map<String, String>) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(hashes.entries.joinToString("") { "${it.key} ${it.value}\n" }.toByteArray())
            out.fd.sync()
        }
        check(tmp.renameTo(target)) { "failed to publish ${target.name}" }
        unverifiedMarker().delete()
        if (target == vadManifest()) vadUnverifiedMarker().delete()
    }

    private fun readManifest(file: File): Map<String, String> =
        runCatching {
            file.takeIf(File::isFile)?.readLines().orEmpty()
                .mapNotNull { line -> line.trim().split(' ').takeIf { it.size == 2 }?.let { it[0] to it[1] } }
                .toMap()
        }.getOrDefault(emptyMap())

    suspend fun download(onProgress: (Phase, Int) -> Unit): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val tmpVad = File(context.cacheDir, "silero_vad-${spec.dirName}.onnx.tmp")
                tmpVad.delete()
                // When the model dir is already complete and only the shared VAD is missing
                // (e.g. after VAD-only recovery deleted a corrupt file), skip the archive and
                // fetch only the VAD. When everything is already present, proceed with a full
                // download so explicit repair/re-download still checks storage and keeps the
                // existing model on failure.
                if (isModelComplete(baseDir()) && !isVadReady()) {
                    try {
                        fetchAndPublishVad(tmpVad) { pct ->
                            onProgress(Phase.VAD, UNPACK_END + (pct * (100 - UNPACK_END)) / 100)
                        }
                        onProgress(Phase.VAD, 100)
                        ensureActive()
                    } finally {
                        tmpVad.delete()
                    }
                    return@runCatching
                }
                val tmpArchive = File(context.cacheDir, "${spec.dirName}.tar.bz2")
                // Leftovers of a run the car's power-off killed before `finally` ran: the
                // archive in cacheDir and a half-written staging dir. They would count as
                // occupied space in the precheck below and refuse every retry although
                // freeing them is enough, with no delete button until a model is ready.
                tmpArchive.delete()
                diskMutex.withLock { stagingDir().deleteRecursively() }
                // Precheck before the first byte: the peak need is the archive in cacheDir plus
                // its same-size unpack in staging. Without this the run dies many minutes in,
                // as an opaque "unpack produced incomplete model dir".
                val free = usableSpace()
                if (free < spec.requiredFreeBytes) throw InsufficientStorageException(spec.requiredFreeBytes, free)
                try {
                    // Model archive: 0..DOWNLOAD_WEIGHT of the combined progress.
                    downloadToFile(spec.url, tmpArchive) { pct ->
                        onProgress(Phase.DOWNLOAD, (pct * DOWNLOAD_WEIGHT) / 100)
                    }
                    ensureActive()
                    verifyArchiveSha256(tmpArchive)
                    ensureActive()
                    unpackAndPublish(tmpArchive, onProgress)
                    ensureActive()

                    // Shared VAD: fetch only when missing; otherwise finish at 100%.
                    if (!isVadReady()) {
                        fetchAndPublishVad(tmpVad) { pct ->
                            onProgress(Phase.VAD, UNPACK_END + (pct * (100 - UNPACK_END)) / 100)
                        }
                    }
                    // Explicit 100: a chunked VAD response has no contentLength (or VAD was
                    // already present), so the loop above would stop short without this tick.
                    onProgress(Phase.VAD, 100)
                    // Cancelled between commit and return: don't report success --
                    // the serialized delete() removes the files, state must not flip.
                    ensureActive()
                } finally {
                    tmpArchive.delete()
                    tmpVad.delete()
                }
            }.onFailure { if (it is CancellationException) throw it }
        }

    /** Downloads only the shared silero VAD file (used by online languages with no local model). */
    suspend fun downloadVad(onProgress: (Int) -> Unit = {}): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val tmpVad = File(context.cacheDir, "silero_vad-${spec.dirName}-vad-only.onnx.tmp")
                tmpVad.delete()
                try {
                    fetchAndPublishVad(tmpVad, onProgress)
                    onProgress(100)
                    ensureActive()
                } finally {
                    tmpVad.delete()
                }
            }.onFailure { if (it is CancellationException) throw it }
        }

    private fun verifyArchiveSha256(archive: File) {
        val expected = spec.archiveSha256 ?: return
        val actual = sha256(archive)
        check(actual.equals(expected, ignoreCase = true)) {
            "archive SHA-256 mismatch for ${spec.id}: expected $expected, got $actual"
        }
    }

    private suspend fun unpackAndPublish(tmpArchive: File, onProgress: (Phase, Int) -> Unit) {
        diskMutex.withLock {
            // Checked under the lock: a delete that cancelled us has either finished (we bail
            // here) or runs strictly after this whole commit section (and removes its result).
            coroutineContext.ensureActive()
            val staging = stagingDir()
            val target = baseDir()
            staging.deleteRecursively()
            staging.mkdirs()
            try {
                // Unpack: DOWNLOAD_WEIGHT..UNPACK_END of the combined progress.
                untarFlatten(tmpArchive, staging) { pct ->
                    onProgress(Phase.UNPACK, DOWNLOAD_WEIGHT + (pct * (UNPACK_END - DOWNLOAD_WEIGHT)) / 100)
                }
                check(isModelComplete(staging)) { "unpack produced incomplete model dir" }
                // Hashed before publishing, so the dir appears with its reference already inside.
                writeModelManifest(staging)
                // Atomic publish: the final dir only ever appears as a fully verified unpack.
                target.deleteRecursively()
                check(staging.renameTo(target)) { "failed to publish staged model" }
                if (isV3) {
                    // v2 -> v3 migration: sweep old dir with the same lock held.
                    legacyDir().deleteRecursively()
                    legacyStagingDir().deleteRecursively()
                }
            } catch (t: Throwable) {
                staging.deleteRecursively()
                throw t
            }
        }
    }

    private suspend fun fetchAndPublishVad(tmpVad: File, onProgress: (Int) -> Unit) {
        downloadToFile(VAD_URL, tmpVad, onProgress)
        coroutineContext.ensureActive()
        diskMutex.withLock {
            coroutineContext.ensureActive()
            check(tmpVad.length() > 0) { "downloaded VAD file is empty" }
            vadFile().parentFile?.mkdirs()
            vadManifest().delete()
            vadFile().delete()
            check(tmpVad.renameTo(vadFile())) { "failed to publish VAD file" }
            writeManifest(vadManifest(), mapOf(VAD_KEY to sha256(vadFile())))
        }
    }

    private suspend fun downloadToFile(url: String, dest: File, onProgress: (Int) -> Unit) {
        val downloadHttp = http.newBuilder()
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
        downloadHttp.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body ?: error("empty response body")
            val total = body.contentLength()
            var read = 0L
            body.byteStream().use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); read += n
                        if (total > 0) onProgress(((read * 100) / total).toInt())
                    }
                    // fsync before the caller's rename-publish: the head unit powers off
                    // with the car (no clean shutdown), and a rename whose data blocks
                    // never hit flash survives as a full-size file of garbage (field
                    // defect: Sea Lion 07 crash loop on a corrupt model, 2026-07-16).
                    out.fd.sync()
                }
            }
        }
    }

    /** Archive has a single top-level folder; flatten it into [target].
     *  Tar Slip guard: [tarEntryFile], shared with TtsModelManager. Suspend: the model is a
     *  single ~153 MiB entry and diskMutex is held for the whole unpack, so the
     *  per-entry copy loop must stay cancellable (chunked copy + ensureActive).
     *
     *  [onProgress] reports 0..100 measured on the *compressed* archive file, not on the
     *  bytes written: the single tar entry gives no usable intermediate position, while the
     *  file position is exact and monotonic whatever the compression ratio turns out to be.
     *  It fires only when the whole percent changes, so a 153 MiB unpack costs ~100 calls. */
    internal suspend fun untarFlatten(archive: File, target: File, onProgress: (Int) -> Unit = {}) {
        val canonicalTarget = target.canonicalFile
        val totalBytes = archive.length().coerceAtLeast(1L)
        var lastPct = -1
        val counting = CountingInputStream(archive.inputStream()) { consumed ->
            val pct = ((consumed * 100) / totalBytes).toInt().coerceIn(0, 100)
            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
        }
        BZip2CompressorInputStream(BufferedInputStream(counting)).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                var entry = tar.nextEntry
                while (entry != null) {
                    coroutineContext.ensureActive()
                    extractEntry(tar, entry.name, entry.isDirectory, target, canonicalTarget)
                    entry = tar.nextEntry
                }
            }
        }
        // The tar stream stops at the end-of-archive marker and may leave the last few
        // compressed bytes unread, so the counter alone would stall at 99.
        onProgress(100)
    }

    /** One tar entry into [target] with its top-level folder stripped; entries that would
     *  land outside [canonicalTarget] (Tar Slip) are skipped. */
    private suspend fun extractEntry(
        tar: TarArchiveInputStream,
        name: String,
        isDirectory: Boolean,
        target: File,
        canonicalTarget: File,
    ) {
        val outFile = tarEntryFile(name.substringAfter('/'), target, canonicalTarget) ?: return
        if (isDirectory) outFile.mkdirs() else copyEntry(tar, outFile)
    }

    /** Chunked, cancellable copy of the current tar entry into [outFile]. */
    private suspend fun copyEntry(tar: TarArchiveInputStream, outFile: File) {
        outFile.parentFile?.mkdirs()
        outFile.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                coroutineContext.ensureActive()
                val n = tar.read(buf); if (n < 0) break
                out.write(buf, 0, n)
            }
            // fsync before the staging dir is rename-published: an
            // abrupt power-off after the rename must not leave a
            // "complete" model dir whose data blocks are garbage.
            out.fd.sync()
        }
    }

    companion object {
        private val sharedDiskMutex = Mutex()
        private const val MODEL_FILE = "model.int8.onnx"
        private const val ENCODER_FILE = "encoder.int8.onnx"
        private const val DECODER_FILE = "decoder.int8.onnx"
        private const val TOKENS_FILE = "tokens.txt"
        private const val VAD_KEY = "silero_vad.onnx"
        private const val MODEL_MANIFEST = "sha256.txt"
        private const val LOADED_OK_MARKER = ".loaded_ok"

        /** Hex SHA-256 of [file], streamed. */
        internal fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(1024 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        const val MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-ctc-giga-am-v3-russian-2025-12-16.tar.bz2"
        const val VAD_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"

        /** Uncompressed size ~= download size: an int8 .onnx barely compresses. */
        const val MODEL_ARCHIVE_BYTES = 226L * 1024 * 1024

        /** Peak on-disk need: the archive in cacheDir plus its same-size unpack in staging
         *  (the previous model dir is only deleted once the unpack verifies), with ~10%
         *  headroom for the VAD file and filesystem overhead. DiLink 3 ships a small /data
         *  that is often nearly full, so this is checked before the first byte is pulled. */
        const val REQUIRED_FREE_BYTES = MODEL_ARCHIVE_BYTES * 22 / 10

        /** Slice of the combined progress spent pulling the model archive. The rest is split
         *  between the unpack (DOWNLOAD_WEIGHT..UNPACK_END) and the small standalone VAD file. */
        private const val DOWNLOAD_WEIGHT = 90
        private const val UNPACK_END = 98
    }
}

/** Counts bytes pulled from [delegate] and reports the running total. Used to drive unpack
 *  progress from the archive file position; no commons-compress equivalent is available on
 *  the version pinned here. */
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

/** Singleton registry creating and caching one [GigaAmModelManager] per [AsrModelSpec]. */
class AsrModels(
    private val factory: (AsrModelSpec) -> GigaAmModelManager,
) {
    constructor(context: Context, http: OkHttpClient) : this({ spec ->
        GigaAmModelManager(context, http, spec = spec)
    })

    private val lock = Any()
    private val managers = mutableMapOf<String, GigaAmModelManager>()

    fun manager(spec: AsrModelSpec): GigaAmModelManager = synchronized(lock) {
        managers.getOrPut(spec.id) { factory(spec) }
    }

    /** Manager owning the shared VAD file (always V3). */
    fun vadManager(): GigaAmModelManager = manager(AsrModelSpec.GIGAAM_V3_RU)

    /** Spec to load and run for [language]: prefers v4 for Russian, falling back to a ready v3. */
    fun runnableSpec(language: VoiceLanguage): AsrModelSpec? =
        AsrModelSpec.runnableForLanguage(language) { manager(it).isReady() }
}
