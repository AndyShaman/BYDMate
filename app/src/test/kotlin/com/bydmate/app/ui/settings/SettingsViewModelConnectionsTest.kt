package com.bydmate.app.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.AgentResult
import com.bydmate.app.agent.CheckStatus
import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionCheck
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.HistoryImporter
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.ChargeSummary
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.dao.TripCounterStats
import com.bydmate.app.data.local.dao.TripSummary
import com.bydmate.app.data.local.dao.TripTombstoneDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.IdleDrainEntity
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripPointEntity
import com.bydmate.app.data.remote.InsightsManager
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.remote.OpenRouterModel
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.SeatChannelStore
import com.bydmate.app.service.UpdateChecker
import com.bydmate.app.ui.setup.AssistantSettingsPort
import com.bydmate.app.voice.TtsModelManager
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Wave J: connection state, selectors and the "Проверить" (test connection) action on
 * [SettingsViewModel]. Setup mirrors [SettingsViewModelTest]'s Robolectric/mockk factory.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SettingsViewModelConnectionsTest {

    private val testDispatcher = StandardTestDispatcher()
    private val seatChannelStore: SeatChannelStore = mockk(relaxed = true)
    private val windowChannelStore: com.bydmate.app.data.vehicle.WindowChannelStore = mockk(relaxed = true)
    private val helperClient: HelperClient = mockk(relaxed = true)
    private val helperBootstrap: HelperBootstrap = mockk(relaxed = true)
    private val agentOrchestrator: AgentOrchestrator = mockk(relaxed = true)
    private val llmConnectionResolver: LlmConnectionResolver = mockk(relaxed = true)
    private val openRouterClient: OpenRouterClient = mockk(relaxed = true)
    private var continuousAsrOverride: com.bydmate.app.voice.ContinuousAsr? = null
    private var asrManagerOverride: ((com.bydmate.app.voice.AsrModelSpec) -> com.bydmate.app.voice.GigaAmModelManager)? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        continuousAsrOverride = null
        asrManagerOverride = null
        // The bare test Application does not run the app's locale bootstrap: pin the language the assertions read.
        LocalePreferences(ApplicationProvider.getApplicationContext<Context>()).setLanguage("en")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // --- Fake DAOs (mirrors SettingsViewModelTest) ---

    private class FakeSettingsDao : SettingsDao {
        val map = mutableMapOf<String, String>()
        override suspend fun get(key: String): String? = map[key]
        override suspend fun getMany(keys: List<String>): List<SettingEntity> =
            keys.mapNotNull { k -> map[k]?.let { SettingEntity(k, it) } }
        override fun observe(key: String): Flow<String?> = flowOf(map[key])
        override suspend fun set(entity: SettingEntity) { map[entity.key] = entity.value ?: "" }
        override suspend fun setAll(settings: List<SettingEntity>) { settings.forEach { set(it) } }
    }

    private class StubTripDao : TripDao {
        override suspend fun insert(trip: TripEntity): Long = 0L
        override suspend fun update(trip: TripEntity) {}
        override suspend fun updateCost(id: Long, cost: Double?, fuelCost: Double?) = Unit
        override fun getAll(): Flow<List<TripEntity>> = flowOf(emptyList())
        override suspend fun getById(id: Long): TripEntity? = null
        override fun getByDateRange(from: Long, to: Long): Flow<List<TripEntity>> = flowOf(emptyList())
        override fun getRecent(limit: Int): Flow<List<TripEntity>> = flowOf(emptyList())
        override suspend fun getCount(): Int = 0
        override suspend fun getByBydId(bydId: Long): TripEntity? = null
        override suspend fun getTripsWithoutCost(): List<TripEntity> = emptyList()
        override suspend fun getEnergyDataTripsWithoutCounters(sinceTs: Long): List<TripEntity> = emptyList()
        override suspend fun getHybridTripsWithoutCost(): List<TripEntity> = emptyList()
        override suspend fun getPeriodSummary(from: Long, to: Long): TripSummary = TripSummary(0.0, 0.0)
        override suspend fun getLiveTrips(): List<TripEntity> = emptyList()
        override suspend fun getSameTripByTime(startTs: Long, windowMs: Long): TripEntity? = null
        override suspend fun getAllSnapshot(): List<TripEntity> = emptyList()
        override suspend fun getInRangeSnapshot(from: Long, to: Long): List<TripEntity> = emptyList()
        override suspend fun getLinkedTripsProjection(): List<com.bydmate.app.data.local.dao.LinkedTripRef> = emptyList()
        override suspend fun getLinkedTripStats(): com.bydmate.app.data.local.dao.LinkedTripStats =
            com.bydmate.app.data.local.dao.LinkedTripStats(null, null, null, 0)
        override suspend fun getEnergyDataTripsWithoutOdometer(since: Long, sinceStart: Long): List<TripEntity> = emptyList()
        override suspend fun getSocSpans(): List<com.bydmate.app.data.local.dao.TripSocSpan> = emptyList()
        override suspend fun unlinkBydId(id: Long, bydId: Long): Int = 0
        override suspend fun getWithEnergyInRange(from: Long, to: Long): List<TripEntity> = emptyList()
        override suspend fun deleteById(id: Long) {}
        override suspend fun deleteZeroKmTrips(): Int = 0
        override suspend fun fillOdometerIfEmpty(id: Long, startKm: Double?, endKm: Double?): Int = 0
        override suspend fun getRecentForEma(limit: Int): List<TripEntity> = emptyList()
        override suspend fun getRecentForEmaFiltered(minKm: Double, limit: Int): List<TripEntity> = emptyList()
        override fun observeCounterStats(from: Long, sessionStart: Long): Flow<TripCounterStats> = flowOf(TripCounterStats(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L))
        override suspend fun getLandedSessionTotals(sessionStart: Long): com.bydmate.app.data.local.dao.LandedSessionTotals =
            com.bydmate.app.data.local.dao.LandedSessionTotals(0.0, 0.0, 0L)
        override suspend fun getTripWindowsInRange(minTs: Long, maxTs: Long): List<com.bydmate.app.data.local.dao.TripWindow> = emptyList()
        override fun observeHasDrivingTripInRange(from: Long, to: Long, minKm: Double, maxKm: Double): Flow<Boolean> = flowOf(false)
    }

    private class StubTripPointDao : TripPointDao {
        override suspend fun insertAll(points: List<TripPointEntity>) {}
        override suspend fun getByTripId(tripId: Long): List<TripPointEntity> = emptyList()
        override suspend fun getCount(): Int = 0
        override suspend fun unattachedRange(): com.bydmate.app.data.local.dao.UnattachedPointRange? = null
        override suspend fun getUnattachedTimestamps(): List<Long> = emptyList()
        override suspend fun thinOldPoints(cutoff: Long, intervalMs: Long): Int = 0
        override suspend fun thinOldPointsInRange(fromTs: Long, cutoffTs: Long, intervalMs: Long): Int = 0
        override suspend fun attachToTrip(tripId: Long, from: Long, to: Long): Int = 0
        override suspend fun deleteByTripId(tripId: Long): Int = 0
    }

    private class StubChargeDao : ChargeDao {
        override suspend fun insert(charge: ChargeEntity): Long = 0L
        override suspend fun update(charge: ChargeEntity) {}
        override suspend fun updateCost(id: Long, cost: Double?) = Unit
        override fun getAll(): Flow<List<ChargeEntity>> = flowOf(emptyList())
        override suspend fun getById(id: Long): ChargeEntity? = null
        override fun getByDateRange(from: Long, to: Long): Flow<List<ChargeEntity>> = flowOf(emptyList())
        override suspend fun getPeriodSummary(from: Long, to: Long): ChargeSummary = ChargeSummary(0, 0.0, 0.0)
        override suspend fun getAllAutoserviceCharges(): List<ChargeEntity> = emptyList()
        override suspend fun getAutoserviceLifetimeAggregate(): com.bydmate.app.data.local.dao.AutoserviceLifetimeAggregate =
            com.bydmate.app.data.local.dao.AutoserviceLifetimeAggregate(0.0, 0.0, 0)
        override suspend fun getSocSpans(): List<com.bydmate.app.data.local.dao.ChargeSocSpan> = emptyList()
        override suspend fun hasLegacyCharges(): Boolean = false
        override suspend fun deleteEmpty(): Int = 0
        override suspend fun getCompletedSince(since: Long): List<ChargeEntity> = emptyList()
        override suspend fun getInRangeAsc(from: Long, to: Long): List<ChargeEntity> = emptyList()
        override suspend fun getCompletedForPricing(until: Long): List<ChargeEntity> = emptyList()
        override suspend fun getWithMeterReading(): List<ChargeEntity> = emptyList()
        override suspend fun deletePhantomAutoserviceRows(): Int = 0
        override suspend fun delete(charge: ChargeEntity) {}
    }

    private class StubIdleDrainDao : IdleDrainDao {
        override suspend fun insert(drain: IdleDrainEntity): Long = 0L
        override suspend fun update(drain: IdleDrainEntity) {}
        override suspend fun getCount(): Int = 0
        override suspend fun getAll(): List<IdleDrainEntity> = emptyList()
        override suspend fun deleteAll() {}
        override suspend fun getKwhSince(since: Long): Double = 0.0
        override suspend fun getHoursSince(since: Long): Double = 0.0
        override suspend fun getKwhBetween(from: Long, to: Long): Double = 0.0
        override suspend fun getSince(since: Long): List<IdleDrainEntity> = emptyList()
    }

    // --- Factory ---

    private lateinit var settingsDao: FakeSettingsDao
    private lateinit var settingsRepo: SettingsRepository

    private fun buildViewModel(
        useRealResolver: Boolean = false,
        ttsModelManager: TtsModelManager = mockk(relaxed = true),
    ): SettingsViewModel {
        val ctx: Context = ApplicationProvider.getApplicationContext()

        settingsDao = FakeSettingsDao()
        settingsRepo = SettingsRepository(settingsDao, mockk<LocalePreferences>(relaxed = true))
        val activeResolver = if (useRealResolver) LlmConnectionResolver(settingsRepo) else llmConnectionResolver

        val tripDao = StubTripDao()
        val tripPointDao = StubTripPointDao()
        val tripRepo = TripRepository(tripDao, tripPointDao, mockk<TripTombstoneDao>(relaxed = true), mockk<AppDatabase>(relaxed = true))

        val chargeDao = StubChargeDao()
        val idleDrainDao = StubIdleDrainDao()

        val httpClient = OkHttpClient()
        val energyReader = EnergyDataReader(ctx)
        val historyImporter = HistoryImporter(
            ctx, energyReader, tripRepo, tripDao, tripPointDao, idleDrainDao,
            settingsRepo, com.bydmate.app.data.repository.LastSessionRepository(ctx),
            mockk<TripTombstoneDao>(relaxed = true), mockk(relaxed = true),
            com.bydmate.app.data.repository.OdometerMarks(ctx),
            com.bydmate.app.data.nativestack.kindMonitor(), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true),
        )

        val insightsClient = OpenRouterClient(httpClient)
        val insightsManager = InsightsManager(ctx, insightsClient, tripDao, idleDrainDao, chargeDao, settingsRepo)

        val backupManager = mockk<BackupManager>(relaxed = true)
        val ttsEngine = mockk<com.bydmate.app.voice.TtsEngine>(relaxed = true)
        val asrMgrFn = asrManagerOverride ?: { mockk(relaxed = true) }
        val gigaAmModelManager = asrMgrFn(com.bydmate.app.voice.AsrModelSpec.GIGAAM_V3_RU)
        val continuousAsr = continuousAsrOverride ?: mockk(relaxed = true)
        val voiceModelDownloads = com.bydmate.app.voice.VoiceModelDownloads(
            tts = ttsModelManager,
            gigaAm = gigaAmModelManager,
            ruStressMarker = com.bydmate.app.voice.RuStressMarker { null },
            continuousAsr = continuousAsr,
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + testDispatcher),
            asrManager = asrMgrFn,
        )

        // Real recorder with an exec seam that would blow up: these tests never record.
        val logRecorder = com.bydmate.app.diagnostics.LogRecorder(ctx) {
            throw UnsupportedOperationException("no logcat in tests")
        }
        val localePreferences = LocalePreferences(ctx)
        val energyDataDeadDetector: com.bydmate.app.data.local.EnergyDataDeadDetector = mockk(relaxed = true)
        val splitPreferences: com.bydmate.app.split.SplitPreferences = mockk(relaxed = true)
        val ruleDao: com.bydmate.app.data.local.dao.RuleDao = mockk(relaxed = true)
        val costCalculator: com.bydmate.app.domain.cost.CostCalculator = mockk(relaxed = true)
        val adbVerdictMonitor: com.bydmate.app.data.autoservice.AdbVerdictMonitor = mockk(relaxed = true) {
            io.mockk.every { verdict } returns kotlinx.coroutines.flow.MutableStateFlow(null)
            io.mockk.every { checking } returns kotlinx.coroutines.flow.MutableStateFlow(false)
        }
        val vehicleKindMonitor: com.bydmate.app.data.nativestack.VehicleKindMonitor = mockk(relaxed = true)
        val dumpWriter = DiagnosticDumpWriter(
            appContext = ctx,
            settingsRepository = settingsRepo,
            historyImporter = historyImporter,
            localePreferences = localePreferences,
            chargingStateStore = com.bydmate.app.data.charging.ChargingStateStore(settingsRepo),
            catchUpJournal = com.bydmate.app.data.charging.CatchUpJournal(settingsRepo),
            windowChannelStore = windowChannelStore,
            helperClient = helperClient,
            helperBootstrap = helperBootstrap,
            llmConnectionResolver = activeResolver,
            energyDataDeadDetector = energyDataDeadDetector,
            hudController = mockk(relaxed = true),
            fidPushChannel = mockk(relaxed = true),
            splitPreferences = splitPreferences,
            splitSessionManager = mockk(relaxed = true),
            splitJournal = com.bydmate.app.split.NoSplitJournal,
            adbRestoreManager = com.bydmate.app.data.autoservice.AdbRestoreManager(
                com.bydmate.app.data.autoservice.AdbRestorePreferencesImpl(ctx),
                mockk(relaxed = true),
                kotlinx.coroutines.test.TestScope(),
            ),
            cloudOverWifiManager = mockk(relaxed = true),
            fidCatalogManager = mockk(relaxed = true),
            writeAllowlist = com.bydmate.app.data.vehicle.WriteAllowlist.EMPTY,
            ruleDao = ruleDao,
            automationEngine = mockk(relaxed = true),
            voiceJournal = com.bydmate.app.voice.VoiceJournal(),
            costCalculator = costCalculator,
            blindSpotController = mockk(relaxed = true),
            adbVerdictMonitor = adbVerdictMonitor,
            telegramReporter = mockk(relaxed = true),
            clusterMusicBridge = mockk(relaxed = true),
            vehicleWriteLogDao = mockk(relaxed = true),
            vehicleKindMonitor = vehicleKindMonitor,
        )
        return SettingsViewModel(
            appContext = ctx,
            settingsRepository = settingsRepo,
            updateChecker = UpdateChecker(httpClient, com.bydmate.app.util.AppStrings(ctx)),
            historyImporter = historyImporter,
            insightsManager = insightsManager,
            localePreferences = localePreferences,
            backupManager = backupManager,
            voiceModelDownloads = voiceModelDownloads,
            continuousAsr = continuousAsr,
            ttsEngine = ttsEngine,
            voiceSamples = mockk(relaxed = true),
            seatChannelStore = seatChannelStore,
            helperClient = helperClient,
            helperBootstrap = helperBootstrap,
            agentOrchestrator = agentOrchestrator,
            llmConnectionResolver = activeResolver,
            openRouterClient = openRouterClient,
            energyDataDeadDetector = energyDataDeadDetector,
            logRecorder = logRecorder,
            dumpWriter = dumpWriter,
            splitPreferences = splitPreferences,
            driverMemory = com.bydmate.app.agent.DriverMemory(
                ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
            ),
            dayMemory = com.bydmate.app.agent.DayMemory(
                ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
            ),
            ruleDao = ruleDao,
            tariffPeriodDao = mockk(relaxed = true),
            costCalculator = costCalculator,
            adbVerdictMonitor = adbVerdictMonitor,
            telegramBackupSink = mockk(relaxed = true),
            autoBackupScheduler = mockk(relaxed = true),
            appStrings = com.bydmate.app.util.AppStrings(ctx),
            logTelegramSender = com.bydmate.app.diagnostics.LogTelegramSender(
                logRecorder, settingsRepo, mockk(relaxed = true), com.bydmate.app.util.AppStrings(ctx),
            ),
            vehicleKindMonitor = vehicleKindMonitor,
            llmConnectionCheck = LlmConnectionCheck(activeResolver, openRouterClient, settingsRepo),
        )
    }

    // --- Tests ---

    @Test fun `applyCustomPreset fills name url and model but not the key`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomApiKey("existing-key")
        testDispatcher.scheduler.advanceUntilIdle()

        vm.applyCustomPreset("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat")
        testDispatcher.scheduler.advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals("DeepSeek", state.customName)
        assertEquals("https://api.deepseek.com/v1", state.customBaseUrl)
        assertEquals("deepseek-chat", state.customModel)
        assertEquals("existing-key", state.customApiKey)
    }

    @Test fun `selectPrimaryConn persists agent_primary_conn`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectPrimaryConn("google")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("google", vm.uiState.value.primaryConn)
        assertEquals("google", settingsDao.map[SettingsRepository.KEY_AGENT_PRIMARY_CONN])
    }

    @Test fun `selectFallbackConn empty clears fallback`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectFallbackConn("google")
        testDispatcher.scheduler.advanceUntilIdle()
        vm.selectFallbackConn("")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("", vm.uiState.value.fallbackConn)
        assertEquals("", settingsDao.map[SettingsRepository.KEY_AGENT_FALLBACK_CONN])
    }

    @Test fun `agentConnConfigured follows primary connection`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.selectPrimaryConn("custom")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(!vm.uiState.value.agentConnConfigured)

        vm.saveCustomBaseUrl("https://api.example.com/v1")
        vm.saveCustomApiKey("ck")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(!vm.uiState.value.agentConnConfigured) // the model is still missing

        vm.saveCustomModel("m")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.agentConnConfigured)
    }

    @Test fun `testConnection reports round trip on success`() = runTest {
        val conn = LlmConnection(id = "custom", label = "Своё", baseUrl = "https://api.example.com/v1", apiKey = "ck", model = "m")
        coEvery { llmConnectionResolver.get("custom") } returns conn
        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery { openRouterClient.chatRaw(conn.baseUrl, conn.apiKey, conn.model, any<JSONArray>(), null) } returns
            Result.success(message)

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.testConnection("custom")
        testDispatcher.scheduler.advanceUntilIdle()

        val result = vm.uiState.value.connTestResults["custom"]
        assertTrue(result != null)
        // Locale-agnostic: assert the "check_ok" branch ran (elapsed-seconds figure present),
        // not the "not configured" branch (Robolectric's default locale is en_US, not ru).
        assertTrue(result!!.contains(Regex("""\d+\.\d""")))
        assertEquals(null, vm.uiState.value.connTestRunning)
        coVerify { openRouterClient.chatRaw(conn.baseUrl, conn.apiKey, conn.model, any<JSONArray>(), null) }
    }

    @Test fun `testConnection on unconfigured connection reports not configured`() = runTest {
        coEvery { llmConnectionResolver.get("custom") } returns null

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.testConnection("custom")
        testDispatcher.scheduler.advanceUntilIdle()

        val ctx: Context = ApplicationProvider.getApplicationContext()
        val expected = ctx.getString(com.bydmate.app.R.string.settings_conn_not_configured)
        assertEquals(expected, vm.uiState.value.connTestResults["custom"])
        assertEquals(null, vm.uiState.value.connTestRunning)
    }

    // --- Wave O T10 fix: default-fill race + model name ---

    @Test fun `saveOpenRouterApiKey default-fill does not clobber concurrent selectModel`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("", vm.uiState.value.openRouterModel)

        // Queue the save coroutine without running it yet
        vm.saveOpenRouterApiKey("sk-key")
        // Before the coroutine runs, user selects a model (sync state update + queued persist)
        vm.selectModel(OpenRouterModel(id = "meta/llama-4", name = "Llama 4", pricingPrompt = 0.0))
        // Now run both coroutines to completion
        testDispatcher.scheduler.advanceUntilIdle()

        // Default-fill must NOT have fired: user's explicit choice wins
        assertEquals("meta/llama-4", vm.uiState.value.openRouterModel)
        assertEquals("meta/llama-4", settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL])
    }

    @Test fun `saveOpenRouterApiKey default-fill sets openRouterModelName`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("", vm.uiState.value.openRouterModel)

        vm.saveOpenRouterApiKey("sk-key")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(SettingsViewModel.DEFAULT_OPENROUTER_MODEL, vm.uiState.value.openRouterModel)
        assertEquals("gemini-3.5-flash-lite", vm.uiState.value.openRouterModelName)
    }

    @Test fun `testConnection second tap while running is ignored`() = runTest {
        val conn = LlmConnection(id = "custom", label = "Своё", baseUrl = "https://api.example.com/v1", apiKey = "ck", model = "m")
        coEvery { llmConnectionResolver.get("custom") } returns conn
        val gate = CompletableDeferred<Unit>()
        coEvery { openRouterClient.chatRaw(any(), any(), any(), any<JSONArray>(), null) } coAnswers {
            gate.await()
            Result.success(JSONObject().put("role", "assistant").put("content", "готов"))
        }

        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.testConnection("custom")
        testDispatcher.scheduler.runCurrent() // in flight, suspended on gate
        assertEquals("custom", vm.uiState.value.connTestRunning)

        vm.testConnection("custom") // second tap while running — must be ignored
        testDispatcher.scheduler.runCurrent()

        gate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) { openRouterClient.chatRaw(any(), any(), any(), any<JSONArray>(), null) }
    }

    // --- Wave O T10: default OpenRouter model ---

    @Test fun `saveOpenRouterApiKey with empty model auto-fills DEFAULT_OPENROUTER_MODEL`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("", vm.uiState.value.openRouterModel)

        vm.saveOpenRouterApiKey("sk-test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(SettingsViewModel.DEFAULT_OPENROUTER_MODEL, vm.uiState.value.openRouterModel)
        assertEquals(SettingsViewModel.DEFAULT_OPENROUTER_MODEL, settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL])
    }

    @Test fun `saveOpenRouterApiKey with existing model leaves model unchanged`() = runTest {
        val vm = buildViewModel()
        // Pre-populate model before loadSettings coroutine runs
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "my-chosen-model"
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("my-chosen-model", vm.uiState.value.openRouterModel)

        vm.saveOpenRouterApiKey("sk-test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("my-chosen-model", vm.uiState.value.openRouterModel)
        assertEquals("my-chosen-model", settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL])
    }

    @Test fun `saveOpenRouterApiKey persists the key trimmed`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveOpenRouterApiKey(" sk-or-v1-abc \n")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("sk-or-v1-abc", settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY])
    }

    // --- Wave O T11: custom connection model list + Russian network errors ---

    @Test fun `loadCustomModels fetches and stores model list`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://ai-gateway.vercel.sh/v1")
        vm.saveCustomApiKey("vercel-test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery {
            openRouterClient.fetchModelsFromUrl("https://ai-gateway.vercel.sh/v1", "vercel-test-key")
        } returns Result.success(listOf("openai/gpt-4o-mini", "openai/gpt-4o"))

        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf("openai/gpt-4o-mini", "openai/gpt-4o"), vm.uiState.value.customModelList)
        assertEquals(null, vm.uiState.value.customModelsError)
    }

    @Test fun `loadCustomModels with UnknownHostException shows Russian DNS error`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://bad-host.invalid/v1")
        vm.saveCustomApiKey("test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery {
            openRouterClient.fetchModelsFromUrl("https://bad-host.invalid/v1", "test-key")
        } returns Result.failure(java.net.UnknownHostException("bad-host.invalid"))

        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()

        val ctx: Context = ApplicationProvider.getApplicationContext()
        val expected = ctx.getString(com.bydmate.app.R.string.settings_error_dns)
        assertEquals(expected, vm.uiState.value.customModelsError)
        assertTrue(vm.uiState.value.customModelList.isEmpty())
    }

    // --- Wave O T11 fix round 1: unwrap causes + stale list ---

    @Test fun `loadCustomModels with wrapped UnknownHostException shows Russian DNS error`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://bad-host.invalid/v1")
        vm.saveCustomApiKey("test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        // Wrapped exception: IOException("wrap", UnknownHostException(...))
        val wrapped = java.io.IOException("wrap", java.net.UnknownHostException("bad-host.invalid"))
        coEvery {
            openRouterClient.fetchModelsFromUrl("https://bad-host.invalid/v1", "test-key")
        } returns Result.failure(wrapped)

        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()

        val ctx: Context = ApplicationProvider.getApplicationContext()
        val expected = ctx.getString(com.bydmate.app.R.string.settings_error_dns)
        assertEquals(expected, vm.uiState.value.customModelsError)
    }

    @Test fun `loadCustomModels with LlmHttpException 403 shows HTTP 403 not LLM HTTP`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://api.example.com/v1")
        vm.saveCustomApiKey("bad-key")
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery {
            openRouterClient.fetchModelsFromUrl("https://api.example.com/v1", "bad-key")
        } returns Result.failure(com.bydmate.app.data.remote.LlmHttpException(403))

        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()

        val error = vm.uiState.value.customModelsError ?: ""
        assertTrue("error should contain 'HTTP 403': $error", error.contains("HTTP 403"))
        assertTrue("error must not contain 'LLM HTTP': $error", !error.contains("LLM HTTP"))
    }

    @Test fun `loadCustomModels on error clears stale model list`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://api.example.com/v1")
        vm.saveCustomApiKey("test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        // First load succeeds — seeds the list
        coEvery {
            openRouterClient.fetchModelsFromUrl("https://api.example.com/v1", "test-key")
        } returns Result.success(listOf("model-a", "model-b"))
        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("model-a", "model-b"), vm.uiState.value.customModelList)

        // Second load fails — stale list must be cleared immediately (while loading)
        coEvery {
            openRouterClient.fetchModelsFromUrl("https://api.example.com/v1", "test-key")
        } returns Result.failure(java.io.IOException("timeout"))
        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue("stale list must be empty on error", vm.uiState.value.customModelList.isEmpty())
        assertTrue("error must be set", vm.uiState.value.customModelsError != null)
    }

    @Test fun `saveCustomBaseUrl clears stale customModelList`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.saveCustomBaseUrl("https://api.example.com/v1")
        vm.saveCustomApiKey("test-key")
        testDispatcher.scheduler.advanceUntilIdle()

        // Seed a model list
        coEvery {
            openRouterClient.fetchModelsFromUrl("https://api.example.com/v1", "test-key")
        } returns Result.success(listOf("model-x"))
        vm.loadCustomModels()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("model-x"), vm.uiState.value.customModelList)

        // Change the URL — list must be cleared immediately
        vm.saveCustomBaseUrl("https://other-provider.com/v1")
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue("model list must be cleared on URL change", vm.uiState.value.customModelList.isEmpty())
        assertEquals(null, vm.uiState.value.customModelsError)
    }

    // --- Step 4a: AssistantSettingsPort, loaded flag, reloadConnections ---

    @Test fun `SettingsViewModel implements AssistantSettingsPort and sets loaded once settings load`() = runTest {
        assertFalse(SettingsUiState().loaded)

        val vm = buildViewModel()
        val port: AssistantSettingsPort = vm
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.loaded)
        assertEquals(vm.uiState.value, port.settings.value)
    }

    @Test fun `reloadConnections picks up connection keys written behind ViewModel back`() = runTest {
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.uiState.value.googleConfigured)

        settingsRepo.setString(SettingsRepository.KEY_GOOGLE_API_KEY, "g")
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("g", vm.uiState.value.googleApiKey)
        assertTrue(vm.uiState.value.googleConfigured)
    }

    // --- Step 4c: per-connection check status ---

    @Test fun `loadSettings populates connChecks for configured connection and keeps unconfigured non-Ok`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        val fixedAt = 1_700_000_000_000L
        val checker = LlmConnectionCheck(LlmConnectionResolver(settingsRepo), openRouterClient, settingsRepo) { fixedAt }
        checker.markChecked(LlmConnectionResolver.ID_OPENROUTER, true)

        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            CheckStatus.Ok(fixedAt),
            vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER],
        )
        val googleStatus = vm.uiState.value.connChecks[LlmConnectionResolver.ID_GOOGLE]
        assertTrue(googleStatus == null || googleStatus == CheckStatus.Unchecked)
    }

    @Test fun `testConnection updates connChecks to Ok on success and Failed on network error`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        testDispatcher.scheduler.advanceUntilIdle()

        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery {
            openRouterClient.chatRaw(
                LlmConnectionResolver.OPENROUTER_BASE_URL,
                "sk-or-test",
                "openai/gpt-4o-mini",
                any<JSONArray>(),
                null,
            )
        } returns Result.success(message)

        vm.testConnection(LlmConnectionResolver.ID_OPENROUTER)
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER] is CheckStatus.Ok)

        coEvery {
            openRouterClient.chatRaw(
                LlmConnectionResolver.OPENROUTER_BASE_URL,
                "sk-or-test",
                "openai/gpt-4o-mini",
                any<JSONArray>(),
                null,
            )
        } returns Result.failure(java.io.IOException("network error"))

        vm.testConnection(LlmConnectionResolver.ID_OPENROUTER)
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER] is CheckStatus.Failed)
    }

    @Test fun `reloadConnections invalidates connChecks when key changes in storage and picks up new markChecked`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-old"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        val oldAt = 1_700_000_000_000L
        LlmConnectionCheck(LlmConnectionResolver(settingsRepo), openRouterClient, settingsRepo) { oldAt }
            .markChecked(LlmConnectionResolver.ID_OPENROUTER, true)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(CheckStatus.Ok(oldAt), vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER])

        // Key changes in storage behind the ViewModel's back (as KeyIntake does via SettingsRepository).
        settingsRepo.setString(SettingsRepository.KEY_OPENROUTER_API_KEY, "sk-or-new")
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER])

        val newAt = 1_700_000_123_000L
        LlmConnectionCheck(LlmConnectionResolver(settingsRepo), openRouterClient, settingsRepo) { newAt }
            .markChecked(LlmConnectionResolver.ID_OPENROUTER, true)
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Ok(newAt), vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER])
    }

    // --- C5: invalidate connChecks & clear connTestResults on edits / reload ---

    private fun seedCheckedCustom(vm: SettingsViewModel) {
        vm.saveCustomBaseUrl("https://api.example.com/v1")
        vm.saveCustomApiKey("ck-1")
        vm.saveCustomModel("m-1")
        testDispatcher.scheduler.advanceUntilIdle()
        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery {
            openRouterClient.chatRaw("https://api.example.com/v1", "ck-1", "m-1", any<JSONArray>(), null)
        } returns Result.success(message)
        vm.testConnection(LlmConnectionResolver.ID_CUSTOM)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_CUSTOM] is CheckStatus.Ok)
        assertTrue(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test fun `selectModel invalidates openrouter connChecks and clears openrouter connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        testDispatcher.scheduler.advanceUntilIdle()

        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery {
            openRouterClient.chatRaw(
                LlmConnectionResolver.OPENROUTER_BASE_URL,
                "sk-or-test",
                "openai/gpt-4o-mini",
                any<JSONArray>(),
                null,
            )
        } returns Result.success(message)
        vm.testConnection(LlmConnectionResolver.ID_OPENROUTER)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER] is CheckStatus.Ok)
        assertTrue(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_OPENROUTER))

        vm.selectModel(OpenRouterModel(id = "anthropic/claude-sonnet", name = "Claude Sonnet", pricingPrompt = 0.0))
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test fun `saveCustomApiKey invalidates custom connChecks and clears custom connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()
        seedCheckedCustom(vm)

        vm.saveCustomApiKey("k2")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_CUSTOM])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test fun `saveCustomBaseUrl invalidates custom connChecks and clears custom connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()
        seedCheckedCustom(vm)

        vm.saveCustomBaseUrl("https://other/v1")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_CUSTOM])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test fun `saveCustomModel invalidates custom connChecks and clears custom connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()
        seedCheckedCustom(vm)

        vm.saveCustomModel("m2")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_CUSTOM])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test fun `applyCustomPreset invalidates custom connChecks and clears custom connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()
        seedCheckedCustom(vm)

        vm.applyCustomPreset("Other", "https://other/v1", "m2")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_CUSTOM])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test fun `reloadConnections clears connTestResults`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()
        seedCheckedCustom(vm)

        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.connTestResults.isEmpty())
    }

    // --- D1: deleteConnKey ---

    @Test fun `deleteConnKey clears openrouter key, keeps model, sets Unchecked, and removes test line`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-1"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "m1"
        testDispatcher.scheduler.advanceUntilIdle()

        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery {
            openRouterClient.chatRaw(LlmConnectionResolver.OPENROUTER_BASE_URL, "sk-1", "m1", any<JSONArray>(), null)
        } returns Result.success(message)
        vm.testConnection(LlmConnectionResolver.ID_OPENROUTER)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER] is CheckStatus.Ok)
        assertTrue(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_OPENROUTER))

        vm.deleteConnKey(LlmConnectionResolver.ID_OPENROUTER)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("", settingsDao.map[SettingsRepository.KEY_OPENROUTER_API_KEY])
        assertEquals("m1", settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL])
        assertEquals("", vm.uiState.value.openRouterApiKey)
        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_OPENROUTER])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test fun `deleteConnKey clears google key, keeps model, sets Unchecked, and removes test line`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-1"
        settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL] = "gemini-x"
        testDispatcher.scheduler.advanceUntilIdle()

        val message = JSONObject().put("role", "assistant").put("content", "готов")
        coEvery {
            openRouterClient.chatRaw(LlmConnectionResolver.GOOGLE_BASE_URL, "g-1", "gemini-x", any<JSONArray>(), null)
        } returns Result.success(message)
        vm.testConnection(LlmConnectionResolver.ID_GOOGLE)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.connChecks[LlmConnectionResolver.ID_GOOGLE] is CheckStatus.Ok)
        assertTrue(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_GOOGLE))

        vm.deleteConnKey(LlmConnectionResolver.ID_GOOGLE)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("", settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY])
        assertEquals("gemini-x", settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL])
        assertEquals("", vm.uiState.value.googleApiKey)
        assertEquals(CheckStatus.Unchecked, vm.uiState.value.connChecks[LlmConnectionResolver.ID_GOOGLE])
        assertFalse(vm.uiState.value.connTestResults.containsKey(LlmConnectionResolver.ID_GOOGLE))
    }

    // --- D2: testAgentModel names active primary model ---

    @Test fun `testAgentModel with Google primary names google model and not openRouterModel`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        settingsDao.map[SettingsRepository.KEY_AGENT_PRIMARY_CONN] = LlmConnectionResolver.ID_GOOGLE
        settingsDao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-1"
        settingsDao.map[SettingsRepository.KEY_GOOGLE_MODEL] = "gemini-x"
        settingsDao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "or-model"
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery { agentOrchestrator.ask(any()) } returns AgentResult.Answer("Заряд 80%")
        vm.testAgentModel()
        testDispatcher.scheduler.advanceUntilIdle()

        val result = vm.uiState.value.modelTestResult ?: ""
        assertTrue("Expected modelTestResult to contain gemini-x, got: $result", result.contains("gemini-x"))
        assertFalse("Expected modelTestResult not to contain or-model, got: $result", result.contains("or-model"))
    }

    // --- F3: chooseOfflineVoice ---

    @Test fun `chooseOfflineVoice keeps current voice and starts download when chosen voice is not ready`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val voicePrefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        voicePrefs.edit().putString("tts_voice", "irina").putString("tts_source", TtsRouter.OFFLINE).apply()

        val tts = mockk<TtsModelManager>(relaxed = true)
        val ruslan = TtsVoiceCatalog.byId("ruslan")
        val gate = CompletableDeferred<Unit>()
        every { tts.isReady(any()) } returns false
        every { tts.isReady(TtsVoiceCatalog.byId("irina")) } returns true
        coEvery { tts.download(ruslan, any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }

        val vm = buildViewModel(ttsModelManager = tts)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.chooseOfflineVoice("ruslan")
        testDispatcher.scheduler.runCurrent()

        assertEquals("irina", vm.uiState.value.ttsVoice)
        assertEquals(TtsRouter.OFFLINE, vm.uiState.value.ttsSource)
        assertEquals("irina", voicePrefs.getString("tts_voice", null))
        assertEquals(TtsRouter.OFFLINE, voicePrefs.getString("tts_source", null))
        coVerify(exactly = 1) { tts.download(ruslan, any()) }

        gate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()
    }

    @Test fun `chooseOfflineVoice selects ready voice immediately without starting download`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val voicePrefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        voicePrefs.edit().putString("tts_voice", "irina").putString("tts_source", TtsRouter.OFFLINE).apply()

        val tts = mockk<TtsModelManager>(relaxed = true)
        every { tts.isReady(any()) } returns true

        val vm = buildViewModel(ttsModelManager = tts)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.chooseOfflineVoice("ruslan")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("ruslan", vm.uiState.value.ttsVoice)
        assertEquals(TtsRouter.OFFLINE, vm.uiState.value.ttsSource)
        assertEquals("ruslan", voicePrefs.getString("tts_voice", null))
        assertEquals(TtsRouter.OFFLINE, voicePrefs.getString("tts_source", null))
        coVerify(exactly = 0) { tts.download(any(), any()) }
    }

    @Test fun `chooseOfflineVoice switches source from gemini to OFFLINE when chosen voice is ready`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val voicePrefs = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
        voicePrefs.edit().putString("tts_voice", "irina").putString("tts_source", "gemini").apply()

        val tts = mockk<TtsModelManager>(relaxed = true)
        every { tts.isReady(any()) } returns true

        val vm = buildViewModel(ttsModelManager = tts)
        testDispatcher.scheduler.advanceUntilIdle()

        vm.chooseOfflineVoice("ruslan")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("ruslan", vm.uiState.value.ttsVoice)
        assertEquals(TtsRouter.OFFLINE, vm.uiState.value.ttsSource)
        assertEquals("ruslan", voicePrefs.getString("tts_voice", null))
        assertEquals(TtsRouter.OFFLINE, voicePrefs.getString("tts_source", null))
        coVerify(exactly = 0) { tts.download(any(), any()) }
    }

    @Test fun `anyAgentConnConfigured matches LlmConnectionResolver primary when custom is set while primaryConn is blank openrouter`() = runTest {
        val vm = buildViewModel(useRealResolver = true)
        testDispatcher.scheduler.advanceUntilIdle()

        // Default primaryConn is openrouter (unconfigured), while custom connection is fully set.
        settingsRepo.setString(SettingsRepository.KEY_CUSTOM_BASE_URL, "https://llm.example/v1")
        settingsRepo.setString(SettingsRepository.KEY_CUSTOM_API_KEY, "sk-custom")
        settingsRepo.setString(SettingsRepository.KEY_CUSTOM_MODEL, "custom-model")
        vm.reloadConnections()
        testDispatcher.scheduler.advanceUntilIdle()

        val ui = vm.uiState.value
        val resolved = LlmConnectionResolver(settingsRepo).primary()
        assertEquals(LlmConnectionResolver.ID_CUSTOM, resolved?.id)
        assertTrue(ui.anyAgentConnConfigured)

        val needs = languageNeeds(
            language = com.bydmate.app.voice.VoiceLanguage.DE,
            openRouterKeySet = ui.openRouterApiKey.isNotBlank(),
            asrReady = setOf(com.bydmate.app.voice.AsrModelSpec.TINYASR_DE.id),
            vadReady = true,
            ttsSource = TtsRouter.OFFLINE,
            ttsVoice = "mark",
            ttsReady = setOf("mark"),
            agentConnConfigured = ui.anyAgentConnConfigured,
        )
        assertEquals(emptyList<LanguageNeed>(), needs)
    }

    @Test fun `setVoiceLanguage refreshes asrReady when warmUp marks model load-failed`() = runTest {
        var plLoadFailed = false
        val plMgr = mockk<com.bydmate.app.voice.GigaAmModelManager>(relaxed = true) {
            io.mockk.every { isReady() } answers { !plLoadFailed }
            io.mockk.every { hasLoadFailed() } answers { plLoadFailed }
        }
        val failingAsr = mockk<com.bydmate.app.voice.ContinuousAsr>(relaxed = true) {
            io.mockk.every { warmUp() } answers { plLoadFailed = true }
        }
        continuousAsrOverride = failingAsr
        asrManagerOverride = { spec ->
            if (spec == com.bydmate.app.voice.AsrModelSpec.TINYASR_PL) plMgr else mockk(relaxed = true)
        }
        val vm = buildViewModel().apply { ioDispatcher = testDispatcher }
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(com.bydmate.app.voice.AsrModelSpec.TINYASR_PL.id in vm.uiState.value.asrReady)

        vm.setVoiceLanguage("pl")
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(com.bydmate.app.voice.AsrModelSpec.TINYASR_PL.id in vm.uiState.value.asrReady)
    }
}
