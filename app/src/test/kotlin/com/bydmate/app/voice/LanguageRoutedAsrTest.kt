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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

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
        val engines = mutableMapOf<AsrModelSpec, RecordingAsr>()
        val router = LanguageRoutedAsr({ currentLanguage }) { spec ->
            engines.getOrPut(spec) {
                RecordingAsr(event = ContinuousAsrEvent.Utterance("from-${spec.id}"))
            }
        }

        suspend fun exercise(): List<ContinuousAsrEvent> {
            assertTrue(router.isReady())
            assertTrue(router.isWarm())
            router.warmUp()
            return router.transcribe(flowOf(ShortArray(160))).toList()
        }

        assertEquals(listOf(ContinuousAsrEvent.Utterance("from-gigaam-v4-ru-en")), exercise())
        val ruEn = engines.getValue(AsrModelSpec.GIGAAM_V4_RU_EN)
        assertEquals(1, ruEn.isReadyCalls)
        assertEquals(1, ruEn.isWarmCalls)
        assertEquals(1, ruEn.warmUpCalls)
        assertEquals(1, ruEn.transcribeCalls)

        currentLanguage = VoiceLanguage.EN
        assertEquals(listOf(ContinuousAsrEvent.Utterance("from-gigaam-v4-ru-en")), exercise())
        assertEquals(2, ruEn.isReadyCalls)
        assertEquals(2, ruEn.isWarmCalls)
        assertEquals(2, ruEn.warmUpCalls)
        assertEquals(2, ruEn.transcribeCalls)

        listOf(
            VoiceLanguage.DE to AsrModelSpec.TINYASR_DE,
            VoiceLanguage.KK to AsrModelSpec.TINYASR_KK,
            VoiceLanguage.AR to AsrModelSpec.TINYASR_AR,
        ).forEach { (lang, expectedSpec) ->
            currentLanguage = lang
            assertEquals(listOf(ContinuousAsrEvent.Utterance("from-${expectedSpec.id}")), exercise())
            val eng = engines.getValue(expectedSpec)
            assertEquals(1, eng.isReadyCalls)
            assertEquals(1, eng.isWarmCalls)
            assertEquals(1, eng.warmUpCalls)
            assertEquals(1, eng.transcribeCalls)
        }
    }

    @Test
    fun `caches engines per spec and releases previous engine exactly once on language switch`() = runTest {
        var currentLanguage = VoiceLanguage.RU
        val factoryCounts = mutableMapOf<AsrModelSpec, Int>()
        val engines = mutableMapOf<AsrModelSpec, RecordingAsr>()
        val router = LanguageRoutedAsr({ currentLanguage }) { spec ->
            factoryCounts[spec] = (factoryCounts[spec] ?: 0) + 1
            engines.getOrPut(spec) { RecordingAsr() }
        }

        // RU, EN share GIGAAM_V4_RU_EN
        router.warmUp()
        router.transcribe(flowOf(ShortArray(160))).toList()
        val v4 = engines.getValue(AsrModelSpec.GIGAAM_V4_RU_EN)
        assertEquals(1, factoryCounts[AsrModelSpec.GIGAAM_V4_RU_EN])
        assertEquals(0, v4.releaseCalls)

        currentLanguage = VoiceLanguage.EN
        router.warmUp()
        assertEquals(1, factoryCounts[AsrModelSpec.GIGAAM_V4_RU_EN])
        assertEquals(0, v4.releaseCalls)

        // Switch to PL (TINYASR_PL): releases v4 once and creates tinyasr-pl once
        currentLanguage = VoiceLanguage.PL
        router.warmUp()
        assertEquals(1, v4.releaseCalls)

        router.transcribe(flowOf(ShortArray(160))).toList()
        router.isReady()
        val pl = engines.getValue(AsrModelSpec.TINYASR_PL)
        assertEquals(1, factoryCounts[AsrModelSpec.TINYASR_PL])
        assertEquals(1, v4.releaseCalls)
        assertEquals(0, pl.releaseCalls)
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
                AsrModelSpec.GIGAAM_V4_RU_EN -> engineA
                AsrModelSpec.TINYASR_PL -> engineB
                else -> error("unexpected spec $spec")
            }
        }

        val pcm = Channel<ShortArray>(Channel.UNLIMITED)
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(pcm.receiveAsFlow()).toList()
        }
        aStarted.await()

        currentLanguage = VoiceLanguage.PL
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
    fun `language switch stops forwarding frames to open session and completes returned flow`() = runTest {
        var currentLanguage = VoiceLanguage.PL
        val plSubscribed = CompletableDeferred<Unit>()
        val receivedFrames = mutableListOf<ShortArray>()
        val plEngine = object : ContinuousAsr {
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                plSubscribed.complete(Unit)
                pcm.collect { receivedFrames += it }
            }
        }
        val ruEngine = RecordingAsr()
        val router = LanguageRoutedAsr({ currentLanguage }) { spec ->
            if (spec == AsrModelSpec.TINYASR_PL) plEngine else ruEngine
        }

        val pcm = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(pcm).toList()
        }
        plSubscribed.await()

        pcm.emit(shortArrayOf(1))
        pcm.emit(shortArrayOf(2))
        assertEquals(2, receivedFrames.size)

        currentLanguage = VoiceLanguage.RU
        pcm.emit(shortArrayOf(3))
        pcm.emit(shortArrayOf(4))

        withTimeout(2_000L) { collectJob.join() }
        assertEquals(2, receivedFrames.size)
    }

    @Test
    fun `transcribe for RU uses v3 engine when runnable returns v3`() = runTest {
        val v3Engine = RecordingAsr(event = ContinuousAsrEvent.Utterance("from-v3"))
        val v4Engine = RecordingAsr(event = ContinuousAsrEvent.Utterance("from-v4"))
        val router = LanguageRoutedAsr(
            language = { VoiceLanguage.RU },
            runnable = { AsrModelSpec.GIGAAM_V3_RU },
            engineFor = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V3_RU -> v3Engine
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Engine
                    else -> error("unexpected spec $spec")
                }
            },
        )

        val events = router.transcribe(flowOf(ShortArray(160))).toList()

        assertEquals(listOf(ContinuousAsrEvent.Utterance("from-v3")), events)
        assertEquals(1, v3Engine.transcribeCalls)
        assertEquals(0, v4Engine.transcribeCalls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `mid-session runnable switch from v3 to v4 keeps open RU session alive, uses v4 next, and releases v3`() = runTest {
        var currentRunnable: AsrModelSpec = AsrModelSpec.GIGAAM_V3_RU
        val v3Subscribed = CompletableDeferred<Unit>()
        val receivedFrames = mutableListOf<ShortArray>()
        val v3Engine = object : ContinuousAsr {
            var releaseCalls = 0
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                v3Subscribed.complete(Unit)
                pcm.collect { receivedFrames += it }
            }
            override fun release() {
                releaseCalls++
            }
        }
        val v4Engine = RecordingAsr(event = ContinuousAsrEvent.Utterance("from-v4"))
        val router = LanguageRoutedAsr(
            language = { VoiceLanguage.RU },
            runnable = { currentRunnable },
            engineFor = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V3_RU -> v3Engine
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Engine
                    else -> error("unexpected spec $spec")
                }
            },
        )

        val pcm = Channel<ShortArray>(Channel.UNLIMITED)
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(pcm.receiveAsFlow()).toList()
        }
        v3Subscribed.await()

        pcm.send(shortArrayOf(1))
        pcm.send(shortArrayOf(2))
        assertEquals(2, receivedFrames.size)

        // v4 finishes downloading mid-session: open v3 session must continue receiving frames until pcm ends.
        currentRunnable = AsrModelSpec.GIGAAM_V4_RU_EN
        pcm.send(shortArrayOf(3))
        pcm.send(shortArrayOf(4))
        assertEquals(4, receivedFrames.size)
        assertTrue(collectJob.isActive)
        assertEquals(0, v3Engine.releaseCalls)

        pcm.close()
        withTimeout(2_000L) { collectJob.join() }

        val nextEvents = router.transcribe(flowOf(shortArrayOf(5))).toList()
        assertEquals(listOf(ContinuousAsrEvent.Utterance("from-v4")), nextEvents)
        assertEquals(1, v4Engine.transcribeCalls)
        assertEquals(1, v3Engine.releaseCalls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `language switch from RU on v3 to PL still stops forwarding frames to open session`() = runTest {
        var currentLanguage = VoiceLanguage.RU
        val v3Subscribed = CompletableDeferred<Unit>()
        val receivedFrames = mutableListOf<ShortArray>()
        val v3Engine = object : ContinuousAsr {
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                v3Subscribed.complete(Unit)
                pcm.collect { receivedFrames += it }
            }
        }
        val plEngine = RecordingAsr()
        val router = LanguageRoutedAsr(
            language = { currentLanguage },
            runnable = { lang: VoiceLanguage -> if (lang == VoiceLanguage.RU) AsrModelSpec.GIGAAM_V3_RU else AsrModelSpec.TINYASR_PL },
            engineFor = { spec -> if (spec == AsrModelSpec.TINYASR_PL) plEngine else v3Engine },
        )

        val pcm = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            router.transcribe(pcm).toList()
        }
        v3Subscribed.await()

        pcm.emit(shortArrayOf(1))
        pcm.emit(shortArrayOf(2))
        assertEquals(2, receivedFrames.size)

        currentLanguage = VoiceLanguage.PL
        pcm.emit(shortArrayOf(3))
        pcm.emit(shortArrayOf(4))

        withTimeout(2_000L) { collectJob.join() }
        assertEquals(2, receivedFrames.size)
    }

    @Test
    fun `concurrent PL to DE to PL switch evicts released engine so new PL session gets fresh instance`() = runTest {
        val currentLanguage = AtomicReference(VoiceLanguage.PL)
        val inPlRelease = CountDownLatch(1)
        val allowPlReleaseFinish = CountDownLatch(1)
        val plCreated = AtomicInteger(0)
        val createdPlEngines = mutableListOf<ContinuousAsr>()
        val pl2TranscribeCalls = AtomicInteger(0)
        val pl2ReleaseCalls = AtomicInteger(0)

        val router = LanguageRoutedAsr({ currentLanguage.get() }) { spec ->
            when (spec) {
                AsrModelSpec.TINYASR_PL -> {
                    val idx = plCreated.incrementAndGet()
                    val eng = object : ContinuousAsr {
                        override fun isReady(): Boolean = true
                        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> {
                            if (idx == 2) pl2TranscribeCalls.incrementAndGet()
                            return flowOf(ContinuousAsrEvent.Utterance("pl-$idx"))
                        }
                        override fun release() {
                            if (idx == 1) {
                                inPlRelease.countDown()
                                check(allowPlReleaseFinish.await(5, TimeUnit.SECONDS))
                            } else {
                                pl2ReleaseCalls.incrementAndGet()
                            }
                        }
                    }
                    synchronized(createdPlEngines) { createdPlEngines += eng }
                    eng
                }
                else -> RecordingAsr()
            }
        }

        // Start on PL so plEngine #1 is cached.
        router.warmUp()
        assertEquals(1, plCreated.get())

        // Thread 1 switches PL -> DE and pauses inside plEngine #1's release() outside the lock.
        currentLanguage.set(VoiceLanguage.DE)
        val switchToDe = thread { router.warmUp() }
        assertTrue(inPlRelease.await(5, TimeUnit.SECONDS))

        // While plEngine #1 is mid-release, Thread 2 switches back to PL and starts transcribing.
        currentLanguage.set(VoiceLanguage.PL)
        val events = router.transcribe(flowOf(ShortArray(160))).toList()

        allowPlReleaseFinish.countDown()
        switchToDe.join(5_000)

        assertEquals(2, plCreated.get())
        assertNotSame(createdPlEngines[0], createdPlEngines[1])
        assertEquals(listOf(ContinuousAsrEvent.Utterance("pl-2")), events)
        assertEquals(1, pl2TranscribeCalls.get())
        assertEquals(0, pl2ReleaseCalls.get())
    }

    @Test
    fun `warmUp and transcribe fall back to Canary ES when migrated TinyASR ES fails to load`() = runTest {
        var tinyFailed = false
        val tinyEngine = object : ContinuousAsr {
            var warmUpCalls = 0
            override fun isReady(): Boolean = true
            override fun warmUp() {
                warmUpCalls++
                tinyFailed = true
            }
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                tinyFailed = true
                error("tinyasr_load_file failed")
            }
        }
        val canaryEngine = RecordingAsr(event = ContinuousAsrEvent.Utterance("hola desde canary"))
        val router = LanguageRoutedAsr(
            language = { VoiceLanguage.ES },
            runnable = { if (tinyFailed) AsrModelSpec.CANARY_ES else AsrModelSpec.TINYASR_ES },
            engineFor = { spec ->
                when (spec) {
                    AsrModelSpec.TINYASR_ES -> tinyEngine
                    AsrModelSpec.CANARY_ES -> canaryEngine
                    else -> error("unexpected spec $spec")
                }
            },
        )

        // warmUp tries TinyASR ES, which fails and marks load-failed -> immediately warms Canary ES.
        router.warmUp()
        assertEquals(1, tinyEngine.warmUpCalls)
        assertEquals(1, canaryEngine.warmUpCalls)

        // Fresh scenario where transcribe() is the first call before warmUp() ran:
        tinyFailed = false
        val router2 = LanguageRoutedAsr(
            language = { VoiceLanguage.ES },
            runnable = { if (tinyFailed) AsrModelSpec.CANARY_ES else AsrModelSpec.TINYASR_ES },
            engineFor = { spec ->
                when (spec) {
                    AsrModelSpec.TINYASR_ES -> tinyEngine
                    AsrModelSpec.CANARY_ES -> canaryEngine
                    else -> error("unexpected spec $spec")
                }
            },
        )
        val events = router2.transcribe(flowOf(ShortArray(160))).toList()
        assertEquals(listOf(ContinuousAsrEvent.Utterance("hola desde canary")), events)
        assertEquals(1, canaryEngine.transcribeCalls)
    }

    @Test
    fun `transcribe does not retry on another language when language switches PL to DE during load failure`() = runTest {
        var currentLanguage = VoiceLanguage.PL
        val plEngine = object : ContinuousAsr {
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                currentLanguage = VoiceLanguage.DE
                error("pl native load failed")
            }
        }
        val deEngine = RecordingAsr(event = ContinuousAsrEvent.Utterance("unexpected-de"))
        val router = LanguageRoutedAsr(
            language = { currentLanguage },
            runnable = AsrModelSpec::forLanguage,
            engineFor = { spec ->
                when (spec) {
                    AsrModelSpec.TINYASR_PL -> plEngine
                    AsrModelSpec.TINYASR_DE -> deEngine
                    else -> error("unexpected spec $spec")
                }
            },
        )

        val err = runCatching { router.transcribe(flowOf(ShortArray(160))).toList() }.exceptionOrNull()
        assertEquals("pl native load failed", err?.message)
        assertEquals(0, deEngine.transcribeCalls)
    }

    @Test
    fun `transcribe does not retry on fallback when pcm stream fails after subscription`() = runTest {
        var switchedToFallback = false
        val tinyEngine = object : ContinuousAsr {
            override fun isReady(): Boolean = true
            override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
                pcm.collect { }
            }
        }
        val canaryEngine = RecordingAsr(event = ContinuousAsrEvent.Utterance("should-not-run"))
        val router = LanguageRoutedAsr(
            language = { VoiceLanguage.ES },
            runnable = { if (switchedToFallback) AsrModelSpec.CANARY_ES else AsrModelSpec.TINYASR_ES },
            engineFor = { spec ->
                when (spec) {
                    AsrModelSpec.TINYASR_ES -> tinyEngine
                    AsrModelSpec.CANARY_ES -> canaryEngine
                    else -> error("unexpected spec $spec")
                }
            },
        )

        val failingMic = flow<ShortArray> {
            switchedToFallback = true
            error("mic read error")
        }
        val err = runCatching { router.transcribe(failingMic).toList() }.exceptionOrNull()
        assertEquals("mic read error", err?.message)
        assertEquals(0, canaryEngine.transcribeCalls)
    }
}
