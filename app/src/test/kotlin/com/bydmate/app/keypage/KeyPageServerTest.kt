package com.bydmate.app.keypage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class KeyPageServerTest {

    private val client = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .build()

    private fun url(port: Int, path: String) = "http://127.0.0.1:$port$path"

    private fun get(port: Int, path: String): Pair<Int, String> {
        val req = Request.Builder().url(url(port, path)).get().build()
        client.newCall(req).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    private fun postForm(port: Int, path: String, vararg fields: Pair<String, String>): Pair<Int, String> {
        val form = FormBody.Builder().apply {
            fields.forEach { (k, v) -> add(k, v) }
        }.build()
        val req = Request.Builder().url(url(port, path)).post(form).build()
        client.newCall(req).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    private fun sendRawStatus(port: Int, rawRequest: String): Int {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 2000)
            socket.soTimeout = 2000
            val out = socket.getOutputStream()
            try {
                out.write(rawRequest.toByteArray(Charsets.US_ASCII))
                out.flush()
            } catch (_: IOException) {
                // Server may respond and close immediately on oversized headers.
            }
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val statusLine = reader.readLine() ?: error("No HTTP status line received")
            val parts = statusLine.split(' ')
            assertTrue("Unexpected status line: $statusLine", parts.size >= 2)
            return parts[1].toInt()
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

    private fun assertHasForm(body: String, expectCustomFields: Boolean = false) {
        assertTrue("Expected <form> tag in body", body.contains("<form", ignoreCase = true))
        assertTrue(
            "Expected POST method on form",
            body.contains("method=\"post\"", ignoreCase = true) ||
                body.contains("method='post'", ignoreCase = true),
        )
        assertTrue(
            "Expected key input in form",
            body.contains("name=\"key\"") || body.contains("name='key'"),
        )
        if (expectCustomFields) {
            assertTrue(
                "Expected url input in custom form",
                body.contains("name=\"url\"") || body.contains("name='url'"),
            )
            assertTrue(
                "Expected model input in custom form",
                body.contains("name=\"model\"") || body.contains("name='model'"),
            )
        }
    }

    @Test
    fun `GET with valid token returns 200 html with close header and slot form`() {
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
        )
        try {
            val port = server.start()
            val req = Request.Builder().url(url(port, "/k/${server.token}")).get().build()
            client.newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
                val contentType = resp.header("Content-Type")?.lowercase() ?: ""
                assertTrue("Expected text/html content-type, got $contentType", contentType.contains("text/html"))
                assertTrue("Expected utf-8 charset, got $contentType", contentType.contains("charset=utf-8"))
                assertEquals("close", resp.header("Connection")?.lowercase())
                val body = resp.body?.string() ?: ""
                assertHasForm(body, expectCustomFields = false)
            }
        } finally {
            server.stop()
        }

        val customServer = KeyPageServer(
            slot = KeySlot.CUSTOM,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
        )
        try {
            val port = customServer.start()
            val (code, body) = get(port, "/k/${customServer.token}")
            assertEquals(200, code)
            assertHasForm(body, expectCustomFields = true)
        } finally {
            customServer.stop()
        }
    }

    @Test
    fun `GET unknown path or wrong token returns 404 without leaking token`() {
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
        )
        try {
            val port = server.start()
            for (path in listOf("/k/wrongtoken", "/", "/k/")) {
                val (code, body) = get(port, path)
                assertEquals("Expected 404 for $path", 404, code)
                assertFalse("404 body for $path must not contain token", body.contains(server.token))
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `favicon and apple-touch-icon 404s do not count toward wrong-token limit`() {
        val ended = CopyOnWriteArrayList<EndReason>()
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = { ended += it },
        )
        try {
            val port = server.start()
            repeat(30) {
                assertEquals(404, get(port, "/favicon.ico").first)
                assertEquals(404, get(port, "/apple-touch-icon.png").first)
            }
            assertTrue(server.isRunning)
            assertTrue(ended.isEmpty())
            assertEquals(200, get(port, "/k/${server.token}").first)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `20 wrong-token requests stop server with TOO_MANY_WRONG while 19 keep it alive`() {
        val ended19 = CopyOnWriteArrayList<EndReason>()
        val server19 = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = { ended19 += it },
        )
        try {
            val port = server19.start()
            repeat(19) {
                assertEquals(404, get(port, "/k/wrong-$it").first)
            }
            assertTrue(server19.isRunning)
            assertEquals(200, get(port, "/k/${server19.token}").first)
        } finally {
            server19.stop()
        }

        val ended20 = CopyOnWriteArrayList<EndReason>()
        val server20 = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = { ended20 += it },
        )
        try {
            val port = server20.start()
            repeat(20) {
                assertEquals(404, get(port, "/k/wrong-$it").first)
            }
            pollUntil { !server20.isRunning && ended20.isNotEmpty() }
            assertFalse(server20.isRunning)
            assertEquals(listOf(EndReason.TOO_MANY_WRONG), ended20)
            assertConnectionRefused(port)
        } finally {
            server20.stop()
        }
    }

    @Test
    fun `enforces body size 413, missing content-length 411, and oversized headers 431`() {
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
        )
        try {
            val port = server.start()

            val bigBody = ("key=" + "a".repeat(4996))
                .toRequestBody("application/x-www-form-urlencoded".toMediaType())
            val req413 = Request.Builder().url(url(port, "/k/${server.token}")).post(bigBody).build()
            client.newCall(req413).execute().use { resp ->
                assertEquals(413, resp.code)
            }
            assertTrue(server.isRunning)

            val code411 = sendRawStatus(
                port,
                "POST /k/${server.token} HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n",
            )
            assertEquals(411, code411)
            assertTrue(server.isRunning)

            val code431 = sendRawStatus(
                port,
                "GET /k/${server.token} HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nX-Pad: ${"a".repeat(9000)}\r\nConnection: close\r\n\r\n",
            )
            assertEquals(431, code431)
            assertTrue(server.isRunning)

            assertEquals(200, get(port, "/k/${server.token}").first)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `idle preconnected socket does not block subsequent requests`() {
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
            readTimeoutMs = 1_500,
        )
        try {
            val port = server.start()
            Socket().use { idle ->
                idle.connect(InetSocketAddress("127.0.0.1", port), 1000)
                val startNs = System.nanoTime()
                val (code, _) = get(port, "/k/${server.token}")
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                assertEquals(200, code)
                assertTrue("Expected response within 1000ms, took ${elapsedMs}ms", elapsedMs < 1_000L)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `POST valid form with Accepted stops server and passes trimmed submission`() {
        val submissions = CopyOnWriteArrayList<KeySubmission>()
        val ended = CopyOnWriteArrayList<EndReason>()
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { sub ->
                submissions += sub
                KeyDecision.Accepted("Ключ работает")
            },
            onEnded = { ended += it },
        )
        try {
            val port = server.start()
            val (code, body) = postForm(port, "/k/${server.token}", "key" to "  sk-or-v1-abc  ")
            assertEquals(200, code)
            assertTrue("Expected Accepted message in body", body.contains("Ключ работает"))
            assertEquals(listOf(KeySubmission(key = "sk-or-v1-abc")), submissions)

            pollUntil { !server.isRunning && ended.isNotEmpty() }
            assertFalse(server.isRunning)
            assertEquals(listOf(EndReason.ACCEPTED), ended)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `POST valid form with Rejected re-renders form with message and keeps server running`() {
        val submissions = CopyOnWriteArrayList<KeySubmission>()
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { sub ->
                submissions += sub
                if (sub.key == "first-bad") KeyDecision.Rejected("Ключ не подошёл")
                else KeyDecision.Accepted("Принят")
            },
            onEnded = {},
        )
        try {
            val port = server.start()
            val (code1, body1) = postForm(port, "/k/${server.token}", "key" to "first-bad")
            assertEquals(200, code1)
            assertHasForm(body1)
            assertTrue(body1.contains("Ключ не подошёл"))
            assertTrue(server.isRunning)

            val (code2, body2) = postForm(port, "/k/${server.token}", "key" to "second-good")
            assertEquals(200, code2)
            assertTrue(body2.contains("Принят"))
            assertEquals(
                listOf(KeySubmission(key = "first-bad"), KeySubmission(key = "second-good")),
                submissions,
            )
        } finally {
            server.stop()
        }
    }

    @Test
    fun `POST invalid form renders form with error without calling onSubmit`() {
        val submissions = CopyOnWriteArrayList<KeySubmission>()
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { sub ->
                submissions += sub
                KeyDecision.Accepted("ok")
            },
            onEnded = {},
        )
        try {
            val port = server.start()
            val (_, cleanBody) = get(port, "/k/${server.token}")
            val (_, errorBody) = postForm(port, "/k/${server.token}", "key" to "sk or")
            assertHasForm(errorBody)
            assertNotEquals("Invalid POST should include an error notice", cleanBody, errorBody)
            assertTrue("onSubmit must not be called on invalid form", submissions.isEmpty())
            assertTrue(server.isRunning)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `submitted key never appears in any response body`() {
        val secretKey = "sk-secret-123"
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Rejected("Плохой ключ") },
            onEnded = {},
        )
        try {
            val port = server.start()
            val (_, body) = postForm(port, "/k/${server.token}", "key" to secretKey)
            assertFalse("Response body must never contain submitted key", body.contains(secretKey))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `reflected form values are HTML-escaped`() {
        val server = KeyPageServer(
            slot = KeySlot.CUSTOM,
            onSubmit = { KeyDecision.Rejected("bad") },
            onEnded = {},
        )
        try {
            val port = server.start()
            val (_, body) = postForm(
                port,
                "/k/${server.token}",
                "key" to "k",
                "url" to "https://x/<script>",
                "model" to "m",
            )
            assertTrue("Expected HTML-escaped script tag", body.contains("&lt;script&gt;"))
            assertFalse("Raw <script> tag must not appear", body.contains("<script>"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `slow onSubmit past decisionTimeoutMs returns form with error and keeps server running`() {
        // The phone is told "no answer", so the late decision must not go on to save the key.
        val cancelled = AtomicBoolean(false)
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = {
                try {
                    delay(2_000)
                    KeyDecision.Accepted("too late")
                } catch (e: CancellationException) {
                    cancelled.set(true)
                    throw e
                }
            },
            onEnded = {},
            decisionTimeoutMs = 300L,
        )
        try {
            val port = server.start()
            val (_, cleanBody) = get(port, "/k/${server.token}")
            val (_, timeoutBody) = postForm(port, "/k/${server.token}", "key" to "sk-slow")
            assertHasForm(timeoutBody)
            assertNotEquals("Timeout response should include an error line", cleanBody, timeoutBody)
            assertTrue(server.isRunning)
            pollUntil(timeoutMs = 1_000L) { cancelled.get() }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `sessionTimeoutMs stops server and invokes onEnded with TIMEOUT`() {
        val ended = CopyOnWriteArrayList<EndReason>()
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = { ended += it },
            sessionTimeoutMs = 300L,
        )
        try {
            server.start()
            pollUntil(timeoutMs = 2_000L) { !server.isRunning && ended.isNotEmpty() }
            assertFalse(server.isRunning)
            assertEquals(listOf(EndReason.TIMEOUT), ended)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `stop closes port and fires onEnded CLOSED at most once`() {
        val ended = CopyOnWriteArrayList<EndReason>()
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = { ended += it },
        )
        val port = server.start()
        server.stop()
        server.stop()

        assertFalse(server.isRunning)
        assertConnectionRefused(port)
        assertEquals(listOf(EndReason.CLOSED), ended)
    }

    @Test
    fun `new server rejects previous server token with 404`() {
        val serverA = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
        )
        serverA.start()
        val tokenA = serverA.token
        serverA.stop()

        val serverB = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
        )
        try {
            val portB = serverB.start()
            assertNotEquals(tokenA, serverB.token)
            val (code, _) = get(portB, "/k/$tokenA")
            assertEquals(404, code)
        } finally {
            serverB.stop()
        }
    }

    @Test
    fun `token is at least 22 base64url chars and unique per server`() {
        val server1 = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
        )
        val server2 = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
        )
        try {
            server1.start()
            server2.start()
            val base64Url = Regex("^[A-Za-z0-9_-]{22,}$")
            assertTrue("Unexpected token1 format: ${server1.token}", base64Url.matches(server1.token))
            assertTrue("Unexpected token2 format: ${server2.token}", base64Url.matches(server2.token))
            assertNotEquals(server1.token, server2.token)
        } finally {
            server1.stop()
            server2.stop()
        }
    }

    @Test
    fun `stop closes all queued and mid-read idle sockets within 1 s`() {
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
            readTimeoutMs = 5_000,
        )
        val sockets = mutableListOf<Socket>()
        val pool = Executors.newFixedThreadPool(6)
        try {
            val port = server.start()
            repeat(6) {
                val s = Socket()
                s.connect(InetSocketAddress("127.0.0.1", port), 500)
                s.soTimeout = 1_000
                sockets += s
            }
            Thread.sleep(50)
            server.stop()

            val futures = sockets.map { s ->
                pool.submit<Throwable?> {
                    try {
                        val b = s.getInputStream().read()
                        if (b != -1) AssertionError("Expected EOF (-1) on closed socket, got $b") else null
                    } catch (e: SocketTimeoutException) {
                        AssertionError("Socket stayed open past 1s after stop()", e)
                    } catch (_: IOException) {
                        null
                    }
                }
            }
            futures.forEach { f ->
                val err = f.get(1_200, TimeUnit.MILLISECONDS)
                if (err != null) throw err
            }
        } finally {
            pool.shutdownNow()
            sockets.forEach { runCatching { it.close() } }
            server.stop()
        }
    }

    @Test
    fun `9th connection beyond 4 workers and 4 queued is closed within 1 s while server stays running`() {
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
            readTimeoutMs = 5_000,
        )
        val held = mutableListOf<Socket>()
        var ninth: Socket? = null
        try {
            val port = server.start()
            repeat(8) {
                val s = Socket()
                s.connect(InetSocketAddress("127.0.0.1", port), 500)
                held += s
            }
            Thread.sleep(80)

            ninth = Socket().apply {
                connect(InetSocketAddress("127.0.0.1", port), 500)
                soTimeout = 1_000
            }
            try {
                val b = ninth.getInputStream().read()
                assertEquals("Expected EOF (-1) on rejected 9th socket", -1, b)
            } catch (e: SocketTimeoutException) {
                fail("9th socket stayed open past 1s: ${e.message}")
            } catch (_: IOException) {
                // Peer closed / reset is acceptable.
            }
            assertTrue(server.isRunning)
        } finally {
            runCatching { ninth?.close() }
            held.forEach { runCatching { it.close() } }
            server.stop()
        }
    }

    @Test
    fun `trickle headers past requestDeadlineMs close socket within 1_5 s even with long readTimeoutMs`() {
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = { KeyDecision.Accepted("ok") },
            onEnded = {},
            readTimeoutMs = 5_000,
            requestDeadlineMs = 500L,
        )
        var socket: Socket? = null
        try {
            val port = server.start()
            socket = Socket()
            val startNs = System.nanoTime()
            socket.connect(InetSocketAddress("127.0.0.1", port), 500)
            socket.soTimeout = 50
            val out = socket.getOutputStream()
            out.write(
                "GET /k/${server.token} HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nX-Slow: "
                    .toByteArray(Charsets.US_ASCII),
            )
            out.flush()

            var closed = false
            val loopDeadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(1_350L)
            while (System.nanoTime() < loopDeadlineNs) {
                Thread.sleep(100)
                try {
                    out.write('a'.code)
                    out.flush()
                } catch (_: IOException) {
                    closed = true
                    break
                }
            }
            if (!closed) {
                try {
                    if (socket.getInputStream().read() == -1) closed = true
                } catch (_: IOException) {
                    closed = true
                }
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue("Expected server to close trickle socket within 1500ms, took ${elapsedMs}ms", closed)
            assertTrue("Expected close within 1500ms, took ${elapsedMs}ms", elapsedMs <= 1_500L)
        } finally {
            runCatching { socket?.close() }
            server.stop()
        }
    }

    @Test
    fun `Accepted after client closed socket still fires onEnded ACCEPTED and closes listener`() {
        val entered = CompletableDeferred<Unit>()
        val clientClosed = CompletableDeferred<Unit>()
        val ended = CopyOnWriteArrayList<EndReason>()
        val server = KeyPageServer(
            slot = KeySlot.OPENROUTER,
            onSubmit = {
                entered.complete(Unit)
                clientClosed.await()
                KeyDecision.Accepted("ok")
            },
            onEnded = { ended += it },
        )
        try {
            val port = server.start()
            val body = "key=sk-ok"
            val req = "POST /k/${server.token} HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Content-Type: application/x-www-form-urlencoded\r\n" +
                "Content-Length: ${body.length}\r\n" +
                "Connection: close\r\n\r\n$body"
            val socket = Socket()
            socket.connect(InetSocketAddress("127.0.0.1", port), 500)
            socket.getOutputStream().apply {
                write(req.toByteArray(Charsets.US_ASCII))
                flush()
            }
            pollUntil { entered.isCompleted }
            socket.setSoLinger(true, 0)
            socket.close()
            Thread.sleep(30)
            clientClosed.complete(Unit)

            pollUntil { !server.isRunning && ended.isNotEmpty() }
            assertFalse(server.isRunning)
            assertEquals(listOf(EndReason.ACCEPTED), ended)
            assertConnectionRefused(port)
        } finally {
            clientClosed.complete(Unit)
            server.stop()
        }
    }
}
