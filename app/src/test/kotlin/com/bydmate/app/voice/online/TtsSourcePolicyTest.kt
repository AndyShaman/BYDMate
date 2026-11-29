package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Test

class TtsSourcePolicyTest {

    @Test
    fun `seed falls back to gemini when no seed voice of that gender speaks the language`() {
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource(OnlineVoiceCatalog.SEED, TtsGender.MALE, VoiceLanguage.KK))
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource(OnlineVoiceCatalog.SEED, TtsGender.FEMALE, VoiceLanguage.UZ))
        assertEquals(OnlineVoiceCatalog.SEED, effectiveTtsSource(OnlineVoiceCatalog.SEED, TtsGender.MALE, VoiceLanguage.RU))
        assertEquals(OnlineVoiceCatalog.SEED, effectiveTtsSource(OnlineVoiceCatalog.SEED, TtsGender.FEMALE, VoiceLanguage.DE))
        assertEquals(OnlineVoiceCatalog.SEED, effectiveTtsSource(OnlineVoiceCatalog.SEED, TtsGender.MALE, VoiceLanguage.EN))
    }

    @Test
    fun `minimax falls back to gemini for non-Russian languages and stays minimax for Russian`() {
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource("minimax", TtsGender.MALE, VoiceLanguage.EN))
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource("minimax", TtsGender.FEMALE, VoiceLanguage.EN))
        assertEquals("minimax", effectiveTtsSource("minimax", TtsGender.MALE, VoiceLanguage.RU))
        assertEquals("minimax", effectiveTtsSource("minimax", TtsGender.FEMALE, VoiceLanguage.RU))
    }

    @Test
    fun `offline falls back to gemini only when no offline voice speaks the language`() {
        assertEquals(OnlineVoiceCatalog.GEMINI, effectiveTtsSource(TtsRouter.OFFLINE, TtsGender.MALE, VoiceLanguage.KK))
        assertEquals(TtsRouter.OFFLINE, effectiveTtsSource(TtsRouter.OFFLINE, TtsGender.MALE, VoiceLanguage.EN))
        assertEquals(TtsRouter.OFFLINE, effectiveTtsSource(TtsRouter.OFFLINE, TtsGender.MALE, VoiceLanguage.RU))
        assertEquals(TtsRouter.OFFLINE, effectiveTtsSource(TtsRouter.OFFLINE, TtsGender.FEMALE, VoiceLanguage.RU))
    }

    @Test
    fun `gemini stays gemini for every language`() {
        VoiceLanguage.entries.forEach { lang ->
            assertEquals(
                OnlineVoiceCatalog.GEMINI,
                effectiveTtsSource(OnlineVoiceCatalog.GEMINI, TtsGender.MALE, lang),
            )
            assertEquals(
                OnlineVoiceCatalog.GEMINI,
                effectiveTtsSource(OnlineVoiceCatalog.GEMINI, TtsGender.FEMALE, lang),
            )
        }
    }
}
