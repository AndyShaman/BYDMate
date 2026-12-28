package com.bydmate.app.voice

import android.content.Context
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException

/** Downloads and unpacks an ASR model described by [spec] (sherpa-onnx tar.bz2 archive or
 *  TinyASR .tzf.gz) plus the shared Silero VAD file(s) into filesDir/asr/. Same staging +
 *  atomic-rename shape as TtsModelManager. */
class GigaAmModelManager(
    private val context: Context,
    private val http: OkHttpClient,
    /** Free bytes on the volume backing filesDir and cacheDir -- the same /data partition
     *  on every DiLink head unit. Injectable so unit tests never depend on the host disk. */
    private val usableSpace: () -> Long = { context.filesDir.usableSpace },
    val spec: AsrModelSpec = AsrModelSpec.GIGAAM_V3_RU,
    private val tinyAsrVadSha256: String? = AsrModelSpec.TINYASR_VAD_ARCHIVE_SHA256,
) {
    /** Which stage of [download] a reported percentage belongs to. The unpack of a ~153 MiB
     *  bzip2 archive takes minutes on a DiLink 3 and pulls nothing over the network, so the
     *  UI must be able to label it as something other than "Downloading". */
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

    /** Shared Silero VAD v4 file used by sherpa-onnx segmentation on every language. */
    private fun vadFile() = File(context.filesDir, "asr/silero_vad.onnx")

    /** Shared Silero VAD v5/v6 file required internally by TinyASR (incompatible with v4). */
    private fun tinyAsrVadFile() = File(context.filesDir, "asr/$TINYASR_VAD_KEY")

    private fun modelManifest(dir: File = baseDir()) = File(dir, MODEL_MANIFEST)

    private fun loadedOkMarker(dir: File = baseDir()) = File(dir, LOADED_OK_MARKER)

    private fun loadFailedMarker(dir: File = baseDir()) = File(dir, LOAD_FAILED_MARKER)

    private fun vadManifest() = File(context.filesDir, "asr/silero_vad.onnx.sha256")

    private fun tinyAsrVadManifest() = File(context.filesDir, "asr/$TINYASR_VAD_KEY.sha256")

    private fun unverifiedMarker() = File(
        context.filesDir,
        if (isV3) "asr/.unverified_kept" else "asr/.unverified_kept-${spec.dirName}",
    )

    private fun vadUnverifiedMarker() = File(context.filesDir, "asr/.unverified_kept-vad")

    fun modelPath(): String = File(baseDir(), MODEL_FILE).absolutePath

    fun encoderPath(): String = File(baseDir(), ENCODER_FILE).absolutePath

    fun decoderPath(): String = File(baseDir(), DECODER_FILE).absolutePath

    fun tokensPath(): String = File(baseDir(), TOKENS_FILE).absolutePath

    fun tinyAsrModelPath(): String = File(baseDir(), TINYASR_MODEL_FILE).absolutePath

    fun tinyAsrVadPath(): String = tinyAsrVadFile().absolutePath

    fun isCanary(): Boolean = spec.isCanary

    fun isTinyAsr(): Boolean = spec.isTinyAsr

    fun vadPath(): String = vadFile().absolutePath

    private fun requiredModelFiles(): List<String> = when (spec.engine) {
        AsrEngineKind.CANARY -> listOf(ENCODER_FILE, DECODER_FILE, TOKENS_FILE)
        AsrEngineKind.TINYASR -> listOf(TINYASR_MODEL_FILE)
        AsrEngineKind.GIGAAM_CTC -> listOf(MODEL_FILE, TOKENS_FILE)
    }

    private fun isModelComplete(dir: File): Boolean =
        requiredModelFiles().all { name ->
            File(dir, name).let { it.isFile && it.length() > 0 }
        }

    private fun isVadComplete(): Boolean = vadFile().let { it.isFile && it.length() > 0 }

    private fun isTinyAsrVadComplete(): Boolean = tinyAsrVadFile().let { it.isFile && it.length() > 0 }

    fun isModelReady(): Boolean =
        isModelComplete(baseDir()) && (!spec.isTinyAsr || isTinyAsrVadComplete())

    fun isVadReady(): Boolean = isVadComplete()

    fun isTinyAsrVadReady(): Boolean = isTinyAsrVadComplete()

    /** True when all physical files for this spec (model + required shared VADs) exist and are non-empty. */
    fun hasCompleteFiles(): Boolean = isModelReady() && isVadReady()

    /** True when this spec's files are present on disk and have not failed native loading. */
    fun isReady(): Boolean = hasCompleteFiles() && !hasLoadFailed()

    /** True once this model dir has loaded successfully in native code during this process and has not failed since. */
    fun hasLoadedOk(): Boolean =
        loadedModelThisProcess && loadedOkMarker().isFile && !loadFailedMarker().isFile

    /** True when native loading failed for the files currently in this model dir (cleared on re-download or successful load). */
    fun hasLoadFailed(): Boolean = loadFailedMarker().isFile

    /**
     * Records a native load failure for this spec.
     * Always clears `.loaded_ok` so migration never deletes a working legacy fallback.
     * For TinyASR specs, also checks the shared TinyASR VAD hash: if the VAD itself is corrupt,
     * deletes it immediately so re-downloading replaces the broken VAD (and skips marking an
     * otherwise intact model as load-failed so the fast VAD-only download path can repair it).
     */
    fun markLoadFailed() {
        runCatching {
            runBlocking {
                diskMutex.withLock {
                    loadedModelThisProcess = false
                    val dir = baseDir()
                    if (!dir.isDirectory) return@withLock
                    loadedOkMarker(dir).delete()
                    val repairedViaVadDelete = spec.isTinyAsr &&
                        verifySingleFile(tinyAsrVadFile(), tinyAsrVadManifest(), TINYASR_VAD_KEY) == Integrity.CORRUPT
                    if (repairedViaVadDelete) {
                        tinyAsrVadFile().delete()
                        tinyAsrVadManifest().delete()
                        val modelIntact = checkModelIntegrity(dir) == Integrity.INTACT
                        if (modelIntact) return@withLock
                    }
                    loadFailedMarker(dir).createNewFile()
                }
            }
        }
    }

    private fun checkModelIntegrity(dir: File): Integrity {
        if (!isModelComplete(dir)) return Integrity.CORRUPT
        val expected = AsrArchiveIo.readManifest(modelManifest(dir))
        val files = requiredModelFiles().associateWith { File(dir, it) }
        return checkIntegrityEntries(files, expected)
    }

    /** True when any directory for this spec (model, staging, or v2 leftovers for v3) exists on disk. */
    fun hasFilesOnDisk(): Boolean =
        baseDir().exists() ||
            stagingDir().exists() ||
            (isV3 && (legacyDir().exists() || legacyStagingDir().exists()))

    /** Serializes all disk mutations under filesDir/asr/ across every spec manager instance. */
    internal val diskMutex: Mutex
        get() = sharedDiskMutex

    /** Removes this spec's recognition model (and v2 leftovers for V3), keeping shared VAD files. */
    suspend fun delete() {
        diskMutex.withLock { deleteUnlocked() }
    }

    /** Atomically removes this legacy spec only while [replacement] is confirmed ready and loaded in this process. */
    suspend fun deleteIfReplacedBy(replacement: GigaAmModelManager): Boolean =
        diskMutex.withLock {
            if (!replacement.isReady() || !replacement.hasLoadedOk() || replacement.hasLoadFailed()) {
                return@withLock false
            }
            deleteUnlocked()
            true
        }

    private fun deleteUnlocked() {
        loadedModelThisProcess = false
        baseDir().deleteRecursively()
        stagingDir().deleteRecursively()
        if (isV3) {
            legacyDir().deleteRecursively()
            legacyStagingDir().deleteRecursively()
        }
        unverifiedMarker().delete()
    }

    /** Removes the shared sherpa-onnx VAD file and its manifest. */
    suspend fun deleteVad() {
        diskMutex.withLock {
            vadFile().delete()
            vadManifest().delete()
            vadUnverifiedMarker().delete()
        }
    }

    /** Removes the shared TinyASR Silero VAD v5/v6 file and its manifest. */
    suspend fun deleteTinyAsrVad() {
        diskMutex.withLock {
            tinyAsrVadFile().delete()
            tinyAsrVadManifest().delete()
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
     * Compares this spec's model files and required shared VAD file(s) with their recorded
     * SHA-256 hashes. Runs only when the load guard tripped.
     */
    suspend fun verifyIntegrity(): Integrity = withContext(Dispatchers.IO) {
        diskMutex.withLock {
            if (!hasCompleteFiles()) return@withLock Integrity.CORRUPT
            val dir = baseDir()
            val expected = buildMap {
                putAll(AsrArchiveIo.readManifest(modelManifest(dir)))
                AsrArchiveIo.readManifest(vadManifest())[VAD_KEY]?.let { put(VAD_KEY, it) }
                if (spec.isTinyAsr) {
                    AsrArchiveIo.readManifest(tinyAsrVadManifest())[TINYASR_VAD_KEY]?.let {
                        put(TINYASR_VAD_KEY, it)
                    }
                }
            }
            val files = buildMap {
                for (name in requiredModelFiles()) put(name, File(dir, name))
                put(VAD_KEY, vadFile())
                if (spec.isTinyAsr) put(TINYASR_VAD_KEY, tinyAsrVadFile())
            }
            checkIntegrityEntries(files, expected)
        }
    }

    private fun checkIntegrityEntries(
        files: Map<String, File>,
        expected: Map<String, String>,
    ): Integrity {
        var unknown = false
        for ((key, file) in files) {
            val want = expected[key]
            if (want == null) {
                unknown = true
                continue
            }
            if (AsrArchiveIo.sha256(file) != want) return Integrity.CORRUPT
        }
        return if (unknown) Integrity.UNVERIFIED else Integrity.INTACT
    }

    /** Checks only the shared sherpa-onnx VAD file against its recorded SHA-256. */
    suspend fun verifyVadIntegrity(): Integrity = withContext(Dispatchers.IO) {
        diskMutex.withLock {
            verifySingleFile(vadFile(), vadManifest(), VAD_KEY)
        }
    }

    /** Checks only the shared TinyASR VAD file against its recorded SHA-256. */
    suspend fun verifyTinyAsrVadIntegrity(): Integrity = withContext(Dispatchers.IO) {
        diskMutex.withLock {
            verifySingleFile(tinyAsrVadFile(), tinyAsrVadManifest(), TINYASR_VAD_KEY)
        }
    }

    private fun verifySingleFile(file: File, manifest: File, key: String): Integrity {
        if (!file.isFile || file.length() <= 0) return Integrity.CORRUPT
        val want = AsrArchiveIo.readManifest(manifest)[key] ?: return Integrity.UNVERIFIED
        return if (AsrArchiveIo.sha256(file) != want) Integrity.CORRUPT else Integrity.INTACT
    }

    /** Which recorded hashes exist, for the diagnostic dump: "model=yes vad=no". */
    fun manifestState(): String =
        "model=${if (modelManifest().isFile) "yes" else "no"} vad=${if (vadManifest().isFile) "yes" else "no"} " +
            "unverified_kept=${unverifiedMarker().isFile}"

    fun unverifiedKeptBefore(): Boolean = unverifiedMarker().isFile

    fun vadUnverifiedKeptBefore(): Boolean = vadUnverifiedMarker().isFile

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

    @Volatile private var loadedModelThisProcess = false
    private val loadedThisProcess = mutableSetOf<Boolean>()

    /**
     * After the recognizer ([model] true) or the VAD loaded: records the loaded files' SHA-256
     * when none is recorded yet. Never throws.
     */
    suspend fun recordIntegrityIfMissing(model: Boolean) {
        withContext(Dispatchers.IO) {
            runCatching {
                diskMutex.withLock {
                    if (model) recordModelIntegrity() else recordVadIntegrity()
                    loadedThisProcess += model
                    if (loadedThisProcess.size == 2) unverifiedMarker().delete()
                }
            }
        }
    }

    private fun recordModelIntegrity() {
        val dir = baseDir()
        if (!isModelComplete(dir)) return
        if (!modelManifest(dir).isFile) writeModelManifest(dir)
        if (spec.isTinyAsr && isTinyAsrVadComplete() && !tinyAsrVadManifest().isFile) {
            writeManifestAndClear(
                tinyAsrVadManifest(),
                mapOf(TINYASR_VAD_KEY to AsrArchiveIo.sha256(tinyAsrVadFile())),
            )
        }
        loadFailedMarker(dir).delete()
        val marker = loadedOkMarker(dir)
        if (!marker.isFile) marker.createNewFile()
        loadedModelThisProcess = true
    }

    private fun recordVadIntegrity() {
        if (isVadComplete() && !vadManifest().isFile) {
            writeManifestAndClear(vadManifest(), mapOf(VAD_KEY to AsrArchiveIo.sha256(vadFile())))
        }
        vadUnverifiedMarker().delete()
    }

    private fun writeModelManifest(dir: File, precomputed: Map<String, String> = emptyMap()) {
        val hashes = requiredModelFiles().associateWith { name ->
            precomputed[name] ?: AsrArchiveIo.sha256(File(dir, name))
        }
        writeManifestAndClear(modelManifest(dir), hashes)
    }

    private fun writeManifestAndClear(target: File, hashes: Map<String, String>) {
        AsrArchiveIo.writeManifest(target, hashes)
        unverifiedMarker().delete()
        if (target == vadManifest()) vadUnverifiedMarker().delete()
    }

    suspend fun download(onProgress: (Phase, Int) -> Unit): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val tmpVad = File(context.cacheDir, "silero_vad-${spec.dirName}.onnx.tmp")
                val tmpTinyVadGz = File(context.cacheDir, "tinyasr_silero_vad-${spec.dirName}.onnx.gz.tmp")
                val tmpTinyVadRaw = File(context.cacheDir, "tinyasr_silero_vad-${spec.dirName}.onnx.tmp")
                val archiveExt = if (spec.isTinyAsr) "tzf.gz" else "tar.bz2"
                val tmpArchive = File(context.cacheDir, "${spec.dirName}.$archiveExt")
                tmpVad.delete()
                tmpTinyVadGz.delete()
                tmpTinyVadRaw.delete()

                // When the model files are already complete, intact (or unverified legacy), and not
                // load-failed, and only shared VAD file(s) are missing or corrupt, fetch only VAD(s).
                val needVad = !isVadReady() || verifyVadIntegrity() == Integrity.CORRUPT
                val needTinyVad = spec.isTinyAsr &&
                    (!isTinyAsrVadReady() || verifyTinyAsrVadIntegrity() == Integrity.CORRUPT)
                val needAnyVad = needVad || needTinyVad
                val modelOk = diskMutex.withLock { checkModelIntegrity(baseDir()) != Integrity.CORRUPT }
                if (modelOk && !hasLoadFailed() && needAnyVad) {
                    try {
                        fetchMissingVads(tmpVad, tmpTinyVadGz, tmpTinyVadRaw, onProgress)
                        onProgress(Phase.VAD, 100)
                        ensureActive()
                    } finally {
                        tmpVad.delete()
                        tmpTinyVadGz.delete()
                        tmpTinyVadRaw.delete()
                    }
                    return@runCatching
                }

                // Clear leftovers of a power-off-killed run before checking free space.
                tmpArchive.delete()
                diskMutex.withLock { stagingDir().deleteRecursively() }
                val free = usableSpace()
                if (free < spec.requiredFreeBytes) throw InsufficientStorageException(spec.requiredFreeBytes, free)
                try {
                    val archiveSha = AsrArchiveIo.downloadToFile(http, spec.url, tmpArchive) { pct ->
                        onProgress(Phase.DOWNLOAD, (pct * DOWNLOAD_WEIGHT) / 100)
                    }
                    ensureActive()
                    AsrArchiveIo.verifySha256Hash(archiveSha, spec.archiveSha256, spec.id)
                    ensureActive()
                    unpackAndPublish(tmpArchive, onProgress)
                    ensureActive()
                    fetchMissingVads(tmpVad, tmpTinyVadGz, tmpTinyVadRaw, onProgress)
                    onProgress(Phase.VAD, 100)
                    ensureActive()
                } finally {
                    tmpArchive.delete()
                    tmpVad.delete()
                    tmpTinyVadGz.delete()
                    tmpTinyVadRaw.delete()
                }
            }.onFailure { if (it is CancellationException) throw it }
        }

    /** Downloads only the shared sherpa-onnx silero VAD file. */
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

    private suspend fun fetchMissingVads(
        tmpVad: File,
        tmpTinyVadGz: File,
        tmpTinyVadRaw: File,
        onProgress: (Phase, Int) -> Unit,
    ) {
        val needTinyVad = spec.isTinyAsr &&
            (!isTinyAsrVadReady() || verifyTinyAsrVadIntegrity() == Integrity.CORRUPT)
        val needVad = !isVadReady() || verifyVadIntegrity() == Integrity.CORRUPT
        if (needTinyVad) {
            fetchAndPublishTinyAsrVad(tmpTinyVadGz, tmpTinyVadRaw) { pct ->
                onProgress(Phase.VAD, UNPACK_END + (pct * (100 - UNPACK_END)) / 200)
            }
        }
        if (needVad) {
            val base = if (needTinyVad) UNPACK_END + (100 - UNPACK_END) / 2 else UNPACK_END
            fetchAndPublishVad(tmpVad) { pct ->
                onProgress(Phase.VAD, base + (pct * (100 - base)) / 100)
            }
        }
    }

    private suspend fun unpackAndPublish(tmpArchive: File, onProgress: (Phase, Int) -> Unit) {
        diskMutex.withLock {
            coroutineContext.ensureActive()
            val staging = stagingDir()
            val target = baseDir()
            staging.deleteRecursively()
            staging.mkdirs()
            try {
                val reportUnpack: (Int) -> Unit = { pct ->
                    onProgress(Phase.UNPACK, DOWNLOAD_WEIGHT + (pct * (UNPACK_END - DOWNLOAD_WEIGHT)) / 100)
                }
                val unpackedHashes = if (spec.isTinyAsr) {
                    val sha = AsrArchiveIo.gunzipToFile(tmpArchive, File(staging, TINYASR_MODEL_FILE), reportUnpack)
                    mapOf(TINYASR_MODEL_FILE to sha)
                } else {
                    AsrArchiveIo.untarFlatten(tmpArchive, staging, reportUnpack)
                }
                check(isModelComplete(staging)) { "unpack produced incomplete model dir" }
                writeModelManifest(staging, unpackedHashes)
                target.deleteRecursively()
                check(staging.renameTo(target)) { "failed to publish staged model" }
                loadedModelThisProcess = false
                if (isV3) {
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
        val vadSha = AsrArchiveIo.downloadToFile(http, VAD_URL, tmpVad, onProgress)
        coroutineContext.ensureActive()
        diskMutex.withLock {
            coroutineContext.ensureActive()
            check(tmpVad.length() > 0) { "downloaded VAD file is empty" }
            vadFile().parentFile?.mkdirs()
            vadManifest().delete()
            vadFile().delete()
            check(tmpVad.renameTo(vadFile())) { "failed to publish VAD file" }
            writeManifestAndClear(vadManifest(), mapOf(VAD_KEY to vadSha))
        }
    }

    private suspend fun fetchAndPublishTinyAsrVad(
        tmpGz: File,
        tmpRaw: File,
        onProgress: (Int) -> Unit,
    ) {
        val gzSha = AsrArchiveIo.downloadToFile(http, AsrModelSpec.TINYASR_VAD_URL, tmpGz, onProgress)
        coroutineContext.ensureActive()
        AsrArchiveIo.verifySha256Hash(gzSha, tinyAsrVadSha256, TINYASR_VAD_KEY)
        coroutineContext.ensureActive()
        val rawSha = AsrArchiveIo.gunzipToFile(tmpGz, tmpRaw)
        coroutineContext.ensureActive()
        diskMutex.withLock {
            coroutineContext.ensureActive()
            check(tmpRaw.length() > 0) { "unpacked TinyASR VAD file is empty" }
            tinyAsrVadFile().parentFile?.mkdirs()
            tinyAsrVadManifest().delete()
            tinyAsrVadFile().delete()
            check(tmpRaw.renameTo(tinyAsrVadFile())) { "failed to publish TinyASR VAD file" }
            writeManifestAndClear(
                tinyAsrVadManifest(),
                mapOf(TINYASR_VAD_KEY to rawSha),
            )
        }
    }

    internal suspend fun untarFlatten(archive: File, target: File, onProgress: (Int) -> Unit = {}) {
        AsrArchiveIo.untarFlatten(archive, target, onProgress)
    }

    companion object {
        private val sharedDiskMutex = Mutex()
        private const val MODEL_FILE = "model.int8.onnx"
        private const val ENCODER_FILE = "encoder.int8.onnx"
        private const val DECODER_FILE = "decoder.int8.onnx"
        private const val TOKENS_FILE = "tokens.txt"
        private const val TINYASR_MODEL_FILE = "model.tzf"
        private const val VAD_KEY = "silero_vad.onnx"
        private const val TINYASR_VAD_KEY = "tinyasr_silero_vad.onnx"
        private const val MODEL_MANIFEST = "sha256.txt"
        private const val LOADED_OK_MARKER = ".loaded_ok"
        private const val LOAD_FAILED_MARKER = ".load_failed"

        /** Hex SHA-256 of [file], streamed. */
        internal fun sha256(file: File): String = AsrArchiveIo.sha256(file)

        const val MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-ctc-giga-am-v3-russian-2025-12-16.tar.bz2"
        const val VAD_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"

        const val MODEL_ARCHIVE_BYTES = 226L * 1024 * 1024
        const val REQUIRED_FREE_BYTES = MODEL_ARCHIVE_BYTES * 22 / 10

        private const val DOWNLOAD_WEIGHT = 90
        private const val UNPACK_END = 98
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

    /** Spec to load and run for [language]: keeps legacy v3 (RU) or Canary (ES) until the new target is ready and loadable. */
    fun runnableSpec(language: VoiceLanguage): AsrModelSpec =
        AsrModelSpec.runnableForLanguage(language) { spec ->
            val mgr = manager(spec)
            mgr.isReady() && !mgr.hasLoadFailed()
        }
}
