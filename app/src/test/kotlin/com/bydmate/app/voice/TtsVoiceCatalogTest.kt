package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsVoiceCatalogTest {

    @Test fun `piper voices use the k2-fsa release url pattern`() {
        listOf("ruslan", "irina").forEach { id ->
            val v = TtsVoiceCatalog.byId(id)
            assertEquals(TtsVoiceEngine.PIPER, v.engine)
            assertEquals(
                "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-ru_RU-$id-medium-int8.tar.bz2",
                v.url)
        }
    }

    // The Piper 1.5 Dmitri, repacked for sherpa-onnx 1.13.3 (multi-char vowel-cluster tokens
    // dropped), lives in our own release. Same modelDirId, so the update replaces the old
    // voice in place instead of leaving it behind.
    @Test fun `dmitri comes from our tts-voices-v2 release as archive revision 2`() {
        val v = TtsVoiceCatalog.byId("dmitri")
        assertEquals(TtsVoiceEngine.PIPER, v.engine)
        assertEquals("dmitri", v.modelDirId)
        assertEquals(
            "https://github.com/AndyShaman/BYDMate/releases/download/tts-voices-v2/vits-piper-ru_RU-dmitri-medium-int8.tar.bz2",
            v.url)
        assertEquals(2, v.archiveRevision)
    }

    // A revision above 1 makes every install with that voice downloaded fetch it again:
    // only voices whose archive really changed may carry one (Supertonic is 145 MB).
    @Test fun `every voice except dmitri stays on archive revision 1`() {
        TtsVoiceCatalog.ALL.filter { it.id != "dmitri" }.forEach { v ->
            assertEquals(v.id, 1, v.archiveRevision)
        }
    }

    @Test fun `supertonic voices share one archive and differ by speaker`() {
        val mark = TtsVoiceCatalog.byId("mark")
        val sofia = TtsVoiceCatalog.byId("sofia")
        assertEquals(TtsVoiceEngine.SUPERTONIC, mark.engine)
        assertEquals(mark.url, sofia.url)
        assertEquals(mark.modelDirId, sofia.modelDirId)
        assertEquals(7, mark.speakerId)
        assertEquals(3, sofia.speakerId)
        assertEquals(TtsGender.MALE, mark.gender)
        assertEquals(TtsGender.FEMALE, sofia.gender)
    }

    @Test fun `unknown and retired ids fall back to dmitri`() {
        assertEquals("dmitri", TtsVoiceCatalog.byId("artem").id)
        assertEquals("dmitri", TtsVoiceCatalog.byId("garbage").id)
    }

    @Test fun `counterpart swaps gender within engine and falls back across engines`() {
        assertEquals("irina", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("dmitri")).id)
        assertEquals("sofia", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("mark")).id)
        // alena is the only VITS_MULTI voice left: counterpart falls back to the default male
        assertEquals("dmitri", TtsVoiceCatalog.counterpart(TtsVoiceCatalog.byId("alena")).id)
    }
}
