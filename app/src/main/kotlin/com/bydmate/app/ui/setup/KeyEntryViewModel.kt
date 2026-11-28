package com.bydmate.app.ui.setup

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.R
import com.bydmate.app.keypage.CarLanAddressSource
import com.bydmate.app.keypage.EndReason
import com.bydmate.app.keypage.KeyDecision
import com.bydmate.app.keypage.KeyEntryResult
import com.bydmate.app.keypage.KeyFailReason
import com.bydmate.app.keypage.KeyFormException
import com.bydmate.app.keypage.KeyFormValidator
import com.bydmate.app.keypage.KeyIntake
import com.bydmate.app.keypage.KeyOutcome
import com.bydmate.app.keypage.KeyPageSession
import com.bydmate.app.keypage.KeyPageSessions
import com.bydmate.app.keypage.KeyPageTexts
import com.bydmate.app.keypage.KeySlot
import com.bydmate.app.keypage.KeySubmission
import com.bydmate.app.util.AppStrings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

data class KeyEntryState(
    val slot: KeySlot? = null,
    val qrUrl: String? = null,
    val noWifi: Boolean = false,
    val busy: Boolean = false,
    val result: KeyEntryResult? = null,
    val ended: EndReason? = null,
)

/**
 * Shared key-entry ViewModel used by both the setup wizard's KEY step and the manual settings
 * pages. Hosts at most one phone QR session for its open slot and shares [KeyIntake] with
 * direct manual entry on the car screen.
 */
