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
    private val ttsJobs = mutableMapOf<String, Job>() // keyed by modelDirId
    private var gigaAmJob: Job? = null
    private var stateGen = 0L

    init {
        refresh()
    }

    /** Re-reads on-disk readiness from the managers without clearing progress of downloads in flight. */
    fun refresh() {
        scope.launch {
            val genBefore = synchronized(jobsLock) { stateGen }
            val ttsReady = TtsVoiceCatalog.ALL.filter { tts.isReady(it) }.map { it.id }.toSet()
            val gigaAmReady = gigaAm.isReady()
            synchronized(jobsLock) {
                if (stateGen != genBefore) return@launch
                _state.update {
                    it.copy(
                        ttsReady = ttsReady,
                        gigaAmReady = gigaAmReady,
                    )
                }
            }
        }
    }

    /**
     * Downloads the model for [voiceId]. Voices sharing a modelDirId (e.g. artem/alena, mark/sofia)
     * share a single download job and become ready together.
     */
    fun downloadTts(voiceId: String) {
        val voice = TtsVoiceCatalog.byId(voiceId)
        val dirId = voice.modelDirId
        val siblingIds = TtsVoiceCatalog.ALL.filter { it.modelDirId == dirId }.map { it.id }.toSet()
        synchronized(jobsLock) {
            if (ttsJobs.containsKey(dirId)) return // already downloading this archive
            _state.update {
                it.copy(
                    ttsProgress = it.ttsProgress + siblingIds.associateWith { 0 },
                    ttsFailed = it.ttsFailed - siblingIds,
                )
            }
            Log.i(TAG, "download start: $voiceId (dir=$dirId)")
            ttsJobs[dirId] = scope.launch {
                val me = coroutineContext[Job]
                try {
                    val result = tts.download(voice) { pct ->
                        // A late delivery after deleteTts() removed these voices' progress
                        // entries (idle) must not resurrect an in-progress state.
                        _state.update { state ->
                            if (siblingIds.none { it in state.ttsProgress }) state
                            else state.copy(ttsProgress = state.ttsProgress + siblingIds.associateWith { pct })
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
                        if (ttsJobs[dirId] !== me) return@launch
                        ttsJobs.remove(dirId)
                        stateGen++
                        _state.update {
                            it.copy(
                                ttsProgress = it.ttsProgress - siblingIds,
                                ttsReady = if (ready) it.ttsReady + siblingIds else it.ttsReady - siblingIds,
                                // A voice still ready after a failure kept its old archive (a
                                // background update, see updateOutdatedTts): it speaks, so no error.
                                ttsFailed = if (result.isFailure && !ready) it.ttsFailed + siblingIds else it.ttsFailed - siblingIds,
                            )
                        }
                    }
                } finally {
                    synchronized(jobsLock) {
                        if (ttsJobs[dirId] === me) ttsJobs.remove(dirId)
                    }
                }
            }
        }
    }

    /**
     * Fetches the new archive of every downloaded voice whose archive moved on
     * ([TtsModelManager.isOutdated]). The old voice keeps speaking until the new one is
     * published; a failed attempt is retried on the next call.
     */
    fun updateOutdatedTts() {
        scope.launch {
            TtsVoiceCatalog.ALL.distinctBy { it.modelDirId }.filter { tts.isOutdated(it) }.forEach { voice ->
                Log.i(TAG, "outdated archive: ${voice.modelDirId}, fetching revision ${voice.archiveRevision}")
                downloadTts(voice.id)
            }
        }
    }

    /**
     * Deletes the on-disk model for [voiceId]. Cancels any shared download and clears readiness
     * for every voice sharing its modelDirId.
     */
    fun deleteTts(voiceId: String) {
        val voice = TtsVoiceCatalog.byId(voiceId)
        val dirId = voice.modelDirId
        val siblingIds = TtsVoiceCatalog.ALL.filter { it.modelDirId == dirId }.map { it.id }.toSet()
        Log.i(TAG, "delete: $voiceId (dir=$dirId)")
        synchronized(jobsLock) {
            ttsJobs.remove(dirId)?.cancel()
            stateGen++
            _state.update {
                it.copy(
                    ttsReady = it.ttsReady - siblingIds,
                    ttsProgress = it.ttsProgress - siblingIds,
                    ttsFailed = it.ttsFailed - siblingIds,
                )
            }
        }
        // Suspend delete: serialized against download's commit section inside
        // the manager, so a cancelled download can't recreate the dir after us.
        scope.launch { tts.delete(dirId) }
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
                        stateGen++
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
            stateGen++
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
