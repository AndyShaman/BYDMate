package com.bydmate.app.agent

/**
 * Incremental sentence segmenter for streamed LLM text. Feed deltas as they arrive;
 * complete sentences are returned as soon as their boundary is visible. A boundary is a
 * run of terminators ([.!?…]) followed by whitespace, or a newline. Decimals ("22.5")
 * never split because the dot is not followed by whitespace. A terminator at the very
 * end of the buffer waits for the next delta to decide. flush() returns the trimmed
 * unterminated tail (or null) and resets the buffer.
 */
class SentenceChunker {

    private val buf = StringBuilder()
    private var firstEmitted = false

    fun feed(delta: String): List<String> {
        buf.append(delta)
        val out = mutableListOf<String>()
        var start = 0
        var i = 0
        while (i < buf.length) {
            val c = buf[i]
            if (c == '\n') {
                emit(out, start, i)
                start = i + 1
            } else if (c in TERMINATORS) {
                var j = i
                while (j + 1 < buf.length && buf[j + 1] in TERMINATORS) j++
                if (j + 1 < buf.length && buf[j + 1].isWhitespace()) {
                    emit(out, start, j + 1)
                    start = j + 1
                }
                i = j
            }
            i++
        }
        if (start > 0) buf.delete(0, start)
        if (!firstEmitted && buf.length > FIRST_COMMA_TRIGGER_LEN) {
            val comma = findFirstSplitComma()
            if (comma >= 0) {
                emit(out, 0, comma + 1)
                buf.delete(0, comma + 1)
            }
        }
        return out
    }

    fun flush(): String? {
        val tail = buf.toString().trim()
        buf.setLength(0)
        firstEmitted = false
        return tail.ifEmpty { null }
    }

    private fun findFirstSplitComma(): Int {
        for (k in FIRST_COMMA_MIN_INDEX until buf.length - 1) {
            if (buf[k] == ',' && buf[k + 1].isWhitespace()) return k
        }
        return -1
    }

    private fun emit(out: MutableList<String>, start: Int, endExclusive: Int) {
        val s = buf.substring(start, endExclusive).trim()
        if (s.isNotEmpty()) {
            out += s
            firstEmitted = true
        }
    }

    private companion object {
        private val TERMINATORS = setOf('.', '!', '?', '؟', '…')
        private const val FIRST_COMMA_TRIGGER_LEN = 60
        private const val FIRST_COMMA_MIN_INDEX = 35
    }
}
