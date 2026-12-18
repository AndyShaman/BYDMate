package com.bydmate.app.keypage

import android.content.Context
import android.os.Debug
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.DriverMemory
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.car.DashboardBgState
import com.bydmate.app.data.docs.ChangelogBadgePolicy
import com.bydmate.app.data.headunit.HeadUnitMonitorRepository
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.setup.SetupField
import com.bydmate.app.data.setup.SetupPresetCodec
import com.bydmate.app.data.setup.SetupPresetParseResult
import com.bydmate.app.data.setup.SetupValue
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.ui.settings.StatusMonitorViewModel
import com.bydmate.app.voice.DriverPreferenceResolver
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Failing (RED) unit & contract tests for Opus 5.5 High review findings:
 * OP-01..OP-09, OP-11, OP-12.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@Suppress("TooManyFunctions")
class OpusReviewPolishTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val httpClient = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .build()

    // ── OP-01: KeyPageHttp Referrer-Policy & KeyPageServer Origin: null ──────

    @Test
    fun `OP-01 GET uses same-origin Referrer-Policy and POST accepts Origin null while rejecting cross-site`() {
        val submitCount = AtomicInteger(0)
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            bindHost = "127.0.0.1",
            onSubmit = {
                submitCount.incrementAndGet()
                KeyDecision.Rejected("keep-open")
            },
            onEnded = {},
        )
        try {
            val port = server.start()
            val getReq = Request.Builder().url("http://127.0.0.1:$port/k/${server.token}").get().build()
            httpClient.newCall(getReq).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals(
                    "Referrer-Policy must be same-origin so browsers send full Origin on form POST",
                    "same-origin",
                    resp.header("Referrer-Policy")?.lowercase(),
                )
            }

            val evilCode = postFormWithOrigin(port, server.token, origin = "http://evil.example")
            assertEquals(403, evilCode)
            assertEquals("Cross-site Origin must still be rejected", 0, submitCount.get())

            val nullOriginCode = postFormWithOrigin(port, server.token, origin = "null")
            assertEquals("Origin: null from strict browser Referrer-Policy must be accepted", 200, nullOriginCode)
            assertEquals(1, submitCount.get())
        } finally {
            server.stop()
        }
    }

    // ── OP-02: KeyFormValidator WEBHOOK_URL matches WebhookTelemetryClient ───

    @Test
    fun `OP-02 KeyFormValidator rejects non-loopback http webhook URL and accepts https and loopback`() {
        val lanResult = KeyFormValidator.validate(
            KeySlot.WEBHOOK_URL,
            mapOf("key" to "http://192.168.1.10:8080/hook"),
        )
        assertTrue("Non-loopback cleartext HTTP webhook URL must fail validation", lanResult.isFailure)

        assertEquals(
            Result.success(KeySubmission(key = "https://example.com/hook")),
            KeyFormValidator.validate(KeySlot.WEBHOOK_URL, mapOf("key" to "https://example.com/hook")),
        )
        assertEquals(
            Result.success(KeySubmission(key = "http://127.0.0.1:8080/hook")),
            KeyFormValidator.validate(KeySlot.WEBHOOK_URL, mapOf("key" to "http://127.0.0.1:8080/hook")),
        )
        assertEquals(
            Result.success(KeySubmission(key = "http://localhost:8080/hook")),
            KeyFormValidator.validate(KeySlot.WEBHOOK_URL, mapOf("key" to "http://localhost:8080/hook")),
        )
    }

    // ── OP-03: StatusMonitorViewModel separates a11y and notifications ───────

    @Test
    fun `OP-03 buildSupportSummary reports separate a11y off and notifications on`() = runBlocking {
        val prevA11y = SteeringWheelKeyService.isConnected
        val prevNotif = MediaSessionListenerService.isConnected
        try {
            SteeringWheelKeyService.isConnected = false
            MediaSessionListenerService.isConnected = true
            val backgroundStore = mockk<DashboardBackgroundStore>(relaxed = true) {
                every { state } returns MutableStateFlow(DashboardBgState())
            }
            val vehicleKindMonitor = mockk<VehicleKindMonitor>(relaxed = true) {
                every { kind } returns MutableStateFlow(VehicleKind.EV)
            }
            val adbVerdictMonitor = mockk<AdbVerdictMonitor>(relaxed = true) {
                every { verdict } returns MutableStateFlow(AdbVerdict.OK)
            }
            val vm = StatusMonitorViewModel(
                appContext = context,
                huMonitorRepository = mockk(relaxed = true),
                lanAddressSource = CarLanAddressSource { "127.0.0.1" },
                localePreferences = LocalePreferences(context),
                backgroundStore = backgroundStore,
                ruleDao = mockk<RuleDao>(relaxed = true),
                vehicleKindMonitor = vehicleKindMonitor,
                adbVerdictMonitor = adbVerdictMonitor,
                helperClient = mockk(relaxed = true),
                helperBootstrap = mockk(relaxed = true),
            )
            val summary = vm.buildSupportSummary(appVersion = "5.0.0", autostartRecorded = true)
            assertFalse("Summary must not collapse a11y and notifications into a11y_notif", summary.contains("a11y_notif"))
            assertTrue("Expected broken a11y=off in summary:\n$summary", summary.contains("a11y=off"))
            assertTrue("Expected working notifications=on in summary:\n$summary", summary.contains("notifications=on"))
        } finally {
            SteeringWheelKeyService.isConnected = prevA11y
            MediaSessionListenerService.isConnected = prevNotif
        }
    }

    // ── OP-04: Top processes delay flag and timeouts ─────────────────────────

    @Test
    fun `OP-04 HelperDaemon top uses -d delay with timeout at least 2000ms and HelperClient timeout at least 3000ms`() {
        val daemonSrc = readAppSource("helper/DiagnosticsDaemon.kt")
        val topSection = daemonSrc.substringAfter("HU_TOP_PROCS_TIMEOUT_MS").substringBefore("private fun handleReadHuMetricsTransact") +
            daemonSrc.substringAfter("private fun handleReadTopProcsTransact(")
        assertTrue(
            "top command must pass -d 0.5 or -d 1 so CPU delta is non-zero",
            Regex("""-d\s+(?:0\.5|1(?:\.0)?)\b""").containsMatchIn(topSection),
        )
        val daemonTimeout = extractNamedLong(daemonSrc, "HU_TOP_PROCS_TIMEOUT_MS")
            ?: extractCallTimeoutMs(daemonSrc.substringAfter("private fun handleReadTopProcsTransact("))
            ?: 0L
        assertTrue("Daemon top timeout must be >= 2000ms, got $daemonTimeout", daemonTimeout >= 2_000L)

        val clientSrc = readAppSource("data/vehicle/HelperClient.kt")
        val clientTimeout = extractNamedLong(clientSrc, "HU_TOP_PROCS_TIMEOUT_MS") ?: 0L
        assertTrue("Client HU_TOP_PROCS_TIMEOUT_MS must be >= 3000ms, got $clientTimeout", clientTimeout >= 3_000L)
    }

    // ── OP-05: A11y diag extras timeouts ─────────────────────────────────────

    @Test
    fun `OP-05 HelperClient a11y diag timeout at least 12000ms and HelperDaemon dumpsys calls have timeout at most 3000ms`() {
        val clientSrc = readAppSource("data/vehicle/HelperClient.kt")
        val clientA11yTimeout = extractNamedLong(clientSrc, "DUMP_DIAG_EXTRAS_A11Y_TIMEOUT_MS") ?: 0L
        assertTrue(
            "DUMP_DIAG_EXTRAS_A11Y_TIMEOUT_MS must be >= 12000ms, got $clientA11yTimeout",
            clientA11yTimeout >= 12_000L,
        )

        val daemonSrc = readAppSource("helper/DiagnosticsDaemon.kt")
        val diagFn = daemonSrc.substringAfter("private fun handleDumpDiagExtrasTransact(")
            .substringBefore("private const val HU_PROC_STAT_MAX_BYTES")
        val a11yCall = diagFn.substringAfter("\"dumpsys accessibility\"").substringBefore(")")
        val servicesCall = diagFn.substringAfter("\"dumpsys activity services").substringBefore(")")
        val a11yTimeout = resolveTimeoutInCall(a11yCall, daemonSrc)
        val servicesTimeout = resolveTimeoutInCall(servicesCall, daemonSrc)
        assertTrue(
            "dumpsys accessibility must pass explicit timeoutMs <= 3000ms, got $a11yTimeout",
            a11yTimeout != null && a11yTimeout <= 3_000L,
        )
        assertTrue(
            "dumpsys activity services must pass explicit timeoutMs <= 3000ms, got $servicesTimeout",
            servicesTimeout != null && servicesTimeout <= 3_000L,
        )
    }

    // ── OP-06: SetupPresetCodec partial v4.7.x preset with hide_on_youtube ───

    @Test
    fun `OP-06 partial preset with only hide_on_youtube true does not synthesize WIDGET_VISIBILITY_MODE`() {
        val json = JSONObject().apply {
            put("format", SetupPresetCodec.FORMAT)
            put("version", 1)
            put("app_version", "4.7.1")
            put("name", "PartialYoutube")
            put("settings", JSONObject().put("widget", JSONObject().put("hide_on_youtube", true)))
        }.toString()
        val parsed = SetupPresetCodec.parse(json) as SetupPresetParseResult.Ok

        assertEquals(SetupValue.Bool(true), parsed.preset.values[SetupField.WIDGET_HIDE_ON_YOUTUBE])
        assertFalse(
            "Partial preset with only hide_on_youtube must not synthesize WIDGET_VISIBILITY_MODE",
            SetupField.WIDGET_VISIBILITY_MODE in parsed.preset.values,
        )
    }

    // ── OP-07: DriverPreferenceResolver false positives on "раз" and "min" ──

    @Test
    fun `OP-07 DriverPreferenceResolver ignores раз and 5 min while preserving explicit minimum`() {
        val memory = DriverMemory(prefs = null).apply {
            remember("подогрев 3", slot = DriverMemory.Slot.SEAT_PREF)
        }
        assertEquals(
            "Word 'раз' in 'ещё раз' must not block seat_pref",
            "主驾座椅加热3档",
            DriverPreferenceResolver.applyToOfflineCommand(
                "主驾座椅加热1档",
                memory,
                transcript = "включи ещё раз подогрев сиденья",
            ),
        )
        assertEquals(
            "Duration '5 min' must not block seat_pref",
            "主驾座椅加热3档",
            DriverPreferenceResolver.applyToOfflineCommand(
                "主驾座椅加热1档",
                memory,
                transcript = "turn on seat heat for 5 min",
            ),
        )
        assertEquals(
            "主驾座椅加热1档",
            DriverPreferenceResolver.applyToOfflineCommand(
                "主驾座椅加热1档",
                memory,
                transcript = "включи подогрев сиденья на минимум",
            ),
        )
        assertEquals(
            "主驾座椅加热1档",
            DriverPreferenceResolver.applyToOfflineCommand(
                "主驾座椅加热1档",
                memory,
                transcript = "Enciende la calefacción del asiento al mínimo",
            ),
        )
    }

    // ── OP-08: LogDownloadServer truncated stream does not complete slot ─────

    @Test
    fun `OP-08 streamFileBounded returns actual Long bytes written and LogDownloadServer checks written == fileLength`() {
        val file = tmp.newFile("truncated.log").apply { writeBytes(ByteArray(40) { 0x41 }) }
        val method = LogDownloadServer.Companion::class.java.declaredMethods.firstOrNull {
            it.name == "streamFileBounded" &&
                it.parameterTypes.contentEquals(
                    arrayOf(File::class.java, Long::class.javaPrimitiveType, OutputStream::class.java),
                )
        } ?: error("Expected streamFileBounded(File, Long, OutputStream) on LogDownloadServer.Companion")
        method.isAccessible = true
        val out = ByteArrayOutputStream()
        val returned = method.invoke(LogDownloadServer.Companion, file, 100L, out)
        val written = returned as? Long
        assertTrue("streamFileBounded must return Long actual bytes written, got $returned", written != null)
        assertEquals(40L, written)
        assertTrue(written!! < 100L)

        val src = readAppSource("keypage/LogDownloadServer.kt")
        assertTrue(
            "LogDownloadServer must only count download completed when written bytes equal fileLength",
            Regex("""==\s*fileLength|fileLength\s*==""").containsMatchIn(src),
        )
    }

    // ── OP-09: ChangelogBadgePolicy SemVer pre-release numeric comparison ────

    @Test
    fun `OP-09 ChangelogBadgePolicy compares pre-release numeric suffixes numerically`() {
        assertTrue(
            "5.0.0-test10 must sort higher than 5.0.0-test9",
            ChangelogBadgePolicy.compareVersions("5.0.0-test10", "5.0.0-test9") > 0,
        )
        assertTrue(
            "shouldShowUpdateBadge must be true when upgrading from 5.0.0-test9 to 5.0.0-test10",
            ChangelogBadgePolicy.shouldShowUpdateBadge(
                lastSeenVersion = "5.0.0-test9",
                currentVersion = "5.0.0-test10",
                setupCompleted = true,
            ),
        )
    }

    // ── OP-11: HeadUnitMonitorRepository caches Debug.getMemoryInfo PSS ──────

    @Test
    fun `OP-11 HeadUnitMonitorRepository caches Debug getMemoryInfo PSS for at least 10_000ms`() = runBlocking {
        mockkStatic(Debug::class)
        try {
            every { Debug.getMemoryInfo(any()) } just Runs
            val repo = HeadUnitMonitorRepository(context, mockk(relaxed = true))
            repo.pollSnapshot(includeTopProcesses = false)
            repo.pollSnapshot(includeTopProcesses = false)
            verify(exactly = 1) { Debug.getMemoryInfo(any()) }
        } finally {
            unmockkStatic(Debug::class)
        }

        val src = readAppSource("data/headunit/HeadUnitMonitorRepository.kt")
        val pssTtlMs = Regex("""(?i)PSS[^\n=]*=\s*(\d[\d_]*)L?""")
            .findAll(src)
            .mapNotNull { it.groupValues[1].replace("_", "").toLongOrNull() }
            .maxOrNull() ?: 0L
        assertTrue("Expected PSS cache TTL >= 10000ms in HeadUnitMonitorRepository, got $pssTtlMs", pssTtlMs >= 10_000L)
    }

    // ── OP-12: OpenRouterClient.chatRaw builds request inside Dispatchers.IO ─

    @Test
    fun `OP-12 OpenRouterClient chatRaw runs buildRequest inside withContext Dispatchers IO`() {
        val src = readAppSource("data/remote/OpenRouterClient.kt")
        val chatRawBody = src.substringAfter("suspend fun chatRaw(").substringBefore("private val streamClient")
        val ioIdx = chatRawBody.indexOf("withContext(Dispatchers.IO)")
        val buildReqIdx = chatRawBody.indexOf("buildRequest(")
        assertTrue("chatRaw must wrap execution in withContext(Dispatchers.IO)", ioIdx >= 0)
        assertTrue("buildRequest must be called inside withContext(Dispatchers.IO)", buildReqIdx > ioIdx)
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun postFormWithOrigin(port: Int, token: String, origin: String): Int {
        val form = FormBody.Builder().add("key", "sk-test-origin").build()
        val req = Request.Builder()
            .url("http://127.0.0.1:$port/k/$token")
            .header("Origin", origin)
            .post(form)
            .build()
        httpClient.newCall(req).execute().use { return it.code }
    }

    private fun extractNamedLong(source: String, constName: String): Long? {
        val match = Regex("""\b$constName\s*=\s*(\d[\d_]*)L?\b""").find(source) ?: return null
        return match.groupValues[1].replace("_", "").toLongOrNull()
    }

    private fun extractCallTimeoutMs(callArgs: String): Long? {
        val match = Regex("""timeoutMs\s*=\s*(\d[\d_]*)L?\b""").find(callArgs) ?: return null
        return match.groupValues[1].replace("_", "").toLongOrNull()
    }

    private fun resolveTimeoutInCall(callArgs: String, fullSource: String): Long? {
        extractCallTimeoutMs(callArgs)?.let { return it }
        val named = Regex("""timeoutMs\s*=\s*([A-Za-z_][A-Za-z0-9_]*)""").find(callArgs) ?: return null
        return extractNamedLong(fullSource, named.groupValues[1])
    }

    private fun readAppSource(relativePath: String): String {
        val root = listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app source root from ${System.getProperty("user.dir")}")
        return File(root, relativePath).readText()
    }
}
