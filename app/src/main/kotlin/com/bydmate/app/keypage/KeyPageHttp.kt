package com.bydmate.app.keypage

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException

/** Parsed HTTP/1.1 request head (request line + lowercase header map). */
internal data class HttpRequestHead(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
)

/** Outcome of reading the request head from a socket. */
internal sealed interface HeadReadResult {
    data class Parsed(val head: HttpRequestHead) : HeadReadResult
    data object Empty : HeadReadResult
    data object BadRequest : HeadReadResult
    data object HeadersTooLarge : HeadReadResult
}

/** Minimal HTTP/1.1 parser and responder for [KeyPageServer] over raw [Socket]s. */
internal object KeyPageHttp {

    const val MAX_HEADER_BYTES = 8 * 1024
    const val MAX_BODY_BYTES = 4 * 1024
    private const val CONTENT_TYPE_HTML = "text/html; charset=utf-8"
    private const val CONTENT_TYPE_PLAIN = "text/plain; charset=utf-8"
    private const val HTTP_OK = 200
    private const val MAX_DRAIN_BYTES = 16 * 1024
    private const val DRAIN_TIMEOUT_MS = 200
    private const val DRAIN_BUFFER_SIZE = 1024

    fun respondHtml(socket: Socket, html: String) {
        writeResponse(socket, HTTP_OK, "OK", CONTENT_TYPE_HTML, html)
    }

    fun respondPlain(socket: Socket, status: Int, reason: String, body: String) {
        writeResponse(socket, status, reason, CONTENT_TYPE_PLAIN, body)
    }

    fun respondEarly(
        socket: Socket,
        input: BufferedInputStream,
        status: Int,
        reason: String,
        body: String,
    ) {
        writeResponse(socket, status, reason, CONTENT_TYPE_PLAIN, body)
        drainBeforeClose(socket, input)
    }

    fun closeQuietly(closeable: AutoCloseable?) {
        try {
            closeable?.close()
        } catch (_: IOException) {
            // Closing an already closed socket is harmless.
        }
    }

    fun readHead(
        socket: Socket,
        input: BufferedInputStream,
        readTimeoutMs: Int,
        deadlineNs: Long,
    ): HeadReadResult {
        val buf = ByteArrayOutputStream()
        var state = 0 // Tracks \r\n\r\n or \n\n boundary.
        while (true) {
            if (deadlineNs != Long.MAX_VALUE) {
                if (input.available() == 0) {
                    applyReadTimeout(socket, readTimeoutMs, deadlineNs)
                } else if (System.nanoTime() >= deadlineNs) {
                    throw SocketTimeoutException("Request deadline exceeded")
                }
            }
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) HeadReadResult.Empty else HeadReadResult.BadRequest
            if (buf.size() >= MAX_HEADER_BYTES) return HeadReadResult.HeadersTooLarge
            buf.write(b)
            state = advanceBoundaryState(state, b)
            if (state == BOUNDARY_DONE) break
        }
        return parseHeadText(buf.toString(Charsets.ISO_8859_1.name()))
    }

    fun readExactBody(
        socket: Socket,
        input: BufferedInputStream,
        length: Int,
        readTimeoutMs: Int,
        deadlineNs: Long,
    ): String? {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            if (deadlineNs != Long.MAX_VALUE) {
                if (input.available() == 0) {
                    applyReadTimeout(socket, readTimeoutMs, deadlineNs)
                } else if (System.nanoTime() >= deadlineNs) {
                    throw SocketTimeoutException("Request deadline exceeded")
                }
            }
            val read = input.read(bytes, offset, length - offset)
            if (read == -1) return null
            offset += read
        }
        return String(bytes, Charsets.UTF_8)
    }

    fun writeResponse(
        socket: Socket,
        status: Int,
        reason: String,
        contentType: String,
        body: String,
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        val out = socket.getOutputStream()
        out.write(headers)
        out.write(bodyBytes)
        out.flush()
    }

    /**
     * Signals end of response and drains bounded unread request bytes before closing so the peer
     * receives the HTTP status line instead of a TCP RST.
     */
    fun drainBeforeClose(socket: Socket, input: BufferedInputStream) {
        try {
            socket.shutdownOutput()
        } catch (_: IOException) {
            // Peer may have already closed its side.
        }
        try {
            socket.soTimeout = DRAIN_TIMEOUT_MS
            val trash = ByteArray(DRAIN_BUFFER_SIZE)
            var drained = 0
            while (drained < MAX_DRAIN_BYTES) {
                val n = input.read(trash, 0, minOf(trash.size, MAX_DRAIN_BYTES - drained))
                if (n <= 0) break
                drained += n
            }
        } catch (_: IOException) {
            // Expected on read timeout or peer close.
        }
    }

    private fun parseHeadText(raw: String): HeadReadResult {
        val lines = raw.trimEnd('\r', '\n').split("\r\n", "\n")
        if (lines.isEmpty()) return HeadReadResult.BadRequest
        val parts = lines[0].split(' ')
        if (parts.size < 3 || !parts[2].startsWith("HTTP/")) return HeadReadResult.BadRequest
        val method = parts[0]
        val path = parts[1].substringBefore('?')
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) return HeadReadResult.BadRequest
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            headers[name] = value
        }
        return HeadReadResult.Parsed(HttpRequestHead(method, path, headers))
    }

    private fun advanceBoundaryState(state: Int, b: Int): Int = when (b) {
        '\r'.code -> when (state) {
            0 -> 1
            2 -> 3
            else -> 1
        }
        '\n'.code -> when (state) {
            1 -> 2
            2, 3 -> BOUNDARY_DONE
            else -> 2
        }
        else -> 0
    }

    private const val BOUNDARY_DONE = 4
}

private const val NS_PER_MS = 1_000_000L

private fun applyReadTimeout(socket: Socket, readTimeoutMs: Int, deadlineNs: Long) {
    val remainingNs = deadlineNs - System.nanoTime()
    if (remainingNs <= 0L) throw SocketTimeoutException("Request deadline exceeded")
    val remainingMs = ((remainingNs + NS_PER_MS - 1L) / NS_PER_MS).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val effective = if (readTimeoutMs > 0) minOf(readTimeoutMs, remainingMs) else remainingMs
    socket.soTimeout = effective.coerceAtLeast(1)
}
