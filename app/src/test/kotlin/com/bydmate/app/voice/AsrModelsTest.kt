package com.bydmate.app.voice

import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class AsrModelsTest {

    private fun modelsWith(
        readySpecs: Set<AsrModelSpec>,
        failedSpecs: Set<AsrModelSpec> = emptySet(),
    ): AsrModels = AsrModels { spec ->
        mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.isReady() } returns (spec in readySpecs)
            every { it.hasLoadFailed() } returns (spec in failedSpecs)
        }
    }

    @Test
    fun `runnableSpec for RU prefers v4 when ready regardless of v3 readiness`() {
        assertEquals(
            AsrModelSpec.GIGAAM_V4_RU_EN,
            modelsWith(setOf(AsrModelSpec.GIGAAM_V4_RU_EN)).runnableSpec(VoiceLanguage.RU),
        )
        assertEquals(
            AsrModelSpec.GIGAAM_V4_RU_EN,
            modelsWith(setOf(AsrModelSpec.GIGAAM_V3_RU, AsrModelSpec.GIGAAM_V4_RU_EN)).runnableSpec(VoiceLanguage.RU),
        )
    }

    @Test
    fun `runnableSpec for RU keeps running v3 while v4 is not ready yet`() {
        assertEquals(
            AsrModelSpec.GIGAAM_V3_RU,
            modelsWith(setOf(AsrModelSpec.GIGAAM_V3_RU)).runnableSpec(VoiceLanguage.RU),
        )
    }

    @Test
    fun `runnableSpec for RU returns v4 when neither v4 nor v3 is ready`() {
        assertEquals(
            AsrModelSpec.GIGAAM_V4_RU_EN,
            modelsWith(emptySet()).runnableSpec(VoiceLanguage.RU),
        )
    }

    @Test
    fun `runnableSpec for EN always returns v4 and never falls back to v3`() {
        assertEquals(
            AsrModelSpec.GIGAAM_V4_RU_EN,
            modelsWith(setOf(AsrModelSpec.GIGAAM_V3_RU)).runnableSpec(VoiceLanguage.EN),
        )
        assertEquals(
            AsrModelSpec.GIGAAM_V4_RU_EN,
            modelsWith(setOf(AsrModelSpec.GIGAAM_V4_RU_EN)).runnableSpec(VoiceLanguage.EN),
        )
        assertEquals(
            AsrModelSpec.GIGAAM_V4_RU_EN,
            modelsWith(emptySet()).runnableSpec(VoiceLanguage.EN),
        )
    }

    @Test
    fun `runnableSpec for ES keeps Canary while TinyASR is not ready and switches once TinyASR is ready`() {
        assertEquals(
            AsrModelSpec.CANARY_ES,
            modelsWith(setOf(AsrModelSpec.CANARY_ES)).runnableSpec(VoiceLanguage.ES),
        )
        assertEquals(
            AsrModelSpec.TINYASR_ES,
            modelsWith(setOf(AsrModelSpec.CANARY_ES, AsrModelSpec.TINYASR_ES)).runnableSpec(VoiceLanguage.ES),
        )
        assertEquals(
            AsrModelSpec.TINYASR_ES,
            modelsWith(emptySet()).runnableSpec(VoiceLanguage.ES),
        )
    }

    @Test
    fun `runnableSpec falls back to Canary ES or GigaAM v3 RU when migrated replacement failed to load`() {
        assertEquals(
            AsrModelSpec.CANARY_ES,
            modelsWith(
                readySpecs = setOf(AsrModelSpec.CANARY_ES, AsrModelSpec.TINYASR_ES),
                failedSpecs = setOf(AsrModelSpec.TINYASR_ES),
            ).runnableSpec(VoiceLanguage.ES),
        )
        assertEquals(
            AsrModelSpec.GIGAAM_V3_RU,
            modelsWith(
                readySpecs = setOf(AsrModelSpec.GIGAAM_V3_RU, AsrModelSpec.GIGAAM_V4_RU_EN),
                failedSpecs = setOf(AsrModelSpec.GIGAAM_V4_RU_EN),
            ).runnableSpec(VoiceLanguage.RU),
        )
    }

    @Test
    fun `runnableSpec returns dedicated TinyASR spec for each non-RU-EN language`() {
        val models = modelsWith(emptySet())
        assertEquals(AsrModelSpec.TINYASR_PL, models.runnableSpec(VoiceLanguage.PL))
        assertEquals(AsrModelSpec.TINYASR_DE, models.runnableSpec(VoiceLanguage.DE))
        assertEquals(AsrModelSpec.TINYASR_UZ, models.runnableSpec(VoiceLanguage.UZ))
        assertEquals(AsrModelSpec.TINYASR_AR, models.runnableSpec(VoiceLanguage.AR))
    }
}
