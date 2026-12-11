package com.bydmate.app.agent

import android.content.Context
import android.content.SharedPreferences
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.voice.VoiceGate
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * Wave 5A-0 RED tests: 11-language dispatchJson/homeWorkTarget/errors/weather/settlements/webSearch,
 * DayMemory prefix-cache stability in AgentOrchestrator, forget_fact(all=true) full cleanup,
 * and BackupManager exclusion of agent_day_memory.
 */
class Wave5A0LanguagesAndCacheTest {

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

    private val gate = mockk<VoiceGate>(relaxed = true)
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
    private val llmConnections = mockk<LlmConnectionResolver>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)

    private fun newTools() = agentTools(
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
        llmConnections = llmConnections,
    ).also {
        it.nowMs = { 1_000_000_000_000L }
        it.naviForegroundCheck = { true }
        it.naviVerifyAttempts = 1
        it.naviVerifyIntervalMs = 1L
    }

    private fun setVoiceLanguage(language: VoiceLanguage) {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(VoiceLanguage.PREF_KEY, null) } returns language.code
        every { context.getSharedPreferences("voice", Context.MODE_PRIVATE) } returns prefs
    }

    private fun localClock(hour: Int, minute: Int): Long = Calendar.getInstance().apply {
        clear()
        set(2026, Calendar.SEPTEMBER, 25, hour, minute)
    }.timeInMillis

    @Test
    fun `dispatchJson passes localized non cjk errors with code and masks cjk or java exceptions`() = runTest {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 0)
        val t = newTools()
        val localized = listOf(
            DispatchResult(false, "Only in Park", errorCode = "park_required"),
            DispatchResult(false, "Solo en estacionamiento"),
            DispatchResult(false, "Nur im Parkmodus"),
            DispatchResult(false, "في وضع الوقوف فقط"),
            DispatchResult(false, "Sadece park konumunda"),
        )
        for (res in localized) {
            coEvery { dispatcher.dispatch(any(), any()) } returns res
            val out = JSONObject(t.execute(AgentToolCall("1", "vehicle_control", """{"command":"windows_close_all"}""")))
            assertEquals(res.reason, out.getString("error"))
            assertTrue("missing code for ${res.reason}: $out", out.optString("code").isNotBlank())
            if (res.errorCode != null) assertEquals(res.errorCode, out.getString("code"))
        }

        val masked = listOf(
            DispatchResult(false, "开后备箱失败"),
            DispatchResult(false, "java.io.IOException: broken pipe"),
        )
        for (res in masked) {
            coEvery { dispatcher.dispatch(any(), any()) } returns res
            val out = JSONObject(t.execute(AgentToolCall("2", "vehicle_control", """{"command":"windows_close_all"}""")))
            val err = out.getString("error")
            assertFalse("CJK leaked: $err", err.any { it in '\u4E00'..'\u9FFF' })
            assertFalse("Java exception leaked: $err", err.contains("java.io.IOException"))
            assertTrue("missing code for masked error: $out", out.optString("code").isNotBlank())
        }
    }

    @Test
    fun `homeWorkTarget routes localized home and work words via navigator shortcut`() = runTest {
        val targets = listOf(
            "casa" to "home", "trabajo" to "work",
            "zuhause" to "home", "arbeit" to "work",
            "dom" to "home", "praca" to "work",
            "дім" to "home", "робота" to "work",
            "ev" to "home", "iş" to "work",
            "uy" to "home", "ish" to "work",
            "acasă" to "home", "serviciu" to "work",
            "үй" to "home", "жұмыс" to "work",
            "البيت" to "home", "العمل" to "work",
        )
        val t = newTools()
        coEvery { places.getAllSnapshot() } returns emptyList()
        for ((word, expectedShortcut) in targets) {
            clearMocks(dispatcher, weather)
            coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)
            val args = JSONObject().put("destination", word).toString()
            val out = JSONObject(t.execute(AgentToolCall("1", "navigate_to", args)))
            assertTrue("$word failed: $out", out.getBoolean("ok"))
            coVerify {
                dispatcher.dispatch(
                    match { it.kind == "navigate" && JSONObject(it.payload!!).getString("shortcut") == expectedShortcut },
                    null,
                )
            }
            coVerify(exactly = 0) { weather.geocode(any(), any()) }
        }
    }

    @Test
    fun `forget fact all clears driver memory day memory and history callback`() = runTest {
        val driver = DriverMemory(prefs = null).apply { remember("Водителя зовут Андрей") }
        val day = DayMemory(prefs = null).apply { record("какой заряд?", "80%", 1_000_000L) }
        var historyCleared = false
        val t = newTools().apply {
            injectDriverMemory(driver)
            injectDayMemory(day)
            onForgetAllHistory = { historyCleared = true }
        }

        val out = JSONObject(t.execute(AgentToolCall("1", "forget_fact", """{"all":true}""")))
        assertTrue(out.getBoolean("ok"))
        assertTrue(driver.facts().isEmpty())
        assertTrue(day.facts().isEmpty())
        assertTrue(historyCleared)
    }

    @Test
    fun `orchestrator forget fact all clears active session history and day memory`() = runTest {
        var clock = localClock(11, 0)
        val day = DayMemory(prefs = null)
        val driver = DriverMemory(prefs = null).apply { remember("Любит 22 градуса") }
        val t = newTools().apply {
            injectDriverMemory(driver)
            injectDayMemory(day)
        }
        val repo = mockk<SettingsRepository>().also { coEvery { it.isAgentEnabled() } returns true }
        val backend = FakeBackend(
            replies = ArrayDeque(
                listOf(
                    Result.success(AgentReply("Запомнил 22", emptyList())),
                    Result.success(AgentReply(null, listOf(AgentToolCall("c1", "forget_fact", """{"all":true}""")))),
                    Result.success(AgentReply("Всё забыл", emptyList())),
                    Result.success(AgentReply("Не помню", emptyList())),
                ),
            ),
        )
        val orch = AgentOrchestrator(backend, t, repo, dayMemory = day).also { it.nowMs = { clock } }

        orch.ask("запомни 22")
        clock += 30_000L
        orch.ask("забудь всё")
        assertTrue(day.facts().isEmpty())
        assertTrue(driver.facts().isEmpty())

        clock += 30_000L
        orch.ask("о чём мы говорили?")

        assertTrue(day.facts().none { it.question == "запомни 22" || it.question == "забудь всё" })
        val thirdReq = backend.requests.last()
        assertTrue(thirdReq.none { it is AgentMessage.User && it.content.startsWith("запомни 22") })
        assertTrue(thirdReq.none { it is AgentMessage.Assistant && it.content == "Запомнил 22" })
        assertFalse((thirdReq[1] as AgentMessage.System).content.contains("запомни 22"))
    }

    @Test
    fun `VoiceOverlayText localizes all 8 LlmAgentBackend errors for all 10 non RU languages`() {
        val allErrors = listOf(
            LlmAgentBackend.ERR_BAD_KEY,
            LlmAgentBackend.ERR_RATE_LIMIT,
            LlmAgentBackend.ERR_SERVER_UNAVAILABLE,
            LlmAgentBackend.ERR_NO_FUNDS,
            LlmAgentBackend.ERR_MODEL_NOT_FOUND,
            LlmAgentBackend.ERR_BAD_REQUEST,
            LlmAgentBackend.ERR_NO_CONNECTION,
            LlmAgentBackend.ERR_INTERRUPTED,
        )
        assertEquals(8, allErrors.distinct().size)
        val cyrillic = Regex("[\\u0400-\\u04FF]")
        val latinAndArabic = setOf(
            VoiceLanguage.EN, VoiceLanguage.ES, VoiceLanguage.PL, VoiceLanguage.RO,
            VoiceLanguage.UZ, VoiceLanguage.AR, VoiceLanguage.DE, VoiceLanguage.TR,
        )
        for (raw in allErrors) {
            assertEquals(raw, VoiceOverlayText.localizeKnownError(VoiceLanguage.RU, raw))
            for (lang in VoiceLanguage.entries.filter { it != VoiceLanguage.RU }) {
                val localized = VoiceOverlayText.localizeKnownError(lang, raw)
                assertTrue("$lang blank for $raw", localized.isNotBlank())
                assertNotEquals("$lang still RU for $raw", raw, localized)
                if (lang in latinAndArabic) {
                    assertFalse("$lang Cyrillic leaked: $localized", cyrillic.containsMatchIn(localized))
                }
            }
        }
    }

    @Test
    fun `weather client geocode passes language param and forecast localizes wmo text`() = runTest {
        var lastUrl = ""
        val forecastBody = """
            {
              "current":{"temperature_2m":20.0,"apparent_temperature":19.0,"weather_code":3,"wind_speed_10m":3.0,"relative_humidity_2m":50},
              "daily":{"time":["2026-07-04"],"temperature_2m_max":[24.0],"temperature_2m_min":[15.0],"weather_code":[0],"precipitation_probability_max":[10]}
            }
        """.trimIndent()
        val geocodeBody = """{"results":[{"name":"Berlin","latitude":52.52,"longitude":13.405}]}"""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            lastUrl = req.url.toString()
            val body = if (req.url.host == "geocoding-api.open-meteo.com") geocodeBody else forecastBody
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()

        val client = WeatherClient(http)
        assertTrue(client.geocode("Berlin", VoiceLanguage.DE).isSuccess)
        assertTrue("expected language=de in $lastUrl", lastUrl.contains("language=de"))

        val enForecast = JSONObject(client.forecast(52.52, 13.405, VoiceLanguage.EN).getOrThrow())
        val nowEn = enForecast.getJSONObject("now").getString("text")
        val dayEn = enForecast.getJSONArray("days").getJSONObject(0).getString("text")
        assertNotEquals("пасмурно", nowEn)
        assertNotEquals("ясно", dayEn)
        assertEquals("overcast", nowEn.lowercase())
        assertEquals("clear sky", dayEn.lowercase())

        val ruForecast = JSONObject(client.forecast(52.52, 13.405, VoiceLanguage.RU).getOrThrow())
        assertEquals("пасмурно", ruForecast.getJSONObject("now").getString("text"))
    }

    @Test
    fun `settlement search lookup sends accept language for current voice language`() = runTest {
        val overpass = MockWebServer().apply { start() }
        val nominatim = MockWebServer().apply { start() }
        val minsk = requireNotNull(javaClass.classLoader?.getResource("nominatim/reverse-minsk.json")).readText()
        try {
            overpass.enqueue(MockResponse().setResponseCode(504))
            nominatim.enqueue(MockResponse().setBody(minsk))
            val client = SettlementSearchClient(OkHttpClient()).apply {
                endpoints = listOf(overpass.url("/api/interpreter").toString())
                nominatimUrl = nominatim.url("/reverse").toString()
            }
            val result = client.search(53.8946, 27.5474, 15_000, 50_000, VoiceLanguage.DE)
            assertTrue(result.isSuccess)
            val req = nominatim.takeRequest()
            assertEquals("de", req.requestUrl?.queryParameter("accept-language"))
        } finally {
            overpass.shutdown()
            nominatim.shutdown()
        }
    }

    @Test
    fun `web search openrouter passes voice language promptName instead of hardcoded russian`() = runTest {
        setVoiceLanguage(VoiceLanguage.DE)
        coEvery { settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "") } returns ""
        val conn = LlmConnection(
            LlmConnectionResolver.ID_OPENROUTER,
            "OpenRouter",
            LlmConnectionResolver.OPENROUTER_BASE_URL,
            "or-key",
            "m",
        )
        coEvery { llmConnections.primary() } returns conn
        val messagesSlot = slot<JSONArray>()
        coEvery {
            openRouterClient.chatRaw(
                LlmConnectionResolver.OPENROUTER_BASE_URL,
                "or-key",
                "m",
                capture(messagesSlot),
                any(),
                any(),
            )
        } returns Result.success(JSONObject().put("content", "Antwort"))

        val out = newTools().execute(AgentToolCall("1", "web_search", """{"query":"wetter"}"""))
        assertEquals("Antwort", out)
        val systemPrompt = messagesSlot.captured.getJSONObject(0).getString("content")
        assertTrue("expected German in prompt: $systemPrompt", systemPrompt.contains(VoiceLanguage.DE.promptName))
        assertFalse("hardcoded Russian leaked: $systemPrompt", systemPrompt.contains("по-русски"))
    }

    @Test
    fun `day memory promptBlock filters exchanges strictly before beforeMs`() {
        val t0 = localClock(14, 0)
        val memory = DayMemory(prefs = null).apply {
            record("вопрос до", "ответ до", t0 - 10 * 60_000L)
            record("вопрос в сессии", "ответ в сессии", t0)
            record("вопрос после", "ответ после", t0 + 10_000L)
        }

        val preSessionOnly = memory.promptBlock(nowMs = t0 + 20_000L, beforeMs = t0)
        assertTrue(preSessionOnly.contains("вопрос до"))
        assertFalse(preSessionOnly.contains("вопрос в сессии"))
        assertFalse(preSessionOnly.contains("вопрос после"))

        val fullBlock = memory.promptBlock(nowMs = t0 + 20_000L)
        assertTrue(fullBlock.contains("вопрос до"))
        assertTrue(fullBlock.contains("вопрос после"))
    }

    @Test
    fun `orchestrator keeps system1 byte identical within session while keeping pre session day memory`() = runTest {
        val t0 = localClock(12, 0)
        var clock = t0
        val day = DayMemory(prefs = null).apply {
            record("утренний вопрос", "Утренний ответ", t0 - 20 * 60_000L)
        }
        val repo = mockk<SettingsRepository>().also { coEvery { it.isAgentEnabled() } returns true }
        val mockTools = mockk<AgentTools>().also { coEvery { it.schemas() } returns JSONArray() }
        val backend = FakeBackend(
            replies = ArrayDeque(
                listOf(
                    Result.success(AgentReply("Первый ответ", emptyList())),
                    Result.success(AgentReply("Второй ответ", emptyList())),
                ),
            ),
        )
        val orch = AgentOrchestrator(backend, mockTools, repo, dayMemory = day).also { it.nowMs = { clock } }

        orch.ask("первый вопрос")
        clock = t0 + 30_000L
        orch.ask("второй вопрос")

        assertTrue(day.facts().any { it.question == "первый вопрос" && it.answer == "Первый ответ" })
        val sys1Turn1 = (backend.requests[0][1] as AgentMessage.System).content
        val sys1Turn2 = (backend.requests[1][1] as AgentMessage.System).content
        assertTrue(sys1Turn1.contains("утренний вопрос"))
        assertTrue(sys1Turn2.contains("утренний вопрос"))
        assertEquals(sys1Turn1, sys1Turn2)
        assertFalse(sys1Turn2.contains("первый вопрос"))
    }

    @Test
    fun `backup manager excludes agent day memory from voice prefs`() {
        val excluded = BackupManager.EXCLUDED_PREFS_KEYS["voice"].orEmpty()
        assertTrue("agent_day_memory must be excluded from voice backup", DayMemory.KEY_EXCHANGES in excluded)
        assertTrue("agent_day_memory" in excluded)
    }
}
