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
    fun `ES accepts TinyASR or legacy Canary recognition model`() {
        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.ES,
                openRouterKeySet = false,
                asrReady = setOf(AsrModelSpec.CANARY_ES.id),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = setOf("mark"),
            ),
        )
        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.ES,
                openRouterKeySet = false,
                asrReady = setOf(AsrModelSpec.TINYASR_ES.id),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = setOf("mark"),
            ),
        )
        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL),
            languageNeeds(
                language = VoiceLanguage.ES,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = setOf("mark"),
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
    fun `DE requires TinyASR model and accepts any configured LLM connection when using offline voice`() {
        val de = AsrModelSpec.TINYASR_DE.id
        // Google Direct or Custom LLM configured (openRouterKeySet = false) + offline voice + TinyASR ready -> ready!
        assertEquals(
            emptyList<LanguageNeed>(),
            languageNeeds(
                language = VoiceLanguage.DE,
                openRouterKeySet = false,
                asrReady = setOf(de),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = setOf("mark"),
                agentConnConfigured = true,
            ),
        )

        // Missing TinyASR model and missing any LLM connection -> RECOGNITION_MODEL + LLM_CONNECTION (not OPENROUTER_KEY)
        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL, LanguageNeed.LLM_CONNECTION),
            languageNeeds(
                language = VoiceLanguage.DE,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = false,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = setOf("mark"),
                agentConnConfigured = false,
            ),
        )

        // Gemini online voice without OpenRouter key asks for OPENROUTER_KEY once (even if no LLM key is set).
        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL, LanguageNeed.OPENROUTER_KEY),
            languageNeeds(
                language = VoiceLanguage.DE,
                openRouterKeySet = false,
                asrReady = setOf(AsrModelSpec.GIGAAM_V3_RU.id, AsrModelSpec.GIGAAM_V4_RU_EN.id),
                vadReady = false,
                ttsSource = OnlineVoiceCatalog.GEMINI,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
                agentConnConfigured = false,
            ),
        )
    }

    @Test
    fun `KK with offline source and missing key asks for TinyASR and LLM_CONNECTION without VOICE`() {
        assertEquals(
            listOf(LanguageNeed.RECOGNITION_MODEL, LanguageNeed.LLM_CONNECTION),
            languageNeeds(
                language = VoiceLanguage.KK,
                openRouterKeySet = false,
                asrReady = emptySet(),
                vadReady = true,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "mark",
                ttsReady = emptySet(),
                agentConnConfigured = false,
            ),
        )

        assertEquals(
            listOf(LanguageNeed.SPEECH_DETECTOR, LanguageNeed.LLM_CONNECTION),
            languageNeeds(
                language = VoiceLanguage.KK,
                openRouterKeySet = false,
                asrReady = setOf(AsrModelSpec.TINYASR_KK.id),
                vadReady = false,
                ttsSource = TtsRouter.OFFLINE,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
                agentConnConfigured = false,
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
                    asrReady = setOf(AsrModelSpec.TINYASR_DE.id),
                    vadReady = true,
                    ttsSource = source,
                    ttsVoice = "dmitri",
                    ttsReady = emptySet(),
                ),
            )
        }
    }

    @Test
    fun `RU and PL with gemini or seed source require OpenRouter key without duplicating LLM_CONNECTION`() {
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
                asrReady = setOf(AsrModelSpec.TINYASR_PL.id),
                vadReady = true,
                ttsSource = source,
                ttsVoice = "dmitri",
                ttsReady = emptySet(),
                agentConnConfigured = false,
            )
            assertEquals(listOf(LanguageNeed.OPENROUTER_KEY), plNeeds)
        }
    }

    @Test
    fun `KK and UZ with Custom LLM and ttsEnabled false do not ask for OpenRouter key`() {
        for (lang in listOf(VoiceLanguage.KK, VoiceLanguage.UZ)) {
            val specId = AsrModelSpec.forLanguage(lang).id
            assertEquals(
                emptyList<LanguageNeed>(),
                languageNeeds(
                    language = lang,
                    openRouterKeySet = false,
                    asrReady = setOf(specId),
                    vadReady = true,
                    ttsSource = OnlineVoiceCatalog.GEMINI,
                    ttsVoice = "dmitri",
                    ttsReady = emptySet(),
                    agentConnConfigured = true,
                    ttsEnabled = false,
                ),
            )
            assertEquals(
                listOf(LanguageNeed.LLM_CONNECTION),
                languageNeeds(
                    language = lang,
                    openRouterKeySet = false,
                    asrReady = setOf(specId),
                    vadReady = true,
                    ttsSource = OnlineVoiceCatalog.GEMINI,
                    ttsVoice = "dmitri",
                    ttsReady = emptySet(),
                    agentConnConfigured = false,
                    ttsEnabled = false,
                ),
            )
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
