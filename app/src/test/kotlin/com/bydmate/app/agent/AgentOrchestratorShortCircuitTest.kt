package com.bydmate.app.agent

import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.AgentIdentity
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Round A: skipping the second LLM round after a clean car-control tool execution
 * (vehicle_control / media_volume returning ok with no status/error, no streamed speech,
 * and no other tools in round 1).
 */
class AgentOrchestratorShortCircuitTest {

    private class FakeBackend(
        val replies: ArrayDeque<Result<AgentReply>> = ArrayDeque(),
        val deltasPerReply: ArrayDeque<List<String>> = ArrayDeque(),
    ) : AgentBackend {
        val requests = mutableListOf<List<AgentMessage>>()
        override suspend fun isConfigured() = true
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> {
            requests += messages
            deltasPerReply.removeFirstOrNull()?.forEach { d -> onDelta?.invoke(d) }
            return replies.removeFirstOrNull() ?: Result.failure(IllegalStateException("no scripted reply"))
        }
    }

    private val tools = mockk<AgentTools>()
    private val repo = mockk<SettingsRepository>()
    private var clock = 1_000_000L

    private fun orchestrator(
        backend: AgentBackend,
        language: VoiceLanguage = VoiceLanguage.RU,
        gender: TtsGender = TtsGender.MALE,
    ): AgentOrchestrator {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        return AgentOrchestrator(
            backend, tools, repo,
            identity = { AgentIdentity("", AgentPersona.NAVIGATOR, gender = gender, language = language) },
        ).also { it.nowMs = { clock } }
    }

    private fun answer(text: String) = Result.success(AgentReply(text, emptyList()))
    private fun toolCall(name: String, args: String = "{}", id: String = "c1", content: String? = null) =
        Result.success(AgentReply(content, listOf(AgentToolCall(id, name, args))))

