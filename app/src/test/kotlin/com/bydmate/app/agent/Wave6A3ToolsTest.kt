package com.bydmate.app.agent

import android.content.Context
import android.view.KeyEvent
import com.bydmate.app.cluster.ClusterVoiceControl
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.autoservice.Pm25
import com.bydmate.app.data.autoservice.Pm25Reader
import com.bydmate.app.data.carstatus.CarServiceStatus
import com.bydmate.app.data.carstatus.CarStatusReader
import com.bydmate.app.data.docs.ChangelogDoc
import com.bydmate.app.data.docs.ChangelogGroup
import com.bydmate.app.data.docs.ChangelogGroupKind
import com.bydmate.app.data.docs.ChangelogRelease
import com.bydmate.app.data.docs.DocLanguage
import com.bydmate.app.data.docs.GuideSearchHit
import com.bydmate.app.data.docs.InAppDocsRepository
import com.bydmate.app.data.dtc.DtcSavedScan
import com.bydmate.app.data.dtc.DtcScanRepository
import com.bydmate.app.data.headunit.HeadUnitMonitorRepository
import com.bydmate.app.data.headunit.HuMetricsSnapshot
import com.bydmate.app.data.headunit.HuMonitorSource
import com.bydmate.app.data.headunit.HuProcessInfo
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.local.dao.TripCounterStats
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.RuleLogEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.DynamicMetric
import com.bydmate.app.data.remote.InsightData
import com.bydmate.app.data.remote.InsightsManager
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.tpms.TpmsRepository
import com.bydmate.app.data.tpms.TpmsUiState
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.domain.battery.BatteryState
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.helper.dtc.DtcAddressResult
import com.bydmate.app.helper.dtc.DtcWire
import com.bydmate.app.helper.dtc.TpmsSlotResult
import com.bydmate.app.helper.dtc.TpmsStatus
import com.bydmate.app.helper.dtc.TpmsWire
import com.bydmate.app.ui.tech.TyrePressureUnit
import com.bydmate.app.ui.theme.ThemeMode
import com.bydmate.app.ui.theme.ThemeModeController
import com.bydmate.app.voice.AgentIdentity
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceGate
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 6A RED tests for Voice Agent A3 v5.0 tools:
 * media_control, extended get_vehicle_state, strictly read-only get_car_health,
 * extended query_trips / get_stats_summary / list_automations, set_theme in headunit_control,
 * strictly read-only get_app_status, offline search_app_help, and <= 15,000-char schema budget.
 */
@Suppress("TooManyFunctions")
class Wave6A3ToolsTest {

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

