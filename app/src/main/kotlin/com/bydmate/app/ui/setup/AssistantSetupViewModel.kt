package com.bydmate.app.ui.setup

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.ui.settings.SettingsUiState
import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.VoiceJournal
import com.bydmate.app.voice.VoiceJournalEntry
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceModelDownloads
import com.bydmate.app.voice.online.TtsRouter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * State machine for the full-screen assistant setup wizard.
 * Reads and applies settings exclusively through the attached [AssistantSettingsPort].
 */
@HiltViewModel
class AssistantSetupViewModel internal constructor(
    private val downloads: VoiceModelDownloads,
    private val journal: VoiceJournal,
    private val mic: MicPermission,
    private val nowMs: () -> Long,
) : ViewModel() {

    @Inject
    constructor(
        downloads: VoiceModelDownloads,
        journal: VoiceJournal,
        mic: MicPermission,
    ) : this(downloads, journal, mic, System::currentTimeMillis)

    private val _state = MutableStateFlow(SetupUiState())
    val state: StateFlow<SetupUiState> = _state.asStateFlow()

    private var port: AssistantSettingsPort? = null
    private var portJob: Job? = null
    private var initialized = false
    private var testOpenedAtMs: Long? = null

    init {
        viewModelScope.launch {
            journal.entries.collect { entries ->
                val openedAt = testOpenedAtMs ?: return@collect
                if (_state.value.step != SetupStep.TEST) return@collect
                val latest = entries.firstOrNull { it.timestampMs >= openedAt }
                _state.update {
                    if (latest == null) {
                        it.copy(testHeard = null, testAnswer = null, testOk = null, testReason = null)
                    } else {
                        it.copy(
                            testHeard = latest.transcript,
                            testAnswer = latest.answer,
                            testOk = latest.outcome == VoiceJournalEntry.Outcome.OK,
                            testReason = latest.reason,
                        )
                    }
                }
            }
        }
    }

    /** Connects the wizard to the active settings port; initializes mode/connection once from the first loaded state. */
    fun attach(port: AssistantSettingsPort) {
        this.port = port
        portJob?.cancel()
        portJob = viewModelScope.launch {
            port.settings.collect { settings ->
                if (!initialized && settings.loaded) {
                    initialized = true
                    val next = initialSetupState(_state.value, settings, VALID_CONNECTIONS)
                    Log.i(TAG, "initialized from settings lang=${next.language} mode=${next.mode} connection=${next.connection}")
                    _state.value = next
                } else {
                    _state.update { cur ->
                        cur.copy(canAdvance = canAdvanceFor(cur.step, cur.mode, cur.connection, settings))
                    }
                }
            }
        }
    }

    fun chooseLanguage(code: String) {
        if (_state.value.step != SetupStep.LANGUAGE) return
        val lang = VoiceLanguage.entries.firstOrNull { it.code == code } ?: return
        Log.i(TAG, "chooseLanguage lang=${lang.code}")
        port?.setVoiceLanguage(lang.code)
        _state.update { cur ->
            if (!lang.offline) {
                cur.copy(
                    language = lang.code,
                    mode = SetupMode.SMART,
                    connection = LlmConnectionResolver.ID_OPENROUTER,
                    steps = stepsFor(SetupMode.SMART),
                )
            } else {
                cur.copy(language = lang.code)
            }
        }
    }

    fun chooseMode(mode: SetupMode) {
        val cur = _state.value
        if (cur.step != SetupStep.MODE) return
        if (mode == SetupMode.OFFLINE && cur.isOnlineOnlyLanguage) return
        Log.i(TAG, "chooseMode mode=$mode")
        _state.update { it.copy(mode = mode, steps = stepsFor(mode)) }
    }

    fun chooseConnection(connection: String) {
        val cur = _state.value
        if (cur.step != SetupStep.CONNECTION) return
        if (connection !in VALID_CONNECTIONS) return
        if (connection != LlmConnectionResolver.ID_OPENROUTER && cur.isOnlineOnlyLanguage) return
        Log.i(TAG, "chooseConnection connection=$connection")
        _state.update { it.copy(connection = connection) }
    }

    fun next() {
        val cur = _state.value
        if (!cur.canAdvance) return
        val idx = cur.steps.indexOf(cur.step)
        if (idx < 0 || idx + 1 >= cur.steps.size) return

        when (cur.step) {
            SetupStep.KEY -> {
                Log.i(TAG, "write selectPrimaryConn connection=${cur.connection}")
                port?.selectPrimaryConn(cur.connection)
            }
            SetupStep.VOICE -> {
                Log.i(TAG, "write setTtsEnabled=true")
                port?.setTtsEnabled(true)
                val s = port?.settings?.value
                if (s != null && s.ttsSource == TtsRouter.OFFLINE && s.ttsVoice !in downloads.state.value.ttsReady) {
                    Log.i(TAG, "start offline tts download voice=${s.ttsVoice}")
                    downloads.downloadTts(s.ttsVoice)
                }
            }
            else -> Unit
        }
        enterStep(cur.steps[idx + 1], cur)
    }

    fun skipKey() {
        val cur = _state.value
        if (cur.step != SetupStep.KEY) return
        if (cur.isOnlineOnlyLanguage) return
        val idx = cur.steps.indexOf(cur.step)
        if (idx < 0 || idx + 1 >= cur.steps.size) return
        Log.i(TAG, "skipKey connection=${cur.connection}")
        enterStep(cur.steps[idx + 1], cur)
    }

    fun back() {
        val cur = _state.value
        val idx = cur.steps.indexOf(cur.step)
        if (idx <= 0) return
        val prev = cur.steps[idx - 1]
        if (cur.step == SetupStep.TEST) testOpenedAtMs = null
        Log.i(TAG, "step ${cur.step} -> $prev (back)")
        _state.update {
            it.copy(
                step = prev,
                canAdvance = canAdvanceFor(prev, it.mode, it.connection, port?.settings?.value),
            )
        }
    }

    fun onMicPermission(granted: Boolean) {
        if (_state.value.step != SetupStep.BUTTON) return
        if (granted) {
            Log.i(TAG, "mic permission granted -> write setVoiceEnabled=true")
            _state.update { it.copy(micNeeded = false) }
            port?.setVoiceEnabled(true)
        } else {
            Log.i(TAG, "mic permission denied")
            _state.update { it.copy(micNeeded = true) }
        }
    }

    fun finish() {
        Log.i(TAG, "finish mode=${_state.value.mode}")
        _state.update { it.copy(finished = true) }
    }

    private fun enterStep(target: SetupStep, prev: SetupUiState) {
        Log.i(TAG, "step ${prev.step} -> $target mode=${prev.mode}")
        var micNeeded = prev.micNeeded
        var clearTest = false

        when (target) {
            SetupStep.RECOGNITION -> startRecognitionDownload(downloads, prev.language)
            SetupStep.BUTTON -> {
                if (mic.granted()) {
                    micNeeded = false
                    Log.i(TAG, "write setVoiceEnabled=true")
                    port?.setVoiceEnabled(true)
                } else {
                    micNeeded = true
                }
            }
            SetupStep.TEST -> {
                testOpenedAtMs = nowMs()
                clearTest = true
                val enableAgent = prev.mode == SetupMode.SMART
                Log.i(TAG, "write setAgentEnabled=$enableAgent mode=${prev.mode}")
                port?.setAgentEnabled(enableAgent)
            }
            else -> Unit
        }

        _state.update { cur ->
            val base = cur.copy(
                step = target,
                canAdvance = canAdvanceFor(target, cur.mode, cur.connection, port?.settings?.value),
                micNeeded = micNeeded,
            )
            if (clearTest) {
                base.copy(testHeard = null, testAnswer = null, testOk = null, testReason = null)
            } else {
                base
            }
        }
    }

    companion object {
        private const val TAG = "AssistantSetupVM"
        private val VALID_CONNECTIONS = setOf(
            LlmConnectionResolver.ID_OPENROUTER,
            LlmConnectionResolver.ID_GOOGLE,
            LlmConnectionResolver.ID_CUSTOM,
        )
    }
}

private fun startRecognitionDownload(downloads: VoiceModelDownloads, languageCode: String) {
    val lang = VoiceLanguage.fromCode(languageCode)
    val snap = downloads.state.value
    when {
        lang == VoiceLanguage.RU -> if (!snap.gigaAmReady) {
            Log.i("AssistantSetupVM", "start gigaam download")
            downloads.downloadGigaAm()
        }
        lang == VoiceLanguage.EN -> {
            val spec = AsrModelSpec.GIGAAM_V4_RU_EN
            if (spec.id !in snap.asrReady) {
                Log.i("AssistantSetupVM", "start asr download spec=${spec.id}")
                downloads.downloadAsr(spec)
            }
        }
        !snap.vadReady -> {
            Log.i("AssistantSetupVM", "start vad download lang=${lang.code}")
            downloads.downloadVad()
        }
    }
}
