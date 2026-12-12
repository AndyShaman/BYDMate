package com.bydmate.app.agent

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.backup.TelegramError
import com.bydmate.app.data.backup.TelegramSinkException
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.CustomPhotoDownscaler
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.car.DashboardBgMode
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.setup.SetupField
import com.bydmate.app.data.setup.SetupPresetCodec
import com.bydmate.app.data.setup.SetupPresetParseResult
import com.bydmate.app.data.setup.SetupValue
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.diagnostics.DumpDiagnostics
import com.bydmate.app.keypage.CarLanAddressSource
import com.bydmate.app.keypage.KeyDecision
import com.bydmate.app.keypage.KeyFormValidator
import com.bydmate.app.keypage.KeyIntake
import com.bydmate.app.keypage.KeyOutcome
import com.bydmate.app.keypage.KeyPageServer
import com.bydmate.app.keypage.KeyPageSession
import com.bydmate.app.keypage.KeyPageSessions
import com.bydmate.app.keypage.KeySlot
import com.bydmate.app.keypage.KeySubmission
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.ui.setup.KeyEntryState
import com.bydmate.app.ui.setup.KeyEntryViewModel
import com.bydmate.app.ui.theme.DayNightHysteresis
import com.bydmate.app.ui.theme.DayNightSource
import com.bydmate.app.ui.theme.ThemeMode
import com.bydmate.app.ui.theme.ThemeModeController
import com.bydmate.app.util.AppStrings
import com.bydmate.app.voice.AgentIdentity
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.DriverPreferenceResolver
import com.bydmate.app.voice.VoiceGate
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.lang.reflect.Constructor
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Named

