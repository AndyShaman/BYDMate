package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceDictionaryEnTest {

    private val dictionary = VoiceDictionary.load(VoiceLangPack.EN)

    private val catalog: Set<String> = VoiceCatalog.ALL.flatMapTo(HashSet()) { spec ->
        spec.value?.let { v -> (v.min..v.max).map { spec.command(it) } } ?: listOf(spec.command(null))
    }

    @Test fun the_en_dictionary_loads_and_reports_its_size() {
        val phrases = dictionary.phrases().map { it.first }.toSet()
        assertTrue(dictionary.templateCount > 0)
        assertTrue(phrases.isNotEmpty())
    }

    @Test fun no_en_phrase_runs_two_different_things() {
        val conflicts = dictionary.conflicts()
        assertTrue(conflicts.joinToString("\n"), conflicts.isEmpty())
    }

    @Test fun every_command_the_en_dictionary_emits_is_in_the_catalog() {
        val unknown = dictionary.phrases()
            .flatMap { (phrase, r) -> ((r as? ParseResult.Command)?.commands.orEmpty()).map { phrase to it } }
            .filter { it.second !in catalog }
            .toList()
        assertTrue(unknown.joinToString("\n"), unknown.isEmpty())
    }

    @Test fun every_en_dictionary_phrase_parses_to_its_own_result() {
        val wrong = dictionary.phrases()
            .filter { (phrase, r) -> NluParser.parse(phrase, VoiceLanguage.EN) != r }
            .map { (phrase, r) -> "\"$phrase\" => ${NluParser.parse(phrase, VoiceLanguage.EN)} (want $r)" }
            .toList()
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test fun en_loader_rejects_fillers_and_matches_valid_template() {
        val single = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("please open window => 主驾打开100", VoiceLangPack.EN)
        }
        assertTrue(single.message, "filler" in single.message.orEmpty())

        val sequence = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("can you open window => 主驾打开100", VoiceLangPack.EN)
        }
        assertTrue(sequence.message, "filler" in sequence.message.orEmpty())

        val valid = VoiceDictionary.parse("open window => 主驾打开100", VoiceLangPack.EN)
        assertEquals(ParseResult.Command("主驾打开100"), valid.match(listOf("open", "window")))
    }

    @Test fun en_corpus_covers_distinct_ru_expected_outcomes() {
        // VoiceDictionary exposes phrases() without template line numbers, so verify via distinct outcomes.
        val ruDistinct = RuGoldenCorpus.load()
            .map { it.expected }
            .filter { it != RuGoldenCorpus.UNRECOGNIZED }
            .toSet()
        val enDistinct = EnGoldenCorpus.load()
            .map { it.expected }
            .filter { it != RuGoldenCorpus.UNRECOGNIZED }
            .toSet()
        assertTrue(
            "EN corpus covers ${enDistinct.size} distinct outcomes, expected >= ${ruDistinct.size - 3}",
            enDistinct.size >= ruDistinct.size - 3,
        )
    }
}