@HiltViewModel
class KeyEntryViewModel @Inject constructor(
    private val intake: KeyIntake,
    private val sessions: KeyPageSessions,
    private val address: CarLanAddressSource,
    private val appStrings: AppStrings,
) : ViewModel() {

    private val _state = MutableStateFlow(KeyEntryState())
    val state: StateFlow<KeyEntryState> = _state.asStateFlow()

    /** Invoked on the main thread after a key is persisted (Working, Saved, or SavedUnchecked). */
    var onStored: (() -> Unit)? = null

    private val sessionLock = Any()
    private var activeSession: KeyPageSession? = null
    private val sessionGen = AtomicLong(0L)
    private var manualSubmitJob: Job? = null
    private var wifiPollJob: Job? = null

    fun open(slot: KeySlot) {
        manualSubmitJob?.cancel()
        manualSubmitJob = null
        wifiPollJob?.cancel()
        wifiPollJob = null
        stopOwnedSession(invalidateGen = true)
        val ip = address.current()?.trim()?.takeIf { it.isNotEmpty() }
        if (ip == null) {
            Log.i(TAG, "open slot=$slot noWifi=true")
            _state.value = KeyEntryState(slot = slot, noWifi = true)
            startWifiPoll(slot)
            return
        }
        val url = startSession(slot, ip)
        _state.value = KeyEntryState(slot = slot, qrUrl = url, noWifi = false)
    }

    fun refreshAddress() {
        val cur = _state.value
        val slot = cur.slot ?: return
        if (cur.ended != null) return
        val running = synchronized(sessionLock) { activeSession?.isRunning == true }
        if (running) return

        val ip = address.current()?.trim()?.takeIf { it.isNotEmpty() }
        if (ip == null) {
            _state.update { it.copy(noWifi = true, qrUrl = null) }
            if (wifiPollJob?.isActive != true) startWifiPoll(slot)
            return
        }
        wifiPollJob?.cancel()
        wifiPollJob = null
        val url = startSession(slot, ip)
        _state.update { it.copy(noWifi = false, qrUrl = url, ended = null) }
    }

    fun submitManual(fields: Map<String, String>) {
        val slot = _state.value.slot ?: return
        val texts = buildKeyPageTexts(appStrings)
        val validated = KeyFormValidator.validate(slot, fields)
        val submission = validated.getOrElse { err ->
            val reason = (err as? KeyFormException)?.let { texts.messageFor(it.error) } ?: texts.errorEmpty
            Log.i(TAG, "manual submit slot=$slot outcome=FormError(${(err as? KeyFormException)?.error})")
            _state.update { it.copy(result = KeyEntryResult.Rejected(reason)) }
            return
        }
        if (_state.value.busy) return

        _state.update { it.copy(busy = true) }
        manualSubmitJob?.cancel()
        manualSubmitJob = viewModelScope.launch {
            val me = coroutineContext[Job]
            try {
                val outcome = intake.submit(slot, submission)
                val mapped = mapOutcome(slot, outcome)
                Log.i(TAG, "manual submit slot=$slot outcome=${outcome::class.simpleName}")
                if (mapped.stored) {
                    wifiPollJob?.cancel()
                    wifiPollJob = null
                    stopOwnedSession(invalidateGen = true)
                    _state.update {
                        it.copy(
                            busy = false,
                            result = mapped.result,
                            qrUrl = null,
                            ended = EndReason.ACCEPTED,
                        )
                    }
                    onStored?.invoke()
                } else {
                    _state.update { it.copy(busy = false, result = mapped.result) }
                }
            } finally {
                if (manualSubmitJob === me) manualSubmitJob = null
            }
        }
    }

    fun close() {
        manualSubmitJob?.cancel()
        manualSubmitJob = null
        wifiPollJob?.cancel()
        wifiPollJob = null
        stopOwnedSession(invalidateGen = false)
        _state.update { it.copy(busy = false) }
    }

    override fun onCleared() {
        close()
    }

    private fun startWifiPoll(slot: KeySlot) {
        wifiPollJob?.cancel()
        wifiPollJob = viewModelScope.launch {
            repeat(MAX_WIFI_POLL_ATTEMPTS) {
                delay(WIFI_POLL_INTERVAL_MS)
                val cur = _state.value
                if (cur.slot != slot || !cur.noWifi || cur.ended != null) return@launch
                val ip = address.current()?.trim()?.takeIf { it.isNotEmpty() }
                if (ip != null) {
                    val url = startSession(slot, ip)
                    _state.update { it.copy(noWifi = false, qrUrl = url, ended = null) }
                    return@launch
                }
            }
        }
    }

    private fun startSession(slot: KeySlot, ip: String): String {
        val gen = sessionGen.incrementAndGet()
        val texts = buildKeyPageTexts(appStrings)
        val session = sessions.start(
            slot = slot,
            texts = texts,
            onSubmit = { submission ->
                withContext(Dispatchers.Main) {
                    handlePhoneSubmit(slot, gen, submission)
                }
            },
            onEnded = { reason ->
                if (sessionGen.get() == gen) {
                    synchronized(sessionLock) {
                        if (sessionGen.get() == gen) activeSession = null
                    }
                    Log.i(TAG, "session end slot=$slot reason=$reason")
                    _state.update { it.copy(ended = reason, qrUrl = null) }
                }
            },
        )
        synchronized(sessionLock) {
            if (sessionGen.get() == gen && session.isRunning) {
                activeSession = session
            }
        }
        Log.i(TAG, "session start slot=$slot port=${session.port}")
        return "http://$ip:${session.port}/k/${session.token}"
    }

    private suspend fun handlePhoneSubmit(
        slot: KeySlot,
        gen: Long,
        submission: KeySubmission,
    ): KeyDecision {
        if (sessionGen.get() != gen) throw CancellationException("Session superseded")
        _state.update { it.copy(busy = true) }
        return try {
            val outcome = intake.submit(slot, submission)
            if (sessionGen.get() != gen) throw CancellationException("Session superseded")
            val mapped = mapOutcome(slot, outcome)
            Log.i(TAG, "phone submit slot=$slot outcome=${outcome::class.simpleName}")
            _state.update { it.copy(busy = false, result = mapped.result) }
            if (mapped.stored) onStored?.invoke()
            mapped.decision
        } finally {
            if (sessionGen.get() == gen) {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun stopOwnedSession(invalidateGen: Boolean) {
        if (invalidateGen) sessionGen.incrementAndGet()
        val toStop = synchronized(sessionLock) {
            activeSession.also { activeSession = null }
        }
        if (toStop != null) {
            Log.i(TAG, "session stop slot=${_state.value.slot}")
            sessions.stop(toStop)
        }
    }

    private data class MappedOutcome(
        val result: KeyEntryResult,
        val decision: KeyDecision,
        val stored: Boolean,
    )

    private fun mapOutcome(slot: KeySlot, outcome: KeyOutcome): MappedOutcome = when (outcome) {
        KeyOutcome.Working -> MappedOutcome(
            result = KeyEntryResult.Working,
            decision = KeyDecision.Accepted(appStrings.get(R.string.keypage_result_working)),
            stored = true,
        )
        KeyOutcome.Saved -> MappedOutcome(
            result = KeyEntryResult.Saved,
            decision = KeyDecision.Accepted(appStrings.get(R.string.keypage_result_saved)),
            stored = true,
        )
        is KeyOutcome.SavedUnchecked -> {
            val detail = formatFailReason(appStrings, slot, outcome.reason, outcome.httpCode, stored = true)
            val text = appStrings.get(R.string.keypage_result_saved_unchecked_reason, detail)
            MappedOutcome(
                result = KeyEntryResult.SavedUnchecked(text),
                decision = KeyDecision.Accepted(text),
                stored = true,
            )
        }
        is KeyOutcome.Rejected -> {
            val detail = formatFailReason(appStrings, slot, outcome.reason, outcome.httpCode, stored = false)
            val text = appStrings.get(R.string.keypage_result_rejected_reason, detail)
            MappedOutcome(
                result = KeyEntryResult.Rejected(text),
                decision = KeyDecision.Rejected(text),
                stored = false,
            )
        }
    }

    companion object {
        private const val TAG = "KeyEntryVM"
        private const val WIFI_POLL_INTERVAL_MS = 3_000L
        private const val MAX_WIFI_POLL_ATTEMPTS = 200
    }
}

private fun formatFailReason(
    appStrings: AppStrings,
    slot: KeySlot,
    reason: KeyFailReason,
    httpCode: Int?,
    stored: Boolean,
): String = when (reason) {
    KeyFailReason.KEY_INVALID -> appStrings.get(R.string.keypage_reason_key_invalid)
    KeyFailReason.NO_CREDIT -> appStrings.get(R.string.keypage_reason_no_credit)
    KeyFailReason.MODEL_OR_ADDRESS -> if (slot == KeySlot.OPENROUTER && stored) {
        appStrings.get(R.string.keypage_reason_model_unavailable)
    } else {
        appStrings.get(R.string.keypage_reason_model_or_address)
    }
    KeyFailReason.HTTP_OTHER, KeyFailReason.SERVER_ERROR -> if (httpCode != null) {
        appStrings.get(R.string.keypage_reason_http, httpCode)
    } else {
        appStrings.get(R.string.keypage_reason_no_connection)
    }
    KeyFailReason.NO_CONNECTION -> appStrings.get(R.string.keypage_reason_no_connection)
    KeyFailReason.SERVER_BUSY -> appStrings.get(R.string.keypage_reason_server_busy)
}

private fun buildKeyPageTexts(appStrings: AppStrings): KeyPageTexts = KeyPageTexts(
    title = appStrings.get(R.string.keypage_title),
    keyLabel = appStrings.get(R.string.keypage_key_label),
    urlLabel = appStrings.get(R.string.keypage_url_label),
    modelLabel = appStrings.get(R.string.keypage_model_label),
    submitButton = appStrings.get(R.string.keypage_submit),
    errorEmpty = appStrings.get(R.string.keypage_error_empty),
    errorHasSpaces = appStrings.get(R.string.keypage_error_has_spaces),
    errorTooLong = appStrings.get(R.string.keypage_error_too_long),
    errorNotAscii = appStrings.get(R.string.keypage_error_not_ascii),
    errorUrlNotHttps = appStrings.get(R.string.keypage_error_url_not_https),
    errorUrlInvalid = appStrings.get(R.string.keypage_error_url_invalid),
    errorModelEmpty = appStrings.get(R.string.keypage_error_model_empty),
    errorTimeout = appStrings.get(R.string.keypage_error_timeout),
    lang = appStrings.languageTag,
)
