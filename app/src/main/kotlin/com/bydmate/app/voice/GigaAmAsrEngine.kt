package com.bydmate.app.voice

import android.util.Log
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineCanaryModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Isolates all sherpa-onnx JNI recognizer access behind primitive-only signatures so unit
 *  tests never load com.k2fsa.sherpa.onnx.* (its companion init calls System.loadLibrary and
 *  crashes the JVM, same reason SherpaTtsEngine isolates OfflineTts). */
internal interface RecognizerHandle {
    /** Runs one CTC decode pass over a full utterance and returns the transcript ("" if none). */
    fun decode(samples: FloatArray): String
    fun close()
}

/** Isolates all sherpa-onnx JNI VAD access behind primitive-only signatures. */
internal interface VadHandle {
    fun acceptWaveform(samples: FloatArray)
    fun isSpeechDetected(): Boolean
    fun empty(): Boolean
    /** Oldest queued speech segment's samples; caller must pop() after consuming it. */
    fun front(): FloatArray
    fun frontWithStart(): Pair<Long, FloatArray> = 0L to front()
    fun pop()
    /** Ends the speech segment in progress now, as if silence had followed (road noise, see
     *  NoiseEndpointer). Default no-op so test fakes need not implement it. */
    fun flush() {}
    /** Clears lingering triggered state and resets the native sample index to 0 after [flush].
     *  Default no-op so test fakes need not implement it. */
    fun reset() {}
    fun close()
}

// Minimum Kaldi fbank window: 25 ms at 16 kHz. Shorter inputs produce an empty feature tensor in JNI.
private const val MIN_FBANK_SAMPLES = 400

private class RealRecognizerHandle(modelManager: GigaAmModelManager) : RecognizerHandle {
    private val recognizer = OfflineRecognizer(
        config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = GigaAmAsrEngine.SAMPLE_RATE, featureDim = 80),
            modelConfig = if (modelManager.isCanary()) {
                OfflineModelConfig(
                    canary = OfflineCanaryModelConfig(
                        encoder = modelManager.encoderPath(),
                        decoder = modelManager.decoderPath(),
                        srcLang = "es",
                        tgtLang = "es",
                        usePnc = false,
                    ),
                    tokens = modelManager.tokensPath(),
                    numThreads = 4,
                    provider = "cpu",
                )
            } else {
                OfflineModelConfig(
                    nemo = OfflineNemoEncDecCtcModelConfig(model = modelManager.modelPath()),
                    tokens = modelManager.tokensPath(),
                    numThreads = 4,
                    provider = "cpu",
                )
            },
            decodingMethod = "greedy_search",
        ),
    )

    override fun decode(samples: FloatArray): String {
        if (samples.size < MIN_FBANK_SAMPLES) return ""
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, GigaAmAsrEngine.SAMPLE_RATE)
            recognizer.decode(stream)
            recognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    override fun close() = recognizer.release()
}

private class RealVadHandle(modelManager: GigaAmModelManager) : VadHandle {
    // Trade-off: minSilenceDuration=0.8s finalizes an utterance ~0.55s later than the sherpa-onnx
    // default (0.25s), a deliberate cost to stop mid-sentence splits (field defect APK 335).
    private val vad = Vad(
        config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = modelManager.vadPath(),
                threshold = GigaAmAsrEngine.VAD_THRESHOLD,
                minSilenceDuration = GigaAmAsrEngine.VAD_MIN_SILENCE_SEC,
                minSpeechDuration = GigaAmAsrEngine.VAD_MIN_SPEECH_SEC,
                maxSpeechDuration = GigaAmAsrEngine.VAD_MAX_SPEECH_SEC,
            ),
            sampleRate = GigaAmAsrEngine.SAMPLE_RATE,
        ),
    )

    override fun acceptWaveform(samples: FloatArray) = vad.acceptWaveform(samples)
    override fun isSpeechDetected(): Boolean = vad.isSpeechDetected()
    override fun empty(): Boolean = vad.empty()
    override fun front(): FloatArray = vad.front().samples
    override fun frontWithStart(): Pair<Long, FloatArray> = vad.front().let { it.start.toLong() to it.samples }
    override fun pop() = vad.pop()
    override fun flush() = vad.flush()
    override fun reset() = vad.reset()
    override fun close() = vad.release()
}

/**
 * Road noise can hold the VAD in "speech" past the end of a phrase ([NoiseEndpointer]); this ends
 * it by loudness against the cabin's own noise floor (quiet cabin: no change) and keeps the
 * counters of one collection for its `vad-summary` line: whether the VAD heard speech, how much,
 * and whether the noise floor had to end phrases. Speech and no segment is the road-noise case.
 */
