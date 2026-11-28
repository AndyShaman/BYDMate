package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTextTest {

    @Test
    fun `fold lowercases and strips Russian punctuation`() {
        assertEquals("открой окно пожалуйста", VoiceText.fold("Открой ОКНО, пожалуйста!"))
    }

    @Test
    fun `fold turns yo into ie, keeps short i, and collapses spaces`() {
        assertEquals("елка и йод", VoiceText.fold("Ёлка  и   йод"))
    }

    @Test
    fun `fold removes Russian stress mark without splitting word`() {
        assertEquals("замок", VoiceText.fold("за\u0301мок"))
    }

    @Test
    fun `fold handles Turkish dotted and dotless I`() {
        assertEquals("iptal", VoiceText.fold("İPTAL"))
        assertEquals("iç", VoiceText.fold("İç"))
        assertEquals("işik", VoiceText.fold("IŞIK"))
        assertEquals("işik", VoiceText.fold("ışık"))
        assertEquals("işik", VoiceText.fold("Işık"))
    }

    @Test
    fun `fold deletes apostrophes across languages`() {
        assertEquals("on", VoiceText.fold("oʻn"))
        assertEquals("on", VoiceText.fold("o'n"))
        assertEquals("on", VoiceText.fold("o‘n"))
        assertEquals("on", VoiceText.fold("oʼn"))
        assertEquals("on", VoiceText.fold("o’n"))
        assertEquals("мясо", VoiceText.fold("м’ясо"))
        assertEquals("мясо", VoiceText.fold("м'ясо"))
        assertEquals("dont", VoiceText.fold("Don't"))
    }

    @Test
    fun `fold normalizes Arabic harakat, alef variants, and alef maksura`() {
        assertEquals("اغلق النافذة", VoiceText.fold("أَغْلِقِ النَّافِذَةَ"))
        assertEquals("اغلق النافذة", VoiceText.fold("اغلق النافذة"))
        assertEquals("الي", VoiceText.fold("إلى"))
    }

    @Test
    fun `fold converts Eastern and Extended Arabic digits to ASCII`() {
        assertEquals("22 درجة", VoiceText.fold("٢٢ درجة"))
        assertEquals("22", VoiceText.fold("۲۲"))
        assertEquals("ustaw 22", VoiceText.fold("Ustaw 22"))
    }

    @Test
    fun `fold folds Romanian comma-below to cedilla, keeps Turkish cedilla and other Latin diacritics`() {
        assertEquals("\u015Fi", VoiceText.fold("\u0218i"))
        assertEquals("\u015Fi", VoiceText.fold("\u0219i"))
        assertEquals("\u015Fi", VoiceText.fold("\u015Ei"))
        assertEquals("\u0163ara", VoiceText.fold("\u021Bara"))
        assertEquals("\u015Fof\u00F6r", VoiceText.fold("\u015Eof\u00F6r"))
        assertEquals("închide geamul", VoiceText.fold("Închide geamul"))
    }

    @Test
    fun `fold preserves German eszett`() {
        assertEquals("schließe das fenster", VoiceText.fold("Schließe das Fenster."))
    }

    @Test
    fun `fold turns punctuation-only input into empty string`() {
        assertEquals("", VoiceText.fold("?!… ؟ ،"))
    }

    @Test
    fun `isQuestion recognizes ASCII and Arabic question marks with trailing space`() {
        assertTrue(VoiceText.isQuestion("Какое окно?"))
        assertTrue(VoiceText.isQuestion("هل أفتح النافذة؟ "))
        assertFalse(VoiceText.isQuestion("Готово."))
        assertFalse(VoiceText.isQuestion(""))
    }

    @Test
    fun `fold matches legacy Russian token split across entire RuGoldenCorpus`() {
        val nonWord = Regex("[^\\p{L}\\p{Nd} ]")
        val whitespace = Regex("\\s+")
        fun legacySplit(u: String): List<String> = u.lowercase()
            .replace('ё', 'е')
            .replace(nonWord, " ")
            .split(whitespace)
            .filter { it.isNotBlank() }

        for (row in RuGoldenCorpus.load()) {
            val u = row.utterance
            val folded = VoiceText.fold(u).split(" ").filter { it.isNotEmpty() }
            val legacy = legacySplit(u)
            assertEquals("Differs on utterance: \"$u\"", legacy, folded)
        }
    }
}
