package com.bydmate.app.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageRoutedAsrTest {

    private class RecordingAsr(
        private val ready: Boolean = true,
        private val warm: Boolean = true,
        private val event: ContinuousAsrEvent? = null,
    ) : ContinuousAsr {
        var isReadyCalls = 0
        var isWarmCalls = 0
        var warmUpCalls = 0
        var transcribeCalls = 0
        var releaseCalls = 0

        override fun isReady(): Boolean {
            isReadyCalls++
            return ready
        }

        override fun isWarm(): Boolean {
            isWarmCalls++
            return warm
        }

        override fun warmUp() {
            warmUpCalls++
        }

        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> {
            transcribeCalls++
            return if (event != null) flowOf(event) else flowOf()
        }

        override fun release() {
            releaseCalls++
        }
    }

    @Test
    fun `routes isReady, isWarm, warmUp and transcribe to engine for current language spec`() = runTest {
        var currentLanguage = VoiceLanguage.RU
        val engines = mutableMapOf<AsrModelSpec?, RecordingAsr>()
        val router = LanguageRoutedAsr({ currentLanguage }) { spec ->
            engines.getOrPut(spec) {
                RecordingAsr(event = ContinuousAsrEvent.Utterance("from-${spec?.id ?: "cloud"}"))
            }
        }

        suspend fun exercise(): List<ContinuousAsrEvent> {
            assertTrue(router.isReady())
            assertTrue(router.isWarm())
            router.warmUp()
            return router.transcribe(flowOf(ShortArray(160))).toList()
        }

        assertEquals(listOf(ContinuousAsrEvent.Utterance("from-gigaam-v3-ru")), exercise())
        val ru = engines.getValue(AsrModelSpec.GIGAAM_V3_RU)
        assertEquals(1, ru.isReadyCalls)
        assertEquals(1, ru.isWarmCalls)
        assertEquals(1, ru.warmUpCalls)
        assertEquals(1, ru.transcribeCalls)

        currentLanguage = VoiceLanguage.EN
        assertEquals(listOf(ContinuousAsrEvent.Utterance("from-gigaam-v4-ru-en")), exercise())
        val en = engines.getValue(AsrModelSpec.GIGAAM_V4_RU_EN)
        assertEquals(1, en.isReadyCalls)
        assertEquals(1, en.isWarmCalls)
        assertEquals(1, en.warmUpCalls)
        assertEquals(1, en.transcribeCalls)

        listOf(VoiceLanguage.DE, VoiceLanguage.KK, VoiceLanguage.AR).forEachIndexed { idx, lang ->
            currentLanguage = lang
            assertEquals(listOf(ContinuousAsrEvent.Utterance("from-cloud")), exercise())
            val cloud = engines.getValue(null)
            assertEquals(idx + 1, cloud.isReadyCalls)
            assertEquals(idx + 1, cloud.isWarmCalls)
            assertEquals(idx + 1, cloud.warmUpCalls)
            assertEquals(idx + 1, cloud.transcribeCalls)
        }
    }

    @Test
    fun `caches engines per spec and releases previous engine exactly once on language switch`() = runTest {
        var currentLanguage = VoiceLanguage.RU
        val factoryCounts = mutableMapOf<AsrModelSpec?, Int>()
        val engines = mutableMapOf<AsrModelSpec?, RecordingAsr>()
        val router = LanguageRoutedAsr({ currentLanguage }) { spec ->
            factoryCounts[spec] = (factoryCounts[spec] ?: 0) + 1
            engines.getOrPut(spec) { RecordingAsr() }
        }

        // RU, RU
        router.warmUp()
        router.transcribe(flowOf(ShortArray(160))).toList()
        val v3 = engines.getValue(AsrModelSpec.GIGAAM_V3_RU)
        assertEquals(1, factoryCounts[AsrModelSpec.GIGAAM_V3_RU])
        assertEquals(0, v3.releaseCalls)

        // Switch to EN, then another EN, EN
        currentLanguage = VoiceLanguage.EN
        router.warmUp()
        assertEquals(1, v3.releaseCalls)

        router.transcribe(flowOf(ShortArray(160))).toList()
        router.isReady()
        val v4 = engines.getValue(AsrModelSpec.GIGAAM_V4_RU_EN)
        assertEquals(1, factoryCounts[AsrModelSpec.GIGAAM_V4_RU_EN])
        assertEquals(1, v3.releaseCalls)
        assertEquals(0, v4.releaseCalls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `does not release active engine while transcribe flow is still collecting`() = runTest {
        var currentLanguage = VoiceLanguage.RU
        val aStarted = CompletableDeferred<Unit>()
        val engineA = object : ContinuousAsr {
            var releaseCalls = 0
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                aStarted.complete(Unit)
                pcm.collect { }
            }
            override fun release() {
                releaseCalls++
            }
        }
        val engineB = RecordingAsr()
        val router = LanguageRoutedAsr({ currentLanguage }) { spec ->
            when (spec) {
                AsrModelSpec.GIGAAM_V3_RU -> engineA
                AsrModelSpec.GIGAAM_V4_RU_EN -> engineB
                else -> error("unexpected spec $spec")
            }
        }

        val pcm = Channel<ShortArray>(Channel.UNLIMITED)
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(pcm.receiveAsFlow()).toList()
        }
        aStarted.await()

        currentLanguage = VoiceLanguage.EN
        router.warmUp()

        assertEquals(0, engineA.releaseCalls)
        assertEquals(0, engineB.releaseCalls)

        pcm.close()
        collectJob.join()

        assertEquals(1, engineA.releaseCalls)
        assertEquals(0, engineB.releaseCalls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `language switch stops forwarding frames to open cloud session and completes returned flow`() = runTest {
        var currentLanguage = VoiceLanguage.PL
        val cloudSubscribed = CompletableDeferred<Unit>()
        val receivedFrames = mutableListOf<ShortArray>()
        val cloudEngine = object : ContinuousAsr {
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                cloudSubscribed.complete(Unit)
                pcm.collect { receivedFrames += it }
            }
        }
        val ruEngine = RecordingAsr()
        val router = LanguageRoutedAsr({ currentLanguage }) { spec ->
            if (spec == null) cloudEngine else ruEngine
        }

        val pcm = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(pcm).toList()
        }
        cloudSubscribed.await()

        pcm.emit(shortArrayOf(1))
        pcm.emit(shortArrayOf(2))
        assertEquals(2, receivedFrames.size)

        currentLanguage = VoiceLanguage.RU
        pcm.emit(shortArrayOf(3))
        pcm.emit(shortArrayOf(4))

        withTimeout(2_000L) { collectJob.join() }
        assertEquals(2, receivedFrames.size)
    }
}
