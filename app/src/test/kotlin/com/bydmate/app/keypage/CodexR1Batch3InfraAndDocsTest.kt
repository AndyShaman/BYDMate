package com.bydmate.app.keypage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.LlmConnectionCheck
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.docs.ChangelogBadgePolicy
import com.bydmate.app.data.headunit.HeadUnitMonitorRepository
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.setup.SetupField
import com.bydmate.app.data.setup.SetupPresetCodec
import com.bydmate.app.data.setup.SetupPresetParseResult
import com.bydmate.app.data.setup.SetupValue
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.ui.settings.StatusMonitorViewModel
import com.bydmate.app.ui.widget.WidgetController
import com.bydmate.app.ui.widget.WidgetVisibilityMode
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Codex Round 1 Batch 3 RED tests:
 * R1-14 (SetupPreset v4.7.x visibility migration),
 * R1-15 (WidgetController camera/car_settings over previewMode & WidgetSection dispose),
 * R1-17 & R1-22 (LogDownloadServer & KeyPageServer bindHost & bind failure recovery),
 * R1-18 (LogDownloadServer concurrent 410 without killing 1st stream & aborted read preserves slot),
 * R1-19 (StatusMonitorViewModel stopLogDownload cannot be resurrected by in-flight startLogDownload),
 * R1-20 (KeyPageServer concurrent POST 409 & cross-site Origin 403),
 * R1-21 (KeyIntake TELEGRAM_BOT clears stale chat binding on token change),
 * R1-23 & R1-37 (StatusMonitorViewModel repairTick & LogDownloadQrDialog BydModalHeader),
 * R1-24 (ChangelogBadgePolicy isUpgrade & ChangelogScreen mark-seen after Ready),
 * R1-04 & R1-26 (prepare-release.sh atomic dual-changelog & build.gradle.kts versionName guard),
 * R1-27 (README.md & README.en.md zero stale v4 settings paths).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@Suppress("LargeClass", "TooManyFunctions")
