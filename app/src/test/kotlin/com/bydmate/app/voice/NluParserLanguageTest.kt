package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NluParserLanguageTest {

    @Test fun ru_and_en_are_isolated_from_each_other() {
        assertEquals(ParseResult.Command("天窗打开0"), NluParser.parse("закрой люк", VoiceLanguage.RU))
        assertEquals(NluParser.parse("закрой люк"), NluParser.parse("закрой люк", VoiceLanguage.RU))
        assertEquals(ParseResult.Command("天窗打开0"), NluParser.parse("close the sunroof", VoiceLanguage.EN))
        assertEquals(ParseResult.Command("天窗打开0"), NluParser.parse("cierra el techo", VoiceLanguage.ES))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("close the sunroof", VoiceLanguage.RU))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("закрой люк", VoiceLanguage.EN))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("cierra el techo", VoiceLanguage.RU))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("cierra el techo", VoiceLanguage.EN))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("закрой люк", VoiceLanguage.ES))
        assertEquals(ParseResult.Unrecognized, NluParser.parse("close the sunroof", VoiceLanguage.ES))
    }

    @Test fun online_only_languages_return_unrecognized_and_warm_up_safely() {
        val onlineOnly = listOf(
            VoiceLanguage.PL,
            VoiceLanguage.RO,
            VoiceLanguage.UK,
            VoiceLanguage.KK,
            VoiceLanguage.UZ,
            VoiceLanguage.AR,
            VoiceLanguage.DE,
            VoiceLanguage.TR,
        )
        assertEquals(
            VoiceLanguage.entries.toSet() - setOf(VoiceLanguage.RU, VoiceLanguage.EN, VoiceLanguage.ES),
            onlineOnly.toSet(),
        )

        for (lang in onlineOnly) {
            NluParser.warmUp(lang)
            assertEquals("RU phrase on $lang", ParseResult.Unrecognized, NluParser.parse("закрой люк", lang))
            assertEquals("EN phrase on $lang", ParseResult.Unrecognized, NluParser.parse("close the sunroof", lang))
            assertEquals("empty phrase on $lang", ParseResult.Unrecognized, NluParser.parse("", lang))
        }
    }

    @Test fun en_compounds_and_v4_forms_match_expectations() {
        val openDriver = NluParser.parse("open the driver's window", VoiceLanguage.EN) as ParseResult.Command
        val closeRoof = NluParser.parse("close the sunroof", VoiceLanguage.EN) as ParseResult.Command
        val expectedCompound = ParseResult.Command(openDriver.commands + closeRoof.commands)
        assertEquals(2, expectedCompound.commands.size)

        for (joiner in listOf("and", "and also", "and then")) {
            assertEquals(
                expectedCompound,
                NluParser.parse("open the driver's window $joiner close the sunroof", VoiceLanguage.EN),
            )
        }

        assertEquals(ParseResult.Unrecognized, NluParser.parse("open the window and", VoiceLanguage.EN))
        assertEquals(
            NluParser.parse("close the sunroof", VoiceLanguage.EN),
            NluParser.parse("Close the sunroof.", VoiceLanguage.EN),
        )

        val tempDigits = NluParser.parse("Set the temperature to 22°C.", VoiceLanguage.EN)
        val tempWords = NluParser.parse("set the temperature to twenty two degrees", VoiceLanguage.EN)
        assertTrue(tempDigits is ParseResult.Command)
        assertEquals(tempDigits, tempWords)
        assertEquals(NluParser.parse("поставь температуру двадцать два", VoiceLanguage.RU), tempDigits)
    }
}
