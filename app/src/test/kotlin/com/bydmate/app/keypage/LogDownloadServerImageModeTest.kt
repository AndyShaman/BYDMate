package com.bydmate.app.keypage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class LogDownloadServerImageModeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val samplePngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    private fun httpRequest(port: Int, path: String, method: String = "GET"): HttpResult {
        val conn = URI.create("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 2_000
        conn.readTimeout = 2_000
        conn.instanceFollowRedirects = false
        return try {
            val code = conn.responseCode
            val stream = if (code < 400) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            HttpResult(
                code = code,
                contentType = conn.getHeaderField("Content-Type"),
                contentDisposition = conn.getHeaderField("Content-Disposition"),
                cacheControl = conn.getHeaderField("Cache-Control"),
                bytes = bytes,
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun rawHttpStatusAndBody(port: Int, method: String, rawPath: String): Pair<Int, String> {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            socket.soTimeout = 2_000
            val req = "$method $rawPath HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(req.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val statusLine = reader.readLine() ?: error("No HTTP status line received")
            val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?: error("Malformed status line: $statusLine")
            val rest = reader.readText()
            return code to rest
        }
    }

    private fun pollUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("Condition was not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun `IMAGE_PREVIEW_PAGE serves HTML preview, inline PNG, and attachment download in one active session`() {
        val pngFile = tmp.newFile("bydmate_2026_card.png").apply { writeBytes(samplePngBytes) }
        val ended = CopyOnWriteArrayList<LogDownloadEndReason>()
        val server = LogDownloadServer(
            file = pngFile,
            onEnded = { ended += it },
            mode = LogDownloadMode.IMAGE_PREVIEW_PAGE,
        )
        try {
            val port = server.start()
            val token = server.token
            assertEquals("http://192.168.1.50:$port/card/$token", server.buildUrl("192.168.1.50", port))

            val htmlRes = httpRequest(port, "/card/$token")
            assertEquals(200, htmlRes.code)
            assertEquals("text/html; charset=utf-8", htmlRes.contentType?.lowercase())
            assertEquals("no-store", htmlRes.cacheControl?.lowercase())
            val html = htmlRes.bytes.toString(Charsets.UTF_8)
            assertTrue("HTML must contain <img tag", html.contains("<img"))
            assertTrue("HTML must point to inline image route", html.contains("/card/$token/image.png"))
            assertTrue("HTML must point to download route", html.contains("/card/$token/download"))
            assertTrue("HTML save link must include download attribute", html.contains("download="))
            assertTrue(server.isRunning)
            assertTrue(ended.isEmpty())

            val inlineRes = httpRequest(port, "/card/$token/image.png")
            assertEquals(200, inlineRes.code)
            assertEquals("image/png", inlineRes.contentType?.substringBefore(';')?.trim()?.lowercase())
            assertTrue(inlineRes.contentDisposition?.startsWith("inline", ignoreCase = true) == true)
            assertTrue(inlineRes.contentDisposition?.contains(pngFile.name) == true)
            assertArrayEquals(samplePngBytes, inlineRes.bytes)
            assertTrue(server.isRunning)

            val downloadRes = httpRequest(port, "/card/$token/download")
            assertEquals(200, downloadRes.code)
            assertEquals("image/png", downloadRes.contentType?.substringBefore(';')?.trim()?.lowercase())
            assertTrue(downloadRes.contentDisposition?.startsWith("attachment", ignoreCase = true) == true)
            assertTrue(downloadRes.contentDisposition?.contains(pngFile.name) == true)
            assertArrayEquals(samplePngBytes, downloadRes.bytes)
            assertTrue(server.isRunning)
            assertTrue(ended.isEmpty())

            server.stop()
            assertFalse(server.isRunning)
            assertEquals(listOf(LogDownloadEndReason.CLOSED), ended)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `IMAGE_PREVIEW_PAGE returns 403 for wrong tokens and ends with TOO_MANY_WRONG after 5 attempts`() {
        val pngFile = tmp.newFile("card_secret.png").apply { writeBytes(samplePngBytes) }
        val ended = CopyOnWriteArrayList<LogDownloadEndReason>()
        val server = LogDownloadServer(
            file = pngFile,
            onEnded = { ended += it },
            mode = LogDownloadMode.IMAGE_PREVIEW_PAGE,
        )
        try {
            val port = server.start()
            val attempts = listOf(
                "/card/wrong",
                "/card/wrong/image.png",
                "/card/wrong",
                "/card/wrong/image.png",
            )
            for (path in attempts) {
                val res = httpRequest(port, path)
                assertEquals(403, res.code)
                assertFalse(res.bytes.toString(Charsets.UTF_8).contains(server.token))
                assertTrue(server.isRunning)
            }

            val fifth = httpRequest(port, "/card/wrong")
            assertEquals(403, fifth.code)

            pollUntil { !server.isRunning && ended.isNotEmpty() }
            assertFalse(server.isRunning)
            assertEquals(listOf(LogDownloadEndReason.TOO_MANY_WRONG), ended)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `IMAGE_PREVIEW_PAGE returns 404 on path traversal without terminating session`() {
        val pngFile = tmp.newFile("card.png").apply { writeBytes(samplePngBytes) }
        val server = LogDownloadServer(
            file = pngFile,
            onEnded = {},
            mode = LogDownloadMode.IMAGE_PREVIEW_PAGE,
        )
        try {
            val port = server.start()

            val (rootTraversalCode, rootTraversalBody) = rawHttpStatusAndBody(port, "GET", "/card/../etc")
            assertEquals(404, rootTraversalCode)
            assertFalse(rootTraversalBody.contains(server.token))

            val (nestedTraversalCode, nestedTraversalBody) = rawHttpStatusAndBody(
                port,
                "GET",
                "/card/${server.token}/../x",
            )
            assertEquals(404, nestedTraversalCode)
            assertFalse(nestedTraversalBody.contains("IHDR"))
            assertTrue(server.isRunning)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `IMAGE_PREVIEW_PAGE triggers TIMEOUT when sessionTimeoutMs elapses`() {
        val pngFile = tmp.newFile("timeout_card.png").apply { writeBytes(samplePngBytes) }
        val ended = CopyOnWriteArrayList<LogDownloadEndReason>()
        val server = LogDownloadServer(
            file = pngFile,
            onEnded = { ended += it },
            sessionTimeoutMs = 200L,
            mode = LogDownloadMode.IMAGE_PREVIEW_PAGE,
        )
        try {
            server.start()
            pollUntil { !server.isRunning && ended.isNotEmpty() }
            assertEquals(listOf(LogDownloadEndReason.TIMEOUT), ended)
        } finally {
            server.stop()
        }
    }

    private class HttpResult(
        val code: Int,
        val contentType: String?,
        val contentDisposition: String?,
        val cacheControl: String?,
        val bytes: ByteArray,
    )
}
