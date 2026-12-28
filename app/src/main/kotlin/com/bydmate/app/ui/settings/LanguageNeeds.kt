@file:Suppress("MatchingDeclarationName") // the LanguageNeed enum plus the top-level languageNeeds helper

package com.bydmate.app.ui.settings

import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter

/** What is still missing on disk or in settings for the selected assistant language to work. */
enum class LanguageNeed {
    RECOGNITION_MODEL,
    SPEECH_DETECTOR,
    LLM_CONNECTION,
    OPENROUTER_KEY,
    VOICE,
}

/** Reports what needs to be downloaded or configured before [language] is ready to use. */
@Suppress("LongParameterList")
fun languageNeeds(
    language: VoiceLanguage,
    openRouterKeySet: Boolean,
    asrReady: Set<String>,
    vadReady: Boolean,
    ttsSource: String,
    ttsVoice: String,
    ttsReady: Set<String>,
    agentConnConfigured: Boolean = openRouterKeySet,
    ttsEnabled: Boolean = true,
): List<LanguageNeed> = buildList {
    val asrSpec = AsrModelSpec.runnableForLanguage(language) { it.id in asrReady }
    if (asrSpec.id !in asrReady) {
        add(LanguageNeed.RECOGNITION_MODEL)
    } else if (!vadReady) {
        // ASR model download bundles VAD, so ask for VAD alone only when the model is already on disk.
        add(LanguageNeed.SPEECH_DETECTOR)
    }
    val needsOpenRouterForTts = ttsEnabled &&
        (ttsSource == OnlineVoiceCatalog.GEMINI || ttsSource == OnlineVoiceCatalog.SEED)
    when {
        needsOpenRouterForTts && !openRouterKeySet -> add(LanguageNeed.OPENROUTER_KEY)
        !language.offline && !agentConnConfigured -> add(LanguageNeed.LLM_CONNECTION)
    }
    if (ttsEnabled && ttsSource == TtsRouter.OFFLINE && TtsVoiceCatalog.ALL.any { it.speaks(language) }) {
        val voice = TtsVoiceCatalog.byId(ttsVoice)
        if (!voice.speaks(language) || voice.id !in ttsReady) {
            add(LanguageNeed.VOICE)
        }
    }
}
