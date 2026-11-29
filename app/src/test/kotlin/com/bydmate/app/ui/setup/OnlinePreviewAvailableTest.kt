package com.bydmate.app.ui.setup

import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlinePreviewAvailableTest {

    @Test
    fun `Gemini and Seed previews are always available for Russian regardless of keys`() {
        for (source in listOf(OnlineVoiceCatalog.GEMINI, OnlineVoiceCatalog.SEED)) {
            assertTrue(onlinePreviewAvailable(source, VoiceLanguage.RU, openRouterKeySet = false, minimaxKeySet = false))
            assertTrue(onlinePreviewAvailable(source, VoiceLanguage.RU, openRouterKeySet = true, minimaxKeySet = false))
            assertTrue(onlinePreviewAvailable(source, VoiceLanguage.RU, openRouterKeySet = false, minimaxKeySet = true))
        }
    }

    @Test
    fun `Gemini and Seed previews for non-Russian require OpenRouter key`() {
        for (source in listOf(OnlineVoiceCatalog.GEMINI, OnlineVoiceCatalog.SEED)) {
            for (lang in listOf(VoiceLanguage.EN, VoiceLanguage.DE, VoiceLanguage.KK)) {
                assertFalse(
                    "$source/${lang.code} without OpenRouter key",
                    onlinePreviewAvailable(source, lang, openRouterKeySet = false, minimaxKeySet = true),
                )
                assertTrue(
                    "$source/${lang.code} with OpenRouter key",
                    onlinePreviewAvailable(source, lang, openRouterKeySet = true, minimaxKeySet = false),
                )
            }
        }
    }

    @Test
    fun `MiniMax preview requires MiniMax key`() {
        assertFalse(onlinePreviewAvailable("minimax", VoiceLanguage.RU, openRouterKeySet = true, minimaxKeySet = false))
        assertTrue(onlinePreviewAvailable("minimax", VoiceLanguage.RU, openRouterKeySet = false, minimaxKeySet = true))
        assertTrue(onlinePreviewAvailable("minimax", VoiceLanguage.EN, openRouterKeySet = false, minimaxKeySet = true))
    }

    @Test
    fun `unknown source never allows preview`() {
        for (source in listOf("", "unknown", "offline")) {
            assertFalse(onlinePreviewAvailable(source, VoiceLanguage.RU, openRouterKeySet = true, minimaxKeySet = true))
            assertFalse(onlinePreviewAvailable(source, VoiceLanguage.EN, openRouterKeySet = true, minimaxKeySet = true))
        }
    }
}
