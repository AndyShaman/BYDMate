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
class VoiceModelDownloads @Suppress("LongParameterList") internal constructor(
    private val tts: TtsModelManager,
    private val gigaAm: GigaAmModelManager,
    private val ruStressMarker: RuStressMarker,
    private val continuousAsr: ContinuousAsr,
    private val scope: CoroutineScope,
    private val asrManager: (AsrModelSpec) -> GigaAmModelManager = { gigaAm },
) {
    @Inject
    constructor(
        tts: TtsModelManager,
        gigaAm: GigaAmModelManager,
        asrModels: AsrModels,
        ruStressMarker: RuStressMarker,
        continuousAsr: ContinuousAsr,
    ) : this(
        tts = tts,
        gigaAm = gigaAm,
        ruStressMarker = ruStressMarker,
        continuousAsr = continuousAsr,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        asrManager = asrModels::manager,
    )

    @Suppress("LongParameterList")
    data class State(
        val ttsReady: Set<String> = emptySet(),
        val ttsProgress: Map<String, Int> = emptyMap(),
        val ttsFailed: Set<String> = emptySet(),
        val vadReady: Boolean = false,
        val vadProgress: Int = -1,
        val vadFailure: Throwable? = null,
        val asrReady: Set<String> = emptySet(),
        val asrProgress: Map<String, Int> = emptyMap(),
        val asrPhase: Map<String, GigaAmModelManager.Phase> = emptyMap(),
        val asrFailure: Map<String, Throwable> = emptyMap(),
    ) {
        internal fun withAsrStart(specId: String): State = copy(
            asrProgress = asrProgress + (specId to 0),
            asrPhase = asrPhase + (specId to GigaAmModelManager.Phase.DOWNLOAD),
            asrFailure = asrFailure - specId,
        )

        internal fun withAsrProgress(
            specId: String,
            phase: GigaAmModelManager.Phase,
            pct: Int,
        ): State = if (specId !in asrProgress) this else copy(
            asrProgress = asrProgress + (specId to pct),
            asrPhase = asrPhase + (specId to phase),
        )

        internal fun withAsrFinish(
            specId: String,
            ready: Boolean,
            vadReady: Boolean,
            err: Throwable?,
        ): State = copy(
            asrProgress = asrProgress - specId,
            asrPhase = asrPhase - specId,
            asrReady = if (ready) asrReady + specId else asrReady - specId,
            asrFailure = if (err != null) asrFailure + (specId to err) else asrFailure - specId,
            vadReady = vadReady,
        )
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val jobsLock = Any()
    private val ttsJobs = mutableMapOf<String, Job>() // keyed by modelDirId
    private val asrJobs = mutableMapOf<String, Job>() // keyed by AsrModelSpec.id
    private var vadJob: Job? = null
    private var migrationJob: Job? = null
    private var stateGen = 0L

    init {
        refresh()
    }

    private fun readAsrReady(): Set<String> =
        AsrModelSpec.ALL
            .filter { asrManager(it).let { mgr -> mgr.isReady() && !mgr.hasLoadFailed() } }
            .map { it.id }
            .toSet()

    /** Re-reads on-disk readiness from the managers without clearing progress of downloads in flight. */
    fun refresh() {
        scope.launch {
            val genBefore = synchronized(jobsLock) { stateGen }
            val ttsReady = TtsVoiceCatalog.ALL.filter { tts.isReady(it) }.map { it.id }.toSet()
            val vadReady = gigaAm.isVadReady()
            val asrReady = readAsrReady()
            synchronized(jobsLock) {
                if (stateGen != genBefore) return@launch
                _state.update {
                    it.copy(
                        ttsReady = ttsReady,
                        vadReady = vadReady,
                        asrReady = asrReady,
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

    /** Downloads only the shared speech detector (silero VAD) for online voice languages. */
    fun downloadVad() {
        synchronized(jobsLock) {
            if (vadJob != null) return
            _state.update { it.copy(vadProgress = 0, vadFailure = null) }
            Log.i(TAG, "download start: vad")
            vadJob = scope.launch {
                val me = coroutineContext[Job]
                try {
                    val result = gigaAm.downloadVad { pct ->
                        _state.update { if (it.vadProgress < 0) it else it.copy(vadProgress = pct) }
                    }
                    coroutineContext.ensureActive()
                    val ready = gigaAm.isVadReady()
                    val refreshedAsrReady = if (result.isSuccess) readAsrReady() else null
                    val err = result.exceptionOrNull()
                    if (err == null) Log.i(TAG, "download ok: vad")
                    else Log.w(TAG, "download failed: vad (${err.javaClass.simpleName})")
                    synchronized(jobsLock) {
                        if (vadJob !== me) return@launch
                        vadJob = null
                        stateGen++
                        _state.update {
                            it.copy(
                                vadReady = ready,
                                vadProgress = -1,
                                vadFailure = err,
                                asrReady = refreshedAsrReady ?: it.asrReady,
                            )
                        }
                    }
                    if (result.isSuccess) scope.launch { runCatching { continuousAsr.warmUp() } }
                } finally {
                    synchronized(jobsLock) { if (vadJob === me) vadJob = null }
                }
            }
        }
    }

    /** Downloads the ASR model for [spec] and warms up ASR on success. */
    fun downloadAsr(spec: AsrModelSpec) {
        startAsrDownload(spec, recordFailure = true)
    }

    /**
     * Migrates legacy ASR installs in the background:
     * - Russian: GigaAM v3 -> GigaAM v4
     * - Spanish: Canary 180M -> TinyASR
     * Keeps the legacy model on disk until the replacement has loaded successfully in native code.
     */
    fun migrateLegacyAsr() {
        synchronized(jobsLock) {
            if (migrationJob?.isActive == true) return
            migrationJob = scope.launch {
                val me = coroutineContext[Job]
                try {
                    for ((legacySpec, targetSpec, label) in LEGACY_MIGRATIONS) {
                        val legacy = asrManager(legacySpec)
                        val target = asrManager(targetSpec)
                        when {
                            target.hasLoadFailed() && legacy.isReady() -> {
                                Log.w(TAG, "migrate $label asr: ${targetSpec.id} load failed, keeping ${legacySpec.id} and clearing broken replacement")
                                deleteAsr(targetSpec)
                            }
                            target.isReady() && target.hasLoadedOk() && legacy.hasFilesOnDisk() ->
                                if (legacy.deleteIfReplacedBy(target)) {
                                    Log.i(TAG, "migrate $label asr: ${targetSpec.id} loaded ok, deleted leftover ${legacySpec.id}")
                                    refresh()
                                }
                            target.isReady() ->
                                Log.d(TAG, "migrate $label asr: ${targetSpec.id} ready, keeping ${legacySpec.id} if present")
                            legacy.isReady() -> {
                                Log.i(TAG, "migrate $label asr: start ${legacySpec.id} -> ${targetSpec.id}")
                                startAsrDownload(targetSpec, recordFailure = false).join()
                            }
                        }
                    }
                } finally {
                    synchronized(jobsLock) { if (migrationJob === me) migrationJob = null }
                }
            }
        }
    }

    private fun startAsrDownload(spec: AsrModelSpec, recordFailure: Boolean): Job {
        val manager = asrManager(spec)
        synchronized(jobsLock) {
            asrJobs[spec.id]?.let { return it }
            _state.update { it.withAsrStart(spec.id) }
            Log.i(TAG, "download start: asr/${spec.id}")
            val job = scope.launch {
                val me = coroutineContext[Job]
                try {
                    val result = manager.download { phase, pct ->
                        _state.update { it.withAsrProgress(spec.id, phase, pct) }
                    }
                    coroutineContext.ensureActive()
                    val ready = manager.isReady() && !manager.hasLoadFailed()
                    val vadReady = gigaAm.isVadReady() || manager.isVadReady()
                    val refreshedAsrReady = if (result.isSuccess) readAsrReady() else null
                    val err = result.exceptionOrNull()
                    if (err == null) Log.i(TAG, "download ok: asr/${spec.id}")
                    else Log.w(TAG, "download failed: asr/${spec.id} (${err.javaClass.simpleName})")
                    val reportedErr = if (recordFailure) err else null
                    synchronized(jobsLock) {
                        if (asrJobs[spec.id] !== me) return@launch
                        asrJobs.remove(spec.id)
                        stateGen++
                        _state.update {
                            val finished = it.withAsrFinish(spec.id, ready, vadReady, reportedErr)
                            if (refreshedAsrReady != null) {
                                finished.copy(asrReady = refreshedAsrReady)
                            } else {
                                finished
                            }
                        }
                    }
                    if (result.isSuccess) {
                        scope.launch {
                            runCatching { continuousAsr.warmUp() }
                            if (!manager.isReady() || manager.hasLoadFailed()) refresh()
                        }
                    }
                } finally {
                    synchronized(jobsLock) { if (asrJobs[spec.id] === me) asrJobs.remove(spec.id) }
                }
            }
            asrJobs[spec.id] = job
            return job
        }
    }

    /** Cancels any in-flight download for [spec] and removes its model files from disk (keeping shared VAD). */
    fun deleteAsr(spec: AsrModelSpec) {
        Log.i(TAG, "delete: asr/${spec.id}")
        synchronized(jobsLock) {
            asrJobs.remove(spec.id)?.cancel()
            stateGen++
            _state.update { s ->
                s.copy(
                    asrReady = s.asrReady - spec.id,
                    asrProgress = s.asrProgress - spec.id,
                    asrPhase = s.asrPhase - spec.id,
                    asrFailure = s.asrFailure - spec.id,
                )
            }
        }
        // Suspend delete: serialized against download's commit section inside the manager.
        scope.launch { asrManager(spec).delete() }
    }

    companion object {
        private const val TAG = "VoiceModelDownloads"
        private val LEGACY_MIGRATIONS = listOf(
            Triple(AsrModelSpec.GIGAAM_V3_RU, AsrModelSpec.GIGAAM_V4_RU_EN, "ru"),
            Triple(AsrModelSpec.CANARY_ES, AsrModelSpec.TINYASR_ES, "es"),
        )
    }
}