    @Test
    fun `RU clean vehicle_control skips second round and speaks persona done phrase for gender`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        for (gender in TtsGender.entries) {
            val backend = FakeBackend(ArrayDeque(listOf(toolCall("vehicle_control"))))
            val result = orchestrator(backend, language = VoiceLanguage.RU, gender = gender).ask("открой окно")
            assertEquals(1, backend.requests.size)
            val ans = result as AgentResult.Answer
            val allowed = (0 until 500)
                .map { AgentPersona.NAVIGATOR.spokenPhrase("Готово", Random(it), gender) }
                .toSet()
            assertTrue("Unexpected RU done phrase for $gender: ${ans.text}", ans.text in allowed)
            assertEquals(listOf(AgentToolOutcome("vehicle_control", true)), ans.tools)
        }
    }

    @Test
    fun `EN and TR clean vehicle_control skip second round and return language done phrase`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""

        val enBackend = FakeBackend(ArrayDeque(listOf(toolCall("vehicle_control"))))
        val enResult = orchestrator(enBackend, language = VoiceLanguage.EN).ask("open the window") as AgentResult.Answer
        assertEquals(1, enBackend.requests.size)
        assertEquals(VoiceLanguage.EN.done, enResult.text)
        assertEquals(listOf(AgentToolOutcome("vehicle_control", true)), enResult.tools)

        val trBackend = FakeBackend(ArrayDeque(listOf(toolCall("vehicle_control"))))
        val trResult = orchestrator(trBackend, language = VoiceLanguage.TR).ask("pencereyi aç") as AgentResult.Answer
        assertEquals(1, trBackend.requests.size)
        assertEquals(VoiceLanguage.TR.done, trResult.text)
        assertEquals(listOf(AgentToolOutcome("vehicle_control", true)), trResult.tools)
    }

    @Test
    fun `two clean vehicle_control calls in round 1 skip second round`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        val backend = FakeBackend(ArrayDeque(listOf(
            Result.success(AgentReply(
                null,
                listOf(
                    AgentToolCall("c1", "vehicle_control", """{"command":"windows_close_all"}"""),
                    AgentToolCall("c2", "vehicle_control", """{"command":"sunroof_close"}"""),
                ),
            )),
        )))
        val result = orchestrator(backend).ask("закрой окна и люк") as AgentResult.Answer
        assertEquals(1, backend.requests.size)
        assertEquals(
            listOf(AgentToolOutcome("vehicle_control", true), AgentToolOutcome("vehicle_control", true)),
            result.tools,
        )
    }

    @Test
    fun `clean media_volume call skips second round`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        val backend = FakeBackend(ArrayDeque(listOf(
            toolCall("media_volume", """{"op":"+2"}"""),
        )))
        val result = orchestrator(backend).ask("сделай погромче") as AgentResult.Answer
        assertEquals(1, backend.requests.size)
        assertEquals(listOf(AgentToolOutcome("media_volume", true)), result.tools)
    }

    @Test
    fun `history stays valid after short-circuit and replays ordered messages on next ask`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        val callArgs = """{"command":"windows_open_all"}"""
        val backend = FakeBackend(ArrayDeque(listOf(
            toolCall("vehicle_control", callArgs, id = "c1"),
            answer("Окно закрыто."),
        )))
        val orch = orchestrator(backend, language = VoiceLanguage.RU)
        val first = orch.ask("открой окно") as AgentResult.Answer
        orch.ask("закрой окно")

        assertEquals(2, backend.requests.size)
        val hist = backend.requests[1].filterNot { it is AgentMessage.System }
        assertEquals(5, hist.size)

        val user1 = hist[0] as AgentMessage.User
        assertTrue(user1.content.startsWith("открой окно"))

        val assistantTool = hist[1] as AgentMessage.Assistant
        assertEquals(listOf(AgentToolCall("c1", "vehicle_control", callArgs)), assistantTool.toolCalls)

        val toolMsg = hist[2] as AgentMessage.Tool
        assertEquals("c1", toolMsg.toolCallId)
        assertEquals("""{"ok":true}""", toolMsg.content)

        val assistantDone = hist[3] as AgentMessage.Assistant
        assertEquals(first.text, assistantDone.content)
        assertTrue(assistantDone.toolCalls.isEmpty())

        val user2 = hist[4] as AgentMessage.User
        assertTrue(user2.content.startsWith("закрой окно"))
    }

    @Test
    fun `expectsFollowUp is false after short-circuit`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        val backend = FakeBackend(ArrayDeque(listOf(toolCall("vehicle_control"))))
        val orch = orchestrator(backend)
        orch.ask("открой окно")
        assertFalse(orch.expectsFollowUp())
    }

    @Test
    fun `confirmation status keeps second round`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true,"status":"ожидает подтверждения на экране"}"""
        val backend = FakeBackend(ArrayDeque(listOf(toolCall("vehicle_control"), answer("Подтвердите на экране."))))
        val result = orchestrator(backend).ask("открой двери") as AgentResult.Answer
        assertEquals(2, backend.requests.size)
        assertEquals("Подтвердите на экране.", result.text)
    }

    @Test
    fun `tool error keeps second round`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"error":"не выполнено"}"""
        val backend = FakeBackend(ArrayDeque(listOf(toolCall("vehicle_control"), answer("Не получилось."))))
        val result = orchestrator(backend).ask("открой люк") as AgentResult.Answer
        assertEquals(2, backend.requests.size)
        assertEquals("Не получилось.", result.text)
    }

    @Test
    fun `vehicle_control mixed with remember_fact keeps second round`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        val backend = FakeBackend(ArrayDeque(listOf(
            Result.success(AgentReply(
                null,
                listOf(
                    AgentToolCall("c1", "vehicle_control", """{"command":"ac_set_temp","value":22}"""),
                    AgentToolCall("c2", "remember_fact", """{"fact":"любит 22"}"""),
                ),
            )),
            answer("Поставил 22 и запомнил."),
        )))
        val result = orchestrator(backend).ask("поставь 22 и запомни") as AgentResult.Answer
        assertEquals(2, backend.requests.size)
        assertEquals("Поставил 22 и запомнил.", result.text)
    }

    @Test
    fun `non-empty assistant content alongside vehicle_control keeps second round`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        val backend = FakeBackend(ArrayDeque(listOf(
            toolCall("vehicle_control", content = "Включаю."),
            answer("Включено."),
        )))
        val result = orchestrator(backend).ask("включи подогрев") as AgentResult.Answer
        assertEquals(2, backend.requests.size)
        assertEquals("Включено.", result.text)
    }

    @Test
    fun `streamed sentence before vehicle_control keeps second round`() = runTest {
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        val backend = FakeBackend(
            replies = ArrayDeque(listOf(toolCall("vehicle_control"), answer("Готово."))),
            deltasPerReply = ArrayDeque(listOf(listOf("Секунду. "), listOf("Готово."))),
        )
        val sentences = mutableListOf<String>()
        val result = orchestrator(backend).ask("включи свет", onSentence = { sentences += it }) as AgentResult.Answer
        assertEquals(2, backend.requests.size)
        assertEquals("Готово.", result.text)
    }

    @Test
    fun `round 1 read followed by round 2 vehicle_control ok still runs round 3`() = runTest {
        coEvery { tools.execute(match { it.name == "get_vehicle_state" }, any()) } returns """{"soc_percent":40}"""
        coEvery { tools.execute(match { it.name == "vehicle_control" }, any()) } returns """{"ok":true}"""
        val backend = FakeBackend(ArrayDeque(listOf(
            toolCall("get_vehicle_state", id = "c1"),
            toolCall("vehicle_control", """{"command":"windows_close_all"}""", id = "c2"),
            answer("Заряд 40, окна закрыл."),
        )))
        val result = orchestrator(backend).ask("если заряд меньше 50, закрой окна") as AgentResult.Answer
        assertEquals(3, backend.requests.size)
        assertEquals("Заряд 40, окна закрыл.", result.text)
    }
}
