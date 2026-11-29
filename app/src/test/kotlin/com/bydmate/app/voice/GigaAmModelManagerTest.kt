package com.bydmate.app.voice

import io.mockk.every
import io.mockk.mockk
import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Suppress("LargeClass") // one manager, many disk and download sequences
class GigaAmModelManagerTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun manager(filesDir: File): GigaAmModelManager {
        val ctx = mockk<Context>()
        every { ctx.filesDir } returns filesDir
        every { ctx.cacheDir } returns filesDir
        // Pinned, not read from the host disk: a nearly-full CI volume must not turn
        // every download test into a storage failure.
        return GigaAmModelManager(ctx, OkHttpClient(), usableSpace = { Long.MAX_VALUE })
    }

    /** Builds a tar.bz2 with the sherpa nemo-ctc archive layout under one top-level dir. */
    private fun makeArchive(entries: Map<String, String>): File {
        val f = tmp.newFile()
        BZip2CompressorOutputStream(f.outputStream()).use { bz ->
            TarArchiveOutputStream(bz).use { tar ->
                entries.forEach { (name, content) ->
                    val bytes = content.toByteArray()
                    val e = TarArchiveEntry(name)
                    e.size = bytes.size.toLong()
                    tar.putArchiveEntry(e)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
            }
        }
        return f
    }

    /** Routes MODEL_URL to the archive body and VAD_URL to the plain VAD body. */
    private fun clientFor(archive: File, vadBytes: ByteArray): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val bytes = if (url == GigaAmModelManager.VAD_URL) vadBytes else archive.readBytes()
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()

    private fun managerWith(
        filesDir: File,
        http: OkHttpClient,
        usableSpace: Long = Long.MAX_VALUE,
        spec: AsrModelSpec = AsrModelSpec.GIGAAM_V3_RU,
    ): GigaAmModelManager {
        val ctx = mockk<Context>()
        every { ctx.filesDir } returns filesDir
        every { ctx.cacheDir } returns filesDir
        return GigaAmModelManager(ctx, http, usableSpace = { usableSpace }, spec = spec)
    }

    // --- Step 1 (a, b): isReady() on an empty dir vs. all 3 files present ---

    @Test
    fun `isReady requires model, tokens and vad file`() {
        val filesDir = tmp.newFolder("files1")
        val m = manager(filesDir)
        assertFalse(m.isReady())

        val dir = File(filesDir, "asr/gigaam-v3-ru").apply { mkdirs() }
        File(dir, "model.int8.onnx").writeText("x")
        assertFalse(m.isReady())                       // no tokens yet

        File(dir, "tokens.txt").writeText("t")
        assertFalse(m.isReady())                       // no vad file yet

        File(filesDir, "asr/silero_vad.onnx").writeText("v")
        assertTrue(m.isReady())
    }

    // --- Step 1 (c): paths are stable ---

    @Test
    fun `paths are stable and point at the filesDir asr layout`() {
        val filesDir = tmp.newFolder("files2")
        val m = manager(filesDir)

        assertTrue(m.modelPath().endsWith("asr/gigaam-v3-ru/model.int8.onnx"))
        assertTrue(m.tokensPath().endsWith("asr/gigaam-v3-ru/tokens.txt"))
        assertTrue(m.vadPath().endsWith("asr/silero_vad.onnx"))
        // Stable across repeated calls.
        assertEquals(m.modelPath(), m.modelPath())
        assertEquals(m.tokensPath(), m.tokensPath())
        assertEquals(m.vadPath(), m.vadPath())
    }

    // --- Step 1 (d): an unfinished staging dir must never satisfy isReady() ---

    @Test
    fun `partial staging dir is never ready`() {
        val filesDir = tmp.newFolder("files3")
        val m = manager(filesDir)
        val staging = File(filesDir, "asr/.staging-gigaam-v3-ru").apply { mkdirs() }
        File(staging, "model.int8.onnx").writeText("x")
        File(staging, "tokens.txt").writeText("t")
        File(filesDir, "asr/silero_vad.onnx").writeText("v")   // vad present, model dir is not
        assertFalse(m.isReady())
    }

    @Test
    fun `untarFlatten drops top-level dir and preserves nested layout`() = runBlocking {
        val target = tmp.newFolder("target")
        val archive = makeArchive(mapOf(
            "sherpa-onnx-nemo-ctc-giga-am-v3-russian-2025-12-16/model.int8.onnx" to "onnx-bytes",
            "sherpa-onnx-nemo-ctc-giga-am-v3-russian-2025-12-16/tokens.txt" to "tokens",
        ))
        manager(tmp.newFolder("files4")).untarFlatten(archive, target)
        assertEquals("onnx-bytes", File(target, "model.int8.onnx").readText())
        assertEquals("tokens", File(target, "tokens.txt").readText())
    }

    @Test
    fun `untarFlatten rejects tar-slip entries`() = runBlocking {
        val target = tmp.newFolder("target2")
        val archive = makeArchive(mapOf(
            "top/../../escaped.txt" to "evil",
            "top/ok.txt" to "ok",
        ))
        manager(tmp.newFolder("files5")).untarFlatten(archive, target)
        assertFalse(File(target, "escaped.txt").exists())
        assertFalse(File(target.parentFile, "escaped.txt").exists())
        assertFalse(File(target.parentFile.parentFile, "escaped.txt").exists())
        assertTrue(File(target, "ok.txt").exists())
    }

    @Test
    fun `delete removes the v3 model dir and keeps the shared vad file`() = runBlocking {
        val filesDir = tmp.newFolder("files6")
        val m = manager(filesDir)
        val dir = File(filesDir, "asr/gigaam-v3-ru").apply { mkdirs() }
        File(dir, "model.int8.onnx").writeText("x")
        val vad = File(filesDir, "asr/silero_vad.onnx").apply { writeText("v") }

        m.delete()

        assertFalse(dir.exists())
        assertTrue(vad.exists())
        val v4 = managerWith(filesDir, OkHttpClient(), spec = AsrModelSpec.GIGAAM_V4_RU_EN)
        assertTrue(v4.isVadReady())
    }

    @Test
    fun `delete waits for the disk mutex held by a commit section`() = runBlocking {
        val filesDir = tmp.newFolder("files7")
        val m = manager(filesDir)
        val dir = File(filesDir, "asr/gigaam-v3-ru").apply { mkdirs() }
        File(dir, "model.int8.onnx").writeText("x")
        m.diskMutex.lock()   // simulate download's commit section holding the lock
        val job = launch { m.delete() }
        kotlinx.coroutines.delay(50)
        assertTrue(dir.exists())   // delete must be blocked, not interleaved
        m.diskMutex.unlock()
        job.join()
        assertFalse(dir.exists())
    }

    @Test
    fun `successful download publishes model, tokens and vad with no staging left`() = runBlocking {
        val filesDir = tmp.newFolder("files8")
        val archive = makeArchive(mapOf(
            "top/model.int8.onnx" to "onnx-bytes",
            "top/tokens.txt" to "tokens",
        ))
        val client = clientFor(archive, "vad-bytes".toByteArray())
        val m = managerWith(filesDir, client)

        val result = m.download { _, _ -> }

        assertTrue(result.isSuccess)
        assertTrue(m.isReady())
        assertEquals("onnx-bytes", File(m.modelPath()).readText())
        assertEquals("tokens", File(m.tokensPath()).readText())
        assertEquals("vad-bytes", File(m.vadPath()).readText())
        assertFalse(File(filesDir, "asr/.staging-gigaam-v3-ru").exists())
    }

    @Test
    fun `failed unpack cleans the model dir`() = runBlocking {
        val filesDir = tmp.newFolder("files9")
        // Archive unpacks fine but is INCOMPLETE (no tokens.txt) -> check(isModelComplete) fails.
        val archive = makeArchive(mapOf("top/model.int8.onnx" to "x"))
        val client = clientFor(archive, "vad-bytes".toByteArray())
        val m = managerWith(filesDir, client)

        val result = m.download { _, _ -> }

        assertTrue(result.isFailure)
        assertFalse(m.isReady())
        assertFalse(File(filesDir, "asr/gigaam-v3-ru").exists())
        assertFalse(File(filesDir, "asr/.staging-gigaam-v3-ru").exists())
    }

    @Test
    fun `failed download keeps the previous model`() = runBlocking {
        val filesDir = tmp.newFolder("files10")
        // Seed a complete, previously installed model + vad.
        val dir = File(filesDir, "asr/gigaam-v3-ru").apply { mkdirs() }
        File(dir, "model.int8.onnx").writeText("existing-onnx")
        File(dir, "tokens.txt").writeText("existing-tokens")
        File(filesDir, "asr/silero_vad.onnx").writeText("existing-vad")

        // New download serves an INCOMPLETE archive (missing tokens.txt).
        val archive = makeArchive(mapOf("top/model.int8.onnx" to "new-onnx"))
        val client = clientFor(archive, "vad-bytes".toByteArray())
        val m = managerWith(filesDir, client)

        val result = m.download { _, _ -> }

        assertTrue(result.isFailure)
        assertTrue(m.isReady())
        assertEquals("existing-onnx", File(dir, "model.int8.onnx").readText())
        assertEquals("existing-vad", File(m.vadPath()).readText())
    }

    @Test
    fun `download stops when coroutine is cancelled`() = runBlocking {
        val filesDir = tmp.newFolder("files11")
        // A genuinely valid, extractable archive with a ~1 MiB low-compressibility payload:
        // the body must stream over multiple 64 KiB reads (so onProgress fires more than
        // once, giving a real mid-transfer cancellation point) AND unpack must be able to
        // succeed if cancellation is ignored.
        val onnxBytes = kotlin.random.Random(42).nextBytes(1_000_000)
        val archive = tmp.newFile("gigaam-big.tar.bz2")
        BZip2CompressorOutputStream(archive.outputStream()).use { bz ->
            TarArchiveOutputStream(bz).use { tar ->
                fun put(name: String, bytes: ByteArray) {
                    val e = TarArchiveEntry(name)
                    e.size = bytes.size.toLong()
                    tar.putArchiveEntry(e)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
                put("top/model.int8.onnx", onnxBytes)
                put("top/tokens.txt", "t".toByteArray())
            }
        }
        val client = clientFor(archive, "vad-bytes".toByteArray())
        val m = managerWith(filesDir, client)

        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            m.download { _, _ -> job.cancel() }   // cancel from the very first progress tick
        }
        job.start()
        job.join()

        assertTrue(job.isCancelled)
        assertFalse(File(filesDir, "asr/gigaam-v3-ru").exists())   // unpack never ran
        assertFalse(File(filesDir, "asr/silero_vad.onnx").exists())   // vad phase never ran
    }

    // --- v2 -> v3 migration: legacy dir is swept, never resurrected ---

    @Test
    fun `successful download publishes v3 dir and removes legacy v2 dir`() = runBlocking {
        val filesDir = tmp.newFolder("files12")
        val legacy = File(filesDir, "asr/gigaam-v2-ru").apply { mkdirs() }
        File(legacy, "model.int8.onnx").writeText("old model")
        File(legacy, "tokens.txt").writeText("old tokens")
        val legacyStaging = File(filesDir, "asr/.staging-gigaam-v2-ru").apply { mkdirs() }
        val archive = makeArchive(mapOf(
            "top/model.int8.onnx" to "model-bytes",
            "top/tokens.txt" to "tokens-bytes",
        ))
        val m = managerWith(filesDir, clientFor(archive, byteArrayOf(1, 2, 3)))

        val result = m.download { _, _ -> }

        assertTrue(result.isSuccess)
        assertTrue(File(filesDir, "asr/gigaam-v3-ru/model.int8.onnx").isFile)
        assertTrue(File(filesDir, "asr/gigaam-v3-ru/tokens.txt").isFile)
        assertFalse("legacy v2 dir must be cleaned up", legacy.exists())
        assertFalse("orphaned legacy v2 staging dir must be cleaned up", legacyStaging.exists())
        assertTrue(m.isReady())
    }

    @Test
    fun `failed download leaves legacy v2 dir untouched`() = runBlocking {
        val filesDir = tmp.newFolder("files13")
        val legacy = File(filesDir, "asr/gigaam-v2-ru").apply { mkdirs() }
        File(legacy, "model.int8.onnx").writeText("old model")
        File(legacy, "tokens.txt").writeText("old tokens")
        val failing = OkHttpClient.Builder()
            .addInterceptor { chain ->
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(500).message("boom")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            .build()
        val m = managerWith(filesDir, failing)

        val result = m.download { _, _ -> }

        assertTrue(result.isFailure)
        assertTrue("legacy v2 dir must survive a failed download", legacy.exists())
        assertFalse(File(filesDir, "asr/gigaam-v3-ru").exists())
    }

    @Test
    fun `delete removes v3 staging and legacy v2`() = runBlocking {
        val filesDir = tmp.newFolder("files14")
        val v3 = File(filesDir, "asr/gigaam-v3-ru").apply { mkdirs() }
        File(v3, "model.int8.onnx").writeText("m")
        File(v3, "tokens.txt").writeText("t")
        val legacy = File(filesDir, "asr/gigaam-v2-ru").apply { mkdirs() }
        File(legacy, "model.int8.onnx").writeText("old")
        val staging = File(filesDir, "asr/.staging-gigaam-v3-ru").apply { mkdirs() }
        val legacyStaging = File(filesDir, "asr/.staging-gigaam-v2-ru").apply { mkdirs() }
        val m = manager(filesDir)

        m.delete()

        assertFalse(v3.exists())
        assertFalse(legacy.exists())
        assertFalse(staging.exists())
        assertFalse(legacyStaging.exists())
    }

    @Test
    fun `isReady is false when only legacy v2 model is present`() {
        val filesDir = tmp.newFolder("files15")
        val legacy = File(filesDir, "asr/gigaam-v2-ru").apply { mkdirs() }
        File(legacy, "model.int8.onnx").writeText("old model")
        File(legacy, "tokens.txt").writeText("old tokens")
        File(filesDir, "asr").mkdirs()
        File(filesDir, "asr/silero_vad.onnx").writeText("vad")

        assertFalse("after the APK update the model must read as not downloaded", manager(filesDir).isReady())
    }

    // --- Phased progress: the unpack of a ~226 MiB archive must not look like a hang ---

    @Test
    fun `download and untar report phased monotonic progress with real intermediate unpack ticks`() = runBlocking {
        val filesDir = tmp.newFolder("files16")
        // ~1 MiB of incompressible payload: the unpack must stream over many reads of the
        // archive file, so progress has real intermediate points to report.
        val onnxBytes = kotlin.random.Random(7).nextBytes(1_000_000)
        val archive = tmp.newFile("gigaam-progress.tar.bz2")
        BZip2CompressorOutputStream(archive.outputStream()).use { bz ->
            TarArchiveOutputStream(bz).use { tar ->
                fun put(name: String, bytes: ByteArray) {
                    val e = TarArchiveEntry(name)
                    e.size = bytes.size.toLong()
                    tar.putArchiveEntry(e)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
                put("top/model.int8.onnx", onnxBytes)
                put("top/tokens.txt", "t".toByteArray())
            }
        }
        val m = managerWith(filesDir, clientFor(archive, "vad-bytes".toByteArray()))

        val ticks = mutableListOf<Pair<GigaAmModelManager.Phase, Int>>()
        val result = m.download { phase, pct -> ticks += phase to pct }

        assertTrue(result.isSuccess)
        // Every phase is represented, in order, and the bar never goes backwards.
        assertEquals(
            listOf(
                GigaAmModelManager.Phase.DOWNLOAD,
                GigaAmModelManager.Phase.UNPACK,
                GigaAmModelManager.Phase.VAD,
            ),
            ticks.map { it.first }.distinct(),
        )
        assertEquals(ticks.map { it.second }, ticks.map { it.second }.sorted())
        assertEquals(100, ticks.last().second)
        // Each phase stays inside its own slice of the combined bar.
        ticks.forEach { (phase, pct) ->
            val range = when (phase) {
                GigaAmModelManager.Phase.DOWNLOAD -> 0..90
                GigaAmModelManager.Phase.UNPACK -> 90..98
                GigaAmModelManager.Phase.VAD -> 98..100
            }
            assertTrue("$phase reported $pct, outside $range", pct in range)
        }
        val unpackTicks = ticks.filter { it.first == GigaAmModelManager.Phase.UNPACK }.map { it.second }
        assertTrue("unpack must tick more than once", unpackTicks.distinct().size > 1)
        assertEquals(98, unpackTicks.last())

        // untarFlatten on its own over the same archive.
        val untarTicks = mutableListOf<Int>()
        manager(tmp.newFolder("files18")).untarFlatten(archive, tmp.newFolder("target3")) { untarTicks += it }

        assertTrue(untarTicks.isNotEmpty())
        assertEquals(untarTicks, untarTicks.sorted())
        assertTrue("progress must never exceed 100", untarTicks.all { it in 0..100 })
        assertEquals(100, untarTicks.last())
    }

    @Test
    fun `download reports download, unpack and vad phases with monotonic progress`() = runBlocking {
        val filesDir = tmp.newFolder("files16")
        val archive = makeArchive(mapOf(
            "top/model.int8.onnx" to "onnx-bytes",
            "top/tokens.txt" to "tokens",
        ))
        val m = managerWith(filesDir, clientFor(archive, "vad-bytes".toByteArray()))

        val ticks = mutableListOf<Pair<GigaAmModelManager.Phase, Int>>()
        val result = m.download { phase, pct -> ticks += phase to pct }

        assertTrue(result.isSuccess)
        // Published with the known-good hashes a tripped load guard checks against.
        assertEquals(GigaAmModelManager.Integrity.INTACT, m.verifyIntegrity())
        // Every phase is represented, in order, and the bar never goes backwards.
        assertEquals(
            listOf(
                GigaAmModelManager.Phase.DOWNLOAD,
                GigaAmModelManager.Phase.UNPACK,
                GigaAmModelManager.Phase.VAD,
            ),
            ticks.map { it.first }.distinct(),
        )
        assertEquals(ticks.map { it.second }, ticks.map { it.second }.sorted())
        assertEquals(100, ticks.last().second)
        // Each phase stays inside its own slice of the combined bar.
        ticks.forEach { (phase, pct) ->
            val range = when (phase) {
                GigaAmModelManager.Phase.DOWNLOAD -> 0..90
                GigaAmModelManager.Phase.UNPACK -> 90..98
                GigaAmModelManager.Phase.VAD -> 98..100
            }
            assertTrue("$phase reported $pct, outside $range", pct in range)
        }
    }

    @Test
    fun `untarFlatten reports monotonic progress ending at 100`() = runBlocking {
        val target = tmp.newFolder("target3")
        val onnxBytes = kotlin.random.Random(11).nextBytes(1_000_000)
        val archive = tmp.newFile("gigaam-untar.tar.bz2")
        BZip2CompressorOutputStream(archive.outputStream()).use { bz ->
            TarArchiveOutputStream(bz).use { tar ->
                val e = TarArchiveEntry("top/model.int8.onnx")
                e.size = onnxBytes.size.toLong()
                tar.putArchiveEntry(e)
                tar.write(onnxBytes)
                tar.closeArchiveEntry()
            }
        }
        val ticks = mutableListOf<Int>()
        manager(tmp.newFolder("files18")).untarFlatten(archive, target) { ticks += it }

        assertTrue(ticks.isNotEmpty())
        assertEquals(ticks, ticks.sorted())
        assertTrue("progress must never exceed 100", ticks.all { it in 0..100 })
        assertEquals(100, ticks.last())
    }

    // --- Storage precheck: fail early and explicitly, not mid-unpack ---

    @Test
    fun `download fails fast with InsufficientStorage when the volume is too small`() = runBlocking {
        val filesDir = tmp.newFolder("files19")
        val archive = makeArchive(mapOf(
            "top/model.int8.onnx" to "onnx-bytes",
            "top/tokens.txt" to "tokens",
        ))
        val m = managerWith(
            filesDir,
            clientFor(archive, "vad-bytes".toByteArray()),
            usableSpace = GigaAmModelManager.REQUIRED_FREE_BYTES - 1,
        )

        var ticked = false
        val result = m.download { _, _ -> ticked = true }

        val error = result.exceptionOrNull()
        assertTrue("expected InsufficientStorageException, got $error", error is GigaAmModelManager.InsufficientStorageException)
        error as GigaAmModelManager.InsufficientStorageException
        assertEquals(GigaAmModelManager.REQUIRED_FREE_BYTES, error.requiredBytes)
        assertEquals(GigaAmModelManager.REQUIRED_FREE_BYTES - 1, error.availableBytes)
        // Nothing was attempted: no bytes pulled, no files created.
        assertFalse("the precheck must run before any transfer", ticked)
        assertFalse(m.isReady())
        assertFalse(File(filesDir, "asr/gigaam-v3-ru").exists())
    }

    @Test
    fun `download proceeds when free space exactly meets the requirement`() = runBlocking {
        val filesDir = tmp.newFolder("files20")
        val archive = makeArchive(mapOf(
            "top/model.int8.onnx" to "onnx-bytes",
            "top/tokens.txt" to "tokens",
        ))
        val m = managerWith(
            filesDir,
            clientFor(archive, "vad-bytes".toByteArray()),
            usableSpace = GigaAmModelManager.REQUIRED_FREE_BYTES,
        )

        assertTrue(m.download { _, _ -> }.isSuccess)
        assertTrue(m.isReady())
    }

    @Test
    fun `leftovers of an interrupted run are cleared before the storage precheck`() = runBlocking {
        val filesDir = tmp.newFolder("files22")
        // What a power-off mid-unpack leaves behind: the archive in cacheDir (== filesDir in
        // these tests) and a half-written staging dir.
        val staleArchive = File(filesDir, "gigaam-v3-ru.tar.bz2").apply { writeText("stale-archive") }
        val staleStaging = File(filesDir, "asr/.staging-gigaam-v3-ru").apply { mkdirs() }
        File(staleStaging, "model.int8.onnx").writeText("half")
        val archive = makeArchive(mapOf("top/model.int8.onnx" to "new", "top/tokens.txt" to "new"))
        // The volume only meets the requirement once the leftovers are gone, measured at
        // precheck time, not at construction.
        val ctx = mockk<Context>()
        every { ctx.filesDir } returns filesDir
        every { ctx.cacheDir } returns filesDir
        val m = GigaAmModelManager(
            ctx,
            clientFor(archive, "v".toByteArray()),
            usableSpace = {
                if (staleArchive.exists() || staleStaging.exists()) {
                    GigaAmModelManager.REQUIRED_FREE_BYTES - 1
                } else {
                    GigaAmModelManager.REQUIRED_FREE_BYTES
                }
            },
        )

        assertTrue(m.download { _, _ -> }.isSuccess)
        assertTrue(m.isReady())
    }

    @Test
    fun `storage precheck leaves an existing model untouched`() = runBlocking {
        val filesDir = tmp.newFolder("files21")
        val dir = File(filesDir, "asr/gigaam-v3-ru").apply { mkdirs() }
        File(dir, "model.int8.onnx").writeText("existing-onnx")
        File(dir, "tokens.txt").writeText("existing-tokens")
        File(filesDir, "asr/silero_vad.onnx").writeText("existing-vad")
        val archive = makeArchive(mapOf("top/model.int8.onnx" to "new", "top/tokens.txt" to "new"))
        val m = managerWith(filesDir, clientFor(archive, "v".toByteArray()), usableSpace = 0L)

        assertTrue(m.download { _, _ -> }.isFailure)
        assertTrue(m.isReady())
        assertEquals("existing-onnx", File(dir, "model.int8.onnx").readText())
    }

    // --- Round C: multi-spec ASR (v4 EN/RU) + archive SHA-256 + shared VAD ---

    @Test
    fun `v4 spec downloads into gigaam-v4-ru-en without touching v3 dir`() = runBlocking {
        val filesDir = tmp.newFolder("files_v4_ok")
        val v3Dir = File(filesDir, "asr/gigaam-v3-ru").apply { mkdirs() }
        File(v3Dir, "model.int8.onnx").writeText("existing-v3")
        File(v3Dir, "tokens.txt").writeText("v3-tokens")

        val archive = makeArchive(mapOf(
            "top/model.int8.onnx" to "onnx-v4",
            "top/tokens.txt" to "tokens-v4",
        ))
        val v4Url = "https://example.test/gigaam-v4.tar.bz2"
        val v4Spec = AsrModelSpec.GIGAAM_V4_RU_EN.copy(
            url = v4Url,
            archiveSha256 = GigaAmModelManager.sha256(archive),
        )
        val m = managerWith(filesDir, clientFor(archive, "vad-bytes".toByteArray()), spec = v4Spec)

        val result = m.download { _, _ -> }

        assertTrue(result.isSuccess)
        assertTrue(m.isModelReady())
        assertTrue(m.isReady())
        assertTrue(m.modelPath().endsWith("asr/gigaam-v4-ru-en/model.int8.onnx"))
        assertTrue(m.tokensPath().endsWith("asr/gigaam-v4-ru-en/tokens.txt"))
        assertEquals("onnx-v4", File(m.modelPath()).readText())
        assertEquals("tokens-v4", File(m.tokensPath()).readText())
        assertEquals("existing-v3", File(v3Dir, "model.int8.onnx").readText())
        assertEquals("v3-tokens", File(v3Dir, "tokens.txt").readText())
    }

    @Test
    fun `v4 spec download fails on archive SHA-256 mismatch and leaves no model or staging dir`() = runBlocking {
        val filesDir = tmp.newFolder("files_v4_bad_sha")
        val archive = makeArchive(mapOf(
            "top/model.int8.onnx" to "onnx-v4",
            "top/tokens.txt" to "tokens-v4",
        ))
        val v4Spec = AsrModelSpec.GIGAAM_V4_RU_EN.copy(
            url = "https://example.test/gigaam-v4.tar.bz2",
            archiveSha256 = "0".repeat(64),
        )
        val m = managerWith(filesDir, clientFor(archive, "vad-bytes".toByteArray()), spec = v4Spec)

        val result = m.download { _, _ -> }

        assertTrue(result.isFailure)
        assertFalse(m.isModelReady())
        assertFalse(File(filesDir, "asr/gigaam-v4-ru-en").exists())
        assertFalse(File(filesDir, "asr/.staging-gigaam-v4-ru-en").exists())
    }

    @Test
    fun `v4 download reuses shared VAD downloaded by v3 without requesting VAD URL again`() = runBlocking {
        val filesDir = tmp.newFolder("files_shared_vad")
        val v3Archive = makeArchive(mapOf("top/model.int8.onnx" to "v3", "top/tokens.txt" to "v3t"))
        val v4Archive = makeArchive(mapOf("top/model.int8.onnx" to "v4", "top/tokens.txt" to "v4t"))
        val v4Url = "https://example.test/gigaam-v4.tar.bz2"
        val v4Spec = AsrModelSpec.GIGAAM_V4_RU_EN.copy(
            url = v4Url,
            archiveSha256 = GigaAmModelManager.sha256(v4Archive),
        )
        val counts = mutableMapOf<String, Int>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                counts[url] = (counts[url] ?: 0) + 1
                val bytes = when (url) {
                    GigaAmModelManager.VAD_URL -> "vad-bytes".toByteArray()
                    v4Url -> v4Archive.readBytes()
                    else -> v3Archive.readBytes()
                }
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()

        val v3 = managerWith(filesDir, http)
        assertTrue(v3.download { _, _ -> }.isSuccess)
        assertEquals(1, counts[GigaAmModelManager.VAD_URL])

        val v4 = managerWith(filesDir, http, spec = v4Spec)
        assertTrue(v4.isVadReady())
        assertFalse(v4.isModelReady())

        assertTrue(v4.download { _, _ -> }.isSuccess)
        assertTrue(v4.isReady())
        assertEquals(1, counts[GigaAmModelManager.VAD_URL])
    }

    @Test
    fun `downloadVad fetches only VAD URL and marks vadReady without marking modelReady`() = runBlocking {
        val filesDir = tmp.newFolder("files_vad_only")
        val requestedUrls = mutableListOf<String>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                requestedUrls += url
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body("vad-bytes".toByteArray().toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()
        val m = managerWith(filesDir, http)

        val result = m.downloadVad { }

        assertTrue(result.isSuccess)
        assertEquals(listOf(GigaAmModelManager.VAD_URL), requestedUrls)
        assertTrue(m.isVadReady())
        assertFalse(m.isModelReady())
        assertFalse(m.isReady())
    }

    @Test
    fun `v4 storage precheck uses spec requiredFreeBytes`() = runBlocking {
        val filesDir = tmp.newFolder("files_v4_space")
        val archive = makeArchive(mapOf("top/model.int8.onnx" to "v4", "top/tokens.txt" to "v4t"))
        val v4Spec = AsrModelSpec.GIGAAM_V4_RU_EN.copy(
            url = "https://example.test/gigaam-v4.tar.bz2",
            archiveSha256 = GigaAmModelManager.sha256(archive),
        )
        val m = managerWith(
            filesDir,
            clientFor(archive, "vad-bytes".toByteArray()),
            usableSpace = 100L * 1024 * 1024,
            spec = v4Spec,
        )

        val result = m.download { _, _ -> }

        val error = result.exceptionOrNull()
        assertTrue("expected InsufficientStorageException, got $error", error is GigaAmModelManager.InsufficientStorageException)
        error as GigaAmModelManager.InsufficientStorageException
        assertEquals(450L * 1024 * 1024, error.requiredBytes)
        assertEquals(100L * 1024 * 1024, error.availableBytes)
    }

    @Test
    fun `concurrent v4 download and v3 downloadVad do not collide on VAD temp file`() = runBlocking {
        val filesDir = tmp.newFolder("files_vad_concurrent")
        val v4Archive = makeArchive(mapOf("top/model.int8.onnx" to "v4", "top/tokens.txt" to "v4t"))
        val v4Url = "https://example.test/gigaam-v4.tar.bz2"
        val v4Spec = AsrModelSpec.GIGAAM_V4_RU_EN.copy(
            url = v4Url,
            archiveSha256 = GigaAmModelManager.sha256(v4Archive),
        )
        val vadBytes = "full-silero-vad-payload-bytes-0123456789".toByteArray()
        val splitAt = 12
        val vadCallCount = AtomicInteger(0)
        val v4VadInProgress = CountDownLatch(1)
        val releaseV4Vad = CountDownLatch(1)

        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val body: ResponseBody = when (url) {
                    v4Url -> v4Archive.readBytes().toResponseBody("application/octet-stream".toMediaType())
                    GigaAmModelManager.VAD_URL -> if (vadCallCount.incrementAndGet() == 1) {
                        val stream = object : InputStream() {
                            private var stage = 0
                            override fun read(): Int = throw UnsupportedOperationException()
                            override fun read(b: ByteArray, off: Int, len: Int): Int = when (stage) {
                                0 -> {
                                    stage = 1
                                    vadBytes.copyInto(b, off, 0, splitAt)
                                    splitAt
                                }
                                1 -> {
                                    v4VadInProgress.countDown()
                                    check(releaseV4Vad.await(5, TimeUnit.SECONDS)) { "timed out waiting to release v4 VAD" }
                                    stage = 2
                                    val rest = vadBytes.size - splitAt
                                    vadBytes.copyInto(b, off, splitAt, vadBytes.size)
                                    rest
                                }
                                else -> -1
                            }
                        }
                        object : ResponseBody() {
                            override fun contentType(): MediaType = "application/octet-stream".toMediaType()
                            override fun contentLength(): Long = vadBytes.size.toLong()
                            override fun source(): BufferedSource = stream.source().buffer()
                        }
                    } else {
                        vadBytes.toResponseBody("application/octet-stream".toMediaType())
                    }
                    else -> error("unexpected URL: $url")
                }
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(body)
                    .build()
            }
            .build()

        val models = AsrModels { spec -> managerWith(filesDir, http, spec = spec) }
        val v3 = models.vadManager()
        val v4 = models.manager(v4Spec)

        val v4Job = async(Dispatchers.IO) { v4.download { _, _ -> } }
        assertTrue("v4 VAD download never started", v4VadInProgress.await(5, TimeUnit.SECONDS))

        val v3Result = v3.downloadVad { }
        releaseV4Vad.countDown()
        val v4Result = v4Job.await()

        assertTrue("v3 downloadVad failed: ${v3Result.exceptionOrNull()}", v3Result.isSuccess)
        assertTrue("v4 download failed: ${v4Result.exceptionOrNull()}", v4Result.isSuccess)
        assertArrayEquals(vadBytes, File(v4.vadPath()).readBytes())
        assertEquals(GigaAmModelManager.Integrity.INTACT, v4.verifyIntegrity())
        assertEquals(GigaAmModelManager.Integrity.INTACT, v3.verifyVadIntegrity())
    }

    @Test
    fun `download fetches only VAD URL when model files are already on disk`() = runBlocking {
        val filesDir = tmp.newFolder("files_model_present_no_vad")
        val dir = File(filesDir, "asr/gigaam-v3-ru").apply { mkdirs() }
        File(dir, "model.int8.onnx").writeText("existing-onnx")
        File(dir, "tokens.txt").writeText("existing-tokens")

        val vadBytes = "vad-bytes".toByteArray()
        val requestedUrls = mutableListOf<String>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                requestedUrls += url
                val bytes = if (url == GigaAmModelManager.VAD_URL) vadBytes else "unexpected".toByteArray()
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()
        val m = managerWith(filesDir, http)
        assertTrue(m.isModelReady())
        assertFalse(m.isVadReady())

        val result = m.download { _, _ -> }

        assertTrue(result.isSuccess)
        assertTrue(m.isReady())
        assertEquals(listOf(GigaAmModelManager.VAD_URL), requestedUrls)
        assertArrayEquals(vadBytes, File(m.vadPath()).readBytes())
    }

    // --- Round 2 fixes: hasLoadedOk() and hasFilesOnDisk() ---

    @Test
    fun `hasLoadedOk is false after download, true after model integrity record, and false after delete or dir removal`() = runBlocking {
        val filesDir = tmp.newFolder("files_has_loaded_ok")
        val archive = makeArchive(mapOf(
            "top/model.int8.onnx" to "onnx-bytes",
            "top/tokens.txt" to "tokens",
        ))
        val m = managerWith(filesDir, clientFor(archive, "vad-bytes".toByteArray()))

        assertFalse(m.hasLoadedOk())
        assertTrue(m.download { _, _ -> }.isSuccess)
        assertFalse("download alone must not mark the model as loaded", m.hasLoadedOk())

        m.recordIntegrityIfMissing(model = true)
        assertTrue(m.hasLoadedOk())

        m.delete()
        assertFalse(m.hasLoadedOk())

        // Re-seed a complete dir, mark loaded, then remove the dir behind the manager's back.
        val dir = File(filesDir, "asr/gigaam-v3-ru").apply { mkdirs() }
        File(dir, "model.int8.onnx").writeText("onnx-bytes")
        File(dir, "tokens.txt").writeText("tokens")
        m.recordIntegrityIfMissing(model = true)
        assertTrue(m.hasLoadedOk())

        dir.deleteRecursively()
        assertFalse("missing model dir must not report hasLoadedOk", m.hasLoadedOk())
    }

    @Test
    fun `hasFilesOnDisk detects partial model, staging, and v3-only legacy v2 leftovers until delete`() = runBlocking {
        val filesDir = tmp.newFolder("files_on_disk")
        val v3 = managerWith(filesDir, OkHttpClient(), spec = AsrModelSpec.GIGAAM_V3_RU)
        val v4 = managerWith(filesDir, OkHttpClient(), spec = AsrModelSpec.GIGAAM_V4_RU_EN)
        assertFalse(v3.hasFilesOnDisk())
        assertFalse(v4.hasFilesOnDisk())

        // Partial (incomplete) model dir counts as files on disk.
        val v3Dir = File(filesDir, "asr/gigaam-v3-ru").apply { mkdirs() }
        File(v3Dir, "model.int8.onnx").writeText("partial")
        assertTrue(v3.hasFilesOnDisk())
        v3.delete()
        assertFalse(v3.hasFilesOnDisk())

        // Staging dir counts as files on disk.
        val v4Staging = File(filesDir, "asr/.staging-gigaam-v4-ru-en").apply { mkdirs() }
        assertTrue(v4.hasFilesOnDisk())
        v4.delete()
        assertFalse(v4.hasFilesOnDisk())
        assertFalse(v4Staging.exists())

        // Legacy v2 dir and its staging count for v3 only, never for v4.
        val legacy = File(filesDir, "asr/gigaam-v2-ru").apply { mkdirs() }
        assertTrue(v3.hasFilesOnDisk())
        assertFalse(v4.hasFilesOnDisk())
        v3.delete()
        assertFalse(v3.hasFilesOnDisk())
        assertFalse(legacy.exists())

        val legacyStaging = File(filesDir, "asr/.staging-gigaam-v2-ru").apply { mkdirs() }
        assertTrue(v3.hasFilesOnDisk())
        assertFalse(v4.hasFilesOnDisk())
        v3.delete()
        assertFalse(v3.hasFilesOnDisk())
        assertFalse(legacyStaging.exists())
    }
}
