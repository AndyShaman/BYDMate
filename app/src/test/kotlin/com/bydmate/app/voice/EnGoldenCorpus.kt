package com.bydmate.app.voice

/**
 * The English golden corpus (test resource voice/en_commands_golden.tsv): natural English driver
 * utterances paired with the same command vocabulary as [RuGoldenCorpus]. Pure.
 */
object EnGoldenCorpus {

    fun load(): List<RuGoldenCorpus.Row> {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream("voice/en_commands_golden.tsv"))
        return RuGoldenCorpus.parse(stream.bufferedReader(Charsets.UTF_8).readText())
    }

    fun actual(row: RuGoldenCorpus.Row): String =
        RuGoldenCorpus.render(NluParser.parse(row.utterance, VoiceLanguage.EN))

    // Copied from the English filler specification, never referenced from production, so a change
    // there cannot silently blind this oracle.
    private val SINGLE_FILLERS = setOf("please", "hey", "thanks", "okay", "ok", "the", "a", "an", "me", "just")
    private val FILLER_SEQUENCES = listOf(
        listOf("thank", "you"),
        listOf("can", "you"),
        listOf("could", "you"),
        listOf("would", "you"),
        listOf("will", "you"),
        listOf("i", "want", "to"),
        listOf("i", "would", "like", "to"),
        listOf("id", "like", "to"),
    )

    private val QUARTER_WORDS = setOf("quarter", "quarters")
    private val HALF_WORDS = setOf("half", "halfway")
    private val VENT_WORDS = setOf("little", "bit", "slightly", "crack", "slight")
    private val FULL_WORDS = setOf("fully", "full", "max", "maximum")

    internal fun dropOracleFillers(tokens: List<String>): List<String> {
        val out = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val seq = FILLER_SEQUENCES.firstOrNull { candidate ->
                i + candidate.size <= tokens.size &&
                    candidate.indices.all { offset -> tokens[i + offset] == candidate[offset] }
            }
            if (seq != null) {
                i += seq.size
                continue
            }
            if (tokens[i] !in SINGLE_FILLERS) {
                out.add(tokens[i])
            }
            i++
        }
        return out
    }

    /** The share the utterance itself names (e.g. "to 30 percent", "halfway", "all the way"),
     *  the smallest when it names several, or null. */
    fun spokenShare(utterance: String): Int? {
        val w = VoiceLangPack.EN.digits(dropOracleFillers(VoiceLangPack.EN.tokens(utterance)))
        return w.indices.mapNotNull { shareAt(w, it) }.minOrNull()
    }

    private fun numberShare(number: Int, prev: String?, next: String?): Int? = when {
        next in QUARTER_WORDS -> number * 25
        prev == "to" || prev == "by" || prev == "at" || next?.startsWith("percent") == true -> number
        else -> null
    }

    private fun shareAt(w: List<String>, i: Int): Int? {
        val t = w[i]
        val prev = w.getOrNull(i - 1)
        val next = w.getOrNull(i + 1)
        VoiceNormalizer.number(t)?.let { return numberShare(it, prev, next) }
        return when {
            t in QUARTER_WORDS -> 25.takeIf { prev == null || VoiceNormalizer.number(prev) == null }
            t == "third" -> 33
            t in HALF_WORDS -> 50
            t in VENT_WORDS -> 10
            t in FULL_WORDS -> 100
            t == "all" && next == "way" -> 100
            else -> null
        }
    }

    /** True when [actual] opens some aperture wider than the share [utterance] names. */
    fun opensWiderThanSpoken(utterance: String, actual: String): Boolean {
        val limit = spokenShare(utterance) ?: return false
        return RuGoldenCorpus.apertures(actual).values.any { it > limit }
    }
}