    private val gate = mockk<VoiceGate>(relaxed = true).also { every { it.snapshotAgeMs() } returns null }
    private val battery = mockk<BatteryStateRepository>(relaxed = true)
    private val range = mockk<RangeCalculator>(relaxed = true)
    private val tripDao = mockk<TripDao>(relaxed = true)
    private val chargeDao = mockk<ChargeDao>(relaxed = true)
    private val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        .also { every { it.willOpenPinned(any()) } returns null }
    private val ruleDao = mockk<RuleDao>(relaxed = true)
    private val engine = mockk<AutomationEngine>(relaxed = true)
    private val places = mockk<PlaceRepository>(relaxed = true)
    private val weather = mockk<WeatherClient>(relaxed = true)
    private val exa = mockk<ExaSearchClient>(relaxed = true)
    private val openRouterClient = mockk<OpenRouterClient>(relaxed = true)
    private val settingsRepository = mockk<SettingsRepository>(relaxed = true)
    private val clusterVoiceControl = mockk<ClusterVoiceControl>(relaxed = true)
    private val insightsManager = mockk<InsightsManager>(relaxed = true)
    private val llmConnections = mockk<LlmConnectionResolver>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)

    private val carStatusReader = mockk<CarStatusReader>(relaxed = true)
    private val dtcScanRepository = mockk<DtcScanRepository>(relaxed = true)
    private val tpmsRepository = mockk<TpmsRepository>(relaxed = true)
    private val pm25Reader = mockk<Pm25Reader>(relaxed = true)
    private val tripCounterResets = mockk<TripCounterResets>(relaxed = true)
    private val tariffPeriodDao = mockk<TariffPeriodDao>(relaxed = true)
    private val ruleLogDao = mockk<RuleLogDao>(relaxed = true)
    private val themeController = mockk<ThemeModeController>(relaxed = true)
    private val headUnitMonitor = mockk<HeadUnitMonitorRepository>(relaxed = true)
    private val inAppDocs = mockk<InAppDocsRepository>(relaxed = true)

    private fun newTools(): AgentTools = agentTools(
        gate = gate,
        batteryStateRepository = battery,
        rangeCalculator = range,
        tripDao = tripDao,
        chargeDao = chargeDao,
        actionDispatcher = dispatcher,
        ruleDao = ruleDao,
        automationEngine = engine,
        placeRepository = places,
        weatherClient = weather,
        exaSearchClient = exa,
        openRouterClient = openRouterClient,
        settingsRepository = settingsRepository,
        context = context,
        clusterVoiceControl = clusterVoiceControl,
        insightsManager = insightsManager,
        llmConnections = llmConnections,
    ).also {
        it.nowMs = { NOW_MS }
        it.injectCarHealthSources(carStatusReader, dtcScanRepository, tpmsRepository, pm25Reader)
        it.injectTripExtras(tripCounterResets, tariffPeriodDao)
        it.injectRuleLogDao(ruleLogDao)
        it.injectV5Features(themeController, headUnitMonitor, inAppDocs)
    }

    private fun orchestrator(
        backend: AgentBackend,
        toolsMock: AgentTools,
    ): AgentOrchestrator {
        coEvery { settingsRepository.isAgentEnabled() } returns true
        coEvery { toolsMock.schemas() } returns JSONArray()
        return AgentOrchestrator(
            backend = backend,
            tools = toolsMock,
            settingsRepository = settingsRepository,
            identity = { AgentIdentity("", AgentPersona.NAVIGATOR, TtsGender.MALE, VoiceLanguage.RU) },
        ).also { it.nowMs = { NOW_MS } }
    }

    private fun findSchema(schemas: JSONArray, name: String): JSONObject? =
        (0 until schemas.length())
            .map { schemas.getJSONObject(it).getJSONObject("function") }
            .firstOrNull { it.getString("name") == name }

    private fun tpmsSlotBytes(did: Int, id: Int, heard: Boolean): ByteArray = byteArrayOf(
        0x62,
        (did shr 8).toByte(),
        (did and 0xFF).toByte(),
        (id ushr 24).toByte(),
        (id ushr 16).toByte(),
        (id ushr 8).toByte(),
        id.toByte(),
        if (heard) 0x00 else 0x01,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    )

    private fun setupCarHealthFixture() {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 72).copy(
            insulationKohm = 2400,
            motorTempFront = 45,
            motorTempRear = 42,
            inverterTempFront = 38,
            inverterTempRear = 36,
        )
        coEvery { carStatusReader.read() } returns CarServiceStatus(faults = 0, daysLeft = 120, kmLeft = 5000)
        val dtcResult = DtcAddressResult(
            addr = 0x7E0,
            outcome = DtcWire.OUTCOME_OK,
            countUds = null,
            listUds = byteArrayOf(0x59, 0x02, 0xFF.toByte(), 0xD1.toByte(), 0x66, 0x87.toByte(), 0x01),
            idUds = null,
        )
        every { dtcScanRepository.last } returns MutableStateFlow(
            DtcSavedScan(at = NOW_MS - 3_600_000L, total = 38, results = listOf(dtcResult)),
        )
        val slots = listOf(
            TpmsSlotResult(TpmsWire.DID_FL, tpmsSlotBytes(TpmsWire.DID_FL, 0x11223344, heard = true), null, null),
            TpmsSlotResult(TpmsWire.DID_FR, tpmsSlotBytes(TpmsWire.DID_FR, 0x22334455, heard = true), null, null),
            TpmsSlotResult(TpmsWire.DID_RL, tpmsSlotBytes(TpmsWire.DID_RL, 0x33445566, heard = false), null, null),
            TpmsSlotResult(TpmsWire.DID_RR, tpmsSlotBytes(TpmsWire.DID_RR, 0x44556677, heard = true), null, null),
        )
        val dtcBefore = byteArrayOf(0x59, 0x02, 0xFF.toByte(), 0x50, 0x0F, 0x00, 0x01)
        val tpmsStatus = TpmsStatus(DtcWire.STATE_DONE, DtcWire.MODE_TPMS_READ, "", null, dtcBefore, null, slots, "")
        every { tpmsRepository.state } returns MutableStateFlow(
            TpmsUiState(lastRead = tpmsStatus, lastReadAt = NOW_MS - 3_600_000L),
        )
        val fullCharge = ChargeEntity(
            startTs = NOW_MS - 10 * DAY_MS,
            endTs = NOW_MS - 10 * DAY_MS + 3_600_000L,
            socStart = 5,
            socEnd = 100,
            kwhCharged = 68.0,
            status = "COMPLETED",
        )
        coEvery { chargeDao.getCompletedSince(any()) } returns listOf(fullCharge)
        every { chargeDao.getAll() } returns flowOf(listOf(fullCharge))
        coEvery { pm25Reader.read() } returns Pm25(12, 35, 1, 2)
    }

    @Test
    fun `schemas include Wave 6 A3 tools, set_theme in headunit_control, and stay within 15000 chars`() = runTest {
        coEvery { ruleDao.getEnabled() } returns emptyList()
        val schemas = newTools().schemas()
        assertTrue("schemas len ${schemas.toString().length} > 15000", schemas.toString().length <= 15_000)

        for (name in listOf("media_control", "get_car_health", "get_app_status", "search_app_help")) {
            assertNotNull("missing schema $name", findSchema(schemas, name))
        }
        val huActionEnum = findSchema(schemas, "headunit_control")!!
            .getJSONObject("parameters").getJSONObject("properties")
            .getJSONObject("action").getJSONArray("enum")
        val actions = (0 until huActionEnum.length()).map { huActionEnum.getString(it) }
        assertTrue("headunit_control action.enum must include set_theme", "set_theme" in actions)
    }

    @Test
    fun `ActionDispatcher mediaKeyCode supports next and previous`() {
        assertEquals(KeyEvent.KEYCODE_MEDIA_NEXT, ActionDispatcher.mediaKeyCode("next"))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PREVIOUS, ActionDispatcher.mediaKeyCode("previous"))
    }

    @Test
    fun `media_control dispatches play, pause, next, previous through ActionDispatcher`() = runTest {
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)
        val t = newTools()
        for (action in listOf("play", "pause", "next", "previous")) {
            val out = JSONObject(t.execute(AgentToolCall("1", "media_control", """{"action":"$action"}""")))
            assertTrue("expected ok for $action: $out", out.getBoolean("ok"))
            coVerify { dispatcher.dispatch(match { it.kind == "media_key" && it.payload == action }, any()) }
        }
    }

    @Test
    fun `media_control now_playing uses nowPlayingProvider and reports idle when null`() = runTest {
        val t = newTools()
        t.nowPlayingProvider = {
            AgentTools.NowPlayingInfo(
                playing = true,
                title = "Группа крови",
                artist = "Кино",
                packageName = "ru.yandex.music",
            )
        }
        val active = JSONObject(t.execute(AgentToolCall("1", "media_control", """{"action":"now_playing"}""")))
        assertTrue(active.getBoolean("playing"))
        assertEquals("Группа крови", active.getString("title"))
        assertEquals("Кино", active.getString("artist"))
        assertEquals("ru.yandex.music", active.getString("package"))

        t.nowPlayingProvider = { null }
        val idle = JSONObject(t.execute(AgentToolCall("2", "media_control", """{"action":"now_playing"}""")))
        assertFalse(idle.getBoolean("playing"))
    }

    @Test
    fun `AgentOrchestrator short-circuits media_control play but runs second round for now_playing`() = runTest {
        assertTrue("media_control" in AgentOrchestrator.SHORT_CIRCUIT_TOOLS)
        val toolsMock = mockk<AgentTools>(relaxed = true)

        coEvery { toolsMock.execute(match { it.name == "media_control" }, any()) } returns """{"ok":true}"""
        val playBackend = FakeBackend(ArrayDeque(listOf(
            Result.success(AgentReply(null, listOf(AgentToolCall("c1", "media_control", """{"action":"play"}""")))),
        )))
        val playRes = orchestrator(playBackend, toolsMock).ask("включи музыку") as AgentResult.Answer
        assertEquals(1, playBackend.requests.size)
        assertEquals(listOf(AgentToolOutcome("media_control", true)), playRes.tools)

        coEvery { toolsMock.execute(match { it.name == "media_control" }, any()) } returns
            """{"playing":true,"title":"Группа крови","artist":"Кино"}"""
        val npBackend = FakeBackend(ArrayDeque(listOf(
            Result.success(AgentReply(null, listOf(AgentToolCall("c2", "media_control", """{"action":"now_playing"}""")))),
            Result.success(AgentReply("Сейчас играет Группа крови.", emptyList())),
        )))
        val npRes = orchestrator(npBackend, toolsMock).ask("что играет") as AgentResult.Answer
        assertEquals(2, npBackend.requests.size)
        assertEquals("Сейчас играет Группа крови.", npRes.text)
    }

    @Test
    fun `get_vehicle_state projects charging fields, front_trunk open, and psi pressure unit`() = runTest {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(
            soc = 62, tirePressFL = 250, tirePressFR = 248, tirePressRL = 252, tirePressRR = 250,
        ).copy(
            chargingStatus = 2,
            batteryPowerW = -45000.0,
            hvVoltage = 412,
            hvCurrent = -109.1,
            batteryRemainKwh = 48.2,
            frontTrunk = 1,
        )
        coEvery { settingsRepository.getTyrePressureUnit() } returns TyrePressureUnit.Unit.PSI
        coEvery { battery.cached() } returns BatteryState(62f, 99f, null, null, autoserviceAvailable = true)
        coEvery { range.estimateDetailed(any(), any(), any()) } returns null

        val out = JSONObject(newTools().execute(AgentToolCall("1", "get_vehicle_state", "{}")))
        assertTrue(out.has("charging_status"))
        assertEquals(45.0, out.getDouble("charging_power_kw"), 0.01)
        assertEquals(412.0, out.getDouble("hv_voltage"), 0.01)
        assertEquals(-109.1, out.getDouble("hv_current"), 0.01)
        assertEquals(48.2, out.getDouble("battery_remain_kwh"), 0.01)
        assertEquals("open", out.getString("front_trunk"))
        assertEquals(250, out.getInt("tire_press_fl_kpa"))
        assertEquals("psi", out.getString("tire_pressure_unit"))
        assertEquals(36.26, out.getDouble("tire_fl"), 0.5)
        assertTrue(out.has("tire_fr") && out.has("tire_rl") && out.has("tire_rr"))
    }

    @Test
    fun `get_vehicle_state projects closed front_trunk, bar pressure unit, and hybrid fuel_total_l`() = runTest {
        val t = newTools().also {
            it.injectVehicleKind(mockk { every { kind } returns MutableStateFlow(VehicleKind.HYBRID) })
        }
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(
            soc = 55, tirePressFL = 250, tirePressFR = 250, tirePressRL = 250, tirePressRR = 250,
        ).copy(frontTrunk = 2, fuelPercent = 70, fuelRangeKm = 500, evRangeKm = 50, fuelTotalL = 123.4)
        coEvery { settingsRepository.getTyrePressureUnit() } returns TyrePressureUnit.Unit.BAR
        coEvery { battery.cached() } returns BatteryState(55f, 99f, null, null, autoserviceAvailable = true)

        val out = JSONObject(t.execute(AgentToolCall("1", "get_vehicle_state", "{}")))
        assertEquals("closed", out.getString("front_trunk"))
        assertEquals(123.4, out.getDouble("fuel_total_l"), 0.01)
        assertEquals("bar", out.getString("tire_pressure_unit"))
        assertEquals(2.5, out.getDouble("tire_fl"), 0.05)
    }

    @Test
    fun `get_car_health returns all sections and guarantees zero write paths`() = runTest {
        setupCarHealthFixture()
        val out = JSONObject(newTools().execute(AgentToolCall("1", "get_car_health", "{}")))

        for (key in listOf("maintenance", "dtc", "tpms", "battery", "motors", "air")) {
            assertTrue("missing section $key", out.has(key))
        }
        val bat = out.getJSONObject("battery")
        assertTrue(bat.has("days_since_full_charge"))
        assertTrue(bat.has("days_since_calibration"))
        assertTrue(bat.toString().contains("2400"))

        coVerify(exactly = 0) { dispatcher.dispatch(any(), any()) }
        verify(exactly = 0) { dtcScanRepository.start() }
        verify(exactly = 0) { dtcScanRepository.startErase(any()) }
        verify(exactly = 0) { tpmsRepository.onWindowOpened() }
        verify(exactly = 0) { tpmsRepository.write(any(), any(), any(), any()) }
        verify(exactly = 0) { tpmsRepository.undoLastWrite(any()) }
        verify(exactly = 0) { tpmsRepository.probe() }
    }

    @Test
    fun `get_car_health omits rear motor temps when rearMotorPresentProvider is false`() = runTest {
        setupCarHealthFixture()
        val t = newTools().also { it.rearMotorPresentProvider = { false } }
        val out = JSONObject(t.execute(AgentToolCall("1", "get_car_health", "{}")))
        val motors = out.getJSONObject("motors")
        assertTrue(motors.keys().asSequence().none { it.contains("rear", ignoreCase = true) })
        assertTrue(motors.toString().contains("45"))
    }

    @Test
    fun `get_car_health battery section skips on-demand pm25Reader`() = runTest {
        setupCarHealthFixture()
        val out = JSONObject(newTools().execute(AgentToolCall("1", "get_car_health", """{"section":"battery"}""")))
        assertTrue(out.has("battery"))
        assertFalse(out.has("air"))
        coVerify(exactly = 0) { pm25Reader.read() }
    }

    @Test
    fun `query_trips recent mode returns recent trips with hybrid fuel fields`() = runTest {
        coEvery { tripDao.getRecent(2) } returns flowOf(listOf(
            TripEntity(
                id = 1L, startTs = NOW_MS - 7_200_000L, endTs = NOW_MS - 3_600_000L,
                distanceKm = 24.5, kwhConsumed = 4.2, cost = 1.5, fuelLiters = 1.8, fuelCost = 4.3,
            ),
            TripEntity(
                id = 2L, startTs = NOW_MS - 3_600_000L, endTs = NOW_MS - 1_800_000L,
                distanceKm = 10.0, kwhConsumed = 1.8, cost = 0.6,
            ),
        ))
        val out = JSONObject(newTools().execute(AgentToolCall("1", "query_trips", """{"mode":"recent","limit":2}""")))
        val trips = out.getJSONArray("trips")
        assertEquals(2, trips.length())
        val first = trips.getJSONObject(0)
        assertEquals(24.5, first.getDouble("distance_km"), 0.01)
        assertEquals(4.2, first.getDouble("energy_kwh"), 0.01)
        assertEquals(1.5, first.getDouble("cost"), 0.01)
        assertEquals(1.8, first.getDouble("fuel_liters"), 0.01)
        assertEquals(4.3, first.getDouble("fuel_cost"), 0.01)
    }

    @Test
    fun `query_trips counters mode returns trip1 and trip2`() = runTest {
        every { tripCounterResets.state(1) } returns MutableStateFlow(
            TripResetState(resetTs = NOW_MS - 7 * DAY_MS, corrKm = 0.0, corrKwh = 0.0, corrMs = 0L),
        )
        every { tripCounterResets.state(2) } returns MutableStateFlow(
            TripResetState(resetTs = NOW_MS - DAY_MS, corrKm = 0.0, corrKwh = 0.0, corrMs = 0L),
        )
        every { tripDao.observeCounterStats(any(), any()) } returns flowOf(
            TripCounterStats(
                totalKm = 120.0, totalKwh = 21.6, totalCost = 10.8, drivingKwh = 20.0, idleKwh = 1.6,
                tripCount = 4, drivingMs = 7_200_000L, straddlingKm = 0.0, straddlingKwh = 0.0,
                straddlingMs = 0L, straddlingTripCount = 0, landedSessionKm = 0.0,
                landedSessionKwh = 0.0, landedSessionMs = 0L,
            ),
        )
        val out = JSONObject(newTools().execute(AgentToolCall("1", "query_trips", """{"mode":"counters"}""")))
        assertTrue(out.getJSONObject("trip1").length() > 0)
        assertTrue(out.getJSONObject("trip2").length() > 0)
    }

    @Test
    fun `query_trips tariffs mode returns active tariff period and currency`() = runTest {
        coEvery { tariffPeriodDao.getAllAsc() } returns listOf(
            TariffPeriodEntity(startTs = 100L, homeRate = 0.35, dcRate = 0.95, fuelPricePerLiter = 2.45),
        )
        coEvery { settingsRepository.getCurrency() } returns SettingsRepository.Currency("BYN", "Br")

        val out = JSONObject(newTools().execute(AgentToolCall("1", "query_trips", """{"mode":"tariffs"}""")))
        assertEquals(0.35, out.getDouble("ac_tariff"), 0.001)
        assertEquals(0.95, out.getDouble("dc_tariff"), 0.001)
        assertEquals(2.45, out.getDouble("fuel_price"), 0.001)
        assertTrue(out.getString("currency") in setOf("Br", "BYN"))
    }

    @Test
    fun `get_stats_summary includes local InsightsManager headline and findings`() = runTest {
        coEvery { insightsManager.dynamicsFor(7) } returns listOf(
            DynamicMetric("Расход", "18.0 кВтч/100", "19.0", -5.3, "good", kind = "consumption"),
        )
        coEvery { insightsManager.getDisplayInsight(7) } returns InsightData(
            title = "Неделя экономичная",
            summary = "Расход снизился",
            dynamics = emptyList(),
            insights = listOf("Рекуперация выросла на 12%"),
            tone = "good",
        )
        val out = JSONObject(newTools().execute(AgentToolCall("1", "get_stats_summary", """{"period":"week"}""")))
        assertTrue(out.has("insight"))
        assertTrue(out.toString().contains("Неделя экономичная"))
        assertTrue(out.toString().contains("Рекуперация выросла на 12%"))
    }

    @Test
    fun `list_automations adds last_run from RuleLogDao`() = runTest {
        every { ruleLogDao.getLastPerRule() } returns flowOf(listOf(
            RuleLogEntity(
                id = 10L, ruleId = 1L, ruleName = "Ночной режим",
                triggeredAt = NOW_MS - 60_000L, triggersSnapshot = "SOC < 20",
                actionsResult = "Окна закрыты: ok", success = true,
            ),
        ))
        coEvery { ruleDao.getAllList() } returns listOf(
            RuleEntity(id = 1L, name = "Ночной режим", enabled = true, triggers = "[]", actions = "[]"),
            RuleEntity(id = 2L, name = "Утро", enabled = true, triggers = "[]", actions = "[]"),
        )
        val out = JSONObject(newTools().execute(AgentToolCall("1", "list_automations", "{}")))
        val arr = out.getJSONArray("automations")
        assertEquals(2, arr.length())
        val first = arr.getJSONObject(0)
        val lastRun = first.getJSONObject("last_run")
        assertTrue(lastRun.has("at"))
        assertTrue(lastRun.has("outcome"))
        assertTrue(lastRun.has("reason"))
        assertFalse(arr.getJSONObject(1).has("last_run"))
    }

    @Test
    fun `headunit_control set_theme switches ThemeModeController and rejects invalid theme`() = runTest {
        val t = newTools()
        val okOut = JSONObject(t.execute(AgentToolCall("1", "headunit_control", """{"action":"set_theme","theme":"light"}""")))
        assertTrue(okOut.getBoolean("ok"))
        assertEquals("light", okOut.getString("theme"))
        verify(exactly = 1) { themeController.setMode(ThemeMode.LIGHT) }

        val badOut = JSONObject(t.execute(AgentToolCall("2", "headunit_control", """{"action":"set_theme","theme":"neon"}""")))
        assertTrue(badOut.has("error"))
        verify(exactly = 0) { themeController.setMode(match { it != ThemeMode.LIGHT }) }
    }

    @Test
    fun `get_app_status with include_hu_load returns services and top 3 head_unit processes with zero writes`() = runTest {
        coEvery { headUnitMonitor.pollSnapshot(any()) } returns HuMetricsSnapshot(
            source = HuMonitorSource.HELPER_DAEMON,
            cpuPercent = 34,
            cpuTempC = 51.5,
            memTotalMb = 12_000,
            memUsedMb = 4_200,
            memAvailableMb = 7_800,
            appPssMb = 180,
            thermalStatus = 0,
            topProcesses = listOf(
                HuProcessInfo(10, "p1", 12.0, 200, "App 1"),
                HuProcessInfo(11, "p2", 8.0, 150, "App 2"),
                HuProcessInfo(12, "p3", 4.0, 100, "App 3"),
                HuProcessInfo(13, "p4", 1.0, 50, "App 4"),
            ),
            updatedAtMs = NOW_MS,
        )
        val out = JSONObject(newTools().execute(AgentToolCall("1", "get_app_status", """{"include_hu_load":true}""")))
        val services = out.getJSONObject("services")
        for (srv in listOf("tracking", "vehicle_data", "adb", "autostart", "widget", "a11y", "notifications")) {
            assertTrue("missing service $srv", services.has(srv))
        }
        val hu = out.getJSONObject("head_unit")
        assertTrue(hu.has("source"))
        assertEquals(34, hu.getInt("cpu_percent"))
        assertEquals(51.5, hu.getDouble("cpu_temp_c"), 0.01)
        assertEquals(4_200, hu.getInt("mem_used_mb"))
        assertEquals(12_000, hu.getInt("mem_total_mb"))
        assertEquals(35, hu.getInt("mem_used_percent"))
        assertEquals(3, hu.getJSONArray("top_processes").length())
        coVerify(exactly = 0) { dispatcher.dispatch(any(), any()) }
    }

    @Test
    fun `get_app_status default omits head_unit and skips headUnitMonitor`() = runTest {
        val out = JSONObject(newTools().execute(AgentToolCall("1", "get_app_status", "{}")))
        assertTrue(out.has("services"))
        assertFalse(out.has("head_unit"))
        coVerify(exactly = 0) { headUnitMonitor.pollSnapshot(any()) }
        coVerify(exactly = 0) { dispatcher.dispatch(any(), any()) }
    }

    @Test
    fun `search_app_help returns guide hits, optional changelog_hits, and rejects empty query`() = runTest {
        coEvery { inAppDocs.searchHelp("HUD", any(), any()) } returns listOf(
            GuideSearchHit("hud", "Проекция HUD", "Настройка HUD на лобовое стекло", 12),
        )
        coEvery { inAppDocs.loadChangelog(any()) } returns ChangelogDoc(
            lang = DocLanguage.RU,
            releases = listOf(
                ChangelogRelease(
                    version = "5.0.0",
                    date = "2026-12-09",
                    groups = listOf(ChangelogGroup(ChangelogGroupKind.ADDED, "Новое", listOf("Улучшен поиск HUD"))),
                ),
            ),
        )
        val t = newTools()
        val out = JSONObject(t.execute(AgentToolCall("1", "search_app_help", """{"query":"HUD","include_changelog":true}""")))
        assertEquals(1, out.getJSONArray("hits").length())
        assertTrue(out.getJSONArray("changelog_hits").length() >= 1)

        val emptyOut = JSONObject(t.execute(AgentToolCall("2", "search_app_help", """{"query":"   "}""")))
        assertTrue(emptyOut.has("error"))
    }

    private companion object {
        const val NOW_MS = 1_000_000_000_000L
        const val DAY_MS = 86_400_000L
    }
}
