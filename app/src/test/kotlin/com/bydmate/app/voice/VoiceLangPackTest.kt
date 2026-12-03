package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceLangPackTest {

    @Test fun of_resolves_ru_en_es_only_and_exposes_resources() {
        assertEquals(VoiceLangPack.RU, VoiceLangPack.of(VoiceLanguage.RU))
        assertEquals(VoiceLangPack.EN, VoiceLangPack.of(VoiceLanguage.EN))
        assertEquals(VoiceLangPack.ES, VoiceLangPack.of(VoiceLanguage.ES))
        assertEquals(VoiceLanguage.RU, VoiceLangPack.RU.language)
        assertEquals(VoiceLanguage.EN, VoiceLangPack.EN.language)
        assertEquals(VoiceLanguage.ES, VoiceLangPack.ES.language)
        assertEquals("voice/ru_commands.txt", VoiceLangPack.RU.resource)
        assertEquals("voice/en_commands.txt", VoiceLangPack.EN.resource)
        assertEquals("voice/es_commands.txt", VoiceLangPack.ES.resource)

        for (lang in VoiceLanguage.entries) {
            if (lang != VoiceLanguage.RU && lang != VoiceLanguage.EN && lang != VoiceLanguage.ES) {
                assertNull("expected null pack for $lang", VoiceLangPack.of(lang))
            }
        }
    }

    @Test fun ru_matches_legacy_russian_words_and_split() {
        val sample = "Пожалуйста, открой окно на двадцать пять процентов"
        val expected = listOf("открой", "окно", "на", "25", "процентов")
        assertEquals(expected, VoiceLangPack.RU.words(sample))
        assertEquals(VoiceDictionary.words(sample), VoiceLangPack.RU.words(sample))

        assertEquals(
            listOf(listOf("открой", "окно"), listOf("закрой", "люк")),
            VoiceLangPack.RU.split(VoiceLangPack.RU.words("открой окно и закрой люк")),
        )
        assertEquals(
            listOf(listOf("открой", "окно"), listOf("закрой", "люк")),
            VoiceLangPack.RU.split(VoiceLangPack.RU.words("открой окно а также закрой люк")),
        )
    }

    @Test fun en_tokens_normalize_v4_punctuation_units_signs_and_ac() {
        assertEquals(listOf("open", "the", "window", "please"), VoiceLangPack.EN.tokens("Open the window, please."))
        assertEquals(listOf("set", "22", "degrees"), VoiceLangPack.EN.tokens("Set 22°C"))
        assertEquals(listOf("22", "degrees"), VoiceLangPack.EN.tokens("22°"))
        assertEquals(listOf("22", "degrees"), VoiceLangPack.EN.tokens("22 °C"))
        assertEquals(listOf("22", "degrees"), VoiceLangPack.EN.tokens("22°c"))
        assertEquals(listOf("50", "percent"), VoiceLangPack.EN.tokens("50%"))
        assertEquals(listOf("plus", "1", "degree"), VoiceLangPack.EN.tokens("+1 degree"))
        assertEquals(listOf("minus", "1", "degree"), VoiceLangPack.EN.tokens("-1 degree"))
        assertEquals(listOf("minus", "2"), VoiceLangPack.EN.tokens("−2"))
        assertEquals(listOf("twenty", "two"), VoiceLangPack.EN.tokens("twenty-two"))
        assertEquals(listOf("whats", "the", "range"), VoiceLangPack.EN.tokens("What's the range?"))
        assertEquals(listOf("turn", "on", "the", "ac"), VoiceLangPack.EN.tokens("Turn on the A/C"))
        assertEquals(listOf("ac"), VoiceLangPack.EN.tokens("a / c"))
        assertEquals(listOf("ac"), VoiceLangPack.EN.tokens("AC"))
    }

    @Test fun en_digits_convert_english_number_words_and_keep_others() {
        fun d(text: String) = VoiceLangPack.EN.digits(VoiceLangPack.EN.tokens(text))

        assertEquals(listOf("0"), d("zero"))
        assertEquals(listOf("5"), d("five"))
        assertEquals(listOf("19"), d("nineteen"))
        assertEquals(listOf("20"), d("twenty"))
        assertEquals(listOf("22"), d("twenty two"))
        assertEquals(listOf("99"), d("ninety nine"))
        assertEquals(listOf("100"), d("one hundred"))
        assertEquals(listOf("100"), d("hundred"))
        assertEquals(listOf("35", "percent"), d("thirty five percent"))
        assertEquals(listOf("22"), d("22"))
        assertEquals(listOf("open", "window"), d("open window"))
    }

    @Test fun en_fillers_drop_single_words_and_sequences_only_as_a_whole() {
        assertEquals(
            listOf("open", "window"),
            VoiceLangPack.EN.words("Hey, could you please open the window?"),
        )
        assertEquals(
            listOf("close", "sunroof"),
            VoiceLangPack.EN.words("I want to close the sunroof, thanks"),
        )
        assertEquals(
            listOf("open", "window", "little"),
            VoiceLangPack.EN.words("I'd like to open the window a little"),
        )
        assertEquals(emptyList<String>(), VoiceLangPack.EN.words("thank you"))
        assertEquals(
            listOf("you", "can", "open", "window"),
            VoiceLangPack.EN.words("you can open the window"),
        )
        assertEquals(
            listOf("open", "window", "100", "percent"),
            VoiceLangPack.EN.words("open the window a hundred percent"),
        )
        assertEquals(
            listOf("open", "window"),
            VoiceLangPack.EN.dropFillers(listOf("okay", "ok", "can", "you", "open", "an", "window", "just", "me")),
        )
        assertEquals(
            listOf("open", "sunroof"),
            VoiceLangPack.EN.words("Would you, will you, I would like to open the sunroof"),
        )
        assertEquals(
            listOf("want", "to", "thank"),
            VoiceLangPack.EN.dropFillers(listOf("want", "to", "thank")),
        )
    }

    @Test fun en_split_breaks_on_and_and_also_and_then() {
        val expected = listOf(listOf("open", "window"), listOf("close", "sunroof"))
        assertEquals(expected, VoiceLangPack.EN.split(VoiceLangPack.EN.words("open window and close sunroof")))
        assertEquals(expected, VoiceLangPack.EN.split(VoiceLangPack.EN.words("open window and also close sunroof")))
        assertEquals(expected, VoiceLangPack.EN.split(VoiceLangPack.EN.words("open window and then close sunroof")))
    }

    @Test fun es_words_and_split_handle_accents_fillers_numbers_and_compounds() {
        assertEquals(
            listOf("abre", "la", "ventana", "a", "25", "por", "ciento"),
            VoiceLangPack.ES.words("Por favor, abre la ventana a veinticinco por ciento"),
        )
        assertEquals(
            listOf("pon", "la", "temperatura", "en", "32", "grados"),
            VoiceLangPack.ES.words("Oye, pon la temperatura en treinta y dos grados"),
        )
        assertEquals(
            listOf(listOf("abre", "la", "ventana"), listOf("cierra", "el", "techo")),
            VoiceLangPack.ES.split(VoiceLangPack.ES.words("abre la ventana y cierra el techo")),
        )
    }
}
