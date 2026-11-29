package com.bydmate.app.voice.online

import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage

private const val MINIMAX_SOURCE = "minimax"

/**
 * Resolves the runtime TTS source for [stored], [gender] and [language], falling back to
 * [OnlineVoiceCatalog.GEMINI] when the stored source cannot speak [language] (e.g. after a
 * backup restore or mid-change). Pure; never writes preferences.
 */
fun effectiveTtsSource(
    stored: String,
    gender: TtsGender,
    language: VoiceLanguage,
): String = when (stored) {
    OnlineVoiceCatalog.SEED ->
        if (OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, gender, language).isEmpty()) {
            OnlineVoiceCatalog.GEMINI
        } else {
            stored
        }
    MINIMAX_SOURCE ->
        if (language == VoiceLanguage.RU) stored else OnlineVoiceCatalog.GEMINI
    TtsRouter.OFFLINE ->
        if (TtsVoiceCatalog.ALL.any { it.speaks(language) }) stored else OnlineVoiceCatalog.GEMINI
    else -> stored
}
