package com.bydmate.app.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ExaSearchClientTest {

    private fun clientFor(status: Int = 200, body: String? = null): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(status).message(if (status == 200) "OK" else "Error")
                    .body((body ?: "").toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

    // (a) parses fixture into compact JSON, truncating text to ~1500 chars.
    @Test fun search_parses_fixture_and_truncates_text() = runTest {
        val longText = "a".repeat(2000)
        val fixture = """
            {"results": [
              {"title": "Result A", "url": "https://a.example", "text": "$longText"},
              {"title": "Result B", "url": "https://b.example", "text": "short"}
            ]}
        """.trimIndent()
        val client = ExaSearchClient(clientFor(body = fixture))
        val result = client.search("key123", "query text")
        assertTrue(result.isSuccess)
        val json = JSONObject(result.getOrThrow())
        val results = json.getJSONArray("results")
        assertEquals(2, results.length())
        val r0 = results.getJSONObject(0)
        assertEquals("Result A", r0.getString("title"))
        assertEquals("https://a.example", r0.getString("url"))
        assertEquals(1500, r0.getString("text").length)
        assertEquals("short", results.getJSONObject(1).getString("text"))
    }

    // (b) HTTP 401 -> Result.failure.
    @Test fun search_http_401_is_failure() = runTest {
        val client = ExaSearchClient(clientFor(status = 401, body = "unauthorized"))
        val result = client.search("bad-key", "query")
        assertTrue(result.isFailure)
    }

    @Test fun barge_in_cancellation_aborts_hung_exa_socket_in_under_100ms() = runBlocking {
        val server = MockWebServer()
        val arrived = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrived.countDown()
                return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
        }
        server.start()
        try {
            val client = ExaSearchClient(OkHttpClient()).apply {
                searchUrl = server.url("/search").toString()
            }
            val caught = AtomicReference<Throwable?>()
            val job = async(Dispatchers.IO) {
                try {
                    client.search("k", "query")
                } catch (e: Throwable) {
                    caught.set(e)
                    throw e
                }
            }
            assertTrue("Exa server must receive request", arrived.await(2, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            job.cancel()
            job.join()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue("Cancel took ${elapsedMs}ms, expected < 100ms", elapsedMs < 100.0)
            assertTrue("Expected CancellationException, got ${caught.get()}", caught.get() is CancellationException)
        } finally {
            server.shutdown()
        }
    }
}
