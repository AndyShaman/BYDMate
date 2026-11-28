package com.bydmate.app.voice

/** Stable codes for why a voice session did not become a command. They appear verbatim in the
 *  voice journal, the dump and logcat, so issue reports can be grepped by them. */
object VoiceRefusal {
    const val UNRECOGNIZED = "unrecognized"
    /** A dictionary question whose value the car does not report: the phrase goes to the agent. */
    const val VALUE_UNKNOWN = "value_unknown"
    const val ASR_EMPTY = "asr_empty"
    const val ASR_FAILED = "asr_failed"
    const val CLOUD_STT_FAILED = "cloud_stt_failed"
    const val MODEL_MISSING = "asr_model_missing"
    const val ECHO = "echo"
    const val AGENT_FOLLOWUP_WINDOW = "agent_followup_window"
    const val BARGE_IN = "barge_in"
    const val HARD_STOP = "hard_stop"
    const val DISPATCH_FAILED = "dispatch_failed"
    const val RULE_NOT_FOUND = "rule_not_found"
    const val INTERNAL_ERROR = "internal_error"
    /** The VAD heard speech but no phrase ever reached the recognizer (road noise, 2026-11-15). */
    const val NO_SEGMENT = "no_segment"

    /** A safety gate held the command back, e.g. `gate:speed_unknown`. */
    fun gate(name: String): String = "gate:$name"
}

/** What the built-in dictionary made of a phrase: a command to run, or a refusal with its code. */
sealed interface NluOutcome {
    data class Understood(val result: ParseResult) : NluOutcome
    data class Refused(val reason: String) : NluOutcome

    companion object {
        fun of(result: ParseResult): NluOutcome = when (result) {
            ParseResult.Unrecognized -> Refused(VoiceRefusal.UNRECOGNIZED)
            else -> Understood(result)
        }
    }
}
