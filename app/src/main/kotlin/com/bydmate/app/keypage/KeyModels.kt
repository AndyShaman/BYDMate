package com.bydmate.app.keypage

/** Target credential slot for phone QR intake or manual car entry. */
enum class KeySlot {
    OPENROUTER,
    GOOGLE,
    CUSTOM,
    MINIMAX,
    EXA,
    TELEGRAM_BOT,
    ABRP_TOKEN,
    WEBHOOK_URL,
}

/** Validated form fields submitted for a [KeySlot]. */
data class KeySubmission(
    val key: String,
    val baseUrl: String = "",
    val model: String = "",
)

/** Outcome returned to [KeyPageServer] so it knows whether to close the session or re-show the form. */
sealed interface KeyDecision {
    data class Accepted(val message: String) : KeyDecision
    data class Rejected(val message: String) : KeyDecision
}

/** Reason why a [KeyPageServer] session terminated. */
enum class EndReason { ACCEPTED, CLOSED, TIMEOUT, TOO_MANY_WRONG }

/** Validation error codes for a key submission form. */
enum class KeyFormError { EMPTY, HAS_SPACES, TOO_LONG, NOT_ASCII, URL_NOT_HTTPS, URL_INVALID, MODEL_EMPTY }

/** Failure payload returned inside [Result] by [KeyFormValidator.validate]. */
class KeyFormException(val error: KeyFormError) : IllegalArgumentException(error.name)

/** Reason why an LLM key probe failed during intake. */
enum class KeyFailReason {
    KEY_INVALID,
    NO_CREDIT,
    MODEL_OR_ADDRESS,
    HTTP_OTHER,
    NO_CONNECTION,
    SERVER_BUSY,
    SERVER_ERROR,
}

/** Shared check-before-save result returned by [KeyIntake.submit]. */
sealed interface KeyOutcome {
    data object Working : KeyOutcome
    data class Rejected(
        val cause: Throwable,
        val reason: KeyFailReason = KeyFailReason.KEY_INVALID,
        val httpCode: Int? = null,
    ) : KeyOutcome
    data class SavedUnchecked(
        val cause: Throwable,
        val reason: KeyFailReason = KeyFailReason.NO_CONNECTION,
        val httpCode: Int? = null,
    ) : KeyOutcome
    data object Saved : KeyOutcome
}
