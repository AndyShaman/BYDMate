package com.bydmate.app.voice

import android.content.Context
import android.content.SharedPreferences
import com.bydmate.app.voice.GigaAmModelManager.Integrity
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

class TinyAsrModelManagerTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun gzipBytes(raw: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(raw) }
        }.toByteArray()

    private fun writeGz(name: String, raw: ByteArray): File =
        tmp.newFile(name).apply { writeBytes(gzipBytes(raw)) }

    private fun managerWith(
        filesDir: File,
        http: OkHttpClient,
        spec: AsrModelSpec,
        tinyAsrVadSha256: String? = null,
        usableSpace: Long = Long.MAX_VALUE,
    ): GigaAmModelManager {
        val ctx = mockk<Context>()
        every { ctx.filesDir } returns filesDir
        every { ctx.cacheDir } returns filesDir
        return GigaAmModelManager(
            context = ctx,
            http = http,
            usableSpace = { usableSpace },
            spec = spec,
            tinyAsrVadSha256 = tinyAsrVadSha256,
        )
    }

    private fun fakeHttp(routes: Map<String, ByteArray>, hits: MutableMap<String, Int> = mutableMapOf()): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                hits[url] = (hits[url] ?: 0) + 1
                val payload = routes[url] ?: error("unexpected URL: $url")
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(payload.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()

    @Test
    fun `TinyASR download unpacks tzf, downloads both shared VADs, verifies integrity, and reuses VADs across packs`() = runBlocking {
        val filesDir = tmp.newFolder("tiny_ok")
        val esRaw = "fake-tzf-es-payload".toByteArray()
        val plRaw = "fake-tzf-pl-payload".toByteArray()
        val tinyVadRaw = "silero-v5-onnx-bytes".toByteArray()
        val sherpaVadRaw = "silero-v4-onnx-bytes".toByteArray()

        val esGz = writeGz("es.tzf.gz", esRaw)
        val plGz = writeGz("pl.tzf.gz", plRaw)
        val tinyVadGz = writeGz("tiny_vad.onnx.gz", tinyVadRaw)

        val esSpec = AsrModelSpec.TINYASR_ES.copy(
            url = "https://example.test/es.tzf.gz",
            archiveSha256 = GigaAmModelManager.sha256(esGz),
        )
        val plSpec = AsrModelSpec.TINYASR_PL.copy(
            url = "https://example.test/pl.tzf.gz",
            archiveSha256 = GigaAmModelManager.sha256(plGz),
        )
        val tinyVadSha = GigaAmModelManager.sha256(tinyVadGz)

        val hits = mutableMapOf<String, Int>()
        val http = fakeHttp(
            mapOf(
                esSpec.url to esGz.readBytes(),
                plSpec.url to plGz.readBytes(),
                AsrModelSpec.TINYASR_VAD_URL to tinyVadGz.readBytes(),
                GigaAmModelManager.VAD_URL to sherpaVadRaw,
            ),
            hits,
        )

        val esMgr = managerWith(filesDir, http, esSpec, tinyAsrVadSha256 = tinyVadSha)
        assertFalse(esMgr.isReady())
        assertTrue(esMgr.isTinyAsr())

        val ticks = mutableListOf<Pair<GigaAmModelManager.Phase, Int>>()
        val esRes = esMgr.download { phase, pct -> ticks += phase to pct }
        assertTrue(esRes.isSuccess)
        assertTrue(esMgr.isReady())
        assertEquals("fake-tzf-es-payload", File(esMgr.tinyAsrModelPath()).readText())
        assertEquals("silero-v5-onnx-bytes", File(esMgr.tinyAsrVadPath()).readText())
        assertEquals("silero-v4-onnx-bytes", File(esMgr.vadPath()).readText())
        assertEquals(Integrity.INTACT, esMgr.verifyIntegrity())
        assertEquals(100, ticks.last().second)
        assertEquals(ticks.map { it.second }, ticks.map { it.second }.sorted())
        assertEquals(1, hits[AsrModelSpec.TINYASR_VAD_URL])
        assertEquals(1, hits[GigaAmModelManager.VAD_URL])

        // Second TinyASR language reuses BOTH shared VADs without requesting either VAD URL again.
        val plMgr = managerWith(filesDir, http, plSpec, tinyAsrVadSha256 = tinyVadSha)
        assertFalse(plMgr.isReady())
        assertTrue(plMgr.download { _, _ -> }.isSuccess)
        assertTrue(plMgr.isReady())
        assertEquals("fake-tzf-pl-payload", File(plMgr.tinyAsrModelPath()).readText())
        assertEquals(Integrity.INTACT, plMgr.verifyIntegrity())
        assertEquals(1, hits[AsrModelSpec.TINYASR_VAD_URL])
        assertEquals(1, hits[GigaAmModelManager.VAD_URL])

        // Deleting one TinyASR pack keeps both shared VADs intact for the other pack.
        esMgr.delete()
        assertFalse(esMgr.isReady())
        assertTrue(plMgr.isReady())
        assertTrue(File(plMgr.tinyAsrVadPath()).isFile)
        assertTrue(File(plMgr.vadPath()).isFile)
    }

    @Test
    fun `TinyASR download fails on archive SHA-256 mismatch and leaves no files`() = runBlocking {
        val filesDir = tmp.newFolder("tiny_bad_sha")
        val esGz = writeGz("es_bad.tzf.gz", "payload".toByteArray())
        val esSpec = AsrModelSpec.TINYASR_ES.copy(
            url = "https://example.test/es_bad.tzf.gz",
            archiveSha256 = "0".repeat(64),
        )
        val http = fakeHttp(mapOf(esSpec.url to esGz.readBytes()))
        val m = managerWith(filesDir, http, esSpec)

        val result = m.download { _, _ -> }
        assertTrue(result.isFailure)
        assertFalse(m.isReady())
        assertFalse(File(filesDir, "asr/tinyasr-es").exists())
        assertFalse(File(filesDir, "asr/.staging-tinyasr-es").exists())
    }

    @Test
    fun `TinyASR download fails on TinyASR VAD SHA-256 mismatch without publishing corrupt VAD`() = runBlocking {
        val filesDir = tmp.newFolder("tiny_bad_vad_sha")
        val esGz = writeGz("es2.tzf.gz", "payload".toByteArray())
        val badVadGz = writeGz("bad_vad.onnx.gz", "corrupt".toByteArray())
        val esSpec = AsrModelSpec.TINYASR_ES.copy(
            url = "https://example.test/es2.tzf.gz",
            archiveSha256 = GigaAmModelManager.sha256(esGz),
        )
        val http = fakeHttp(
            mapOf(
                esSpec.url to esGz.readBytes(),
                AsrModelSpec.TINYASR_VAD_URL to badVadGz.readBytes(),
            ),
        )
        val m = managerWith(filesDir, http, esSpec, tinyAsrVadSha256 = "f".repeat(64))

        val result = m.download { _, _ -> }
        assertTrue(result.isFailure)
        assertFalse(m.isTinyAsrVadReady())
        assertFalse(m.isReady())
    }

    @Test
    fun `corrupt TinyASR VAD is detected by verifyIntegrity and removed by AsrGuardRecovery`() = runBlocking {
        val filesDir = tmp.newFolder("tiny_corrupt_vad")
        val esGz = writeGz("es3.tzf.gz", "model-ok".toByteArray())
        val tinyVadGz = writeGz("vad3.onnx.gz", "tiny-vad-ok".toByteArray())
        val esSpec = AsrModelSpec.TINYASR_ES.copy(
            url = "https://example.test/es3.tzf.gz",
            archiveSha256 = GigaAmModelManager.sha256(esGz),
        )
        val http = fakeHttp(
            mapOf(
                esSpec.url to esGz.readBytes(),
                AsrModelSpec.TINYASR_VAD_URL to tinyVadGz.readBytes(),
                GigaAmModelManager.VAD_URL to "sherpa-vad-ok".toByteArray(),
            ),
        )
        val m = managerWith(filesDir, http, esSpec, tinyAsrVadSha256 = GigaAmModelManager.sha256(tinyVadGz))
        assertTrue(m.download { _, _ -> }.isSuccess)
        assertEquals(Integrity.INTACT, m.verifyIntegrity())

        // Corrupt only the TinyASR v5 VAD while leaving model.tzf and sherpa silero_vad.onnx intact.
        File(m.tinyAsrVadPath()).writeText("corrupted-v5")
        assertEquals(Integrity.CORRUPT, m.verifyIntegrity())
        assertEquals(Integrity.CORRUPT, m.verifyTinyAsrVadIntegrity())
        assertEquals(Integrity.INTACT, m.verifyVadIntegrity())

        val guardPrefs = InMemorySharedPrefs()
        val prevProcessGuard = AsrLoadGuard(guardPrefs)
        repeat(AsrLoadGuard.TRIP_THRESHOLD) {
            prevProcessGuard.noteLoadBegin(AsrLoadGuard.ARTIFACT_RECOGNIZER, esSpec.id)
        }
        val guard = AsrLoadGuard(guardPrefs)
        val recovery = AsrGuardRecovery(guard, m, InMemorySharedPrefs())
        val outcome = recovery.run()

        assertEquals(AsrGuardRecovery.Outcome.DELETED, outcome)
        assertFalse("corrupt tinyasr_silero_vad.onnx must be deleted", File(m.tinyAsrVadPath()).exists())
        assertTrue("intact shared sherpa silero_vad.onnx must survive", File(m.vadPath()).exists())
    }

    private class InMemorySharedPrefs : SharedPreferences {
        private val map = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key in map
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { if (k != null) pending[k] = v }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
            override fun remove(k: String?) = apply { if (k != null) pending[k] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) map.clear()
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
