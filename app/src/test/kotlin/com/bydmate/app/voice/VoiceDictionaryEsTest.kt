package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceDictionaryEsTest {

    private val dictionary = VoiceDictionary.load(VoiceLangPack.ES)

    private val catalog: Set<String> = VoiceCatalog.ALL.flatMapTo(HashSet()) { spec ->
        spec.value?.let { v -> (v.min..v.max).map { spec.command(it) } } ?: listOf(spec.command(null))
    }

    @Test fun the_es_dictionary_loads_and_reports_its_size() {
        val phrases = dictionary.phrases().map { it.first }.toSet()
        assertTrue(dictionary.templateCount > 0)
        assertTrue(phrases.isNotEmpty())
    }

    @Test fun no_es_phrase_runs_two_different_things() {
        val conflicts = dictionary.conflicts()
        assertTrue(conflicts.joinToString("\n"), conflicts.isEmpty())
    }

    @Test fun every_command_the_es_dictionary_emits_is_in_the_catalog() {
        val unknown = dictionary.phrases()
            .flatMap { (phrase, r) -> ((r as? ParseResult.Command)?.commands.orEmpty()).map { phrase to it } }
            .filter { it.second !in catalog }
            .toList()
        assertTrue(unknown.joinToString("\n"), unknown.isEmpty())
    }

    @Test fun every_es_dictionary_phrase_parses_to_its_own_result() {
        val wrong = dictionary.phrases()
            .filter { (phrase, r) -> NluParser.parse(phrase, VoiceLanguage.ES) != r }
            .map { (phrase, r) -> "\"$phrase\" => ${NluParser.parse(phrase, VoiceLanguage.ES)} (want $r)" }
            .toList()
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test fun es_loader_rejects_fillers_and_matches_valid_template() {
        val single = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("oye abre ventana => 主驾打开100", VoiceLangPack.ES)
        }
        assertTrue(single.message, "filler" in single.message.orEmpty())

        val sequence = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("por favor abre ventana => 主驾打开100", VoiceLangPack.ES)
        }
        assertTrue(sequence.message, "filler" in sequence.message.orEmpty())

        val valid = VoiceDictionary.parse("abre ventana => 主驾打开100", VoiceLangPack.ES)
        assertEquals(ParseResult.Command("主驾打开100"), valid.match(listOf("abre", "ventana")))
    }

    @Test fun es_parser_handles_accents_number_words_compounds_and_all_five_vehicle_questions() {
        assertEquals(
            ParseResult.Command("主驾打开100"),
            NluParser.parse("por favor abre la ventana del conductor", VoiceLanguage.ES),
        )
        assertEquals(
            ParseResult.Command("副驾打开100"),
            NluParser.parse("abre la ventana del copiloto", VoiceLanguage.ES),
        )
        assertEquals(
            ParseResult.Command("设置温度25"),
            NluParser.parse("pon la temperatura en veinticinco grados", VoiceLanguage.ES),
        )
        assertEquals(
            ParseResult.Command("设置温度23"),
            NluParser.parse("pon la temperatura en 23 grados", VoiceLanguage.ES),
        )
        assertEquals(
            ParseResult.Command("设置温度32"),
            NluParser.parse("pon la temperatura en treinta y dos grados", VoiceLanguage.ES),
        )
        assertEquals(
            ParseResult.Command(listOf("主驾打开100", "天窗打开0")),
            NluParser.parse("abre la ventana del conductor y cierra el techo", VoiceLanguage.ES),
        )
        assertEquals(
            ParseResult.Ask(VehicleQuestion.SOC),
            NluParser.parse("cuál es la carga", VoiceLanguage.ES),
        )
        assertEquals(
            ParseResult.Command("车门上锁"),
            NluParser.parse("cierra el carro", VoiceLanguage.ES),
        )

        val asked = dictionary.phrases().mapNotNull { (it.second as? ParseResult.Ask)?.question }.toSet()
        assertEquals(VehicleQuestion.entries.toSet(), asked)
    }

    @Test fun `negative volume and temperature numbers are not parsed as positive values`() {
        assertEquals(ParseResult.Unrecognized, NluParser.parse("pon el volumen a -20", VoiceLanguage.ES))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("pon el volumen a - 20", VoiceLanguage.ES))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("pon la temperatura a -20", VoiceLanguage.ES))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("pon la temperatura a - 20", VoiceLanguage.ES))
        assertEquals(ParseResult.Volume("20"), NluParser.parse("pon el volumen a +20", VoiceLanguage.ES))
    }
}
