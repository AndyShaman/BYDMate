package com.bydmate.app.ui.docs

/** Inline Markdown token rendered inside bundled changelog and user guide text. */
sealed interface DocsInlineSpan {
    data class Plain(val text: String) : DocsInlineSpan
    data class Bold(val text: String) : DocsInlineSpan
    data class Code(val text: String) : DocsInlineSpan
    data class AnchorLink(val label: String, val anchor: String) : DocsInlineSpan
}

/**
 * Pure left-to-right parser for inline `**bold**`, `` `code` ``, and `[label](#anchor)` spans.
 * Unclosed markers remain literal [DocsInlineSpan.Plain] text without dropping characters;
 * non-anchor markdown links emit their label as [DocsInlineSpan.Plain].
 */
object DocsInlineSpanParser {

    private data class TokenMatch(
        val span: DocsInlineSpan?,
        val plainAppend: String?,
        val nextIndex: Int,
    )

    fun parse(text: String): List<DocsInlineSpan> {
        if (text.isEmpty()) return emptyList()

        val result = mutableListOf<DocsInlineSpan>()
        val plain = StringBuilder()
        var index = 0

        while (index < text.length) {
            val match = matchTokenAt(text, index)
            if (match == null) {
                plain.append(text[index])
                index++
                continue
            }
            if (match.plainAppend != null) {
                plain.append(match.plainAppend)
            } else if (match.span != null) {
                flushPlain(plain, result)
                result.add(match.span)
            }
            index = match.nextIndex
        }

        flushPlain(plain, result)
        return result
    }

    private fun matchTokenAt(text: String, index: Int): TokenMatch? = when {
        text.startsWith("**", index) -> matchBold(text, index)
        text[index] == '`' -> matchCode(text, index)
        text[index] == '[' -> matchLink(text, index)
        else -> null
    }

    private fun matchBold(text: String, start: Int): TokenMatch? {
        val close = text.indexOf("**", start + 2)
        if (close <= start + 2) return null
        return TokenMatch(
            span = DocsInlineSpan.Bold(text.substring(start + 2, close)),
            plainAppend = null,
            nextIndex = close + 2,
        )
    }

    private fun matchCode(text: String, start: Int): TokenMatch? {
        val close = text.indexOf('`', start + 1)
        if (close <= start + 1) return null
        return TokenMatch(
            span = DocsInlineSpan.Code(text.substring(start + 1, close)),
            plainAppend = null,
            nextIndex = close + 1,
        )
    }

    private fun matchLink(text: String, start: Int): TokenMatch? {
        val closeBracket = text.indexOf(']', start + 1)
        if (closeBracket <= start + 1 || closeBracket + 1 >= text.length) return null
        if (text[closeBracket + 1] != '(') return null

        // Avoid matching across an earlier unclosed '[' in the label.
        val nestedOpen = text.indexOf('[', start + 1)
        if (nestedOpen in (start + 1) until closeBracket) return null

        val closeParen = text.indexOf(')', closeBracket + 2)
        if (closeParen <= closeBracket + 2) return null

        val label = text.substring(start + 1, closeBracket)
        val target = text.substring(closeBracket + 2, closeParen).trim()
        if (target.isEmpty()) return null

        return if (target.startsWith("#")) {
            val anchor = target.substring(1)
            if (anchor.isEmpty() || anchor.any { it.isWhitespace() }) {
                null
            } else {
                TokenMatch(
                    span = DocsInlineSpan.AnchorLink(label = label, anchor = anchor),
                    plainAppend = null,
                    nextIndex = closeParen + 1,
                )
            }
        } else {
            TokenMatch(
                span = null,
                plainAppend = label,
                nextIndex = closeParen + 1,
            )
        }
    }

    private fun flushPlain(plain: StringBuilder, out: MutableList<DocsInlineSpan>) {
        if (plain.isNotEmpty()) {
            out.add(DocsInlineSpan.Plain(plain.toString()))
            plain.setLength(0)
        }
    }
}
