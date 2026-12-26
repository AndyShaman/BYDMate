package com.bydmate.app.voice

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.AgentResult
import com.bydmate.app.agent.AgentTools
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
import org.junit.Assert.assertFalse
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

    @Suppress("LongParameterList") // test rig: one field per collaborator the cases inspect
    private class Rig(
        val controller: VoiceController,
        val asr: FakeContinuousAsr,
        val agent: AgentOrchestrator,
        val dispatcher: ActionDispatcher,
        val tts: TtsEngine,
        val journal: VoiceJournal,
        val context: Context,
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
        appLanguageTag: String = "ru",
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
        val tts = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(false)
            every { speak(any()) } returns true
        }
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
            appStrings = appStringsOver(ctx, languageTag = appLanguageTag),
        )
        return Rig(controller, asr, agent, dispatcher, tts, journal, ctx).also { r ->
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

    private fun navRig(
        language: VoiceLanguage,
        navigatorInstalled: Boolean,
        appLanguageTag: String = "ru",
    ): Pair<Rig, AgentTools> {
        val r = rig(diParsData(soc = 72), language = language, appLanguageTag = appLanguageTag)
        val pm = mockk<PackageManager>(relaxed = true)
        every { r.context.packageManager } returns pm
        every { pm.getLaunchIntentForPackage("ru.yandex.yandexnavi") } returns
            if (navigatorInstalled) mockk<Intent>() else null
        val agentTools = mockk<AgentTools>(relaxed = true)
        every { agentTools.chosenNavigatorPackages() } returns listOf("ru.yandex.yandexnavi")
        r.controller.injectAgentTools(agentTools)
        return r to agentTools
    }

    @Test fun `english open the navigator with no navigator installed speaks EN failed`() {
        val (r, _) = navRig(VoiceLanguage.EN, navigatorInstalled = false)
        r.say("open the navigator")
        awaitTrue { r.shown.get() != null }
        verify(exactly = 1) { r.tts.speak(VoiceLanguage.EN.failed) }
    }

    @Test fun `russian open the navigator with no navigator installed speaks Russian message`() {
        val (r, _) = navRig(VoiceLanguage.RU, navigatorInstalled = false)
        r.say("открой навигатор")
        awaitTrue { r.shown.get() != null }
        verify(exactly = 1) { r.tts.speak("Навигатор не установлен") }
    }

    @Test fun `english route home with address missing speaks EN failed`() {
        val (r, agentTools) = navRig(VoiceLanguage.EN, navigatorInstalled = true)
        coEvery { agentTools.routeHomeWork("home", false) } returns AgentTools.HomeWorkRoute(
            error = "адрес не найден",
            viaPlace = false,
            placeName = "Дом",
            json = """{"error":"адрес не найден"}""",
            addressMissing = true,
        )
        r.say("route home")
        awaitTrue { r.shown.get() != null }
        verify(exactly = 1) { r.tts.speak(VoiceLanguage.EN.failed) }
    }

    @Test fun `russian route home with address missing speaks Russian message`() {
        val (r, agentTools) = navRig(VoiceLanguage.RU, navigatorInstalled = true)
        coEvery { agentTools.routeHomeWork("home", false) } returns AgentTools.HomeWorkRoute(
            error = "адрес не найден",
            viaPlace = false,
            placeName = "Дом",
            json = """{"error":"адрес не найден"}""",
            addressMissing = true,
        )
        r.say("маршрут домой")
        awaitTrue { r.shown.get() != null }
        verify(exactly = 1) {
            r.tts.speak("Адрес «Дом» не найден. Добавь Место «Дом» в BYDMate или сохрани точку «Дом» в навигаторе")
        }
    }

    @Test fun `route home with navigatorNote speaks caveat only when voice language matches app UI language`() {
        val (r, agentTools) = navRig(VoiceLanguage.RU, navigatorInstalled = true, appLanguageTag = "ru")
        val noteRu = "Maps.me открыл точку, маршрут постройте кнопкой"
        coEvery { agentTools.routeHomeWork("home", true) } returns AgentTools.HomeWorkRoute(
            error = null,
            viaPlace = true,
            placeName = "Дом",
            json = """{"ok":true,"navigator_note":"$noteRu"}""",
            navigatorNote = noteRu,
        )
        r.say("поехали домой")
        awaitTrue { r.shown.get() == noteRu }
        verify(exactly = 1) { r.tts.speak(noteRu) }

        // English voice with Russian UI: never speak Russian text aloud, fall back to EN "Done".
        val (enRuRig, enRuTools) = navRig(VoiceLanguage.EN, navigatorInstalled = true, appLanguageTag = "ru")
        coEvery { enRuTools.routeHomeWork("home", true) } returns AgentTools.HomeWorkRoute(
            error = null,
            viaPlace = true,
            placeName = "Дом",
            json = """{"ok":true,"navigator_note":"$noteRu"}""",
            navigatorNote = noteRu,
        )
        enRuRig.say("drive home")
        awaitTrue { enRuRig.shown.get() == noteRu }
        verify(exactly = 0) { enRuRig.tts.speak(noteRu) }
        verify(exactly = 1) { enRuRig.tts.speak(VoiceLanguage.EN.done) }

        // English voice with English UI: languages match, so the English caveat IS spoken aloud.
        val noteEn = "Maps.me opened the pin, tap Route to start"
        val (enEnRig, enEnTools) = navRig(VoiceLanguage.EN, navigatorInstalled = true, appLanguageTag = "en")
        coEvery { enEnTools.routeHomeWork("home", true) } returns AgentTools.HomeWorkRoute(
            error = null,
            viaPlace = true,
            placeName = "Home",
            json = """{"ok":true,"navigator_note":"$noteEn"}""",
            navigatorNote = noteEn,
        )
        enEnRig.say("drive home")
        awaitTrue { enEnRig.shown.get() == noteEn }
        verify(exactly = 1) { enEnRig.tts.speak(noteEn) }
    }

    @Test fun `english offline command done shows English overlay without Russian prefix`() {
        val r = rig(diParsData(soc = 72), language = VoiceLanguage.EN)
        r.say("close the sunroof")
        awaitTrue { r.shown.get() == VoiceOverlayText.done(VoiceLanguage.EN, "close the sunroof") }
    }

    @Test fun `spanish offline command done and question answer show Spanish overlay`() {
        val r = rig(diParsData(soc = 72), language = VoiceLanguage.ES)
        r.say("cierra el techo")
        awaitTrue { r.shown.get() == VoiceOverlayText.done(VoiceLanguage.ES, "cierra el techo") }

        val q = rig(diParsData(soc = 72), language = VoiceLanguage.ES)
        q.say("cuál es la carga")
        awaitTrue { q.shown.get() == "La batería está al 72 por ciento." }
    }

    @Test fun `english open navigator missing shows localized overlay without Cyrillic`() {
        val (r, _) = navRig(VoiceLanguage.EN, navigatorInstalled = false)
        r.say("open the navigator")
        awaitTrue {
            r.shown.get() == VoiceOverlayText.refused(
                VoiceLanguage.EN,
                "open the navigator",
                VoiceOverlayText.noNavigator(VoiceLanguage.EN),
            )
        }
    }

    @Test fun `german agent not configured error shows German overlay without Russian text`() {
        val r = rig(
            diParsData(soc = 72),
            language = VoiceLanguage.DE,
            agentResult = AgentResult.Error(AgentOrchestrator.NOT_CONFIGURED_TEXT),
        )
        r.say("hallo")
        awaitTrue {
            r.shown.get() == VoiceOverlayText.refused(
                VoiceLanguage.DE,
                "hallo",
                VoiceOverlayText.agentNotConfigured(VoiceLanguage.DE),
            )
        }
    }

    @Test fun `spanish route home address missing uses localized Casa name without Cyrillic`() {
        val (r, agentTools) = navRig(VoiceLanguage.ES, navigatorInstalled = true)
        coEvery { agentTools.routeHomeWork("home", false) } returns AgentTools.HomeWorkRoute(
            error = "адрес не найден",
            viaPlace = false,
            placeName = "Дом",
            json = """{"error":"адрес не найден"}""",
            addressMissing = true,
        )
        val phrase = "ruta a casa"
        r.say(phrase)
        awaitTrue {
            r.shown.get() == VoiceOverlayText.refused(
                VoiceLanguage.ES,
                phrase,
                VoiceOverlayText.addressNotFound(VoiceLanguage.ES, "Casa"),
            )
        }
        assertFalse(Regex("[\\u0400-\\u04FF]").containsMatchIn(r.shown.get().orEmpty()))
    }

    @Test fun `english relative temp with unknown acTemp keeps Russian journal reason and shows English overlay`() {
        val r = rig(diParsData(acTemp = null), language = VoiceLanguage.EN)
        val entry = r.say("warmer")

        assertEquals("Не знаю текущую температуру", entry.reason)
        awaitTrue {
            r.shown.get() == VoiceOverlayText.refused(
                VoiceLanguage.EN,
                "warmer",
                VoiceOverlayText.tempUnknown(VoiceLanguage.EN),
            )
        }
    }
}
