package com.bydmate.app.voice

import java.text.Normalizer

/**
 * Script-safe text folding and question detection shared across echo filtering, automation
 * phrases, wake-name matching, and normalization. Pure Kotlin, no Android deps.
 */
object VoiceText {
    private val COMBINING_MARKS = Regex("\\p{Mn}+")
    private val NON_WORD_RUN = Regex("[^\\p{L}\\p{Nd}]+")

    /**
     * Folds [text] for language-independent matching: NFC -> lowercase -> strip combining marks ->
     * Turkish dotless i, Arabic alef/alef maksura, apostrophes, Eastern/Extended Arabic digits,
     * Romanian comma-below to cedilla, Russian ё->е -> replace non-letter/non-digit runs with
     * single spaces and trim.
     */
    fun fold(text: String): String {
        val lowered = Normalizer.normalize(text, Normalizer.Form.NFC)
            .lowercase()
            .replace(COMBINING_MARKS, "")
        val mapped = buildString(lowered.length) {
            for (c in lowered) {
                val out = foldChar(c)
                if (out != null) append(out)
            }
        }
        return mapped.replace(NON_WORD_RUN, " ").trim()
    }

    /** True when [text] (ignoring trailing whitespace) ends with an ASCII or Arabic question mark. */
    fun isQuestion(text: String): Boolean {
        val trimmed = text.trimEnd()
        return trimmed.endsWith('?') || trimmed.endsWith('؟')
    }

    private fun foldChar(c: Char): Char? = when (c) {
        '\'', '\u2019', '\u2018', '\u02BB', '\u02BC' -> null
        'ı' -> 'i'
        'أ', 'إ', 'آ', 'ٱ' -> 'ا'
        'ى' -> 'ي'
        'ș' -> 'ş'
        'ț' -> 'ţ'
        'ё' -> 'е'
        in '\u0660'..'\u0669' -> ('0'.code + (c.code - '\u0660'.code)).toChar()
        in '\u06F0'..'\u06F9' -> ('0'.code + (c.code - '\u06F0'.code)).toChar()
        else -> c
    }
}
