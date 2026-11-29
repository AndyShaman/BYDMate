package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.AgentResult
import com.bydmate.app.agent.AgentToolOutcome
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.diagnostics.TraceRecorder
import com.bydmate.app.util.appStringsOver
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * The mic gate while the agent is speaking, through the real GigaAmAsrEngine control flow
 * (PCM -> VAD -> decode, one frame at a time) over fake VadHandle/RecognizerHandle. The test
 * plays the capture thread: [Rig.capture] marks a frame with the controller's capture-time
 * mark on a test clock and queues it, the session consumes the queue at its own pace. No
 * real time is involved; waits are barriers on the engine's per-frame progress.
 */
class VoiceControllerPlaybackGateTest {

    /** Speech is any non-zero frame; the first silent frame after speech closes the segment. */
    private class FakeVad : VadHandle {
        private var speech = false
        private val current = mutableListOf<Float>()
        private val segments = ArrayDeque<FloatArray>()
        // GigaAM asks empty() once more after the frame's last segment: at that point every
        // event of the frame has been handled by the controller.
        val framesDone = MutableStateFlow(0)
        override fun acceptWaveform(samples: FloatArray) {
            speech = samples.any { it != 0f }
            if (speech) current += samples.asList()
            else if (current.isNotEmpty()) { segments.addLast(current.toFloatArray()); current.clear() }
        }
        override fun isSpeechDetected(): Boolean = speech
        override fun empty(): Boolean = segments.isEmpty().also { if (it) framesDone.value++ }
        override fun front(): FloatArray = segments.first()
        override fun pop() { segments.removeFirst() }
        override fun close() = Unit
    }

    /** Decodes the phrase id the speech frames carry; [holdNextDecode] blocks one decode like a
     *  slow GigaAM pass, so the frames captured meanwhile pile up in the capture queue. */
    private class FakeRecognizer(private val phrases: List<String>) : RecognizerHandle {
        @Volatile private var hold: CountDownLatch? = null
        val decodeEntered = CountDownLatch(1)
        fun holdNextDecode(release: CountDownLatch) { hold = release }
        override fun decode(samples: FloatArray): String {
            hold?.let { release ->
                hold = null
                decodeEntered.countDown()
                release.await(WAIT_MS, TimeUnit.MILLISECONDS)
            }
            return phrases[(samples[0] * 32768f).roundToInt() - 1]
        }
        override fun close() = Unit
    }

    @Suppress("LongParameterList") // the controller plus every collaborator a test asserts on
    private inner class Rig(
        val controller: VoiceController,
        val vad: FakeVad,
        val recognizer: FakeRecognizer,
        val tts: TtsEngine,
        val earcon: VoiceEarcon,
        val dispatcher: ActionDispatcher,
        val journal: VoiceJournal,
        val orchestrator: AgentOrchestrator,
        private val mic: Channel<MicFrame<Any?>>,
        private val mark: (ShortArray) -> Any?,
    ) {
        // Frames the controller forwards to the recognizer: FrameMark.gated is true for a frame
        // the playback gate drops.
        private var forwarded = 0

        fun capture(pcm: ShortArray) {
            now += FRAME_MS
            val m = mark(pcm)
            mic.trySend(MicFrame(pcm, m))
            if (!(m as FrameMark).gated) forwarded++
        }

        fun silence(frames: Int = 1) = repeat(frames) { capture(ShortArray(FRAME_SAMPLES)) }

        /** [frames] speech frames carrying [text], without a silent frame after them. */
        fun speech(text: String, frames: Int) {
            val id = (phrases.indexOf(text).takeIf { it >= 0 } ?: phrases.size.also { phrases += text }) + 1
            repeat(frames) { capture(ShortArray(FRAME_SAMPLES) { id.toShort() }) }
        }

        /** Speech frames carrying [text] and the silent frame that ends the segment. */
        fun utter(text: String) {
            speech(text, 3)
            silence()
        }

        /** Barrier: every forwarded frame went through VAD, decode and the event handler. */
        fun sync() = await(vad.framesDone) { it >= forwarded }

        fun close() {
            if (controller.listening.value) controller.onPttPressed()
            await(controller.listening) { !it }
            mic.close()
        }
    }

