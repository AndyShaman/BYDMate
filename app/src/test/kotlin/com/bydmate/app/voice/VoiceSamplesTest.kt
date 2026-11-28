package com.bydmate.app.voice

import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VoiceSamplesTest {

    // Missing offline voice sample leaves the Settings «Прослушать» button silent.
    @Test
    fun `every offline catalog voice has a non-empty sample asset`() {
        for (voice in TtsVoiceCatalog.ALL) {
            val path = VoiceSamples.assetPath(TtsRouter.OFFLINE, voice.id)
            assertNotNull("Missing assetPath for offline/${voice.id}", path)
            val file = File("src/main/assets", path!!)
            assertTrue("Sample missing or empty for offline/${voice.id}: ${file.path}", file.isFile && file.length() > 0)
        }
    }

    // Missing online voice sample leaves the Gemini or Seed «Прослушать» button silent.
    @Test
    fun `every Gemini and Seed catalog voice has a non-empty sample asset`() {
        for (source in listOf(OnlineVoiceCatalog.GEMINI, OnlineVoiceCatalog.SEED)) {
            for (voice in OnlineVoiceCatalog.voices(source)) {
                val path = VoiceSamples.assetPath(source, voice.id)
                assertNotNull("Missing assetPath for $source/${voice.id}", path)
                val file = File("src/main/assets", path!!)
                assertTrue("Sample missing or empty for $source/${voice.id}: ${file.path}", file.isFile && file.length() > 0)
            }
        }
    }

    // Wrong assetPath mapping would play the wrong file or try to load a non-existent MiniMax asset.
    @Test
    fun `assetPath maps known sources to ogg paths and returns null for minimax or unknown`() {
        assertNull(VoiceSamples.assetPath("minimax", "x"))
        assertNull(VoiceSamples.assetPath("garbage", "x"))
        assertEquals("voice_samples/offline/dmitri.ogg", VoiceSamples.assetPath("offline", "dmitri"))
        assertEquals(
            "voice_samples/seed/multi_male_pavel_v3_uranus_bigtts.ogg",
            VoiceSamples.assetPath("seed", "multi_male_pavel_v3_uranus_bigtts"),
        )
    }
}