private class NoiseGate {
    private val endpointer = NoiseEndpointer()
    private var heardMs = 0L
    private var speechMs = 0L
    private var segments = 0
    private var flushes = 0

    /** True when the phrase must be ended now: the caller flushes the VAD. */
    fun endsPhrase(frame: ShortArray, inSpeech: Boolean): Boolean {
        val frameMs = frame.size * 1000L / GigaAmAsrEngine.SAMPLE_RATE
        heardMs += frameMs
        if (inSpeech) speechMs += frameMs
        if (endpointer.onFrame(NoiseEndpointer.rms(frame), frameMs, inSpeech) != NoiseEndpointer.Decision.FLUSH) return false
        flushes++
        Log.i("VoiceController", "vad end by noise floor: floor=${endpointer.floor.toInt()} loud_ms=${endpointer.lastLoudMs}")
        Trace.event(TraceArea.VOICE, "vad-endpoint", "floor" to endpointer.floor.toInt(), "loud_ms" to endpointer.lastLoudMs)
        return true
    }

    fun onSegment() {
        segments++
    }

    fun summary() {
        Trace.event(TraceArea.VOICE, "vad-summary", "heard_ms" to heardMs, "speech_ms" to speechMs,
            "segments" to segments, "noise_flushes" to flushes, "floor" to endpointer.floor.toInt(),
            "noisy" to endpointer.noisy)
    }
}

/** On-device recognizer (GigaAM CTC, legacy Canary, or TinyASR) segmented by a silero VAD, for
 *  the continuous voice session. The recognizer is cached across sessions (see cachedRecognizer
 *  below) since constructing it loads the model from disk; the VAD stays per-collection, created
 *  and released in transcribe()'s finally block, so neither cancellation nor a second collect can
 *  leak or clobber a VAD handle. With [warmVad] that per-collection VAD is built ahead of the
 *  session instead of on its path (see spareVad), while [requireWarmBeforeListening] independently
 *  controls whether cold-start PTT waits in the "thinking" prewarm state (Android 10 head units). */
