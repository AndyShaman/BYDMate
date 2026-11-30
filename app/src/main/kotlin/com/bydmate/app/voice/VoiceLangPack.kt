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

        override fun split(words: List<String>): List<List<String>> = ruSplit(words)
    },
    EN(VoiceLanguage.EN, "voice/en_commands.txt", "close the sunroof") {
        override fun tokens(text: String): List<String> = enTokens(text)
        override fun digits(tokens: List<String>): List<String> = enDigits(tokens)
        override fun dropFillers(tokens: List<String>): List<String> = enDropFillers(tokens)
        override fun split(words: List<String>): List<List<String>> = enSplit(words)
    },
    ES(VoiceLanguage.ES, "voice/es_commands.txt", "cierra el techo") {
        override fun tokens(text: String): List<String> = esTokens(text)
        override fun digits(tokens: List<String>): List<String> = esDigits(tokens)
        override fun dropFillers(tokens: List<String>): List<String> = esDropFillers(tokens)
        override fun split(words: List<String>): List<List<String>> = esSplit(words)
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

private fun ruSplit(words: List<String>): List<List<String>> {
    val parts = mutableListOf(mutableListOf<String>())
    var i = 0
    while (i < words.size) {
        val also = words[i] == "а" && words.getOrNull(i + 1) == "также"
        if (words[i] == "и" || also) parts.add(mutableListOf()) else parts.last().add(words[i])
        i += if (also) 2 else 1
    }
    return parts
}

private fun enTokens(text: String): List<String> {
    val pre = text
        .replace(EN_DEGREE, " degrees ")
        .replace("%", " percent ")
        .replace("+", " plus ")
        .replace(EN_MINUS, " minus ")
        .replace(EN_AC, " ac ")
    return VoiceText.fold(pre).split(' ').filter { it.isNotEmpty() }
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

private fun enDropFillers(tokens: List<String>): List<String> {
    val out = ArrayList<String>(tokens.size)
    var i = 0
    while (i < tokens.size) {
        val seq = EN_FILLER_SEQUENCES.firstOrNull { matchesAt(tokens, i, it) }
        if (seq != null) {
            i += seq.size
        } else {
            if (tokens[i] !in EN_SINGLE_FILLERS) out.add(tokens[i])
            i++
        }
    }
    return out
}

private fun matchesAt(tokens: List<String>, start: Int, seq: List<String>): Boolean =
    start + seq.size <= tokens.size && seq.indices.all { tokens[start + it] == seq[it] }

private fun enSplit(words: List<String>): List<List<String>> {
    val parts = mutableListOf(mutableListOf<String>())
    var i = 0
    while (i < words.size) {
        if (words[i] == "and") {
            parts.add(mutableListOf())
            val next = words.getOrNull(i + 1)
            i += if (next == "also" || next == "then") 2 else 1
        } else {
            parts.last().add(words[i])
            i++
        }
    }
    return parts
}

private val ES_UNITS: Map<String, Int> = mapOf(
    "cero" to 0, "uno" to 1, "una" to 1, "un" to 1, "dos" to 2, "tres" to 3,
    "cuatro" to 4, "cinco" to 5, "seis" to 6, "siete" to 7, "ocho" to 8, "nueve" to 9,
)
private val ES_TEENS: Map<String, Int> = mapOf(
    "diez" to 10, "once" to 11, "doce" to 12, "trece" to 13, "catorce" to 14,
    "quince" to 15, "dieciseis" to 16, "diecisiete" to 17, "dieciocho" to 18, "diecinueve" to 19,
    "veinte" to 20, "veintiuno" to 21, "veintidos" to 22, "veintitres" to 23,
    "veinticuatro" to 24, "veinticinco" to 25, "veintiseis" to 26,
    "veintisiete" to 27, "veintiocho" to 28, "veintinueve" to 29,
)
private val ES_TENS: Map<String, Int> = mapOf(
    "treinta" to 30, "cuarenta" to 40, "cincuenta" to 50,
    "sesenta" to 60, "setenta" to 70, "ochenta" to 80, "noventa" to 90,
)
private val ES_SINGLE_FILLERS: Set<String> = setOf("oye", "hola", "gracias", "quiero")
private val ES_FILLER_SEQUENCES: List<List<String>> = listOf(listOf("por", "favor"))

private fun esTokens(text: String): List<String> {
    val pre = text
        .replace(EN_DEGREE, " grados ")
        .replace("%", " por ciento ")
        .replace('á', 'a').replace('Á', 'a')
        .replace('é', 'e').replace('É', 'e')
        .replace('í', 'i').replace('Í', 'i')
        .replace('ó', 'o').replace('Ó', 'o')
        .replace('ú', 'u').replace('Ú', 'u')
        .replace('ü', 'u').replace('Ü', 'u')
        .replace('ñ', 'n').replace('Ñ', 'n')
    return VoiceText.fold(pre).split(' ').filter { it.isNotEmpty() }
}

private fun esDigits(tokens: List<String>): List<String> {
    val out = ArrayList<String>(tokens.size)
    var i = 0
    while (i < tokens.size) {
        val t = tokens[i]
        val tens = ES_TENS[t]
        val hasY = tokens.getOrNull(i + 1) == "y"
        val unitIdx = if (hasY) i + 2 else i + 1
        val unit = tokens.getOrNull(unitIdx)?.let { ES_UNITS[it] }
        when {
            tens != null && unit != null && unit > 0 -> {
                out.add((tens + unit).toString())
                i = unitIdx
            }
            tens != null -> out.add(tens.toString())
            t == "cien" || t == "ciento" -> out.add("100")
            else -> out.add(((ES_TEENS[t] ?: ES_UNITS[t])?.toString()) ?: t)
        }
        i++
    }
    return out
}

private fun esDropFillers(tokens: List<String>): List<String> {
    val out = ArrayList<String>(tokens.size)
    var i = 0
    while (i < tokens.size) {
        val seq = ES_FILLER_SEQUENCES.firstOrNull { matchesAt(tokens, i, it) }
        if (seq != null) {
            i += seq.size
        } else {
            if (tokens[i] !in ES_SINGLE_FILLERS) out.add(tokens[i])
            i++
        }
    }
    return out
}

private fun esSplit(words: List<String>): List<List<String>> {
    val parts = mutableListOf(mutableListOf<String>())
    var i = 0
    while (i < words.size) {
        if (words[i] == "y") {
            parts.add(mutableListOf())
            i += if (words.getOrNull(i + 1) == "tambien") 2 else 1
        } else {
            parts.last().add(words[i])
            i++
        }
    }
    return parts
}
