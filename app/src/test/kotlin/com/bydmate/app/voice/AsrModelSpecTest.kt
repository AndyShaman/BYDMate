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
        assertEquals(AsrEngineKind.GIGAAM_CTC, v3.engine)
        assertFalse(v3.isCanary)
        assertFalse(v3.isTinyAsr)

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
        assertEquals(AsrEngineKind.GIGAAM_CTC, v4.engine)
        assertFalse(v4.isCanary)
        assertFalse(v4.isTinyAsr)
    }

    @Test
    fun `CANARY_ES stays in ALL as legacy spec with pinned sha256`() {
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
        assertEquals(AsrEngineKind.CANARY, canary.engine)
        assertTrue(canary.isCanary)
        assertFalse(canary.isTinyAsr)
        assertTrue(canary in AsrModelSpec.ALL)
    }

    @Test
    fun `all 9 TinyASR specs and TinyASR VAD have pinned commit URLs, exact sha256, and language tags`() {
        val expected = listOf(
            listOf(AsrModelSpec.TINYASR_ES, "en-es-it-pt.tzf.gz", "es", "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20"),
            listOf(AsrModelSpec.TINYASR_PL, "pl-cs-sk.tzf.gz", "pl", "571550b959e5214de3d8426db75cf108eda63bb532795200c32f0838fbb91849"),
            listOf(AsrModelSpec.TINYASR_RO, "ro-sq.tzf.gz", "ro", "3ded1e7a2330cf38ebabbf1521d90f91ab6f3c32fbf01be009910fc190546d91"),
            listOf(AsrModelSpec.TINYASR_UK, "en-ru-uk.tzf.gz", "uk", "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53"),
            listOf(AsrModelSpec.TINYASR_KK, "kk-ky.tzf.gz", "kk", "8cebf29c2f128fbbeed46a93681f47303dc80d0418a723671ba56fe2c2da1f06"),
            listOf(AsrModelSpec.TINYASR_UZ, "uz.tzf.gz", "uz-Latn", "525696fb30a35ca5adb5615faec55553f451b9c2aa5401b33fa15bec2ae833b6"),
            listOf(AsrModelSpec.TINYASR_AR, "ar.tzf.gz", "ar", "5fe1ead077de58c3ad899b9ca8f25bf64797872ca8f8a380d41a8ed927e8cbb4"),
            listOf(AsrModelSpec.TINYASR_DE, "fr-de.tzf.gz", "de", "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226"),
            listOf(AsrModelSpec.TINYASR_TR, "tr-az.tzf.gz", "tr", "84120b4649fa4d0d44888ef149d03cac9e4cdfd895d3dd17739f07cc63c85f67"),
        )
        val pinnedPrefix =
            "https://raw.githubusercontent.com/dkaraush/tinyasr/39021c5372df3d311c9968583c60331e03ab097b/models/"
        assertEquals(pinnedPrefix + "silero_vad.onnx.gz", AsrModelSpec.TINYASR_VAD_URL)
        assertEquals(
            "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13",
            AsrModelSpec.TINYASR_VAD_ARCHIVE_SHA256,
        )
        for (row in expected) {
            val spec = row[0] as AsrModelSpec
            val filename = row[1] as String
            val lang = row[2] as String
            val sha256 = row[3] as String
            assertEquals(AsrEngineKind.TINYASR, spec.engine)
            assertTrue(spec.id, spec.isTinyAsr)
            assertFalse(spec.id, spec.isCanary)
            assertEquals(spec.id, pinnedPrefix + filename, spec.url)
            assertEquals(spec.id, lang, spec.tinyAsrLang)
            assertEquals(spec.id, sha256, spec.archiveSha256)
            assertTrue(spec.id, spec.sizeMb in 29..37)
            assertTrue(spec.id, spec in AsrModelSpec.ALL)
            assertEquals(spec, AsrModelSpec.byId(spec.id))
        }
        assertEquals(AsrModelSpec.ALL.size, AsrModelSpec.ALL.map { it.id }.toSet().size)
    }

    @Test
    fun `forLanguage maps RU and EN to GigaAM v4 and all 9 other languages to TinyASR`() {
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.forLanguage(VoiceLanguage.RU))
        assertEquals(AsrModelSpec.GIGAAM_V4_RU_EN, AsrModelSpec.forLanguage(VoiceLanguage.EN))
        assertEquals(AsrModelSpec.TINYASR_ES, AsrModelSpec.forLanguage(VoiceLanguage.ES))
        assertEquals(AsrModelSpec.TINYASR_PL, AsrModelSpec.forLanguage(VoiceLanguage.PL))
        assertEquals(AsrModelSpec.TINYASR_RO, AsrModelSpec.forLanguage(VoiceLanguage.RO))
        assertEquals(AsrModelSpec.TINYASR_UK, AsrModelSpec.forLanguage(VoiceLanguage.UK))
        assertEquals(AsrModelSpec.TINYASR_KK, AsrModelSpec.forLanguage(VoiceLanguage.KK))
        assertEquals(AsrModelSpec.TINYASR_UZ, AsrModelSpec.forLanguage(VoiceLanguage.UZ))
        assertEquals(AsrModelSpec.TINYASR_AR, AsrModelSpec.forLanguage(VoiceLanguage.AR))
        assertEquals(AsrModelSpec.TINYASR_DE, AsrModelSpec.forLanguage(VoiceLanguage.DE))
        assertEquals(AsrModelSpec.TINYASR_TR, AsrModelSpec.forLanguage(VoiceLanguage.TR))
    }

    @Test
    fun `runnableForLanguage keeps legacy v3 for RU and legacy Canary for ES until new target is ready`() {
        assertEquals(
            AsrModelSpec.GIGAAM_V3_RU,
            AsrModelSpec.runnableForLanguage(VoiceLanguage.RU) { it == AsrModelSpec.GIGAAM_V3_RU },
        )
        assertEquals(
            AsrModelSpec.GIGAAM_V4_RU_EN,
            AsrModelSpec.runnableForLanguage(VoiceLanguage.RU) {
                it == AsrModelSpec.GIGAAM_V3_RU || it == AsrModelSpec.GIGAAM_V4_RU_EN
            },
        )
        assertEquals(
            AsrModelSpec.CANARY_ES,
            AsrModelSpec.runnableForLanguage(VoiceLanguage.ES) { it == AsrModelSpec.CANARY_ES },
        )
        assertEquals(
            AsrModelSpec.TINYASR_ES,
            AsrModelSpec.runnableForLanguage(VoiceLanguage.ES) {
                it == AsrModelSpec.CANARY_ES || it == AsrModelSpec.TINYASR_ES
            },
        )
        assertEquals(
            AsrModelSpec.TINYASR_ES,
            AsrModelSpec.runnableForLanguage(VoiceLanguage.ES) { false },
        )
        assertEquals(
            AsrModelSpec.TINYASR_PL,
            AsrModelSpec.runnableForLanguage(VoiceLanguage.PL) { false },
        )
    }
}
