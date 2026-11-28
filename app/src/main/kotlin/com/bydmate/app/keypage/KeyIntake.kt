package com.bydmate.app.keypage

import android.util.Log
import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionCheck
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.data.remote.LlmHttpException
import com.bydmate.app.data.repository.SettingsRepository
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single check-before-save intake shared by the phone QR page and manual car entry.
 * Probes candidate LLM credentials before touching stored settings so an invalid key
 * never overwrites a working one.
 */
@Singleton
class KeyIntake @Inject constructor(
    private val settings: SettingsRepository,
    @Suppress("UNUSED_PARAMETER") resolver: LlmConnectionResolver,
    private val check: LlmConnectionCheck,
) {
    /** Probes (for LLM slots) and stores [submission] into [slot] according to the shared intake rule. */
    suspend fun submit(slot: KeySlot, submission: KeySubmission): KeyOutcome = when (slot) {
        KeySlot.MINIMAX -> saveDirect(slot, SettingsRepository.KEY_MINIMAX_TTS_KEY, submission.key)
        KeySlot.EXA -> saveDirect(slot, SettingsRepository.KEY_EXA_API_KEY, submission.key)
        KeySlot.OPENROUTER, KeySlot.GOOGLE, KeySlot.CUSTOM -> submitLlm(slot, submission)
    }

    private suspend fun saveDirect(slot: KeySlot, settingKey: String, value: String): KeyOutcome {
        settings.setString(settingKey, value)
        Log.i(TAG, "submit slot=$slot outcome=Saved")
        return KeyOutcome.Saved
    }

    private suspend fun submitLlm(slot: KeySlot, submission: KeySubmission): KeyOutcome {
        val (candidate, valuesToStore) = prepareCandidate(slot, submission)
        val probeResult = check.probe(candidate)
        if (probeResult.isSuccess) {
            storeValues(valuesToStore)
            check.markChecked(candidate.id, true)
            Log.i(TAG, "submit slot=$slot outcome=Working")
            return KeyOutcome.Working
        }
        val cause = probeResult.exceptionOrNull() ?: IllegalStateException("Probe failed")
        if (cause is CancellationException) throw cause

        val rejectCode = findHttpRejectionCode(cause)
        if (rejectCode != null) {
            Log.i(TAG, "submit slot=$slot outcome=Rejected http=$rejectCode")
            return KeyOutcome.Rejected(cause)
        }
        storeValues(valuesToStore)
        Log.i(TAG, "submit slot=$slot outcome=SavedUnchecked cause=${cause::class.simpleName}")
        return KeyOutcome.SavedUnchecked(cause)
    }

    private suspend fun prepareCandidate(
        slot: KeySlot,
        submission: KeySubmission,
    ): Pair<LlmConnection, Map<String, String>> = when (slot) {
        KeySlot.OPENROUTER -> {
            val savedModel = settings.getString(SettingsRepository.KEY_OPENROUTER_MODEL, "")
            val model = savedModel.ifBlank { LlmConnectionResolver.DEFAULT_OPENROUTER_MODEL }
            val conn = LlmConnection(
                id = LlmConnectionResolver.ID_OPENROUTER,
                label = "OpenRouter",
                baseUrl = LlmConnectionResolver.OPENROUTER_BASE_URL,
                apiKey = submission.key,
                model = model,
            )
            val values = buildMap {
                put(SettingsRepository.KEY_OPENROUTER_API_KEY, submission.key)
                if (savedModel.isBlank()) put(SettingsRepository.KEY_OPENROUTER_MODEL, model)
            }
            conn to values
        }
        KeySlot.GOOGLE -> {
            val model = settings.getString(SettingsRepository.KEY_GOOGLE_MODEL, "")
                .ifBlank { LlmConnectionResolver.DEFAULT_GOOGLE_MODEL }
            val conn = LlmConnection(
                id = LlmConnectionResolver.ID_GOOGLE,
                label = "Google",
                baseUrl = LlmConnectionResolver.GOOGLE_BASE_URL,
                apiKey = submission.key,
                model = model,
            )
            conn to mapOf(SettingsRepository.KEY_GOOGLE_API_KEY to submission.key)
        }
        KeySlot.CUSTOM -> {
            val url = submission.baseUrl.trim().trimEnd('/')
            val name = settings.getString(SettingsRepository.KEY_CUSTOM_NAME, "")
                .ifBlank { LlmConnectionResolver.DEFAULT_CUSTOM_LABEL }
            val extraJson = settings.getString(SettingsRepository.KEY_CUSTOM_EXTRA_JSON, "")
            val conn = LlmConnection(
                id = LlmConnectionResolver.ID_CUSTOM,
                label = name,
                baseUrl = url,
                apiKey = submission.key,
                model = submission.model,
                extraJson = extraJson,
            )
            val values = mapOf(
                SettingsRepository.KEY_CUSTOM_BASE_URL to url,
                SettingsRepository.KEY_CUSTOM_API_KEY to submission.key,
                SettingsRepository.KEY_CUSTOM_MODEL to submission.model,
            )
            conn to values
        }
        KeySlot.MINIMAX, KeySlot.EXA -> error("Non-LLM slot $slot")
    }

    private suspend fun storeValues(values: Map<String, String>) {
        if (values.size == 1) {
            val entry = values.entries.first()
            settings.setString(entry.key, entry.value)
        } else {
            settings.setStrings(values)
        }
    }

    private fun findHttpRejectionCode(error: Throwable): Int? {
        var cur: Throwable? = error
        val seen = HashSet<Throwable>()
        while (cur != null && seen.add(cur)) {
            if (cur is LlmHttpException) {
                val code = cur.code
                return if (code in HTTP_CLIENT_ERROR_RANGE && code != HTTP_TIMEOUT && code != HTTP_TOO_MANY_REQUESTS) {
                    code
                } else {
                    null
                }
            }
            cur = cur.cause
        }
        return null
    }

    companion object {
        private const val TAG = "KeyIntake"
        private val HTTP_CLIENT_ERROR_RANGE = 400..499
        private const val HTTP_TIMEOUT = 408
        private const val HTTP_TOO_MANY_REQUESTS = 429
    }
}
