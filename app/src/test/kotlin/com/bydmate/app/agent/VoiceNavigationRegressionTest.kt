package com.bydmate.app.agent

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.automation.NavigateSplitFlow
import com.bydmate.app.data.automation.testDispatcher
import com.bydmate.app.data.charging.ChargerSearchClient
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.split.SplitSessionState
import com.bydmate.app.split.SplitSide
import com.bydmate.app.split.SplitStartResult
import com.bydmate.app.util.AppStrings
import com.bydmate.app.voice.VoiceGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressions from the 2026-12-10 Leopard 3 live drive:
 * 1. `compactOldToolResults` stripped `find_chargers` coordinates on the very next turn,
 *    forcing `navigate_to` into text search mode where auto-Go ("Поехали") cannot run.
 * 2. Exiting `split37` while BYDMate covered the split started relaunching NavigatorActivity;
 *    an immediate `startActivity` was aborted by DiLink ActivityStarter and threw an uncaught
 *    RuntimeException that skipped split restore and leaked a raw Java class name to the LLM.
 * 3. `naviVerifyIntervalMs` shrank from 500ms to 150ms without scaling `naviVerifyAttempts`,
 *    cutting foreground verification from 5s down to 1.5s.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VoiceNavigationRegressionTest {

    private val pair = SplitPair("ru.yandex.music", "ru.yandex.yandexnavi", SplitSide.LEFT)

    private class RecordingBackend(private val replies: ArrayDeque<AgentReply>) : AgentBackend {
        val requests = mutableListOf<List<AgentMessage>>()
        override suspend fun isConfigured() = true
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> {
            requests += messages.toList()
            return Result.success(replies.removeFirst())
        }
    }

    @Test
    fun `find_chargers coordinates survive follow-up turns before compacting on older turns`() = runTest {
        val chargersJson = """{"status_source":"test","connector":"GB/T","connector_known":true,""" +
            """"status_known":true,"status_scope":"connector","where":"around","radius_km":30,"chargers":[""" +
            """{"name":"Станция Северная","address":"ул. Примерная, 10",""" +
            """"operator":"TestNet","distance_km":7.5,"direction_from_car":"восток","lat":55.7510,"lon":37.6170,""" +
            """"status":"free","connectors_total":2,"connectors_free":1,"max_power_kw":25,"price_per_kwh":0.54,"currency":"BYN"},""" +
            """{"name":"Станция Южная","address":"проспект Тестовый, 20","operator":"TestNet","distance_km":7.6,""" +
            """"direction_from_car":"северо-восток","lat":55.7620,"lon":37.6310,"status":"free","connectors_total":2,""" +
            """"connectors_free":1,"max_power_kw":80,"price_per_kwh":0.58,"currency":"BYN"}],""" +
            """"note":"distance_km по прямой; когда водитель выберет станцию, вызови navigate_to с её lat и lon"}"""
        assertTrue(chargersJson.toByteArray(Charsets.UTF_8).size > 900)

        val settings = mockk<SettingsRepository>(relaxed = true) {
            coEvery { isAgentEnabled() } returns true
        }
        val tools = mockk<AgentTools>(relaxed = true) {
            coEvery { schemas() } returns JSONArray()
            coEvery { execute(any(), any()) } returns chargersJson
        }
        val backend = RecordingBackend(
            ArrayDeque(
                listOf(
                    AgentReply(null, listOf(AgentToolCall("c1", "find_chargers", "{}"))),
                    AgentReply("Есть Северная и Южная.", emptyList()),
                    AgentReply("Едем на Южную.", emptyList()),
                    AgentReply("А лучше на Северную.", emptyList()),
                    AgentReply("Завтра -2.", emptyList()),
                    AgentReply("Принял.", emptyList()),
                ),
            ),
        )
        val orch = AgentOrchestrator(backend, tools, settings).also { it.nowMs = { 1_700_000_000_000L } }

        // Turn 1: find_chargers returns full list with lat/lon.
        orch.ask("что по зарядкам рядом?")

        // Turn 2 (immediate follow-up "поехали во вторую"): coordinates MUST still be intact!
        orch.ask("хорошо, поехали во вторую")
        val turn2Tool = backend.requests.last().filterIsInstance<AgentMessage.Tool>().single().content
        assertTrue("Turn 2 lost charger coordinates: $turn2Tool", turn2Tool.contains("55.762"))
        assertTrue("Turn 2 lost charger name: $turn2Tool", turn2Tool.contains("Станция Южная"))

        // Turn 3 (second follow-up): coordinates still intact.
        orch.ask("или лучше в первую")
        val turn3Tool = backend.requests.last().filterIsInstance<AgentMessage.Tool>().single().content
        assertTrue("Turn 3 lost charger coordinates: $turn3Tool", turn3Tool.contains("55.751"))

        // Turn 4 (older turn): now compacts to <= 320 UTF-8 bytes and stays stable on Turn 5.
        orch.ask("а какая завтра погода?")
        val turn4Tool = backend.requests.last().filterIsInstance<AgentMessage.Tool>().single().content
        assertTrue("Turn 4 should compact old tool: $turn4Tool", turn4Tool.contains("\"compacted\":true"))
        assertTrue(turn4Tool.toByteArray(Charsets.UTF_8).size <= 320)

        orch.ask("спасибо")
        val turn5Tool = backend.requests.last().filterIsInstance<AgentMessage.Tool>().single().content
        assertEquals(turn4Tool, turn5Tool)
    }

    @Test
    fun `NavigateSplitFlow waits after split exit and retries once when first start fails`() = runTest {
        val waits = mutableListOf<Long>()
        val events = mutableListOf<String>()
        var attempts = 0
        val strings = AppStrings(ApplicationProvider.getApplicationContext())
        val env = object : NavigateSplitFlow.Env {
            override fun activeSplitPair(): SplitPair = pair
            override suspend fun exitSplit(): Boolean {
                events += "exit"
                return true
            }
            override suspend fun restoreSplit(pair: SplitPair): String? {
                events += "restore"
                return null
            }
            override suspend fun sendIntent(): DispatchResult {
                attempts++
                events += "send#$attempts"
                return if (attempts == 1) {
                    DispatchResult(false, "не удалось открыть Навигатор", errorCode = "failed")
                } else {
                    DispatchResult(true)
                }
            }
            override fun a11yConnected(): Boolean = true
            override fun goButtonVisible(): Boolean = attempts >= 2 && "click" !in events
            override fun clickGo(): Boolean {
                events += "click"
                return true
            }
            override suspend fun wait(ms: Long) {
                waits += ms
                events += "wait:$ms"
            }
            override fun log(line: String) = Unit
            override fun text(id: Int, vararg args: Any): String = strings.get(id, *args)
        }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertTrue("Expected retry after split exit to succeed, got: $result", result.success)
        assertEquals(2, attempts)
        val exitIdx = events.indexOf("exit")
        val firstSendIdx = events.indexOf("send#1")
        assertTrue("Expected a settle wait between exit and send#1: $events", firstSendIdx > exitIdx + 1)
        assertTrue("Expected settle wait >= 500ms after split exit: $waits", waits.first() >= 500L)
        assertEquals(1, events.count { it == "restore" })
    }

    @Test
    fun `NavigateSplitFlow restores split even when unexpected exception escapes sendIntent`() = runTest {
        var restored = 0
        val strings = AppStrings(ApplicationProvider.getApplicationContext())
        val env = object : NavigateSplitFlow.Env {
            override fun activeSplitPair(): SplitPair = pair
            override suspend fun exitSplit(): Boolean = true
            override suspend fun restoreSplit(pair: SplitPair): String? {
                restored++
                return null
            }
            override suspend fun sendIntent(): DispatchResult = error("binder boom")
            override fun a11yConnected(): Boolean = true
            override fun goButtonVisible(): Boolean = false
            override fun clickGo(): Boolean = false
            override suspend fun wait(ms: Long) = Unit
            override fun log(line: String) = Unit
            override fun text(id: Int, vararg args: Any): String = strings.get(id, *args)
        }

        val thrown = runCatching { NavigateSplitFlow(env).run(go = true, autoGoSupported = true) }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertEquals("Split must be restored on unexpected exception after exitSplit", 1, restored)
    }

    @Test
    fun `NavigateSplitFlow skips retry on non-transient failure, restores on exit cancel, and surfaces restore failure`() = runTest {
        val strings = AppStrings(ApplicationProvider.getApplicationContext())
        var attempts = 0
        val nonRetryEnv = object : NavigateSplitFlow.Env {
            override fun activeSplitPair(): SplitPair = pair
            override suspend fun exitSplit(): Boolean = true
            override suspend fun restoreSplit(pair: SplitPair): String? = "freeform busy"
            override suspend fun sendIntent(): DispatchResult {
                attempts++
                return DispatchResult(false, "no handler", errorCode = null)
            }
            override fun a11yConnected(): Boolean = true
            override fun goButtonVisible(): Boolean = false
            override fun clickGo(): Boolean = false
            override suspend fun wait(ms: Long) = Unit
            override fun log(line: String) = Unit
            override fun text(id: Int, vararg args: Any): String = strings.get(id, *args)
        }
        val res = NavigateSplitFlow(nonRetryEnv).run(go = true, autoGoSupported = true)
        assertFalse(res.success)
        assertEquals("Non-retryable errorCode=null must not retry", 1, attempts)
        assertTrue("Restore failure must be appended to reason: ${res.reason}", res.reason?.contains("freeform busy") == true)

        var restoredOnCancel = 0
        val cancelEnv = object : NavigateSplitFlow.Env {
            override fun activeSplitPair(): SplitPair = pair
            override suspend fun exitSplit(): Boolean = throw kotlinx.coroutines.CancellationException("stop")
            override suspend fun restoreSplit(pair: SplitPair): String? {
                restoredOnCancel++
                return null
            }
            override suspend fun sendIntent(): DispatchResult = DispatchResult(true)
            override fun a11yConnected(): Boolean = true
            override fun goButtonVisible(): Boolean = false
            override fun clickGo(): Boolean = false
            override suspend fun wait(ms: Long) = Unit
            override fun log(line: String) = Unit
            override fun text(id: Int, vararg args: Any): String = strings.get(id, *args)
        }
        val cancelThrown = runCatching { NavigateSplitFlow(cancelEnv).run(go = true, autoGoSupported = true) }.exceptionOrNull()
        assertTrue(cancelThrown is kotlinx.coroutines.CancellationException)
        assertEquals("Cancellation during exitSplit must restore split", 1, restoredOnCancel)
    }

    @Test
    fun `chained find_chargers then follow-up poehali dispatches navigate_to with exact coordinates and go=true`() = runTest {
        val chargersJson = """{"status_source":"test","chargers":[""" +
            """{"name":"Станция Северная","lat":55.7510,"lon":37.6170},""" +
            """{"name":"Станция Южная","lat":55.7620,"lon":37.6310}]}"""
        val dispatched = mutableListOf<ActionDef>()
        val dispatcher = mockk<ActionDispatcher>(relaxed = true) {
            every { willOpenMaps(any()) } returns false
            every { willOpenPinned(any()) } returns null
            coEvery { dispatch(any(), any()) } answers {
                dispatched += firstArg<ActionDef>()
                DispatchResult(true)
            }
        }
        val tools = buildTestAgentTools(dispatcher).apply { naviForegroundCheck = { true } }
        val delegateTools = mockk<AgentTools>(relaxed = true) {
            coEvery { schemas() } returns JSONArray()
            coEvery { execute(any(), any()) } coAnswers {
                val call = firstArg<AgentToolCall>()
                if (call.name == "find_chargers") chargersJson else tools.execute(call, secondArg())
            }
        }
        val settings = mockk<SettingsRepository>(relaxed = true) { coEvery { isAgentEnabled() } returns true }
        val backend = RecordingBackend(
            ArrayDeque(
                listOf(
                    AgentReply(null, listOf(AgentToolCall("c1", "find_chargers", "{}"))),
                    AgentReply("Есть две зарядки: Северная и Южная.", emptyList()),
                    AgentReply(
                        null,
                        listOf(
                            AgentToolCall(
                                "c2",
                                "navigate_to",
                                """{"lat":55.7620,"lon":37.6310,"destination":"Станция Южная","go":true}""",
                            ),
                        ),
                    ),
                    AgentReply("Едем на Южную.", emptyList()),
                ),
            ),
        )
        val orch = AgentOrchestrator(backend, delegateTools, settings).also { it.nowMs = { 1_700_000_000_000L } }

        orch.ask("найди зарядки рядом")
        val reply = orch.ask("поехали во вторую")

        assertTrue(reply is AgentResult.Answer)
        val navAction = dispatched.single { it.kind == "navigate" }
        val payload = org.json.JSONObject(navAction.payload!!)
        assertEquals(55.7620, payload.getDouble("lat"), 0.0001)
        assertEquals(37.6310, payload.getDouble("lon"), 0.0001)
        assertTrue(payload.getBoolean("go"))
    }

    @Test
    fun `ActionDispatcher navigate catches unexpected startActivity RuntimeException and restores split`() = runTest {
        val context = mockk<Context>(relaxed = true) {
            every { getSystemService(Context.NOTIFICATION_SERVICE) } returns mockk<NotificationManager>(relaxed = true)
            every { startActivity(any()) } throws IllegalStateException("ActivityStarter aborted LaunchActivity")
        }
        val strings = AppStrings(ApplicationProvider.getApplicationContext())
        val splitState = MutableStateFlow<SplitSessionState>(
            SplitSessionState.Active(pair, narrowTaskId = 19, wideTaskId = 22, nativePanes = true),
        )
        val split = mockk<SplitSessionManager>(relaxed = true) {
            every { state } returns splitState
            coEvery { exit() } answers { splitState.value = SplitSessionState.Idle }
            coEvery { start(pair) } returns SplitStartResult.OK
        }
        val dispatcher = testDispatcher(context = context, splitSessionManager = split, appStrings = strings)

        val result = dispatcher.dispatch(
            ActionDef("navigate", "Навигация", "navigate", """{"lat":55.76,"lon":37.63,"go":true}"""),
            data = null,
        )

        assertFalse(result.success)
        assertFalse("Must not leak raw Java exception name to LLM: ${result.reason}", result.reason == "IllegalStateException")
        assertTrue("Expected clear localized Navigator failure: ${result.reason}", result.reason?.contains("Навигатор", ignoreCase = true) == true)
        coVerify(exactly = 1) { split.start(pair) }
    }

    @Test
    fun `AgentTools keeps 150ms naviVerifyIntervalMs with full 5s foreground verify budget`() {
        val tools = buildTestAgentTools(mockk<ActionDispatcher>(relaxed = true))
        assertEquals(150L, tools.naviVerifyIntervalMs)
        assertTrue(
            "Expected >= 5000ms total foreground verify budget, got ${tools.naviVerifyAttempts * tools.naviVerifyIntervalMs}ms",
            tools.naviVerifyAttempts * tools.naviVerifyIntervalMs >= 5_000L,
        )
    }

    private fun buildTestAgentTools(dispatcher: ActionDispatcher): AgentTools = agentTools(
        gate = mockk<VoiceGate>(relaxed = true),
        batteryStateRepository = mockk<BatteryStateRepository>(relaxed = true),
        rangeCalculator = mockk<RangeCalculator>(relaxed = true),
        tripDao = mockk<TripDao>(relaxed = true),
        chargeDao = mockk<ChargeDao>(relaxed = true),
        actionDispatcher = dispatcher,
        ruleDao = mockk<RuleDao>(relaxed = true),
        automationEngine = mockk<AutomationEngine>(relaxed = true),
        placeRepository = mockk<PlaceRepository>(relaxed = true),
        weatherClient = mockk<WeatherClient>(relaxed = true),
        exaSearchClient = mockk<ExaSearchClient>(relaxed = true),
        openRouterClient = mockk<OpenRouterClient>(relaxed = true),
        settingsRepository = mockk<SettingsRepository>(relaxed = true),
        context = ApplicationProvider.getApplicationContext(),
        chargerSearchClient = mockk<ChargerSearchClient>(relaxed = true),
    )
}
