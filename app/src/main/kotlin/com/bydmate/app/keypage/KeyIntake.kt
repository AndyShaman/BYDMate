package com.bydmate.app.keypage

import android.util.Log
import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionCheck
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.backup.TelegramError
import com.bydmate.app.data.backup.TelegramSinkException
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
    private val check: LlmConnectionCheck,
) {
    private var telegramBackupSink: TelegramBackupSink? = null

    /** Called by Hilt after construction; call manually in unit tests to enable Telegram getMe probing. */
    @Inject
    fun injectTelegramBackupSink(sink: TelegramBackupSink) {
        telegramBackupSink = sink
    }

    /** Probes (for LLM and Telegram slots) and stores [submission] into [slot] according to the shared intake rule. */
    suspend fun submit(slot: KeySlot, submission: KeySubmission): KeyOutcome = when (slot) {
        KeySlot.MINIMAX -> saveDirect(slot, SettingsRepository.KEY_MINIMAX_TTS_KEY, submission.key)
        KeySlot.EXA -> saveDirect(slot, SettingsRepository.KEY_EXA_API_KEY, submission.key)
        KeySlot.TELEGRAM_BOT -> submitTelegramBot(submission)
        KeySlot.ABRP_TOKEN -> saveDirect(slot, SettingsRepository.KEY_ABRP_USER_TOKEN, submission.key)
        KeySlot.WEBHOOK_URL -> saveDirect(slot, SettingsRepository.KEY_WEBHOOK_URL, submission.key)
        KeySlot.OPENROUTER, KeySlot.GOOGLE, KeySlot.CUSTOM -> submitLlm(slot, submission)
    }

    private suspend fun submitTelegramBot(submission: KeySubmission): KeyOutcome {
        val sink = telegramBackupSink ?: return saveDirect(
            slot = KeySlot.TELEGRAM_BOT,
            settingKey = SettingsRepository.KEY_TG_BACKUP_TOKEN,
            value = submission.key,
            clearTgBindingOnChange = true,
        )
        val probeResult = sink.getMe(submission.key)
        if (probeResult.isSuccess) {
            saveTelegramToken(settings, submission.key)
            Log.i(TAG, "submit slot=${KeySlot.TELEGRAM_BOT} outcome=Working")
            return KeyOutcome.Working
        }
        val cause = probeResult.exceptionOrNull() ?: IllegalStateException("Telegram probe failed")
        if (cause is CancellationException) throw cause

        val classified = KeyIntakeFailureClassifier.classifyTelegram(cause)
        if (classified.store) {
            saveTelegramToken(settings, submission.key)
            Log.i(
                TAG,
                "submit slot=${KeySlot.TELEGRAM_BOT} outcome=SavedUnchecked " +
                    "reason=${classified.reason} http=${classified.httpCode}",
            )
            return KeyOutcome.SavedUnchecked(cause, classified.reason, classified.httpCode)
        }
        Log.i(
            TAG,
            "submit slot=${KeySlot.TELEGRAM_BOT} outcome=Rejected " +
                "reason=${classified.reason} http=${classified.httpCode}",
        )
        return KeyOutcome.Rejected(cause, classified.reason, classified.httpCode)
    }

    private suspend fun saveDirect(
        slot: KeySlot,
        settingKey: String,
        value: String,
        clearTgBindingOnChange: Boolean = false,
    ): KeyOutcome {
        if (clearTgBindingOnChange) {
            saveTelegramToken(settings, value)
        } else {
            settings.setString(settingKey, value)
        }
        Log.i(TAG, "submit slot=$slot outcome=Saved")
        return KeyOutcome.Saved
    }

    private suspend fun submitLlm(slot: KeySlot, submission: KeySubmission): KeyOutcome {
        val (candidate, valuesToStore) = prepareCandidate(slot, submission)
        val probeResult = check.probe(candidate)
        if (probeResult.isSuccess) {
            storeValues(valuesToStore)
            check.markChecked(candidate, true)
            Log.i(TAG, "submit slot=$slot outcome=Working")
            return KeyOutcome.Working
        }
        val cause = probeResult.exceptionOrNull() ?: IllegalStateException("Probe failed")
        if (cause is CancellationException) throw cause

        val classified = KeyIntakeFailureClassifier.classifyLlm(slot, cause)
        if (classified.store) {
            storeValues(valuesToStore)
            Log.i(TAG, "submit slot=$slot outcome=SavedUnchecked reason=${classified.reason} http=${classified.httpCode}")
            return KeyOutcome.SavedUnchecked(cause, classified.reason, classified.httpCode)
        }
        Log.i(TAG, "submit slot=$slot outcome=Rejected reason=${classified.reason} http=${classified.httpCode}")
        return KeyOutcome.Rejected(cause, classified.reason, classified.httpCode)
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
            val extraHeaders = settings.getString(SettingsRepository.KEY_CUSTOM_EXTRA_HEADERS, "")
            val conn = LlmConnection(
                id = LlmConnectionResolver.ID_CUSTOM,
                label = name,
                baseUrl = url,
                apiKey = submission.key,
                model = submission.model,
                extraJson = extraJson,
                extraHeaders = extraHeaders,
            )
            val values = mapOf(
                SettingsRepository.KEY_CUSTOM_BASE_URL to url,
                SettingsRepository.KEY_CUSTOM_API_KEY to submission.key,
                SettingsRepository.KEY_CUSTOM_MODEL to submission.model,
            )
            conn to values
        }
        KeySlot.MINIMAX,
        KeySlot.EXA,
        KeySlot.TELEGRAM_BOT,
        KeySlot.ABRP_TOKEN,
        KeySlot.WEBHOOK_URL,
        -> error("Non-LLM slot $slot")
    }

    private suspend fun storeValues(values: Map<String, String>) {
        if (values.size == 1) {
            val entry = values.entries.first()
            settings.setString(entry.key, entry.value)
        } else {
            settings.setStrings(values)
        }
    }

    companion object {
        private const val TAG = "KeyIntake"
    }
}

