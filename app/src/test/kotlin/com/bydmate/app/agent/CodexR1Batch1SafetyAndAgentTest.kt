package com.bydmate.app.agent

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.ActionDispatcher.BlockReason
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.automation.testDispatcher
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity
import com.bydmate.app.data.nativestack.SharedPrefsMotorPresenceStore
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.VehicleApi
import com.bydmate.app.domain.battery.BatteryState
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.util.AppStrings
import com.bydmate.app.voice.AgentIdentity
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.DriverPreferenceResolver
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceGate
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

/**
 * Codex Round 1 Batch 1 RED tests:
 * R1-02 (rear trunk fresh Park + fresh speed), R1-03 (set_screen/headunit_control fail-closed fresh speed),
 * R1-28 (forget_fact all=true single-round termination), R1-29 (frozen DayMemory + date across session),
 * R1-30 (UTF-8 byte compaction <= 320 bytes + prefix stability), R1-31 (DriverPreferenceResolver explicit level),
 * R1-32 (confirmDangerous + dispatchJson localization + trusted zh BlockReason),
 * R1-33 (charging_power_kw only on active charging with negative batteryPowerW),
 * R1-34 (get_car_health motors honors frontMotorPresent and rearMotorPresent),
 * R1-35 (query_trips tariffs ignores future startTs > nowMs),
 * R1-36 (hybridDashboardRange 0/0 preserved and partial telemetry omits total_range_km),
 * Read 2 #2 (askDetached omits saved places and enabled automations from CarPassport).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@Suppress("LargeClass", "TooManyFunctions")
class CodexR1Batch1SafetyAndAgentTest {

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

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val gate = mockk<VoiceGate>(relaxed = true).also { every { it.snapshotAgeMs() } returns null }
    private val battery = mockk<BatteryStateRepository>(relaxed = true)
    private val range = mockk<RangeCalculator>(relaxed = true)
    private val tripDao = mockk<TripDao>(relaxed = true)
    private val chargeDao = mockk<ChargeDao>(relaxed = true)
    private val dispatcherMock = mockk<ActionDispatcher>(relaxed = true)
        .also { every { it.willOpenPinned(any()) } returns null }
    private val ruleDao = mockk<RuleDao>(relaxed = true)
    private val engine = mockk<AutomationEngine>(relaxed = true)
    private val places = mockk<PlaceRepository>(relaxed = true)
    private val weather = mockk<WeatherClient>(relaxed = true)
    private val exa = mockk<ExaSearchClient>(relaxed = true)
    private val openRouterClient = mockk<OpenRouterClient>(relaxed = true)
    private val settingsRepository = mockk<SettingsRepository>(relaxed = true)
    private val tariffPeriodDao = mockk<TariffPeriodDao>(relaxed = true)

    @Before
    @After
    fun resetPrefs() {
        LocalePreferences(app).setLanguage("ru")
        app.getSharedPreferences("voice", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(SharedPrefsMotorPresenceStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun newTools(kind: VehicleKind? = null): AgentTools = agentTools(
        gate = gate,
        batteryStateRepository = battery,
        rangeCalculator = range,
        tripDao = tripDao,
        chargeDao = chargeDao,
        actionDispatcher = dispatcherMock,
        ruleDao = ruleDao,
        automationEngine = engine,
        placeRepository = places,
        weatherClient = weather,
        exaSearchClient = exa,
        openRouterClient = openRouterClient,
        settingsRepository = settingsRepository,
        context = app,
    ).also { t ->
        t.nowMs = { NOW_MS }
        t.injectTripExtras(mockk(relaxed = true), tariffPeriodDao)
        if (kind != null) {
            t.injectVehicleKind(mockk { every { this@mockk.kind } returns MutableStateFlow(kind) })
        }
    }

    private fun setVoiceLanguage(language: VoiceLanguage) {
        app.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().putString(VoiceLanguage.PREF_KEY, language.code).commit()
    }

    private fun localAt(hour: Int, minute: Int, second: Int = 0, dayOffset: Int = 0): Long =
        Calendar.getInstance().apply {
            set(2026, Calendar.SEPTEMBER, 14, hour, minute, second)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, dayOffset)
        }.timeInMillis

    private fun String.hasCyrillic(): Boolean = any { it in '\u0400'..'\u04FF' }
    private fun String.hasCjk(): Boolean = any { it in '\u4E00'..'\u9FFF' }

    // ── R1-02: Rear trunk fail-closed fresh Park + fresh speed ───────────────

    @Test
    fun `R1-02 pure rearTrunkGateBlockReason fails closed when gear is null or non-Park`() {
        assertEquals(
            BlockReason.RearTrunkNotParked,
            ActionDispatcher.rearTrunkGateBlockReason("开后备箱", speed = 0, gear = null),
        )
        assertEquals(
            BlockReason.RearTrunkNotParked,
            ActionDispatcher.rearTrunkGateBlockReason("开后备箱", speed = 0, gear = 4),
        )
        assertNull(ActionDispatcher.rearTrunkGateBlockReason("开后备箱", speed = 0, gear = 1))
        assertNull(ActionDispatcher.rearTrunkGateBlockReason("关后备箱", speed = 0, gear = null))
        assertNull(ActionDispatcher.rearTrunkGateBlockReason("关后备箱", speed = 0, gear = 4))
    }

    @Test
    fun `R1-02 gateCommand and dispatch require fresh speed 0 and fresh gear Park ignoring stale snapshot`() = runTest {
        val vehicleApi = mockk<VehicleApi>(relaxed = true)
        coEvery { vehicleApi.dispatch(any()) } returns Result.success(Unit)
        val realDispatcher = testDispatcher(
            vehicleApi = vehicleApi,
            context = app,
            appStrings = AppStrings(app),
        )
        val staleParked = AgentToolsReadTest.snapshot(speed = 0, gear = 1)
        realDispatcher.liveSnapshot = { staleParked }
        realDispatcher.readSpeedNow = { 0 }

        realDispatcher.readGearNow = { null }
        assertEquals(BlockReason.RearTrunkNotParked, realDispatcher.gateCommand("开后备箱"))
        val nullGearRes = realDispatcher.dispatch(ActionDef("开后备箱", "", kind = "param"), staleParked)
        assertFalse(nullGearRes.success)
        assertEquals("park_required", nullGearRes.errorCode)

        realDispatcher.readGearNow = { 4 }
        assertEquals(BlockReason.RearTrunkNotParked, realDispatcher.gateCommand("开后备箱"))
        val driveGearRes = realDispatcher.dispatch(ActionDef("开后备箱", "", kind = "param"), staleParked)
        assertFalse(driveGearRes.success)
        assertEquals("park_required", driveGearRes.errorCode)
        coVerify(exactly = 0) { vehicleApi.dispatch(any()) }

        realDispatcher.readGearNow = { 1 }
        assertNull(realDispatcher.gateCommand("开后备箱"))
        val parkedRes = realDispatcher.dispatch(ActionDef("开后备箱", "", kind = "param"), staleParked)
        assertTrue(parkedRes.success)
        coVerify(exactly = 1) { vehicleApi.dispatch("开后备箱") }
    }

    // ── R1-03: set_screen & headunit_control(screen, on=false) fresh speed ───

    @Test
    fun `R1-03 set_screen and headunit_control screen off fail closed on unknown or moving fresh speed`() = runTest {
        coEvery { dispatcherMock.dispatch(any(), any()) } returns DispatchResult(true)
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 0)
        val t = newTools()

        for ((toolName, offArgs, onArgs) in listOf(
            Triple("set_screen", """{"on":false}""", """{"on":true}"""),
            Triple("headunit_control", """{"action":"screen","on":false}""", """{"action":"screen","on":true}"""),
        )) {
            clearMocks(dispatcherMock, answers = false)
            coEvery { dispatcherMock.dispatch(any(), any()) } returns DispatchResult(true)
            every { dispatcherMock.willOpenPinned(any()) } returns null

            coEvery { dispatcherMock.readFreshSpeed() } returns null
            val unknownOut = JSONObject(t.execute(AgentToolCall("1", toolName, offArgs)))
            assertFalse("$toolName off with null fresh speed must fail: $unknownOut", unknownOut.optBoolean("ok", true))
            assertEquals("speed_unknown", unknownOut.optString("code"))
            coVerify(exactly = 0) { dispatcherMock.dispatch(any(), any()) }

            coEvery { dispatcherMock.readFreshSpeed() } returns 40
            val movingOut = JSONObject(t.execute(AgentToolCall("2", toolName, offArgs)))
            assertFalse("$toolName off at 40 must fail: $movingOut", movingOut.optBoolean("ok", true))
            assertEquals("moving_blocked", movingOut.optString("code"))
            coVerify(exactly = 0) { dispatcherMock.dispatch(any(), any()) }

            coEvery { dispatcherMock.readFreshSpeed() } returns 0
            val stoppedOut = JSONObject(t.execute(AgentToolCall("3", toolName, offArgs)))
            assertTrue("$toolName off at 0 must succeed: $stoppedOut", stoppedOut.getBoolean("ok"))
            coVerify(exactly = 1) { dispatcherMock.dispatch(match { it.kind == "screen" && it.payload == "0" }, any()) }

            coEvery { dispatcherMock.readFreshSpeed() } returns 80
            val movingOnOut = JSONObject(t.execute(AgentToolCall("4", toolName, onArgs)))
            assertTrue("$toolName on at 80 must succeed: $movingOnOut", movingOnOut.getBoolean("ok"))

            coEvery { dispatcherMock.readFreshSpeed() } returns null
            val unknownOnOut = JSONObject(t.execute(AgentToolCall("5", toolName, onArgs)))
            assertTrue("$toolName on with null speed must succeed: $unknownOnOut", unknownOnOut.getBoolean("ok"))
            coVerify(exactly = 2) { dispatcherMock.dispatch(match { it.kind == "screen" && it.payload == "1" }, any()) }
        }
    }

    // ── R1-28: forget_fact(all=true) terminates immediately with 1 LLM round ─

    @Test
    fun `R1-28 forget_fact all=true terminates turn immediately without 2nd LLM round in RU and EN`() = runTest {
        coEvery { settingsRepository.isAgentEnabled() } returns true
        for (lang in listOf(VoiceLanguage.RU, VoiceLanguage.EN)) {
            val driver = DriverMemory(prefs = null).apply { remember("Водителя зовут Андрей") }
            val day = DayMemory(prefs = null).apply { record("какой заряд?", "80%", NOW_MS - 60_000L) }
            val tools = newTools().apply {
                injectDriverMemory(driver)
                injectDayMemory(day)
            }
            val backend = spyk(FakeBackend(ArrayDeque(listOf(
                Result.success(AgentReply(null, listOf(AgentToolCall("c1", "forget_fact", """{"all":true}""")))),
            ))))
            val orch = AgentOrchestrator(
                backend = backend,
                tools = tools,
                settingsRepository = settingsRepository,
                identity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = lang) },
                memoryBlock = { driver.promptBlock() },
                dayMemory = day,
            ).also { it.nowMs = { NOW_MS } }

            val res = orch.ask(if (lang == VoiceLanguage.EN) "forget everything" else "забудь всё")
            assertTrue("expected Answer for $lang, got $res", res is AgentResult.Answer)
            val answer = (res as AgentResult.Answer).text
            assertTrue("$lang answer blank", answer.isNotBlank())
            if (lang == VoiceLanguage.EN) {
                assertFalse("EN answer leaked Cyrillic: $answer", answer.hasCyrillic())
            }
            assertTrue(driver.facts().isEmpty())
            assertTrue(day.facts().isEmpty())
            coVerify(exactly = 1) { backend.chat(any(), any(), any()) }
        }
    }

    // ── R1-29: Frozen DayMemory block + date across a session ────────────────

    @Test
    fun `R1-29 System 0 and System 1 stay byte-identical across turns even on DayMemory eviction and midnight`() = runTest {
        coEvery { settingsRepository.isAgentEnabled() } returns true
        val day = DayMemory(prefs = null)
        day.record("Q1", "A1", localAt(23, 10))
        day.record("Q2", "A2", localAt(23, 20))
        day.record("Q3", "A3", localAt(23, 30))
        day.record("Q4", "A4", localAt(23, 40))

        var clock = localAt(23, 57, second = 0, dayOffset = 0)
        val backend = FakeBackend(ArrayDeque(listOf(
            Result.success(AgentReply("A5", emptyList())),
            Result.success(AgentReply("A6", emptyList())),
            Result.success(AgentReply("A7", emptyList())),
        )))
        val toolsMock = mockk<AgentTools>(relaxed = true).also { coEvery { it.schemas() } returns JSONArray() }
        val orch = AgentOrchestrator(
            backend = backend,
            tools = toolsMock,
            settingsRepository = settingsRepository,
            dayMemory = day,
        ).also { it.nowMs = { clock } }

        orch.ask("Q5")
        clock = localAt(23, 58, second = 30, dayOffset = 0)
        orch.ask("Q6")
        assertFalse("Q1 expected evicted from DayMemory cap 5", day.facts().any { it.question == "Q1" })

        clock = localAt(0, 0, second = 30, dayOffset = 1)
        orch.ask("Q7")

        assertEquals(3, backend.requests.size)
        val sys0Turn1 = (backend.requests[0][0] as AgentMessage.System).content
        val sys0Turn2 = (backend.requests[1][0] as AgentMessage.System).content
        val sys0Turn3 = (backend.requests[2][0] as AgentMessage.System).content
        assertEquals(sys0Turn1, sys0Turn2)
        assertEquals(sys0Turn1, sys0Turn3)

        val sys1Turn1 = (backend.requests[0][1] as AgentMessage.System).content
        val sys1Turn2 = (backend.requests[1][1] as AgentMessage.System).content
        val sys1Turn3 = (backend.requests[2][1] as AgentMessage.System).content
        assertTrue(sys1Turn1.contains("Q1"))
        assertTrue(sys1Turn1.contains("Q4"))
        assertEquals(sys1Turn1, sys1Turn2)
        assertEquals(sys1Turn1, sys1Turn3)
    }

    // ── R1-30: Tool compaction <= 320 UTF-8 bytes & prefix stability ─────────

    @Test
    fun `R1-30 compacted Cyrillic tool result fits 320 UTF-8 bytes and stays byte-identical on later turns`() = runTest {
        coEvery { settingsRepository.isAgentEnabled() } returns true
        val largeCyrillicJson = """{"stations":[{"name":"${"Ж".repeat(600)}"}]}"""
        assertTrue(largeCyrillicJson.toByteArray(Charsets.UTF_8).size > 1000)

        val toolsMock = mockk<AgentTools>(relaxed = true)
        coEvery { toolsMock.schemas() } returns JSONArray()
        coEvery { toolsMock.execute(any(), any()) } returns largeCyrillicJson
        val backend = FakeBackend(ArrayDeque(listOf(
            Result.success(AgentReply(null, listOf(AgentToolCall("c1", "find_chargers", "{}")))),
            Result.success(AgentReply("Нашёл станцию.", emptyList())),
            Result.success(AgentReply("Второй ответ.", emptyList())),
            Result.success(AgentReply("Третий ответ.", emptyList())),
            Result.success(AgentReply("Четвёртый ответ.", emptyList())),
            Result.success(AgentReply("Пятый ответ.", emptyList())),
        )))
        val orch = AgentOrchestrator(backend, toolsMock, settingsRepository).also { it.nowMs = { NOW_MS } }

        orch.ask("найди зарядки")
        orch.ask("подробнее")
        orch.ask("ещё детали")
        orch.ask("другой вопрос")
        val turn4Tool = backend.requests.last().filterIsInstance<AgentMessage.Tool>().single().content
        val turn4Bytes = turn4Tool.toByteArray(Charsets.UTF_8).size
        assertTrue("compacted tool output $turn4Bytes bytes > 320: $turn4Tool", turn4Bytes <= 320)
        assertTrue(turn4Tool.contains("\"compacted\":true"))

        orch.ask("ещё вопрос")
        val turn5Tool = backend.requests.last().filterIsInstance<AgentMessage.Tool>().single().content
        assertEquals(turn4Tool, turn5Tool)
    }

    // ── R1-31: DriverPreferenceResolver preserves explicit seat heating level ─

    @Test
    fun `R1-31 DriverPreferenceResolver applies seat_pref only when transcript gives no explicit level`() {
        val memory = DriverMemory(prefs = null).apply {
            remember("подогрев 3", slot = DriverMemory.Slot.SEAT_PREF)
        }
        assertEquals(
            "主驾座椅加热3档",
            DriverPreferenceResolver.applyToOfflineCommand("主驾座椅加热1档", memory, transcript = "включи подогрев сиденья"),
        )
        assertEquals(
            "主驾座椅加热1档",
            DriverPreferenceResolver.applyToOfflineCommand("主驾座椅加热1档", memory, transcript = "включи подогрев сиденья на 1"),
        )
        assertEquals(
            "主驾座椅加热1档",
            DriverPreferenceResolver.applyToOfflineCommand("主驾座椅加热1档", memory, transcript = "подогрев сиденья первый уровень"),
        )
        assertEquals(
            "主驾座椅加热1档",
            DriverPreferenceResolver.applyToOfflineCommand("主驾座椅加热1档", memory, transcript = "seat heat level 1"),
        )
    }

    // ── R1-32: confirmDangerous + dispatchJson localization + trusted zh ─────

    @Test
    fun `R1-32 confirmDangerous localizes title summary and status to VoiceLanguage ES and EN`() = runTest {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 0, gear = 1)
        LocalePreferences(app).setLanguage("ru")

        for (lang in listOf(VoiceLanguage.ES, VoiceLanguage.EN)) {
            setVoiceLanguage(lang)
            for (cmd in listOf("front_trunk_open", "trunk_open", "doors_unlock")) {
                var capturedTitle: String? = null
                var capturedSummary: String? = null
                val t = newTools().also {
                    it.confirmGate = { _, title, summary, _, _ ->
                        capturedTitle = title
                        capturedSummary = summary
                        true
                    }
                }
                val out = JSONObject(t.execute(AgentToolCall("1", "vehicle_control", """{"command":"$cmd"}""")))
                assertTrue("$lang $cmd ok=true expected: $out", out.optBoolean("ok"))
                val title = capturedTitle.orEmpty()
                val summary = capturedSummary.orEmpty()
                val status = out.optString("status")
                assertTrue("$lang $cmd title blank", title.isNotBlank())
                assertTrue("$lang $cmd summary blank", summary.isNotBlank())
                assertTrue("$lang $cmd status blank", status.isNotBlank())
                assertFalse("$lang $cmd title leaked Cyrillic: $title", title.hasCyrillic())
                assertFalse("$lang $cmd summary leaked Cyrillic: $summary", summary.hasCyrillic())
                assertFalse("$lang $cmd status leaked Cyrillic: $status", status.hasCyrillic())
                assertFalse("$lang $cmd summary leaked CJK: $summary", summary.hasCjk())

                val deniedTools = newTools().also { it.confirmGate = { _, _, _, _, _ -> false } }
                val deniedOut = JSONObject(deniedTools.execute(AgentToolCall("2", "vehicle_control", """{"command":"$cmd"}""")))
                assertFalse(deniedOut.optBoolean("ok", true))
                val deniedErr = deniedOut.optString("error")
                assertTrue("$lang $cmd denied error blank", deniedErr.isNotBlank())
                assertFalse("$lang $cmd denied error leaked Cyrillic: $deniedErr", deniedErr.hasCyrillic())
            }
        }
    }

    @Test
    fun `R1-32 dispatchJson localizes fallback in EN and preserves trusted zh BlockReason`() = runTest {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 0)
        setVoiceLanguage(VoiceLanguage.EN)
        val t = newTools()

        for (rawErr in listOf("执行失败", "java.io.IOException: broken")) {
            coEvery { dispatcherMock.dispatch(any(), any()) } returns DispatchResult(false, rawErr)
            val out = JSONObject(t.execute(AgentToolCall("1", "vehicle_control", """{"command":"windows_close_all"}""")))
            assertFalse(out.optBoolean("ok", true))
            val err = out.getString("error")
            assertTrue(err.isNotBlank())
            assertFalse("EN fallback leaked Cyrillic: $err", err.hasCyrillic())
            assertFalse("EN fallback leaked CJK: $err", err.hasCjk())
            assertFalse("EN fallback leaked exception: $err", err.contains("IOException"))
            assertTrue(out.optString("code").isNotBlank())
        }

        LocalePreferences(app).setLanguage("zh")
        val zhReason = BlockReason.RearTrunkNotParked.toText(app)
        assertTrue("expected Chinese BlockReason string, got: $zhReason", zhReason.hasCjk())
        coEvery { dispatcherMock.dispatch(any(), any()) } returns
            DispatchResult(false, zhReason, errorCode = BlockReason.RearTrunkNotParked.errorCode)
        val zhOut = JSONObject(t.execute(AgentToolCall("2", "vehicle_control", """{"command":"windows_close_all"}""")))
        assertEquals(zhReason, zhOut.getString("error"))
        assertEquals(BlockReason.RearTrunkNotParked.errorCode, zhOut.getString("code"))
    }

    // ── R1-33: charging_power_kw emitted only on active charge & negative W ──

    @Test
    fun `R1-33 charging_power_kw emitted only when chargingStatus is 2 and batteryPowerW is negative`() = runTest {
        coEvery { battery.cached() } returns BatteryState(60f, 99f, null, null, autoserviceAvailable = true)
        val t = newTools()

        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 60).copy(
            chargingStatus = 1,
            batteryPowerW = 2500.0,
        )
        val pluggedHvac = JSONObject(t.execute(AgentToolCall("1", "get_vehicle_state", "{}")))
        assertFalse(pluggedHvac.has("charging_power_kw"))

        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 60).copy(
            chargingStatus = 2,
            batteryPowerW = 1500.0,
        )
        val positiveDraw = JSONObject(t.execute(AgentToolCall("2", "get_vehicle_state", "{}")))
        assertFalse(positiveDraw.has("charging_power_kw"))

        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 60).copy(
            chargingStatus = 2,
            batteryPowerW = -11200.0,
        )
        val activeCharge = JSONObject(t.execute(AgentToolCall("3", "get_vehicle_state", "{}")))
        assertEquals(11.2, activeCharge.getDouble("charging_power_kw"), 0.01)
    }

    // ── R1-34: get_car_health(section=motors) honors front & rear presence ───

    @Test
    fun `R1-34 get_car_health motors honors both frontMotorPresent and rearMotorPresent`() = runTest {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 70).copy(
            motorTempFront = 45,
            inverterTempFront = 38,
            motorTempRear = 42,
            inverterTempRear = 36,
        )
        val store = SharedPrefsMotorPresenceStore(
            app.getSharedPreferences(SharedPrefsMotorPresenceStore.PREFS_NAME, Context.MODE_PRIVATE),
        )
        val t = newTools().also {
            it.injectCarHealthSources(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        }

        store.save(setOf("front"))
        val rwdMotors = JSONObject(t.execute(AgentToolCall("1", "get_car_health", """{"section":"motors"}""")))
            .getJSONObject("motors")
        assertFalse(rwdMotors.has("front_motor_temp_c"))
        assertFalse(rwdMotors.has("front_inverter_temp_c"))
        assertEquals(42, rwdMotors.getInt("rear_motor_temp_c"))
        assertEquals(36, rwdMotors.getInt("rear_inverter_temp_c"))

        store.save(setOf("rear"))
        val fwdMotors = JSONObject(t.execute(AgentToolCall("2", "get_car_health", """{"section":"motors"}""")))
            .getJSONObject("motors")
        assertEquals(45, fwdMotors.getInt("front_motor_temp_c"))
        assertEquals(38, fwdMotors.getInt("front_inverter_temp_c"))
        assertFalse(fwdMotors.has("rear_motor_temp_c"))
        assertFalse(fwdMotors.has("rear_inverter_temp_c"))
    }

    // ── R1-35: query_trips(mode=tariffs) ignores future tariff periods ───────

    @Test
    fun `R1-35 query_trips tariffs ignores future tariff periods with startTs gt nowMs`() = runTest {
        coEvery { tariffPeriodDao.getAllAsc() } returns listOf(
            TariffPeriodEntity(startTs = NOW_MS - 10 * DAY_MS, homeRate = 0.25, dcRate = 0.80, fuelPricePerLiter = 2.10),
            TariffPeriodEntity(startTs = NOW_MS + 10 * DAY_MS, homeRate = 0.40, dcRate = 1.15, fuelPricePerLiter = 2.65),
        )
        coEvery { settingsRepository.getCurrency() } returns SettingsRepository.Currency("BYN", "Br")

        val out = JSONObject(newTools().execute(AgentToolCall("1", "query_trips", """{"mode":"tariffs"}""")))
        assertEquals(0.25, out.getDouble("ac_tariff"), 0.001)
        assertEquals(0.80, out.getDouble("dc_tariff"), 0.001)
        assertEquals(2.10, out.getDouble("fuel_price"), 0.001)
    }

    // ── R1-36: hybridDashboardRange 0/0 vs partial telemetry ─────────────────

    @Test
    fun `R1-36 hybrid preserves zero ranges and omits total_range_km when one half is missing`() = runTest {
        coEvery { battery.cached() } returns BatteryState(5f, 99f, null, null, autoserviceAvailable = true)
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Орша", lat = 54.508, lon = 30.42, radiusM = 100),
        )
        val t = newTools(VehicleKind.HYBRID).apply { locationProvider = { 53.9 to 27.56 } }

        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 0).copy(
            evRangeKm = 0,
            fuelRangeKm = 0,
        )
        val zeroState = JSONObject(t.execute(AgentToolCall("1", "get_vehicle_state", "{}")))
        assertEquals(0, zeroState.getInt("ev_range_km"))
        assertEquals(0, zeroState.getInt("fuel_range_km"))
        assertEquals(0, zeroState.getInt("total_range_km"))

        val zeroRoute = JSONObject(t.execute(AgentToolCall("2", "range_to_destination", """{"destination":"Орша"}""")))
        assertFalse("0/0 must not be dropped as unknown: $zeroRoute", zeroRoute.has("error"))
        assertEquals(0, zeroRoute.getInt("ev_range_km"))
        assertEquals(0, zeroRoute.getInt("fuel_range_km"))
        assertEquals(0, zeroRoute.getInt("range_km"))
        assertFalse(zeroRoute.getBoolean("enough"))

        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 40).copy(
            evRangeKm = 30,
            fuelRangeKm = null,
        )
        val partialState = JSONObject(t.execute(AgentToolCall("3", "get_vehicle_state", "{}")))
        assertEquals(30, partialState.getInt("ev_range_km"))
        assertFalse(partialState.has("fuel_range_km"))
        assertFalse(
            "partial telemetry must not expose total_range_km: $partialState",
            partialState.has("total_range_km"),
        )

        val partialRoute = JSONObject(t.execute(AgentToolCall("4", "range_to_destination", """{"destination":"Орша"}""")))
        assertFalse("partial telemetry must not claim range_km: $partialRoute", partialRoute.has("range_km"))
        assertFalse(partialRoute.optBoolean("enough", false))
    }

    // ── Read 2 #2: askDetached omits saved places and enabled automations ────

    @Test
    fun `Read2-2 askDetached keeps vehicle passport model kind units but omits places and automations`() = runTest {
        coEvery { settingsRepository.isAgentEnabled() } returns true
        val passport = CarPassportBuilder.build(
            CarPassportInput(
                modelName = "Leopard 3",
                isHybrid = false,
                motorCount = 2,
                missingOptions = listOf("HUD"),
                distanceUnit = "км",
                pressureUnit = "бар",
                currency = "BYN",
                placeNames = listOf("СекретныйДом", "Офис"),
                enabledAutomationNames = listOf("НочнаяОхрана", "УтреннийПрогрев"),
            ),
        )
        val toolsMock = mockk<AgentTools>(relaxed = true).also { coEvery { it.schemas() } returns JSONArray() }
        val backend = FakeBackend(ArrayDeque(listOf(
            Result.success(AgentReply("Интерактивно.", emptyList())),
            Result.success(AgentReply("Автономно.", emptyList())),
        )))
        val orch = AgentOrchestrator(
            backend = backend,
            tools = toolsMock,
            settingsRepository = settingsRepository,
            carPassport = { passport },
        ).also { it.nowMs = { NOW_MS } }

        orch.ask("привет")
        orch.askDetached("утренняя сводка")

        val interactiveSys1 = (backend.requests[0][1] as AgentMessage.System).content
        for (token in listOf("Leopard 3", "EV", "км", "бар", "BYN", "СекретныйДом", "Офис", "НочнаяОхрана", "УтреннийПрогрев")) {
            assertTrue("interactive System[1] missing $token: $interactiveSys1", interactiveSys1.contains(token))
        }

        val detachedSys1 = (backend.requests[1][1] as AgentMessage.System).content
        for (kept in listOf("Leopard 3", "EV", "HUD", "км", "бар", "BYN")) {
            assertTrue("detached System[1] missing $kept: $detachedSys1", detachedSys1.contains(kept))
        }
        for (omitted in listOf("СекретныйДом", "Офис", "НочнаяОхрана", "УтреннийПрогрев")) {
            assertFalse("detached System[1] leaked $omitted: $detachedSys1", detachedSys1.contains(omitted))
        }
    }

    private companion object {
        const val NOW_MS = 1_000_000_000_000L
        const val DAY_MS = 86_400_000L
    }
}
