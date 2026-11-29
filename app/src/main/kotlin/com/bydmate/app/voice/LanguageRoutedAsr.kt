package com.bydmate.app.voice

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Routes [ContinuousAsr] calls to the engine matching the active [VoiceLanguage]'s runnable
 * [AsrModelSpec] (or the shared cloud engine when [runnable] returns null). Caches one engine per
 * spec and releases the previous engine once whenever the resolved spec changes, deferring release
 * while any [transcribe] session is still collecting on that engine.
 */
class LanguageRoutedAsr(
    private val language: () -> VoiceLanguage,
    private val runnable: (VoiceLanguage) -> AsrModelSpec? = AsrModelSpec::forLanguage,
    private val engineFor: (AsrModelSpec?) -> ContinuousAsr,
) : ContinuousAsr {

    private val lock = Any()
    private val engines = mutableMapOf<AsrModelSpec?, ContinuousAsr>()
    private val inFlight = IdentityHashMap<ContinuousAsr, Int>()
    private val pendingRelease: MutableSet<ContinuousAsr> = Collections.newSetFromMap(IdentityHashMap())
    private var activeSpec: AsrModelSpec? = null
    private var hasActive = false

    private fun acquireCurrent(retainSession: Boolean = false): Pair<AsrModelSpec?, ContinuousAsr> {
        val lang = language()
        val spec = runnable(lang)
        val targetSpec = AsrModelSpec.forLanguage(lang)
        var releaseNow: ContinuousAsr? = null
        val next = synchronized(lock) {
            val nextEngine = engines.getOrPut(spec) { engineFor(spec) }
            // Re-selecting an engine before its deferred release cancels that release.
            pendingRelease.remove(nextEngine)
            if (hasActive && activeSpec != spec) {
                val prevEngine = engines[activeSpec]
                if (prevEngine != null && prevEngine !== nextEngine) {
                    if ((inFlight[prevEngine] ?: 0) > 0) {
                        pendingRelease += prevEngine
                    } else {
                        releaseNow = prevEngine
                    }
                }
            }
            activeSpec = spec
            hasActive = true
            if (retainSession) {
                inFlight[nextEngine] = (inFlight[nextEngine] ?: 0) + 1
            }
            nextEngine
        }
        releaseNow?.release()
        return targetSpec to next
    }

    private fun finishSession(engine: ContinuousAsr) {
        val shouldRelease = synchronized(lock) {
            val remaining = (inFlight[engine] ?: 1) - 1
            if (remaining <= 0) {
                inFlight.remove(engine)
                pendingRelease.remove(engine)
            } else {
                inFlight[engine] = remaining
                false
            }
        }
        if (shouldRelease) engine.release()
    }

    private fun current(): ContinuousAsr = acquireCurrent().second

    override fun isReady(): Boolean = current().isReady()

    override fun isWarm(): Boolean = current().isWarm()

    override fun requiresWarmBeforeListening(): Boolean = current().requiresWarmBeforeListening()

    override fun warmUp() = current().warmUp()

    override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
        val (boundSpec, engine) = acquireCurrent(retainSession = true)
        try {
            val gatedPcm = pcm.takeWhile { AsrModelSpec.forLanguage(language()) == boundSpec }
            emitAll(engine.transcribe(gatedPcm))
        } finally {
            finishSession(engine)
        }
    }

    override fun release() {
        val releaseNow = mutableListOf<ContinuousAsr>()
        synchronized(lock) {
            hasActive = false
            activeSpec = null
            for (engine in engines.values) {
                if ((inFlight[engine] ?: 0) > 0) {
                    pendingRelease += engine
                } else {
                    pendingRelease.remove(engine)
                    releaseNow += engine
                }
            }
        }
        releaseNow.forEach { it.release() }
    }
}
