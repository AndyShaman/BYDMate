package com.bydmate.app.ui.settings

import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageNeedsTest {

    @Suppress("LongMethod") // one table of ready-state combinations for Russian
    @Test
    fun `RU accepts v4 or legacy v3 recognition model and checks VAD when offline voice is ready`() {
        val v3 = AsrModelSpec.GIGAAM_V3_RU.id
        val v4 = AsrModelSpec.GIGAAM_V4_RU_EN.id
        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = setOf(v4),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
            ),
        )

        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = setOf(v3),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.SPEECH_DETECTOR),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = setOf(v3),
                vadReady = false,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.SPEECH_DETECTOR),
            languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = setOf(v4),
                vadReady = false,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = setOf("dmitri"),
            ),
        )
    }

    @Test
    fun `EN checks v4 recognition model and offline voice readiness in enum order`() {
        val v4 = AsrModelSpec.GIGAAM_V4_RU_EN.id
        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL, LanguageNeed.VOICE),
            languageNeeds(
                language = VoiceLanguage.EN,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = emptySet(),
            ),
        )

        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.EN,
                openRouterKeySet = false,
                asrReady = setOf(v4),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = setOf("mark"),
            ),
        )
    }

    @Test
    fun `DE requires VAD and OpenRouter key when missing and never requires RECOGNITION_MODEL`() {
        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.DE,
                openRouterKeySet = true,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = OnlineVoiceCatalog.GEMINI,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.SPEECH_DETECTOR, LanguageNeed.OPENROUTER_KEY),
            languageNeeds(
                language = VoiceLanguage.DE,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = false,
                ttsSource = OnlineVoiceCatalog.GEMINI,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.SPEECH_DETECTOR, LanguageNeed.OPENROUTER_KEY),
            languageNeeds(
                language = VoiceLanguage.DE,
                openRouterKeySet = false,
                asrReady = setOf(AsrModelSpec.GIGAAM_V3_RU.id, AsrModelSpec.GIGAAM_V4_RU_EN.id),
                vadReady = false,
                ttsSource = OnlineVoiceCatalog.GEMINI,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            ),
        )
    }

    @Test
    fun `KK with offline source and missing key never lists VOICE for non-Kazakh offline voice`() {
        assertEquals(
            listOf(LanguageNeed.OPENROUTER_KEY),
            languageNeeds(
                language = VoiceLanguage.KK,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = emptySet(),
            ),
        )

        assertEquals(
            listOf(LanguageNeed.SPEECH_DETECTOR, LanguageNeed.OPENROUTER_KEY),
            languageNeeds(
                language = VoiceLanguage.KK,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = false,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            ),
        )
    }

    @Test
    fun `gemini and seed ttsSources never yield VOICE`() {
        val sources = listOf(OnlineVoiceCatalog.GEMINI, OnlineVoiceCatalog.SEED)
        for (source in sources) {
            assertEquals(
                emptyList<LanguageNeed>(),
                languageNeeds(
                    language = VoiceLanguage.RU,
                    openRouterKeySet = true,
                    asrReady = setOf(AsrModelSpec.GIGAAM_V3_RU.id),
                    vadReady = true,
                    ttsSource = source,
                    ttsVoice = "dmitri",
                    ttsReady = emptySet(),
                ),
            )
            assertEquals(
                emptyList<LanguageNeed>(),
                languageNeeds(
                    language = VoiceLanguage.EN,
                    openRouterKeySet = true,
                    asrReady = setOf(AsrModelSpec.GIGAAM_V4_RU_EN.id),
                    vadReady = true,
                    ttsSource = source,
                    ttsVoice = "mark",
                    ttsReady = emptySet(),
                ),
            )
            assertEquals(
                emptyList<LanguageNeed>(),
                languageNeeds(
                    language = VoiceLanguage.DE,
                    openRouterKeySet = true,
                    asrReady = emptySet(),
                    vadReady = true,
                    ttsSource = source,
                    ttsVoice = "dmitri",
                    ttsReady = emptySet(),
                ),
            )
        }
    }

    @Test
    fun `RU with gemini or seed source requires OpenRouter key without duplicating it on online-only languages`() {
        val v3 = AsrModelSpec.GIGAAM_V3_RU.id
        for (source in listOf(OnlineVoiceCatalog.GEMINI, OnlineVoiceCatalog.SEED)) {
            val ruNeeds = languageNeeds(
                language = VoiceLanguage.RU,
                openRouterKeySet = false,
                asrReady = setOf(v3),
                vadReady = true,
                ttsSource = source,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            )
            assertTrue("expected OPENROUTER_KEY for RU with $source, got $ruNeeds", LanguageNeed.OPENROUTER_KEY in ruNeeds)

            val plNeeds = languageNeeds(
                language = VoiceLanguage.PL,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = source,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
            )
            assertEquals(1, plNeeds.count { it == LanguageNeed.OPENROUTER_KEY })
        }
    }

    @Test
    fun `offline source with voice not speaking the language requires VOICE`() {
        val v4 = AsrModelSpec.GIGAAM_V4_RU_EN.id
        val needs = languageNeeds(
            language = VoiceLanguage.EN,
            openRouterKeySet = false,
            asrReady = setOf(v4),
            vadReady = true,
            ttsSource = TtsRouter.OFFLINE,
            ttsVoice = "dmitri",
            ttsReady = setOf("dmitri"),
        )
        assertTrue("expected VOICE when offline EN uses Russian-only dmitri, got $needs", LanguageNeed.VOICE in needs)
    }
}
