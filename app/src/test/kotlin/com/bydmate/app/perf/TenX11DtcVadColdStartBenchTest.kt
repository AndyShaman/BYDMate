package com.bydmate.app.perf

import android.content.SharedPreferences
import com.bydmate.app.data.dtc.DtcBlock
import com.bydmate.app.data.dtc.DtcBlockName
import com.bydmate.app.data.dtc.DtcDescriber
import com.bydmate.app.data.dtc.DtcEnergy
import com.bydmate.app.data.dtc.DtcFound
import com.bydmate.app.data.dtc.DtcKind
import com.bydmate.app.data.dtc.DtcRow
import com.bydmate.app.voice.AsrArchiveIo
import com.bydmate.app.voice.AsrLoadGuard
import com.bydmate.app.voice.GigaAmAsrEngine
import com.bydmate.app.voice.GigaAmModelManager
import com.bydmate.app.voice.RecognizerHandle
import com.bydmate.app.voice.VadHandle
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.File
import java.io.FileReader
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class TenX11DtcVadColdStartBenchTest {

    @get:Rule val tmp = TemporaryFolder()

    // -------------------------------------------------------------------------
    // B11a: DtcDescriber real assets (streaming filtered lookup + tiny cache)
    // -------------------------------------------------------------------------

    @Test
    fun b11_dtcDescriber_realAssets() = runBlocking {
        val dtcDir = listOf(
            File("src/main/assets/dtc"),
            File("app/src/main/assets/dtc"),
        ).first { it.isDirectory }
        assertTrue("DTC asset directory must exist", File(dtcDir, "rows.tsv").exists())

        val realCodes = listOf(
            DtcFound(0x712, DtcRow("B1108-11", 0x09, DtcKind.NOW), DtcBlockName(DtcBlock.BODY, 0x712)),
            DtcFound(0x712, DtcRow("B1109-13", 0x09, DtcKind.NOW), DtcBlockName(DtcBlock.BODY, 0x712)),
            DtcFound(0x712, DtcRow("B110A-02", 0x09, DtcKind.NOW), DtcBlockName(DtcBlock.BODY, 0x712)),
            DtcFound(0x712, DtcRow("B110B-07", 0x09, DtcKind.NOW), DtcBlockName(DtcBlock.BODY, 0x712)),
            DtcFound(0x712, DtcRow("B110C-09", 0x09, DtcKind.NOW), DtcBlockName(DtcBlock.BODY, 0x712)),
        )

        val heapBefore = BaselineMetrics.usedHeapMb()
        val allocBefore = BaselineMetrics.threadAllocatedBytes()
        val t0 = System.nanoTime()
        val describer = DtcDescriber(
            open = { name -> FileReader(File(dtcDir, name), Charsets.UTF_8) },
            autoType = { 260 },
            energy = { DtcEnergy.EV },
            dispatcher = Dispatchers.Unconfined,
        )
        val described = describer.describe(realCodes)
        val coldMs = (System.nanoTime() - t0) / 1_000_000.0
        val allocMb = (BaselineMetrics.threadAllocatedBytes() - allocBefore) / (1024.0 * 1024.0)
        val heapAfter = BaselineMetrics.usedHeapMb()
        val retainedHeapMb = (heapAfter - heapBefore).coerceAtLeast(0.0)

        assertEquals("All 5 real codes should resolve descriptions", 5, described.size)

        val tWarm0 = System.nanoTime()
        val warmDescribed = describer.describe(realCodes)
        val warmMs = (System.nanoTime() - tWarm0) / 1_000_000.0
        assertEquals(5, warmDescribed.size)

        val assetSizeMb = listOf("texts.tsv", "manuals.tsv", "rows.tsv", "models.tsv")
            .sumOf { File(dtcDir, it).length() } / (1024.0 * 1024.0)

        BaselineMetrics.emit("B11_DTC", "asset_files_mb", BaselineMetrics.fmt2(assetSizeMb))
        BaselineMetrics.emit("B11_DTC", "cold_load_and_describe_5_ms", BaselineMetrics.fmt2(coldMs))
        BaselineMetrics.emit("B11_DTC", "cold_load_alloc_mb", BaselineMetrics.fmt2(allocMb))
        BaselineMetrics.emit("B11_DTC", "permanent_retained_heap_mb", BaselineMetrics.fmt3(retainedHeapMb))
        BaselineMetrics.emit("B11_DTC", "warm_describe_5_ms", BaselineMetrics.fmt3(warmMs))
    }

    // -------------------------------------------------------------------------
    // B11b: GigaAmAsrEngine pre-warmed Silero VAD on Android 11/12/13
    // -------------------------------------------------------------------------

    @Test
    fun b11_gigaAmAsrEngine_warmVadPrebuilt() = runBlocking {
        val commitCount = AtomicInteger(0)
        val prefs = CountingSharedPreferences(commitCount)
        val loadGuard = AsrLoadGuard(prefs)

        val modelManager = mockk<GigaAmModelManager>(relaxed = true) {
            every { isReady() } returns true
            coEvery { recordIntegrityIfMissing(any()) } returns Unit
        }

        val pendingPrewarms = ArrayList<Runnable>()
        val bgExecutor = Executor { task -> pendingPrewarms.add(task) }
        val vadBuildCount = AtomicInteger(0)

        val engine = GigaAmAsrEngine(
            modelManager = modelManager,
            recognizerFactory = {
                object : RecognizerHandle {
                    override fun decode(samples: FloatArray): String = ""
                    override fun close() { /* no-op */ }
                }
            },
            vadFactory = {
                vadBuildCount.incrementAndGet()
                Thread.sleep(200)
                object : VadHandle {
                    override fun acceptWaveform(samples: FloatArray) { /* no-op */ }
                    override fun isSpeechDetected(): Boolean = false
                    override fun empty(): Boolean = true
                    override fun front(): FloatArray = FloatArray(0)
                    override fun pop() { /* no-op */ }
                    override fun close() { /* no-op */ }
                }
            },
            loadGuard = loadGuard,
            warmVad = true,
            requireWarmBeforeListening = false,
            prewarmExecutor = bgExecutor,
            integrityExecutor = Executor { /* no-op */ },
        )

        assertFalse("Android 11+ must not block cold PTT with thinking gate", engine.requiresWarmBeforeListening())
        engine.warmUp()
        val commitsAfterWarmup = commitCount.get()

        val pttLatenciesMs = ArrayList<Double>(5)
        var pttCriticalPathCommits = 0
        repeat(5) {
            val commitsBeforePtt = commitCount.get()
            val t0 = System.nanoTime()
            engine.transcribe(flowOf(ShortArray(512))).toList()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            pttCriticalPathCommits += commitCount.get() - commitsBeforePtt
            pttLatenciesMs.add(elapsedMs)

            // Simulate realistic inter-PTT idle window where background prewarm finishes off-path.
            val jobs = pendingPrewarms.toList()
            pendingPrewarms.clear()
            jobs.forEach { it.run() }
        }
        val bgPrewarmCommits = commitCount.get() - commitsAfterWarmup - pttCriticalPathCommits

        assertEquals("0 commits on PTT critical path", 0, pttCriticalPathCommits)
        assertTrue("Median PTT VAD delay must be < 50 ms (was 204 ms before)", BaselineMetrics.median(pttLatenciesMs) < 50.0)
        engine.release()

        BaselineMetrics.emit("B11_VAD", "warmup_commits", commitsAfterWarmup)
        BaselineMetrics.emit("B11_VAD", "ptt_5_critical_path_commits", pttCriticalPathCommits)
        BaselineMetrics.emit("B11_VAD", "bg_prewarm_commits", bgPrewarmCommits)
        BaselineMetrics.emit("B11_VAD", "total_vad_builds_incl_bg", vadBuildCount.get())
        BaselineMetrics.emit("B11_VAD", "ptt_latencies_ms", pttLatenciesMs.joinToString(",") { BaselineMetrics.fmt3(it) })
        BaselineMetrics.emit("B11_VAD", "ptt_median_ms", BaselineMetrics.fmt3(BaselineMetrics.median(pttLatenciesMs)))
        BaselineMetrics.emit("B11_VAD", "ptt_total_5_ms", BaselineMetrics.fmt3(pttLatenciesMs.sum()))
    }

    // -------------------------------------------------------------------------
    // B11c: AsrArchiveIo 35 MB gzip unpack + SHA-256 (BEFORE 2x read vs AFTER 1x inline)
    // -------------------------------------------------------------------------

    @Test
    fun b11_asrArchiveIo_35mbGzipUnpackAndSha256() = runBlocking {
        val rawSizeBytes = 35 * 1024 * 1024
        val gzFile = tmp.newFile("model-35mb.tzf.gz")
        // Realistic low-compressibility payload (quantized int8 model weights do not compress to 0.1 MB).
        val rng = kotlin.random.Random(1011)
        val chunk = ByteArray(64 * 1024)
        GZIPOutputStream(gzFile.outputStream().buffered(65_536)).use { gz ->
            var remaining = rawSizeBytes
            while (remaining > 0) {
                val n = minOf(chunk.size, remaining)
                rng.nextBytes(chunk)
                gz.write(chunk, 0, n)
                remaining -= n
            }
        }
        val gzSizeBytes = gzFile.length()

        // BEFORE pattern: default 512 B GZIPInputStream buffer + 8 KiB BufferedInputStream + separate full-file sha256() re-read
        val destBefore = tmp.newFile("out-before.tzf")
        val tBefore0 = System.nanoTime()
        GZIPInputStream(BufferedInputStream(gzFile.inputStream())).use { gz ->
            destBefore.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = gz.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.fd.sync()
            }
        }
        val beforeSha = AsrArchiveIo.sha256(destBefore)
        val beforeMs = (System.nanoTime() - tBefore0) / 1_000_000.0
        val beforeReadBytes = gzSizeBytes + destBefore.length()

        // AFTER pattern: 64 KiB BufferedInputStream + 64 KiB GZIPInputStream + inline SHA-256 (0 re-read)
        val destAfter = tmp.newFile("out-after.tzf")
        val tAfter0 = System.nanoTime()
        val afterSha = AsrArchiveIo.gunzipToFile(gzFile, destAfter)
        val afterMs = (System.nanoTime() - tAfter0) / 1_000_000.0
        val afterReadBytes = gzSizeBytes

        assertEquals("Inline SHA-256 must match full-file SHA-256", beforeSha, afterSha)
        assertEquals(rawSizeBytes.toLong(), destAfter.length())

        BaselineMetrics.emit("B11_ARCHIVE_IO", "raw_size_mb", BaselineMetrics.fmt2(rawSizeBytes / (1024.0 * 1024.0)))
        BaselineMetrics.emit("B11_ARCHIVE_IO", "gz_size_mb", BaselineMetrics.fmt2(gzSizeBytes / (1024.0 * 1024.0)))
        BaselineMetrics.emit("B11_ARCHIVE_IO", "before_disk_read_mb", BaselineMetrics.fmt2(beforeReadBytes / (1024.0 * 1024.0)))
        BaselineMetrics.emit("B11_ARCHIVE_IO", "after_disk_read_mb", BaselineMetrics.fmt2(afterReadBytes / (1024.0 * 1024.0)))
        BaselineMetrics.emit("B11_ARCHIVE_IO", "before_unpack_and_sha_ms", BaselineMetrics.fmt2(beforeMs))
        BaselineMetrics.emit("B11_ARCHIVE_IO", "after_unpack_and_sha_ms", BaselineMetrics.fmt2(afterMs))
    }

    private class CountingSharedPreferences(private val commitCounter: AtomicInteger) : SharedPreferences {
        private val map = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) { /* no-op */ }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) { /* no-op */ }

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private val removed = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removed.add(key) }
            override fun clear() = apply { clearAll = true }

            private fun flush() {
                if (clearAll) map.clear()
                removed.forEach { map.remove(it) }
                map.putAll(pending)
            }

            override fun commit(): Boolean {
                commitCounter.incrementAndGet()
                flush()
                return true
            }

            override fun apply() {
                flush()
            }
        }
    }
}
