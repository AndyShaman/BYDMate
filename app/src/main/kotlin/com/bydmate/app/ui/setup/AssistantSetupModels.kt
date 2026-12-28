package com.bydmate.app.ui.setup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.ui.settings.SettingsUiState
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Narrow settings contract used by [AssistantSetupViewModel] so it stays decoupled from [SettingsViewModel]. */
interface AssistantSettingsPort {
    val settings: StateFlow<SettingsUiState>
    fun setAgentEnabled(enabled: Boolean)
    fun setVoiceEnabled(enabled: Boolean)
    fun setTtsEnabled(enabled: Boolean)
    fun selectPrimaryConn(id: String)
    fun setVoiceLanguage(code: String)
    fun reloadConnections()
}

/** Checks whether the app currently holds the microphone permission required for voice commands. */
fun interface MicPermission {
    fun granted(): Boolean
}

@Singleton
class AndroidMicPermission @Inject constructor(
    @ApplicationContext private val context: Context,
) : MicPermission {
    override fun granted(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
}

/** Operating mode picked on the mode wizard step. */
enum class SetupMode { OFFLINE, SMART }

/** Ordered steps of the full-screen assistant setup wizard. */
enum class SetupStep { LANGUAGE, MODE, CONNECTION, KEY, VOICE, RECOGNITION, BUTTON, TEST }

data class SetupUiState(
    val language: String = VoiceLanguage.RU.code,
    val mode: SetupMode = SetupMode.SMART,
    val connection: String = LlmConnectionResolver.ID_OPENROUTER,
    val steps: List<SetupStep> = stepsFor(SetupMode.SMART),
    val step: SetupStep = SetupStep.LANGUAGE,
    val canAdvance: Boolean = true,
    val finished: Boolean = false,
    val micNeeded: Boolean = false,
    val testHeard: String? = null,
    val testAnswer: String? = null,
    val testOk: Boolean? = null,
    val testReason: String? = null,
) {
    val isOnlineOnlyLanguage: Boolean get() = !VoiceLanguage.fromCode(language).offline
}

internal fun stepsFor(mode: SetupMode): List<SetupStep> = when (mode) {
    SetupMode.SMART -> listOf(
        SetupStep.LANGUAGE,
        SetupStep.MODE,
        SetupStep.CONNECTION,
        SetupStep.KEY,
        SetupStep.VOICE,
        SetupStep.RECOGNITION,
        SetupStep.BUTTON,
        SetupStep.TEST,
    )
    SetupMode.OFFLINE -> listOf(
        SetupStep.LANGUAGE,
        SetupStep.MODE,
        SetupStep.VOICE,
        SetupStep.RECOGNITION,
        SetupStep.BUTTON,
        SetupStep.TEST,
    )
}

internal fun isConnectionFilled(connection: String, settings: SettingsUiState?): Boolean {
    if (settings == null) return false
    return when (connection) {
        LlmConnectionResolver.ID_GOOGLE -> settings.googleApiKey.isNotBlank()
        LlmConnectionResolver.ID_CUSTOM ->
            settings.customBaseUrl.isNotBlank() &&
                settings.customApiKey.isNotBlank() &&
                settings.customModel.isNotBlank()
        else -> settings.openRouterApiKey.isNotBlank() && settings.openRouterModel.isNotBlank()
    }
}

internal fun requiresOpenRouterForTts(ttsSource: String?): Boolean =
    ttsSource == OnlineVoiceCatalog.GEMINI || ttsSource == OnlineVoiceCatalog.SEED

internal fun canAdvanceFor(
    step: SetupStep,
    mode: SetupMode,
    connection: String,
    settings: SettingsUiState?,
    language: String = settings?.voiceLanguage ?: VoiceLanguage.RU.code,
): Boolean = when (step) {
    SetupStep.KEY -> isConnectionFilled(connection, settings)
    SetupStep.VOICE -> when {
        mode == SetupMode.OFFLINE -> settings?.ttsSource == TtsRouter.OFFLINE
        settings != null && requiresOpenRouterForTts(settings.ttsSource) && settings.openRouterApiKey.isBlank() -> {
            // Allow advancing without OpenRouter only for languages that have no local voices
            // (KK, UZ), where next() disables TTS instead of enabling an unusable online voice.
            val lang = VoiceLanguage.fromCode(language)
            TtsVoiceCatalog.ALL.none { it.speaks(lang) }
        }
        else -> true
    }
    else -> true
}

internal fun initialSetupState(
    cur: SetupUiState,
    settings: SettingsUiState,
    validConnections: Set<String>,
): SetupUiState {
    val lang = VoiceLanguage.fromCode(settings.voiceLanguage)
    val mode = when {
        !lang.offline -> SetupMode.SMART
        settings.agentEnabled -> SetupMode.SMART
        settings.voiceEnabled -> SetupMode.OFFLINE
        else -> SetupMode.SMART
    }
    val connection = settings.primaryConn.takeIf { it in validConnections }
        ?: LlmConnectionResolver.ID_OPENROUTER
    return cur.copy(
        language = lang.code,
        mode = mode,
        connection = connection,
        steps = stepsFor(mode),
        canAdvance = canAdvanceFor(cur.step, mode, connection, settings, lang.code),
    )
}
