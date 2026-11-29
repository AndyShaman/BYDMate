package com.bydmate.app.voice

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceModelDownloadsTest {

    private fun TestScope.buildHolder(
        tts: TtsModelManager = mockk(relaxed = true),
        gigaAm: GigaAmModelManager = mockk(relaxed = true),
        ruStressMarker: RuStressMarker = mockk(relaxed = true),
        continuousAsr: ContinuousAsr = mockk(relaxed = true),
        asrManager: (AsrModelSpec) -> GigaAmModelManager = { gigaAm },
    ): VoiceModelDownloads = VoiceModelDownloads(
        tts = tts,
        gigaAm = gigaAm,
        ruStressMarker = ruStressMarker,
        continuousAsr = continuousAsr,
        scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
        asrManager = asrManager,
    )

    @Test
    fun `downloadTts success marks voice ready, clears progress and preloads stress dict`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val ruStressMarker = mockk<RuStressMarker>(relaxed = true)
        val alena = TtsVoiceCatalog.byId("alena")
        coEvery { tts.download(alena, any()) } returns Result.success(Unit)
        coEvery { tts.ensureStressDict(alena) } returns true
        every { tts.isReady(alena) } returns true

        val holder = buildHolder(tts = tts, ruStressMarker = ruStressMarker)
        advanceUntilIdle()

        holder.downloadTts("alena")
        advanceUntilIdle()

        val state = holder.state.value
        assertTrue("alena" in state.ttsReady)
        assertFalse("alena" in state.ttsProgress)
        assertFalse("alena" in state.ttsFailed)
        verify(exactly = 1) { ruStressMarker.preload() }
    }

    @Test
    fun `downloadTts failure marks voice failed and not ready`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        coEvery { tts.download(any(), any()) } returns Result.failure(RuntimeException("boom"))
        every { tts.isReady(any()) } returns false

        val holder = buildHolder(tts = tts)
        advanceUntilIdle()

        holder.downloadTts("dmitri")
        advanceUntilIdle()

        val state = holder.state.value
        assertTrue("dmitri" in state.ttsFailed)
        assertFalse("dmitri" in state.ttsReady)
        assertFalse("dmitri" in state.ttsProgress)
    }

    @Test
    fun `downloadTts ignores re-entry for the same voice while in flight`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        coEvery { tts.download(any(), any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        every { tts.isReady(any()) } returns true

        val holder = buildHolder(tts = tts)
        advanceUntilIdle()

        holder.downloadTts("ruslan")
        advanceUntilIdle()
        holder.downloadTts("ruslan")
        advanceUntilIdle()

        gate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { tts.download(any(), any()) }
    }

    @Test
    fun `downloadTts downloads two voices independently without failure cross-talk`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val ruslan = TtsVoiceCatalog.byId("ruslan")
        val irina = TtsVoiceCatalog.byId("irina")
        val ruslanGate = CompletableDeferred<Unit>()
        val irinaGate = CompletableDeferred<Unit>()
        coEvery { tts.download(ruslan, any()) } coAnswers {
            ruslanGate.await()
            Result.success(Unit)
        }
        coEvery { tts.download(irina, any()) } coAnswers {
            irinaGate.await()
            Result.failure(RuntimeException("boom"))
        }
        every { tts.isReady(ruslan) } returns true
        every { tts.isReady(irina) } returns false

        val holder = buildHolder(tts = tts)
        advanceUntilIdle()

        holder.downloadTts("ruslan")
        holder.downloadTts("irina")
        advanceUntilIdle()

        assertTrue("ruslan" in holder.state.value.ttsProgress)
        assertTrue("irina" in holder.state.value.ttsProgress)

        irinaGate.complete(Unit)
        advanceUntilIdle()

        assertTrue("irina" in holder.state.value.ttsFailed)
        assertFalse("irina" in holder.state.value.ttsReady)
        assertFalse("irina" in holder.state.value.ttsProgress)
        assertTrue("ruslan" in holder.state.value.ttsProgress)
        assertFalse("ruslan" in holder.state.value.ttsFailed)

        ruslanGate.complete(Unit)
        advanceUntilIdle()

        assertTrue("ruslan" in holder.state.value.ttsReady)
        assertFalse("ruslan" in holder.state.value.ttsFailed)
        assertFalse("ruslan" in holder.state.value.ttsProgress)
        assertTrue("irina" in holder.state.value.ttsFailed)
        assertFalse("irina" in holder.state.value.ttsReady)
    }

    @Test
    fun `downloadTts marks sibling voice ready when they share a modelDirId`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val mark = TtsVoiceCatalog.byId("mark")
        coEvery { tts.download(mark, any()) } returns Result.success(Unit)
        every { tts.isReady(mark) } returns true

        val holder = buildHolder(tts = tts)
        advanceUntilIdle()

        holder.downloadTts("mark")
        advanceUntilIdle()

        assertTrue("mark" in holder.state.value.ttsReady)
        assertTrue("sofia" in holder.state.value.ttsReady)
    }

    @Test
    fun `deleteTts during download cancels it, leaves idle state and deletes model dir once`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val alena = TtsVoiceCatalog.byId("alena")
        val gate = CompletableDeferred<Unit>()
        coEvery { tts.download(alena, any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        every { tts.isReady(any()) } returns true

        val holder = buildHolder(tts = tts)
        advanceUntilIdle()

        holder.downloadTts("alena")
        advanceUntilIdle()
        assertTrue("alena" in holder.state.value.ttsProgress)

        holder.deleteTts("alena")
        advanceUntilIdle()

        assertFalse("alena" in holder.state.value.ttsProgress)
        assertFalse("alena" in holder.state.value.ttsReady)
        assertFalse("alena" in holder.state.value.ttsFailed)

        gate.complete(Unit)
        advanceUntilIdle()

        assertFalse("alena" in holder.state.value.ttsProgress)
        assertFalse("alena" in holder.state.value.ttsReady)
        assertFalse("alena" in holder.state.value.ttsFailed)
        coVerify(exactly = 1) { tts.delete("vits-ru-multi") }
    }

    @Test
    fun `late tts progress callback after deleteTts is ignored`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        val progressSlot = slot<(Int) -> Unit>()
        coEvery { tts.download(any(), capture(progressSlot)) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        every { tts.isReady(any()) } returns true

        val holder = buildHolder(tts = tts)
        advanceUntilIdle()

        holder.downloadTts("dmitri")
        advanceUntilIdle()

        holder.deleteTts("dmitri")
        advanceUntilIdle()

        progressSlot.captured(55)
        assertFalse("dmitri" in holder.state.value.ttsProgress)

        gate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `refresh reads ttsReady and gigaAmReady from managers`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val gigaAm = mockk<GigaAmModelManager>(relaxed = true)
        every { tts.isReady(any()) } returns false
        every { gigaAm.isReady() } returns false

        val holder = buildHolder(tts = tts, gigaAm = gigaAm)
        advanceUntilIdle()
        assertFalse(holder.state.value.gigaAmReady)
        assertTrue(holder.state.value.ttsReady.isEmpty())

        every { gigaAm.isReady() } returns true
        every { tts.isReady(TtsVoiceCatalog.byId("irina")) } returns true
        every { tts.isReady(TtsVoiceCatalog.byId("dmitri")) } returns true

        holder.refresh()
        advanceUntilIdle()

        assertTrue(holder.state.value.gigaAmReady)
        assertEquals(setOf("dmitri", "irina"), holder.state.value.ttsReady)
    }

    @Test
    fun `refresh during downloads keeps their progress`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val gigaAm = mockk<GigaAmModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        every { tts.isReady(any()) } returns false
        every { gigaAm.isReady() } returns false
        coEvery { tts.download(any(), any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        coEvery { gigaAm.download(any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }

        val holder = buildHolder(tts = tts, gigaAm = gigaAm)
        advanceUntilIdle()
        holder.downloadTts("ruslan")
        holder.downloadGigaAm()
        advanceUntilIdle()

        holder.refresh()
        advanceUntilIdle()

        assertTrue("ruslan" in holder.state.value.ttsProgress)
        assertTrue(holder.state.value.gigaAmProgress >= 0)
        gate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `downloadGigaAm success marks ready, resets progress and phase, clears failure and warms up asr`() = runTest {
        val gigaAm = mockk<GigaAmModelManager>(relaxed = true)
        val continuousAsr = mockk<ContinuousAsr>(relaxed = true)
        coEvery { gigaAm.download(any()) } returns Result.success(Unit)
        every { gigaAm.isReady() } returns true

        val holder = buildHolder(gigaAm = gigaAm, continuousAsr = continuousAsr)
        advanceUntilIdle()

        holder.downloadGigaAm()
        advanceUntilIdle()

        val state = holder.state.value
        assertTrue(state.gigaAmReady)
        assertEquals(-1, state.gigaAmProgress)
        assertNull(state.gigaAmPhase)
        assertNull(state.gigaAmFailure)
        verify(exactly = 1) { continuousAsr.warmUp() }
    }

    @Test
    fun `downloadGigaAm storage failure sets gigaAmFailure and subsequent success clears it`() = runTest {
        val gigaAm = mockk<GigaAmModelManager>(relaxed = true)
        val mb = 1024L * 1024L
        val shortfall = GigaAmModelManager.InsufficientStorageException(
            requiredBytes = 500 * mb,
            availableBytes = 120 * mb,
        )
        coEvery { gigaAm.download(any()) } returns Result.failure(shortfall)
        every { gigaAm.isReady() } returns false

        val holder = buildHolder(gigaAm = gigaAm)
        advanceUntilIdle()

        holder.downloadGigaAm()
        advanceUntilIdle()

        assertSame(shortfall, holder.state.value.gigaAmFailure)
        assertFalse(holder.state.value.gigaAmReady)
        assertEquals(-1, holder.state.value.gigaAmProgress)

        coEvery { gigaAm.download(any()) } returns Result.success(Unit)
        every { gigaAm.isReady() } returns true

        holder.downloadGigaAm()
        advanceUntilIdle()

        assertNull(holder.state.value.gigaAmFailure)
        assertTrue(holder.state.value.gigaAmReady)
    }

    @Test
    fun `downloadGigaAm ignores re-entry while in flight`() = runTest {
        val gigaAm = mockk<GigaAmModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        coEvery { gigaAm.download(any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        every { gigaAm.isReady() } returns true

        val holder = buildHolder(gigaAm = gigaAm)
        advanceUntilIdle()

        holder.downloadGigaAm()
        advanceUntilIdle()
        holder.downloadGigaAm()
        advanceUntilIdle()

        gate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { gigaAm.download(any()) }
    }

    @Test
    fun `deleteGigaAm during download cancels it, leaves idle state and deletes once`() = runTest {
        val gigaAm = mockk<GigaAmModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        coEvery { gigaAm.download(any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        every { gigaAm.isReady() } returns true

        val holder = buildHolder(gigaAm = gigaAm)
        advanceUntilIdle()

        holder.downloadGigaAm()
        advanceUntilIdle()

        holder.deleteGigaAm()
        advanceUntilIdle()

        val afterDelete = holder.state.value
        assertEquals(-1, afterDelete.gigaAmProgress)
        assertNull(afterDelete.gigaAmPhase)
        assertFalse(afterDelete.gigaAmReady)
        assertNull(afterDelete.gigaAmFailure)

        gate.complete(Unit)
        advanceUntilIdle()

        val afterGate = holder.state.value
        assertEquals(-1, afterGate.gigaAmProgress)
        assertNull(afterGate.gigaAmPhase)
        assertFalse(afterGate.gigaAmReady)
        assertNull(afterGate.gigaAmFailure)
        coVerify(exactly = 1) { gigaAm.delete() }
    }

    @Test
    fun `late gigaAm progress callback after deleteGigaAm is ignored`() = runTest {
        val gigaAm = mockk<GigaAmModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        val progressSlot = slot<(GigaAmModelManager.Phase, Int) -> Unit>()
        coEvery { gigaAm.download(capture(progressSlot)) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        every { gigaAm.isReady() } returns true

        val holder = buildHolder(gigaAm = gigaAm)
        advanceUntilIdle()

        holder.downloadGigaAm()
        advanceUntilIdle()

        holder.deleteGigaAm()
        advanceUntilIdle()

        progressSlot.captured(GigaAmModelManager.Phase.UNPACK, 55)

        assertEquals(-1, holder.state.value.gigaAmProgress)
        assertNull(holder.state.value.gigaAmPhase)

        gate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `downloadGigaAm exposes reported phase and percent while in flight`() = runTest {
        val gigaAm = mockk<GigaAmModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        val progressSlot = slot<(GigaAmModelManager.Phase, Int) -> Unit>()
        coEvery { gigaAm.download(capture(progressSlot)) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        every { gigaAm.isReady() } returns true

        val holder = buildHolder(gigaAm = gigaAm)
        advanceUntilIdle()

        holder.downloadGigaAm()
        advanceUntilIdle()

        progressSlot.captured(GigaAmModelManager.Phase.UNPACK, 94)
        assertEquals(94, holder.state.value.gigaAmProgress)
        assertEquals(GigaAmModelManager.Phase.UNPACK, holder.state.value.gigaAmPhase)

        gate.complete(Unit)
        advanceUntilIdle()

        assertNull(holder.state.value.gigaAmPhase)
        assertEquals(-1, holder.state.value.gigaAmProgress)
    }

    @Test
    fun `F1 downloadTts for sibling voices sharing modelDirId calls manager once and tracks both`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val mark = TtsVoiceCatalog.byId("mark")
        val sofia = TtsVoiceCatalog.byId("sofia")
        val gate = CompletableDeferred<Unit>()
        every { tts.isReady(any()) } returns false
        coEvery { tts.download(any(), any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }

        val holder = buildHolder(tts = tts)
        advanceUntilIdle()

        holder.downloadTts("mark")
        holder.downloadTts("sofia")
        advanceUntilIdle()

        coVerify(exactly = 1) { tts.download(any(), any()) }
        assertTrue("mark" in holder.state.value.ttsProgress)
        assertTrue("sofia" in holder.state.value.ttsProgress)

        every { tts.isReady(mark) } returns true
        every { tts.isReady(sofia) } returns true
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue("mark" in holder.state.value.ttsReady)
        assertTrue("sofia" in holder.state.value.ttsReady)
        assertFalse("mark" in holder.state.value.ttsProgress)
        assertFalse("sofia" in holder.state.value.ttsProgress)
    }

    @Test
    fun `F2 deleteTts on sibling voice cancels shared download and leaves both not ready and idle`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)
        every { tts.isReady(any()) } returns false
        coEvery { tts.download(any(), any()) } coAnswers {
            try {
                gate.await()
                Result.success(Unit)
            } catch (e: CancellationException) {
                cancelled.set(true)
                throw e
            }
        }

        val holder = buildHolder(tts = tts)
        advanceUntilIdle()

        holder.downloadTts("mark")
        advanceUntilIdle()

        holder.deleteTts("sofia")
        advanceUntilIdle()

        assertTrue("Shared download should be cancelled when deleting sibling", cancelled.get())
        assertFalse("mark" in holder.state.value.ttsProgress)
        assertFalse("sofia" in holder.state.value.ttsProgress)
        assertFalse("mark" in holder.state.value.ttsReady)
        assertFalse("sofia" in holder.state.value.ttsReady)
    }

    /** Dmitri is on disk in an old archive revision; nothing else is downloaded. */
    private fun outdatedDmitriManager(): TtsModelManager = mockk<TtsModelManager>(relaxed = true).also { tts ->
        val dmitri = TtsVoiceCatalog.byId("dmitri")
        every { tts.isReady(any()) } returns false
        every { tts.isOutdated(any()) } returns false
        every { tts.isReady(dmitri) } returns true
        every { tts.isOutdated(dmitri) } returns true
    }

    // The old voice keeps speaking while its new archive downloads: it stays ready the whole time.
    @Test
    fun `updateOutdatedTts downloads an outdated archive once and keeps the voice ready meanwhile`() = runTest {
        val tts = outdatedDmitriManager()
        val dmitri = TtsVoiceCatalog.byId("dmitri")
        val gate = CompletableDeferred<Result<Unit>>()
        coEvery { tts.download(dmitri, any()) } coAnswers { gate.await() }

        val holder = buildHolder(tts = tts)
        advanceUntilIdle()

        holder.updateOutdatedTts()
        holder.updateOutdatedTts()   // a second session start while the first update still runs
        advanceUntilIdle()

        assertTrue("dmitri" in holder.state.value.ttsReady)
        assertTrue("dmitri" in holder.state.value.ttsProgress)

        gate.complete(Result.success(Unit))
        advanceUntilIdle()

        coVerify(exactly = 1) { tts.download(dmitri, any()) }
        coVerify(exactly = 1) { tts.download(any(), any()) }
        val state = holder.state.value
        assertTrue("dmitri" in state.ttsReady)
        assertFalse("dmitri" in state.ttsProgress)
        assertFalse("dmitri" in state.ttsFailed)
    }

    // No network at session start must not paint a working voice red: it still speaks, and the
    // next session start tries again.
    @Test
    fun `failed update leaves the voice ready and not failed`() = runTest {
        val tts = outdatedDmitriManager()
        val dmitri = TtsVoiceCatalog.byId("dmitri")
        coEvery { tts.download(dmitri, any()) } returns Result.failure(RuntimeException("offline"))

        val holder = buildHolder(tts = tts)
        advanceUntilIdle()

        holder.updateOutdatedTts()
        advanceUntilIdle()

        val state = holder.state.value
        assertTrue("dmitri" in state.ttsReady)
        assertFalse("dmitri" in state.ttsFailed)
        assertFalse("dmitri" in state.ttsProgress)

        holder.updateOutdatedTts()
        advanceUntilIdle()
        coVerify(exactly = 2) { tts.download(dmitri, any()) }
    }

    @Test
    fun `updateOutdatedTts leaves current and missing voices alone`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        every { tts.isOutdated(any()) } returns false
        every { tts.isReady(any()) } returns false
        every { tts.isReady(TtsVoiceCatalog.byId("ruslan")) } returns true

        val holder = buildHolder(tts = tts)
        advanceUntilIdle()

        holder.updateOutdatedTts()
        advanceUntilIdle()

        coVerify(exactly = 0) { tts.download(any(), any()) }
    }

    // --- Round C: standalone VAD download and multi-spec ASR downloads ---

    @Test
    fun `downloadVad runs manager downloadVad and marks vadReady on success`() = runTest {
        val gigaAm = mockk<GigaAmModelManager>(relaxed = true)
        var vadReady = false
        every { gigaAm.isVadReady() } answers { vadReady }
        coEvery { gigaAm.downloadVad(any()) } coAnswers {
            vadReady = true
            Result.success(Unit)
        }

        val holder = buildHolder(gigaAm = gigaAm)
        advanceUntilIdle()
        assertFalse(holder.state.value.vadReady)

        holder.downloadVad()
        advanceUntilIdle()

        coVerify(exactly = 1) { gigaAm.downloadVad(any()) }
        assertTrue(holder.state.value.vadReady)
    }

    @Test
    fun `downloadAsr for English uses v4 manager and reports gigaam-v4-ru-en in asrReady`() = runTest {
        val v3Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        var v4Ready = false
        every { v4Manager.spec } returns AsrModelSpec.GIGAAM_V4_RU_EN
        every { v4Manager.isModelReady() } answers { v4Ready }
        every { v4Manager.isReady() } answers { v4Ready }
        coEvery { v4Manager.download(any()) } coAnswers {
            v4Ready = true
            Result.success(Unit)
        }

        val holder = buildHolder(
            gigaAm = v3Manager,
            asrManager = { spec -> if (spec == AsrModelSpec.GIGAAM_V4_RU_EN) v4Manager else v3Manager },
        )
        advanceUntilIdle()
        assertFalse("gigaam-v4-ru-en" in holder.state.value.asrReady)

        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        coVerify(exactly = 1) { v4Manager.download(any()) }
        coVerify(exactly = 0) { v3Manager.download(any()) }
        assertTrue("gigaam-v4-ru-en" in holder.state.value.asrReady)
        assertFalse(holder.state.value.gigaAmReady)
    }

    @Test
    fun `downloadVad refreshes asrReady and gigaAmReady for models already on disk`() = runTest {
        val v3Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        var vadReady = false
        every { v3Manager.spec } returns AsrModelSpec.GIGAAM_V3_RU
        every { v4Manager.spec } returns AsrModelSpec.GIGAAM_V4_RU_EN
        every { v3Manager.isModelReady() } returns true
        every { v4Manager.isModelReady() } returns true
        every { v3Manager.isVadReady() } answers { vadReady }
        every { v4Manager.isVadReady() } answers { vadReady }
        every { v3Manager.isReady() } answers { vadReady }
        every { v4Manager.isReady() } answers { vadReady }
        coEvery { v3Manager.downloadVad(any()) } coAnswers {
            vadReady = true
            Result.success(Unit)
        }

        val holder = buildHolder(
            gigaAm = v3Manager,
            asrManager = { spec -> if (spec == AsrModelSpec.GIGAAM_V4_RU_EN) v4Manager else v3Manager },
        )
        advanceUntilIdle()
        assertFalse(holder.state.value.gigaAmReady)
        assertTrue(holder.state.value.asrReady.isEmpty())

        holder.downloadVad()
        advanceUntilIdle()

        assertTrue(holder.state.value.vadReady)
        assertTrue(holder.state.value.gigaAmReady)
        assertTrue(AsrModelSpec.GIGAAM_V3_RU.id in holder.state.value.asrReady)
        assertTrue(AsrModelSpec.GIGAAM_V4_RU_EN.id in holder.state.value.asrReady)
    }

    @Test
    fun `downloadAsr for v4 refreshes asrReady and gigaAmReady when v3 model was already on disk`() = runTest {
        val v3Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        var vadReady = false
        var v4ModelReady = false
        every { v3Manager.spec } returns AsrModelSpec.GIGAAM_V3_RU
        every { v4Manager.spec } returns AsrModelSpec.GIGAAM_V4_RU_EN
        every { v3Manager.isModelReady() } returns true
        every { v4Manager.isModelReady() } answers { v4ModelReady }
        every { v3Manager.isVadReady() } answers { vadReady }
        every { v4Manager.isVadReady() } answers { vadReady }
        every { v3Manager.isReady() } answers { vadReady }
        every { v4Manager.isReady() } answers { v4ModelReady && vadReady }
        coEvery { v4Manager.download(any()) } coAnswers {
            v4ModelReady = true
            vadReady = true
            Result.success(Unit)
        }

        val holder = buildHolder(
            gigaAm = v3Manager,
            asrManager = { spec -> if (spec == AsrModelSpec.GIGAAM_V4_RU_EN) v4Manager else v3Manager },
        )
        advanceUntilIdle()
        assertFalse(holder.state.value.gigaAmReady)
        assertTrue(holder.state.value.asrReady.isEmpty())

        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        assertTrue(holder.state.value.vadReady)
        assertTrue(holder.state.value.gigaAmReady)
        assertTrue(AsrModelSpec.GIGAAM_V3_RU.id in holder.state.value.asrReady)
        assertTrue(AsrModelSpec.GIGAAM_V4_RU_EN.id in holder.state.value.asrReady)
    }
}
