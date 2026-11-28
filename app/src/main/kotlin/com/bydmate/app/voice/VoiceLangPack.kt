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
