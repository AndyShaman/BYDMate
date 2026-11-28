package com.bydmate.app.keypage

/** Target credential slot for phone QR intake or manual car entry. */
enum class KeySlot { OPENROUTER, GOOGLE, CUSTOM, MINIMAX, EXA }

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
enum class KeyFormError { EMPTY, HAS_SPACES, TOO_LONG, NOT_ASCII, URL_NOT_HTTPS, MODEL_EMPTY }

/** Failure payload returned inside [Result] by [KeyFormValidator.validate]. */
class KeyFormException(val error: KeyFormError) : IllegalArgumentException(error.name)

/** Shared check-before-save result returned by [KeyIntake.submit]. */
sealed interface KeyOutcome {
    data object Working : KeyOutcome
    data class Rejected(val cause: Throwable) : KeyOutcome
    data class SavedUnchecked(val cause: Throwable) : KeyOutcome
    data object Saved : KeyOutcome
}
