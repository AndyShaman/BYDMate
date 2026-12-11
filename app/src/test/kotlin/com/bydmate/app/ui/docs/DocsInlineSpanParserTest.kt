package com.bydmate.app.ui.docs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DocsInlineSpanParserTest {

    @Test
    fun `empty string returns empty list`() {
        assertEquals(emptyList<DocsInlineSpan>(), DocsInlineSpanParser.parse(""))
    }

    @Test
    fun `plain text without markers returns single Plain span`() {
        assertEquals(
            listOf(DocsInlineSpan.Plain("Обычный текст 123")),
            DocsInlineSpanParser.parse("Обычный текст 123"),
        )
    }

    @Test
    fun `parses bold code and anchor link tokens in order`() {
        val input = "Включите **Проекцию** через `adb shell` и см. [раздел](#hud)."

        val expected = listOf(
            DocsInlineSpan.Plain("Включите "),
            DocsInlineSpan.Bold("Проекцию"),
            DocsInlineSpan.Plain(" через "),
            DocsInlineSpan.Code("adb shell"),
            DocsInlineSpan.Plain(" и см. "),
            DocsInlineSpan.AnchorLink(label = "раздел", anchor = "hud"),
            DocsInlineSpan.Plain("."),
        )

        assertEquals(expected, DocsInlineSpanParser.parse(input))
    }

    @Test
    fun `handles Russian Cyrillic and mixed UTF-8 tokens cleanly`() {
        val input = "**BYD 豹3**: `SOC 85%` → [Тарифы](#тарифы-и-стоимость)"

        val expected = listOf(
            DocsInlineSpan.Bold("BYD 豹3"),
            DocsInlineSpan.Plain(": "),
            DocsInlineSpan.Code("SOC 85%"),
            DocsInlineSpan.Plain(" → "),
            DocsInlineSpan.AnchorLink(label = "Тарифы", anchor = "тарифы-и-стоимость"),
        )

        assertEquals(expected, DocsInlineSpanParser.parse(input))
    }

    @Test
    fun `unclosed markers remain Plain text without dropping content`() {
        val samples = listOf(
            "Начало **без закрытия",
            "Команда `без закрытия",
            "Ссылка [незакрытая](#якорь",
        )

        samples.forEach { input ->
            val spans = DocsInlineSpanParser.parse(input)
            assertTrue("Expected all spans to be Plain for: $input", spans.all { it is DocsInlineSpan.Plain })
            val joined = spans.joinToString("") { (it as DocsInlineSpan.Plain).text }
            assertEquals(input, joined)
        }
    }

    @Test
    fun `external URLs and non-anchor links never produce AnchorLink`() {
        val input = "См. [Site](https://example.com), [HTTP](http://example.org/docs) и [Guide](README.md)."
        val spans = DocsInlineSpanParser.parse(input)

        assertTrue("External/non-anchor URL must not produce AnchorLink", spans.none { it is DocsInlineSpan.AnchorLink })
        assertTrue("Expected Plain spans only, got $spans", spans.all { it is DocsInlineSpan.Plain })

        val plainText = spans.joinToString("") { (it as DocsInlineSpan.Plain).text }
        assertTrue(plainText.contains("Site"))
        assertTrue(plainText.contains("HTTP"))
        assertTrue(plainText.contains("Guide"))
    }
}