class CodexR1Batch3InfraAndDocsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val testDispatcher = UnconfinedTestDispatcher()
    private val httpClient = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .build()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ── R1-14: SetupPreset v4.7.x visibility migration ──────────────────────

    @Test
    fun `R1-14 legacy preset with home_only true and no visibility_mode synthesizes whitelist`() {
        val json = widgetPresetJson(JSONObject().put("home_only", true))
        val parsed = SetupPresetCodec.parse(json) as SetupPresetParseResult.Ok

        assertEquals(SetupValue.Str("whitelist"), parsed.preset.values[SetupField.WIDGET_VISIBILITY_MODE])
        assertEquals(SetupValue.Bool(true), parsed.preset.values[SetupField.WIDGET_WHITELIST_HOME])
    }

    @Test
    fun `R1-14 legacy preset with hide_in_apps and home_only false synthesizes blacklist`() {
        val json = widgetPresetJson(
            JSONObject()
                .put("home_only", false)
                .put("hide_in_apps", JSONArray().put("com.google.android.youtube")),
        )
        val parsed = SetupPresetCodec.parse(json) as SetupPresetParseResult.Ok

        assertEquals(SetupValue.Str("blacklist"), parsed.preset.values[SetupField.WIDGET_VISIBILITY_MODE])
    }

    @Test
    fun `R1-14 preset with explicit visibility_mode all alongside legacy keys preserves explicit mode`() {
        val json = widgetPresetJson(
            JSONObject()
                .put("visibility_mode", "all")
                .put("home_only", true)
                .put("hide_in_apps", JSONArray().put("com.google.android.youtube")),
        )
        val parsed = SetupPresetCodec.parse(json) as SetupPresetParseResult.Ok

        assertEquals(SetupValue.Str("all"), parsed.preset.values[SetupField.WIDGET_VISIBILITY_MODE])
    }

    // ── R1-15: WidgetController camera/car_settings over preview & dispose ──

    @Test
    fun `R1-15 WidgetController hideReason keeps camera and car_settings above previewMode`() {
        assertEquals(
            "camera",
            WidgetController.hideReason(
                cameraActive = true,
                youtubeForeground = false,
                hideOnYoutube = false,
                foregroundPkg = null,
                hideInApps = emptySet(),
                visibilityMode = WidgetVisibilityMode.ALL,
                previewMode = true,
            ),
        )
        assertEquals(
            "car_settings",
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = false,
                hideOnYoutube = false,
                foregroundPkg = "com.byd.carsettings",
                hideInApps = emptySet(),
                visibilityMode = WidgetVisibilityMode.ALL,
                previewMode = true,
            ),
        )
        assertNull(
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = true,
                hideOnYoutube = true,
                foregroundPkg = "com.google.android.youtube",
                hideInApps = setOf("com.google.android.youtube"),
                visibilityMode = WidgetVisibilityMode.BLACKLIST,
                previewMode = true,
            ),
        )
    }

    @Test
    fun `R1-15 WidgetSection clears previewMode via DisposableEffect on dispose`() {
        val src = readAppSource("ui/settings/SettingsWidgetDisplay.kt")
        val sectionBody = sliceBetween(src, "fun WidgetSection()", "private fun ")
        assertTrue(
            "WidgetSection must clear previewMode on dispose",
            Regex("""DisposableEffect[\s\S]*onDispose[\s\S]*WidgetController\.setPreviewMode\(\s*context\s*,\s*false\s*\)""")
                .containsMatchIn(sectionBody),
        )
    }

    // ── R1-17 & R1-22: bindHost & bind failure recovery ──────────────────────

    @Test
    fun `R1-17 LogDownloadServer and KeyPageServer honor bindHost and reset running on bind failure`() {
        val logFile = tmp.newFile("bind_ok.log").apply { writeText("ok\n") }
        val logServer = LogDownloadServer(file = logFile, onEnded = {}, bindHost = "127.0.0.1")
        val keyServer = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
            bindHost = "127.0.0.1",
        )
        try {
            val logPort = logServer.start()
            val keyPort = keyServer.start()
            assertEquals(200, httpGetCode("http://127.0.0.1:$logPort/log/${logServer.token}"))
            assertEquals(200, httpGetCode("http://127.0.0.1:$keyPort/k/${keyServer.token}"))
        } finally {
            logServer.stop()
            keyServer.stop()
        }

        val failLog = LogDownloadServer(file = logFile, onEnded = {}, bindHost = "192.0.2.1")
        assertThrows(IOException::class.java) { failLog.start() }
        assertFalse("isRunning must reset to false after bind failure", failLog.isRunning)

        val failKey = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
            bindHost = "192.0.2.1",
        )
        assertThrows(IOException::class.java) { failKey.start() }
        assertFalse("isRunning must reset to false after bind failure", failKey.isRunning)

        val logSrc = readAppSource("keypage/LogDownloadServer.kt")
        val keySrc = readAppSource("keypage/KeyPageServer.kt")
        assertFalse("LogDownloadServer must bind using bindHost", logSrc.contains("InetAddress.getByName(\"0.0.0.0\")"))
        assertFalse("KeyPageServer must bind using bindHost", keySrc.contains("InetAddress.getByName(\"0.0.0.0\")"))
    }

    @Test
    fun `R1-22 StatusMonitorViewModel reports startFailed without fileMissing on bind error`() {
        val logFile = tmp.newFile("vm_bind_fail.log").apply { writeText("log line\n") }
        val vm = createStatusMonitorVm(lanAddressSource = CarLanAddressSource { "192.0.2.1" })
        try {
            vm.startLogDownload(logFile.absolutePath)
            pollUntil { vm.logDownload.value.startFailed || vm.logDownload.value.fileMissing }
            val state = vm.logDownload.value
            assertTrue("Expected startFailed=true, got $state", state.startFailed)
            assertFalse("Expected fileMissing=false, got $state", state.fileMissing)
        } finally {
            vm.stopLogDownload()
        }
    }

    // ── R1-18: LogDownloadServer concurrent 410 & aborted read slot ──────────

    @Test
    fun `R1-18 concurrent second GET returns 410 without aborting in-flight first transfer`() {
        val payload = ByteArray(4 * 1024 * 1024) { ('A'.code + (it % 26)).toByte() }
        val logFile = tmp.newFile("concurrent.log").apply { writeBytes(payload) }
        val ended = CopyOnWriteArrayList<LogDownloadEndReason>()
        val server = LogDownloadServer(file = logFile, onEnded = { ended += it }, bindHost = "127.0.0.1")
        val firstSocket = Socket()
        try {
            val port = server.start()
            firstSocket.receiveBufferSize = 4096
            firstSocket.soTimeout = 4_000
            firstSocket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            sendRawGet(firstSocket, port, "/log/${server.token}")
            val header1 = readHttpHeaderBlock(firstSocket.getInputStream())
            assertTrue("Expected 200 OK on first socket, got: $header1", header1.startsWith("HTTP/1.1 200"))

            assertTrue("Server must remain running while 1st transfer is in flight", server.isRunning)
            assertTrue("DOWNLOADED must not fire before 1st body completes", ended.isEmpty())

            val secondCode = httpGetCode("http://127.0.0.1:$port/log/${server.token}")
            assertEquals(410, secondCode)
            assertTrue("410 on 2nd socket must not stop server while 1st is active", server.isRunning)
            assertTrue("DOWNLOADED must still wait for 1st body completion", ended.isEmpty())

            val received = firstSocket.getInputStream().readBytes()
            assertArrayEquals(payload, received)
            pollUntil { !server.isRunning && ended.isNotEmpty() }
            assertEquals(listOf(LogDownloadEndReason.DOWNLOADED), ended)
        } finally {
            runCatching { firstSocket.close() }
            server.stop()
        }
    }

    @Test
    fun `R1-18 aborted first transfer does not burn download slot`() {
        val payload = ByteArray(4 * 1024 * 1024) { ('Z'.code - (it % 26)).toByte() }
        val logFile = tmp.newFile("abort.log").apply { writeBytes(payload) }
        val ended = CopyOnWriteArrayList<LogDownloadEndReason>()
        val server = LogDownloadServer(file = logFile, onEnded = { ended += it }, bindHost = "127.0.0.1")
        try {
            val port = server.start()
            Socket().use { aborted ->
                aborted.receiveBufferSize = 4096
                aborted.soTimeout = 2_000
                aborted.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                sendRawGet(aborted, port, "/log/${server.token}")
                val input = aborted.getInputStream()
                val header = readHttpHeaderBlock(input)
                assertTrue("Expected 200 OK before abort, got: $header", header.startsWith("HTTP/1.1 200"))
                repeat(16) { input.read() }
                aborted.setSoLinger(true, 0)
            }

            Thread.sleep(150L)
            assertTrue("Aborted partial transfer must keep server running", server.isRunning)
            assertTrue("Aborted partial transfer must not emit DOWNLOADED", ended.isEmpty())

            val conn = URI.create("http://127.0.0.1:$port/log/${server.token}").toURL().openConnection() as HttpURLConnection
            conn.connectTimeout = 2_000
            conn.readTimeout = 4_000
            try {
                assertEquals(200, conn.responseCode)
                assertArrayEquals(payload, conn.inputStream.readBytes())
            } finally {
                conn.disconnect()
            }
            pollUntil { !server.isRunning && ended.isNotEmpty() }
            assertEquals(listOf(LogDownloadEndReason.DOWNLOADED), ended)
        } finally {
            server.stop()
        }
    }

    // ── R1-19: stopLogDownload vs in-flight startLogDownload ──────────────────

    @Test
    fun `R1-19 stopLogDownload cannot be resurrected by in-flight startLogDownload`() {
        val logFile = tmp.newFile("race.log").apply { writeText("race\n") }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val vm = createStatusMonitorVm(
            lanAddressSource = CarLanAddressSource {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                "127.0.0.1"
            },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit { vm.startLogDownload(logFile.absolutePath) }
            assertTrue("lanAddressSource was not entered", entered.await(2, TimeUnit.SECONDS))
            vm.stopLogDownload()
            release.countDown()
            future.get(3, TimeUnit.SECONDS)
            Thread.sleep(250L)

            assertFalse("visible must stay false after stopLogDownload", vm.logDownload.value.visible)
            assertNull("url must stay null after stopLogDownload", vm.logDownload.value.url)
        } finally {
            release.countDown()
            executor.shutdownNow()
            vm.stopLogDownload()
        }
    }

    // ── R1-20: KeyPageServer concurrent POST 409 & cross-site Origin 403 ─────

    @Test
    fun `R1-20 concurrent POST returns 409 without double onSubmit and unlocks after rejection`() = runBlocking<Unit> {
        val submitCount = AtomicInteger(0)
        val enteredFirst = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<KeyDecision>()
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            bindHost = "127.0.0.1",
            onSubmit = {
                val n = submitCount.incrementAndGet()
                if (n == 1) {
                    enteredFirst.complete(Unit)
                    releaseFirst.await()
                } else {
                    KeyDecision.Accepted("ok")
                }
            },
            onEnded = {},
        )
        val executor = Executors.newFixedThreadPool(2)
        try {
            val port = server.start()
            val post1 = executor.submit<Int> { postFormStatus(port, "/k/${server.token}", "key" to "sk-first") }
            enteredFirst.await()

            val post2Code = executor.submit<Int> {
                postFormStatus(port, "/k/${server.token}", "key" to "sk-second")
            }.get(3, TimeUnit.SECONDS)
            assertEquals("Concurrent 2nd POST must return 409 Conflict", 409, post2Code)
            assertEquals("onSubmit must be invoked only once during concurrent POST", 1, submitCount.get())

            releaseFirst.complete(KeyDecision.Rejected("bad key"))
            assertEquals(200, post1.get(3, TimeUnit.SECONDS))

            val post3Code = postFormStatus(port, "/k/${server.token}", "key" to "sk-third")
            assertEquals(200, post3Code)
            assertEquals(2, submitCount.get())
        } finally {
            releaseFirst.complete(KeyDecision.Rejected("cleanup"))
            executor.shutdownNow()
            server.stop()
        }
    }

    @Test
    fun `R1-20 POST rejects mismatched Origin with 403 and allows matching or absent Origin`() {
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
            val evilCode = postFormStatus(
                port,
                "/k/${server.token}",
                "key" to "sk-evil",
                origin = "http://evil.example",
            )
            assertEquals(403, evilCode)
            assertEquals("Cross-site Origin must not reach onSubmit", 0, submitCount.get())
            assertTrue(server.isRunning)

            val sameOriginCode = postFormStatus(
                port,
                "/k/${server.token}",
                "key" to "sk-same",
                origin = "http://127.0.0.1:$port",
            )
            assertEquals(200, sameOriginCode)
            assertEquals(1, submitCount.get())

            val noOriginCode = postFormStatus(port, "/k/${server.token}", "key" to "sk-none", origin = null)
            assertEquals(200, noOriginCode)
            assertEquals(2, submitCount.get())
        } finally {
            server.stop()
        }
    }

    // ── R1-21: KeyIntake TELEGRAM_BOT clears stale chat binding ──────────────

    @Test
    fun `R1-21 KeyIntake TELEGRAM_BOT clears stale chat binding on token change and keeps on same`() = runBlocking<Unit> {
        val dao = FakeSettingsDao()
        val settings = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
        val check = LlmConnectionCheck(LlmConnectionResolver(settings), mockk<OpenRouterClient>(), settings) { 1000L }
        val intake = KeyIntake(settings, check)

        dao.map[SettingsRepository.KEY_TG_BACKUP_TOKEN] = "111:OLD"
        dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_ID] = "999"
        dao.map[SettingsRepository.KEY_TG_BACKUP_BOT_NAME] = "old_bot"
        dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_NAME] = "Old Chat"

        val changed = intake.submit(KeySlot.TELEGRAM_BOT, KeySubmission(key = "222:NEW_TOKEN_VALID_1234567890"))
        assertEquals(KeyOutcome.Saved, changed)
        assertEquals("222:NEW_TOKEN_VALID_1234567890", dao.map[SettingsRepository.KEY_TG_BACKUP_TOKEN])
        assertTrue(dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_ID].isNullOrBlank())
        assertTrue(dao.map[SettingsRepository.KEY_TG_BACKUP_BOT_NAME].isNullOrBlank())
        assertTrue(dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_NAME].isNullOrBlank())

        dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_ID] = "888"
        dao.map[SettingsRepository.KEY_TG_BACKUP_BOT_NAME] = "new_bot"
        dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_NAME] = "New Chat"

        val same = intake.submit(KeySlot.TELEGRAM_BOT, KeySubmission(key = "222:NEW_TOKEN_VALID_1234567890"))
        assertEquals(KeyOutcome.Saved, same)
        assertEquals("888", dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_ID])
        assertEquals("new_bot", dao.map[SettingsRepository.KEY_TG_BACKUP_BOT_NAME])
        assertEquals("New Chat", dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_NAME])
    }

    // ── R1-23 & R1-37: repairTick & LogDownloadQrDialog BydModalHeader ───────

    @Test
    fun `R1-23 StatusMonitorViewModel emits repairTick only after repair completes`() = runBlocking<Unit> {
        val bootstrapGate = CompletableDeferred<Boolean>()
        val grantGate = CompletableDeferred<Boolean>()
        val bootstrap = mockk<HelperBootstrap>(relaxed = true)
        val helperClient = mockk<HelperClient>(relaxed = true)
        coEvery { bootstrap.ensureRunning() } coAnswers { bootstrapGate.await() }
        coEvery { helperClient.enableNotificationListenerAccess() } coAnswers { grantGate.await() }

        val vm = createStatusMonitorVm(helperClient = helperClient, helperBootstrap = bootstrap)
        assertEquals(0, vm.repairTick.value)

        vm.repairA11yAndNotifications()
        delay(80L)
        assertEquals("repairTick must not increment before bootstrap completes", 0, vm.repairTick.value)

        bootstrapGate.complete(true)
        delay(80L)
        assertEquals("repairTick must not increment before grant completes", 0, vm.repairTick.value)

        grantGate.complete(true)
        pollUntil { vm.repairTick.value == 1 }
        assertEquals(1, vm.repairTick.value)
    }

    @Test
    fun `R1-37 SettingsStatusMonitor uses BydModalHeader in LogDownloadQrDialog and observes repairTick`() {
        val src = readAppSource("ui/settings/SettingsStatusMonitor.kt")
        val sectionBody = sliceBetween(src, "fun StatusMonitorSection(", "private fun ServiceTrafficLightCard")
        assertTrue("StatusMonitorSection must observe statusVm.repairTick", sectionBody.contains("repairTick"))

        val dialogBody = src.substringAfter("private fun LogDownloadQrDialog(")
        assertTrue("LogDownloadQrDialog must use BydModalHeader", dialogBody.contains("BydModalHeader("))
    }

    // ── R1-24: ChangelogBadgePolicy & ChangelogScreen mark-seen-after-load ───

    @Test
    fun `R1-24 ChangelogBadgePolicy skips seeding when isUpgrade is true and seeds on clean install`() {
        val localePrefs = LocalePreferences(context)

        val duringSetup = ChangelogBadgePolicy.evaluateAndSeedIfCleanInstall(
            localePrefs = localePrefs,
            currentVersion = "5.0.0",
            setupCompleted = false,
            isUpgrade = true,
        )
        assertFalse(duringSetup)
        assertNull("Upgrade with setupCompleted=false must not seed lastSeen", localePrefs.getLastSeenChangelogVersion())

        assertTrue(
            "After setup completes, upgrade badge must still show",
            ChangelogBadgePolicy.evaluateAndSeedIfCleanInstall(
                localePrefs = localePrefs,
                currentVersion = "5.0.0",
                setupCompleted = true,
                isUpgrade = true,
            ),
        )

        context.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        val cleanInstall = ChangelogBadgePolicy.evaluateAndSeedIfCleanInstall(
            localePrefs = localePrefs,
            currentVersion = "5.0.0",
            setupCompleted = false,
            isUpgrade = false,
        )
        assertFalse(cleanInstall)
        assertEquals("5.0.0", localePrefs.getLastSeenChangelogVersion())
    }

    @Test
    fun `R1-24 ChangelogScreen marks changelog seen only when Ready with non-empty releases`() {
        val src = readAppSource("ui/docs/ChangelogScreen.kt")
        val screenBody = sliceBetween(src, "fun ChangelogScreen(", "private fun ChangelogBody(")
        val unitEffect = sliceBetween(screenBody, "LaunchedEffect(Unit)", "Column(")

        assertFalse(
            "onMarkSeen() must not run unconditionally in LaunchedEffect(Unit)",
            unitEffect.contains("onMarkSeen("),
        )
        assertTrue(
            "onMarkSeen() must be guarded by DocsUiState.Ready and non-empty releases",
            Regex("""DocsUiState\.Ready[\s\S]*releases\.isNotEmpty\(\)[\s\S]*onMarkSeen\(\)""")
                .containsMatchIn(screenBody),
        )
    }

    // ── R1-04 & R1-26: prepare-release.sh guards ─────────────────────────────

    @Test
    fun `R1-04 R1-26 prepare-release requires CHANGELOG en, checks versionName, and validates both before writing`() {
        val script = readRepoRootFile("scripts/prepare-release.sh")
        assertFalse(
            "CHANGELOG.en.md must be required, not optionally skipped with `if [ -f \"\$CL_EN\" ]`",
            Regex("""if\s+\[\s+-f\s+"${'$'}CL_EN"\s+\]""").containsMatchIn(script),
        )
        assertTrue(
            "prepare-release.sh must verify app/build.gradle.kts versionName matches VER",
            script.contains("build.gradle.kts") && script.contains("versionName"),
        )
        val firstPromoteIdx = script.indexOf("promote_changelog \"\$CL\"")
        assertTrue("Expected promote_changelog call", firstPromoteIdx > 0)
        val prePromote = script.substring(0, firstPromoteIdx)
        assertTrue(
            "Both changelogs' previous version headings must be validated before writing either file",
            Regex("""check_prev|find_prev|previous version""").containsMatchIn(prePromote),
        )
    }

    // ── R1-27: README & README.en zero stale v4 settings paths ───────────────

    @Test
    fun `R1-27 README and README en contain zero stale v4 settings paths`() {
        val readmeRu = readRepoRootFile("README.md")
        val staleRu = listOf(
            "Настройки → Дисплей",
            "Настройки → Сервис и данные",
            "Настройки → Виджет",
            "Настройки → Приложение",
            "Настройки → Интеграции",
            "Настройки → Разделение экрана",
            "Настройки → Авто и батарея",
        )
        for (path in staleRu) {
            assertFalse("README.md still contains stale v4 path: $path", readmeRu.contains(path))
        }

        val readmeEn = readRepoRootFile("README.en.md")
        val staleEn = listOf(
            "Settings → Display",
            "Settings → Service & Data",
            "Settings → Widget",
            "Settings → Application",
            "Settings → Integrations",
            "Settings → Split screen",
            "Settings → Car and battery",
        )
        for (path in staleEn) {
            assertFalse("README.en.md still contains stale v4 path: $path", readmeEn.contains(path))
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun widgetPresetJson(widgetObj: JSONObject): String = JSONObject().apply {
        put("format", SetupPresetCodec.FORMAT)
        put("version", 1)
        put("app_version", "4.7.1")
        put("name", "Legacy")
        put("settings", JSONObject().put("widget", widgetObj))
    }.toString()

    private fun createStatusMonitorVm(
        lanAddressSource: CarLanAddressSource = CarLanAddressSource { "127.0.0.1" },
        helperClient: HelperClient = mockk(relaxed = true),
        helperBootstrap: HelperBootstrap = mockk(relaxed = true),
    ): StatusMonitorViewModel = StatusMonitorViewModel(
        appContext = context,
        huMonitorRepository = mockk<HeadUnitMonitorRepository>(relaxed = true),
        lanAddressSource = lanAddressSource,
        localePreferences = LocalePreferences(context),
        backgroundStore = mockk<DashboardBackgroundStore>(relaxed = true),
        ruleDao = mockk<RuleDao>(relaxed = true),
        vehicleKindMonitor = mockk<VehicleKindMonitor>(relaxed = true),
        adbVerdictMonitor = mockk<AdbVerdictMonitor>(relaxed = true),
        helperClient = helperClient,
        helperBootstrap = helperBootstrap,
    )

    private fun httpGetCode(url: String): Int {
        val req = Request.Builder().url(url).get().build()
        httpClient.newCall(req).execute().use { return it.code }
    }

    private fun postFormStatus(
        port: Int,
        path: String,
        vararg fields: Pair<String, String>,
        origin: String? = null,
    ): Int {
        val form = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        val builder = Request.Builder().url("http://127.0.0.1:$port$path").post(form)
        if (origin != null) builder.header("Origin", origin)
        httpClient.newCall(builder.build()).execute().use { return it.code }
    }

    private fun sendRawGet(socket: Socket, port: Int, path: String) {
        val req = "GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(req.toByteArray(Charsets.US_ASCII))
            flush()
        }
    }

    private fun readHttpHeaderBlock(input: InputStream): String {
        val out = ByteArrayOutputStream()
        var state = 0
        while (state != 4) {
            val b = input.read()
            if (b < 0) break
            out.write(b)
            state = when (b) {
                '\r'.code -> if (state == 2) 3 else 1
                '\n'.code -> if (state == 1) 2 else if (state == 2 || state == 3) 4 else 2
                else -> 0
            }
        }
        return out.toString(Charsets.US_ASCII.name())
    }

    private fun pollUntil(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", condition())
    }

    private fun sliceBetween(source: String, startMarker: String, endMarker: String): String {
        val afterStart = source.substringAfter(startMarker)
        return afterStart.substringBefore(endMarker)
    }

    private fun readAppSource(relativePath: String): String {
        val root = listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app source root from ${System.getProperty("user.dir")}")
        return File(root, relativePath).readText()
    }

    private fun readRepoRootFile(relativePath: String): String {
        val root = listOf(File("."), File(".."))
            .firstOrNull { File(it, "settings.gradle.kts").isFile }
            ?: error("Could not locate repo root from ${System.getProperty("user.dir")}")
        return File(root, relativePath).readText()
    }
}
