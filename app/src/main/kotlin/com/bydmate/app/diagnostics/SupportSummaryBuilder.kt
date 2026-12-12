package com.bydmate.app.diagnostics

import java.util.Locale

/** Non-personal technical metadata collected to render a copyable support summary. */
data class SupportSummaryInput(
    val appVersion: String,
    val androidRelease: String,
    val sdkInt: Int,
    val deviceLabel: String,
    val vehicleModelLabel: String?,
    val vehicleKindLabel: String,
    val themeModeKey: String,
    val widgetModeKey: String,
    val adbStatusLabel: String,
    val serviceStatuses: Map<String, Boolean>,
    val activeRulesCount: Int,
    val language: String,
    val fontScale: Float,
)

/**
 * Builds a concise, strictly PII-free technical support summary and provides a static detector
 * for accidental PII, credentials, URLs, coordinates, or private-feature terms.
 */
object SupportSummaryBuilder {

    private val URL_REGEX = Regex("""(?i)\b(?:https?|wss?|ftp)://\S+""")
    private val EMAIL_REGEX = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val AUTH_HEADER_REGEX = Regex("""(?i)\bAuthorization\s*:\s*\S+""")
    private val TG_BOT_TOKEN_REGEX = Regex("""\b(?:bot)?\d{6,12}:[A-Za-z0-9_-]{15,}\b""")
    private val API_KEY_REGEX = Regex("""\b(?:sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{20,}|gh[pousr]_[A-Za-z0-9_]{16,})\b""")
    private val VIN_REGEX = Regex(
        """(?i)\b(?=[A-HJ-NPR-Z0-9]{17}\b)(?=[A-HJ-NPR-Z0-9]*[A-HJ-NPR-Z])(?=[A-HJ-NPR-Z0-9]*\d)[A-HJ-NPR-Z0-9]{17}\b""",
    )
    private val COORD_PAIR_REGEX = Regex("""(?<![\d.])-?\d{1,3}\.\d{3,}\s*[,;\s]\s*-?\d{1,3}\.\d{3,}(?![\d.])""")
    private val PRECISE_COORD_REGEX = Regex("""(?<![\d.])-?\d{1,3}\.\d{4,}(?![\d.])""")
    private val PHONE_INTL_REGEX = Regex("""\+\d[\d\s()-]{8,}\d""")
    private val PRIVATE_HOST_REGEX = Regex("""(?i)\b[a-z0-9._-]+\.(?:duckdns\.org|local|lan|home\.arpa)\b""")
    private val PRIVATE_TERM_REGEX = Regex("""(?i)\b(?:alice|алиса|duckdns|bydmate-bridge|smarthome|smart[ _-]?home)\b""")
    private val PRIVATE_IP_REGEX = Regex(
        """\b(?:10\.\d{1,3}\.\d{1,3}\.\d{1,3}|192\.168\.\d{1,3}\.\d{1,3}|172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3}|127\.\d{1,3}\.\d{1,3}\.\d{1,3})\b""",
    )
    private val WHITESPACE_REGEX = Regex("""[\s\p{Cntrl}]+""")

    private val PII_PATTERNS: List<Regex> = listOf(
        URL_REGEX,
        EMAIL_REGEX,
        BEARER_REGEX,
        AUTH_HEADER_REGEX,
        TG_BOT_TOKEN_REGEX,
        API_KEY_REGEX,
        VIN_REGEX,
        COORD_PAIR_REGEX,
        PRECISE_COORD_REGEX,
        PHONE_INTL_REGEX,
        PRIVATE_HOST_REGEX,
        PRIVATE_TERM_REGEX,
        PRIVATE_IP_REGEX,
    )

    /** Builds a multi-line support summary with all free-text inputs sanitized against PII. */
    fun build(input: SupportSummaryInput): String {
        val version = sanitizeField(input.appVersion)
        val androidRelease = sanitizeField(input.androidRelease)
        val device = sanitizeField(input.deviceLabel)
        val vehicle = formatVehicle(input.vehicleModelLabel, input.vehicleKindLabel)
        val theme = sanitizeField(input.themeModeKey)
        val widget = sanitizeField(input.widgetModeKey)
        val lang = sanitizeField(input.language)
        val font = String.format(Locale.US, "%.2f", input.fontScale)
        val adb = sanitizeField(input.adbStatusLabel)
        val services = formatServices(input.serviceStatuses)

        return listOf(
            "BYDMate $version",
            "Android: $androidRelease (SDK ${input.sdkInt})",
            "Device: $device",
            "Vehicle: $vehicle",
            "UI: theme=$theme, widget=$widget, lang=$lang, font=$font",
            "ADB: $adb | Rules: ${input.activeRulesCount}",
            "Services: $services",
        ).joinToString("\n")
    }

    /** Returns true if [text] contains any pattern matching VIN, GPS coords, tokens, URLs, emails, or private terms. */
    fun containsPotentialPii(text: String): Boolean =
        PII_PATTERNS.any { pattern -> pattern.containsMatchIn(text) }

    private fun formatVehicle(modelLabel: String?, kindLabel: String): String {
        val kind = sanitizeField(kindLabel)
        val model = modelLabel?.let(::sanitizeField)?.takeIf { it != "-" }
        return if (model != null) "$model ($kind)" else kind
    }

    private fun formatServices(statuses: Map<String, Boolean>): String {
        if (statuses.isEmpty()) return "none"
        return statuses.entries
            .sortedBy { it.key }
            .joinToString(", ") { (name, enabled) ->
                val cleanName = sanitizeField(name)
                "$cleanName=${if (enabled) "on" else "off"}"
            }
    }

    private fun sanitizeField(raw: String): String {
        var cleaned = raw
        for (pattern in PII_PATTERNS) {
            cleaned = pattern.replace(cleaned, " ")
        }
        cleaned = WHITESPACE_REGEX.replace(cleaned, " ").trim()
        if (cleaned.isEmpty() || containsPotentialPii(cleaned)) return "-"
        return cleaned
    }
}
