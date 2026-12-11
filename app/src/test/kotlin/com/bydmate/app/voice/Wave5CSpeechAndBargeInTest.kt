package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.DriverMemory
import com.bydmate.app.agent.SentenceChunker
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Wave5CSpeechAndBargeInTest {

    private class FakeContinuousAsr : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        override fun isReady(): Boolean = true
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> =
            flow { emitAll(events) }
    }

    private fun awaitTrue(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        if (!condition()) fail("condition not met within ${timeoutMs}ms")
    }

    private fun awaitVerify(timeoutMs: Long = 10_000L, block: () -> Unit) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                block()
                return
            } catch (_: Throwable) {
                Thread.sleep(20)
            }
        }
        block()
    }

    private fun awaitSubscribed(events: MutableSharedFlow<*>) =
        awaitTrue { events.subscriptionCount.value >= 1 }

    private fun makeController(
        continuousAsr: ContinuousAsr,
        dispatcher: ActionDispatcher = mockk(relaxed = true),
        ttsEngine: TtsEngine = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(false)
            every { audible() } returns false
        },
        earcon: VoiceEarcon = mockk(relaxed = true),
        journal: VoiceJournal = VoiceJournal(),
    ): VoiceController {
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns true
        every { gate.closeAfterCommand() } returns false

        val audioCapture = mockk<AudioCapture>(relaxed = true)
        every { audioCapture.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { /* empty pcm */ }

        val automationResolver = mockk<VoiceAutomationResolver>(relaxed = true)
        coEvery { automationResolver.match(any()) } returns null

        val agentOrchestrator = mockk<AgentOrchestrator>(relaxed = true)
        coEvery { agentOrchestrator.expectsFollowUp() } returns false

        return VoiceController(
            audioCapture, dispatcher, earcon, gate,
            mockk<AutomationEngine>(relaxed = true), automationResolver, agentOrchestrator,
            mockk<Context>(relaxed = true), ttsEngine, journal,
            continuousAsr,
            agentIdentity = { AgentIdentity("Джез", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = mockk(relaxed = true),
        )
    }

    @Test fun `SpokenTextSanitizer strips markdown URLs and emoji`() {
        val raw = "# Заголовок\n- **Заряд** *батареи* `80%`, [подробнее](https://example.com) https://byd.example/a 🔋 ✅"
        val out = SpokenTextSanitizer.sanitize(raw, language = VoiceLanguage.RU, expandUnits = false)

        assertFalse(out, out.contains("**"))
        assertFalse(out, out.contains("*"))
        assertFalse(out, out.contains("`"))
        assertFalse(out, out.contains("#"))
        assertFalse(out, out.contains("https://"))
        assertFalse(out, out.contains("🔋"))
        assertFalse(out, out.contains("✅"))
        assertFalse(out, out.startsWith("- ") || out.contains("\n- "))
        assertTrue(out, out.contains("Заголовок"))
        assertTrue(out, out.contains("Заряд"))
        assertTrue(out, out.contains("подробнее"))
    }

    @Test fun `SpokenTextSanitizer expands Russian automotive units when enabled and preserves when disabled`() {
        val text = "Расход 18.5 кВт·ч, климат 22 °C, скорость 60 км/ч, давление 250 кПа, разброс 14 мВ, HUD"
        val expanded = SpokenTextSanitizer.sanitize(text, language = VoiceLanguage.RU, expandUnits = true)

        assertTrue(expanded, expanded.contains("киловатт"))
        assertTrue(expanded, expanded.contains("градус"))
        assertTrue(expanded, expanded.contains("километров в час"))
        assertTrue(expanded, expanded.contains("килопаскал"))
        assertTrue(expanded, expanded.contains("милливольт"))
        assertTrue(expanded, expanded.lowercase().contains("хад"))

        val preserved = SpokenTextSanitizer.sanitize(text, language = VoiceLanguage.RU, expandUnits = false)
        assertTrue(preserved, preserved.contains("кВт·ч"))
        assertTrue(preserved, preserved.contains("°C"))
        assertTrue(preserved, preserved.contains("км/ч"))
        assertTrue(preserved, preserved.contains("кПа"))
        assertTrue(preserved, preserved.contains("мВ"))
        assertTrue(preserved, preserved.contains("HUD"))
    }

    @Test fun `SentenceChunker splits first long sentence on comma after position 35`() {
        val c = SentenceChunker()
        val longSentence = "До ближайшей быстрой зарядки примерно двадцать пять километров, а до дома хватит с запасом."
        val out = c.feed(longSentence)

        assertEquals(1, out.size)
        assertTrue(out[0], out[0].contains("До ближайшей") && out[0].contains("километров"))
        assertFalse(out[0], out[0].contains("хватит"))
        assertEquals("а до дома хватит с запасом.", c.flush())
    }

    @Test fun `SentenceChunker ignores decimal comma and does not split second sentence on comma`() {
        val c1 = SentenceChunker()
        val decimalText = "Температура в салоне сейчас ровно 22,5 и ехать ещё примерно пятьдесят минут"
        assertTrue(c1.feed(decimalText).isEmpty())
        assertEquals(decimalText, c1.flush())

        val c2 = SentenceChunker()
        assertEquals(listOf("Короткое первое предложение."), c2.feed("Короткое первое предложение. "))
        val second = "Во втором длинном предложении тоже есть длинная часть до запятой, но она не режется по запятой"
        assertTrue(c2.feed(second).isEmpty())
        assertEquals(second, c2.flush())
    }

    @Test fun `DriverPreferenceResolver applies climate_pref and seat_pref to offline commands`() {
        val mem = DriverMemory(prefs = null)
        mem.remember("21°C", slot = DriverMemory.Slot.CLIMATE_PREF)
        assertEquals("自动空调+设置温度21", DriverPreferenceResolver.applyToOfflineCommand("自动空调", mem))

        mem.remember("21 градус", slot = DriverMemory.Slot.CLIMATE_PREF)
        assertEquals("自动空调+设置温度21", DriverPreferenceResolver.applyToOfflineCommand("自动空调", mem))

        mem.remember("подогрев 3", slot = DriverMemory.Slot.SEAT_PREF)
        assertEquals("主驾座椅加热3档", DriverPreferenceResolver.applyToOfflineCommand("主驾座椅加热1档", mem))

        mem.remember("3", slot = DriverMemory.Slot.SEAT_PREF)
        assertEquals("主驾座椅加热3档", DriverPreferenceResolver.applyToOfflineCommand("主驾座椅加热1档", mem))
    }

    @Test fun `DriverPreferenceResolver leaves commands unchanged when slot missing or out of range`() {
        val empty = DriverMemory(prefs = null)
        assertEquals("自动空调", DriverPreferenceResolver.applyToOfflineCommand("自动空调", empty))
        assertEquals("主驾座椅加热1档", DriverPreferenceResolver.applyToOfflineCommand("主驾座椅加热1档", empty))

        empty.remember("99°C", slot = DriverMemory.Slot.CLIMATE_PREF)
        assertEquals("自动空调", DriverPreferenceResolver.applyToOfflineCommand("自动空调", empty))
    }

    @Test fun `VoiceController PTT barge-in stops audible TTS plays earcon start and stays listening`() {
        val fakeAsr = FakeContinuousAsr()
        val ttsEngine = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(false)
            every { audible() } returns false
        }
        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val controller = makeController(fakeAsr, ttsEngine = ttsEngine, earcon = earcon)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        clearMocks(earcon, ttsEngine, answers = false, recordedCalls = true, childMocks = false)

        every { ttsEngine.audible() } returns true
        controller.onPttPressed()

        verify(atLeast = 1) { ttsEngine.stop() }
        verify(exactly = 1) { earcon.start() }
        verify(exactly = 0) { earcon.off() }
        assertTrue(controller.listening.value)

        every { ttsEngine.audible() } returns false
        controller.onPttPressed()
        awaitTrue { !controller.listening.value }
    }

    @Test fun `VoiceController PTT stops session when TTS is not audible`() {
        val fakeAsr = FakeContinuousAsr()
        val ttsEngine = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(false)
            every { audible() } returns false
        }
        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val controller = makeController(fakeAsr, ttsEngine = ttsEngine, earcon = earcon)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }

        controller.onPttPressed()
        awaitTrue { !controller.listening.value }
        awaitVerify { verify(exactly = 1) { earcon.off() } }
    }

    @Test fun `VoiceController calls earcon busy when utterance is dropped while busy`() {
        val fakeAsr = FakeContinuousAsr()
        val dispatcher = mockk<ActionDispatcher>()
        val dispatchStarted = CompletableDeferred<Unit>()
        val releaseDispatch = CompletableDeferred<Unit>()
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } coAnswers {
            dispatchStarted.complete(Unit)
            releaseDispatch.await()
            DispatchResult(true)
        }
        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val journal = VoiceJournal()
        val controller = makeController(fakeAsr, dispatcher = dispatcher, earcon = earcon, journal = journal)

        controller.onPttPressed()
        awaitSubscribed(fakeAsr.events)
        clearMocks(earcon, answers = false, recordedCalls = true, childMocks = false)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { dispatchStarted.isCompleted }
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("открой люк"))
        awaitTrue { controller.droppedWhileBusyForTest() == 1 }
        awaitVerify { verify(exactly = 1) { earcon.busy() } }

        releaseDispatch.complete(Unit)
        awaitTrue { journal.entries.value.size == 1 }
        controller.onPttPressed()
        awaitTrue { !controller.listening.value }
    }

    @Test fun `VoiceEarcon exposes busy and start cues`() {
        val earcon = VoiceEarcon()
        earcon.busy()
        earcon.start()
    }
}
