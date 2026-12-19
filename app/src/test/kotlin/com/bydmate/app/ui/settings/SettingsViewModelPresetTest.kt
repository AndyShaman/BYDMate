package com.bydmate.app.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.LlmConnectionCheck
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.backup.BackupPart
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.setup.AndroidSetupPresetRuntime
import com.bydmate.app.data.setup.SetupEnvironment
import com.bydmate.app.data.setup.SetupField
import com.bydmate.app.data.setup.SetupPreset
import com.bydmate.app.data.setup.SetupPresetApplier
import com.bydmate.app.data.setup.SetupPresetCodec
import com.bydmate.app.data.setup.SetupPresetFiles
import com.bydmate.app.data.setup.SetupPresetParseResult
import com.bydmate.app.data.setup.SetupPresetRuntime
import com.bydmate.app.data.setup.SetupSection
import com.bydmate.app.data.setup.SetupValue
import com.bydmate.app.data.setup.SetupWarning
import com.bydmate.app.diagnostics.LogRecorder
import com.bydmate.app.diagnostics.LogTelegramSender
import com.bydmate.app.service.UpdateChecker
import com.bydmate.app.split.SplitPair
import com.bydmate.app.util.AppStrings
import com.bydmate.app.voice.RuStressMarker
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceModelDownloads
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SettingsViewModelPresetTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        LocalePreferences(ApplicationProvider.getApplicationContext<Context>()).setLanguage("en")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Suppress("TooManyFunctions")
    private class FakeSetupPresetRuntime(
        var snapshot: Map<SetupField, SetupValue> = emptyMap(),
        var env: SetupEnvironment = SetupEnvironment(),
        private var splitEnabled: Boolean = false,
        private var splitNativeMode: Boolean = false,
    ) : SetupPresetRuntime {
        val events: MutableList<String> = mutableListOf()
        val roomSettingsCalls: MutableList<Map<String, String>> = mutableListOf()
        var readSnapshotGate: CompletableDeferred<Unit>? = null
        var writeRoomSettingsGate: CompletableDeferred<Unit>? = null
        var setWidgetAttachedError: Throwable? = null

        override suspend fun readSnapshot(): Map<SetupField, SetupValue> {
            readSnapshotGate?.await()
            return snapshot
        }
        override fun readEnvironment(): SetupEnvironment = env
        override suspend fun writeRoomSettings(values: Map<String, String>) {
            events.add("writeRoomSettings")
            roomSettingsCalls.add(values)
            writeRoomSettingsGate?.await()
        }
        override suspend fun applyAppLanguage(lang: String) { events.add("applyAppLanguage:$lang") }
        override fun applyFontScale(scale: Float) { events.add("applyFontScale:$scale") }
        override fun applyAutoCheckUpdates(enabled: Boolean) { events.add("applyAutoCheckUpdates:$enabled") }
        override fun writeClusterPrefs(mutations: Map<String, Any>) { events.add("writeClusterPrefs") }
        override fun resolveAppLabel(pkg: String): String = "Label($pkg)"
        override fun setClusterMirrorEnabled(enabled: Boolean) { events.add("setClusterMirrorEnabled:$enabled") }
        override fun setClusterDirectProjectionEnabled(enabled: Boolean) {
            events.add("setClusterDirectProjectionEnabled:$enabled")
        }
        override fun reprojectCluster() { events.add("reprojectCluster") }
        override fun enableStarControl() { events.add("enableStarControl") }
        override fun setWidgetAlpha(theme: com.bydmate.app.ui.widget.WidgetTheme, alpha: Float) {
            events.add("setWidgetAlpha")
        }

        override fun writeWidgetPrefs(mutations: Map<SetupField, SetupValue>, leftTapLabel: String?) {
            events.add("writeWidgetPrefs")
        }
        override suspend fun setWidgetAttached(enabled: Boolean) {
            events.add("setWidgetAttached:$enabled")
            setWidgetAttachedError?.let { throw it }
        }
        override fun setHudSpeedSign(enabled: Boolean) { events.add("setHudSpeedSign:$enabled") }
        override fun setHudMode(mode: Int) { events.add("setHudMode:$mode") }
        override fun setHudEnabled(enabled: Boolean) { events.add("setHudEnabled:$enabled") }
        override fun writeBlindSpotPrefs(mutations: Map<SetupField, SetupValue>) { events.add("writeBlindSpotPrefs") }
        override fun setBlindSpotEnabled(enabled: Boolean) { events.add("setBlindSpotEnabled:$enabled") }
        override fun isFreeformSplitInUse(): Boolean = splitEnabled && !splitNativeMode
        override fun saveSplitMenuPair(pair: SplitPair) { events.add("saveSplitMenuPair") }
        override fun setSplitNativeMode(enabled: Boolean) {
            splitNativeMode = enabled
            events.add("setSplitNativeMode:$enabled")
        }
        override fun setSplitEnabled(enabled: Boolean) {
            splitEnabled = enabled
            events.add("setSplitEnabled:$enabled")
        }
        override fun syncSplitFreeformFlag(wasInUse: Boolean, nowInUse: Boolean, forceDisable: Boolean) {
            events.add("syncSplitFreeformFlag:$wasInUse->$nowInUse:$forceDisable")
        }
        override fun setAdbRestoreEnabled(enabled: Boolean) { events.add("setAdbRestoreEnabled:$enabled") }
        override fun writeVoicePrefs(mutations: Map<String, Any>) { events.add("writeVoicePrefs") }
        override suspend fun applyVoiceLanguage(code: String) { events.add("applyVoiceLanguage:$code") }
        override suspend fun applyAgentGender(gender: String) { events.add("applyAgentGender:$gender") }
        override fun reloadTtsEngine() { events.add("reloadTtsEngine") }
    }

    private fun buildViewModel(backupManager: BackupManager = mockk(relaxed = true)): SettingsViewModel {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val settingsRepo = SettingsRepository(FakeSettingsDao(), mockk<LocalePreferences>(relaxed = true))
        val openRouterClient: OpenRouterClient = mockk(relaxed = true)
        val llmConnectionResolver: LlmConnectionResolver = mockk(relaxed = true)
        val logRecorder = LogRecorder(ctx) { throw UnsupportedOperationException("no logcat in tests") }
        val adbVerdictMonitor: AdbVerdictMonitor = mockk(relaxed = true) {
            every { verdict } returns MutableStateFlow(null)
            every { checking } returns MutableStateFlow(false)
        }
        val voiceModelDownloads = VoiceModelDownloads(
            tts = mockk(relaxed = true),
            gigaAm = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            continuousAsr = mockk(relaxed = true),
            scope = CoroutineScope(SupervisorJob() + testDispatcher),
        )
        val appStrings = AppStrings(ctx)
        return SettingsViewModel(
            appContext = ctx,
            settingsRepository = settingsRepo,
            updateChecker = UpdateChecker(OkHttpClient(), appStrings),
            historyImporter = mockk(relaxed = true),
            insightsManager = mockk(relaxed = true),
            localePreferences = LocalePreferences(ctx),
            backupManager = backupManager,
            voiceModelDownloads = voiceModelDownloads,
            continuousAsr = mockk(relaxed = true),
            ttsEngine = mockk(relaxed = true),
            voiceSamples = mockk(relaxed = true),
            seatChannelStore = mockk(relaxed = true),
            helperClient = mockk(relaxed = true),
            helperBootstrap = mockk(relaxed = true),
            agentOrchestrator = mockk(relaxed = true),
            llmConnectionResolver = llmConnectionResolver,
            openRouterClient = openRouterClient,
            energyDataDeadDetector = mockk(relaxed = true),
            logRecorder = logRecorder,
            dumpWriter = mockk(relaxed = true),
            splitPreferences = mockk(relaxed = true),
            driverMemory = com.bydmate.app.agent.DriverMemory(ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)),
            dayMemory = com.bydmate.app.agent.DayMemory(ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)),
            ruleDao = mockk(relaxed = true),
            tariffPeriodDao = mockk(relaxed = true),
            costCalculator = mockk(relaxed = true),
            adbVerdictMonitor = adbVerdictMonitor,
            telegramBackupSink = mockk(relaxed = true),
            autoBackupScheduler = mockk(relaxed = true),
            appStrings = appStrings,
            logTelegramSender = LogTelegramSender(logRecorder, settingsRepo, mockk(relaxed = true), appStrings),
            vehicleKindMonitor = mockk<VehicleKindMonitor>(relaxed = true),
            llmConnectionCheck = LlmConnectionCheck(llmConnectionResolver, openRouterClient, settingsRepo),
        )
    }

    @Test
    fun `saveSetupPreset exports snapshot into presetDownloadDir and exposes savedPresetFile`() = runTest {
        val downloadDir = tmp.newFolder("Download")
        val fakeRuntime = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.APP_UNITS to SetupValue.Str("km"),
                SetupField.HUD_ENABLED to SetupValue.Bool(true),
            ),
        )
        val vm = buildViewModel().apply {
            ioDispatcher = testDispatcher
            presetDownloadDir = downloadDir
            presetApplierFactory = { SetupPresetApplier(fakeRuntime) }
        }
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveSetupPreset("Трасса")
        testDispatcher.scheduler.advanceUntilIdle()

        val saved = vm.uiState.value.savedPresetFile
        assertNotNull(saved)
        assertTrue(saved!!.exists())
        assertEquals(downloadDir.absolutePath, saved.parentFile?.absolutePath)
        assertEquals("bydmate_setup_trassa.json", saved.name)
        val parsed = SetupPresetCodec.parse(saved.readText())
        assertTrue(parsed is SetupPresetParseResult.Ok)
        assertEquals("Трасса", (parsed as SetupPresetParseResult.Ok).preset.name)
        assertFalse(vm.uiState.value.presetInProgress)

        vm.dismissExportedPreset()
        assertNull(vm.uiState.value.savedPresetFile)
    }

    @Test
    fun `openPresetPicker lists bydmate_setup json files and closePresetPicker clears candidates`() = runTest {
        val downloadDir = tmp.newFolder("Download")
        File(downloadDir, "bydmate_setup_city.json").writeText("{}")
        File(downloadDir, "bydmate_setup_highway.json").writeText("{}")
        File(downloadDir, "bydmate_rule_x.json").writeText("{}")
        val vm = buildViewModel().apply {
            ioDispatcher = testDispatcher
            presetDownloadDir = downloadDir
        }
        testDispatcher.scheduler.advanceUntilIdle()

        vm.openPresetPicker()
        testDispatcher.scheduler.advanceUntilIdle()

        val candidates = vm.uiState.value.presetCandidates
        assertEquals(2, candidates?.size)
        assertTrue(candidates!!.none { it.name == "bydmate_rule_x.json" })

        vm.closePresetPicker()
        assertNull(vm.uiState.value.presetCandidates)
        assertNull(vm.uiState.value.presetPickError)
    }

    @Test
    fun `pickPresetFile reports distinct errors for oversized, invalid, and newer version files`() = runTest {
        val downloadDir = tmp.newFolder("Download")
        val oversized = File(downloadDir, "bydmate_setup_big.json").apply {
            writeBytes(ByteArray(SetupPresetFiles.MAX_FILE_BYTES + 1) { 'a'.code.toByte() })
        }
        val invalid = File(downloadDir, "bydmate_setup_bad.json").apply {
            writeText("{bad")
        }
        val newer = File(downloadDir, "bydmate_setup_future.json").apply {
            writeText("""{"format":"bydmate_setup","version":2,"settings":{"app":{"language":"en"}}}""")
        }
        val vm = buildViewModel().apply {
            ioDispatcher = testDispatcher
            presetDownloadDir = downloadDir
            presetApplierFactory = { SetupPresetApplier(FakeSetupPresetRuntime()) }
        }
        testDispatcher.scheduler.advanceUntilIdle()

        vm.pickPresetFile(oversized)
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.uiState.value.presetPreview)
        val oversizedErr = vm.uiState.value.presetPickError
        assertFalse(oversizedErr.isNullOrBlank())

        vm.pickPresetFile(invalid)
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.uiState.value.presetPreview)
        val invalidErr = vm.uiState.value.presetPickError
        assertFalse(invalidErr.isNullOrBlank())

        vm.pickPresetFile(newer)
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.uiState.value.presetPreview)
        val newerErr = vm.uiState.value.presetPickError
        assertFalse(newerErr.isNullOrBlank())

        assertNotEquals(oversizedErr, invalidErr)
        assertNotEquals(invalidErr, newerErr)
        assertNotEquals(oversizedErr, newerErr)
    }

    @Test
    fun `pickPresetFile with valid preset opens presetPreview and closes picker`() = runTest {
        val downloadDir = tmp.newFolder("Download")
        val presetFile = File(downloadDir, "bydmate_setup_miles.json").apply {
            writeText(
                SetupPresetCodec.exportJson(
                    SetupPreset(name = "Miles", values = mapOf(SetupField.APP_UNITS to SetupValue.Str("miles"))),
                    "4.6.0",
                ),
            )
        }
        val fakeRuntime = FakeSetupPresetRuntime(
            snapshot = mapOf(SetupField.APP_UNITS to SetupValue.Str("km")),
        )
        val vm = buildViewModel().apply {
            ioDispatcher = testDispatcher
            presetDownloadDir = downloadDir
            presetApplierFactory = { SetupPresetApplier(fakeRuntime) }
        }
        testDispatcher.scheduler.advanceUntilIdle()

        vm.openPresetPicker()
        testDispatcher.scheduler.advanceUntilIdle()
        assertNotNull(vm.uiState.value.presetCandidates)

        vm.pickPresetFile(presetFile)
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(vm.uiState.value.presetCandidates)
        assertNull(vm.uiState.value.presetPickError)
        val preview = vm.uiState.value.presetPreview
        assertNotNull(preview)
        assertEquals(1, preview!!.applicableChanges.size)
        assertEquals(SetupField.APP_UNITS, preview.applicableChanges.single().field)
        assertEquals(SetupValue.Str("miles"), preview.applicableChanges.single().after)

        vm.dismissPresetPreview()
        assertNull(vm.uiState.value.presetPreview)
    }

    @Test
    fun `applySetupPreset applies precomputed preview, bumps presetApplyEpoch, and sets presetStatus`() = runTest {
        val downloadDir = tmp.newFolder("Download")
        val presetFile = File(downloadDir, "bydmate_setup_miles.json").apply {
            writeText(
                SetupPresetCodec.exportJson(
                    SetupPreset(name = "Miles", values = mapOf(SetupField.APP_UNITS to SetupValue.Str("miles"))),
                    "4.6.0",
                ),
            )
        }
        val fakeRuntime = FakeSetupPresetRuntime(
            snapshot = mapOf(SetupField.APP_UNITS to SetupValue.Str("km")),
        )
        val vm = buildViewModel().apply {
            ioDispatcher = testDispatcher
            presetDownloadDir = downloadDir
            presetApplierFactory = { SetupPresetApplier(fakeRuntime) }
        }
        testDispatcher.scheduler.advanceUntilIdle()

        vm.pickPresetFile(presetFile)
        testDispatcher.scheduler.advanceUntilIdle()
        assertNotNull(vm.uiState.value.presetPreview)

        val epochBefore = vm.uiState.value.presetApplyEpoch
        vm.applySetupPreset()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, fakeRuntime.roomSettingsCalls.size)
        assertEquals("miles", fakeRuntime.roomSettingsCalls.single()[SettingsRepository.KEY_UNITS])
        assertNull(vm.uiState.value.presetPreview)
        assertEquals(epochBefore + 1, vm.uiState.value.presetApplyEpoch)
        assertFalse(vm.uiState.value.presetStatus.isNullOrBlank())
        assertFalse(vm.uiState.value.presetInProgress)
    }

    @Test
    fun `SetupPresetLabels maps every SetupSection and SetupField to a valid string resource and formats values and warnings`() {
        val ctx: Context = ApplicationProvider.getApplicationContext()

        for (section in SetupSection.entries) {
            assertTrue(
                "Blank section title for $section",
                ctx.getString(SetupPresetLabels.sectionTitleRes(section)).isNotBlank(),
            )
        }
        for (field in SetupField.entries) {
            assertTrue(
                "Blank field title for $field",
                ctx.getString(SetupPresetLabels.fieldTitleRes(field)).isNotBlank(),
            )
        }

        val hudOn = SetupPresetLabels.formatValue(ctx, SetupField.HUD_ENABLED, SetupValue.Bool(true))
        val hudOff = SetupPresetLabels.formatValue(ctx, SetupField.HUD_ENABLED, SetupValue.Bool(false))
        assertTrue(hudOn.isNotBlank())
        assertTrue(hudOff.isNotBlank())
        assertNotEquals(hudOn, hudOff)

        val widthText = SetupPresetLabels.formatValue(ctx, SetupField.CLUSTER_WIDTH_PCT, SetupValue.IntVal(80))
        assertTrue("Expected 80% in '$widthText'", widthText.contains("80%"))

        val warnings: List<SetupWarning> = listOf(
            SetupWarning.MissingPackage(SetupField.CLUSTER_TARGET_PACKAGE, "com.example.nav"),
            SetupWarning.IncompatibleWithCurrentState(SetupField.BATTERY_CONSUMPTION_GOOD),
            SetupWarning.OverlayPermissionRequired,
            SetupWarning.BlindSpotPermissionRequired,
            SetupWarning.AdbRestoreUnsupported,
            SetupWarning.DirectProjectionForced,
            SetupWarning.RebootMayBeRequired,
            SetupWarning.VoiceLanguageSideEffects(languageCode = "en", togglesAgent = true, switchesVoice = true),
            SetupWarning.IgnoredUnknownKeys(listOf("app.unknown_key")),
        )
        for (warning in warnings) {
            assertTrue(
                "Blank warning text for $warning",
                SetupPresetLabels.formatWarning(ctx, warning).isNotBlank(),
            )
        }
    }

    @Test
    fun `applySetupPreset still bumps presetApplyEpoch and clears presetInProgress when apply throws partway through`() = runTest {
        val downloadDir = tmp.newFolder("Download")
        val presetFile = File(downloadDir, "bydmate_setup_partial.json").apply {
            writeText(
                SetupPresetCodec.exportJson(
                    SetupPreset(
                        name = "Partial",
                        values = mapOf(
                            SetupField.APP_UNITS to SetupValue.Str("miles"),
                            SetupField.WIDGET_ENABLED to SetupValue.Bool(true),
                        ),
                    ),
                    "4.6.0",
                ),
            )
        }
        val fakeRuntime = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.APP_UNITS to SetupValue.Str("km"),
                SetupField.WIDGET_ENABLED to SetupValue.Bool(false),
            ),
        ).apply { setWidgetAttachedError = IllegalStateException("boom") }
        val vm = buildViewModel().apply {
            ioDispatcher = testDispatcher
            presetDownloadDir = downloadDir
            presetApplierFactory = { SetupPresetApplier(fakeRuntime) }
        }
        testDispatcher.scheduler.advanceUntilIdle()

        vm.pickPresetFile(presetFile)
        testDispatcher.scheduler.advanceUntilIdle()
        assertNotNull(vm.uiState.value.presetPreview)

        val epochBefore = vm.uiState.value.presetApplyEpoch
        vm.applySetupPreset()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, fakeRuntime.roomSettingsCalls.size)
        assertFalse(vm.uiState.value.presetInProgress)
        assertFalse(vm.uiState.value.presetStatus.isNullOrBlank())
        assertTrue(vm.uiState.value.presetStatus!!.contains("boom"))
        assertEquals(epochBefore + 1, vm.uiState.value.presetApplyEpoch)
    }

    @Test
    fun `closePresetPicker cancels an in-flight pickPresetFile so preview does not reopen`() = runTest {
        val downloadDir = tmp.newFolder("Download")
        val validFile = File(downloadDir, "bydmate_setup_miles.json").apply {
            writeText(
                SetupPresetCodec.exportJson(
                    SetupPreset(name = "Miles", values = mapOf(SetupField.APP_UNITS to SetupValue.Str("miles"))),
                    "4.6.0",
                ),
            )
        }
        val gate = CompletableDeferred<Unit>()
        val fakeRuntime = FakeSetupPresetRuntime(
            snapshot = mapOf(SetupField.APP_UNITS to SetupValue.Str("km")),
        ).apply { readSnapshotGate = gate }
        val vm = buildViewModel().apply {
            ioDispatcher = testDispatcher
            presetDownloadDir = downloadDir
            presetApplierFactory = { SetupPresetApplier(fakeRuntime) }
        }
        testDispatcher.scheduler.advanceUntilIdle()

        vm.openPresetPicker()
        testDispatcher.scheduler.advanceUntilIdle()
        assertNotNull(vm.uiState.value.presetCandidates)

        vm.pickPresetFile(validFile)
        testDispatcher.scheduler.runCurrent()
        vm.closePresetPicker()
        gate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(vm.uiState.value.presetPreview)
        assertNull(vm.uiState.value.presetCandidates)
    }

    @Test
    fun `restoreConfig and openRestorePicker are blocked while presetInProgress is true`() = runTest {
        val downloadDir = tmp.newFolder("Download")
        val presetFile = File(downloadDir, "bydmate_setup_miles.json").apply {
            writeText(
                SetupPresetCodec.exportJson(
                    SetupPreset(name = "Miles", values = mapOf(SetupField.APP_UNITS to SetupValue.Str("miles"))),
                    "4.6.0",
                ),
            )
        }
        val applyGate = CompletableDeferred<Unit>()
        val fakeRuntime = FakeSetupPresetRuntime(
            snapshot = mapOf(SetupField.APP_UNITS to SetupValue.Str("km")),
        ).apply { writeRoomSettingsGate = applyGate }
        val backupManager: BackupManager = mockk(relaxed = true)
        val vm = buildViewModel(backupManager = backupManager).apply {
            ioDispatcher = testDispatcher
            presetDownloadDir = downloadDir
            presetApplierFactory = { SetupPresetApplier(fakeRuntime) }
        }
        testDispatcher.scheduler.advanceUntilIdle()

        vm.pickPresetFile(presetFile)
        testDispatcher.scheduler.advanceUntilIdle()
        vm.applySetupPreset()
        testDispatcher.scheduler.runCurrent()
        assertTrue(vm.uiState.value.presetInProgress)

        vm.openRestorePicker()
        vm.restoreConfig(File(downloadDir, "bydmate_backup_1.zip"), setOf(BackupPart.SETTINGS))
        applyGate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(vm.uiState.value.restoreCandidates)
        assertFalse(vm.uiState.value.restoreInProgress)
        verify(exactly = 0) { backupManager.listBackups() }
        verify(exactly = 0) { backupManager.restore(any(), any()) }
    }

    @Test
    fun `applySetupPreset openPresetPicker and saveSetupPreset are blocked while restoreInProgress is true`() = runTest {
        val downloadDir = tmp.newFolder("Download")
        val presetFile = File(downloadDir, "bydmate_setup_miles.json").apply {
            writeText(
                SetupPresetCodec.exportJson(
                    SetupPreset(name = "Miles", values = mapOf(SetupField.APP_UNITS to SetupValue.Str("miles"))),
                    "4.6.0",
                ),
            )
        }
        val fakeRuntime = FakeSetupPresetRuntime(
            snapshot = mapOf(SetupField.APP_UNITS to SetupValue.Str("km")),
        )
        val backupManager: BackupManager = mockk(relaxed = true) {
            every { restore(any(), any()) } throws IllegalStateException("stop")
        }
        val vm = buildViewModel(backupManager = backupManager).apply {
            ioDispatcher = testDispatcher
            presetDownloadDir = downloadDir
            presetApplierFactory = { SetupPresetApplier(fakeRuntime) }
        }
        testDispatcher.scheduler.advanceUntilIdle()

        vm.pickPresetFile(presetFile)
        testDispatcher.scheduler.advanceUntilIdle()
        assertNotNull(vm.uiState.value.presetPreview)

        vm.restoreConfig(File(downloadDir, "bydmate_backup_1.zip"), setOf(BackupPart.SETTINGS))
        assertTrue(vm.uiState.value.restoreInProgress)

        vm.applySetupPreset()
        vm.openPresetPicker()
        vm.saveSetupPreset("Blocked")
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(fakeRuntime.roomSettingsCalls.isEmpty())
        assertNotNull(vm.uiState.value.presetPreview)
        assertNull(vm.uiState.value.presetCandidates)
        assertNull(vm.uiState.value.savedPresetFile)
    }

    @Test
    fun `voice language switch from offline to online-only warns about agent lock even when agent is already enabled`() {
        assertTrue(
            AndroidSetupPresetRuntime.shouldWarnAgentToggle(
                currentLang = VoiceLanguage.RU,
                targetLang = VoiceLanguage.DE,
                agentEnabled = true,
                agentOnForLanguage = false,
            ),
        )
        assertFalse(
            AndroidSetupPresetRuntime.shouldWarnAgentToggle(
                currentLang = VoiceLanguage.RU,
                targetLang = VoiceLanguage.EN,
                agentEnabled = true,
                agentOnForLanguage = false,
            ),
        )
    }

    @Test
    fun `SetupPresetLabels distinguishes three-app hide_in_apps lists with different packages`() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val before = SetupPresetLabels.formatValue(
            ctx,
            SetupField.WIDGET_HIDE_IN_APPS,
            SetupValue.StrList(listOf("com.app.a", "com.app.b", "com.app.c")),
        )
        val after = SetupPresetLabels.formatValue(
            ctx,
            SetupField.WIDGET_HIDE_IN_APPS,
            SetupValue.StrList(listOf("com.app.a", "com.app.b", "com.app.d")),
        )
        assertNotEquals(before, after)
    }
}