private data class FailureClassification(
    val store: Boolean,
    val reason: KeyFailReason,
    val httpCode: Int?,
)

private object KeyIntakeFailureClassifier {
    private val HTTP_CLIENT_ERROR_RANGE = 400..499
    private const val HTTP_BAD_REQUEST = 400
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_PAYMENT_REQUIRED = 402
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_TIMEOUT = 408
    private const val HTTP_TOO_MANY_REQUESTS = 429

    fun classifyLlm(slot: KeySlot, cause: Throwable): FailureClassification {
        val code = findHttpCode(cause)
            ?: return FailureClassification(store = true, reason = KeyFailReason.NO_CONNECTION, httpCode = null)
        return when {
            code == HTTP_TIMEOUT -> FailureClassification(store = true, reason = KeyFailReason.NO_CONNECTION, httpCode = code)
            code == HTTP_TOO_MANY_REQUESTS -> FailureClassification(store = true, reason = KeyFailReason.SERVER_BUSY, httpCode = code)
            code !in HTTP_CLIENT_ERROR_RANGE -> FailureClassification(store = true, reason = KeyFailReason.SERVER_ERROR, httpCode = code)
            slot == KeySlot.OPENROUTER -> classifyOpenRouter4xx(code)
            slot == KeySlot.GOOGLE -> classifyGoogle4xx(code)
            else -> classifyCustom4xx(code)
        }
    }

    fun classifyTelegram(cause: Throwable): FailureClassification {
        val tg = cause as? TelegramSinkException
            ?: return FailureClassification(store = true, reason = KeyFailReason.NO_CONNECTION, httpCode = null)
        return when {
            tg.error == TelegramError.BAD_TOKEN ||
                tg.httpCode == HTTP_UNAUTHORIZED ||
                tg.httpCode == HTTP_FORBIDDEN ||
                tg.httpCode == HTTP_NOT_FOUND ->
                FailureClassification(store = false, reason = KeyFailReason.KEY_INVALID, httpCode = tg.httpCode)
            tg.error == TelegramError.NO_NETWORK ->
                FailureClassification(store = true, reason = KeyFailReason.NO_CONNECTION, httpCode = tg.httpCode)
            tg.httpCode == HTTP_TOO_MANY_REQUESTS ->
                FailureClassification(store = true, reason = KeyFailReason.SERVER_BUSY, httpCode = tg.httpCode)
            tg.transient ->
                FailureClassification(store = true, reason = KeyFailReason.SERVER_ERROR, httpCode = tg.httpCode)
            else ->
                FailureClassification(store = false, reason = KeyFailReason.HTTP_OTHER, httpCode = tg.httpCode)
        }
    }

    private fun classifyOpenRouter4xx(code: Int): FailureClassification = when (code) {
        HTTP_UNAUTHORIZED, HTTP_FORBIDDEN ->
            FailureClassification(store = false, reason = KeyFailReason.KEY_INVALID, httpCode = code)
        HTTP_PAYMENT_REQUIRED ->
            FailureClassification(store = true, reason = KeyFailReason.NO_CREDIT, httpCode = code)
        HTTP_BAD_REQUEST, HTTP_NOT_FOUND ->
            FailureClassification(store = true, reason = KeyFailReason.MODEL_OR_ADDRESS, httpCode = code)
        else ->
            FailureClassification(store = true, reason = KeyFailReason.HTTP_OTHER, httpCode = code)
    }

    private fun classifyGoogle4xx(code: Int): FailureClassification = when (code) {
        HTTP_BAD_REQUEST, HTTP_UNAUTHORIZED, HTTP_FORBIDDEN ->
            FailureClassification(store = false, reason = KeyFailReason.KEY_INVALID, httpCode = code)
        HTTP_PAYMENT_REQUIRED ->
            FailureClassification(store = false, reason = KeyFailReason.NO_CREDIT, httpCode = code)
        HTTP_NOT_FOUND ->
            FailureClassification(store = false, reason = KeyFailReason.MODEL_OR_ADDRESS, httpCode = code)
        else ->
            FailureClassification(store = false, reason = KeyFailReason.HTTP_OTHER, httpCode = code)
    }

    private fun classifyCustom4xx(code: Int): FailureClassification = when (code) {
        HTTP_UNAUTHORIZED, HTTP_FORBIDDEN ->
            FailureClassification(store = false, reason = KeyFailReason.KEY_INVALID, httpCode = code)
        HTTP_PAYMENT_REQUIRED ->
            FailureClassification(store = false, reason = KeyFailReason.NO_CREDIT, httpCode = code)
        HTTP_NOT_FOUND ->
            FailureClassification(store = false, reason = KeyFailReason.MODEL_OR_ADDRESS, httpCode = code)
        else ->
            FailureClassification(store = false, reason = KeyFailReason.HTTP_OTHER, httpCode = code)
    }

    private fun findHttpCode(error: Throwable): Int? {
        var cur: Throwable? = error
        val seen = HashSet<Throwable>()
        while (cur != null && seen.add(cur)) {
            if (cur is LlmHttpException) return cur.code
            cur = cur.cause
        }
        return null
    }
}

private suspend fun saveTelegramToken(settings: SettingsRepository, value: String) {
    if (settings.getString(SettingsRepository.KEY_TG_BACKUP_TOKEN, "") != value) {
        settings.saveTgBackup(token = value, botName = "", chatId = null, chatName = "")
    } else {
        settings.setString(SettingsRepository.KEY_TG_BACKUP_TOKEN, value)
    }
}
