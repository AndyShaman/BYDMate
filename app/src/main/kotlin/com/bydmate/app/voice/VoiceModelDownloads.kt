package com.bydmate.app.voice

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-wide holder for offline voice (TTS) and speech-recognition (GigaAM) model downloads.
 *
 * Lives in the singleton graph with its own [CoroutineScope] so a download keeps running when
 * the Settings screen or setup wizard closes, and every screen observes the same state.
 */
@Singleton
class VoiceModelDownloads internal constructor(
    private val tts: TtsModelManager,
    private val gigaAm: GigaAmModelManager,
    private val ruStressMarker: RuStressMarker,
    private val continuousAsr: ContinuousAsr,
    private val scope: CoroutineScope,
) {
    @Inject
    constructor(
        tts: TtsModelManager,
        gigaAm: GigaAmModelManager,
        ruStressMarker: RuStressMarker,
        continuousAsr: ContinuousAsr,
    ) : this(
        tts = tts,
        gigaAm = gigaAm,
        ruStressMarker = ruStressMarker,
        continuousAsr = continuousAsr,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )

    data class State(
        val ttsReady: Set<String> = emptySet(),
        val ttsProgress: Map<String, Int> = emptyMap(),
        val ttsFailed: Set<String> = emptySet(),
        val gigaAmReady: Boolean = false,
        val gigaAmProgress: Int = -1,
        val gigaAmPhase: GigaAmModelManager.Phase? = null,
        val gigaAmFailure: Throwable? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val jobsLock = Any()
    private val ttsJobs = mutableMapOf<String, Job>()
    private var gigaAmJob: Job? = null

    init {
        refresh()
    }

    /** Re-reads on-disk readiness from the managers without clearing progress of downloads in flight. */
    fun refresh() {
        scope.launch {
            val ttsReady = TtsVoiceCatalog.ALL.filter { tts.isReady(it) }.map { it.id }.toSet()
            val gigaAmReady = gigaAm.isReady()
            _state.update {
                it.copy(
                    ttsReady = ttsReady,
                    gigaAmReady = gigaAmReady,
                )
            }
        }
    }

    /**
     * Downloads the model for [voiceId]. Voices sharing a modelDirId (e.g. artem/alena, mark/sofia)
     * become ready together, since they share the same on-disk download.
     */
    fun downloadTts(voiceId: String) {
        val voice = TtsVoiceCatalog.byId(voiceId)
        val siblingIds = TtsVoiceCatalog.ALL.filter { it.modelDirId == voice.modelDirId }.map { it.id }.toSet()
        synchronized(jobsLock) {
            if (_state.value.ttsProgress.containsKey(voiceId)) return // already downloading
            _state.update {
                it.copy(
                    ttsProgress = it.ttsProgress + (voiceId to 0),
                    ttsFailed = it.ttsFailed - voiceId,
                )
            }
            Log.i(TAG, "download start: $voiceId")
            ttsJobs[voiceId] = scope.launch {
                val me = coroutineContext[Job]
                try {
                    val result = tts.download(voice) { pct ->
                        // A late delivery after deleteTts() removed this voice's progress
                        // entry (idle) must not resurrect an in-progress state.
                        _state.update {
                            if (!it.ttsProgress.containsKey(voiceId)) it
                            else it.copy(ttsProgress = it.ttsProgress + (voiceId to pct))
                        }
                    }
                    coroutineContext.ensureActive()
                    if (result.isSuccess && tts.ensureStressDict(voice)) {
                        ruStressMarker.preload()
                    }
                    val ready = tts.isReady(voice)
                    val err = result.exceptionOrNull()
                    if (err == null) {
                        Log.i(TAG, "download ok: $voiceId")
                    } else {
                        Log.w(TAG, "download failed: $voiceId (${err.javaClass.simpleName})")
                    }
                    synchronized(jobsLock) {
                        if (ttsJobs[voiceId] !== me) return@launch
                        ttsJobs.remove(voiceId)
                        _state.update {
                            it.copy(
                                ttsProgress = it.ttsProgress - voiceId,
                                ttsReady = if (ready) it.ttsReady + siblingIds else it.ttsReady - siblingIds,
                                ttsFailed = if (result.isFailure) it.ttsFailed + voiceId else it.ttsFailed - voiceId,
                            )
                        }
                    }
                } finally {
                    synchronized(jobsLock) {
                        if (ttsJobs[voiceId] === me) ttsJobs.remove(voiceId)
                    }
                }
            }
        }
    }

    /**
     * Deletes the on-disk model for [voiceId]. Clears readiness for every voice sharing
     * its modelDirId, since the delete removes their shared download.
     */
    fun deleteTts(voiceId: String) {
        val voice = TtsVoiceCatalog.byId(voiceId)
        val siblingIds = TtsVoiceCatalog.ALL.filter { it.modelDirId == voice.modelDirId }.map { it.id }.toSet()
        Log.i(TAG, "delete: $voiceId")
        synchronized(jobsLock) {
            ttsJobs.remove(voiceId)?.cancel()
            _state.update {
                it.copy(
                    ttsReady = it.ttsReady - siblingIds,
                    ttsProgress = it.ttsProgress - voiceId,
                    ttsFailed = it.ttsFailed - voiceId,
                )
            }
        }
        // Suspend delete: serialized against download's commit section inside
        // the manager, so a cancelled download can't recreate the dir after us.
        scope.launch { tts.delete(voice.modelDirId) }
    }

    /** Downloads the offline GigaAM speech-recognition model and warms up ASR on success. */
    fun downloadGigaAm() {
        synchronized(jobsLock) {
            if (_state.value.gigaAmProgress >= 0) return // already downloading
            _state.update {
                it.copy(
                    gigaAmProgress = 0,
                    gigaAmPhase = GigaAmModelManager.Phase.DOWNLOAD,
                    gigaAmFailure = null,
                )
            }
            Log.i(TAG, "download start: gigaam")
            gigaAmJob = scope.launch {
                val me = coroutineContext[Job]
                try {
                    val result = gigaAm.download { phase, pct ->
                        // A late delivery after deleteGigaAm() reset progress to -1 (idle) must
                        // not resurrect an in-progress state.
                        _state.update {
                            if (it.gigaAmProgress < 0) it
                            else it.copy(gigaAmProgress = pct, gigaAmPhase = phase)
                        }
                    }
                    coroutineContext.ensureActive()
                    val ready = gigaAm.isReady()
                    val err = result.exceptionOrNull()
                    if (err == null) {
                        Log.i(TAG, "download ok: gigaam")
                    } else {
                        Log.w(TAG, "download failed: gigaam (${err.javaClass.simpleName})")
                    }
                    synchronized(jobsLock) {
                        if (gigaAmJob !== me) return@launch
                        gigaAmJob = null
                        _state.update {
                            it.copy(
                                gigaAmProgress = -1,
                                gigaAmPhase = null,
                                gigaAmReady = ready,
                                gigaAmFailure = err,
                            )
                        }
                    }
                    // Pre-warm the recognizer right after a successful download so the first PTT
                    // doesn't pay the cold model-load cost.
                    if (result.isSuccess) {
                        scope.launch { runCatching { continuousAsr.warmUp() } }
                    }
                } finally {
                    synchronized(jobsLock) {
                        if (gigaAmJob === me) gigaAmJob = null
                    }
                }
            }
        }
    }

    /** Cancels any in-flight GigaAM download and removes the model files from disk. */
    fun deleteGigaAm() {
        Log.i(TAG, "delete: gigaam")
        synchronized(jobsLock) {
            gigaAmJob?.cancel()
            gigaAmJob = null
            _state.update {
                it.copy(
                    gigaAmReady = false,
                    gigaAmProgress = -1,
                    gigaAmPhase = null,
                    gigaAmFailure = null,
                )
            }
        }
        // Suspend delete: serialized against download's commit section inside
        // the manager, so a cancelled download can't recreate the files after us.
        scope.launch { gigaAm.delete() }
    }

    companion object {
        private const val TAG = "VoiceModelDownloads"
    }
}
