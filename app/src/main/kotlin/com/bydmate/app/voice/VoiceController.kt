package com.bydmate.app.voice

import android.content.Context
import android.util.Log
import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.AgentResult
import com.bydmate.app.agent.AgentTools
import com.bydmate.app.agent.AgentTrace
import com.bydmate.app.agent.DriverMemory
import com.bydmate.app.voice.online.TtsRouter
import com.bydmate.app.voice.online.effectiveTtsSource
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.VoiceFireResult
import com.bydmate.app.R
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.overlay.ListeningOverlay
import com.bydmate.app.util.AppStrings
import com.bydmate.app.util.appLocalizedContext
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@Suppress("LargeClass") // the whole voice session: capture marks, ASR events, routing, agent turns
class VoiceController @Inject @Suppress("LongParameterList") constructor( // Hilt-injected dependencies
    private val audioCapture: AudioCapture,
    private val actionDispatcher: ActionDispatcher,
    private val earcon: VoiceEarcon,
    private val gate: VoiceGate,
    private val automationEngine: AutomationEngine,
    private val automationResolver: VoiceAutomationResolver,
    private val agentOrchestrator: AgentOrchestrator,
    @ApplicationContext private val context: Context,
    private val ttsEngine: TtsEngine,
    private val journal: VoiceJournal,
    private val continuousAsr: ContinuousAsr,
    private val agentIdentity: () -> AgentIdentity,
    private val ttsModelManager: TtsModelManager,
    private val ruStressMarker: RuStressMarker,
    private val selectedTtsVoice: () -> TtsVoice,
    private val appStrings: AppStrings,
    private val echoFilter: SelfEchoFilter = SelfEchoFilter(),
    private val autoVoiceDuck: AutoVoiceDuck = AutoVoiceDuck.OFF,
) {
    // Method injection, like AgentTools.injectSplit: keeps every existing constructor call intact.
    // The offline «домой» and «открой навигатор» run the agent's own navigation code through it.
    private lateinit var agentTools: AgentTools

    @Inject
    internal fun injectAgentTools(tools: AgentTools) {
        agentTools = tools
    }

    // Method injection too; null in tests that do not care, so the session start just skips it.
    @Volatile private var voiceModelDownloads: VoiceModelDownloads? = null

    @Inject
    internal fun injectVoiceModelDownloads(downloads: VoiceModelDownloads) {
        voiceModelDownloads = downloads
    }

    @Volatile private var voiceSamples: VoiceSamples? = null

    @Inject
    internal fun injectVoiceSamples(samples: VoiceSamples) {
        voiceSamples = samples
    }

    @Volatile private var driverMemory: DriverMemory? = null

    @Inject
    internal fun injectDriverMemory(memory: DriverMemory) {
        driverMemory = memory
    }

    // Process-lifetime scope (@Singleton): intentionally never cancelled.
    private val scope = CoroutineScope(SupervisorJob())
    private val _state = MutableStateFlow<VoiceUiState>(VoiceUiState.Idle)
    val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    // Continuous session indicator (Wave B), consumed by the listening-widget UI. Distinct from
    // [state], which flashes each utterance's terminal outcome and resets independently.
    private val _listening = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = _listening.asStateFlow()

    private val busy = AtomicBoolean(false)
    @Volatile private var sessionJob: Job? = null
    // Android 10 head units: the press is waiting for the ASR warm-up (startContinuousSessionWhenWarm).
    @Volatile private var warmupJob: Job? = null
    @Volatile private var routingJob: Job? = null
    @Volatile private var cancellableAskJob: Job? = null
    // Busy drops are Log.i-only by contract (no journal/earcon/state change), so tests have no
    // observable signal that the sequential collect consumed a dropped utterance; this counter
    // is that signal. @Volatile: written by the collect coroutine, read from the test thread.
    @Volatile private var droppedWhileBusy = 0

    /** The utterance being routed: when routing started (dispatch latency in the journal) and,
     *  once no local resolver claimed it, why it went to the agent. Routing is sequential (one
     *  routingJob at a time), so a single slot is enough. [heardId] is its trace event, the
     *  cause of everything the turn does. */
    private data class Turn(val startedAtMs: Long = 0L, val agentReason: String? = null, val heardId: Long = 0L)
    @Volatile private var turn = Turn()

    // Trace event of the running continuous session, and why it is being stopped.
    @Volatile private var sessionTraceId = 0L
    @Volatile private var stopReason: String? = null

    /**
     * Returns true when any voice session is active: the continuous GigaAM session (sets both
     * _listening and busy for its whole duration), or the brief window the "model not ready"
     * branch of onPttPressed() holds busy while it journals and announces the failure.
     * Used by VoiceAutomationActions to gate speak/agent_query actions.
     */
    fun sessionActive(): Boolean = listening.value || busy.get()

    /** Test seams, same rationale as [lastSpeakingSeenMs]: deterministic await conditions
     *  instead of fixed sleeps, no public API surface added. */
    internal fun routingJobForTest(): Job? = routingJob
    internal fun droppedWhileBusyForTest(): Int = droppedWhileBusy
    internal fun warmupJobForTest(): Job? = warmupJob
    // Hard-stop contract: orb press (stopContinuousSession) cancels routingJob immediately.
    // A vehicle-write unit that has already started runs to completion regardless — VehicleApiImpl
    // wraps composite (window fan-out, fridge preset) and seat (switch+level) write sequences in
    // withContext(NonCancellable), so a cancellation mid-sequence can never leave the car
    // half-commanded. processingUtterance is retained as a flag for the busy-drop path.
    @Volatile private var processingUtterance = false
    private val stopRequested = AtomicBoolean(false)
    // Playback window of the continuous session: while our own TTS is audible and for
    // TTS_ECHO_GRACE_MS after it, the mic hears the agent's voice too, and the car has no working
    // echo cancellation. Frames captured in the window never reach the recognizer: the echo would
    // open a VAD segment, and a driver answering without a pause would be glued into it and lost
    // with it. Stamped two ways:
    // (1) at call time, right after ttsEngine.speak() returns true (announce()/agent answer) --
    // this is the floor, since we always know when we start our own TTS, and it also covers a
    // short utterance that starts AND ends entirely between two mic frames, which would otherwise
    // never be observed. speak() returning false (blank text, or engine not ready -- e.g. voice
    // not downloaded) means no audio was actually enqueued, so no stamp: a playback window for a
    // no-op would swallow the start of the user's next phrase for nothing.
    // (2) in the capture-time frame mark for every frame where ttsEngine.audible() reads
    // true, which extends the stamp across longer utterances (no collect()-based watcher --
    // collecting a StateFlow can conflate a fast true->false->true transition away, silently
    // missing a window; reading .value per frame always reflects that exact instant).
    // inPlaybackWindow() stays true for TTS_ECHO_GRACE_MS after this timestamp.
    // 0 outside a continuous session -- inPlaybackWindow() then always reports false, so the legacy
    // one-shot path (whose mic already closed before it speaks) is never affected.
    // internal (not private): lets tests await the exact moment either stamp fires as a
    // deterministic condition, instead of a fixed sleep -- no public API surface added.
    @Volatile internal var lastSpeakingSeenMs: Long = 0L

    // Test seam: the clock of the playback window.
    internal var clock: () -> Long = System::currentTimeMillis

    // Session auto-close waiting for the reply to end (play_music, the close-after-command toggle,
    // the driver's own request); a new phrase cancels all but play_music.
    // One pending close at a time: reason and job live in one holder.
    private class PendingClose(val reason: String, val job: Job)
    @Volatile private var pendingClose: PendingClose? = null

    // After a terminal state (Done/NotUnderstood/Blocked) the voice UI state auto-returns to Idle
    // so it never sticks (the "не распознал" red used to stay forever). Kept short so it
    // feels instant. resetGen invalidates a pending reset once a newer session owns the state
    // machine; the busy check stops a stale reset from firing mid-session.
    @Volatile private var resetJob: Job? = null
    private val resetGen = AtomicInteger(0)
    // Test seam — overridable so unit tests need not wait the full delay.
    internal var idleResetDelayMs: Long = IDLE_RESET_DELAY_MS

    // Wave D2: the orb dialog block ("Ты: …" / "Агент: …") is cleared this long after the spoken
    // answer finishes (or after it is shown, if TTS is off). Overridable so unit tests need not wait
    // the full 6s -- mirrors idleResetDelayMs above.
    internal var dialogClearDelayMs: Long = DIALOG_CLEAR_MS

    // Pending orb-dialog clear scheduled after a terminal answer; cancelled by a new utterance so the
    // block never collapses mid-conversation. Only ever touched from scheduleClear/cancelScheduledClear.
    @Volatile private var clearJob: Job? = null

    // Test seams — real impl shows/updates/hides the persistent "Слушаю"/"Думаю" pill for the
    // whole continuous-session lifetime (Wave B indication).
    internal var showListeningOverlay: suspend (String) -> Unit = { text -> ListeningOverlay.show(context, text) }
    internal var updateListeningOverlay: (String) -> Unit = { text -> ListeningOverlay.update(text) }
    internal var hideListeningOverlay: () -> Unit = { ListeningOverlay.hide() }

    // Test seams — the running orb dialog block (Wave D2): the recognized user phrase ("Ты: …"),
    // the agent/command answer ("Агент: …"), and clearing both. All three are no-op-safe when the
    // orb is not shown (they only mutate state the dialog window observes). Mirror the overlay seams.
    internal var showHeardHook: (String) -> Unit = { text -> ListeningOverlay.showHeard(text) }
    internal var showAnswerHook: (String) -> Unit = { text -> ListeningOverlay.showAnswer(text) }
    internal var clearDialogHook: () -> Unit = { ListeningOverlay.clearDialog() }

    /** Speak a short phrase for every session outcome (not only agent answers).
     *  Overlay text stays detailed; the spoken phrase is terse for the road. */
    private suspend fun announce(overlay: String, spoken: String, done: Boolean = false) {
        // Hard stop gate: never start a new announcement after the orb went off — the callers'
        // runCatching wrappers swallow the cancellation that would otherwise stop this path.
        // coroutineContext.isActive is the per-turn mark: a cancelled routing turn stays
        // cancelled even after a following session has reset the global stopRequested flag.
        if (stopRequested.get() || !currentCoroutineContext().isActive) return
        var didSpeak = false
        if (gate.ttsEnabled()) {
            // Stamp at the moment we ourselves start TTS, not only from the mic filter's
            // per-frame read of ttsEngine.speaking: a short utterance that starts AND ends
            // entirely between two mic frames (see lastSpeakingSeenMs above) would otherwise
            // never get stamped at all, since speaking never reads true on any frame. Only
            // stamp when speak() actually enqueued playback -- see lastSpeakingSeenMs above.
            val identity = agentIdentity()
            val phrase = if (identity.language == VoiceLanguage.RU) {
                identity.persona.spokenPhrase(spoken, gender = identity.gender)
            } else {
                identity.language.outcome(spoken) ?: spoken
            }
            if (runCatching { ttsEngine.speak(phrase) }.getOrDefault(false)) {
                noteOwnSpeech(phrase)
                didSpeak = true
            }
        }
        // Orb dialog: mirror the detailed overlay text into the "Агент: …" row, then arm the clear.
        // Placed here so every announce() terminal (command outcomes + agent Disabled/Error) feeds the
        // orb; the agent Answer branch, which does not call announce(), does the same two calls itself.
        showAnswerHook(overlay)
        scheduleClear(overlay, didSpeak)
        if (done) closeAfterCommand(overlay, didSpeak)
    }

    /** Everything the agent hands to TTS: the echo filter's memory and the playback-window stamp
     *  (see [lastSpeakingSeenMs]). */
    private fun noteOwnSpeech(text: String) {
        echoFilter.noteSpoken(text)
        lastSpeakingSeenMs = clock()
    }

    /** Records one journal entry + matching logcat lines for a terminal voice-session outcome.
     *  The Chinese command string (if any) belongs only in [logMsg], never in the entry — its
     *  fields stay user-displayable for the debug journal screen. An entry with [asrMs] belongs
     *  to a routed utterance and gets its dispatch latency stamped here. */
    private fun record(entry: VoiceJournalEntry, logMsg: String) {
        val startedAt = turn.startedAtMs
        val e = if (entry.asrMs != null && startedAt > 0L) entry.copy(dispatchMs = entry.timestampMs - startedAt) else entry
        journal.add(e)
        Log.i(TAG, logLine(e))
        Log.i(TAG, logDetail(logMsg))
        Trace.event(TraceArea.VOICE, "result", "route" to e.route.code, "outcome" to e.outcome, "reason" to e.refusal,
            by = if (e.asrMs != null) turn.heardId else null)
    }

    /** Supertonic voices need a side-loaded dictionary for uppercase stress marking. This runs
     *  out-of-band so a missing network/dict never blocks recognition; [TtsModelManager] itself
     *  no-ops when the file is already present and fails soft when it cannot be fetched. */
    private fun ensureSupertonicStressDict() {
        val voice = runCatching { selectedTtsVoice() }.getOrDefault(TtsVoiceCatalog.byId(TtsModelManager.DEFAULT_VOICE_ID))
        if (voice.engine != TtsVoiceEngine.SUPERTONIC) return
        scope.launch {
            if (ttsModelManager.ensureStressDict(voice)) ruStressMarker.preload()
        }
    }

    /** PTT toggle (Wave B): no session running -> start one (continuous GigaAM session when the
     *  model is ready, whatever the app language: voice is always Russian), else report the
     *  missing model without starting a session (#87); a continuous session already listening
     *  -> stop it immediately (barge-in stops TTS too). */
    fun onPttPressed() {
        val ptt = Trace.event(TraceArea.USER, "ptt", "listening" to _listening.value)
        if (!gate.isEnabled()) {
            Trace.event(TraceArea.VOICE, "ptt-ignored", "reason" to "voice-off", by = ptt)
            return
        }
        // Android 10 head units: the warm-up job starts the session off the main thread. Until it
        // is done a press is dropped: the session may already be listening while its job is not
        // assigned yet, and a stop would miss it.
        if (warmupJob?.isActive == true) {
            Trace.event(TraceArea.VOICE, "ptt-ignored", "reason" to "warming", by = ptt)
            return
        }
        if (_listening.value) {
            if (runCatching { ttsEngine.audible() }.getOrDefault(false)) {
                bargeInPlayback(ptt)
            } else {
                stopContinuousSession("ptt")
            }
            return
        }
        if (continuousAsr.isReady()) {
            if (continuousAsr.requiresWarmBeforeListening() && !continuousAsr.isWarm()) {
                startContinuousSessionWhenWarm(ptt)
            } else {
                startContinuousSession(ptt)
            }
        } else {
            // ASR not ready (offline model missing for RU/EN, or cloud key / VAD missing for
            // online languages): preserve the degraded UX -- overlay + journal ERROR.
            if (!busy.compareAndSet(false, true)) return
            // A prior continuous-session hard stop (stopContinuousSession()) leaves stopRequested
            // set; only startContinuousSession() used to clear it. Without this reset, announce()
            // below would silently suppress this branch's overlay+speech forever for a user who
            // can never start a continuous session again to reset the flag (I-1).
            stopRequested.set(false)
            val identity = agentIdentity()
            val msgRes = if (identity.language.offline) {
                R.string.voice_error_model_missing
            } else {
                R.string.voice_error_cloud_stt_missing
            }
            val msg = appStrings.get(msgRes)
            // The message is in the UI language; only Russian speaks it verbatim, other voice
            // languages speak their own terse failed phrase.
            val spoken = if (identity.language == VoiceLanguage.RU) msg else identity.language.failed
            _state.value = VoiceUiState.NotUnderstood("")
            record(
                VoiceJournalEntry(transcript = "", route = VoiceJournalEntry.Route.REFUSED, detail = "",
                    outcome = VoiceJournalEntry.Outcome.ERROR, reason = msg, refusal = VoiceRefusal.MODEL_MISSING),
                if (identity.language.offline) "GigaAM model not ready" else "Cloud STT not ready"
            )
            busy.set(false)
            scheduleIdleReset()
            scope.launch { announce(msg, spoken) }
        }
    }

    /** Android 10 head units (see [ContinuousAsr.requiresWarmBeforeListening]): the start cue and
     *  the mic wait until the recognizer and the VAD are built, or the driver's first words go
     *  to a mic that is not open yet. The pill answers the press at once in its "Думаю" look.
     *  A warm-up that could not finish still starts the session: its own build then either
     *  works or reports the failure the usual way. */
    private fun startContinuousSessionWhenWarm(cause: Long) {
        warmupJob = scope.launch(Dispatchers.IO) {
            runCatching { showListeningOverlay(appStrings.get(R.string.voice_thinking)) }
            val startedMs = System.currentTimeMillis()
            runCatching { continuousAsr.warmUp() }
            val waitedMs = System.currentTimeMillis() - startedMs
            val warm = continuousAsr.isWarm()
            Log.i(TAG, "warm-up before listening: ${waitedMs}ms warm=$warm")
            Trace.event(TraceArea.VOICE, "warm-wait", "ms" to waitedMs, "warm" to warm, by = cause)
            if (gate.isEnabled()) {
                runCatching { updateListeningOverlay(appStrings.get(R.string.voice_listening)) }
                startContinuousSession(cause)
            } else {
                runCatching { hideListeningOverlay() }
            }
        }
    }

    /** Continuous PTT-toggled session (Wave B): one long-lived mic capture feeds VAD-segmented
     *  utterances into the shared NLU/agent router (routeUtterance), so a follow-up question from
     *  the agent keeps listening for free — the loop just collects again. Auto-stops after
     *  SILENCE_AUTOSTOP_MS of continuous silence (Wave P: no session cap). */
    private fun startContinuousSession(cause: Long) {
        if (!busy.compareAndSet(false, true)) {
            Trace.event(TraceArea.VOICE, "ptt-ignored", "reason" to "busy", by = cause)
            return
        }
        val traceId = Trace.event(TraceArea.VOICE, "session-start", by = cause)
        sessionTraceId = traceId
        stopReason = null
        ensureSupertonicStressDict()
        // A voice archive that moved on (TtsVoice.archiveRevision) is fetched out-of-band, like
        // the stress dictionary above: the old voice keeps speaking until the new one lands.
        voiceModelDownloads?.updateOutdatedTts()
        voiceModelDownloads?.migrateRussianAsr()
        // Cancel any preview sample still queued or decoding before barge-in stops TTS.
        runCatching { voiceSamples?.stop() }
        // Barge-in: kill any ongoing TTS so it neither talks over the user nor bleeds into capture.
        runCatching { ttsEngine.stop() }
        lastSpeakingSeenMs = 0L
        processingUtterance = false
        routingJob = null
        cancellableAskJob = null
        stopRequested.set(false)
        _state.value = VoiceUiState.Listening
        earcon.ok()
        // Duck the music the instant the orb appears -- captureSession's own duck fires only after
        // the GigaAM recognizer is constructed (~1.3 s, field defect APK 337). duckMusic() is
        // idempotent (volume already at the duck target returns null), so the inner call becomes
        // a no-op and this early saved volume is the one restored at session teardown.
        // #353: first ask the firmware to duck the stock assistant's way (session coroutine
        // below); once a car is known not to take it, the duck stays right here.
        val askFirmwareDuck = autoVoiceDuck.mayApply()
        val syncDuck = if (askFirmwareDuck) null else runCatching { audioCapture.duckMusic() }.getOrNull()
        // Warm the model and online-voice connections while the driver is still speaking: a cold
        // turn otherwise pays DNS + TLS on both hosts inside the reply latency.
        runCatching { if (gate.ttsEnabled()) ttsEngine.prewarmNetwork() }
        scope.launch { runCatching { agentOrchestrator.prewarm() } }
        val entered = AtomicBoolean(false)
        val launchedJob = scope.launch(start = CoroutineStart.LAZY) {
            entered.set(true)
            val session = coroutineContext[Job]
            var duckLease: AutoVoiceDuck.Lease? = null
            var lastEventMs = System.currentTimeMillis()
            var wasAudible = false   // capture thread only
            var micGated = false     // capture thread only
            val echoTail = EchoTailMeter() // capture thread only
            // Silence for the auto-stop: the agent's turn does not count (routing here, playback
            // never reaches the recognizer at all), and the countdown starts over once the turn
            // is over, so neither a long thinking phase nor a long answer eats the driver's
            // waiting time after it. Derived from GigaAM's cumulative SilenceTick, which restarts
            // at every SpeechStart.
            var silentMs = 0L
            var lastTickSilentMs = 0L
            var inAgentTurn = false
            // A session that heard speech but never got a phrase out of it is journaled, so the
            // road-noise case ("nothing happened") shows up in the voice history.
            var heardSpeech = false
            var utterances = 0
            var decodeFailures = 0
            var lastForwardedCapturedAtMs: Long? = null
            try {
                // Bail straight into finally if stopContinuousSession() cancelled this job before
                // it entered, so firmware duck and overlay are not touched on a dead session.
                ensureActive()
                // Before the orb: the duck must not wait for the overlay (bounded by the duck's
                // budget). Applied = STREAM_MUSIC is left alone (its volume is the amp's); otherwise
                // the duck runs the media duck as before and gives it back on deactivate.
                duckLease = if (askFirmwareDuck) {
                    runCatching { autoVoiceDuck.activate(audioCapture::duckMusic, audioCapture::restoreMusic) }
                        .getOrNull()
                } else null
                ensureActive()
                runCatching { showListeningOverlay(appStrings.get(R.string.voice_listening)) }
                // Wave P: no session cap; silence auto-stop below is the only auto-exit.
                // The mark runs on the capture thread when the frame is read, not when it is
                // processed: frames pile up in the capture channel while GigaAM decodes, and a
                // frame the agent's voice was captured in must stay gated however late it comes.
                val pcm = audioCapture.captureSession(maxMs = Long.MAX_VALUE) { samples ->
                    // Read the real, physical playback signal each frame (see
                    // lastSpeakingSeenMs above for why not a collect()-based watcher):
                    // audible(), not the logical speaking flag, which is deliberately held
                    // true across a whole streamed reply (including silent tool rounds) so
                    // this gate would otherwise deafen the mic while the agent "thinks".
                    val audible = ttsEngine.audible()
                    val now = clock()
                    if (audible) lastSpeakingSeenMs = now
                    else if (wasAudible) {
                        // Transition from audible to silent: notify echo filter
                        echoFilter.onPlaybackEnd()
                    }
                    if (audible != wasAudible) Trace.event(TraceArea.VOICE, if (audible) "tts-start" else "tts-end")
                    wasAudible = audible
                    val gated = inPlaybackWindow(now, lastSpeakingSeenMs + TTS_ECHO_GRACE_MS, audible)
                    if (gated != micGated) {
                        micGated = gated
                        Log.i(TAG, if (gated) "mic gated: playback" else "mic open: playback ended +${now - lastSpeakingSeenMs}ms")
                        if (gated) Trace.event(TraceArea.VOICE, "mic-gated")
                        else Trace.event(TraceArea.VOICE, "mic-open", "after_ms" to now - lastSpeakingSeenMs)
                    }
                    echoTail.onFrame(now, audible, samples)?.let {
                        Log.i(TAG, it)
                        Trace.event(TraceArea.VOICE, "echo-tail", "result" to it.removePrefix("echo tail: "))
                    }
                    FrameMark(gated, now)
                }
                    .filter { frame ->
                        // Once a stop has been requested (see stopContinuousSession()) no further
                        // frames are forwarded to the recognizer, even while an in-flight utterance
                        // started before the stop is still being routed.
                        if (stopRequested.get()) return@filter false
                        !frame.mark.gated
                    }
                    .map { frame ->
                        lastForwardedCapturedAtMs = frame.mark.capturedAtMs
                        frame.pcm
                    }
                continuousAsr.transcribe(pcm).collect { ev ->
                    when (ev) {
                        is ContinuousAsrEvent.SpeechStart -> {
                            heardSpeech = true
                            lastEventMs = System.currentTimeMillis()
                            lastTickSilentMs = 0L
                            // Online-only cloud sessions can emit SpeechStart on noise segments
                            // that transcribe to empty text; only a non-empty Utterance resets
                            // their silence auto-stop countdown.
                            if (agentIdentity().language.offline) silentMs = 0L
                            // The live VAD now detects speech while a routing child is in
                            // flight; clobbering Thinking here would violate the busy-drop
                            // contract (no state change while an utterance is being routed).
                            if (!processingUtterance) _state.value = VoiceUiState.Listening
                        }
                        is ContinuousAsrEvent.SilenceTick -> {
                            lastEventMs = System.currentTimeMillis()
                            val tickMs = if (ev.silentMs >= lastTickSilentMs) ev.silentMs - lastTickSilentMs else ev.silentMs
                            lastTickSilentMs = ev.silentMs
                            // Never auto-stop while the agent is still working on the answer.
                            val agentTurn = processingUtterance
                            if (agentTurn) {
                                inAgentTurn = true
                            } else {
                                if (inAgentTurn) {
                                    inAgentTurn = false
                                    silentMs = 0L
                                    Log.i(TAG, "Silence auto-stop countdown restarted: the agent's turn is over")
                                }
                                silentMs += tickMs
                            }
                            if (silentMs >= SILENCE_AUTOSTOP_MS && !agentTurn) throw StopSession
                        }
                        is ContinuousAsrEvent.DecodeFailed -> {
                            decodeFailures++
                            lastEventMs = System.currentTimeMillis()
                            earcon.fail()
                            Log.w(TAG, "Cloud STT decode failed: ${ev.reason}")
                            record(
                                VoiceJournalEntry(
                                    transcript = "",
                                    route = VoiceJournalEntry.Route.REFUSED,
                                    detail = "",
                                    outcome = VoiceJournalEntry.Outcome.ERROR,
                                    reason = ev.reason,
                                    refusal = VoiceRefusal.CLOUD_STT_FAILED,
                                ),
                                "Cloud STT decode failed: ${ev.reason}",
                            )
                        }
                        is ContinuousAsrEvent.Utterance -> {
                            utterances++
                            if (ev.text.isNotBlank()) silentMs = 0L
                            val decodeMs = System.currentTimeMillis() - lastEventMs
                            if (processingUtterance) {
                                Log.i(TAG, busyDropLine(ev.text))
                                Trace.event(TraceArea.VOICE, "dropped", "reason" to "busy", by = turn.heardId)
                                droppedWhileBusy++
                                earcon.busy()
                                return@collect
                            }
                            val capturedAtMs = lastForwardedCapturedAtMs
                            processingUtterance = true
                            val job = launch(start = CoroutineStart.LAZY) {
                                runCatching { updateListeningOverlay(appStrings.get(R.string.voice_thinking)) }
                                try {
                                    routeUtterance(ev.text, decodeMs, capturedAtMs)
                                } catch (t: Throwable) {
                                    // A single utterance's routing crashed. Only capture/ASR failures
                                    // (caught below) tear the session down -- this one just gets
                                    // journaled as an error, and the session keeps listening.
                                    if (t is CancellationException) throw t
                                    earcon.fail()
                                    _state.value = VoiceUiState.NotUnderstood(ev.text)
                                    record(VoiceJournalEntry(transcript = ev.text, route = VoiceJournalEntry.Route.REFUSED,
                                        detail = withDecodeMs(ev.text, decodeMs), outcome = VoiceJournalEntry.Outcome.ERROR,
                                        reason = t.message, refusal = VoiceRefusal.INTERNAL_ERROR, asrMs = decodeMs),
                                        "Continuous session utterance failed: decodeMs=$decodeMs ${t.message}")
                                    val lang = agentIdentity().language
                                    val reason = t.message?.let { VoiceOverlayText.localizeKnownError(lang, it) }
                                        ?: VoiceOverlayText.internalError(lang)
                                    announce(VoiceOverlayText.error(lang, reason), "Ошибка")
                                } finally {
                                    if (routingJob === coroutineContext[Job]) {
                                        routingJob = null
                                        processingUtterance = false
                                        runCatching { updateListeningOverlay(appStrings.get(R.string.voice_listening)) }
                                    }
                                    if (stopRequested.get()) session?.cancel()
                                }
                            }
                            routingJob = job
                            job.start()
                            lastEventMs = System.currentTimeMillis()
                        }
                    }
                }
            } catch (e: StopSession) {
                // Expected silence auto-stop. Deferred PTT-stop after an in-flight utterance uses
                // session cancellation from the routing child so the session finally still runs.
                stopReason = "silence"
            } catch (t: Throwable) {
                // A real coroutine cancellation (e.g. stopContinuousSession() cancelling sessionJob
                // while idle) must propagate. Anything else is a genuine capture/ASR failure (e.g.
                // GigaAM's transcribe() throwing) -- unlike a single utterance's routing crash
                // (caught above, session stays open), this tears the whole session down.
                if (t is CancellationException) throw t
                stopReason = "error:${t.javaClass.simpleName}"
                Log.w(TAG, "Continuous session failed: ${t.message}")
                record(VoiceJournalEntry(transcript = "", route = VoiceJournalEntry.Route.REFUSED, detail = "",
                    outcome = VoiceJournalEntry.Outcome.ERROR, reason = t.message, refusal = VoiceRefusal.ASR_FAILED),
                    "Continuous session failed: ${t.message}")
                val lang = agentIdentity().language
                val reason = t.message?.let { VoiceOverlayText.localizeKnownError(lang, it) }
                    ?: VoiceOverlayText.internalError(lang)
                announce(VoiceOverlayText.error(lang, reason), "Ошибка")
            } finally {
                routingJob?.cancel()
                routingJob = null
                cancellableAskJob = null
                processingUtterance = false
                runCatching { audioCapture.restoreMusic(syncDuck) }
                duckLease?.let { runCatching { autoVoiceDuck.deactivate(it) } }
                _listening.value = false
                _state.value = VoiceUiState.Idle
                // Distinct off-cue so the driver can tell session start (ok) and stop apart by ear.
                earcon.off()
                runCatching { hideListeningOverlay() }
                sessionJob = null
                // Before busy is released: a new session resets the reason.
                val noDecodedPhrase = utterances == 0 && decodeFailures == 0
                if (heardSpeech && noDecodedPhrase && stopReason?.startsWith("error") != true) {
                    record(VoiceJournalEntry(transcript = "", route = VoiceJournalEntry.Route.REFUSED, detail = "",
                        outcome = VoiceJournalEntry.Outcome.NOT_UNDERSTOOD,
                        reason = "речь не выделена из шума", refusal = VoiceRefusal.NO_SEGMENT),
                        "Continuous session heard speech but no phrase: stop=${stopReason ?: "cancel"}")
                }
                Trace.event(TraceArea.VOICE, "session-stop", "reason" to (stopReason ?: "cancel"), by = traceId)
                busy.set(false)
            }
        }
        launchedJob.invokeOnCompletion {
            // Cancelled before the coroutine body ever ran on its dispatcher: run the minimal
            // teardown so _listening, overlay, syncDuck, and busy never stay wedged.
            if (!entered.get()) {
                runCatching { audioCapture.restoreMusic(syncDuck) }
                _listening.value = false
                _state.value = VoiceUiState.Idle
                earcon.off()
                runCatching { hideListeningOverlay() }
                if (sessionJob === launchedJob) sessionJob = null
                Trace.event(TraceArea.VOICE, "session-stop", "reason" to (stopReason ?: "cancel"), by = traceId)
                busy.set(false)
            }
        }
        sessionJob = launchedJob
        _listening.value = true
        launchedJob.start()
    }

    /** Manual PTT barge-in: cuts audible TTS and any still-streaming agent turn without tearing
     *  down the continuous listening session, then cues the driver that the mic is open. */
    private fun bargeInPlayback(cause: Long) {
        Trace.event(TraceArea.VOICE, "barge-in", "by" to "ptt", by = cause)
        runCatching { ttsEngine.stop() }
        lastSpeakingSeenMs = 0L
        pendingClose?.takeIf { it.job.isActive }?.job?.cancel()
        cancellableAskJob?.cancel()
        routingJob?.cancel()
        routingJob = null
        processingUtterance = false
        _state.value = VoiceUiState.Listening
        earcon.start()
        runCatching { updateListeningOverlay(appStrings.get(R.string.voice_listening)) }
    }

    /** User contract: orb button is a hard OFF switch. Cancels everything immediately, regardless
     *  of whether an utterance is mid-routing. Order: (1) set stop flag FIRST so every
     *  continuation path (pcm filter, routing finally, ask callback) sees it before any job is
     *  cancelled; (2) stop TTS; (3) cancel ask job; (4) cancel routing job; (5) cancel session.
     *
     *  Vehicle-write safety: a single binder.transact() is a blocking native call that completes
     *  even when the coroutine is cancelled mid-call, but compound commands (seat switch→level,
     *  fridge mode→temp, composite sequences) issue several writes. VehicleApiImpl wraps one
     *  command's write unit in withContext(NonCancellable), so a started sequence always runs to
     *  completion and cancellation lands between commands; dispatch wrappers rethrow
     *  CancellationException so a cancelled turn is never announced as a failure. */
    private fun stopContinuousSession(reason: String) {
        stopReason = reason
        stopRequested.set(true)   // (1) gate every continuation before cancelling anything
        runCatching { ttsEngine.stop() }
        // The half-streamed answer would otherwise flash again when the next session opens.
        runCatching { clearDialogHook() }
        Log.i(TAG, "stopContinuousSession: hard stop; askActive=${cancellableAskJob?.isActive} routingActive=${routingJob?.isActive}")
        cancellableAskJob?.cancel()  // (2) cancel pending agent ask / follow-up
        routingJob?.cancel()         // (3) cancel in-flight routing (NLU dispatch or agent path)
        sessionJob?.cancel()         // (4) full teardown; routing finally also cancels session
                                     //     via stopRequested, but we do it here too so idle-
                                     //     session stops are instant and not deferred to finally
    }

    private fun journalAskHardStop(transcript: String, decodeMs: Long) {
        record(VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.AGENT,
            detail = withDecodeMs(transcript, decodeMs), outcome = VoiceJournalEntry.Outcome.ERROR,
            refusal = VoiceRefusal.HARD_STOP, asrMs = decodeMs), "Agent ask cancelled: hard stop")
    }

    /** Routes one continuous-session utterance through the exact same NLU-resolve -> apply /
     *  agentFallback path the legacy final-transcript routing uses below (VoiceJournal writes,
     *  noteAction, announce — all unchanged). decodeMs is also logged for RTF measurement on
     *  the car, and threaded into the VoiceJournal detail for each utterance. */
    private suspend fun routeUtterance(transcript: String, decodeMs: Long, capturedAtMs: Long?) {
        // Orb dialog: show "Ты: <phrase>" (clearing any prior answer) and cancel a pending clear so a
        // fresh turn keeps the block visible. The pill has already flipped to "Думаю" at the call site.
        turn = Turn(startedAtMs = System.currentTimeMillis())
        showHeardHook(transcript)
        val command = AgentNameMatcher.stripLeadingName(transcript, agentIdentity().name)
        cancelScheduledClear()
        Log.i(TAG, "Continuous session utterance: decodeMs=$decodeMs")

        // Echo filter: skip when the transcript had a leading agent name (stripLeadingName returned
        // a shorter command), since a driver addressing the agent by name is not self-echo.
        // A silent drop: no earcon, no state change, no spoken "Не понял" -- speaking that phrase
        // would itself be noteSpoken'd and risk being echo-caught again, looping the agent's own voice.
        // The age is taken here, at the check: a late start of this turn must not age the phrase.
        val captureAgeMs = capturedAtMs?.let { (clock() - it).coerceAtLeast(0L) } ?: 0L
        if (transcript == command && echoFilter.isEcho(transcript, captureAgeMs)) {
            heard(decodeMs, "echo")
            record(VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.REFUSED,
                detail = withDecodeMs(transcript, decodeMs), outcome = VoiceJournalEntry.Outcome.NOT_UNDERSTOOD,
                reason = "Эхо своей речи", refusal = VoiceRefusal.ECHO, asrMs = decodeMs),
                "Echo filtered: transcript=\"$transcript\"")
            return
        }
        // The driver goes on talking: a pending close stays off. After the echo check, or our own
        // voice heard back would cancel it; the play_music close is left as it always was.
        pendingClose?.takeIf { it.job.isActive && it.reason != REASON_PLAY_MUSIC }?.let {
            it.job.cancel()
            Log.i(TAG, "${it.reason} auto-close cancelled by a new phrase")
        }

        // An unanswered clarifying question from the agent outranks every local resolver: the
        // phrase is the ANSWER ("водителя", "закрой все окна" to "что выполнять?") and must reach
        // ask() verbatim. A question the agent asked after acting is not a clarification, see
        // AgentOrchestrator.expectsFollowUp.
        val followUp = runCatching { agentOrchestrator.expectsFollowUp() }.getOrDefault(false)
        val res = if (followUp) Resolution.None(VoiceRefusal.AGENT_FOLLOWUP_WINDOW) else resolve(command)
        heard(decodeMs, res.route, (res as? Resolution.None)?.reason)
        _state.value = VoiceUiState.Thinking
        if (res is Resolution.None) {
            turn = turn.copy(agentReason = res.reason)
            agentFallback(command, decodeMs)
        } else {
            apply(res, command, decodeMs)
        }
    }

    /** Trace event of the phrase: where it went (never what was said); the cause of the turn. */
    private fun heard(decodeMs: Long, route: String, why: String? = null) {
        val id = Trace.event(TraceArea.VOICE, "heard", "route" to route, "why" to why, "asr_ms" to decodeMs,
            by = sessionTraceId)
        turn = turn.copy(heardId = id)
    }

    /** Appends the continuous-session decode latency to a journal detail string. */
    private fun withDecodeMs(text: String, decodeMs: Long): String =
        "$text decodeMs=$decodeMs"

    /** Side-effect-free resolution of a transcript to an actionable command. Precedence (the
     *  agent follow-up window, checked by the caller, outranks all of them):
     *  1. an automation phrase equal to the whole utterance, word for word after normalization;
     *  2. the built-in NluParser on the full utterance;
     *  3. the agent (Resolution.None, with the parser's reason).
     *  An automation phrase goes first so the user can take over a phrase the parser gets wrong;
     *  it never fires from inside a longer utterance, so «открой окно» never swallows
     *  «открой окно наполовину», «не открывай окно» or «открой окно на палец». */
    private suspend fun resolve(text: String): Resolution {
        automationResolver.match(text)?.let { return Resolution.Auto(it) }
        return parse(text)
    }

    private fun parse(text: String): Resolution {
        val language = agentIdentity().language
        return when (val o = NluOutcome.of(NluParser.parse(text, language))) {
            is NluOutcome.Refused -> Resolution.None(o.reason)
            is NluOutcome.Understood -> when (val r = o.result) {
                is ParseResult.Command -> Resolution.Cmd(r.commands, VoiceCommandLabels.of(r.commands))
                is ParseResult.RelativeTemp -> Resolution.RelTemp(r.sign)
                is ParseResult.Volume -> Resolution.Vol(r.payload)
                ParseResult.Music -> Resolution.Music
                is ParseResult.Navigate -> Resolution.Navigate(r.shortcut, r.go)
                ParseResult.OpenNavigator -> Resolution.OpenNavigator
                // A value the car does not report goes to the agent, never a made-up answer; so does
                // every question while the snapshot is not live: it is never cleared on transport
                // loss, and the range, kept elsewhere, would be just as old.
                is ParseResult.Ask -> r.question
                    .takeIf { gate.snapshotAgeMs()?.let { it <= ASK_MAX_SNAPSHOT_AGE_MS } == true }
                    ?.answer(gate.vehicleSnapshot(), gate.rangeKm(), language)
                    ?.let { Resolution.Answer(r.question, it) } ?: Resolution.None(VoiceRefusal.VALUE_UNKNOWN)
                ParseResult.Unrecognized -> Resolution.None(VoiceRefusal.UNRECOGNIZED)
            }
        }
    }

    /** Execute a resolved command and set the terminal voice UI state. */
    private suspend fun apply(res: Resolution, transcript: String, decodeMs: Long) {
        when (res) {
            is Resolution.Cmd -> execute(res.commands, transcript, decodeMs, res.label)
            is Resolution.RelTemp -> dispatchRelativeTemp(res.sign, transcript, decodeMs)
            is Resolution.Vol -> dispatchVolume(res.payload, transcript, decodeMs)
            Resolution.Music -> dispatchMusic(transcript, decodeMs)
            is Resolution.Navigate -> dispatchHomeWork(res.shortcut, res.go, transcript, decodeMs)
            Resolution.OpenNavigator -> dispatchOpenNavigator(transcript, decodeMs)
            is Resolution.Answer -> answer(res, transcript, decodeMs)
            is Resolution.Auto -> fireAutomation(res.match, transcript, decodeMs)
            is Resolution.None -> agentFallback(transcript, decodeMs)
        }
    }

    /** Schedule the voice UI state's fall-back to Idle after a terminal state. Cancels any prior pending
     *  reset; the generation token + busy check guarantee a newer session's state is never
     *  clobbered (a reset only fires if its generation is still current and no session is active). */
    private fun scheduleIdleReset() {
        val gen = resetGen.incrementAndGet()
        resetJob?.cancel()
        resetJob = scope.launch {
            delay(idleResetDelayMs)
            if (resetGen.get() == gen && !busy.get()) {
                _state.value = VoiceUiState.Idle
            }
        }
    }

    /** Arms the orb-dialog clear after a terminal answer: waits out the spoken answer (immediate if
     *  TTS is off/idle, since speaking is already false), then hides the dialog block after a dwell.
     *  Cancels any previously armed clear so only the latest answer's timer runs.
     *
     *  A driver who only hears the answer needs the fixed dwell after it is spoken; a driver who
     *  has to READ it needs time proportional to its length, so an unspoken long answer stays up
     *  until it can be read (bounded by [DIALOG_READ_MAX_MS] — the orb must not sit there forever). */
    private fun scheduleClear(text: String, spoken: Boolean) {
        clearJob?.cancel()
        clearJob = scope.launch {
            ttsEngine.speaking.first { !it }   // wait out the spoken answer (immediate if TTS off)
            delay(readingDwellMs(text, spoken))
            clearDialogHook()
        }
    }

    /** How long the dialog block stays after the answer is on screen. */
    private fun readingDwellMs(text: String, spoken: Boolean): Long =
        if (spoken) dialogClearDelayMs
        else (text.length * DIALOG_READ_MS_PER_CHAR).coerceIn(dialogClearDelayMs, DIALOG_READ_MAX_MS)

    /** Cancels a pending orb-dialog clear so a new utterance keeps the block on screen. */
    private fun cancelScheduledClear() {
        clearJob?.cancel()
    }

    /** Close-after-command toggle: a done command or a final agent answer closes the session once
     *  the reply is heard, or, when nothing was said aloud, once the text had time to be read.
     *  The gate read is guarded: a failed settings read keeps the session open, as before. */
    private fun closeAfterCommand(text: String, spoken: Boolean, reply: TtsEngine.SpeechQueue? = null) {
        if (sessionJob == null || !runCatching { gate.closeAfterCommand() }.getOrDefault(false)) return
        scheduleSessionClose("auto-close", waitForSpeech = spoken, dwellMs = readingDwellMs(text, spoken = false), reply = reply)
    }

    /** Closes the running session after the reply: with [waitForSpeech] once playback began and
     *  ended (the whole [reply] queue when the reply was queued), else after [dwellMs]. [reason]
     *  goes to the session-stop trace. A newer close replaces a pending one. */
    private fun scheduleSessionClose(
        reason: String,
        waitForSpeech: Boolean,
        dwellMs: Long = 0L,
        reply: TtsEngine.SpeechQueue? = null,
    ) {
        val closingJob = sessionJob ?: return
        Log.i(TAG, "$reason auto-close armed: waitForSpeech=$waitForSpeech queued=${reply != null} dwellMs=$dwellMs")
        pendingClose?.job?.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (waitForSpeech) {
                if (reply != null) {
                    // speaking dips false between two queued sentences (online voices report it
                    // per sentence), so the queue itself tells when the last one was handed out.
                    reply.awaitPlayed()
                } else {
                    // speak()/enqueue() returns before the TTS worker flips speaking=true, so
                    // waiting for !speaking alone completes immediately and would cut the reply
                    // before it starts. Wait (bounded) for playback to begin, then for it to
                    // end; if it never begins (TTS off, synth failed), the grace elapses and
                    // the session still closes.
                    withTimeoutOrNull(SPEAK_START_GRACE_MS) { ttsEngine.speaking.first { it } }
                }
                ttsEngine.speaking.first { !it }   // let the agent finish its own reply first
            } else {
                delay(dwellMs)
            }
            ensureActive()   // a cancel that landed right as the wait ended still wins
            // PTT restarting a session stops TTS -- the very signal this coroutine
            // waits for -- so only close the session this reply belongs to, never a
            // newer one the user has already started.
            if (sessionJob === closingJob) stopContinuousSession(reason)
        }
        pendingClose = PendingClose(reason, job)
        job.start()
    }

    private suspend fun execute(
        commands: List<String>,
        transcript: String,
        decodeMs: Long,
        label: String = VoiceCommandLabels.of(commands),
    ) {
        val resolvedCommands = driverMemory?.let { mem ->
            commands.flatMap { cmd -> DriverPreferenceResolver.applyToOfflineCommand(cmd, mem, transcript).split("+") }
        } ?: commands
        val snapshot = gate.vehicleSnapshot()
        val cmdLog = resolvedCommands.joinToString("+")
        // Fail CLOSED on unknown speed for window- and sunroof-open commands (both speed-gated
        // predicates after the T12 split): ActionDispatcher.safetyBlockReason() returns null
        // (no block) when data == null, so without this guard a voice "открой окна"/"открой люк"
        // at unknown speed would dispatch unchecked. Sunshade needs no speed and is not held.
        // Automations keep the fail-soft data==null semantics untouched.
        if (snapshot == null && resolvedCommands.any {
                ActionDispatcher.isWindowOpenCommand(it) || ActionDispatcher.isSunroofOpenCommand(it)
            }) {
            earcon.fail()
            val reason = ActionDispatcher.BlockReason.SpeedUnknown.toText(context)
            _state.value = VoiceUiState.Blocked(reason)
            record(nluEntry(transcript, decodeMs, label, VoiceJournalEntry.Outcome.BLOCKED)
                .copy(reason = reason, refusal = VoiceRefusal.gate("speed_unknown")), "NLU blocked (speed unknown): cmd=$cmdLog transcript=\"$transcript\"")
            announce(VoiceOverlayText.refused(agentIdentity().language, transcript, reason), "Не получилось")
            return
        }
        // The live snapshot is passed through so ActionDispatcher's safety gates
        // (>80 km/h window-open block, frunk standstill block) apply to voice
        // commands exactly as they do to automations (voice-agent spec invariant).
        // DispatchResult.reason holds the error string (not .message — real field name is `reason`).
        // Plural seats resolve to several commands: dispatch in order, stop at the first
        // failure so the announce never claims success for a half-done utterance (#98).
        var failReason: String? = null
        for (command in resolvedCommands) {
            val result = actionDispatcher.dispatch(
                ActionDef(command = command, displayName = command, kind = "param"),
                data = snapshot
            )
            if (!result.success) {
                failReason = result.reason ?: transcript
                break
            }
        }
        if (failReason == null) {
            earcon.ok()
            _state.value = VoiceUiState.Done(transcript)
            record(nluEntry(transcript, decodeMs, label, VoiceJournalEntry.Outcome.OK),
                "NLU dispatched: cmd=$cmdLog transcript=\"$transcript\"")
            announce(VoiceOverlayText.done(agentIdentity().language, transcript), "Готово", done = true)
            // Fire-and-forget: the note must never make the voice announce path wait on the
            // agent's mutex, which may be held by a concurrent ask().
            scope.launch { runCatching { agentOrchestrator.noteAction(transcript) } }
        } else {
            earcon.fail()
            _state.value = VoiceUiState.Blocked(failReason)
            record(nluEntry(transcript, decodeMs, label, VoiceJournalEntry.Outcome.BLOCKED)
                .copy(reason = failReason, refusal = VoiceRefusal.DISPATCH_FAILED), "NLU blocked: cmd=$cmdLog transcript=\"$transcript\" reason=$failReason")
            announce(VoiceOverlayText.refused(agentIdentity().language, transcript, failReason), "Не получилось")
        }
    }

    /** Relative temperature: read the live AC setpoint, step +-1, clamp 16..33,
     *  then dispatch as an absolute set. Fail-soft if the setpoint is unknown. */
    private suspend fun dispatchRelativeTemp(sign: Int, transcript: String, decodeMs: Long) {
        val acTemp = gate.vehicleSnapshot()?.acTemp
        if (acTemp == null) {
            earcon.fail()
            val lang = agentIdentity().language
            val reason = VoiceOverlayText.tempUnknown(lang)
            _state.value = VoiceUiState.Blocked(reason)
            record(nluEntry(transcript, decodeMs, "ac_temp_step=$sign", VoiceJournalEntry.Outcome.BLOCKED)
                .copy(
                    reason = VoiceOverlayText.tempUnknown(VoiceLanguage.RU),
                    refusal = VoiceRefusal.gate("ac_temp_unknown"),
                ), "NLU blocked (acTemp unknown): transcript=\"$transcript\"")
            announce(VoiceOverlayText.refused(lang, transcript, reason), "Не получилось")
            return
        }
        val target = (acTemp + sign).coerceIn(16, 33)
        execute(listOf("设置温度$target"), transcript, decodeMs)
    }

    /** Media volume is not speed-gated (not a window op). Dispatch as a
     *  media_volume action; the dispatcher's AudioManager applies it. */
    private suspend fun dispatchVolume(payload: String, transcript: String, decodeMs: Long) {
        dispatchMedia(ActionDef(command = "media_volume", displayName = transcript, kind = "media_volume", payload = payload),
            "media_volume=$payload", transcript, decodeMs)
    }

    /** Yandex Music's personal mix: the very action the agent's play_music dispatches with no
     *  query, and the same session close after the reply, or the orb would duck the music. */
    private suspend fun dispatchMusic(transcript: String, decodeMs: Long) {
        val action = ActionDef(command = "", displayName = "Музыка", kind = "yandex_music",
            payload = JSONObject().put("mode", "mybeat").toString())
        if (dispatchMedia(action, "yandex_music=mybeat", transcript, decodeMs)) {
            scheduleSessionClose(REASON_PLAY_MUSIC, waitForSpeech = true)
        }
    }

    /** «поехали домой / на работу»: the agent's own Home/Work route ([AgentTools.routeHomeWork]),
     *  the BYDMate Place «Дом» / «Работа» first, then the navigator's saved point, route started. */
    private suspend fun dispatchHomeWork(shortcut: String, go: Boolean, transcript: String, decodeMs: Long) {
        val route = agentTools.routeHomeWork(shortcut, go)
        val name = route.placeName
        val lang = agentIdentity().language
        val failure = route.error?.let { error ->
            Failure(error, when {
                installedNavigator() == null -> VoiceOverlayText.noNavigator(lang)
                route.viaPlace -> VoiceOverlayText.routeFailed(lang)
                route.addressMissing -> VoiceOverlayText.addressNotFound(
                    lang, VoiceOverlayText.homeWorkPlaceName(lang, shortcut) ?: name,
                )
                // The action named its own reason (no accessibility, split restore): say that one.
                else -> null
            })
        }
        val via = if (route.viaPlace) "place" else "navigator"
        val what = "cmd=navigate shortcut=$shortcut go=$go via=$via"
        val note = route.navigatorNote?.takeIf { it.isNotBlank() }
        if (failure == null && note != null) {
            earcon.ok()
            _state.value = VoiceUiState.Done(transcript)
            record(
                nluEntry(transcript, decodeMs, "navigate=$shortcut", VoiceJournalEntry.Outcome.OK).copy(answer = note),
                "NLU dispatched: $what transcript=\"$transcript\" note=\"$note\"",
            )
            val appLang = appStrings.languageTag.substringBefore('-')
            val spoken = if (lang.code.equals(appLang, ignoreCase = true)) note else "Готово"
            announce(note, spoken, done = true)
            scope.launch { runCatching { agentOrchestrator.noteAction(transcript) } }
        } else {
            report("navigate=$shortcut", what, failure, transcript, decodeMs)
        }
    }

    /** «открой навигатор»: the app chosen for routes, launched like the agent's launch_app does for
     *  «навигатор»: the first of its packages installed here, the Yandex Navigator last. */
    private suspend fun dispatchOpenNavigator(transcript: String, decodeMs: Long) {
        val pkg = installedNavigator()
        if (pkg == null) {
            report("app_launch=navigator", "cmd=app_launch package=none",
                Failure("no navigator package installed", VoiceOverlayText.noNavigator(agentIdentity().language)),
                transcript, decodeMs)
            return
        }
        dispatchMedia(ActionDef(command = "", displayName = "Запуск навигатора", kind = "app_launch",
            payload = JSONObject().put("packageName", pkg).toString()), "app_launch=$pkg", transcript, decodeMs)
    }

    /** The first package of the navigator chosen for routes that has a launcher entry here (the
     *  check app_launch itself makes), or null when none has. */
    private fun installedNavigator(): String? = agentTools.chosenNavigatorPackages()
        .firstOrNull { context.packageManager.getLaunchIntentForPackage(it) != null }

    /** Runs a dictionary media [action] (never speed-gated) and reports it like any command;
     *  [label] is its journal command. True when it ran. */
    private suspend fun dispatchMedia(action: ActionDef, label: String, transcript: String, decodeMs: Long): Boolean {
        val result = actionDispatcher.dispatch(action, data = gate.vehicleSnapshot())
        report(label, "cmd=${action.kind} payload=${action.payload}",
            if (result.success) null else Failure(result.reason ?: transcript), transcript, decodeMs)
        return result.success
    }

    /** Why a dictionary action did not run: [reason] is journaled and logged; [plain], when set,
     *  is shown and said instead of [reason] and «Не получилось». */
    private class Failure(val reason: String, val plain: String? = null)

    /** Reports a dictionary action like any command; [label] is its journal command, [what]
     *  names it in the log line, [failure] is null when it ran. */
    private suspend fun report(label: String, what: String, failure: Failure?, transcript: String, decodeMs: Long) {
        val lang = agentIdentity().language
        if (failure == null) {
            earcon.ok()
            _state.value = VoiceUiState.Done(transcript)
            record(nluEntry(transcript, decodeMs, label, VoiceJournalEntry.Outcome.OK),
                "NLU dispatched: $what transcript=\"$transcript\"")
            announce(VoiceOverlayText.done(lang, transcript), "Готово", done = true)
            scope.launch { runCatching { agentOrchestrator.noteAction(transcript) } }
        } else {
            val shown = failure.plain ?: failure.reason
            earcon.fail()
            _state.value = VoiceUiState.Blocked(shown)
            record(nluEntry(transcript, decodeMs, label, VoiceJournalEntry.Outcome.BLOCKED)
                .copy(reason = failure.reason, refusal = VoiceRefusal.DISPATCH_FAILED),
                "NLU blocked: $what transcript=\"$transcript\" reason=${failure.reason}")
            val spoken = if (lang == VoiceLanguage.RU) {
                failure.plain ?: "Не получилось"
            } else {
                "Не получилось"
            }
            announce(VoiceOverlayText.refused(lang, transcript, shown), spoken)
        }
    }

    /** A dictionary question answered from the car's readings: said and shown like any other
     *  outcome, journaled as a built-in command with the answer, so a log tells it from the agent. */
    private suspend fun answer(res: Resolution.Answer, transcript: String, decodeMs: Long) {
        earcon.ok()
        _state.value = VoiceUiState.Done(transcript)
        record(nluEntry(transcript, decodeMs, res.label, VoiceJournalEntry.Outcome.OK).copy(answer = res.text),
            "NLU answered: cmd=${res.label} answer=\"${res.text}\" transcript=\"$transcript\"")
        announce(res.text, res.text, done = true)
    }

    private suspend fun fireAutomation(match: VoiceAutomationMatch, transcript: String, decodeMs: Long) {
        val lang = agentIdentity().language
        val ruleId = match.ruleId
        fun entry(outcome: VoiceJournalEntry.Outcome, reason: String? = null, refusal: String? = null) =
            VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.AUTOMATION,
                detail = withDecodeMs(transcript, decodeMs), outcome = outcome, reason = reason,
                command = match.ruleName, refusal = refusal, asrMs = decodeMs)
        when (val fired = automationEngine.fireVoiceRule(ruleId, gate.vehicleSnapshot())) {
            VoiceFireResult.Fired -> {
                // Fired means the rule's actions were handed off to the engine's own
                // scope, not that they already finished (they may still contain a delay);
                // say "Выполняю", not "Выполнено".
                earcon.ok(); _state.value = VoiceUiState.Done(transcript)
                record(entry(VoiceJournalEntry.Outcome.OK),
                    "NLU automation fired: ruleId=$ruleId transcript=\"$transcript\"")
                announce(VoiceOverlayText.running(lang, transcript), "Выполняю", done = true)
                scope.launch { runCatching { agentOrchestrator.noteAction(transcript) } }
            }
            VoiceFireResult.Confirming -> {
                earcon.ok(); _state.value = VoiceUiState.Done(transcript)
                record(entry(VoiceJournalEntry.Outcome.OK),
                    "NLU automation confirming: ruleId=$ruleId transcript=\"$transcript\"")
                announce(VoiceOverlayText.done(lang, transcript), "Готово", done = true)
                scope.launch { runCatching { agentOrchestrator.noteAction(transcript) } }
            }
            VoiceFireResult.ParkRequired -> {
                // Same app-locale resolution as BlockReason.toText — the application
                // context follows the head unit's system locale, not the app language (#162).
                val reason = context.appLocalizedContext().getString(R.string.voice_block_park_required)
                earcon.fail(); _state.value = VoiceUiState.Blocked(reason)
                record(entry(VoiceJournalEntry.Outcome.BLOCKED, reason, VoiceRefusal.gate("park_required")),
                    "NLU automation blocked (park required): ruleId=$ruleId transcript=\"$transcript\"")
                announce(VoiceOverlayText.refused(lang, transcript, reason), "Не получилось")
            }
            VoiceFireResult.SpeedUnknown -> {
                val reason = ActionDispatcher.BlockReason.SpeedUnknown.toText(context)
                earcon.fail(); _state.value = VoiceUiState.Blocked(reason)
                record(entry(VoiceJournalEntry.Outcome.BLOCKED, reason, VoiceRefusal.gate("speed_unknown")),
                    "NLU automation blocked (speed unknown): ruleId=$ruleId transcript=\"$transcript\"")
                announce(VoiceOverlayText.refused(lang, transcript, reason), "Не получилось")
            }
            is VoiceFireResult.ConstraintNotMet -> {
                earcon.fail(); _state.value = VoiceUiState.Blocked(fired.reason)
                record(entry(VoiceJournalEntry.Outcome.BLOCKED, fired.reason, VoiceRefusal.gate("constraint_not_met")),
                    "NLU automation blocked (constraint not met): ruleId=$ruleId transcript=\"$transcript\"")
                announce(VoiceOverlayText.refused(lang, transcript, fired.reason), "Не получилось")
            }
            VoiceFireResult.NotFound -> {
                earcon.fail(); _state.value = VoiceUiState.NotUnderstood(transcript)
                record(entry(VoiceJournalEntry.Outcome.NOT_UNDERSTOOD, refusal = VoiceRefusal.RULE_NOT_FOUND),
                    "NLU automation rule not found: ruleId=$ruleId transcript=\"$transcript\"")
                if (transcript.isNotBlank()) {
                    announce(VoiceOverlayText.notUnderstood(lang, transcript), "Не понял")
                }
            }
        }
    }

    /** LLM-agent fallback for FINAL transcripts no local resolver matched. A disabled or
     *  unconfigured-off agent degrades to the pre-agent NotUnderstood behaviour. The agent's
     *  own tools re-check every dispatcher safety gate — nothing here bypasses them. */
    private suspend fun agentFallback(transcript: String, decodeMs: Long) {
        // Why no local resolver took the phrase: the agent entries below carry it.
        val why = turn.agentReason ?: VoiceRefusal.UNRECOGNIZED
        if (transcript.isBlank()) {
            earcon.fail()
            _state.value = VoiceUiState.NotUnderstood(transcript)
            record(VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.REFUSED,
                detail = withDecodeMs(transcript, decodeMs), outcome = VoiceJournalEntry.Outcome.NOT_UNDERSTOOD,
                refusal = VoiceRefusal.ASR_EMPTY, asrMs = decodeMs), "Agent skipped: blank transcript")
            announce(VoiceOverlayText.notUnderstoodBlank(agentIdentity().language), "Не понял")
            return
        }
        val queue = if (gate.ttsEnabled()) runCatching { ttsEngine.startQueue() }.getOrNull() else null
        val streamed = StringBuilder()
        var queuedAny = false
        // Whether the filler alone reached the TTS queue. Audible, but not an answer sentence:
        // must not suppress the earcon+legacy-speak fallback below (queuedAny gates that), or the
        // driver hears only the filler when the real answer fails to enqueue. Still counts toward
        // "something was said aloud" for the dialog dwell timer (didSpeak below).
        var fillerQueued = false
        var r: AgentResult? = null
        coroutineScope {
            // LAZY so the body cannot run before askJob is assigned: the callback below gates
            // on askJob.isCancelled — a PER-TURN cancellation mark. The global stopRequested
            // flag alone is not enough: a following session (continuous or legacy) resets it,
            // which would un-mute late callbacks from this already-hard-stopped turn.
            lateinit var askJob: Job
            askJob = launch(Trace.causedBy(turn.heardId), start = CoroutineStart.LAZY) {
                r = agentOrchestrator.ask(
                    transcript,
                    // The filler is speech only: queued for TTS, never shown in the orb's answer
                    // row. With TTS off (no queue) there is no filler at all.
                    onFiller = queue?.let { q ->
                        { phrase ->
                            // Same hard stop gate as the sentence callback below.
                            if (!stopRequested.get() && !askJob.isCancelled &&
                                runCatching { q.enqueue(phrase) }.getOrDefault(false)
                            ) {
                                noteOwnSpeech(phrase)
                                fillerQueued = true
                            }
                        }
                    },
                ) { sentence ->
                    // Hard stop gate: the SSE loop can emit one more sentence between the ask
                    // job's cancellation and its next suspension point; this callback is
                    // non-suspend, so it must check for itself (the TTS queue is already
                    // superseded by tts.stop(), but the orb dialog repaint is not).
                    if (stopRequested.get() || askJob.isCancelled) return@ask
                    val spoken = sanitizeForTts(sentence)
                    if (queue != null && spoken.isNotEmpty() && runCatching { queue.enqueue(spoken) }.getOrDefault(false)) {
                        noteOwnSpeech(spoken)
                        queuedAny = true
                    }
                    if (streamed.isNotEmpty()) streamed.append(' ')
                    streamed.append(sentence)
                    showAnswerHook(streamed.toString())
                }
            }
            cancellableAskJob = askJob
            askJob.start()
            try {
                askJob.join()
            } catch (e: CancellationException) {
                // The hard stop cancels this routing turn together with the ask, so join() throws
                // here; the stop itself already dropped the half answer from the dialog.
                if (stopRequested.get()) journalAskHardStop(transcript, decodeMs)
                throw e
            } finally {
                cancellableAskJob = null
            }
        }
        runCatching { queue?.finish() }
        // Null only when the ask was cancelled, which only the hard stop does: when the ask ended
        // before this turn saw its own cancellation, join() returned normally.
        val result = r ?: run {
            if (stopRequested.get()) journalAskHardStop(transcript, decodeMs)
            return
        }
        // Hard stop gate: if the orb went off between ask.join() returning and this point,
        // the answer must not resurrect state, TTS, or the orb dialog (the path below has
        // no suspension point that would deliver the cancellation).
        if (stopRequested.get()) {
            record(VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.AGENT,
                detail = withDecodeMs(transcript, decodeMs), outcome = VoiceJournalEntry.Outcome.ERROR,
                refusal = VoiceRefusal.HARD_STOP, asrMs = decodeMs), "Agent answer suppressed: hard stop")
            return
        }
        when (result) {
            is AgentResult.Answer -> {
                // Gated on queuedAny (an actual successful enqueue), not "sentences arrived": the
                // queue can fail to start or to enqueue (TTS toggle on but voice model not ready /
                // native exception), and that turn must still fall through to the legacy
                // earcon+speak below instead of going completely silent. When queuedAny is true,
                // the reply was already spoken sentence-by-sentence via the queue above -- the
                // earcon and a second full-text speak() would be noise on top of live audio.
                if (!queuedAny) earcon.ok()
                _state.value = VoiceUiState.AgentAnswer(result.text)
                // Tool outcomes make the turn auditable from the journal screen: the
                // driver sees WHICH tools ran and whether each succeeded (no emoji — DiLink).
                val toolsNote = if (result.tools.isEmpty()) "" else
                    " [инструменты: " + result.tools.joinToString(", ") { "${it.name}:${if (it.ok) "ok" else "err"}" } + "]"
                record(VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.AGENT,
                    detail = withDecodeMs(result.text + toolsNote, decodeMs), outcome = VoiceJournalEntry.Outcome.OK,
                    tools = result.tools, answer = result.text, refusal = why, asrMs = decodeMs),
                    "Agent answered: transcript=\"$transcript\" tools=${result.tools.size}")
                var didSpeak = queuedAny || fillerQueued
                if (!queuedAny && gate.ttsEnabled()) {
                    // See announce() for why this is stamped at call time, not only per-frame,
                    // and only when speak() actually enqueued playback.
                    val spoken = sanitizeForTts(result.text)
                    if (spoken.isNotEmpty() && runCatching { ttsEngine.speak(spoken) }.getOrDefault(false)) {
                        noteOwnSpeech(spoken)
                        didSpeak = true
                    }
                }
                // Orb dialog: this branch does not go through announce(), so feed the orb here.
                showAnswerHook(result.text)
                scheduleClear(result.text, didSpeak)
                // Wave P: a successful play_music closes the whole session after the reply -- the orb's
                // presence ducks the very music the agent just started. end_conversation is the driver
                // asking the agent to close; any other final answer (not a question, no failed tool:
                // the driver will rephrase) closes only with the close-after-command toggle on. Gated
                // on sessionJob so the legacy single-shot path (which has no session to close) is
                // untouched.
                val reply = queue.takeIf { queuedAny }
                if (sessionJob != null) when {
                    result.tools.any { it.name == "play_music" && it.ok } ->
                        scheduleSessionClose(REASON_PLAY_MUSIC, waitForSpeech = true, reply = reply)
                    result.tools.any { it.name == "end_conversation" && it.ok } ->
                        scheduleSessionClose("user-stop", waitForSpeech = didSpeak,
                            dwellMs = readingDwellMs(result.text, spoken = false), reply = reply)
                    !VoiceText.isQuestion(result.text) && result.tools.all { it.ok } ->
                        closeAfterCommand(result.text, didSpeak, reply)
                }
            }
            AgentResult.Disabled -> {
                earcon.fail(); _state.value = VoiceUiState.NotUnderstood(transcript)
                record(VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.REFUSED,
                    detail = withDecodeMs(transcript, decodeMs), outcome = VoiceJournalEntry.Outcome.NOT_UNDERSTOOD,
                    refusal = why, asrMs = decodeMs), "Agent disabled: transcript=\"$transcript\"")
                announce(VoiceOverlayText.notUnderstood(agentIdentity().language, transcript), "Не понял")
            }
            is AgentResult.Error -> {
                val lang = agentIdentity().language
                val reason = VoiceOverlayText.localizeKnownError(lang, result.message)
                earcon.fail(); _state.value = VoiceUiState.Blocked(reason)
                record(VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.AGENT,
                    detail = withDecodeMs(result.message, decodeMs), outcome = VoiceJournalEntry.Outcome.ERROR,
                    reason = result.message, refusal = why, asrMs = decodeMs),
                    "Agent error: ${result.message} transcript=\"$transcript\"")
                announce(VoiceOverlayText.refused(lang, transcript, reason), "Не получилось")
            }
        }
    }

    private fun sanitizeForTts(text: String): String {
        val identity = agentIdentity()
        return SpokenTextSanitizer.sanitize(text, language = identity.language, expandUnits = isOfflineTts(identity))
    }

    private fun isOfflineTts(identity: AgentIdentity): Boolean = runCatching {
        val prefs = context.getSharedPreferences("voice", Context.MODE_PRIVATE)
        val stored = prefs?.getString("tts_source", TtsRouter.OFFLINE)?.takeIf { it.isNotBlank() } ?: TtsRouter.OFFLINE
        effectiveTtsSource(stored, identity.gender, identity.language) == TtsRouter.OFFLINE
    }.getOrDefault(true)

    /** A resolved, actionable command. Decoupled from ParseResult/automation so a transcript can be
     *  resolved once (side-effect-free) and applied later — the basis of early-fire vs final routing. */
    private sealed interface Resolution {
        /** [label] is the readable command for the journal ("phrase:<id>" for a user phrase). */
        data class Cmd(val commands: List<String>, val label: String) : Resolution
        data class RelTemp(val sign: Int) : Resolution
        data class Vol(val payload: String) : Resolution
        data object Music : Resolution
        data class Navigate(val shortcut: String, val go: Boolean) : Resolution
        data object OpenNavigator : Resolution
        /** A dictionary question with the value known: [text] is said, nothing is dispatched. */
        data class Answer(val question: VehicleQuestion, val text: String) : Resolution {
            val label: String get() = "ask:${question.id}"
        }
        data class Auto(val match: VoiceAutomationMatch) : Resolution
        /** Nothing local claimed the phrase: it goes to the agent; [reason] is a VoiceRefusal code. */
        data class None(val reason: String) : Resolution

        /** The route code of the trace. */
        val route: String get() = when (this) {
            is Cmd -> if (label.startsWith("phrase:")) "phrase" else "nlu"
            is RelTemp, is Vol, Music, is Navigate, OpenNavigator, is Answer -> "nlu"
            is Auto -> "automation"
            is None -> "agent"
        }
    }

    /** Journal entry of a built-in command (parser or user phrase) outcome. */
    private fun nluEntry(transcript: String, decodeMs: Long, command: String, outcome: VoiceJournalEntry.Outcome) =
        VoiceJournalEntry(transcript = transcript, route = VoiceJournalEntry.Route.NLU,
            detail = withDecodeMs(transcript, decodeMs), outcome = outcome, command = command, asrMs = decodeMs)

    companion object {
        private const val TAG = "VoiceController"

        // Longest value one logcat summary field may carry (an automation name, an utterance).
        private const val LOG_FIELD_CHARS = 200

        /** The one-line logcat summary of a journal entry: every value flattened to one line,
         *  quotes escaped and capped, so a name with a newline or a quote cannot break it. */
        internal fun logLine(e: VoiceJournalEntry): String {
            fun v(s: String?) = s?.let { AgentTrace.clip(VoiceJournalDump.oneLine(it), LOG_FIELD_CHARS) } ?: "-"
            return "heard=\"${v(e.transcript)}\" route=${e.route.code} cmd=${v(e.command)} reason=${v(e.refusal)}"
        }

        /** The free-form detail line next to [logLine]: it may quote the transcript or an
         *  automation name, so it is flattened and capped the same way. */
        internal fun logDetail(msg: String): String =
            AgentTrace.clip(VoiceJournalDump.oneLine(msg), LOG_DETAIL_CHARS)

        private const val LOG_DETAIL_CHARS = 500

        /** An utterance heard while another one is routed: its transcript is capped like any detail. */
        internal fun busyDropLine(transcript: String): String = logDetail("Utterance dropped while busy: $transcript")

        // Dwell on a terminal state before auto-returning to Idle. Short on purpose —
        // long enough to read "не распознал", short enough to feel instant.
        private const val IDLE_RESET_DELAY_MS = 1200L

        // Wave D2: dwell before the orb dialog block ("Ты: …"/"Агент: …") is cleared, measured from
        // when the spoken answer finishes (or from when it is shown, if TTS is off).
        private const val DIALOG_CLEAR_MS = 6_000L

        // Reading dwell for an answer nobody spoke aloud: rough Russian reading speed, ~1000
        // characters per minute, with a hard cap so the block never squats on the screen.
        private const val DIALOG_READ_MS_PER_CHAR = 60L
        private const val DIALOG_READ_MAX_MS = 30_000L

        // Oldest vehicle snapshot a dictionary question is answered from; an older one goes to the agent.
        private const val ASK_MAX_SNAPSHOT_AGE_MS = 30_000L

        // Continuous session (Wave B): silence auto-stop. Wave P removed the hard session cap --
        // long conversations must never be cut off; silence is the only automatic exit.
        private const val SILENCE_AUTOSTOP_MS = 30_000L

        // Wave P play_music auto-close: how long to wait for the reply's playback to actually
        // begin (speaking=false -> true) before giving up and closing anyway. Covers offline
        // synth latency and the online 2 s per-sentence timeout with margin.
        private const val SPEAK_START_GRACE_MS = 5_000L

        // Session-stop reason of the play_music close; a new phrase never cancels that one.
        private const val REASON_PLAY_MUSIC = "play_music"

        // Playback window grace period after our own audio was last audible (or enqueued): the
        // tail of the agent's voice can still reach the mic (see lastSpeakingSeenMs). Not measured
        // yet (500 ms before 28.09); the "echo tail:" line logs the real tail after every reply.
        private const val TTS_ECHO_GRACE_MS = 200L

        /** Pure so it is unit-testable without a real clock/session: whether the mic currently
         *  hears our own playback -- either TTS is audible right now, or we're still inside the
         *  post-speech grace window. */
        internal fun inPlaybackWindow(nowMs: Long, windowEndMs: Long, audible: Boolean): Boolean =
            audible || nowMs < windowEndMs
    }
}

/** Capture-thread mark attached to each mic frame: whether playback gated it and when it was read. */
internal data class FrameMark(val gated: Boolean, val capturedAtMs: Long)

/** Control-flow signal to auto-stop the continuous session on prolonged silence. A
 *  CancellationException so it tears down the collect chain (mic, VAD, recognizer) cleanly. */
private object StopSession : CancellationException("voice-session-silence-timeout")
