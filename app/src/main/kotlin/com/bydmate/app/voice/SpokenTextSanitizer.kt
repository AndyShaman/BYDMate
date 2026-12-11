package com.bydmate.app.voice

/**
 * Prepares LLM replies for TTS playback: strips Markdown formatting, links, URLs, and emoji,
 * and optionally expands Russian automotive units/abbreviations for offline voices that spell
 * them out clumsily. Pure Kotlin, zero Android dependencies.
 */
object SpokenTextSanitizer {

    private val MARKDOWN_LINK = Regex("""\[([^\]]+)]\((?:https?://|www\.)?[^)]+\)""")
    private val BARE_URL = Regex("""https?://\S+""")
    private val HEADING_PREFIX = Regex("""(?m)^\s*#{1,6}\s+""")
    private val LIST_BULLET = Regex("""(?m)^\s*[-*•]\s+""")
    private val INLINE_CODE = Regex("""`([^`]*)`""")
    private val BOLD_DOUBLE_STAR = Regex("""\*\*([^*]+)\*\*""")
    private val BOLD_DOUBLE_UNDER = Regex("""__([^_]+)__""")
    private val ITALIC_STAR = Regex("""\*([^*]+)\*""")
    private val LEFTOVER_MD = Regex("""[*`#]+""")
    private val MULTI_SPACE = Regex("""[ \t]{2,}""")
    private val MULTI_NEWLINE = Regex("""\n{2,}""")

    private val RU_UNIT_REPLACEMENTS: List<Pair<Regex, String>> = listOf(
        Regex("""кВт\s*[·./]?\s*ч(?![а-яА-ЯёЁ])""", RegexOption.IGNORE_CASE) to "киловатт-часов",
        Regex("""кВт(?![а-яА-ЯёЁ])""", RegexOption.IGNORE_CASE) to "киловатт",
        Regex("""км/ч(?![а-яА-ЯёЁ])""", RegexOption.IGNORE_CASE) to "километров в час",
        Regex("""°\s*[CС]""") to "градусов",
        Regex("""кПа(?![а-яА-ЯёЁ])""") to "килопаскалей",
        Regex("""мВ(?![а-яА-ЯёЁ])""") to "милливольт",
        Regex("""\bHUD\b""", RegexOption.IGNORE_CASE) to "хад",
        Regex("""\bSOC\b""", RegexOption.IGNORE_CASE) to "заряд",
        Regex("""\bDM-i\b""", RegexOption.IGNORE_CASE) to "гибрид",
    )

    fun sanitize(
        text: String,
        language: VoiceLanguage = VoiceLanguage.RU,
        expandUnits: Boolean = true,
    ): String {
        if (text.isBlank()) return ""
        var out = text
            .replace(MARKDOWN_LINK, "$1")
            .replace(BARE_URL, "")
            .replace(HEADING_PREFIX, "")
            .replace(LIST_BULLET, "")
            .replace(INLINE_CODE, "$1")
            .replace(BOLD_DOUBLE_STAR, "$1")
            .replace(BOLD_DOUBLE_UNDER, "$1")
            .replace(ITALIC_STAR, "$1")
            .replace(LEFTOVER_MD, "")
        out = stripEmoji(out)
        if (expandUnits && language == VoiceLanguage.RU) {
            for ((pattern, replacement) in RU_UNIT_REPLACEMENTS) {
                out = out.replace(pattern, replacement)
            }
        }
        return out.lines()
            .joinToString("\n") { it.replace(MULTI_SPACE, " ").trim() }
            .replace(MULTI_NEWLINE, "\n")
            .trim()
    }

    private fun stripEmoji(input: String): String {
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val step = Character.charCount(cp)
            if (!isEmojiCodePoint(cp)) sb.appendCodePoint(cp)
            i += step
        }
        return sb.toString()
    }

    private fun isEmojiCodePoint(cp: Int): Boolean =
        cp in 0x1F1E6..0x1FAFF ||
            cp in 0x2600..0x27BF ||
            cp in 0x23E9..0x23FA ||
            cp in 0x25AA..0x25FE ||
            cp == 0x231A || cp == 0x231B ||
            cp == 0x2B50 || cp == 0x2B55 ||
            cp == 0xFE0E || cp == 0xFE0F ||
            cp == 0x200D || cp == 0x20E3
}
