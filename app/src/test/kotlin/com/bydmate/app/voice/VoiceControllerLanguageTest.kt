package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.AgentResult
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.remote.diParsData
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
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * Language routing in [VoiceController]: English parses offline commands and answers read
 * questions in English; online-only languages bypass offline parsing and fall back to the agent.
 */
class VoiceControllerLanguageTest {

    private class FakeContinuousAsr : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        override fun isReady(): Boolean = true
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = events
    }

    private class Rig(
        val controller: VoiceController,
        val asr: FakeContinuousAsr,
        val agent: AgentOrchestrator,
        val dispatcher: ActionDispatcher,
        val tts: TtsEngine,
        val journal: VoiceJournal,
    ) {
        val shown = AtomicReference<String?>(null)
    }

    private fun awaitTrue(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        fail("condition not met within ${timeoutMs}ms")
    }

    private fun rig(
        snapshot: DiParsData?,
        language: VoiceLanguage = VoiceLanguage.RU,
        rangeKm: Double? = null,
        agentResult: AgentResult = AgentResult.Disabled,
    ): Rig {
        val gate = mockk<VoiceGate> {
            every { isEnabled() } returns true
            every { vehicleSnapshot() } returns snapshot
            every { snapshotAgeMs() } returns 1_000L
            every { rangeKm() } returns rangeKm
            every { ttsEnabled() } returns true
        }
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        every { audioCapture.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { }
        val resolver = mockk<VoiceAutomationResolver>()
        coEvery { resolver.match(any()) } returns null
        val agent = mockk<AgentOrchestrator>(relaxed = true)
        coEvery { agent.ask(any(), any(), any()) } returns agentResult
        coEvery { agent.expectsFollowUp() } returns false
        val ctx = mockk<Context>(relaxed = true)
        val tts = mockk<TtsEngine>(relaxed = true) { every { speaking } returns MutableStateFlow(false) }
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val asr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = VoiceController(
            audioCapture, dispatcher, mockk(relaxed = true), gate,
            mockk<AutomationEngine>(relaxed = true), resolver, agent, ctx, tts, journal, asr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = language) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(ctx),
        )
        return Rig(controller, asr, agent, dispatcher, tts, journal).also { r ->
            controller.showAnswerHook = { r.shown.set(it) }
        }
    }

    private fun Rig.say(text: String): VoiceJournalEntry {
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitTrue { asr.events.subscriptionCount.value >= 1 }
        asr.events.tryEmit(ContinuousAsrEvent.Utterance(text))
        awaitTrue { journal.entries.value.isNotEmpty() }
        return journal.entries.value.first()
    }

    @Test fun `english identity dispatches offline command without agent`() {
        val r = rig(diParsData(soc = 72), language = VoiceLanguage.EN)
        val entry = r.say("close the sunroof")

        assertEquals(VoiceJournalEntry.Route.NLU, entry.route)
        assertEquals(VoiceJournalEntry.Outcome.OK, entry.outcome)
        coVerify(exactly = 1) { r.dispatcher.dispatch(match { it.command == "天窗打开0" }, any()) }
        coVerify(exactly = 0) { r.agent.ask(any(), any(), any()) }
    }

    @Test fun `english identity answers read question in english without agent`() {
        val r = rig(diParsData(soc = 72), language = VoiceLanguage.EN)
        val entry = r.say("what is the battery charge")

        assertEquals(VoiceJournalEntry.Route.NLU, entry.route)
        assertEquals(VoiceJournalEntry.Outcome.OK, entry.outcome)
        assertEquals("ask:soc", entry.command)
        assertEquals("The battery is at 72 percent.", entry.answer)
        awaitTrue { r.shown.get() == "The battery is at 72 percent." }
        verify { r.tts.speak("The battery is at 72 percent.") }
        coVerify(exactly = 0) { r.agent.ask(any(), any(), any()) }
        coVerify(exactly = 0) { r.dispatcher.dispatch(any<ActionDef>(), any()) }
    }

    @Test fun `online only language sends russian phrase to agent without dispatching`() {
        val r = rig(diParsData(soc = 72), language = VoiceLanguage.DE, agentResult = AgentResult.Answer("Verstanden."))
        val entry = r.say("закрой люк")

        assertEquals(VoiceJournalEntry.Route.AGENT, entry.route)
        assertEquals(VoiceRefusal.UNRECOGNIZED, entry.refusal)
        coVerify(exactly = 0) { r.dispatcher.dispatch(any<ActionDef>(), any()) }
        coVerify(exactly = 1) { r.agent.ask("закрой люк", any(), any()) }
    }
}
