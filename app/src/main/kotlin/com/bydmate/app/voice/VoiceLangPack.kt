package com.bydmate.app.voice

/**
 * Language-specific offline command pack: normalization, number words, fillers, compound joiners,
 * and the built-in command table resource. Only languages with an offline table have a pack;
 * online-only languages resolve to null in [of] and go straight to the agent. Pure.
 */
enum class VoiceLangPack(
    val language: VoiceLanguage,
    val resource: String,
    internal val selfTestPhrase: String,
) {
    RU(VoiceLanguage.RU, VoiceDictionary.RESOURCE, "закрой люк") {
        override fun tokens(text: String): List<String> = VoiceNormalizer.tokens(text)
        override fun digits(tokens: List<String>): List<String> = VoiceNormalizer.digits(tokens)
        override fun dropFillers(tokens: List<String>): List<String> =
            tokens.filterNot { it in VoiceDictionary.FILLERS }

        override fun split(words: List<String>): List<List<String>> = splitByJoiners(words, RU_JOINERS)
    },
    EN(VoiceLanguage.EN, "voice/en_commands.txt", "close the sunroof") {
        override fun tokens(text: String): List<String> = enTokens(text)
        override fun digits(tokens: List<String>): List<String> = enDigits(tokens)
        override fun dropFillers(tokens: List<String>): List<String> =
            dropFillers(tokens, EN_SINGLE_FILLERS, EN_FILLER_SEQUENCES)

        override fun split(words: List<String>): List<List<String>> = splitByJoiners(words, EN_JOINERS)
    },
    ES(VoiceLanguage.ES, "voice/es_commands.txt", "cierra el techo") {
        override fun tokens(text: String): List<String> = esTokens(text)
        override fun digits(tokens: List<String>): List<String> = esDigits(tokens)
        override fun dropFillers(tokens: List<String>): List<String> =
            dropFillers(tokens, ES_SINGLE_FILLERS, ES_FILLER_SEQUENCES)

        override fun split(words: List<String>): List<List<String>> = splitByJoiners(words, ES_JOINERS)
    };

    abstract fun tokens(text: String): List<String>
    abstract fun digits(tokens: List<String>): List<String>
    abstract fun dropFillers(tokens: List<String>): List<String>
    abstract fun split(words: List<String>): List<List<String>>

    /** The words matching reads: [tokens] without fillers, number words as digits. */
    fun words(text: String): List<String> = digits(dropFillers(tokens(text)))

    companion object {
        fun of(language: VoiceLanguage): VoiceLangPack? = entries.firstOrNull { it.language == language }
    }
}

private val EN_DEGREE = Regex("°[cC]?")
private val EN_MINUS = Regex("(?<![\\p{L}\\p{Nd}])[-\\u2212](?=\\d)")
private val EN_AC = Regex("(?<![\\p{L}\\p{Nd}])[aA]\\s*/\\s*[cC](?![\\p{L}\\p{Nd}])")

private val EN_UNITS: Map<String, Int> = mapOf(
    "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4,
    "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9,
)
private val EN_TEENS: Map<String, Int> = mapOf(
    "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14,
    "fifteen" to 15, "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19,
)
private val EN_TENS: Map<String, Int> = mapOf(
    "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50,
    "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90,
)

private val EN_SINGLE_FILLERS: Set<String> = setOf(
    "please", "hey", "thanks", "okay", "ok", "the", "a", "an", "me", "just",
)
private val EN_FILLER_SEQUENCES: List<List<String>> = listOf(
    listOf("thank", "you"),
    listOf("can", "you"),
    listOf("could", "you"),
    listOf("would", "you"),
    listOf("will", "you"),
    listOf("i", "want", "to"),
    listOf("i", "would", "like", "to"),
    listOf("id", "like", "to"),
)

private val RU_JOINERS: List<List<String>> = listOf(listOf("а", "также"), listOf("и"))
private val EN_JOINERS: List<List<String>> = listOf(listOf("and", "also"), listOf("and", "then"), listOf("and"))
private val ES_JOINERS: List<List<String>> = listOf(listOf("y", "tambien"), listOf("y"))

private fun splitByJoiners(words: List<String>, joiners: List<List<String>>): List<List<String>> {
    val parts = mutableListOf(mutableListOf<String>())
    var i = 0
    while (i < words.size) {
        val joiner = joiners.firstOrNull { matchesAt(words, i, it) }
        if (joiner != null) {
            parts.add(mutableListOf())
            i += joiner.size
        } else {
            parts.last().add(words[i])
            i++
        }
    }
    return parts
}

private fun enTokens(text: String): List<String> {
    var pre = text
    if ('°' in pre) pre = pre.replace(EN_DEGREE, " degrees ")
    if ('%' in pre) pre = pre.replace("%", " percent ")
    if ('+' in pre) pre = pre.replace("+", " plus ")
    if ('-' in pre || '\u2212' in pre) pre = pre.replace(EN_MINUS, " minus ")
    if ('/' in pre) pre = pre.replace(EN_AC, " ac ")
    val folded = VoiceText.fold(pre)
    return if (folded.isEmpty()) emptyList() else folded.split(' ')
}

