package com.bydmate.app.voice

import kotlinx.coroutines.flow.Flow

/**
 * Routes [ContinuousAsr] calls to the engine matching the active [VoiceLanguage]'s [AsrModelSpec]
 * (or the shared cloud engine when `forLanguage` returns null). Caches one engine per spec and
 * releases the previous engine once whenever the resolved spec changes, so only one offline
 * recognizer stays resident in native memory.
 */
class LanguageRoutedAsr(
    private val language: () -> VoiceLanguage,
    private val engineFor: (AsrModelSpec?) -> ContinuousAsr,
) : ContinuousAsr {

    private val lock = Any()
    private val engines = mutableMapOf<AsrModelSpec?, ContinuousAsr>()
    private var activeSpec: AsrModelSpec? = null
    private var hasActive = false

    private fun current(): ContinuousAsr {
        val spec = AsrModelSpec.forLanguage(language())
        var previous: ContinuousAsr? = null
        val next = synchronized(lock) {
            if (hasActive && activeSpec != spec) {
                previous = engines[activeSpec]
            }
            activeSpec = spec
            hasActive = true
            engines.getOrPut(spec) { engineFor(spec) }
        }
        previous?.release()
        return next
    }

    override fun isReady(): Boolean = current().isReady()

    override fun isWarm(): Boolean = current().isWarm()

    override fun requiresWarmBeforeListening(): Boolean = current().requiresWarmBeforeListening()

    override fun warmUp() = current().warmUp()

    override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = current().transcribe(pcm)

    override fun release() {
        val toRelease = synchronized(lock) {
            hasActive = false
            activeSpec = null
            engines.values.toList()
        }
        toRelease.forEach { it.release() }
    }
}
