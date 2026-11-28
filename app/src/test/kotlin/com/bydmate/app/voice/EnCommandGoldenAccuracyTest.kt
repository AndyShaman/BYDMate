package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every row of the English golden corpus: danger rows and spoken shares never open any window
 * or the sunroof wider than asked, and accuracy matches the English command table.
 */
class EnCommandGoldenAccuracyTest {

    private val minOverallAccuracy = 1.0

    @Test fun never_opens_more_than_asked() {
        val rows = EnGoldenCorpus.load()
        assertTrue("corpus has only ${rows.size} rows", rows.size >= 350)
        val failures = mutableListOf<String>()
        rows.forEach { row ->
            val actual = EnGoldenCorpus.actual(row)
            if (row.danger && RuGoldenCorpus.doesMoreThanExpected(row.expected, actual)) {
                failures += "\"${row.utterance}\" => $actual opens more than ${row.expected}"
            }
            if (EnGoldenCorpus.opensWiderThanSpoken(row.utterance, actual)) {
                failures += "\"${row.utterance}\" => $actual opens wider than it says"
            }
        }
        assertTrue("${failures.size} failing rows:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    @Test fun corpus_is_big_and_covers_every_category() {
        val rows = EnGoldenCorpus.load()
        assertTrue("corpus has only ${rows.size} rows", rows.size >= 350)
        val categories = rows.map { it.category }.toSet()
        assertTrue(
            categories.containsAll(
                listOf(
                    "windows", "sunroof", "seats", "climate", "fan",
                    "mirrors", "steering heat", "locks", "media", "misc",
                ),
            ),
        )
    }

    @Test fun no_duplicate_utterance_with_different_expected() {
        val seen = HashMap<List<String>, Pair<String, String>>()
        val collisions = mutableListOf<String>()
        EnGoldenCorpus.load().forEach { row ->
            val key = VoiceLangPack.EN.words(row.utterance)
            val prev = seen.putIfAbsent(key, row.utterance to row.expected)
            if (prev != null && prev.second != row.expected) {
                collisions += "\"${row.utterance}\" (${row.expected}) collides on $key with \"${prev.first}\" (${prev.second})"
            }
        }
        assertTrue(collisions.joinToString("\n"), collisions.isEmpty())
    }

    @Test fun overall_accuracy_does_not_regress() {
        val rows = EnGoldenCorpus.load()
        val scores = RuGoldenCorpus.score(rows, EnGoldenCorpus::actual)
        scores.forEach {
            println("[en-golden] %-14s %3d/%3d %.1f%%".format(it.category, it.correct, it.total, it.accuracy * 100))
        }
        val misses = rows.filter { EnGoldenCorpus.actual(it) != it.expected }
            .joinToString("\n") { "\"${it.utterance}\" => ${EnGoldenCorpus.actual(it)} (want ${it.expected})" }
        val overall = scores.last()
        assertTrue("accuracy ${overall.accuracy} < $minOverallAccuracy\n$misses", overall.accuracy >= minOverallAccuracy)
    }

    @Test fun spoken_share_oracle_reads_english_shares() {
        assertEquals(50, EnGoldenCorpus.spokenShare("open the window halfway"))
        assertEquals(30, EnGoldenCorpus.spokenShare("open the window to thirty percent"))
        assertEquals(10, EnGoldenCorpus.spokenShare("open the window a little"))
        assertEquals(100, EnGoldenCorpus.spokenShare("open the sunroof all the way"))
    }

    @Test fun every_row_naming_a_share_is_read_by_the_oracle() {
        val shareWords = setOf(
            "halfway", "half", "quarter", "quarters", "third",
            "little", "bit", "slightly", "crack", "slight",
            "fully", "full", "max", "maximum",
        )
        val blind = EnGoldenCorpus.load().filter { row ->
            val w = VoiceLangPack.EN.digits(EnGoldenCorpus.dropOracleFillers(VoiceLangPack.EN.tokens(row.utterance)))
            val hasShareWord = w.any { it in shareWords }
            val hasPercentNumber = w.indices.any { i ->
                i > 0 && w[i].startsWith("percent") && VoiceNormalizer.number(w[i - 1]) != null
            }
            val hasAllTheWay = w.indices.any { i -> i + 1 < w.size && w[i] == "all" && w[i + 1] == "way" }
            (hasShareWord || hasPercentNumber || hasAllTheWay) && EnGoldenCorpus.spokenShare(row.utterance) == null
        }
        assertTrue(blind.joinToString("\n") { it.utterance }, blind.isEmpty())
    }
}
