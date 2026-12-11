package com.bydmate.app.keypage

import com.bydmate.app.data.remote.WebhookTelemetryClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream

/** Parses and validates `application/x-www-form-urlencoded` submissions for [KeySlot]. */
object KeyFormValidator {

    private const val MAX_KEY_LENGTH = 2048
    private const val ASCII_PRINTABLE_MIN = 0x21
    private const val ASCII_PRINTABLE_MAX = 0x7E
    private const val HTTPS_PREFIX = "https://"
    private val TELEGRAM_BOT_TOKEN_REGEX = Regex("""^\d{6,15}:[A-Za-z0-9_-]{10,}$""")

    /** Parses a URL-encoded UTF-8 form body (`a=1&b=2`) into a field map. */
    fun parseUrlEncoded(body: String): Map<String, String> {
        if (body.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in body.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawName = if (eq >= 0) pair.substring(0, eq) else pair
            val rawValue = if (eq >= 0) pair.substring(eq + 1) else ""
            result[decodeFormComponent(rawName)] = decodeFormComponent(rawValue)
        }
        return result
    }

    /** Validates and trims submitted form fields for [slot]. */
    fun validate(slot: KeySlot, fields: Map<String, String>): Result<KeySubmission> {
        val key = fields["key"].orEmpty().trim()
        if (slot == KeySlot.WEBHOOK_URL) {
            val urlError = validateWebhookUrl(key)
            if (urlError != null) return Result.failure(KeyFormException(urlError))
            return Result.success(KeySubmission(key = key))
        }

        val keyError = validateKey(key)
        if (keyError != null) return Result.failure(KeyFormException(keyError))

        if (slot == KeySlot.TELEGRAM_BOT && !TELEGRAM_BOT_TOKEN_REGEX.matches(key)) {
            return Result.failure(KeyFormException(KeyFormError.NOT_ASCII))
        }

        if (slot != KeySlot.CUSTOM) {
            return Result.success(KeySubmission(key = key))
        }

        val url = fields["url"].orEmpty().trim()
        if (!url.startsWith(HTTPS_PREFIX) || url.length <= HTTPS_PREFIX.length) {
            return Result.failure(KeyFormException(KeyFormError.URL_NOT_HTTPS))
        }
        val parsed = url.toHttpUrlOrNull()
        if (parsed == null || parsed.scheme != "https" || parsed.host.isBlank()) {
            return Result.failure(KeyFormException(KeyFormError.URL_INVALID))
        }
        val model = fields["model"].orEmpty().trim()
        if (model.isEmpty()) {
            return Result.failure(KeyFormException(KeyFormError.MODEL_EMPTY))
        }
        return Result.success(KeySubmission(key = key, baseUrl = url, model = model))
    }

    private fun validateWebhookUrl(url: String): KeyFormError? {
        if (url.isEmpty()) return KeyFormError.EMPTY
        if (url.length > MAX_KEY_LENGTH) return KeyFormError.TOO_LONG
        if (url.any { it.isWhitespace() }) return KeyFormError.URL_INVALID
        val parsed = url.toHttpUrlOrNull()
        if (parsed == null || parsed.host.isBlank()) {
            return KeyFormError.URL_INVALID
        }
        if (!WebhookTelemetryClient.isAllowedWebhookUrl(parsed)) {
            return KeyFormError.URL_NOT_HTTPS
        }
        return null
    }

    private fun validateKey(key: String): KeyFormError? = when {
        key.isEmpty() -> KeyFormError.EMPTY
        key.length > MAX_KEY_LENGTH -> KeyFormError.TOO_LONG
        key.any { it.isWhitespace() } -> KeyFormError.HAS_SPACES
        key.any { it.code !in ASCII_PRINTABLE_MIN..ASCII_PRINTABLE_MAX } -> KeyFormError.NOT_ASCII
        else -> null
    }

    private fun decodeFormComponent(raw: String): String {
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            when {
                ch == '+' -> {
                    out.write(' '.code)
                    i++
                }
                ch == '%' && i + 2 < raw.length -> {
                    val hi = hexDigit(raw[i + 1])
                    val lo = hexDigit(raw[i + 2])
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi shl 4) or lo)
                        i += 3
                    } else {
                        out.write('%'.code)
                        i++
                    }
                }
                else -> {
                    val bytes = ch.toString().toByteArray(Charsets.UTF_8)
                    out.write(bytes, 0, bytes.size)
                    i++
                }
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
