package com.bydmate.app.keypage

/** Fixed user-facing texts rendered by [KeyPageServer]; UI layer populates localized values from string resources. */
data class KeyPageTexts(
    val title: String = "Enter API key",
    val keyLabel: String = "API key",
    val urlLabel: String = "Server URL",
    val modelLabel: String = "Model",
    val submitButton: String = "Save",
    val errorEmpty: String = "Enter a key.",
    val errorHasSpaces: String = "The key must not contain spaces.",
    val errorTooLong: String = "The key is too long.",
    val errorNotAscii: String = "The key must contain only ASCII characters.",
    val errorUrlNotHttps: String = "The server URL must start with https://.",
    val errorUrlInvalid: String = "The server URL is invalid.",
    val errorModelEmpty: String = "Enter a model name.",
    val errorTimeout: String = "No answer from the car. Try again.",
    val lang: String = "en",
) {
    /** Maps a [KeyFormError] to the text shown above the form. */
    fun messageFor(error: KeyFormError): String = when (error) {
        KeyFormError.EMPTY -> errorEmpty
        KeyFormError.HAS_SPACES -> errorHasSpaces
        KeyFormError.TOO_LONG -> errorTooLong
        KeyFormError.NOT_ASCII -> errorNotAscii
        KeyFormError.URL_NOT_HTTPS -> errorUrlNotHttps
        KeyFormError.URL_INVALID -> errorUrlInvalid
        KeyFormError.MODEL_EMPTY -> errorModelEmpty
    }
}
