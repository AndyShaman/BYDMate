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
@Suppress("LargeClass") // one holder, many download, delete and migration sequences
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

    private fun TestScope.buildV4Holder(
        tts: TtsModelManager = mockk(relaxed = true),
        v4Manager: GigaAmModelManager = mockk(relaxed = true),
        v3Manager: GigaAmModelManager = mockk(relaxed = true),
        continuousAsr: ContinuousAsr = mockk(relaxed = true),
    ): VoiceModelDownloads = buildHolder(
        tts = tts,
        gigaAm = v3Manager,
        continuousAsr = continuousAsr,
        asrManager = { spec ->
            when (spec) {
                AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                else -> mockk(relaxed = true)
            }
        },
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
    fun `refresh reads ttsReady and asrReady from managers`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        every { tts.isReady(any()) } returns false
        every { v4Manager.isReady() } returns false

        val holder = buildV4Holder(tts = tts, v4Manager = v4Manager)
        advanceUntilIdle()
        assertTrue(holder.state.value.asrReady.isEmpty())
        assertTrue(holder.state.value.ttsReady.isEmpty())

        every { v4Manager.isReady() } returns true
        every { tts.isReady(TtsVoiceCatalog.byId("irina")) } returns true
        every { tts.isReady(TtsVoiceCatalog.byId("dmitri")) } returns true

        holder.refresh()
        advanceUntilIdle()

        assertEquals(setOf(AsrModelSpec.GIGAAM_V4_RU_EN.id), holder.state.value.asrReady)
        assertEquals(setOf("dmitri", "irina"), holder.state.value.ttsReady)
    }

    @Test
    fun `refresh during downloads keeps their progress`() = runTest {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        every { tts.isReady(any()) } returns false
        every { v4Manager.isReady() } returns false
        coEvery { tts.download(any(), any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        coEvery { v4Manager.download(any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }

        val holder = buildV4Holder(tts = tts, v4Manager = v4Manager)
        advanceUntilIdle()
        holder.downloadTts("ruslan")
        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        holder.refresh()
        advanceUntilIdle()

        assertTrue("ruslan" in holder.state.value.ttsProgress)
        assertTrue((holder.state.value.asrProgress[AsrModelSpec.GIGAAM_V4_RU_EN.id] ?: -1) >= 0)
        gate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `downloadAsr success marks ready, resets progress and phase, clears failure and warms up asr`() = runTest {
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        val continuousAsr = mockk<ContinuousAsr>(relaxed = true)
        coEvery { v4Manager.download(any()) } returns Result.success(Unit)
        every { v4Manager.isReady() } returns true

        val holder = buildV4Holder(v4Manager = v4Manager, continuousAsr = continuousAsr)
        advanceUntilIdle()

        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        val id = AsrModelSpec.GIGAAM_V4_RU_EN.id
        val state = holder.state.value
        assertTrue(id in state.asrReady)
        assertFalse(id in state.asrProgress)
        assertNull(state.asrPhase[id])
        assertNull(state.asrFailure[id])
        verify(exactly = 1) { continuousAsr.warmUp() }
    }

    @Test
    fun `downloadAsr storage failure sets asrFailure and subsequent success clears it`() = runTest {
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        val mb = 1024L * 1024L
        val shortfall = GigaAmModelManager.InsufficientStorageException(
            requiredBytes = 500 * mb,
            availableBytes = 120 * mb,
        )
        coEvery { v4Manager.download(any()) } returns Result.failure(shortfall)
        every { v4Manager.isReady() } returns false

        val holder = buildV4Holder(v4Manager = v4Manager)
        advanceUntilIdle()

        val id = AsrModelSpec.GIGAAM_V4_RU_EN.id
        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        assertSame(shortfall, holder.state.value.asrFailure[id])
        assertFalse(id in holder.state.value.asrReady)
        assertFalse(id in holder.state.value.asrProgress)

        coEvery { v4Manager.download(any()) } returns Result.success(Unit)
        every { v4Manager.isReady() } returns true

        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        assertNull(holder.state.value.asrFailure[id])
        assertTrue(id in holder.state.value.asrReady)
    }

    @Test
    fun `downloadAsr ignores re-entry while in flight`() = runTest {
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        coEvery { v4Manager.download(any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        every { v4Manager.isReady() } returns true

        val holder = buildV4Holder(v4Manager = v4Manager)
        advanceUntilIdle()

        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()
        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        gate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { v4Manager.download(any()) }
    }

    @Test
    fun `deleteAsr during download cancels it, leaves idle state and deletes once`() = runTest {
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        coEvery { v4Manager.download(any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        every { v4Manager.isReady() } returns true

        val holder = buildV4Holder(v4Manager = v4Manager)
        advanceUntilIdle()

        val id = AsrModelSpec.GIGAAM_V4_RU_EN.id
        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        holder.deleteAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        val afterDelete = holder.state.value
        assertFalse(id in afterDelete.asrProgress)
        assertNull(afterDelete.asrPhase[id])
        assertFalse(id in afterDelete.asrReady)
        assertNull(afterDelete.asrFailure[id])

        gate.complete(Unit)
        advanceUntilIdle()

        val afterGate = holder.state.value
        assertFalse(id in afterGate.asrProgress)
        assertNull(afterGate.asrPhase[id])
        assertFalse(id in afterGate.asrReady)
        assertNull(afterGate.asrFailure[id])
        coVerify(exactly = 1) { v4Manager.delete() }
    }

    @Test
    fun `late asr progress callback after deleteAsr is ignored`() = runTest {
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        val progressSlot = slot<(GigaAmModelManager.Phase, Int) -> Unit>()
        coEvery { v4Manager.download(capture(progressSlot)) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        every { v4Manager.isReady() } returns true

        val holder = buildV4Holder(v4Manager = v4Manager)
        advanceUntilIdle()

        val id = AsrModelSpec.GIGAAM_V4_RU_EN.id
        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        holder.deleteAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        progressSlot.captured(GigaAmModelManager.Phase.UNPACK, 55)

        assertFalse(id in holder.state.value.asrProgress)
        assertNull(holder.state.value.asrPhase[id])

        gate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `downloadAsr exposes reported phase and percent while in flight`() = runTest {
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        val progressSlot = slot<(GigaAmModelManager.Phase, Int) -> Unit>()
        coEvery { v4Manager.download(capture(progressSlot)) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        every { v4Manager.isReady() } returns true

        val holder = buildV4Holder(v4Manager = v4Manager)
        advanceUntilIdle()

        val id = AsrModelSpec.GIGAAM_V4_RU_EN.id
        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        progressSlot.captured(GigaAmModelManager.Phase.UNPACK, 94)
        assertEquals(94, holder.state.value.asrProgress[id])
        assertEquals(GigaAmModelManager.Phase.UNPACK, holder.state.value.asrPhase[id])

        gate.complete(Unit)
        advanceUntilIdle()

        assertNull(holder.state.value.asrPhase[id])
        assertFalse(id in holder.state.value.asrProgress)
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
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                    AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()
        assertFalse("gigaam-v4-ru-en" in holder.state.value.asrReady)

        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        coVerify(exactly = 1) { v4Manager.download(any()) }
        coVerify(exactly = 0) { v3Manager.download(any()) }
        assertTrue("gigaam-v4-ru-en" in holder.state.value.asrReady)
        assertFalse(AsrModelSpec.GIGAAM_V3_RU.id in holder.state.value.asrReady)
    }

    @Test
    fun `downloadAsr for Spanish uses canary manager only and reports canary-es in asrReady`() = runTest {
        val v3Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        val canaryManager = mockk<GigaAmModelManager>(relaxed = true)
        var canaryReady = false
        every { canaryManager.spec } returns AsrModelSpec.CANARY_ES
        every { canaryManager.isModelReady() } answers { canaryReady }
        every { canaryManager.isReady() } answers { canaryReady }
        coEvery { canaryManager.download(any()) } coAnswers {
            canaryReady = true
            Result.success(Unit)
        }

        val holder = buildHolder(
            gigaAm = v3Manager,
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                    AsrModelSpec.CANARY_ES -> canaryManager
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()
        assertFalse(AsrModelSpec.CANARY_ES.id in holder.state.value.asrReady)

        holder.downloadAsr(AsrModelSpec.CANARY_ES)
        advanceUntilIdle()

        coVerify(exactly = 1) { canaryManager.download(any()) }
        coVerify(exactly = 0) { v4Manager.download(any()) }
        coVerify(exactly = 0) { v3Manager.download(any()) }
        assertTrue(AsrModelSpec.CANARY_ES.id in holder.state.value.asrReady)
        assertFalse(AsrModelSpec.GIGAAM_V4_RU_EN.id in holder.state.value.asrReady)
        assertFalse(AsrModelSpec.GIGAAM_V3_RU.id in holder.state.value.asrReady)
    }

    @Test
    fun `downloadVad refreshes asrReady for models already on disk`() = runTest {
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
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                    AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()
        assertTrue(holder.state.value.asrReady.isEmpty())

        holder.downloadVad()
        advanceUntilIdle()

        assertTrue(holder.state.value.vadReady)
        assertTrue(AsrModelSpec.GIGAAM_V3_RU.id in holder.state.value.asrReady)
        assertTrue(AsrModelSpec.GIGAAM_V4_RU_EN.id in holder.state.value.asrReady)
    }

    @Test
    fun `downloadAsr for v4 refreshes asrReady when v3 model was already on disk`() = runTest {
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
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                    AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()
        assertTrue(holder.state.value.asrReady.isEmpty())

        holder.downloadAsr(AsrModelSpec.GIGAAM_V4_RU_EN)
        advanceUntilIdle()

        assertTrue(holder.state.value.vadReady)
        assertTrue(AsrModelSpec.GIGAAM_V3_RU.id in holder.state.value.asrReady)
        assertTrue(AsrModelSpec.GIGAAM_V4_RU_EN.id in holder.state.value.asrReady)
    }

    // --- Russian ASR migration (v3 -> v4) ---

    @Test
    fun `migrateRussianAsr downloads v4 once while v3 stays ready, and keeps v3 on v4 download success`() = runTest {
        val v3Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v3ModelReady = true
        var v4ModelReady = false
        val vadReady = true
        val gate = CompletableDeferred<Result<Unit>>()
        every { v3Manager.spec } returns AsrModelSpec.GIGAAM_V3_RU
        every { v4Manager.spec } returns AsrModelSpec.GIGAAM_V4_RU_EN
        every { v3Manager.isModelReady() } answers { v3ModelReady }
        every { v3Manager.hasFilesOnDisk() } answers { v3ModelReady }
        every { v4Manager.isModelReady() } answers { v4ModelReady }
        every { v3Manager.isVadReady() } answers { vadReady }
        every { v4Manager.isVadReady() } answers { vadReady }
        every { v3Manager.isReady() } answers { v3ModelReady && vadReady }
        every { v4Manager.isReady() } answers { v4ModelReady && vadReady }
        every { v4Manager.hasLoadedOk() } returns false
        coEvery { v4Manager.download(any()) } coAnswers {
            val res = gate.await()
            if (res.isSuccess) v4ModelReady = true
            res
        }

        val holder = buildHolder(
            gigaAm = v3Manager,
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                    AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()
        assertTrue(AsrModelSpec.GIGAAM_V3_RU.id in holder.state.value.asrReady)

        holder.migrateLegacyAsr()
        holder.migrateLegacyAsr() // second call while in flight starts nothing
        advanceUntilIdle()

        coVerify(exactly = 1) { v4Manager.download(any()) }
        coVerify(exactly = 0) { v3Manager.download(any()) }
        coVerify(exactly = 0) { v3Manager.delete() }
        assertTrue(AsrModelSpec.GIGAAM_V3_RU.id in holder.state.value.asrReady)
        assertTrue(AsrModelSpec.GIGAAM_V4_RU_EN.id in holder.state.value.asrProgress)

        gate.complete(Result.success(Unit))
        advanceUntilIdle()

        // v3 must stay on disk until v4 has loaded successfully at least once.
        coVerify(exactly = 0) { v3Manager.delete() }
        coVerify(exactly = 0) { v3Manager.deleteVad() }
        coVerify(exactly = 0) { v4Manager.deleteVad() }
        assertEquals(setOf(AsrModelSpec.GIGAAM_V3_RU.id, AsrModelSpec.GIGAAM_V4_RU_EN.id), holder.state.value.asrReady)
        assertTrue(holder.state.value.vadReady)
    }

    @Test
    fun `migrateRussianAsr keeps v3 ready without v3 failure when v4 download fails`() = runTest {
        val v3Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        every { v3Manager.spec } returns AsrModelSpec.GIGAAM_V3_RU
        every { v4Manager.spec } returns AsrModelSpec.GIGAAM_V4_RU_EN
        every { v3Manager.isModelReady() } returns true
        every { v3Manager.hasFilesOnDisk() } returns true
        every { v3Manager.isVadReady() } returns true
        every { v3Manager.isReady() } returns true
        every { v4Manager.isModelReady() } returns false
        every { v4Manager.isVadReady() } returns true
        every { v4Manager.isReady() } returns false
        coEvery { v4Manager.download(any()) } returns Result.failure(RuntimeException("offline"))

        val holder = buildHolder(
            gigaAm = v3Manager,
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                    AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()

        holder.migrateLegacyAsr()
        advanceUntilIdle()

        coVerify(exactly = 0) { v3Manager.delete() }
        val state = holder.state.value
        assertTrue(AsrModelSpec.GIGAAM_V3_RU.id in state.asrReady)
        assertFalse(AsrModelSpec.GIGAAM_V3_RU.id in state.asrFailure)
    }

    @Test
    fun `migrateRussianAsr does nothing when neither v3 nor v4 is ready`() = runTest {
        val v3Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        every { v3Manager.spec } returns AsrModelSpec.GIGAAM_V3_RU
        every { v4Manager.spec } returns AsrModelSpec.GIGAAM_V4_RU_EN
        every { v3Manager.isModelReady() } returns false
        every { v3Manager.hasFilesOnDisk() } returns false
        every { v3Manager.isReady() } returns false
        every { v4Manager.isModelReady() } returns false
        every { v4Manager.isReady() } returns false
        every { v4Manager.hasLoadedOk() } returns false

        val holder = buildHolder(
            gigaAm = v3Manager,
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                    AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()

        holder.migrateLegacyAsr()
        advanceUntilIdle()

        coVerify(exactly = 0) { v4Manager.download(any()) }
        coVerify(exactly = 0) { v3Manager.download(any()) }
        coVerify(exactly = 0) { v3Manager.delete() }
    }

    @Test
    fun `migrateRussianAsr keeps v3 when v4 is ready but has not loaded ok yet`() = runTest {
        val v3Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        every { v3Manager.spec } returns AsrModelSpec.GIGAAM_V3_RU
        every { v4Manager.spec } returns AsrModelSpec.GIGAAM_V4_RU_EN
        every { v3Manager.isModelReady() } returns true
        every { v3Manager.hasFilesOnDisk() } returns true
        every { v3Manager.isVadReady() } returns true
        every { v3Manager.isReady() } returns true
        every { v4Manager.isModelReady() } returns true
        every { v4Manager.isVadReady() } returns true
        every { v4Manager.isReady() } returns true
        every { v4Manager.hasLoadedOk() } returns false

        val holder = buildHolder(
            gigaAm = v3Manager,
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                    AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()

        holder.migrateLegacyAsr()
        advanceUntilIdle()

        coVerify(exactly = 0) { v4Manager.download(any()) }
        coVerify(exactly = 0) { v3Manager.download(any()) }
        coVerify(exactly = 0) { v3Manager.delete() }
        assertTrue(AsrModelSpec.GIGAAM_V3_RU.id in holder.state.value.asrReady)
        assertTrue(AsrModelSpec.GIGAAM_V4_RU_EN.id in holder.state.value.asrReady)
    }

    @Test
    fun `migrateRussianAsr deletes leftover v3 without downloading when v4 is ready and loaded ok`() = runTest {
        val v3Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        var v3OnDisk = true
        val vadReady = true
        every { v3Manager.spec } returns AsrModelSpec.GIGAAM_V3_RU
        every { v4Manager.spec } returns AsrModelSpec.GIGAAM_V4_RU_EN
        every { v3Manager.isModelReady() } answers { v3OnDisk }
        every { v3Manager.hasFilesOnDisk() } answers { v3OnDisk }
        every { v3Manager.isVadReady() } returns vadReady
        every { v3Manager.isReady() } answers { v3OnDisk && vadReady }
        every { v4Manager.isModelReady() } returns true
        every { v4Manager.isVadReady() } returns vadReady
        every { v4Manager.isReady() } returns true
        every { v4Manager.hasLoadedOk() } returns true
        coEvery { v3Manager.deleteIfReplacedBy(v4Manager) } coAnswers { v3OnDisk = false; true }

        val holder = buildHolder(
            gigaAm = v3Manager,
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                    AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()

        holder.migrateLegacyAsr()
        advanceUntilIdle()

        coVerify(exactly = 0) { v4Manager.download(any()) }
        coVerify(exactly = 1) { v3Manager.deleteIfReplacedBy(v4Manager) }
        coVerify(exactly = 0) { v3Manager.deleteVad() }
        coVerify(exactly = 0) { v4Manager.deleteVad() }
        val state = holder.state.value
        assertTrue(AsrModelSpec.GIGAAM_V4_RU_EN.id in state.asrReady)
        assertFalse(AsrModelSpec.GIGAAM_V3_RU.id in state.asrReady)
    }

    @Test
    fun `migrateRussianAsr deletes partial v3 when v4 is ready and loaded ok`() = runTest {
        val v3Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        var v3OnDisk = true
        every { v3Manager.spec } returns AsrModelSpec.GIGAAM_V3_RU
        every { v4Manager.spec } returns AsrModelSpec.GIGAAM_V4_RU_EN
        every { v3Manager.isModelReady() } returns false
        every { v3Manager.hasFilesOnDisk() } answers { v3OnDisk }
        every { v3Manager.isVadReady() } returns true
        every { v3Manager.isReady() } returns false
        every { v4Manager.isModelReady() } returns true
        every { v4Manager.isVadReady() } returns true
        every { v4Manager.isReady() } returns true
        every { v4Manager.hasLoadedOk() } returns true
        coEvery { v3Manager.deleteIfReplacedBy(v4Manager) } coAnswers { v3OnDisk = false; true }

        val holder = buildHolder(
            gigaAm = v3Manager,
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                    AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()

        holder.migrateLegacyAsr()
        advanceUntilIdle()

        coVerify(exactly = 0) { v4Manager.download(any()) }
        coVerify(exactly = 1) { v3Manager.deleteIfReplacedBy(v4Manager) }
        coVerify(exactly = 0) { v3Manager.deleteVad() }
        coVerify(exactly = 0) { v4Manager.deleteVad() }
        assertFalse(AsrModelSpec.GIGAAM_V3_RU.id in holder.state.value.asrReady)
        assertTrue(AsrModelSpec.GIGAAM_V4_RU_EN.id in holder.state.value.asrReady)
    }

    @Test
    fun `migrateRussianAsr does not call delete when v4 loaded ok and v3 has no files on disk`() = runTest {
        val v3Manager = mockk<GigaAmModelManager>(relaxed = true)
        val v4Manager = mockk<GigaAmModelManager>(relaxed = true)
        every { v3Manager.spec } returns AsrModelSpec.GIGAAM_V3_RU
        every { v4Manager.spec } returns AsrModelSpec.GIGAAM_V4_RU_EN
        every { v3Manager.isModelReady() } returns false
        every { v3Manager.hasFilesOnDisk() } returns false
        every { v3Manager.isVadReady() } returns true
        every { v3Manager.isReady() } returns false
        every { v4Manager.isModelReady() } returns true
        every { v4Manager.isVadReady() } returns true
        every { v4Manager.isReady() } returns true
        every { v4Manager.hasLoadedOk() } returns true

        val holder = buildHolder(
            gigaAm = v3Manager,
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.GIGAAM_V4_RU_EN -> v4Manager
                    AsrModelSpec.GIGAAM_V3_RU -> v3Manager
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()

        holder.migrateLegacyAsr()
        advanceUntilIdle()

        coVerify(exactly = 0) { v4Manager.download(any()) }
        coVerify(exactly = 0) { v3Manager.delete() }
    }

    // --- Spanish ASR migration (Canary 180M -> TinyASR) ---

    @Test
    fun `migrateLegacyAsr downloads tinyasr-es while keeping canary-es until first successful load`() = runTest {
        val canary = mockk<GigaAmModelManager>(relaxed = true)
        val tinyEs = mockk<GigaAmModelManager>(relaxed = true)
        var tinyReady = false
        every { canary.spec } returns AsrModelSpec.CANARY_ES
        every { tinyEs.spec } returns AsrModelSpec.TINYASR_ES
        every { canary.isReady() } returns true
        every { canary.hasFilesOnDisk() } returns true
        every { tinyEs.isReady() } answers { tinyReady }
        every { tinyEs.hasLoadedOk() } returns false
        coEvery { tinyEs.download(any()) } coAnswers {
            tinyReady = true
            Result.success(Unit)
        }

        val holder = buildHolder(
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.CANARY_ES -> canary
                    AsrModelSpec.TINYASR_ES -> tinyEs
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()

        holder.migrateLegacyAsr()
        advanceUntilIdle()

        coVerify(exactly = 1) { tinyEs.download(any()) }
        coVerify(exactly = 0) { canary.delete() }
        assertTrue(AsrModelSpec.TINYASR_ES.id in holder.state.value.asrReady)
        assertTrue(AsrModelSpec.CANARY_ES.id in holder.state.value.asrReady)
    }

    @Test
    fun `migrateLegacyAsr deletes leftover canary-es once tinyasr-es has loaded ok`() = runTest {
        val canary = mockk<GigaAmModelManager>(relaxed = true)
        val tinyEs = mockk<GigaAmModelManager>(relaxed = true)
        var canaryOnDisk = true
        every { canary.spec } returns AsrModelSpec.CANARY_ES
        every { tinyEs.spec } returns AsrModelSpec.TINYASR_ES
        every { canary.isReady() } answers { canaryOnDisk }
        every { canary.hasFilesOnDisk() } answers { canaryOnDisk }
        every { tinyEs.isReady() } returns true
        every { tinyEs.hasLoadedOk() } returns true
        coEvery { canary.deleteIfReplacedBy(tinyEs) } coAnswers { canaryOnDisk = false; true }

        val holder = buildHolder(
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.CANARY_ES -> canary
                    AsrModelSpec.TINYASR_ES -> tinyEs
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()

        holder.migrateLegacyAsr()
        advanceUntilIdle()

        coVerify(exactly = 0) { tinyEs.download(any()) }
        coVerify(exactly = 1) { canary.deleteIfReplacedBy(tinyEs) }
        assertTrue(AsrModelSpec.TINYASR_ES.id in holder.state.value.asrReady)
        assertFalse(AsrModelSpec.CANARY_ES.id in holder.state.value.asrReady)
    }

    @Test
    fun `migrateLegacyAsr keeps canary-es and deletes broken tinyasr-es when load failed`() = runTest {
        val canary = mockk<GigaAmModelManager>(relaxed = true)
        val tinyEs = mockk<GigaAmModelManager>(relaxed = true)
        var tinyReady = true
        every { canary.spec } returns AsrModelSpec.CANARY_ES
        every { tinyEs.spec } returns AsrModelSpec.TINYASR_ES
        every { canary.isReady() } returns true
        every { canary.hasFilesOnDisk() } returns true
        every { tinyEs.isReady() } answers { tinyReady }
        every { tinyEs.hasLoadedOk() } returns false
        every { tinyEs.hasLoadFailed() } returns true
        coEvery { tinyEs.delete() } coAnswers { tinyReady = false }

        val holder = buildHolder(
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.CANARY_ES -> canary
                    AsrModelSpec.TINYASR_ES -> tinyEs
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()

        // readAsrReady() excludes load-failed tinyasr-es so UI/routing stay on canary-es.
        assertTrue(AsrModelSpec.CANARY_ES.id in holder.state.value.asrReady)
        assertFalse(AsrModelSpec.TINYASR_ES.id in holder.state.value.asrReady)

        holder.migrateLegacyAsr()
        advanceUntilIdle()

        coVerify(exactly = 0) { canary.delete() }
        coVerify(exactly = 1) { tinyEs.delete() }
        assertTrue(AsrModelSpec.CANARY_ES.id in holder.state.value.asrReady)
        assertFalse(AsrModelSpec.TINYASR_ES.id in holder.state.value.asrReady)
    }

    @Test
    fun `migrateLegacyAsr never deletes canary-es when tinyasr-es has both loadedOk and loadFailed`() = runTest {
        val canary = mockk<GigaAmModelManager>(relaxed = true)
        val tinyEs = mockk<GigaAmModelManager>(relaxed = true)
        var tinyReady = true
        every { canary.spec } returns AsrModelSpec.CANARY_ES
        every { tinyEs.spec } returns AsrModelSpec.TINYASR_ES
        every { canary.isReady() } returns true
        every { canary.hasFilesOnDisk() } returns true
        every { tinyEs.isReady() } answers { tinyReady }
        every { tinyEs.hasLoadedOk() } returns true
        every { tinyEs.hasLoadFailed() } returns true
        coEvery { tinyEs.delete() } coAnswers { tinyReady = false }

        val holder = buildHolder(
            asrManager = { spec ->
                when (spec) {
                    AsrModelSpec.CANARY_ES -> canary
                    AsrModelSpec.TINYASR_ES -> tinyEs
                    else -> mockk(relaxed = true)
                }
            },
        )
        advanceUntilIdle()

        holder.migrateLegacyAsr()
        advanceUntilIdle()

        coVerify(exactly = 0) { canary.delete() }
        coVerify(exactly = 1) { tinyEs.delete() }
    }

    @Test
    fun `failed re-download of load-failed model does not restore it into asrReady`() = runTest {
        val tinyPl = mockk<GigaAmModelManager>(relaxed = true)
        every { tinyPl.spec } returns AsrModelSpec.TINYASR_PL
        every { tinyPl.isReady() } returns true
        every { tinyPl.hasLoadFailed() } returns true
        coEvery { tinyPl.download(any()) } returns Result.failure(java.io.IOException("offline"))

        val holder = buildHolder(
            asrManager = { spec -> if (spec == AsrModelSpec.TINYASR_PL) tinyPl else mockk(relaxed = true) },
        )
        advanceUntilIdle()
        assertFalse(AsrModelSpec.TINYASR_PL.id in holder.state.value.asrReady)

        holder.downloadAsr(AsrModelSpec.TINYASR_PL)
        advanceUntilIdle()

        assertFalse(AsrModelSpec.TINYASR_PL.id in holder.state.value.asrReady)
        assertTrue(AsrModelSpec.TINYASR_PL.id in holder.state.value.asrFailure)
    }
}