/**
 * Codex Round 2 follow-up RED tests covering all 16 polish/safety/UX findings.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@Suppress("LargeClass", "TooManyFunctions")
class CodexR2PolishTest {

    private class FakeBackend(
        val replies: ArrayDeque<Result<AgentReply>> = ArrayDeque(),
    ) : AgentBackend {
        val requests = mutableListOf<List<AgentMessage>>()
        override suspend fun isConfigured() = true
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> {
            requests += messages
            return replies.removeFirstOrNull()
                ?: Result.failure(IllegalStateException("no scripted reply"))
        }
    }

    private class BlockingInputStream(
        bytes: ByteArray,
        private val startedLatch: CountDownLatch,
        private val releaseLatch: CountDownLatch,
    ) : FilterInputStream(ByteArrayInputStream(bytes)) {
        private var gated = false

        override fun read(): Int {
            awaitOnce()
            return super.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            awaitOnce()
            return super.read(b, off, len)
        }

        private fun awaitOnce() {
            if (!gated) {
                gated = true
                startedLatch.countDown()
                releaseLatch.await(5, TimeUnit.SECONDS)
            }
        }
    }

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val testDispatcher = UnconfinedTestDispatcher()
    private val activeScopes = mutableListOf<CoroutineScope>()
    private val startedControllers = mutableListOf<ThemeModeController>()
    private var savedUiMode: Int = 0
    private val httpClient = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .build()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        savedUiMode = app.resources.configuration.uiMode
        clearPrefsAndFiles()
    }

    @After
    fun tearDown() {
        startedControllers.forEach(::cleanupController)
        startedControllers.clear()
        activeScopes.forEach { it.cancel() }
        activeScopes.clear()
        setAppNightMode(savedUiMode)
        clearPrefsAndFiles()
        Dispatchers.resetMain()
    }

    // ── 1. R1-04 & R1-26: prepare-release.sh ─────────────────────────────────

    @Test
    fun `R1-04 R1-26 prepare-release verifies versionCode bump, matching prev headings, and CL rollback`() {
        val script = readRepoRootFile("scripts/prepare-release.sh")
        assertTrue(
            "prepare-release.sh must check versionCode against previous tag",
            script.contains("versionCode") &&
                Regex("""git\s+show\b|git\s+describe\b|v\$\{?prev""").containsMatchIn(script),
        )
        val firstPromoteIdx = script.indexOf("promote_changelog \"\$CL\"")
        assertTrue("Expected promote_changelog call", firstPromoteIdx > 0)
        val prePromote = script.substring(0, firstPromoteIdx)
        assertTrue(
            "prepare-release.sh must verify prev of CHANGELOG.md equals prev of CHANGELOG.en.md before promoting",
            Regex("""prev.*!=|!=.*prev|PREV.*!=|!=.*PREV""").containsMatchIn(prePromote),
        )
        val promoteTail = script.substring(firstPromoteIdx)
        assertTrue(
            "prepare-release.sh must save and restore CL if replacing CL_EN fails",
            Regex("""(cp|mv|bak|backup|restore|rollback)[\s\S]*CL_EN""").containsMatchIn(promoteTail) ||
                Regex("""trap[\s\S]*(CL|restore|bak)""").containsMatchIn(promoteTail),
        )
    }

    // ── 2. R1-06: ThemeModeController forced FID poll on uiMode change ───────

    @Test
    fun `R1-06 ThemeModeController onAndroidUiModeChanged forces FID poll and falls back to Android UI mode`() =
        runBlocking {
            LocalePreferences(app).setThemeMode(ThemeMode.AUTO)
            setAppNightMode(Configuration.UI_MODE_NIGHT_NO)

            val helperClient = mockk<HelperClient>(relaxed = true)
            coEvery { helperClient.readBatch(any()) } returns listOf(0 to 2)

            val controller = ThemeModeController(app, LocalePreferences(app), helperClient)
                .also { startedControllers += it }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { activeScopes += it }
            controller.start(scope)

            assertTrue(
                "Expected initial AUTOSERVICE_FID Day (light) state, diag=${ThemeModeController.diagnosticsLine()}",
                waitUntil(2_000L) {
                    !controller.isDark.value && controller.decision.value.source == DayNightSource.AUTOSERVICE_FID
                },
            )

            // Flip FID to lost (< 1s, well under 5s FID_POLL_INTERVAL_MS) and change Android uiMode to Night.
            coEvery { helperClient.readBatch(any()) } returns null
            controller.onAndroidUiModeChanged(Configuration.UI_MODE_NIGHT_YES)

            assertTrue(
                "Forced FID poll must clear stale Day FID and fall back to ANDROID_UI_MODE dark, " +
                    "diag=${ThemeModeController.diagnosticsLine()}",
                waitUntil(DayNightHysteresis.DEFAULT_DELAY_MS + 1_500L) {
                    val diag = ThemeModeController.diagnosticsLine()
                    diag.contains("light_day_night_fid=-") &&
                        controller.isDark.value &&
                        controller.decision.value.source == DayNightSource.ANDROID_UI_MODE
                },
            )
        }

    // ── 3. R1-10: DashboardBackgroundStore clearCustomPhoto preserves PRESET ─

    @Test
    fun `R1-10 DashboardBackgroundStore clearCustomPhoto preserves manual PRESET during blocked import`() =
        runBlocking {
            val store = DashboardBackgroundStore(app)
            val initialBytes = syntheticPngBytes(64, 64)
            assertTrue(store.importCustomPhoto(initialBytes).isSuccess)
            assertEquals(DashboardBgMode.CUSTOM_PHOTO, store.state.value.mode)

            val uri = Uri.parse("content://test.bydmate.bg/slow_replace")
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            shadowOf(app.contentResolver).registerInputStream(
                uri,
                BlockingInputStream(syntheticPngBytes(80, 80), started, release),
            )

            val importJob = async(Dispatchers.IO) { store.importCustomPhoto(uri) }
            try {
                assertTrue("Blocked import did not start", started.await(3, TimeUnit.SECONDS))

                store.setManualPreset(CarPresetId.LEOPARD_5)
                assertEquals(DashboardBgMode.PRESET, store.state.value.mode)

                store.clearCustomPhoto()
                assertNull(store.state.value.customPhotoPath)
                assertEquals(
                    "clearCustomPhoto must preserve explicit PRESET while import is in flight",
                    DashboardBgMode.PRESET,
                    store.state.value.mode,
                )
            } finally {
                release.countDown()
            }

            importJob.await()
            assertNull(store.state.value.customPhotoPath)
            assertEquals(
                "Releasing blocked import must keep manual PRESET and null customPhotoPath",
                DashboardBgMode.PRESET,
                store.state.value.mode,
            )
        }

    // ── 4. R1-14: SetupPresetCodec legacy home_only clears show_in_apps ──────

    @Test
    fun `R1-14 SetupPresetCodec legacy home_only true populates empty WIDGET_SHOW_IN_APPS`() {
        val json = JSONObject().apply {
            put("format", SetupPresetCodec.FORMAT)
            put("version", 1)
            put("app_version", "4.7.1")
            put("name", "LegacyHomeOnly")
            put("settings", JSONObject().put("widget", JSONObject().put("home_only", true)))
        }.toString()

        val parsed = SetupPresetCodec.parse(json) as SetupPresetParseResult.Ok
        assertEquals(SetupValue.Str("whitelist"), parsed.preset.values[SetupField.WIDGET_VISIBILITY_MODE])
        assertEquals(SetupValue.Bool(true), parsed.preset.values[SetupField.WIDGET_WHITELIST_HOME])
        assertEquals(
            "Legacy home_only=true must clear existing v5 show_in_apps",
            SetupValue.StrList(emptyList()),
            parsed.preset.values[SetupField.WIDGET_SHOW_IN_APPS],
        )
    }

    // ── 5. R1-17 UX: KeyEntryViewModel IP change refresh & LogDownloadQrDialog ─

    @Test
    fun `R1-17 KeyEntryViewModel refreshAddress restarts running session on new IP and LogDownloadQrDialog keeps refresh`() =
        runTest(testDispatcher) {
            var currentIp = "127.0.0.1"
            val sessions = mockk<KeyPageSessions>(relaxed = true)
            val s1 = mockk<KeyPageSession>(relaxed = true) {
                every { port } returns 10001
                every { token } returns "tok-old"
                every { isRunning } returns true
            }
            val s2 = mockk<KeyPageSession>(relaxed = true) {
                every { port } returns 10002
                every { token } returns "tok-new"
                every { isRunning } returns true
            }
            every { sessions.start(any(), any(), any(), any(), bindHost = "127.0.0.1") } returns s1
            every { sessions.start(any(), any(), any(), any(), bindHost = "127.0.0.2") } returns s2

            val vm = KeyEntryViewModel(
                intake = mockk(relaxed = true),
                sessions = sessions,
                address = CarLanAddressSource { currentIp },
                appStrings = AppStrings(app),
            )
            try {
                vm.open(KeySlot.OPENROUTER)
                advanceUntilIdle()
                assertEquals("http://127.0.0.1:10001/k/tok-old", vm.state.value.qrUrl)

                currentIp = "127.0.0.2"
                vm.refreshAddress()
                advanceUntilIdle()
                assertEquals(
                    "refreshAddress must restart running session when LAN IP changes",
                    "http://127.0.0.2:10002/k/tok-new",
                    vm.state.value.qrUrl,
                )
            } finally {
                vm.close()
            }

            val monitorSrc = readAppSource("ui/settings/SettingsStatusMonitor.kt")
            val qrDialogBody = monitorSrc.substringAfter("private fun LogDownloadQrDialog(")
            val confirmBlock = sliceBetween(qrDialogBody, "confirmButton =", "dismissButton =")
            assertTrue(
                "LogDownloadQrDialog must allow Refresh even when session.url != null: $confirmBlock",
                confirmBlock.contains("session.url != null") || !confirmBlock.contains("if (session.startFailed"),
            )
        }

    // ── 6. R1-20: KeyPageServer Content-Type 415 & single slot release ───────

    @Test
    fun `R1-20 KeyPageServer returns 415 for non-form Content-Type and allows form or absent Content-Type`() {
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
            val url = "http://127.0.0.1:$port/k/${server.token}"

            for (badType in listOf("application/json", "text/plain")) {
                val req = Request.Builder()
                    .url(url)
                    .post("key=sk-1".toRequestBody(badType.toMediaType()))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    assertEquals("Content-Type $badType must return 415", 415, resp.code)
                }
            }
            assertEquals("Rejected Content-Types must not reach onSubmit", 0, submitCount.get())

            val formReq = Request.Builder()
                .url(url)
                .post("key=sk-valid".toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType()))
                .build()
            httpClient.newCall(formReq).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals(1, submitCount.get())

            val rawCode = sendRawPostWithoutContentType(port, "/k/${server.token}", "key=sk-no-ct")
            assertEquals(200, rawCode)
            assertEquals(2, submitCount.get())
        } finally {
            server.stop()
        }
    }

    @Test
    fun `R1-20 KeyPageServer releases submitState once in finally and caps onSubmit concurrency at 1`() {
        val serverSrc = readAppSource("keypage/KeyPageServer.kt")
        val fnBody = sliceBetween(serverSrc, "private fun awaitDecisionAndRespond(", "\n    companion object")
        val releasePattern = Regex("""submitState\.compareAndSet\(\s*SUBMIT_IN_FLIGHT\s*,\s*SUBMIT_IDLE\s*\)""")
        val matches = releasePattern.findAll(fnBody).toList()
        assertEquals(
            "submitState release must appear in ONLY ONE place (inside finally), found ${matches.size}",
            1,
            matches.size,
        )
        val finallyIdx = fnBody.indexOf("} finally {")
        assertTrue("Expected finally block in awaitDecisionAndRespond", finallyIdx > 0)
        assertTrue("Single release must reside inside finally block", matches.single().range.first > finallyIdx)
        assertTrue(
            "finally release must be guarded by a local slot-ownership flag",
            fnBody.substring(finallyIdx).contains("holdsSlot") ||
                Regex("""if\s*\(\s*[a-zA-Z0-9_]+\s*\)""").containsMatchIn(fnBody.substring(finallyIdx)),
        )

        verifyKeyPageServerRapidConcurrency()
    }

    private fun verifyKeyPageServerRapidConcurrency() = runBlocking<Unit> {
        val inFlight = AtomicInteger(0)
        val maxConcurrency = AtomicInteger(0)
        val callCount = AtomicInteger(0)
        val entered1 = CompletableDeferred<Unit>()
        val release1 = CompletableDeferred<Unit>()
        val entered2 = CompletableDeferred<Unit>()
        val release2 = CompletableDeferred<Unit>()

        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            bindHost = "127.0.0.1",
            onSubmit = {
                val concurrent = inFlight.incrementAndGet()
                maxConcurrency.accumulateAndGet(concurrent, ::maxOf)
                try {
                    when (callCount.incrementAndGet()) {
                        1 -> {
                            entered1.complete(Unit)
                            release1.await()
                            KeyDecision.Rejected("slow reject")
                        }
                        else -> {
                            entered2.complete(Unit)
                            release2.await()
                            KeyDecision.Accepted("ok")
                        }
                    }
                } finally {
                    inFlight.decrementAndGet()
                }
            },
            onEnded = {},
        )
        val executor = Executors.newFixedThreadPool(3)
        try {
            val port = server.start()
            val path = "/k/${server.token}"
            val f1 = executor.submit<Int> { postFormCode(port, path, "key=sk-1") }
            entered1.await()
            release1.complete(Unit)
            assertEquals(200, f1.get(3, TimeUnit.SECONDS))

            val f2 = executor.submit<Int> { postFormCode(port, path, "key=sk-2") }
            entered2.await()
            val f3Code = executor.submit<Int> { postFormCode(port, path, "key=sk-3") }.get(3, TimeUnit.SECONDS)
            assertEquals("Concurrent #3 while #2 is in flight must return 409", 409, f3Code)

            release2.complete(Unit)
            assertEquals(200, f2.get(3, TimeUnit.SECONDS))
            assertEquals("onSubmit max concurrency must never exceed 1", 1, maxConcurrency.get())
        } finally {
            release1.complete(Unit)
            release2.complete(Unit)
            executor.shutdownNow()
            server.stop()
        }
    }

    // ── 7. R1-21 & Read 2 #7: Telegram token validation, getMe probe, fallback

    @Test
    fun `R1-21 Read2-7 KeyFormValidator validates Telegram bot token format`() {
        val invalid = KeyFormValidator.validate(KeySlot.TELEGRAM_BOT, mapOf("key" to "not-a-bot-token"))
        assertTrue("Non-BotFather token must fail validation, got $invalid", invalid.isFailure)

        val valid = KeyFormValidator.validate(
            KeySlot.TELEGRAM_BOT,
            mapOf("key" to "123456789:AAH_valid_bot_token_1234567890"),
        )
        assertTrue("Valid BotFather token must pass validation, got $valid", valid.isSuccess)
    }

    @Test
    fun `R1-21 Read2-7 KeyIntake probes Telegram getMe before saving and rejects invalid token`() = runBlocking<Unit> {
        val dao = FakeSettingsDao()
        val settings = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
        val check = LlmConnectionCheck(LlmConnectionResolver(settings), mockk<OpenRouterClient>(), settings) { 1000L }
        val intake = KeyIntake(settings, check)

        val injectMethod = KeyIntake::class.java.declaredMethods.firstOrNull { m ->
            m.name == "injectTelegramBackupSink" &&
                m.parameterTypes.contentEquals(arrayOf(TelegramBackupSink::class.java))
        }
        assertNotNull("KeyIntake must expose injectTelegramBackupSink(TelegramBackupSink)", injectMethod)
        injectMethod!!.isAccessible = true

        val sink = mockk<TelegramBackupSink>()
        val badToken = "123456789:BAD_TOKEN_12345678901234567890"
        val goodToken = "123456789:AAH_valid_bot_token_1234567890"
        coEvery { sink.getMe(badToken) } returns Result.failure(TelegramSinkException(TelegramError.BAD_TOKEN, 401))
        coEvery { sink.getMe(goodToken) } returns Result.success("my_bot")
        injectMethod.invoke(intake, sink)

        dao.map[SettingsRepository.KEY_TG_BACKUP_TOKEN] = "111:KEEP_OLD_TOKEN_1234567890"
        dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_ID] = "999"
        dao.map[SettingsRepository.KEY_TG_BACKUP_BOT_NAME] = "old_bot"
        dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_NAME] = "Old Chat"

        val rejected = intake.submit(KeySlot.TELEGRAM_BOT, KeySubmission(key = badToken))
        assertTrue("HTTP 401 getMe must return KeyOutcome.Rejected, got $rejected", rejected is KeyOutcome.Rejected)
        assertEquals("111:KEEP_OLD_TOKEN_1234567890", dao.map[SettingsRepository.KEY_TG_BACKUP_TOKEN])

        val accepted = intake.submit(KeySlot.TELEGRAM_BOT, KeySubmission(key = goodToken))
        assertTrue(
            "Valid getMe must return Working or Saved, got $accepted",
            accepted is KeyOutcome.Working || accepted is KeyOutcome.Saved,
        )
        assertEquals(goodToken, dao.map[SettingsRepository.KEY_TG_BACKUP_TOKEN])
        assertTrue(dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_ID].isNullOrBlank())
        assertTrue(dao.map[SettingsRepository.KEY_TG_BACKUP_BOT_NAME].isNullOrBlank())
        assertTrue(dao.map[SettingsRepository.KEY_TG_BACKUP_CHAT_NAME].isNullOrBlank())
    }

    @Test
    fun `R1-21 Read2-7 KeyEntryPanel exposes showManualFallback and QrSlotToggleBlock passes false`() {
        val panelSrc = readAppSource("ui/setup/KeyEntryPanel.kt")
        assertTrue(
            "KeyEntryPanel must accept showManualFallback: Boolean = true",
            Regex("""showManualFallback\s*:\s*Boolean\s*=\s*true""").containsMatchIn(panelSrc),
        )
        val dataServicesSrc = readAppSource("ui/settings/SettingsDataServices.kt")
        val qrBlock = dataServicesSrc.substringAfter("private fun QrSlotToggleBlock(")
        assertTrue(
            "QrSlotToggleBlock must pass showManualFallback = false to KeyEntryPanel",
            Regex("""showManualFallback\s*=\s*false""").containsMatchIn(qrBlock),
        )
    }

    // ── 8. R1-22: KeyEntryViewModel startFailed distinct from noWifi ─────────

    @Test
    fun `R1-22 KeyEntryViewModel sets startFailed true and noWifi false on session bind IOException`() =
        runTest(testDispatcher) {
            val sessions = mockk<KeyPageSessions>(relaxed = true)
            every { sessions.start(any(), any(), any(), any(), any()) } throws IOException("bind failed")
            val vm = KeyEntryViewModel(
                intake = mockk(relaxed = true),
                sessions = sessions,
                address = CarLanAddressSource { "192.0.2.1" },
                appStrings = AppStrings(app),
            )
            try {
                vm.open(KeySlot.OPENROUTER)
                advanceUntilIdle()

                val startFailedGetter = KeyEntryState::class.java.declaredMethods
                    .firstOrNull { it.name == "getStartFailed" && it.parameterCount == 0 }
                assertNotNull("KeyEntryState must expose startFailed: Boolean", startFailedGetter)
                val state = vm.state.value
                assertTrue("startFailed must be true on bind IOException", startFailedGetter!!.invoke(state) as Boolean)
                assertFalse("noWifi must remain false when IP is present and bind fails", state.noWifi)
            } finally {
                vm.close()
            }
        }

    // ── 9. R1-23: Reactive connected StateFlow on A11y & Notification services

    @Test
    fun `R1-23 SteeringWheelKeyService and MediaSessionListenerService expose live connected StateFlow`() {
        val a11yFlow = findCompanionStateFlow(SteeringWheelKeyService.Companion, SteeringWheelKeyService::class.java)
        assertNotNull("SteeringWheelKeyService must expose connected: StateFlow<Boolean>", a11yFlow)
        val notifFlow = findCompanionStateFlow(MediaSessionListenerService.Companion, MediaSessionListenerService::class.java)
        assertNotNull("MediaSessionListenerService must expose connected: StateFlow<Boolean>", notifFlow)

        val a11ySvc = Robolectric.buildService(SteeringWheelKeyService::class.java).create().get()
        val onServiceConnected = SteeringWheelKeyService::class.java
            .getDeclaredMethod("onServiceConnected")
            .apply { isAccessible = true }
        try {
            onServiceConnected.invoke(a11ySvc)
            assertTrue("SteeringWheelKeyService.connected must update to true", a11yFlow!!.value)
            a11ySvc.onUnbind(null)
            assertFalse("SteeringWheelKeyService.connected must update to false on unbind", a11yFlow.value)
        } finally {
            runCatching { a11ySvc.onDestroy() }
        }

        val notifSvc = MediaSessionListenerService()
        try {
            notifSvc.onListenerConnected()
            assertTrue("MediaSessionListenerService.connected must update to true", notifFlow!!.value)
            notifSvc.onListenerDisconnected()
            assertFalse("MediaSessionListenerService.connected must update to false on disconnect", notifFlow.value)
        } finally {
            runCatching { notifSvc.onDestroy() }
        }

        val monitorSrc = readAppSource("ui/settings/SettingsStatusMonitor.kt")
        assertTrue(
            "SettingsStatusMonitor must collect SteeringWheelKeyService.connected",
            Regex("""SteeringWheelKeyService\.connected\s*\.\s*collectAsStateWithLifecycle""").containsMatchIn(monitorSrc),
        )
        assertTrue(
            "SettingsStatusMonitor must collect MediaSessionListenerService.connected",
            Regex("""MediaSessionListenerService\.connected\s*\.\s*collectAsStateWithLifecycle""").containsMatchIn(monitorSrc),
        )
    }

    // ── 10. R1-27: README seat-channel reset path ────────────────────────────

    @Test
    fun `R1-27 README and README en point reset seat channel to Help and About`() {
        val ruLine = readRepoRootFile("README.md").lines().firstOrNull { it.contains("Сбросить канал сидений") }
        assertNotNull("README.md missing 'Сбросить канал сидений'", ruLine)
        assertTrue("README.md seat reset must point to Справка и о приложении: $ruLine", ruLine!!.contains("Справка и о приложении"))
        assertFalse("README.md seat reset must not point to Данные и сервисы: $ruLine", ruLine.contains("Данные и сервисы"))

        val enLine = readRepoRootFile("README.en.md").lines().firstOrNull { it.contains("Reset seat channel") }
        assertNotNull("README.en.md missing 'Reset seat channel'", enLine)
        assertTrue("README.en.md seat reset must point to Help & About: $enLine", enLine!!.contains("Help & About"))
        assertFalse("README.en.md seat reset must not point to Data & Services: $enLine", enLine.contains("Data & Services"))
    }

    // ── 11. R1-28: forget_fact(all=true) stops batch & resets for askDetached

    @Test
    fun `R1-28 forget_fact all=true aborts remaining batch tools and does not leak into askDetached`() = runTest {
        val settings = mockk<SettingsRepository>(relaxed = true).also { coEvery { it.isAgentEnabled() } returns true }
        val driver = DriverMemory(prefs = null).apply { remember("Водителя зовут Андрей") }
        val day = DayMemory(prefs = null).apply { record("q", "a", NOW_MS - 10_000L) }
        val tools = newAgentTools(settings).apply {
            injectDriverMemory(driver)
            injectDayMemory(day)
        }
        val backend = FakeBackend(ArrayDeque(listOf(
            Result.success(AgentReply(null, listOf(
                AgentToolCall("c1", "forget_fact", """{"all":true}"""),
                AgentToolCall("c2", "remember_fact", """{"fact":"Старый факт"}"""),
            ))),
            Result.success(AgentReply(null, listOf(AgentToolCall("d1", "get_vehicle_state", "{}")))),
            Result.success(AgentReply("Всё ок", emptyList())),
        )))
        val orch = AgentOrchestrator(
            backend = backend,
            tools = tools,
            settingsRepository = settings,
            memoryBlock = { driver.promptBlock() },
            dayMemory = day,
        ).also { it.nowMs = { NOW_MS } }

        orch.ask("забудь всё")
        assertTrue(
            "remember_fact in same batch after forget_fact(all=true) must not run, facts=${driver.facts()}",
            driver.facts().isEmpty(),
        )

        val detached = orch.askDetached("утренний статус")
        assertTrue("askDetached must complete with Answer('Всё ок'), got $detached", detached is AgentResult.Answer)
        assertEquals("Всё ок", (detached as AgentResult.Answer).text)
    }

    // ── 12. R1-30: Surrogate-safe emoji truncation during tool compaction ────

    @Test
    fun `R1-30 tool compaction never splits UTF-16 surrogate pair in capped note`() = runTest {
        val settings = mockk<SettingsRepository>(relaxed = true).also { coEvery { it.isAgentEnabled() } returns true }
        val noteWithBoundaryEmoji = "a".repeat(79) + "\uD83D\uDE97" + " trailing"
        val largeJson = JSONObject()
            .put("note", noteWithBoundaryEmoji)
            .put("padding", "p".repeat(600))
            .toString()
        assertTrue(largeJson.toByteArray(Charsets.UTF_8).size > 500)

        val toolsMock = mockk<AgentTools>(relaxed = true)
        coEvery { toolsMock.schemas() } returns JSONArray()
        coEvery { toolsMock.execute(any(), any()) } returns largeJson
        val backend = FakeBackend(ArrayDeque(listOf(
            Result.success(AgentReply(null, listOf(AgentToolCall("c1", "find_chargers", "{}")))),
            Result.success(AgentReply("Первый ответ.", emptyList())),
            Result.success(AgentReply("Второй ответ.", emptyList())),
            Result.success(AgentReply("Третий ответ.", emptyList())),
            Result.success(AgentReply("Четвёртый ответ.", emptyList())),
        )))
        val orch = AgentOrchestrator(backend, toolsMock, settings).also { it.nowMs = { NOW_MS } }

        orch.ask("найди зарядки")
        orch.ask("что дальше")
        orch.ask("ещё уточнение")
        orch.ask("новая тема")
        val compacted = backend.requests.last().filterIsInstance<AgentMessage.Tool>().single().content
        assertTrue(
            "Compacted tool JSON exceeds 320 UTF-8 bytes: ${compacted.toByteArray(Charsets.UTF_8).size}",
            compacted.toByteArray(Charsets.UTF_8).size <= 320,
        )
        assertFalse("Compacted JSON contains lone UTF-16 surrogate: $compacted", hasLoneSurrogate(compacted))
        assertFalse(
            "Compacted note field contains lone UTF-16 surrogate",
            hasLoneSurrogate(JSONObject(compacted).optString("note")),
        )
    }

    // ── 13. R1-31: Spanish minimo / mínimo ───────────────────────────────────

    @Test
    fun `R1-31 DriverPreferenceResolver recognizes Spanish minimo and mínimo as explicit level`() {
        val memory = DriverMemory(prefs = null).apply {
            remember("подогрев 3", slot = DriverMemory.Slot.SEAT_PREF)
        }
        assertEquals(
            "主驾座椅加热1档",
            DriverPreferenceResolver.applyToOfflineCommand(
                "主驾座椅加热1档",
                memory,
                transcript = "Enciende la calefacción del asiento al mínimo",
            ),
        )
        assertEquals(
            "主驾座椅加热1档",
            DriverPreferenceResolver.applyToOfflineCommand(
                "主驾座椅加热1档",
                memory,
                transcript = "calefaccion asiento al minimo",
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
    }

    // ── 14. R1-35: Single future tariff period fallback ───────────────────────

    @Test
    fun `R1-35 query_trips tariffs falls back to earliest future period when no past period exists`() = runTest {
        val futureStart = NOW_MS + 2 * DAY_MS
        val tariffDao = mockk<TariffPeriodDao>(relaxed = true)
        coEvery { tariffDao.getAllAsc() } returns listOf(
            TariffPeriodEntity(startTs = futureStart, homeRate = 0.33, dcRate = 0.99, fuelPricePerLiter = 2.45),
        )
        val settings = mockk<SettingsRepository>(relaxed = true)
        coEvery { settings.getCurrency() } returns SettingsRepository.Currency("BYN", "Br")

        val tools = newAgentTools(settings, tariffDao)
        val out = JSONObject(tools.execute(AgentToolCall("1", "query_trips", """{"mode":"tariffs"}""")))
        assertEquals(0.33, out.optDouble("ac_tariff", -1.0), 0.001)
        assertEquals(0.99, out.optDouble("dc_tariff", -1.0), 0.001)
        assertEquals(2.45, out.optDouble("fuel_price", -1.0), 0.001)
        assertEquals(futureStart, out.optLong("since_ts", -1L))
    }

    // ── 15. Read 2 #2: CarPassportStore.current(includePersonalLists=false) ──

    @Test
    fun `Read2-2 CarPassportStore current includePersonalLists=false is immune to semicolons and askDetached leaks nothing`() =
        runBlocking {
            val settings = mockk<SettingsRepository>(relaxed = true).also {
                every { it.observeString(SettingsRepository.KEY_UNITS) } returns flowOf("km")
                every { it.observeString(SettingsRepository.KEY_PRESSURE_UNIT) } returns flowOf("bar")
                every { it.observeString(SettingsRepository.KEY_CURRENCY) } returns flowOf("BYN")
                every { it.observeString(SettingsRepository.KEY_CURRENCY_CUSTOM) } returns flowOf("")
                every { it.observeString(SettingsRepository.KEY_ABRP_CAR_MODEL) } returns flowOf("Leopard 3")
                coEvery { it.isAgentEnabled() } returns true
            }
            val places = mockk<PlaceRepository>(relaxed = true).also {
                every { it.getAll() } returns flowOf(listOf(
                    PlaceEntity(name = "Дом; единицы: квартира Анны", lat = 53.9, lon = 27.5, radiusM = 100),
                ))
            }
            val ruleDao = mockk<RuleDao>(relaxed = true).also {
                every { it.getAll() } returns flowOf(listOf(
                    RuleEntity(name = "Правило; авто: секрет", enabled = true, triggers = "[]", actions = "[]"),
                ))
            }
            val kindMonitor = mockk<VehicleKindMonitor>(relaxed = true).also {
                every { it.kind } returns MutableStateFlow(VehicleKind.EV)
            }
            val gate = mockk<VoiceGate>(relaxed = true).also { every { it.vehicleSnapshot() } returns null }
            val store = CarPassportStore(settings, places, ruleDao, kindMonitor, gate)

            assertTrue(
                "CarPassportStore did not populate places/rules/model",
                waitUntil(2_000L) {
                    val p = store.current()
                    p.contains("квартира Анны") && p.contains("секрет") && p.contains("Leopard 3")
                },
            )

            val currentWithFlag = CarPassportStore::class.java.methods.firstOrNull {
                it.name == "current" && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType))
            }
            assertNotNull("CarPassportStore must expose current(includePersonalLists: Boolean)", currentWithFlag)

            val full = currentWithFlag!!.invoke(store, true) as String
            assertTrue(full.contains("квартира Анны"))
            assertTrue(full.contains("секрет"))

            val stripped = currentWithFlag.invoke(store, false) as String
            assertFalse("Stripped passport leaked place: $stripped", stripped.contains("квартира Анны"))
            assertFalse("Stripped passport leaked rule: $stripped", stripped.contains("секрет"))
            for (kept in listOf("Leopard 3", "EV", "км", "бар", "BYN")) {
                assertTrue("Stripped passport missing $kept: $stripped", stripped.contains(kept))
            }

            val orch = instantiateOrchestratorWithDetachedPassport(
                backend = FakeBackend(ArrayDeque(listOf(Result.success(AgentReply("Автономно.", emptyList()))))),
                settings = settings,
                fullPassport = { currentWithFlag.invoke(store, true) as String },
                detachedPassport = { currentWithFlag.invoke(store, false) as String },
            )
            val backend = getOrchestratorBackend(orch)
            orch.askDetached("утренняя сводка")
            val detachedSys1 = (backend.requests.single()[1] as AgentMessage.System).content
            assertFalse("askDetached leaked place: $detachedSys1", detachedSys1.contains("квартира Анны"))
            assertFalse("askDetached leaked rule: $detachedSys1", detachedSys1.contains("секрет"))
            assertTrue(detachedSys1.contains("Leopard 3"))
        }

    // ── 16. R1-08: DumpDiagnostics masks third-party a11y packages ───────────

    @Test
    fun `R1-08 DumpDiagnostics filterA11yDumpsys masks third-party accessibility package names`() {
        val a11yDump = """
            User state[0]:
              services:{ComponentInfo{com.bydmate.app/.cluster.SteeringWheelKeyService}, ComponentInfo{com.thirdparty.bankapp/.AutoFill}, ComponentInfo{com.byd.system/.Svc}, ComponentInfo{com.android.talkback/.TalkBackService}, ComponentInfo{android/.FrameworkSvc}}
        """.trimIndent()
        val lines = DumpDiagnostics.filterA11yDumpsys(a11yDump, "")
        val joined = lines.joinToString("\n")
        assertTrue("Own package must be preserved: $joined", joined.contains("com.bydmate.app"))
        assertTrue("BYD package must be preserved: $joined", joined.contains("com.byd.system"))
        assertTrue("com.android package must be preserved: $joined", joined.contains("com.android.talkback"))
        assertTrue("android package must be preserved: $joined", joined.contains("android/.FrameworkSvc"))
        assertFalse("Third-party package name must be masked: $joined", joined.contains("com.thirdparty.bankapp"))
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun clearPrefsAndFiles() {
        app.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("voice", Context.MODE_PRIVATE).edit().clear().commit()
        CustomPhotoDownscaler.clearCustomPhoto(app.filesDir)
        app.filesDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }.forEach { it.delete() }
    }

    private fun setAppNightMode(uiMode: Int) {
        val config = Configuration(app.resources.configuration)
        config.uiMode = uiMode
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(config, app.resources.displayMetrics)
    }

    private fun cleanupController(controller: ThemeModeController) {
        controller.stop()
    }

    private suspend fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            delay(25L)
        }
        return condition()
    }

    private fun syntheticPngBytes(width: Int, height: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun postFormCode(port: Int, path: String, body: String): Int {
        val req = Request.Builder()
            .url("http://127.0.0.1:$port$path")
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        httpClient.newCall(req).execute().use { return it.code }
    }

    private fun sendRawPostWithoutContentType(port: Int, path: String, body: String): Int {
        Socket().use { socket ->
            socket.soTimeout = 3_000
            socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            val req = "POST $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body"
            socket.getOutputStream().apply {
                write(req.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val statusLine = socket.getInputStream().bufferedReader().readLine().orEmpty()
            return Regex("""HTTP/\S+\s+(\d{3})""").find(statusLine)?.groupValues?.get(1)?.toInt() ?: -1
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun findCompanionStateFlow(companion: Any, outer: Class<*>): StateFlow<Boolean>? {
        val getter = companion.javaClass.methods.firstOrNull { it.name == "getConnected" && it.parameterCount == 0 }
            ?: outer.methods.firstOrNull { it.name == "getConnected" && it.parameterCount == 0 }
            ?: return null
        val receiver = if (getter.declaringClass == outer) null else companion
        return getter.invoke(receiver) as? StateFlow<Boolean>
    }

    private fun newAgentTools(
        settings: SettingsRepository,
        tariffDao: TariffPeriodDao = mockk(relaxed = true),
    ): AgentTools {
        val gate = mockk<VoiceGate>(relaxed = true).also { every { it.snapshotAgeMs() } returns null }
        val dispatcher = mockk<ActionDispatcher>(relaxed = true).also { every { it.willOpenPinned(any()) } returns null }
        return agentTools(
            gate = gate,
            batteryStateRepository = mockk(relaxed = true),
            rangeCalculator = mockk(relaxed = true),
            tripDao = mockk<TripDao>(relaxed = true),
            chargeDao = mockk<ChargeDao>(relaxed = true),
            actionDispatcher = dispatcher,
            ruleDao = mockk(relaxed = true),
            automationEngine = mockk(relaxed = true),
            placeRepository = mockk(relaxed = true),
            weatherClient = mockk(relaxed = true),
            exaSearchClient = mockk(relaxed = true),
            openRouterClient = mockk(relaxed = true),
            settingsRepository = settings,
            context = app,
        ).also {
            it.nowMs = { NOW_MS }
            it.injectTripExtras(mockk(relaxed = true), tariffDao)
        }
    }

    private fun hasLoneSurrogate(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return true
                i += 2
            } else if (Character.isLowSurrogate(c)) {
                return true
            } else {
                i++
            }
        }
        return false
    }

    private fun instantiateOrchestratorWithDetachedPassport(
        backend: FakeBackend,
        settings: SettingsRepository,
        fullPassport: () -> String?,
        detachedPassport: () -> String?,
    ): AgentOrchestrator {
        val primary = AgentOrchestrator::class.java.constructors.firstOrNull { ctor ->
            !ctor.isSynthetic && ctor.parameterTypes.none { it.name == "kotlin.jvm.internal.DefaultConstructorMarker" }
        } ?: error("Primary AgentOrchestrator constructor not found")
        val detachedIdx = findDetachedPassportParamIndex(primary)
        assertTrue(
            "AgentOrchestrator must accept @Named(\"carPassportDetached\") constructor parameter",
            detachedIdx >= 0,
        )
        val toolsMock = mockk<AgentTools>(relaxed = true).also { coEvery { it.schemas() } returns JSONArray() }
        val fixedArgs = listOf<Any>(
            backend,
            toolsMock,
            settings,
            { false },
            { AgentIdentity("", AgentPersona.NAVIGATOR) },
            { "" },
            DayMemory(prefs = null),
        )
        val namedArgs = mapOf<String, Any>(
            "carPassport" to fullPassport,
            "carPassportDetached" to detachedPassport,
            "liveVehicleTag" to { null },
        )
        val args = primary.parameterAnnotations.mapIndexed { idx, annotations ->
            val named = annotations.filterIsInstance<Named>().firstOrNull()?.value
            fixedArgs.getOrNull(idx)
                ?: (if (idx == detachedIdx) detachedPassport else named?.let(namedArgs::get))
                ?: error("Unexpected AgentOrchestrator constructor parameter at $idx")
        }.toTypedArray()
        return (primary.newInstance(*args) as AgentOrchestrator).also { it.nowMs = { NOW_MS } }
    }

    private fun findDetachedPassportParamIndex(ctor: Constructor<*>): Int {
        ctor.parameterAnnotations.forEachIndexed { idx, annotations ->
            if (annotations.filterIsInstance<Named>().any { it.value == "carPassportDetached" }) return idx
        }
        val hasField = AgentOrchestrator::class.java.declaredFields.any { it.name == "carPassportDetached" }
        return if (hasField && ctor.parameterCount >= 10) ctor.parameterCount - 1 else -1
    }

    private fun getOrchestratorBackend(orch: AgentOrchestrator): FakeBackend {
        val field = AgentOrchestrator::class.java.getDeclaredField("backend").apply { isAccessible = true }
        return field.get(orch) as FakeBackend
    }

    private fun sliceBetween(source: String, startMarker: String, endMarker: String): String =
        source.substringAfter(startMarker).substringBefore(endMarker)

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

    private companion object {
        const val NOW_MS = 1_000_000_000_000L
        const val DAY_MS = 86_400_000L
    }
}
