package com.bydmate.app.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.takeWhile
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Routes [ContinuousAsr] calls to the engine matching the active [VoiceLanguage]'s runnable
 * [AsrModelSpec]. Caches one engine per spec and releases the previous engine once whenever
 * the resolved spec changes, deferring release while any [transcribe] session is still collecting.
 */
class LanguageRoutedAsr(
    private val language: () -> VoiceLanguage,
    private val runnable: (VoiceLanguage) -> AsrModelSpec = AsrModelSpec::forLanguage,
    private val engineFor: (AsrModelSpec) -> ContinuousAsr,
) : ContinuousAsr {

    private data class Acquired(
        val lang: VoiceLanguage,
        val spec: AsrModelSpec,
        val targetSpec: AsrModelSpec,
        val engine: ContinuousAsr,
    )

    private val lock = Any()
    private val engines = mutableMapOf<AsrModelSpec, ContinuousAsr>()
    private val inFlight = IdentityHashMap<ContinuousAsr, Int>()
    private val pendingRelease: MutableSet<ContinuousAsr> = Collections.newSetFromMap(IdentityHashMap())
    private var activeSpec: AsrModelSpec? = null

    private fun acquireCurrent(retainSession: Boolean = false): Acquired {
        val lang = language()
        val spec = runnable(lang)
        val targetSpec = AsrModelSpec.forLanguage(lang)
        var releaseNow: ContinuousAsr? = null
        val next = synchronized(lock) {
            val nextEngine = engines.getOrPut(spec) { engineFor(spec) }
            // Re-selecting an engine before its deferred release cancels that release.
            pendingRelease.remove(nextEngine)
            val prevSpec = activeSpec
            if (prevSpec != null && prevSpec != spec) {
                val prevEngine = engines[prevSpec]
                if (prevEngine != null && prevEngine !== nextEngine) {
                    if ((inFlight[prevEngine] ?: 0) > 0) {
                        pendingRelease += prevEngine
                    } else {
                        // Evict from cache before releasing outside the lock so no concurrent
                        // caller can re-acquire an engine that is about to be released.
                        engines.remove(prevSpec)
                        releaseNow = prevEngine
                    }
                }
            }
            activeSpec = spec
            if (retainSession) {
                inFlight[nextEngine] = (inFlight[nextEngine] ?: 0) + 1
            }
            nextEngine
        }
        releaseNow?.release()
        return Acquired(lang, spec, targetSpec, next)
    }

    private fun finishSession(engine: ContinuousAsr) {
        val shouldRelease = synchronized(lock) {
            val remaining = (inFlight[engine] ?: 1) - 1
            if (remaining <= 0) {
                inFlight.remove(engine)
                val release = pendingRelease.remove(engine)
                if (release) {
                    engines.entries.removeAll { it.value === engine }
                }
                release
            } else {
                inFlight[engine] = remaining
                false
            }
        }
        if (shouldRelease) engine.release()
    }

    private fun current(): ContinuousAsr = acquireCurrent().engine

    override fun isReady(): Boolean = current().isReady()

    override fun isWarm(): Boolean = current().isWarm()

    override fun requiresWarmBeforeListening(): Boolean = current().requiresWarmBeforeListening()

    private fun canRetrySameLanguageFallback(
        first: Acquired,
        pcmSubscribed: Boolean,
        emitted: Boolean,
    ): Boolean {
        if (pcmSubscribed || emitted) return false
        return language() == first.lang && runnable(first.lang) != first.spec
    }

    override fun warmUp() {
        val first = acquireCurrent()
        first.engine.warmUp()
        // If loading a migrated replacement failed and switched runnable() back to a legacy
        // fallback for the same language (e.g. TinyASR ES -> Canary ES), warm up that fallback.
        if (language() == first.lang && runnable(first.lang) != first.spec) {
            val fallback = acquireCurrent()
            if (fallback.lang == first.lang && fallback.spec != first.spec) {
                fallback.engine.warmUp()
            }
        }
    }

    override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
        val first = acquireCurrent(retainSession = true)
        var pcmSubscribed = false
        var emitted = false
        val err = try {
            runCatching {
                val gatedPcm = pcm
                    .onStart { pcmSubscribed = true }
                    .takeWhile { AsrModelSpec.forLanguage(language()) == first.targetSpec }
                first.engine.transcribe(gatedPcm).collect { ev ->
                    emitted = true
                    emit(ev)
                }
            }.exceptionOrNull()
        } finally {
            finishSession(first.engine)
        }
        if (err != null) {
            if (err is CancellationException || !canRetrySameLanguageFallback(first, pcmSubscribed, emitted)) {
                throw err
            }
            val fallback = acquireCurrent(retainSession = true)
            try {
                if (fallback.lang != first.lang || fallback.spec == first.spec) throw err
                val gatedPcm = pcm.takeWhile { AsrModelSpec.forLanguage(language()) == first.targetSpec }
                emitAll(fallback.engine.transcribe(gatedPcm))
            } finally {
                finishSession(fallback.engine)
            }
        }
    }

    override fun release() {
        val releaseNow = mutableListOf<ContinuousAsr>()
        synchronized(lock) {
            activeSpec = null
            val iter = engines.entries.iterator()
            while (iter.hasNext()) {
                val engine = iter.next().value
                if ((inFlight[engine] ?: 0) > 0) {
                    pendingRelease += engine
                } else {
                    pendingRelease.remove(engine)
                    iter.remove()
                    releaseNow += engine
                }
            }
        }
        releaseNow.forEach { it.release() }
    }
}