private fun enDigits(tokens: List<String>): List<String> {
    val out = ArrayList<String>(tokens.size)
    var i = 0
    while (i < tokens.size) {
        val pair = enCompoundDigit(tokens[i], tokens.getOrNull(i + 1))
        if (pair != null) {
            out.add(pair)
            i += 2
        } else {
            out.add(enSingleDigit(tokens[i]) ?: tokens[i])
            i++
        }
    }
    return out
}

private fun enCompoundDigit(first: String, second: String?): String? {
    if (second == null) return null
    val unit = EN_UNITS[first]
    if (unit != null && unit > 0 && second == "hundred") return (unit * 100).toString()
    val tens = EN_TENS[first]
    val nextUnit = EN_UNITS[second]
    if (tens != null && nextUnit != null && nextUnit > 0) return (tens + nextUnit).toString()
    return null
}

private fun enSingleDigit(token: String): String? = when (token) {
    "hundred" -> "100"
    else -> (EN_TENS[token] ?: EN_TEENS[token] ?: EN_UNITS[token])?.toString()
}

private fun dropFillers(
    tokens: List<String>,
    singleFillers: Set<String>,
    sequences: List<List<String>>,
): List<String> {
    val out = ArrayList<String>(tokens.size)
    var i = 0
    while (i < tokens.size) {
        val seq = sequences.firstOrNull { matchesAt(tokens, i, it) }
        if (seq != null) {
            i += seq.size
        } else {
            if (tokens[i] !in singleFillers) out.add(tokens[i])
            i++
        }
    }
    return out
}

private fun matchesAt(tokens: List<String>, start: Int, seq: List<String>): Boolean =
    start + seq.size <= tokens.size && seq.indices.all { tokens[start + it] == seq[it] }

private val ES_UNITS: Map<String, Int> = mapOf(
    "cero" to 0, "uno" to 1, "una" to 1, "un" to 1, "dos" to 2, "tres" to 3,
    "cuatro" to 4, "cinco" to 5, "seis" to 6, "siete" to 7, "ocho" to 8, "nueve" to 9,
)
private val ES_TEENS: Map<String, Int> = mapOf(
    "diez" to 10, "once" to 11, "doce" to 12, "trece" to 13, "catorce" to 14,
    "quince" to 15, "dieciseis" to 16, "diecisiete" to 17, "dieciocho" to 18, "diecinueve" to 19,
    "veinte" to 20, "veintiuno" to 21, "veintiun" to 21, "veintidos" to 22, "veintitres" to 23,
    "veinticuatro" to 24, "veinticinco" to 25, "veintiseis" to 26,
    "veintisiete" to 27, "veintiocho" to 28, "veintinueve" to 29,
)
private val ES_TENS: Map<String, Int> = mapOf(
    "treinta" to 30, "cuarenta" to 40, "cincuenta" to 50,
    "sesenta" to 60, "setenta" to 70, "ochenta" to 80, "noventa" to 90,
)
private val ES_SINGLE_FILLERS: Set<String> = setOf("oye", "hola", "gracias", "quiero")
private val ES_FILLER_SEQUENCES: List<List<String>> = listOf(listOf("por", "favor"))

private val ES_MINUS = Regex("""(?<![\p{L}\p{N}])[-−]\s*(?=\d)""")

private fun esTokens(text: String): List<String> {
    var pre = text
    if ('°' in pre) pre = pre.replace(EN_DEGREE, " grados ")
    if ('%' in pre) pre = pre.replace("%", " por ciento ")
    if ('-' in pre || '\u2212' in pre) pre = pre.replace(ES_MINUS, " menos ")
    var folded = VoiceText.fold(pre)
    if (folded.isEmpty()) return emptyList()
    if (folded.any { it.code > 0x7F }) {
        folded = folded
            .replace('á', 'a')
            .replace('é', 'e')
            .replace('í', 'i')
            .replace('ó', 'o')
            .replace('ú', 'u')
            .replace('ü', 'u')
            .replace('ñ', 'n')
    }
    return folded.split(' ')
}

private fun esDigits(tokens: List<String>): List<String> {
    val out = ArrayList<String>(tokens.size)
    var i = 0
    while (i < tokens.size) {
        val t = tokens[i]
        val tens = ES_TENS[t]
        val unitIdx = if (tokens.getOrNull(i + 1) == "y") i + 2 else i + 1
        val unit = if (tens != null) tokens.getOrNull(unitIdx)?.let(ES_UNITS::get) else null
        if (tens != null && unit != null && unit > 0) {
            out.add((tens + unit).toString())
            i = unitIdx + 1
        } else {
            out.add(esSingleDigit(t, prev = out.lastOrNull()) ?: t)
            i++
        }
    }
    return out
}

private fun esSingleDigit(token: String, prev: String?): String? = when {
    token == "cien" || (token == "ciento" && prev != "por") -> "100"
    else -> (ES_TENS[token] ?: ES_TEENS[token] ?: ES_UNITS[token])?.toString()
}
