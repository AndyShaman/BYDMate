package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLanguageTest {

    @Test
    fun `entries codes match expected order`() {
        assertEquals(
            listOf("ru", "en", "es", "pl", "ro", "uk", "kk", "uz", "ar", "de", "tr"),
            VoiceLanguage.entries.map { it.code },
        )
    }

    @Test
    fun `fromCode resolves known codes and falls back to RU, PREF_KEY matches`() {
        assertEquals(VoiceLanguage.EN, VoiceLanguage.fromCode("en"))
        assertEquals(VoiceLanguage.ES, VoiceLanguage.fromCode("es"))
        assertEquals(VoiceLanguage.TR, VoiceLanguage.fromCode("tr"))
        assertEquals(VoiceLanguage.RU, VoiceLanguage.fromCode(null))
        assertEquals(VoiceLanguage.RU, VoiceLanguage.fromCode(""))
        assertEquals(VoiceLanguage.RU, VoiceLanguage.fromCode("xx"))
        assertEquals("voice_language", VoiceLanguage.PREF_KEY)
    }

    @Test
    fun `offline is true only for RU, EN, and ES`() {
        assertEquals(
            setOf(VoiceLanguage.RU, VoiceLanguage.EN, VoiceLanguage.ES),
            VoiceLanguage.entries.filter { it.offline }.toSet(),
        )
    }

    @Test
    fun `supertonicLang is null only for KK and UZ and equals code otherwise`() {
        val nullSupertonic = VoiceLanguage.entries.filter { it.supertonicLang == null }.toSet()
        assertEquals(setOf(VoiceLanguage.KK, VoiceLanguage.UZ), nullSupertonic)
        VoiceLanguage.entries
            .filter { it != VoiceLanguage.KK && it != VoiceLanguage.UZ }
            .forEach { lang ->
                assertEquals(lang.name, lang.code, lang.supertonicLang)
            }
    }

    @Test
    fun `all languages have non-blank labels and phrases and distinct nativeNames`() {
        VoiceLanguage.entries.forEach { lang ->
            assertTrue("${lang.name}.done", lang.done.isNotBlank())
            assertTrue("${lang.name}.failed", lang.failed.isNotBlank())
            assertTrue("${lang.name}.notUnderstood", lang.notUnderstood.isNotBlank())
            assertTrue("${lang.name}.testPhrase", lang.testPhrase.isNotBlank())
            assertTrue("${lang.name}.previewPhrase", lang.previewPhrase.isNotBlank())
            assertTrue("${lang.name}.nativeName", lang.nativeName.isNotBlank())
            assertTrue("${lang.name}.promptName", lang.promptName.isNotBlank())
        }
        assertEquals(
            VoiceLanguage.entries.size,
            VoiceLanguage.entries.map { it.nativeName }.distinct().size,
        )
    }

    @Test
    fun `RU and EN metadata and phrases match pinned strings`() {
        assertEquals("Готово", VoiceLanguage.RU.done)
        assertEquals("Не получилось", VoiceLanguage.RU.failed)
        assertEquals("Не понял", VoiceLanguage.RU.notUnderstood)
        assertEquals("Какой заряд батареи?", VoiceLanguage.RU.testPhrase)
        assertEquals(
            "Заряд батареи семьдесят два процента, запас хода около трёхсот десяти километров. Включаю подогрев руля.",
            VoiceLanguage.RU.previewPhrase,
        )
        assertEquals("Русский", VoiceLanguage.RU.nativeName)
        assertEquals("Russian", VoiceLanguage.RU.promptName)

        assertEquals("English", VoiceLanguage.EN.nativeName)
        assertEquals("English", VoiceLanguage.EN.promptName)

        assertEquals("es", VoiceLanguage.ES.code)
        assertEquals("Español", VoiceLanguage.ES.nativeName)
        assertEquals("Spanish", VoiceLanguage.ES.promptName)
        assertTrue(VoiceLanguage.ES.offline)
        assertEquals("es", VoiceLanguage.ES.supertonicLang)
        assertEquals("Listo", VoiceLanguage.ES.done)
        assertEquals("No funcionó", VoiceLanguage.ES.failed)
        assertEquals("No entendí", VoiceLanguage.ES.notUnderstood)
    }

    @Test
    fun `every language testPhrase including Arabic is a question`() {
        assertTrue(VoiceText.isQuestion(VoiceLanguage.AR.testPhrase))
        VoiceLanguage.entries.forEach { lang ->
            assertTrue("${lang.name}.testPhrase is not a question: ${lang.testPhrase}", VoiceText.isQuestion(lang.testPhrase))
        }
    }

    @Test
    fun `outcome maps canonical Russian keys for DE and RU and returns null for free text`() {
        assertEquals(VoiceLanguage.DE.done, VoiceLanguage.DE.outcome("Готово"))
        assertEquals(VoiceLanguage.DE.done, VoiceLanguage.DE.outcome("Выполняю"))
        assertEquals(VoiceLanguage.DE.failed, VoiceLanguage.DE.outcome("Не получилось"))
        assertEquals(VoiceLanguage.DE.failed, VoiceLanguage.DE.outcome("Ошибка"))
        assertEquals(VoiceLanguage.DE.notUnderstood, VoiceLanguage.DE.outcome("Не понял"))
        assertNull(VoiceLanguage.DE.outcome("Снаружи 5 градусов"))

        assertEquals("Готово", VoiceLanguage.RU.outcome("Готово"))
        assertEquals(VoiceLanguage.RU.done, VoiceLanguage.RU.outcome("Выполняю"))
        assertEquals(VoiceLanguage.RU.failed, VoiceLanguage.RU.outcome("Не получилось"))
        assertEquals(VoiceLanguage.RU.failed, VoiceLanguage.RU.outcome("Ошибка"))
        assertEquals(VoiceLanguage.RU.notUnderstood, VoiceLanguage.RU.outcome("Не понял"))
        assertNull(VoiceLanguage.RU.outcome("Снаружи 5 градусов"))
    }

    @Test
    fun `outcomePhrases returns persona phrases for Russian and language outcomes otherwise`() {
        assertEquals(
            AgentPersona.NAVIGATOR.phrases(TtsGender.MALE),
            VoiceLanguage.RU.outcomePhrases(AgentPersona.NAVIGATOR, TtsGender.MALE),
        )
        assertEquals(
            listOf(VoiceLanguage.DE.done, VoiceLanguage.DE.failed, VoiceLanguage.DE.notUnderstood),
            VoiceLanguage.DE.outcomePhrases(AgentPersona.SNARKY, TtsGender.FEMALE),
        )
    }
}
