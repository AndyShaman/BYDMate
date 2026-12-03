package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrModelSpecTest {

    @Test
    fun `GIGAAM_V3_RU and GIGAAM_V4_RU_EN match expected metadata and thresholds`() {
        val v3 = AsrModelSpec.GIGAAM_V3_RU
        assertEquals("gigaam-v3-ru", v3.id)
        assertEquals("gigaam-v3-ru", v3.dirName)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-ctc-giga-am-v3-russian-2025-12-16.tar.bz2",
            v3.url,
        )
        assertEquals(226L * 1024 * 1024, v3.archiveBytes)
        assertNull(v3.archiveSha256)
        assertEquals(226, v3.sizeMb)
        assertEquals(226L * 1024 * 1024 * 22 / 10, v3.requiredFreeBytes)
        assertFalse(v3.isCanary)

        val v4 = AsrModelSpec.GIGAAM_V4_RU_EN
        assertEquals("gigaam-v4-ru-en", v4.id)
        assertEquals("gigaam-v4-ru-en", v4.dirName)
        assertEquals(
            "https://github.com/AndyShaman/BYDMate/releases/download/asr-gigaam-v4/" +
                "sherpa-onnx-nemo-ctc-gigaam-v4-ru-en-int8.tar.bz2",
            v4.url,
        )
        assertEquals(160_261_337L, v4.archiveBytes)
        assertEquals("6191bd6a3f666b4cdeb449d7629b08875de0aaf40afd512426fc27a31b3d064e", v4.archiveSha256)
        assertEquals(153, v4.sizeMb)
        assertEquals(450L * 1024 * 1024, v4.requiredFreeBytes)
        assertFalse(v4.isCanary)
    }

    @Test
    fun `CANARY_ES matches expected metadata, pinned sha256, and ALL list`() {
        val canary = AsrModelSpec.CANARY_ES
        assertEquals("canary-es", canary.id)
        assertEquals("canary-es", canary.dirName)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8.tar.bz2",
            canary.url,
        )
        assertEquals(153_692_328L, canary.archiveBytes)
        assertEquals("7a38ed8b13f014ad632b09ff8d22e0c6f1359dd046af9235d281dfae841b9ab9", canary.archiveSha256)
        assertEquals(147, canary.sizeMb)
        assertEquals(380L * 1024 * 1024, canary.requiredFreeBytes)
        assertTrue(canary.isCanary)
        assertEquals(
            listOf(AsrModelSpec.GIGAAM_V3_RU, AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.CANARY_ES),
            AsrModelSpec.ALL,
        )
    }

    @Test
    fun `forLanguage maps RU and EN to v4, ES to CANARY_ES, and online languages to null`() {
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.forLanguage(VoiceLanguage.RU))
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.forLanguage(VoiceLanguage.EN))
        assertEquals(AsrModelSpec.CANARY_ES, AsrModelSpec.forLanguage(VoiceLanguage.ES))
        listOf(
            VoiceLanguage.PL,
            VoiceLanguage.RO,
            VoiceLanguage.UK,
            VoiceLanguage.KK,
            VoiceLanguage.UZ,
            VoiceLanguage.AR,
            VoiceLanguage.DE,
            VoiceLanguage.TR,
        ).forEach { lang ->
            assertNull(lang.name, AsrModelSpec.forLanguage(lang))
        }
    }
}
