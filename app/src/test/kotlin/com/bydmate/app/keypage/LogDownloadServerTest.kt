package com.bydmate.app.keypage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class LogDownloadServerTest {

    @get:Rule
    val tmp = TemporaryFolder()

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
                contentDisposition = conn.getHeaderField("Content-Disposition"),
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

    private fun assertConnectionRefused(port: Int) {
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 500)
            }
            fail("Expected connection to 127.0.0.1:$port to be refused")
        } catch (_: IOException) {
            // Expected once the server socket is closed.
        }
    }

    @Test
    fun `GET with valid token downloads exact file bytes once, calls DOWNLOADED, and closes server`() {
        val payload = "2026-12-09 log line 1\nlog line 2\n".toByteArray(Charsets.UTF_8)
        val logFile = tmp.newFile("bydmate_test.log").apply { writeBytes(payload) }
        val ended = CopyOnWriteArrayList<LogDownloadEndReason>()
        val server = LogDownloadServer(file = logFile, onEnded = { ended += it })
        try {
            val port = server.start()
            assertTrue("Expected bound port > 0", port > 0)
            assertTrue(server.isRunning)
            assertTrue("Token must be >= 16 URL-safe chars", Regex("^[A-Za-z0-9_-]{16,}$").matches(server.token))
            assertEquals("http://192.168.1.50:$port/log/${server.token}", server.buildUrl("192.168.1.50", port))

            val result = httpRequest(port, "/log/${server.token}")
            assertEquals(200, result.code)
            assertTrue(
                "Expected Content-Disposition with filename, got ${result.contentDisposition}",
                result.contentDisposition?.contains(logFile.name) == true,
            )
            assertArrayEquals(payload, result.bytes)

            pollUntil { !server.isRunning && ended.isNotEmpty() }
            assertFalse(server.isRunning)
            assertEquals(listOf(LogDownloadEndReason.DOWNLOADED), ended)
            assertConnectionRefused(port)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `wrong token returns 403 without leaking content and 5 attempts stop server with TOO_MANY_WRONG`() {
        val secret = "SECRET_LOG_LINE_XYZ\n"
        val logFile = tmp.newFile("secret.log").apply { writeText(secret) }
        val ended = CopyOnWriteArrayList<LogDownloadEndReason>()
        val server = LogDownloadServer(file = logFile, onEnded = { ended += it })
        try {
            val port = server.start()
            repeat(4) { attempt ->
                val res = httpRequest(port, "/log/wrongtoken-$attempt")
                assertEquals(403, res.code)
                val body = res.bytes.toString(Charsets.UTF_8)
                assertFalse("403 body must not leak file content", body.contains(secret))
                assertFalse("403 body must not leak valid token", body.contains(server.token))
                assertTrue(server.isRunning)
            }

            val fifth = httpRequest(port, "/log/wrongtoken-4")
            assertEquals(403, fifth.code)

            pollUntil { !server.isRunning && ended.isNotEmpty() }
            assertFalse(server.isRunning)
            assertEquals(listOf(LogDownloadEndReason.TOO_MANY_WRONG), ended)
            assertConnectionRefused(port)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `path traversal and unsupported methods return 404 or 405 without leaking file contents`() {
        val secret = "PRIVATE_LOG_MARKER_123"
        val logFile = tmp.newFile("app.log").apply { writeText(secret) }
        val server = LogDownloadServer(file = logFile, onEnded = {})
        try {
            val port = server.start()

            val (codeTraversal, bodyTraversal) = rawHttpStatusAndBody(port, "GET", "/../secret")
            assertTrue("Expected 404 or 405, got $codeTraversal", codeTraversal in setOf(404, 405))
            assertFalse(bodyTraversal.contains(secret))

            val (codeNested, bodyNested) = rawHttpStatusAndBody(port, "GET", "/log/${server.token}/../other")
            assertTrue("Expected 404 or 405, got $codeNested", codeNested in setOf(404, 405))
            assertFalse(bodyNested.contains(secret))

            val postResult = httpRequest(port, "/log/${server.token}", method = "POST")
            assertTrue("Expected 404 or 405 for POST, got ${postResult.code}", postResult.code in setOf(404, 405))
            assertFalse(postResult.bytes.toString(Charsets.UTF_8).contains(secret))
            assertTrue(server.isRunning)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `start throws IllegalArgumentException when file is missing or is a directory`() {
        val missing = File(tmp.root, "does_not_exist.log")
        val missingServer = LogDownloadServer(file = missing, onEnded = {})
        assertThrows(IllegalArgumentException::class.java) { missingServer.start() }

        val dir = tmp.newFolder("logs_dir")
        val dirServer = LogDownloadServer(file = dir, onEnded = {})
        assertThrows(IllegalArgumentException::class.java) { dirServer.start() }
    }

    @Test
    fun `stop closes port and triggers CLOSED at most once, and sessionTimeoutMs triggers TIMEOUT`() {
        val logFile = tmp.newFile("timeout.log").apply { writeText("ok\n") }
        val closedEnded = CopyOnWriteArrayList<LogDownloadEndReason>()
        val manualServer = LogDownloadServer(file = logFile, onEnded = { closedEnded += it })
        val manualPort = manualServer.start()
        manualServer.stop()
        manualServer.stop()
        assertFalse(manualServer.isRunning)
        assertConnectionRefused(manualPort)
        assertEquals(listOf(LogDownloadEndReason.CLOSED), closedEnded)

        val timeoutEnded = CopyOnWriteArrayList<LogDownloadEndReason>()
        val timeoutServer = LogDownloadServer(
            file = logFile,
            onEnded = { timeoutEnded += it },
            sessionTimeoutMs = 200L,
        )
        try {
            timeoutServer.start()
            pollUntil { !timeoutServer.isRunning && timeoutEnded.isNotEmpty() }
            assertEquals(listOf(LogDownloadEndReason.TIMEOUT), timeoutEnded)
        } finally {
            timeoutServer.stop()
        }
    }

    private class HttpResult(
        val code: Int,
        val contentDisposition: String?,
        val bytes: ByteArray,
    )
}