internal class GigaAmAsrEngine @Suppress("LongParameterList") constructor(
    private val modelManager: GigaAmModelManager,
    private val recognizerFactory: () -> RecognizerHandle = {
        if (modelManager.isTinyAsr()) TinyAsrRecognizerHandle(modelManager)
        else RealRecognizerHandle(modelManager)
    },
    private val vadFactory: () -> VadHandle = { RealVadHandle(modelManager) },
    private val loadGuard: AsrLoadGuard? = null,
    private val warmVad: Boolean = false,
    private val requireWarmBeforeListening: Boolean = warmVad,
    // Test seam: where the next spare VAD gets built.
    private val prewarmExecutor: Executor = Executor { task ->
        thread(name = "gigaam-vad-prewarm", isDaemon = true) { task.run() }
    },
    private val preRollMs: Int = 0,
    // Test seam: where the known-good hashes of freshly loaded files are taken (~230 MB read).
    private val integrityExecutor: Executor = Executor { task ->
        thread(name = "gigaam-integrity", isDaemon = true) { task.run() }
    },
) : ContinuousAsr {

    // A tripped guard means the last loads aborted the whole process from native code
    // (corrupt .onnx/.tzf): reporting not-ready blocks every load path (warmUp and transcribe
    // both gate on isReady) until TrackingService has checked the files (AsrGuardRecovery) and reset it.
    override fun isReady(): Boolean = modelManager.isReady() && loadGuard?.isTripped() != true

    // Cached across sessions: creating the recognizer loads the GigaAM model from disk (about a
    // second on the head unit; historically ~1.3 s for v3 on the 780G, field defect APK 337) —
    // paying that on every PTT press delayed both the music duck and the first listened words.
    // The VAD stays per-collection: it is cheap and stateful, so a fresh instance per session
    // is the safe reset.
    @Volatile private var cachedRecognizer: RecognizerHandle? = null

    // warmVad only: one VAD built ahead and not used yet (PR #261, DiLink 3.0 ATTO 3: building it
    // after the start cue swallowed the first words; enabled on all head units to eliminate per-PTT
    // Silero ONNX load + load-guard fsyncs). A session takes it and owns it from then on (closed in
    // its finally), and the next one is built in the background. Written under this engine's monitor;
    // volatile so isWarm() reads it from the main thread without the monitor, which a recognizer
    // load can hold for seconds.
    @Volatile private var spareVad: VadHandle? = null
    private val spareInFlight = AtomicBoolean(false)
    // Monotonic release counter so an off-lock background prewarm that finishes after release()
    // immediately closes its handle instead of re-populating spareVad.
    private var releaseGeneration = 0

    override fun isWarm(): Boolean =
        if (!warmVad) isReady() else isReady() && cachedRecognizer != null && spareVad != null

    override fun requiresWarmBeforeListening(): Boolean = requireWarmBeforeListening

    /** Pre-builds the cached recognizer so the first PTT's transcribe() starts the mic immediately
     *  instead of waiting on model load. With [warmVad] also builds the spare VAD. */
    @Synchronized
    override fun warmUp() {
        if (!isReady()) return
        val recognizer = runCatching { obtainRecognizer() }
        if (warmVad && recognizer.isSuccess && spareVad == null) runCatching { spareVad = buildVad() }
    }

    @Synchronized
    override fun release() {
        releaseGeneration++
        cachedRecognizer?.let { runCatching { it.close() } }
        cachedRecognizer = null
        spareVad?.let { runCatching { it.close() } }
        spareVad = null
    }

    /** Single synchronized build point for the shared recognizer: warmUp() and transcribe()
     *  both funnel through here, so a background warm-up racing a PTT session can never each
     *  load the GigaAM model and orphan the loser's handle. Fast-path returns an already cached
     *  recognizer without acquiring the monitor. */
    private fun obtainRecognizer(): RecognizerHandle {
        cachedRecognizer?.let { return it }
        return synchronized(this) {
            cachedRecognizer ?: run {
                // Bracket the native load with the crash-loop guard: a corrupt model aborts
                // the process inside recognizerFactory() (SIGABRT from JNI), so only the
                // begin mark survives — that asymmetry is how the next start detects it.
                loadGuard?.noteLoadBegin(
                    AsrLoadGuard.ARTIFACT_RECOGNIZER,
                    modelManager.spec.id.takeIf { it.isNotBlank() },
                )
                val handle = runCatching { recognizerFactory() }
                    .onFailure { modelManager.markLoadFailed() }
                    .getOrThrow()
                loadGuard?.noteLoadSuccess(AsrLoadGuard.ARTIFACT_RECOGNIZER)
                recordIntegrity(model = true)
                handle.also { cachedRecognizer = it }
            }
        }
    }

    // Same crash-loop bracket as the recognizer: the silero VAD is a native .onnx load
    // too, and a corrupt file aborts the process the same way. Separate artifact key so
    // a successful recognizer load can't wipe the VAD's crash evidence.
    private fun buildVad(): VadHandle {
        loadGuard?.noteLoadBegin(AsrLoadGuard.ARTIFACT_VAD)
        val vad = vadFactory()
        loadGuard?.noteLoadSuccess(AsrLoadGuard.ARTIFACT_VAD)
        recordIntegrity(model = false)
        return vad
    }

    private val modelIntegrityQueued = AtomicBoolean(false)
    private val vadIntegrityQueued = AtomicBoolean(false)

    /** Once per process and file kind, off the load path: files the native loader just accepted
     *  get their SHA-256 recorded when none is (installs older than the hashes), so a later
     *  tripped load guard can tell a process kill from a corrupt file instead of deleting. */
    private fun recordIntegrity(model: Boolean) {
        val queued = if (model) modelIntegrityQueued else vadIntegrityQueued
        if (!queued.compareAndSet(false, true)) return
        runCatching {
            integrityExecutor.execute {
                runCatching { runBlocking { modelManager.recordIntegrityIfMissing(model) } }
                    .onFailure { Log.w(TAG, "integrity record failed: ${it.message}") }
            }
        }
    }

    /** Builds the next spare off the session's path and off the engine monitor so neither
     *  transcribe() nor release() ever stalls waiting on a background VAD load. One build at a
     *  time; a failure only leaves the next session building its own VAD. */
    private fun prewarmNextVad() {
        if (!spareInFlight.compareAndSet(false, true)) return
        val generation = synchronized(this@GigaAmAsrEngine) { releaseGeneration }
        prewarmExecutor.execute {
            try {
                if (spareVad != null || !isReady()) return@execute
                val built = runCatching { buildVad() }
                    .onFailure { Log.w(TAG, "spare vad build failed", it) }
                    .getOrNull() ?: return@execute
                val orphan = synchronized(this@GigaAmAsrEngine) {
                    if (releaseGeneration == generation && spareVad == null && isReady()) {
                        spareVad = built
                        null
                    } else {
                        built
                    }
                }
                orphan?.let { runCatching { it.close() } }
            } finally {
                spareInFlight.set(false)
            }
        }
    }

    // VAD is a local of the flow builder, so each collection owns its own instance: a second
    // (even concurrent) collect can never clobber or double-release another collection's VAD.
    // The recognizer is shared (cachedRecognizer above) and deliberately outlives every
    // collection's finally block.
    override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
        if (!isReady()) return@flow
        // All builds go through the synchronized obtainRecognizer(): warmUp() (fired from
        // TrackingService/SettingsViewModel outside VoiceController's busy gate) is a second
        // call site into this engine, so an unsynchronized check-then-act could double-load
        // the model and orphan one handle.
        val recognizer = obtainRecognizer()
        val vadStartNs = System.nanoTime()
        val spare = if (warmVad) synchronized(this@GigaAmAsrEngine) { spareVad.also { spareVad = null } } else null
        val vad = spare ?: buildVad()   // recognizer is cached -- no paired close needed on this throw path
        val noise = NoiseGate()
        try {
            // One line per session on every car: how long the session waited for its VAD, so a
            // normal drive shows whether newer head units need the spare too. Milliseconds only.
            val vadMs = (System.nanoTime() - vadStartNs) / NANOS_PER_MS
            Log.i(TAG, "vad ready: ms=$vadMs prebuilt=${spare != null}")
            Trace.event(TraceArea.VOICE, "vad-ready", "ms" to vadMs, "prebuilt" to (spare != null))
            if (warmVad) prewarmNextVad()
            val preRoll = if (preRollMs > 0) SpeechPreRoll(preRollMs * SAMPLE_RATE / 1000) else null
            collectFrames(pcm, vad, preRoll, noise) { segment -> decodeSegment(segment, recognizer) }
        } finally {
            noise.summary()
            vad.close()   // recognizer intentionally NOT closed: cached for the next session
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        // Recorded by LogRecorder: the VAD line belongs to the voice session's story.
        private const val TAG = "VoiceController"
        private const val NANOS_PER_MS = 1_000_000L

        // Silero VAD tuning against field defect APK 335: default threshold=0.5 clipped soft
        // speech onsets ("лышишь меня"); default minSilenceDuration=0.25s split phrases
        // mid-sentence ("в том это где").
        internal const val VAD_THRESHOLD = 0.4f
        internal const val VAD_MIN_SILENCE_SEC = 0.8f
        internal const val VAD_MIN_SPEECH_SEC = 0.25f
        internal const val VAD_MAX_SPEECH_SEC = 15.0f
    }
}

