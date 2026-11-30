package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiLangNluTest {

    @Test
    fun `english dictionary loads with no conflicts and parses commands`() {
        val dict = VoiceDictionary.load(VoiceLangPack.EN)
        assertEquals(emptyList<String>(), dict.conflicts())

        assertEquals(
            ParseResult.Command("主驾打开100"),
            NluParser.parse("please open the driver's window", VoiceLanguage.EN),
        )
        assertEquals(
            ParseResult.Ask(VehicleQuestion.SOC),
            NluParser.parse("what is the battery level", VoiceLanguage.EN),
        )
    }

    @Test
    fun `spanish dictionary loads with no conflicts and parses commands`() {
        val dict = VoiceDictionary.load(VoiceLangPack.ES)
        assertEquals(emptyList<String>(), dict.conflicts())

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
            ParseResult.Command(listOf("主驾打开100", "天窗打开0")),
            NluParser.parse("abre la ventana del conductor y cierra el techo", VoiceLanguage.ES),
        )
        assertEquals(
            ParseResult.Ask(VehicleQuestion.SOC),
            NluParser.parse("cuál es la carga", VoiceLanguage.ES),
        )
        assertTrue(NluParser.parse("cierra el carro", VoiceLanguage.ES) is ParseResult.Command)
    }
}
