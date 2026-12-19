package com.bydmate.app.agent

import android.content.Context
import com.bydmate.app.cluster.ClusterMode
import com.bydmate.app.cluster.ClusterVoiceControl
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.domain.battery.BatteryState
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.voice.AgentIdentity
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceGate
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 5B RED tests: structured vehicle_control + RearSeatHeat, lazy automation builder guide,
 * consolidated show_on_map and headunit_control, CarPassport + live micro-tag, and latency speedups.
 */
class Wave5BSchemaAndPassportTest {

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

    private data class StructuredCase(
        val device: String,
        val target: String?,
        val action: String,
        val value: Int?,
        val expected: String,
    )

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
    private val llmConnections = mockk<LlmConnectionResolver>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)

    private fun newTools(actionDispatcher: ActionDispatcher = dispatcher) = agentTools(
        gate = gate,
        batteryStateRepository = battery,
        rangeCalculator = range,
        tripDao = tripDao,
        chargeDao = chargeDao,
        actionDispatcher = actionDispatcher,
        ruleDao = ruleDao,
        automationEngine = engine,
        placeRepository = places,
        weatherClient = weather,
        exaSearchClient = exa,
        openRouterClient = openRouterClient,
        settingsRepository = settingsRepository,
        context = context,
        clusterVoiceControl = clusterVoiceControl,
        llmConnections = llmConnections,
    ).also {
        it.nowMs = { 1_000_000_000_000L }
        it.naviForegroundCheck = { true }
        it.naviVerifyAttempts = 1
        it.naviVerifyIntervalMs = 1L
    }

    private fun orchestrator(
        backend: AgentBackend,
        toolsMock: AgentTools = mockk(relaxed = true),
        carPassport: () -> String? = { null },
        liveVehicleTag: () -> String? = { null },
    ): AgentOrchestrator {
        coEvery { settingsRepository.isAgentEnabled() } returns true
        coEvery { toolsMock.schemas() } returns JSONArray()
        return AgentOrchestrator(
            backend = backend,
            tools = toolsMock,
            settingsRepository = settingsRepository,
            identity = { AgentIdentity("", AgentPersona.NAVIGATOR, TtsGender.MALE, VoiceLanguage.RU) },
            carPassport = carPassport,
            liveVehicleTag = liveVehicleTag,
        ).also { it.nowMs = { 1_000_000L } }
    }

    @Test
    fun `resolveStructured maps all devices including rear seat heat`() {
        val cases = listOf(
            StructuredCase("window", "driver", "open", null, "主驾打开100"),
            StructuredCase("window", "all", "vent", null, "车窗通风"),
            StructuredCase("sunroof", null, "half", null, "天窗打开50"),
            StructuredCase("climate", null, "set_temp", 22, "设置温度22"),
            StructuredCase("climate", null, "fan", 4, "风量4"),
            StructuredCase("seat", "driver", "heat", 2, "主驾座椅加热2档"),
            StructuredCase("seat", "passenger", "vent", 0, "副驾座椅通风关闭"),
            StructuredCase("seat", "rear_left", "heat", 2, "后左座椅加热2档"),
            StructuredCase("seat", "rear_right", "heat", 0, "后右座椅加热关闭"),
            StructuredCase("steering", null, "heat", 3, "方向盘加热3档"),
            StructuredCase("light", "ambient", "on", null, "氛围灯打开"),
            StructuredCase("trunk", "rear", "open", null, "开后备箱"),
            StructuredCase("trunk", "front", "open", null, "前备箱打开"),
            StructuredCase("drive_mode", null, "sport", null, "运动模式"),
            StructuredCase("fridge", null, "cool", 4, "冰箱制冷4度"),
        )
        for (c in cases) {
            assertEquals(
                "failed for ${c.device}/${c.target}/${c.action}/${c.value}",
                c.expected,
                AgentCommandCatalog.resolveStructured(c.device, c.target, c.action, c.value),
            )
        }
    }

    @Test
    fun `vehicle_control executes structured rear_left heat and legacy flat command`() = runTest {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 0)
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)
        val t = newTools()

        val rearOut = JSONObject(t.execute(AgentToolCall(
            "1", "vehicle_control", """{"device":"seat","target":"rear_left","action":"heat","value":2}""",
        )))
        assertTrue(rearOut.getBoolean("ok"))
        coVerify { dispatcher.dispatch(match { it.kind == "param" && it.command == "后左座椅加热2档" }, any()) }

        val legacyOut = JSONObject(t.execute(AgentToolCall(
            "2", "vehicle_control", """{"command":"window_driver_open"}""",
        )))
        assertTrue(legacyOut.getBoolean("ok"))
        coVerify { dispatcher.dispatch(match { it.kind == "param" && it.command == "主驾打开100" }, any()) }
    }

    @Test
    fun `get_automation_builder_guide returns triggers operators actions and enum_values`() = runTest {
        val out = JSONObject(newTools().execute(AgentToolCall("1", "get_automation_builder_guide", "{}")))
        assertFalse(out.has("error"))
        assertTrue(out.has("triggers"))
        assertTrue(out.has("operators"))
        assertTrue(out.has("actions"))
        assertTrue(out.has("enum_values"))
        val triggersText = out.get("triggers").toString()
        assertTrue(triggersText.contains("Gear"))
        assertTrue(triggersText.contains("SOC"))
    }

    @Test
    fun `schemas consolidate show_on_map and headunit_control without old tool schemas`() = runTest {
        coEvery { ruleDao.getEnabled() } returns emptyList()
        val schemas = newTools().schemas()
        val names = (0 until schemas.length())
            .map { schemas.getJSONObject(it).getJSONObject("function").getString("name") }
            .toSet()

        assertTrue("show_on_map" in names)
        assertTrue("headunit_control" in names)
        val removed = listOf(
            "search_on_map", "show_point_on_map",
            "go_home", "go_back", "set_sentry", "set_hotspot", "set_screen", "set_cluster_projection",
        )
        for (old in removed) {
            assertFalse("$old must be consolidated and absent from schemas", old in names)
        }
    }

    @Test
    fun `show_on_map dispatches search and point modes`() = runTest {
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)
        val t = newTools()

        val searchOut = JSONObject(t.execute(AgentToolCall("1", "show_on_map", """{"mode":"search","query":"кафе"}""")))
        assertTrue(searchOut.getBoolean("ok"))
        coVerify { dispatcher.dispatch(match { JSONObject(it.payload!!).optString("query") == "кафе" }, null) }

        val pointOut = JSONObject(t.execute(AgentToolCall(
            "2", "show_on_map", """{"mode":"point","lat":53.9,"lon":27.56,"destination":"Центр"}""",
        )))
        assertTrue(pointOut.getBoolean("ok"))
        coVerify {
            dispatcher.dispatch(match {
                val p = JSONObject(it.payload!!)
                p.optBoolean("show") && p.optDouble("lat") == 53.9 &&
                    p.optDouble("lon") == 27.56 && p.optString("label") == "Центр"
            }, null)
        }
    }

    @Test
    fun `headunit_control dispatches all actions`() = runTest {
        every { clusterVoiceControl.projectionMode() } returns ClusterMode.OFF
        every { clusterVoiceControl.projectedAppLabel() } returns "Навигатор"
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 0)
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)
        val t = newTools()

        val payloads = listOf(
            """{"action":"home"}""",
            """{"action":"back"}""",
            """{"action":"sentry","on":true}""",
            """{"action":"hotspot","on":false}""",
            """{"action":"screen","on":true}""",
            """{"action":"cluster_projection","on":true}""",
        )
        for (json in payloads) {
            val out = JSONObject(t.execute(AgentToolCall("1", "headunit_control", json)))
            assertTrue("expected ok for $json: $out", out.optBoolean("ok"))
        }
        coVerify { dispatcher.dispatch(match { it.kind == "go_home" }, null) }
        coVerify { dispatcher.dispatch(match { it.kind == "go_back" }, null) }
        coVerify { dispatcher.dispatch(match { it.kind == "sentry" && it.payload == "1" }, null) }
        coVerify { dispatcher.dispatch(match { it.kind == "hotspot" && it.payload == "0" }, null) }
        coVerify { dispatcher.dispatch(match { it.kind == "screen" && it.payload == "1" }, null) }
        coVerify { dispatcher.dispatch(match { it.kind == "cluster_projection" && it.payload == "1" }, null) }
    }

    @Test
    fun `headunit_control screen off succeeds while moving`() = runTest {
        val strictDispatcher = mockk<ActionDispatcher>()
        coEvery { strictDispatcher.dispatch(any(), any()) } returns DispatchResult(true)
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 40)
        val out = JSONObject(newTools(actionDispatcher = strictDispatcher).execute(
            AgentToolCall("1", "headunit_control", """{"action":"screen","on":false}"""),
        ))
        assertTrue("expected ok while moving: $out", out.optBoolean("ok"))
        coVerify(exactly = 1) { strictDispatcher.dispatch(match { it.kind == "screen" && it.payload == "0" }, any()) }
    }

    @Test
    fun `CarPassportBuilder builds compact deterministic passport without live telemetry`() {
        val evInput = CarPassportInput(
            modelName = "Leopard 3",
            isHybrid = false,
            motorCount = 2,
            missingOptions = listOf("HUD"),
            distanceUnit = "км",
            pressureUnit = "бар",
            currency = "BYN",
            placeNames = listOf("Дом", "Работа"),
            enabledAutomationNames = listOf(
                "Утро", "Вечер", "Зима", "Лето", "Охрана", "Зарядка", "Багажник", "Шторка", "Обогрев",
            ),
        )
        val first = CarPassportBuilder.build(evInput)
        assertEquals(first, CarPassportBuilder.build(evInput))
        assertTrue("passport len ${first.length} > 350", first.length <= 350)
        for (token in listOf("Leopard 3", "EV", "2", "нет: HUD", "км", "бар", "BYN", "Дом", "Работа", "Утро")) {
            assertTrue("expected $token in $first", first.contains(token))
        }
        assertFalse(first.contains("%"))
        assertFalse(first.contains("км/ч"))
        assertFalse(Regex("""\b\d{2}:\d{2}\b""").containsMatchIn(first))

        val hybrid = CarPassportBuilder.build(CarPassportInput(
            modelName = "Leopard 5",
            isHybrid = true,
            motorCount = 2,
            missingOptions = emptyList(),
            distanceUnit = "км",
            pressureUnit = "бар",
            currency = "BYN",
            placeNames = emptyList(),
            enabledAutomationNames = emptyList(),
        ))
        assertTrue(hybrid.contains("Leopard 5"))
        assertTrue(hybrid.contains("гибрид"))
    }

    @Test
    fun `AgentOrchestrator injects carPassport into System 1 and liveVehicleTag onto User`() = runTest {
        var tag = "[P, 68%]"
        val backend = FakeBackend(ArrayDeque(listOf(
            Result.success(AgentReply("Привет.", emptyList())),
            Result.success(AgentReply("Едем.", emptyList())),
        )))
        val orch = orchestrator(
            backend = backend,
            carPassport = { "Авто: Leopard 3, EV, нет: HUD" },
            liveVehicleTag = { tag },
        )

        orch.ask("привет")
        tag = "[D, 65%]"
        orch.ask("поехали")

        val sys1Turn1 = (backend.requests[0][1] as AgentMessage.System).content
        val sys1Turn2 = (backend.requests[1][1] as AgentMessage.System).content
        assertTrue(sys1Turn1.contains("Авто: Leopard 3, EV, нет: HUD"))
        assertEquals(sys1Turn1, sys1Turn2)

        val userTurn1 = backend.requests[0].filterIsInstance<AgentMessage.User>().single().content
        val userTurn2 = backend.requests[1].filterIsInstance<AgentMessage.User>().last().content
        assertTrue(userTurn1.contains("[P, 68%]"))
        assertTrue(userTurn2.contains("[D, 65%]"))
    }

    @Test
    fun `AgentOrchestrator defaults omit passport and live tag without breaking format`() = runTest {
        val backend = FakeBackend(ArrayDeque(listOf(Result.success(AgentReply("Ок.", emptyList())))))
        orchestrator(backend).ask("привет")

        val sys1 = (backend.requests[0][1] as AgentMessage.System).content
        val user = backend.requests[0].filterIsInstance<AgentMessage.User>().single().content
        assertFalse(sys1.contains("null"))
        assertFalse(user.contains("["))
        assertTrue(user.startsWith("привет (время "))
    }

    @Test
    fun `getVehicleState resolves driveModeTarget from DiParsData without helperClient IPC`() = runTest {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 70).copy(driveModeTarget = 6)
        coEvery { battery.cached() } returns BatteryState(70f, 99f, null, null, autoserviceAvailable = true)
        val helper = mockk<HelperClient>()
        val out = JSONObject(
            newTools().also { it.injectHelperClient(helper) }.execute(AgentToolCall("1", "get_vehicle_state", "{}")),
        )
        assertEquals("MUD", out.getString("drive_mode"))
        coVerify(exactly = 0) { helper.read(any(), any(), any()) }
    }

    @Test
    fun `getVehicleState uses cached BatteryState without calling refresh`() = runTest {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 75)
        coEvery { battery.cached() } returns BatteryState(75f, 98.5f, 12_000f, 2_500f, autoserviceAvailable = true)
        val out = JSONObject(newTools().execute(AgentToolCall("1", "get_vehicle_state", "{}")))
        assertEquals(98.5, out.getDouble("soh_percent"), 0.01)
        coVerify(exactly = 0) { battery.refresh() }
    }

    @Test
    fun `naviVerifyIntervalMs defaults to 150ms`() {
        val fresh = agentTools(
            gate = gate, batteryStateRepository = battery, rangeCalculator = range,
            tripDao = tripDao, chargeDao = chargeDao, actionDispatcher = dispatcher,
            ruleDao = ruleDao, automationEngine = engine, placeRepository = places,
            weatherClient = weather, exaSearchClient = exa, openRouterClient = openRouterClient,
            settingsRepository = settingsRepository, context = context,
        )
        assertEquals(150L, fresh.naviVerifyIntervalMs)
    }

    @Test
    fun `SHORT_CIRCUIT_TOOLS includes v5 control tools and short-circuits headunit_control`() = runTest {
        val expected = listOf(
            "vehicle_control", "media_volume", "headunit_control",
            "set_automation_enabled", "launch_app", "split_screen",
        )
        for (name in expected) {
            assertTrue("$name missing from SHORT_CIRCUIT_TOOLS", name in AgentOrchestrator.SHORT_CIRCUIT_TOOLS)
        }

        val toolsMock = mockk<AgentTools>(relaxed = true)
        coEvery { toolsMock.execute(any(), any()) } returns """{"ok":true}"""
        val backend = FakeBackend(ArrayDeque(listOf(
            Result.success(AgentReply(null, listOf(AgentToolCall("c1", "headunit_control", """{"action":"home"}""")))),
        )))
        val res = orchestrator(backend, toolsMock).ask("домой") as AgentResult.Answer
        assertEquals(1, backend.requests.size)
        assertEquals(listOf(AgentToolOutcome("headunit_control", true)), res.tools)
    }

    @Test
    fun `openRouterWebSearch passes providerExtras to chatRaw`() = runTest {
        coEvery { settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "") } returns ""
        val conn = LlmConnection(
            LlmConnectionResolver.ID_OPENROUTER, "OpenRouter",
            LlmConnectionResolver.OPENROUTER_BASE_URL, "or-key", "m",
        )
        coEvery { llmConnections.primary() } returns conn
        val extrasSlot = slot<JSONObject?>()
        coEvery {
            openRouterClient.chatRaw(any(), any(), any(), any(), any(), captureNullable(extrasSlot))
        } returns Result.success(JSONObject().put("content", "результат"))

        val out = newTools().execute(AgentToolCall("1", "web_search", """{"query":"новости"}"""))
        assertEquals("результат", out)
        val extras = extrasSlot.captured
        assertNotNull(extras)
        assertEquals(LlmAgentBackend.providerExtras(conn, streaming = false)!!.toString(), extras!!.toString())
    }
}
