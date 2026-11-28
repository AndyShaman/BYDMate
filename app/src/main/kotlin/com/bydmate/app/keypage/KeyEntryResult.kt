package com.bydmate.app.keypage

/** Driver-facing outcome of submitting a key from the phone page or manual car entry. */
sealed interface KeyEntryResult {
    data object Working : KeyEntryResult
    data class SavedUnchecked(val reason: String) : KeyEntryResult
    data class Rejected(val reason: String) : KeyEntryResult
    data object Saved : KeyEntryResult
}
