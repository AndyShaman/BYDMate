package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Offline wiper service position commands (#527): raise («подними дворники») / park («опусти дворники»). */
class NluParserWiperServiceTest {

    @Test fun `voice catalog defines wiper service open and close entries`() {
        val openSpec = VoiceCatalog.ALL.singleOrNull {
            it.device == DeviceSlot.WIPER_SERVICE && it.action == ActionSlot.OPEN
        }
        assertNotNull("missing WIPER_SERVICE OPEN spec", openSpec)
        assertEquals("雨刮维修模式", openSpec!!.command(null))

        val closeSpec = VoiceCatalog.ALL.singleOrNull {
            it.device == DeviceSlot.WIPER_SERVICE && it.action == ActionSlot.CLOSE
        }
        assertNotNull("missing WIPER_SERVICE CLOSE spec", closeSpec)
        assertEquals("退出雨刮维修模式", closeSpec!!.command(null))
    }

    @Test fun `russian wiper service phrases parse to wiper service commands`() {
        val raisePhrases = listOf(
            "подними дворники",
            "подними дворники в сервисное положение",
            "включи сервисный режим дворников",
        )
        for (phrase in raisePhrases) {
            assertEquals(phrase, ParseResult.Command("雨刮维修模式"), NluParser.parse(phrase, VoiceLanguage.RU))
        }

        val parkPhrases = listOf(
            "опусти дворники",
            "верни дворники на место",
            "выключи сервисный режим дворников",
        )
        for (phrase in parkPhrases) {
            assertEquals(phrase, ParseResult.Command("退出雨刮维修模式"), NluParser.parse(phrase, VoiceLanguage.RU))
        }
    }

    @Test fun `english wiper service phrases parse to wiper service commands`() {
        for (phrase in listOf("raise wipers", "put wipers into service position")) {
            assertEquals(phrase, ParseResult.Command("雨刮维修模式"), NluParser.parse(phrase, VoiceLanguage.EN))
        }
        for (phrase in listOf("park wipers", "lower wipers")) {
            assertEquals(phrase, ParseResult.Command("退出雨刮维修模式"), NluParser.parse(phrase, VoiceLanguage.EN))
        }
    }

    @Test fun `spanish wiper service phrases parse to wiper service commands`() {
        val raisePhrases = listOf(
            "sube los limpiaparabrisas",
            "pon los limpiaparabrisas en posicion de servicio",
            "activa el modo de servicio del limpiaparabrisas",
        )
        for (phrase in raisePhrases) {
            assertEquals(phrase, ParseResult.Command("雨刮维修模式"), NluParser.parse(phrase, VoiceLanguage.ES))
        }

        val parkPhrases = listOf(
            "baja los limpiaparabrisas",
            "desactiva el modo de servicio del limpiaparabrisas",
        )
        for (phrase in parkPhrases) {
            assertEquals(phrase, ParseResult.Command("退出雨刮维修模式"), NluParser.parse(phrase, VoiceLanguage.ES))
        }
    }
}