/** Drives per-frame VAD segmentation, road-noise flushing, and pre-roll alignment for one session. */
private suspend fun FlowCollector<ContinuousAsrEvent>.collectFrames(
    pcm: Flow<ShortArray>,
    vad: VadHandle,
    preRoll: SpeechPreRoll?,
    noise: NoiseGate,
    decode: suspend (FloatArray) -> ContinuousAsrEvent?,
) {
    var speaking = false
    var silentMs = 0L
    pcm.collect { shorts ->
        val frame = FloatArray(shorts.size) { i -> shorts[i] / 32768f }
        vad.acceptWaveform(frame)
        preRoll?.append(frame)
        val inSpeech = vad.isSpeechDetected()
        val flushed = noise.endsPhrase(shorts, inSpeech)
        if (flushed) vad.flush()
        if (inSpeech) {
            if (!speaking) {
                preRoll?.speechStart()
                speaking = true
                silentMs = 0L
                emit(ContinuousAsrEvent.SpeechStart)
            }
        } else {
            silentMs += (shorts.size * 1000L) / GigaAmAsrEngine.SAMPLE_RATE
            emit(ContinuousAsrEvent.SilenceTick(silentMs))
        }
        while (!vad.empty()) {
            val segment = popSegment(vad, preRoll)
            speaking = false
            if (segment.isEmpty()) continue
            val event = decode(segment)
            noise.onSegment()
            if (event != null) emit(event)
        }
        if (flushed) {
            vad.reset()
            preRoll?.reset()
            speaking = false
        }
    }
}

/** Pops one queued VAD segment, skipping [SpeechPreRoll.finish] for empty native slices. */
private fun popSegment(vad: VadHandle, preRoll: SpeechPreRoll?): FloatArray {
    if (preRoll == null) {
        val raw = vad.front()
        vad.pop()
        return raw
    }
    val (start, raw) = vad.frontWithStart()
    vad.pop()
    if (raw.isEmpty()) return raw
    return preRoll.finish(start, raw)
}

private fun decodeSegment(
    segment: FloatArray,
    recognizer: RecognizerHandle,
): ContinuousAsrEvent? {
    val text = recognizer.decode(segment)
    return text.takeIf { it.isNotBlank() }?.let { ContinuousAsrEvent.Utterance(it) }
}
