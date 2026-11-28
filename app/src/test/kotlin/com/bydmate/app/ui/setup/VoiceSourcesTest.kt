package com.bydmate.app.ui.setup

import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceSourcesTest {

    @Test
    fun `RU offers offline gemini seed minimax in VoiceChooser tile order`() {
        val expected = listOf(
            TtsRouter.OFFLINE,
            OnlineVoiceCatalog.GEMINI,
            OnlineVoiceCatalog.SEED,
            "minimax",
        )
        assertEquals(expected, ttsSourcesFor(VoiceLanguage.RU, TtsGender.MALE))
        assertEquals(expected, ttsSourcesFor(VoiceLanguage.RU, TtsGender.FEMALE))
    }

    @Test
    fun `EN and DE omit minimax while KK and UZ offer only gemini`() {
        val offlineAndOnlineNoMinimax = listOf(
            TtsRouter.OFFLINE,
            OnlineVoiceCatalog.GEMINI,
            OnlineVoiceCatalog.SEED,
        )
        assertEquals(offlineAndOnlineNoMinimax, ttsSourcesFor(VoiceLanguage.EN, TtsGender.MALE))
        assertEquals(offlineAndOnlineNoMinimax, ttsSourcesFor(VoiceLanguage.EN, TtsGender.FEMALE))
        assertEquals(offlineAndOnlineNoMinimax, ttsSourcesFor(VoiceLanguage.DE, TtsGender.MALE))
        assertEquals(offlineAndOnlineNoMinimax, ttsSourcesFor(VoiceLanguage.DE, TtsGender.FEMALE))

        val geminiOnly = listOf(OnlineVoiceCatalog.GEMINI)
        assertEquals(geminiOnly, ttsSourcesFor(VoiceLanguage.KK, TtsGender.MALE))
        assertEquals(geminiOnly, ttsSourcesFor(VoiceLanguage.KK, TtsGender.FEMALE))
        assertEquals(geminiOnly, ttsSourcesFor(VoiceLanguage.UZ, TtsGender.MALE))
        assertEquals(geminiOnly, ttsSourcesFor(VoiceLanguage.UZ, TtsGender.FEMALE))
    }
}