    @get:Rule val trace = TraceRecorder()

    private val phrases = mutableListOf<String>()
    private val rigs = mutableListOf<Rig>()
    @Volatile private var now = 1_000_000L
    @Volatile private var audible = false
    private val speaking = MutableStateFlow(false)
    // Answers shown in the orb: the agent's answer is shown after it went to TTS.
    private val answersShown = MutableStateFlow(0)

    @After fun tearDown() {
        rigs.forEach { it.close() }
    }

    private fun <T> await(flow: Flow<T>, condition: (T) -> Boolean): T =
        runBlocking { withTimeout(WAIT_MS) { flow.first(condition) } }

    private fun orchestrator(answer: AgentResult = AgentResult.Disabled) = mockk<AgentOrchestrator>().also {
        coEvery { it.ask(any(), any(), any()) } returns answer
        coEvery { it.noteAction(any()) } returns Unit
        coEvery { it.expectsFollowUp() } returns false
        coEvery { it.prewarm() } returns Unit
    }

    private fun rig(orchestrator: AgentOrchestrator = orchestrator(), ttsEnabled: Boolean = false): Rig {
        val vad = FakeVad()
        val recognizer = FakeRecognizer(phrases)
        val asr = GigaAmAsrEngine(
            mockk<GigaAmModelManager>(relaxed = true).also { every { it.isReady() } returns true },
            recognizerFactory = { recognizer },
            vadFactory = { vad },
        )
        val mic = Channel<MicFrame<Any?>>(Channel.UNLIMITED)
        val mark = CompletableDeferred<(ShortArray) -> Any?>()
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        every { audioCapture.captureSession(any(), any<(ShortArray) -> Any?>()) } answers {
            mark.complete(secondArg())
            mic.consumeAsFlow()
        }
        val tts = mockk<TtsEngine>(relaxed = true)
        every { tts.speaking } returns speaking
        every { tts.audible() } answers { audible }
        every { tts.speak(any()) } returns true
        every { tts.startQueue() } returns null
        every { tts.stop() } answers { speaking.value = false; audible = false }
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns ttsEnabled
        val resolver = mockk<VoiceAutomationResolver>()
        coEvery { resolver.match(any()) } returns null
        val context = mockk<Context>(relaxed = true).also {
            every { it.getString(R.string.voice_listening) } returns "Слушаю"
            every { it.getString(R.string.voice_thinking) } returns "Думаю"
        }
        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val journal = VoiceJournal()
        val controller = VoiceController(audioCapture, dispatcher, earcon, gate,
            mockk<AutomationEngine>(relaxed = true), resolver, orchestrator, context,
            tts, journal, asr,
            agentIdentity = { AgentIdentity("Лео", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(context),
            echoFilter = SelfEchoFilter(now = { now }))
        controller.clock = { now }
        controller.updateListeningOverlay = {}
        controller.showListeningOverlay = {}
        controller.hideListeningOverlay = {}
        controller.showHeardHook = {}
        controller.showAnswerHook = { answersShown.value++ }
        controller.clearDialogHook = {}
        controller.onPttPressed()
        val markFn = runBlocking { withTimeout(WAIT_MS) { mark.await() } }
        clearMocks(tts, earcon, answers = false)
        return Rig(controller, vad, recognizer, tts, earcon, dispatcher, journal, orchestrator, mic, markFn)
            .also { rigs += it }
    }

    /** Routes [question] outside playback and waits until the agent's answer went to TTS. */
    private fun Rig.askAgent(question: String) {
        utter(question)
        sync()
        await(answersShown) { it >= 1 }
    }

    // --- Field log 28.09: the driver answers the instant the reply ends, no pause after its echo ---

    @Test fun `a command spoken right after the reply with no pause after its echo is routed once`() {
        val r = rig()

        audible = true
        r.speech("сейчас пять градусов", frames = 3) // the reply's echo, no silent frame after it
        audible = false
        r.speech("закрой окна", frames = 8) // the first frame still falls inside the echo grace
        r.silence()
        r.sync()
        runBlocking { withTimeout(WAIT_MS) { r.controller.routingJobForTest()?.join() } }

        val entries = r.journal.entries.value
        assertEquals(listOf("закрой окна"), entries.map { it.transcript })
        assertEquals(VoiceJournalEntry.Route.NLU, entries.single().route)
        coVerify(exactly = 1) { r.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        coVerify(exactly = 0) { r.orchestrator.ask(any(), any(), any()) }
    }

    // --- 28.09: the echo grace is 200 ms after the last audible frame ---

    @Test fun `speech 150 ms after the last audible frame is dropped, speech from 250 ms is heard`() {
        val r = rig()

        audible = true
        r.silence() // the last audible frame
        audible = false
        now += 50 // off the 100 ms frame grid
        r.speech("открой окна", frames = 1) // +150 ms: inside the echo grace
        r.speech("закрой окна", frames = 3) // +250 ms on: past it
        r.silence()
        r.sync()
        runBlocking { withTimeout(WAIT_MS) { r.controller.routingJobForTest()?.join() } }

        // A forwarded +150 ms frame would open the segment and decode as "открой окна".
        assertEquals(listOf("закрой окна"), r.journal.entries.value.map { it.transcript })
    }

    // --- Review finding 1: the playback window is judged at capture time ---

    @Test fun `agent voice captured during playback is never heard however late it is processed`() {
        val r = rig()
        val release = CountDownLatch(1)
        r.recognizer.holdNextDecode(release)
        r.utter("") // noise before playback, decodes to nothing; its decode blocks the consumer
        assertTrue(r.recognizer.decodeEntered.await(WAIT_MS, TimeUnit.MILLISECONDS))

        audible = true
        r.utter("закрой окна") // the agent's voice, captured while it is audible
        audible = false
        r.silence(10) // a second past the end of playback: well outside the 200 ms echo grace
        release.countDown()
        r.sync()

        assertEquals(null, r.controller.routingJobForTest())
        assertTrue(r.journal.entries.value.isEmpty())
        coVerify(exactly = 0) { r.dispatcher.dispatch(any<ActionDef>(), any()) }
        coVerify(exactly = 0) { r.orchestrator.ask(any(), any(), any()) }
    }

    @Test fun `speech captured inside the echo grace is never heard however late it is processed`() {
        val r = rig()
        val release = CountDownLatch(1)
        r.recognizer.holdNextDecode(release)
        r.utter("") // noise, decodes to nothing
        assertTrue(r.recognizer.decodeEntered.await(WAIT_MS, TimeUnit.MILLISECONDS))

        audible = true
        r.silence() // the last audible frame
        audible = false
        r.speech("закрой окна", frames = 1) // 100 ms after the audio, inside TTS_ECHO_GRACE_MS
        r.silence(10)
        release.countDown()
        r.sync()

        assertTrue(r.journal.entries.value.isEmpty())
        coVerify(exactly = 0) { r.dispatcher.dispatch(any<ActionDef>(), any()) }
    }

    // --- Speech during playback never reaches the recognizer ---

    @Test fun `speech during playback is not routed even when it includes the agent name`() {
        val r = rig()

        audible = true
        r.utter("Лео")
        r.utter("закрой окна")
        audible = false
        r.silence(10)
        r.sync()

        verify(exactly = 0) { r.tts.stop() }
        assertTrue(r.journal.entries.value.isEmpty())
        coVerify(exactly = 0) { r.dispatcher.dispatch(any<ActionDef>(), any()) }
        coVerify(exactly = 0) { r.orchestrator.ask(any(), any(), any()) }
        assertTrue(r.controller.listening.value)
    }

    // --- Review finding 3: a long answer does not eat the driver's waiting time ---

    @Test fun `after an answer longer than the silence timeout the driver gets the full wait`() {
        val r = rig()

        audible = true
        r.silence(400) // 40 s of the agent talking quietly: the VAD hears silence
        audible = false
        r.silence(1) // inside the 200 ms echo grace
        r.silence(299) // 29.9 s of real silence after the answer
        r.sync()
        assertTrue(r.controller.listening.value)

        r.silence()
        await(r.controller.listening) { !it }
    }

    @Test fun `neither a long thinking phase nor a long answer eats the driver's wait after the turn`() {
        val askStarted = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<AgentResult>()
        val orchestrator = orchestrator()
        coEvery { orchestrator.ask(any(), any(), any()) } coAnswers {
            askStarted.complete(Unit)
            answer.await()
        }
        val r = rig(orchestrator)

        r.utter("расскажи про заряд")
        runBlocking { withTimeout(WAIT_MS) { askStarted.await() } }
        val turn = r.controller.routingJobForTest()!!
        r.silence(250) // 25 s of the agent thinking
        r.sync()
        answer.complete(AgentResult.Answer("Заряд восемьдесят процентов."))
        runBlocking { withTimeout(WAIT_MS) { turn.join() } }

        audible = true
        r.silence(310) // 31 s of the agent talking quietly: the VAD hears silence
        audible = false
        r.silence(1) // inside the 200 ms echo grace
        r.silence(299) // 29.9 s of real silence after the answer
        r.sync()
        assertTrue(r.controller.listening.value)

        r.silence()
        await(r.controller.listening) { !it }
    }

    // --- Trace: the playback gate and the route of a phrase, never its text ---

    @Test fun `the trace shows the ptt, the mic gate around playback and where the phrase went`() {
        val r = rig()
        // The session gets its VAD on its own coroutine: wait for that line so the order is fixed.
        runBlocking { withTimeout(WAIT_MS) { while (trace.events().none { "vad-ready" in it }) delay(10) } }

        audible = true
        r.silence() // the last audible frame
        audible = false
        r.silence(2) // +100 ms: playback over, still inside the echo grace; +200 ms: the mic opens
        r.utter("закрой окна")
        r.sync()
        runBlocking { withTimeout(WAIT_MS) { r.controller.routingJobForTest()?.join() } }

        val events = trace.events().map {
            it.replace(Regex(""" asr_ms=\d+"""), "").replace(Regex(""" ms=\d+"""), " ms=N")
        }
        assertEquals(
            listOf(
                "user   ptt listening=false #1",
                "voice  session-start #2 by=#1",
                "voice  vad-ready ms=N prebuilt=false #3",
                "voice  tts-start #4",
                "voice  mic-gated #5",
                "voice  tts-end #6",
                "voice  mic-open after_ms=200 #7",
                "voice  heard route=nlu #8 by=#2",
            ),
            events.take(8),
        )
        assertTrue(events[8], events[8].startsWith("voice  result route=nlu outcome="))
        assertTrue(events[8], events[8].endsWith(" #9 by=#8"))
        assertTrue(events.none { it.contains("закрой") })
    }

    // --- Name phrases while busy do not cancel a pending play_music auto-close ---

    @Test fun `name phrase while agent is busy does not cancel pending play_music auto-close`() {
        val nextAsk = CompletableDeferred<Unit>()
        val orchestrator = orchestrator()
        var asks = 0
        coEvery { orchestrator.ask(any(), any(), any()) } coAnswers {
            if (++asks == 1) {
                AgentResult.Answer("Включаю.", listOf(AgentToolOutcome("play_music", true)))
            } else {
                nextAsk.complete(Unit)
                CompletableDeferred<Unit>().await() // a slow tool round
                AgentResult.Disabled
            }
        }
        val r = rig(orchestrator, ttsEnabled = true)
        every { r.tts.speak(any()) } answers { speaking.value = true; true }

        r.askAgent("поставь что-нибудь")
        // Both the dialog clear and the play_music auto-close now wait for the reply to end.
        await(speaking.subscriptionCount) { it >= 2 }
        r.silence(5) // the reply is still being synthesized: nothing audible past the echo grace
        r.utter("расскажи про заряд")
        runBlocking { withTimeout(WAIT_MS) { nextAsk.await() } }
        r.utter("Лео")
        r.sync()

        assertEquals(1, r.controller.droppedWhileBusyForTest())
        assertTrue(r.journal.entries.value.none { it.refusal == "barge_in" })
        verify(exactly = 0) { r.tts.stop() }
        assertTrue(r.controller.listening.value)

        speaking.value = false
        await(r.controller.listening) { !it }
    }

    // --- Capture-time echo check across slow recognition ---

    @Test fun `C1 one-word echo captured right after gate opens stays filtered after 3s decode`() {
        val orchestrator = orchestrator(AgentResult.Answer("Окна закрыты"))
        val r = rig(orchestrator, ttsEnabled = true)

        r.askAgent("что с окнами")
        runBlocking { withTimeout(WAIT_MS) { r.controller.routingJobForTest()?.join() } }
        clearMocks(r.orchestrator, answers = false)

        audible = true
        r.silence() // audible frame: sets wasAudible and lastSpeakingSeenMs
        audible = false
        r.silence() // +100ms: triggers onPlaybackEnd(); still inside 200ms echo grace
        r.silence() // +200ms: gate opens

        val release = CountDownLatch(1)
        r.recognizer.holdNextDecode(release)
        r.utter("закрыты")
        assertTrue(r.recognizer.decodeEntered.await(WAIT_MS, TimeUnit.MILLISECONDS))
        now += 3_000L
        release.countDown()
        r.sync()
        runBlocking { withTimeout(WAIT_MS) { r.controller.routingJobForTest()?.join() } }

        val entry = r.journal.entries.value.first() // the journal keeps the newest entry first
        assertEquals(VoiceJournalEntry.Route.REFUSED, entry.route)
        assertEquals(VoiceRefusal.ECHO, entry.refusal)
        assertEquals("закрыты", entry.transcript)
        coVerify(exactly = 0) { r.orchestrator.ask(any(), any(), any()) }
    }

    @Test fun `C2 one-word command captured 2s after playback end is routed after 3s decode`() {
        val orchestrator = orchestrator(AgentResult.Answer("Окна закрыты"))
        val r = rig(orchestrator, ttsEnabled = true)

        r.askAgent("что с окнами")
        runBlocking { withTimeout(WAIT_MS) { r.controller.routingJobForTest()?.join() } }
        clearMocks(r.orchestrator, answers = false)

        audible = true
        r.silence()
        audible = false
        r.silence() // triggers onPlaybackEnd()
        r.silence(20) // 2.0 s after playback end, past the 1.5 s single-word window

        val release = CountDownLatch(1)
        r.recognizer.holdNextDecode(release)
        r.utter("закрыты")
        assertTrue(r.recognizer.decodeEntered.await(WAIT_MS, TimeUnit.MILLISECONDS))
        now += 3_000L
        release.countDown()
        r.sync()
        runBlocking { withTimeout(WAIT_MS) { r.controller.routingJobForTest()?.join() } }

        val entry = r.journal.entries.value.first() // the journal keeps the newest entry first
        assertEquals(VoiceJournalEntry.Route.AGENT, entry.route)
        assertTrue(entry.refusal != VoiceRefusal.ECHO)
        coVerify(exactly = 1) { r.orchestrator.ask("закрыты", any(), any()) }
    }

    // The capture age is taken when the echo check runs, so a slow start of the routing turn
    // (dispatch, overlay update) does not push the phrase past the single-word window.
    @Test fun `C3 one-word echo stays filtered when the routing turn starts late`() {
        val orchestrator = orchestrator(AgentResult.Answer("Окна закрыты"))
        val r = rig(orchestrator, ttsEnabled = true)

        r.askAgent("что с окнами")
        runBlocking { withTimeout(WAIT_MS) { r.controller.routingJobForTest()?.join() } }
        clearMocks(r.orchestrator, answers = false)

        audible = true
        r.silence()
        audible = false
        r.silence() // triggers onPlaybackEnd()
        r.silence() // gate opens

        r.controller.showHeardHook = { now += 1_400L } // the turn's start runs late
        r.utter("закрыты")
        r.sync()
        runBlocking { withTimeout(WAIT_MS) { r.controller.routingJobForTest()?.join() } }

        val entry = r.journal.entries.value.first() // the journal keeps the newest entry first
        assertEquals(VoiceRefusal.ECHO, entry.refusal)
        coVerify(exactly = 0) { r.orchestrator.ask(any(), any(), any()) }
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val FRAME_SAMPLES = 1600 // 100 ms at 16 kHz, like AudioCapture's reads
        const val FRAME_MS = 100L
    }
}
