package com.bydmate.app.agent

import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentOrchestratorTest {

    private class FakeBackend(
        var configured: Boolean = true,
        val replies: ArrayDeque<Result<AgentReply>> = ArrayDeque(),
        val deltasPerReply: ArrayDeque<List<String>> = ArrayDeque(),
    ) : AgentBackend {
        val requests = mutableListOf<List<AgentMessage>>()
        override suspend fun isConfigured() = configured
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

    private fun orchestrator(backend: AgentBackend, enabled: Boolean = true): AgentOrchestrator {
        coEvery { repo.isAgentEnabled() } returns enabled
        coEvery { tools.schemas() } returns JSONArray()
        return AgentOrchestrator(backend, tools, repo).also { it.nowMs = { clock } }
    }

    private var clock = 1_000_000L

    private fun answer(text: String) = Result.success(AgentReply(text, emptyList()))
    private fun toolCall(name: String) = Result.success(
        AgentReply(null, listOf(AgentToolCall("c1", name, "{}"))))
    private fun toolCall(call: AgentToolCall) = Result.success(AgentReply(null, listOf(call)))

    @Test fun disabled_returns_disabled_without_network() = runTest {
        val backend = FakeBackend()
        val result = orchestrator(backend, enabled = false).ask("привет")
        assertEquals(AgentResult.Disabled, result)
        assertTrue(backend.requests.isEmpty())
    }

    @Test fun unconfigured_returns_error() = runTest {
        val backend = FakeBackend(configured = false)
        val result = orchestrator(backend).ask("привет")
        assertTrue(result is AgentResult.Error)
        assertTrue(backend.requests.isEmpty())
    }

    @Test fun blank_input_returns_disabled() = runTest {
        val backend = FakeBackend()
        assertEquals(AgentResult.Disabled, orchestrator(backend).ask("   "))
    }

    @Test fun plain_answer_flows_through() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Заряд 80%"))))
        val result = orchestrator(backend).ask("какой заряд?")
        assertEquals(AgentResult.Answer("Заряд 80%"), result)
        // System prompt injected + user message present.
        val msgs = backend.requests.single()
        assertTrue(msgs.first() is AgentMessage.System)
        assertTrue(msgs.any { it is AgentMessage.User && it.content.startsWith("какой заряд?") })
    }

    @Test fun tool_call_executes_and_result_feeds_back() = runTest {
        coEvery { tools.execute(match { it.name == "get_vehicle_state" }) } returns """{"soc_percent":80}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall("get_vehicle_state"), answer("Заряд 80%"))))
        val result = orchestrator(backend).ask("какой заряд?")
        // Result now carries tool outcomes too; compare text only (Task 9).
        assertEquals("Заряд 80%", (result as AgentResult.Answer).text)
        coVerify(exactly = 1) { tools.execute(any()) }
        // Second request carries the assistant tool_calls message + tool result.
        val second = backend.requests[1]
        assertTrue(second.any { it is AgentMessage.Tool && it.content.contains("soc_percent") })
    }

    @Test fun iteration_cap_returns_error() = runTest {
        coEvery { tools.execute(any()) } returns """{"ok":true}"""
        // Distinct arguments per round: this must exercise the iteration cap, not the
        // loop-detection guard (Task 4), which would otherwise abort earlier on repeats.
        val backend = FakeBackend(replies = ArrayDeque(
            List(9) { i -> toolCall(AgentToolCall("c$i", "get_vehicle_state", """{"n":$i}""")) }
        ))
        val result = orchestrator(backend).ask("зациклись")
        assertTrue(result is AgentResult.Error)
        assertEquals(8, backend.requests.size)
    }

    @Test fun backend_failure_returns_error() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            Result.failure(RuntimeException("HTTP 500")))))
        assertTrue(orchestrator(backend).ask("привет") is AgentResult.Error)
    }

    @Test fun followup_within_ttl_keeps_history() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("80%"), answer("Открыл"))))
        val orch = orchestrator(backend)
        orch.ask("какой заряд?")
        clock += 60_000  // within 5-min TTL
        orch.ask("открой окна")
        val second = backend.requests[1]
        assertTrue(second.any { it is AgentMessage.User && it.content.startsWith("какой заряд?") })
        assertTrue(second.any { it is AgentMessage.Assistant && it.content == "80%" })
    }

    @Test fun history_cleared_after_ttl() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("80%"), answer("Ок"))))
        val orch = orchestrator(backend)
        orch.ask("какой заряд?")
        clock += 300_001  // past 5-min TTL
        orch.ask("открой окна")
        val second = backend.requests[1]
        assertTrue(second.none { it is AgentMessage.User && it.content.startsWith("какой заряд?") })
    }

    @Test fun history_trims_to_cap_and_starts_with_user() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(List(30) { answer("ответ $it") }))
        val orch = orchestrator(backend)
        repeat(15) { orch.ask("вопрос $it") }  // 30 history messages before trim
        val last = backend.requests.last()
        // Two system messages (static + dynamic) + at most MAX_HISTORY history messages.
        assertTrue(last.size <= 22)
        // First message after the system pair must be a User message (no orphan assistant/tool head).
        assertTrue(last[2] is AgentMessage.User)
    }

    // --- Task 6: fast-path command memory + terse "moving" mode ---

    @Test fun note_action_appears_in_next_ask_request() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Ок"))))
        val orch = orchestrator(backend)
        orch.noteAction("открой окно водителя")
        orch.ask("а теперь закрой")
        val msgs = backend.requests.single()
        assertTrue(msgs.any {
            it is AgentMessage.Assistant && it.content == "[выполнено: открой окно водителя]"
        })
    }

    @Test fun note_action_survives_within_ttl() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Ок"))))
        val orch = orchestrator(backend)
        orch.noteAction("открой окно")
        clock += 60_000  // within 5-min TTL
        orch.ask("закрой")
        val msgs = backend.requests.single()
        assertTrue(msgs.any { it is AgentMessage.Assistant && it.content == "[выполнено: открой окно]" })
    }

    @Test fun note_action_expires_after_ttl() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Ок"))))
        val orch = orchestrator(backend)
        orch.noteAction("открой окно")
        clock += 300_001  // past 5-min TTL
        orch.ask("закрой")
        val msgs = backend.requests.single()
        assertTrue(msgs.none { it is AgentMessage.Assistant && it.content == "[выполнено: открой окно]" })
    }

    // Fix (Finding 1): noteAction() must apply the same stale-history TTL check ask() does,
    // BEFORE appending its note — otherwise a fast-path note after the TTL already expired both
    // resurrects the old conversation into the note's history and refreshes lastAnswerAt, hiding
    // the staleness from the very next ask().
    @Test fun stale_history_cleared_before_note_action_appends() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("80%"), answer("Ок"))))
        val orch = orchestrator(backend)
        orch.ask("какой заряд?")  // populates history + sets lastAnswerAt
        clock += 300_001  // past 5-min TTL — history is now stale
        orch.noteAction("открыл окно")  // must clear the stale history first, not resurrect it
        orch.ask("а закрой")
        val msgs = backend.requests.last()
        assertTrue(msgs.none { it is AgentMessage.User && it.content.startsWith("какой заряд?") })
        assertTrue(msgs.none { it is AgentMessage.Assistant && it.content == "80%" })
        assertTrue(msgs.any { it is AgentMessage.Assistant && it.content == "[выполнено: открыл окно]" })
    }

    // Fix (Finding 2): a stretch of >MAX_HISTORY synthetic notes with no User message anywhere
    // must fall back to a hard cap (drop oldest, keep newest) instead of finding no User boundary
    // and wiping the whole history, including the freshest notes.
    @Test fun trim_falls_back_to_hard_cap_when_no_user_boundary() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Итог"))))
        val orch = orchestrator(backend)
        repeat(25) { orch.noteAction("действие $it") }  // 25 notes, no User message at all
        orch.ask("итог")
        val msgs = backend.requests.single()
        assertTrue(msgs.none { it is AgentMessage.Assistant && it.content == "[выполнено: действие 0]" })
        assertTrue(msgs.any { it is AgentMessage.Assistant && it.content == "[выполнено: действие 24]" })
        // Pin the hard-cap boundary itself. A test that only checks the oldest-absent/newest-present
        // pair also passes under the OLD wipe-at-21 bug: each time size>MAX_HISTORY with no User
        // anywhere, the old algorithm's inner loop scans to the end of the list and wipes the WHOLE
        // history to empty (not just the excess), so only the last few notes appended after the final
        // wipe survive ("действие 21".."действие 24" — verified by tracing the old removeAt(0)-until-
        // User-or-empty loop against this exact 25-call sequence). "действие 0" is still gone and
        // "действие 24" is still present under that bug too, so that pair alone does not fail against
        // it. "действие 6" (the oldest surviving note once the followup ask() itself trims one more
        // to make room for its own User message — MAX_HISTORY=20 keeps действие 6..24 + the User,
        // verified by tracing the fixed hard-cap algorithm) is ABSENT under the old bug (which only
        // has 21..24 by then) — asserting it present catches that regression. "действие 5" (one past
        // the cap boundary on the fixed side) stays absent on both, included as a boundary sanity check.
        assertTrue(msgs.any { it is AgentMessage.Assistant && it.content == "[выполнено: действие 6]" })
        assertTrue(msgs.none { it is AgentMessage.Assistant && it.content == "[выполнено: действие 5]" })
    }

    @Test fun system_prompt_includes_current_date() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val orch = orchestrator(backend)
        clock = java.util.Calendar.getInstance().apply {
            clear(); set(2026, java.util.Calendar.JULY, 5, 12, 0)
        }.timeInMillis
        orch.ask("что там с зарядом")
        // The date moved out of the cached static block into the second system message.
        val system = backend.requests.single()[1] as AgentMessage.System
        assertTrue(system.content.contains("Сегодня 5 июля 2026 года"))
    }

    // The driving hint rides on the user turn, not on the system prompt: system + tools must
    // stay a byte-identical prefix across turns or the provider's prompt cache never hits.
    @Test fun moving_true_tags_the_user_message_not_the_system_prompt() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        val movingBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val moving = AgentOrchestrator(movingBackend, tools, repo, isMoving = { true }).also { it.nowMs = { clock } }
        moving.ask("что там с зарядом")
        val parkedBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val parked = AgentOrchestrator(parkedBackend, tools, repo, isMoving = { false }).also { it.nowMs = { clock } }
        parked.ask("что там с зарядом")

        val movingSystem = movingBackend.requests.single().first() as AgentMessage.System
        val parkedSystem = parkedBackend.requests.single().first() as AgentMessage.System
        assertEquals(parkedSystem.content, movingSystem.content)

        val user = movingBackend.requests.single().last() as AgentMessage.User
        assertEquals("что там с зарядом ${timeTag()} ${AgentOrchestrator.MOVING_TAG}", user.content)
    }

    @Test fun moving_false_by_default_leaves_the_user_message_untagged() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val orch = orchestrator(backend)
        orch.ask("что там с зарядом")
        val user = backend.requests.single().last() as AgentMessage.User
        assertEquals("что там с зарядом ${timeTag()}", user.content)
    }

    private fun localClock(hour: Int, minute: Int): Long = java.util.Calendar.getInstance().apply {
        clear(); set(2026, java.util.Calendar.SEPTEMBER, 25, hour, minute)
    }.timeInMillis

    private fun timeTag(): String =
        "(${AgentOrchestrator.TIME_TAG_PREFIX} " +
            java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(clock)) + ")"

    // The on-car log had the model answer "полночь" at 16:35: it never got the clock.
    @Test fun user_message_carries_local_time() = runTest {
        clock = localClock(16, 35)
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("16:35"))))
        orchestrator(backend).ask("сколько времени")
        val user = backend.requests.single().last() as AgentMessage.User
        assertEquals("сколько времени (время 16:35)", user.content)
    }

    // The time changes every minute; the system messages must not, or the prompt cache misses.
    // (The dynamic message still grows by the day-memory exchange; it just never carries a time.)
    @Test fun system_messages_carry_no_time_across_turns_of_one_day() = runTest {
        clock = localClock(16, 29)
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"), answer("Готово"))))
        val orch = orchestrator(backend)
        orch.ask("какой заряд")
        clock = localClock(16, 42)
        orch.ask("а погода")
        val first = backend.requests[0].filterIsInstance<AgentMessage.System>()
        val second = backend.requests[1].filterIsInstance<AgentMessage.System>()
        assertEquals(2, first.size)
        assertEquals(first[0], second[0])
        assertTrue(second[1].content.startsWith(first[1].content))
        assertFalse((first + second).any { it.content.contains("16:29") || it.content.contains("16:42") })
        assertEquals("а погода (время 16:42)", (backend.requests[1].last() as AgentMessage.User).content)
    }

    // --- Task 9: tool outcomes journal ---

    @Test fun answer_carries_tool_outcomes() = runTest {
        coEvery { tools.execute(match { it.name == "vehicle_control" }) } returns """{"error":"не выполнено"}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall("vehicle_control"), answer("Не получилось"))))
        val r = orchestrator(backend).ask("открой люк") as AgentResult.Answer
        assertEquals(listOf(AgentToolOutcome("vehicle_control", false)), r.tools)
    }

    @Test fun answer_without_tools_has_empty_outcomes() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Привет"))))
        val r = orchestrator(backend).ask("привет") as AgentResult.Answer
        assertEquals(emptyList<AgentToolOutcome>(), r.tools)
    }

    // --- Carried minor from final D1 review (M1): a disabled/unconfigured agent must not
    // swallow NLU traffic during an open follow-up window. ---

    @Test fun disabling_agent_after_question_closes_follow_up_window() = runTest {
        coEvery { repo.isAgentEnabled() } returnsMany listOf(true, false)
        coEvery { tools.schemas() } returns JSONArray()
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Какое окно, водителя или все?"))))
        val orch = AgentOrchestrator(backend, tools, repo).also { it.nowMs = { clock } }
        orch.ask("открой окно")
        assertTrue(orch.expectsFollowUp())
        orch.ask("да, водителя")  // agent disabled mid-window
        assertFalse(orch.expectsFollowUp())
    }

    // --- Task 4: loop detection ---

    @Test
    fun `third identical tool call is not executed and gets synthetic loop error`() = runTest {
        val call = AgentToolCall("c1", "get_vehicle_state", "{}")
        val executedCalls = mutableListOf<AgentToolCall>()
        coEvery { tools.execute(any()) } answers { executedCalls += firstArg<AgentToolCall>(); """{"soc_percent":80}""" }
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall(call), toolCall(call), toolCall(call), answer("готово"),
        )))
        val result = orchestrator(backend).ask("заряд?")
        assertTrue(result is AgentResult.Answer)
        assertEquals(2, executedCalls.size) // tool executed only twice
        // the 3rd round got a synthetic tool message with an error
        val lastToolMsg = backend.requests.last()
            .filterIsInstance<AgentMessage.Tool>().last()
        assertTrue(lastToolMsg.content.contains("уже выполнялся"))
    }

    @Test
    fun `two loop strikes abort the turn`() = runTest {
        val call = AgentToolCall("c1", "get_vehicle_state", "{}")
        coEvery { tools.execute(any()) } returns """{"soc_percent":80}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall(call), toolCall(call), toolCall(call), toolCall(call), answer("недостижимо"),
        )))
        val result = orchestrator(backend).ask("заряд?")
        assertTrue(result is AgentResult.Error)
        assertEquals("Модель зациклилась, попробуй переформулировать", (result as AgentResult.Error).message)
    }

    // Fix (Critical, round 1): on the abort branch the assistant tool_calls message for the
    // *current* round was appended to history before the loop-strike check returned, but the
    // paired Tool message for that round's call (and any later calls in the same multi-call
    // round) was never appended. History is an instance field that survives across ask() calls
    // (TTL-gated, not call-gated), so the very next ask() would replay that dangling
    // Assistant(tool_calls=[...]) with no matching Tool message to an OpenAI-compatible backend,
    // which rejects that shape with HTTP 400.
    @Test
    fun `history stays paired after loop abort so the next ask can reuse it`() = runTest {
        val call1 = AgentToolCall("c1", "get_vehicle_state", "{}")
        val call2 = AgentToolCall("c2", "get_vehicle_state", "{}")
        val call3 = AgentToolCall("c3", "get_vehicle_state", "{}")
        val call4 = AgentToolCall("c4", "get_vehicle_state", "{}")
        coEvery { tools.execute(any()) } returns """{"soc_percent":80}"""
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall(call1), toolCall(call2), toolCall(call3), toolCall(call4), answer("ок"),
        )))
        val orch = orchestrator(backend)
        assertTrue(orch.ask("заряд?") is AgentResult.Error) // aborts on the 2nd loop strike

        orch.ask("ещё раз") // same clock tick: history survives the TTL and is replayed
        val sentHistory = backend.requests.last()
        val toolCallIds = sentHistory.filterIsInstance<AgentMessage.Assistant>()
            .flatMap { it.toolCalls.map { call -> call.id } }
        val toolMsgIds = sentHistory.filterIsInstance<AgentMessage.Tool>().map { it.toolCallId }
        toolCallIds.forEach { id ->
            assertTrue("tool_call id $id has no paired Tool message in history", toolMsgIds.contains(id))
        }
    }

    @Test
    fun `cancelling ask during a tool round rolls history back before next ask`() = runTest {
        val toolStarted = CompletableDeferred<Unit>()
        val releaseTool = CompletableDeferred<Unit>()
        coEvery { tools.execute(any()) } coAnswers {
            toolStarted.complete(Unit)
            releaseTool.await()
            """{"ok":true}"""
        }
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            toolCall(AgentToolCall("c1", "vehicle_control", """{"command":"windows_close_all"}""")),
            answer("Готово"),
        )))
        val orch = orchestrator(backend)

        val job = launch { orch.ask("закрой окна") }
        toolStarted.await()
        job.cancelAndJoin()

        orch.ask("повтори")
        val sentHistory = backend.requests.last()
        val toolCallIds = sentHistory.filterIsInstance<AgentMessage.Assistant>()
            .flatMap { it.toolCalls.map { call -> call.id } }
        val toolMsgIds = sentHistory.filterIsInstance<AgentMessage.Tool>().map { it.toolCallId }
        toolCallIds.forEach { id ->
            assertTrue("tool_call id $id has no paired Tool message in history", toolMsgIds.contains(id))
        }
        assertTrue(sentHistory.none { it is AgentMessage.User && it.content.startsWith("закрой окна") })
    }

    @Test
    fun `different arguments are not treated as a repeat and both execute`() = runTest {
        val call1 = AgentToolCall("c1", "get_vehicle_state", """{"section":"battery"}""")
        val call2 = AgentToolCall("c2", "get_vehicle_state", """{"section":"climate"}""")
        val executedCalls = mutableListOf<AgentToolCall>()
        coEvery { tools.execute(any()) } answers { executedCalls += firstArg<AgentToolCall>(); """{"ok":true}""" }
        val backend = FakeBackend(replies = ArrayDeque(listOf(
            Result.success(AgentReply(null, listOf(call1, call2))), answer("готово"),
        )))
        val result = orchestrator(backend).ask("проверь батарею и климат")
        assertTrue(result is AgentResult.Answer)
        assertEquals(2, executedCalls.size)
    }

    // --- Wave K Task 5: per-turn sentence streaming ---

    @Test
    fun `final answer sentences are forwarded and tail is flushed`() = runTest {
        val backend = FakeBackend(
            replies = ArrayDeque(listOf(Result.success(AgentReply("Заряд 80. Хватит до дома", emptyList())))),
            deltasPerReply = ArrayDeque(listOf(listOf("Заряд 80. ", "Хватит до дома"))),
        )
        val orch = orchestrator(backend)
        val sentences = mutableListOf<String>()
        val r = orch.ask("заряд", onSentence = { s -> sentences += s })
        assertEquals(listOf("Заряд 80.", "Хватит до дома"), sentences)
        assertEquals("Заряд 80. Хватит до дома", (r as AgentResult.Answer).text)
    }

    @Test
    fun `tool round unterminated tail is not spoken`() = runTest {
        coEvery { tools.execute(any()) } returns "{}"
        val toolReply = AgentReply(null, listOf(AgentToolCall("c1", "get_vehicle_state", "{}")))
        val backend = FakeBackend(
            replies = ArrayDeque(listOf(Result.success(toolReply), Result.success(AgentReply("Готово.", emptyList())))),
            deltasPerReply = ArrayDeque(listOf(listOf("Секунду"), listOf("Готово."))),
        )
        val orch = orchestrator(backend)
        val sentences = mutableListOf<String>()
        orch.ask("проверь", onSentence = { s -> sentences += s })
        assertEquals(listOf("Готово."), sentences)
    }

    @Test
    fun `system prompt carries persona block and name`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val identity = { com.bydmate.app.voice.AgentIdentity("Лео", com.bydmate.app.voice.AgentPersona.SNARKY) }
        val orch = AgentOrchestrator(backend, tools, repo, identity = identity).also { it.nowMs = { clock } }
        orch.ask("привет")
        assertEquals(AgentOrchestrator.SYSTEM_PROMPT,
            (backend.requests.single().first() as AgentMessage.System).content)
        val sys = backend.requests.single()[1] as AgentMessage.System
        assertTrue(sys.content.contains("ХАРАКТЕР:"))
        assertTrue(sys.content.contains("Тебя зовут Лео"))
        assertTrue(sys.content.contains("шутку или анекдот"))
        assertFalse(AgentOrchestrator.SYSTEM_PROMPT.contains("ХАРАКТЕР"))
    }

    // Driver facts go last, after the persona block: the static prompt and the persona are the
    // cacheable prefix, the memory block is the part that changes when the driver tells us something.
    @Test
    fun `system prompt appends driver memory after the persona block`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val memory = DriverMemory(prefs = null).also { it.remember("Водителя зовут Андрей") }
        val orch = AgentOrchestrator(backend, tools, repo, memoryBlock = { memory.promptBlock() })
            .also { it.nowMs = { clock } }
        orch.ask("привет")
        val sys = (backend.requests.single()[1] as AgentMessage.System).content
        assertTrue(sys.contains("- Водителя зовут Андрей"))
        // "О ВОДИТЕЛЕ" also occurs inside SYSTEM_PROMPT (the rule that points the model at the
        // section), so pin the section header itself, not the bare words.
        assertTrue(sys.indexOf("О ВОДИТЕЛЕ (факты") > sys.indexOf("ХАРАКТЕР:"))
    }

    // Wave 5: the live history dies five minutes after the last answer, so an exchange the
    // driver refers to hours later can only come back through the day memory block.
    @Test
    fun `an answered turn comes back in the next prompt on the same day`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        val day = DayMemory(prefs = null)
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("Сто двадцать"), answer("Готово"))))
        val orch = AgentOrchestrator(backend, tools, repo, dayMemory = day).also { it.nowMs = { clock } }

        orch.ask("сколько до дома")
        clock += 10 * 60 * 1000L
        orch.ask("а теперь поехали")

        val sys = (backend.requests.last()[1] as AgentMessage.System).content
        assertTrue(sys, sys.contains("сколько до дома"))
        assertTrue(sys, sys.contains("Сто двадцать"))
    }

    @Test
    fun `an automation turn never carries the day memory`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        coEvery { tools.schemas(includeAutomationTools = false) } returns JSONArray()
        val day = DayMemory(prefs = null)
            .also { it.record("сколько до дома", "Сто двадцать", 1_000_000L) }
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("ок"))))
        val orch = AgentOrchestrator(backend, tools, repo, dayMemory = day).also { it.nowMs = { clock } }

        orch.askDetached("утренняя сводка")

        val sys = (backend.requests.single()[1] as AgentMessage.System).content
        assertFalse(sys, sys.contains("сколько до дома"))
    }

    // --- Round A: reply-language directive (AgentIdentity.language) ---

    @Test
    fun `RU identity sends identical system messages to default identity without language directive`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()

        val defaultBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val defaultOrch = AgentOrchestrator(
            defaultBackend, tools, repo,
            identity = { com.bydmate.app.voice.AgentIdentity("", com.bydmate.app.voice.AgentPersona.NAVIGATOR) },
        ).also { it.nowMs = { clock } }
        defaultOrch.ask("какой заряд")

        val ruBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val ruOrch = AgentOrchestrator(
            ruBackend, tools, repo,
            identity = {
                com.bydmate.app.voice.AgentIdentity(
                    "", com.bydmate.app.voice.AgentPersona.NAVIGATOR,
                    language = com.bydmate.app.voice.VoiceLanguage.RU,
                )
            },
        ).also { it.nowMs = { clock } }
        ruOrch.ask("какой заряд")

        val defaultSys = defaultBackend.requests.single().filterIsInstance<AgentMessage.System>()
        val ruSys = ruBackend.requests.single().filterIsInstance<AgentMessage.System>()
        assertEquals(defaultSys, ruSys)
        assertFalse(ruSys.any { it.content.contains("ЯЗЫК:") })
    }

    @Test
    fun `DE identity keeps static system message identical and appends German language directive`() = runTest {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()

        val ruBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val ruOrch = AgentOrchestrator(
            ruBackend, tools, repo,
            identity = {
                com.bydmate.app.voice.AgentIdentity(
                    "", com.bydmate.app.voice.AgentPersona.NAVIGATOR,
                    language = com.bydmate.app.voice.VoiceLanguage.RU,
                )
            },
        ).also { it.nowMs = { clock } }
        ruOrch.ask("какой заряд")

        val deBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Fertig."))))
        val deOrch = AgentOrchestrator(
            deBackend, tools, repo,
            identity = {
                com.bydmate.app.voice.AgentIdentity(
                    "", com.bydmate.app.voice.AgentPersona.NAVIGATOR,
                    language = com.bydmate.app.voice.VoiceLanguage.DE,
                )
            },
        ).also { it.nowMs = { clock } }
        deOrch.ask("wie ist der akku")

        val ruSys = ruBackend.requests.single().filterIsInstance<AgentMessage.System>()
        val deSys = deBackend.requests.single().filterIsInstance<AgentMessage.System>()
        assertEquals(ruSys.first(), deSys.first())
        val lastSys = deSys.last().content
        assertTrue(lastSys, lastSys.contains("ЯЗЫК:"))
        assertTrue(lastSys, lastSys.contains("German"))
        assertTrue(lastSys, lastSys.contains("Отвечай только на этом языке"))
    }

    @Test
    fun `online-only language runs agent even when stored switch is off`() = runTest {
        coEvery { repo.isAgentEnabled() } returns false
        coEvery { tools.schemas() } returns JSONArray()

        val plBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Gotowe."))))
        val plOrch = AgentOrchestrator(
            plBackend, tools, repo,
            identity = {
                com.bydmate.app.voice.AgentIdentity(
                    "", com.bydmate.app.voice.AgentPersona.NAVIGATOR,
                    language = com.bydmate.app.voice.VoiceLanguage.PL,
                )
            },
        ).also { it.nowMs = { clock } }

        val plResult = plOrch.ask("cześć")
        assertTrue("expected non-Disabled result for PL, got $plResult", plResult !is AgentResult.Disabled)
        assertEquals(AgentResult.Answer("Gotowe."), plResult)
        assertEquals(1, plBackend.requests.size)

        val ruBackend = FakeBackend(replies = ArrayDeque(listOf(answer("Готово"))))
        val ruOrch = AgentOrchestrator(
            ruBackend, tools, repo,
            identity = {
                com.bydmate.app.voice.AgentIdentity(
                    "", com.bydmate.app.voice.AgentPersona.NAVIGATOR,
                    language = com.bydmate.app.voice.VoiceLanguage.RU,
                )
            },
        ).also { it.nowMs = { clock } }

        val ruResult = ruOrch.ask("привет")
        assertEquals(AgentResult.Disabled, ruResult)
        assertTrue(ruBackend.requests.isEmpty())
    }
}
