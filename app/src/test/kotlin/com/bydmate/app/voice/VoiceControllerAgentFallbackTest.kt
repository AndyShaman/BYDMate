package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.AgentResult
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.util.appStringsOver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Coverage for the LLM-agent fallback wired into VoiceController's continuous-session
 * transcript path (Task 6): an utterance the local NLU/automation resolvers cannot match is
 * handed to AgentOrchestrator.ask(). Each test drives the continuous session with a single
 * scripted ContinuousAsrEvent.Utterance.
 */
class VoiceControllerAgentFallbackTest {

    /** A relaxed TtsEngine mock's `speaking` StateFlow<Boolean> property, being a mocked
     *  interface itself, has no real backing state -- its collect() completes without ever
     *  emitting. VoiceController's scheduleClear() awaits `speaking.first { !it }` after every
     *  terminal outcome, so an unstubbed `speaking` throws NoSuchElementException on that
     *  background job. A real StateFlow backing it (already false) lets first{} match immediately. */
    private fun quietTtsEngine(): TtsEngine = mockk<TtsEngine>(relaxed = true) {
        every { speaking } returns MutableStateFlow(false)
    }

    private class FakeContinuousAsr : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        override fun isReady(): Boolean = true
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = events
    }

    /** Polls [condition] instead of a blind Thread.sleep -- deterministic-ish and fails fast in
     *  the common case. VoiceController's coroutine scope is a real, non-injected
     *  CoroutineScope(SupervisorJob()) with no test-dispatcher seam, so true virtual-time control
     *  (runTest) is not available without changing the production constructor; this is the closest
     *  practical alternative. */
    private fun awaitTrue(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        if (!condition()) fail("condition not met within ${timeoutMs}ms")
    }

    /** `listening` flips true synchronously inside onPttPressed(), before the session coroutine
     *  has actually started running on its dispatcher -- so waiting on `listening` alone races
     *  with FakeContinuousAsr's collector subscribing. subscriptionCount is the real barrier: a
     *  tryEmit before any collector attaches (replay = 0) is simply lost. */
    private fun awaitSubscribed(events: MutableSharedFlow<*>) = awaitTrue { events.subscriptionCount.value >= 1 }

    /** Same idea as [awaitTrue] but for a block of mockk verifications, which throw
     *  AssertionError on mismatch rather than returning a Boolean. */
    private fun awaitVerify(timeoutMs: Long = 10_000L, block: () -> Unit) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastError: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                block()
                return
            } catch (t: Throwable) {
                lastError = t
                Thread.sleep(20)
            }
        }
        block() // let the final failure surface with mockk's own message
        lastError?.let { throw it }
    }

    /** End-of-routing barrier: the utterance is journaled AND the routing job's finally has run
     *  (routingJob is assigned before the job starts and cleared only in that finally), so the
     *  whole agent turn -- ask, speak, queue, orb, journal -- is over. "Nothing happened" and
     *  "exactly once" checks run after it, never after a fixed sleep. */
    private fun awaitRouted(controller: VoiceController, journal: VoiceJournal) =
        awaitTrue { journal.entries.value.isNotEmpty() && controller.routingJobForTest() == null }

    private fun makeController(
        agentOrchestrator: AgentOrchestrator,
        dispatcher: ActionDispatcher = mockk(relaxed = true),
        ttsEnabled: Boolean = false,
        ttsEngine: TtsEngine = quietTtsEngine(),
        journal: VoiceJournal = VoiceJournal(),
        agentIdentity: () -> AgentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
        continuousAsr: ContinuousAsr = FakeContinuousAsr(),
    ): VoiceController {
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns ttsEnabled

        val audioCapture = mockk<AudioCapture>(relaxed = true)
        every { audioCapture.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { /* empty — completes immediately */ }

        val earcon = mockk<VoiceEarcon>(relaxed = true)

        val automationEngine = mockk<AutomationEngine>(relaxed = true)
        val automationResolver = mockk<VoiceAutomationResolver>()
        coEvery { automationResolver.match(any()) } returns null

        // Default: no pending agent question (individual tests override AFTER construction).
        coEvery { agentOrchestrator.expectsFollowUp() } returns false

        return VoiceController(audioCapture, dispatcher, earcon, gate,
            automationEngine, automationResolver, agentOrchestrator, mockk<Context>(relaxed = true), ttsEngine, journal, continuousAsr,
            agentIdentity = agentIdentity,
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(mockk<Context>(relaxed = true)))
    }

    @Test fun `agent Answer becomes AgentAnswer state, earcon ok, orchestrator called once`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Answer("Заряд 80%")

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr)
        val presentedCount = AtomicInteger(0)
        val presentedText = AtomicReference<String?>(null)
        controller.showAnswerHook = { text -> presentedCount.incrementAndGet(); presentedText.set(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(VoiceUiState.AgentAnswer("Заряд 80%"), controller.state.value)
        coVerify(exactly = 1) { agentOrchestrator.ask("навигатор", any(), any()) }
        assertEquals(1, presentedCount.get())
        assertEquals("Заряд 80%", presentedText.get())
    }

    @Test fun `agent Disabled degrades to pre-agent NotUnderstood`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Disabled

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr)
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(VoiceUiState.NotUnderstood("навигатор"), controller.state.value)
    }

    @Test fun `agent Error maps to Blocked with the agent message`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Error("нет сети")

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(VoiceUiState.Blocked("нет сети"), controller.state.value)
    }

    @Test fun `recognized final never reaches the agent fallback`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Answer("не должно вызваться")

        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)

        // "закрой окна" resolves to a built-in command ("车窗关闭"), so the fast-path handles it.
        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal, dispatcher = dispatcher, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitRouted(controller, journal)

        coVerify(exactly = 0) { agentOrchestrator.ask(any(), any(), any()) }
    }

    // NOTE: a "blank final transcript reaches agentFallback and gets a spoken/orb Не понял"
    // test previously lived here. On the continuous path SelfEchoFilter.isEcho() unconditionally
    // treats an empty-after-normalization transcript as garbage echo (see SelfEchoFilter.kt) and
    // routeUtterance() returns before agentFallback() is ever reached, and AgentNameMatcher.
    // stripLeadingName() deliberately leaves a name-only utterance unchanged (never reduces it to
    // blank) -- so agentFallback's own isBlank() branch (VoiceController.kt:624) is structurally
    // unreachable from the continuous session. No continuous equivalent exists; removed rather
    // than re-plumbed. See vosk-task-2-report.md for the full trace.

    @Test fun `agent answer is spoken when tts enabled`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Answer("ответ")
        val ttsEngine = quietTtsEngine()

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val presentedCount = AtomicInteger(0)
        controller.showAnswerHook = { presentedCount.incrementAndGet() }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        verify { ttsEngine.speak("ответ") }
        assertEquals(1, presentedCount.get())
    }

    @Test fun `agent answer is not spoken when tts disabled`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Answer("ответ")
        val ttsEngine = quietTtsEngine()

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = false, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val presentedCount = AtomicInteger(0)
        controller.showAnswerHook = { presentedCount.incrementAndGet() }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        verify(exactly = 0) { ttsEngine.speak(any()) }
        assertEquals(1, presentedCount.get())
    }

    // --- Task 2: VoiceJournal wiring on the agent path ---

    @Test fun `agent Answer records an AGENT-OK journal entry, orb dialog shown exactly once`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Answer("Заряд 80%")
        val journal = VoiceJournal()

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr,
        )
        val answerCount = AtomicInteger(0)
        controller.showAnswerHook = { answerCount.incrementAndGet() }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        val entry = journal.entries.value.first()
        assertEquals(VoiceJournalEntry.Route.AGENT, entry.route)
        assertEquals(VoiceJournalEntry.Outcome.OK, entry.outcome)
        // The Answer branch feeds the orb directly (not through announce()) — must not double-fire.
        assertEquals(1, answerCount.get())
    }

    /** Wave 1: the journal entry carries the tools that ran and the spoken answer, so the
     *  diagnostic dump can show what the agent actually did, not just that it replied. */
    @Test fun `agent Answer journal entry carries tool outcomes and the answer text`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Answer(
            "Окна закрыты",
            listOf(
                com.bydmate.app.agent.AgentToolOutcome("get_vehicle_state", true),
                com.bydmate.app.agent.AgentToolOutcome("vehicle_control", false),
            ),
        )
        val journal = VoiceJournal()

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        val entry = journal.entries.value.first()
        assertEquals("Окна закрыты", entry.answer)
        assertEquals(listOf("get_vehicle_state", "vehicle_control"), entry.tools.map { it.name })
        assertEquals(listOf(true, false), entry.tools.map { it.ok })
    }

    @Test fun `agent Error records an AGENT-ERROR journal entry with the agent message as reason`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Error("нет сети")
        val journal = VoiceJournal()

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        val entry = journal.entries.value.first()
        assertEquals(VoiceJournalEntry.Route.AGENT, entry.route)
        assertEquals(VoiceJournalEntry.Outcome.ERROR, entry.outcome)
        assertEquals("нет сети", entry.reason)
    }

    @Test fun `agent Disabled shows the not-understood orb dialog exactly once`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Disabled

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr)
        val answerCount = AtomicInteger(0)
        val answerText = AtomicReference<String?>(null)
        controller.showAnswerHook = { text -> answerCount.incrementAndGet(); answerText.set(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(1, answerCount.get())
        assertEquals("Не понял: «навигатор»", answerText.get())
    }

    @Test fun `agent Error shows the block orb dialog with the agent message exactly once`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Error("нет сети")

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr)
        val answerCount = AtomicInteger(0)
        val answerText = AtomicReference<String?>(null)
        controller.showAnswerHook = { text -> answerCount.incrementAndGet(); answerText.set(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(1, answerCount.get())
        assertEquals("Услышал: «навигатор». Отказ: нет сети", answerText.get())
    }

    // NOTE: "blank final transcript shows the not-understood orb dialog exactly once" and
    // "blank final transcript speaks Не понял when tts enabled" previously lived here (Task 4:
    // every terminal outcome is also spoken, not only shown as an overlay). Removed for the same
    // reason as the third blank-transcript test above -- agentFallback's isBlank() branch is
    // unreachable from the continuous session, so there is nothing left for these to exercise.

    @Test fun `starting a session stops ongoing tts`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Disabled
        val ttsEngine = quietTtsEngine()

        val controller = makeController(
            agentOrchestrator = agentOrchestrator, ttsEngine = ttsEngine,
        )
        controller.onPttPressed()

        awaitVerify { verify { ttsEngine.stop() } }
    }

    // --- Task 5: pending agent question outranks NLU ---

    @Test fun `follow-up answer bypasses NLU and reaches the agent verbatim`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        // "закрой все окна" is NLU-resolvable — with a pending agent question it must
        // NOT dispatch; it is the answer to the question.
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, dispatcher = dispatcher, continuousAsr = fakeAsr)
        coEvery { agentOrchestrator.expectsFollowUp() } returns true
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Answer("Готово")

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой все окна"))
        awaitRouted(controller, journal)

        coVerify(exactly = 1) { agentOrchestrator.ask("закрой все окна", any(), any()) }
        coVerify(exactly = 0) { dispatcher.dispatch(any(), any()) }
    }

    // --- Wave K, Task 6: streaming reply sentences into the TTS queue and orb ---

    @Test fun `streamed sentences go to queue and final speak is skipped`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val queue = mockk<TtsEngine.SpeechQueue>(relaxed = true)
        every { ttsEngine.startQueue() } returns queue
        every { queue.enqueue(any()) } returns true
        coEvery { agentOrchestrator.ask(any(), any(), any()) } coAnswers {
            val onSentence = thirdArg<((String) -> Unit)?>()
            onSentence?.invoke("Первое.")
            onSentence?.invoke("Второе.")
            AgentResult.Answer("Первое. Второе.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        verify { queue.enqueue("Первое.") }
        verify { queue.enqueue("Второе.") }
        verify { queue.finish() }
        verify(exactly = 0) { ttsEngine.speak(any()) }
    }

    @Test fun `no streamed sentences falls back to legacy speak`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        every { ttsEngine.startQueue() } returns null
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Answer("Ответ.")

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        verify { ttsEngine.speak("Ответ.") }
    }

    @Test fun `queue failing to start falls back to legacy speak even with streamed sentences`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        every { ttsEngine.startQueue() } returns null
        coEvery { agentOrchestrator.ask(any(), any(), any()) } coAnswers {
            val onSentence = thirdArg<((String) -> Unit)?>()
            onSentence?.invoke("Первое.")
            onSentence?.invoke("Второе.")
            AgentResult.Answer("Первое. Второе.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        // The queue never started, so the turn must not go silent: legacy speak() takes over.
        verify { ttsEngine.speak("Первое. Второе.") }
    }

    @Test fun `overlay is updated incrementally then with final text`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        every { ttsEngine.startQueue() } returns null
        coEvery { agentOrchestrator.ask(any(), any(), any()) } coAnswers {
            val onSentence = thirdArg<((String) -> Unit)?>()
            onSentence?.invoke("Первое.")
            AgentResult.Answer("Первое. Второе.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = false, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val answerHookCalls = mutableListOf<String>()
        controller.showAnswerHook = { text -> answerHookCalls.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(listOf("Первое.", "Первое. Второе."), answerHookCalls)
    }

    @Test fun `filler goes to the TTS queue only and never into the orb answer text`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val queue = mockk<TtsEngine.SpeechQueue>(relaxed = true)
        every { ttsEngine.startQueue() } returns queue
        every { queue.enqueue(any()) } returns true
        coEvery { agentOrchestrator.ask(any(), any(), any()) } coAnswers {
            secondArg<((String) -> Unit)?>()?.invoke("Сейчас посмотрю.")
            thirdArg<((String) -> Unit)?>()?.invoke("Нашёл.")
            AgentResult.Answer("Нашёл.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val answerHookCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answerHookCalls.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("что там на трассе"))
        // The final showAnswerHook call is the last step of the answer branch.
        awaitTrue { answerHookCalls.size == 2 }

        verify { queue.enqueue("Сейчас посмотрю.") }
        verify { queue.enqueue("Нашёл.") }
        assertEquals(listOf("Нашёл.", "Нашёл."), answerHookCalls.toList())
        verify(exactly = 0) { ttsEngine.speak(any()) }
    }

    // The filler must not itself count as the answer being queued: if it is accepted but the
    // answer sentence is then rejected by the queue, the driver must still hear the real answer
    // via the legacy speak() fallback, not just the filler.
    @Test fun `filler accepted, answer sentence rejected, final answer still spoken via fallback`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val queue = mockk<TtsEngine.SpeechQueue>(relaxed = true)
        every { ttsEngine.startQueue() } returns queue
        every { queue.enqueue("Сейчас посмотрю.") } returns true
        every { queue.enqueue("Нашёл.") } returns false
        every { ttsEngine.speak(any()) } returns true
        coEvery { agentOrchestrator.ask(any(), any(), any()) } coAnswers {
            secondArg<((String) -> Unit)?>()?.invoke("Сейчас посмотрю.")
            thirdArg<((String) -> Unit)?>()?.invoke("Нашёл.")
            AgentResult.Answer("Нашёл.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val answerHookCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answerHookCalls.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("что там на трассе"))
        // The final showAnswerHook call carries result.text, right after the speak() fallback --
        // same completion signal as "filler goes to the TTS queue only" above.
        awaitTrue { answerHookCalls.size == 2 }

        verify { queue.enqueue("Сейчас посмотрю.") }
        verify { queue.enqueue("Нашёл.") } // the answer sentence was attempted, not skipped
        verify(exactly = 1) { ttsEngine.speak("Нашёл.") }
    }

    @Test fun `with TTS off there is no filler at all`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val fillerCallback = AtomicReference<((String) -> Unit)?>({ _ -> })
        coEvery { agentOrchestrator.ask(any(), any(), any()) } coAnswers {
            fillerCallback.set(secondArg<((String) -> Unit)?>())
            thirdArg<((String) -> Unit)?>()?.invoke("Нашёл.")
            AgentResult.Answer("Нашёл.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator,
            ttsEnabled = false, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val answerHookCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answerHookCalls.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("что там на трассе"))
        awaitTrue { answerHookCalls.size == 2 }

        assertEquals(null, fillerCallback.get())
        assertEquals(listOf("Нашёл.", "Нашёл."), answerHookCalls.toList())
        verify(exactly = 0) { ttsEngine.startQueue() }
    }

    // Hard stop (orb press) aborts the answer mid-stream: the half answer leaves the dialog (it
    // would flash again on the next open), the turn is journaled as a hard stop, never a barge-in.
    @Test fun `hard stop mid-stream clears the half answer and journals a hard stop`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val askStarted = java.util.concurrent.CountDownLatch(1)
        coEvery { agentOrchestrator.ask(any(), any(), any()) } coAnswers {
            thirdArg<((String) -> Unit)?>()?.invoke("Маршрут проходит")
            askStarted.countDown()
            kotlinx.coroutines.awaitCancellation()
        }
        coEvery { agentOrchestrator.noteAction(any()) } returns Unit

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator,
            journal = journal,
            continuousAsr = fakeAsr,
            agentIdentity = { AgentIdentity("Лео", AgentPersona.NAVIGATOR) },
        )
        val shown = AtomicReference<String?>(null)
        controller.showAnswerHook = { text -> shown.set(text) }
        val cleared = java.util.concurrent.atomic.AtomicBoolean(false)
        controller.clearDialogHook = { cleared.set(true); shown.set(null) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("расскажи про маршрут"))
        awaitTrue { shown.get() != null }

        controller.onPttPressed()

        awaitTrue { !controller.listening.value && controller.routingJobForTest() == null }
        assertTrue(cleared.get())
        assertEquals(null, shown.get())
        awaitTrue { journal.entries.value.any { it.refusal == VoiceRefusal.HARD_STOP } }
        assertTrue(journal.entries.value.none { it.refusal == "barge_in" })
    }

    private val longAnswer = "Маршрут проходит через центр, дальше по набережной. ".repeat(4)

    // A driver with TTS off has to READ the answer: a long one must stay up long enough for that,
    // so the dwell scales with its length instead of the fixed six seconds.
    @Test fun `a long unspoken answer stays on screen past the fixed dwell`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Answer(longAnswer)
        coEvery { agentOrchestrator.noteAction(any()) } returns Unit

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, ttsEnabled = false, continuousAsr = fakeAsr)
        controller.dialogClearDelayMs = 50L
        val cleared = java.util.concurrent.atomic.AtomicBoolean(false)
        val shown = AtomicReference<String?>(null)
        controller.clearDialogHook = { cleared.set(true) }
        controller.showAnswerHook = { text -> shown.set(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("расскажи про маршрут"))
        awaitTrue { shown.get() != null }

        Thread.sleep(600)
        assertTrue("the answer was cleared before it could be read", !cleared.get())
    }

    // Spoken aloud, the same answer keeps the fixed dwell after the speech ends: the driver
    // listened to it, there is nothing left to read.
    @Test fun `a spoken answer keeps the fixed dwell`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Answer(longAnswer)
        coEvery { agentOrchestrator.noteAction(any()) } returns Unit
        val ttsEngine = quietTtsEngine()
        every { ttsEngine.startQueue() } returns null
        every { ttsEngine.speak(any()) } returns true

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, ttsEnabled = true,
            ttsEngine = ttsEngine, continuousAsr = fakeAsr)
        controller.dialogClearDelayMs = 50L
        val cleared = java.util.concurrent.atomic.AtomicBoolean(false)
        controller.clearDialogHook = { cleared.set(true) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("расскажи про маршрут"))

        awaitTrue { cleared.get() }
    }

    // --- Round A: spoken outcomes in the voice language ---

    @Test fun `DE identity speaks DE notUnderstood when agent is disabled`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Disabled
        val ttsEngine = quietTtsEngine()
        val spoken = io.mockk.slot<String>()
        every { ttsEngine.speak(capture(spoken)) } returns true

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.DE) },
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("was ist das"))
        awaitRouted(controller, journal)

        val ruPool = (0 until 500)
            .map { AgentPersona.NAVIGATOR.spokenPhrase("Не понял", kotlin.random.Random(it)) }
            .toSet()
        assertEquals(VoiceLanguage.DE.notUnderstood, spoken.captured)
        assertTrue(spoken.captured !in ruPool)
    }

    @Test fun `DE identity speaks DE failed when agent returns Error`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Error("network")
        val ttsEngine = quietTtsEngine()
        val spoken = io.mockk.slot<String>()
        every { ttsEngine.speak(capture(spoken)) } returns true

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.DE) },
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("was ist das"))
        awaitRouted(controller, journal)

        val ruPool = (0 until 500)
            .map { AgentPersona.NAVIGATOR.spokenPhrase("Не получилось", kotlin.random.Random(it)) }
            .toSet()
        assertEquals(VoiceLanguage.DE.failed, spoken.captured)
        assertTrue(spoken.captured !in ruPool)
    }

    @Test fun `RU identity still speaks Russian persona phrases on agent Disabled and Error`() {
        val ruNotUnderstoodPool = (0 until 500)
            .map { AgentPersona.NAVIGATOR.spokenPhrase("Не понял", kotlin.random.Random(it)) }
            .toSet()
        val ruFailedPool = (0 until 500)
            .map { AgentPersona.NAVIGATOR.spokenPhrase("Не получилось", kotlin.random.Random(it)) }
            .toSet()

        // Disabled path
        run {
            val agentOrchestrator = mockk<AgentOrchestrator>()
            coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Disabled
            val ttsEngine = quietTtsEngine()
            val spoken = io.mockk.slot<String>()
            every { ttsEngine.speak(capture(spoken)) } returns true
            val fakeAsr = FakeContinuousAsr()
            val journal = VoiceJournal()
            val controller = makeController(
                agentOrchestrator = agentOrchestrator, journal = journal,
                ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
                agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.RU) },
            )
            controller.onPttPressed()
            awaitTrue { controller.listening.value }
            awaitSubscribed(fakeAsr.events)
            fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
            awaitRouted(controller, journal)

            assertTrue(spoken.captured in ruNotUnderstoodPool)
            assertTrue(spoken.captured != VoiceLanguage.DE.notUnderstood)
        }

        // Error path
        run {
            val agentOrchestrator = mockk<AgentOrchestrator>()
            coEvery { agentOrchestrator.ask(any(), any(), any()) } returns AgentResult.Error("нет сети")
            val ttsEngine = quietTtsEngine()
            val spoken = io.mockk.slot<String>()
            every { ttsEngine.speak(capture(spoken)) } returns true
            val fakeAsr = FakeContinuousAsr()
            val journal = VoiceJournal()
            val controller = makeController(
                agentOrchestrator = agentOrchestrator, journal = journal,
                ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
                agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.RU) },
            )
            controller.onPttPressed()
            awaitTrue { controller.listening.value }
            awaitSubscribed(fakeAsr.events)
            fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
            awaitRouted(controller, journal)

            assertTrue(spoken.captured in ruFailedPool)
            assertTrue(spoken.captured != VoiceLanguage.DE.failed)
        }
    }
}
