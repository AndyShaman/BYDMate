package com.bydmate.app.agent

import com.bydmate.app.data.remote.LlmHttpException
import com.bydmate.app.data.remote.OpenRouterClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmAgentBackendTest {

    private val client = mockk<OpenRouterClient>()
    private val resolver = mockk<LlmConnectionResolver>()
    private val backend = LlmAgentBackend(client, resolver)

    private fun conn(id: String, base: String = "https://$id/v1", extraJson: String = "") =
        LlmConnection(id, id, base, "key-$id", "model-$id", extraJson)
    private fun okMessage() = JSONObject("""{"content":"привет"}""")

    @Test
    fun `prewarm opens the primary connection host, nothing when unconfigured`() = runTest {
        coEvery { resolver.primary() } returns conn("openrouter")
        io.mockk.every { client.prewarm(any()) } returns Unit
        backend.prewarm()
        io.mockk.verify(exactly = 1) { client.prewarm("https://openrouter/v1") }

        coEvery { resolver.primary() } returns null
        backend.prewarm()
        io.mockk.verify(exactly = 1) { client.prewarm(any()) }
    }

    @Test
    fun `transient failure retries primary once then succeeds`() = runTest {
        coEvery { resolver.primary() } returns conn("custom")
        coEvery { resolver.fallback() } returns null
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            Result.failure(LlmHttpException(500)),
            Result.success(okMessage()),
        )
        val r = backend.chat(listOf(AgentMessage.User("q")), null)
        assertEquals("привет", r.getOrThrow().content)
        coVerify(exactly = 2) { client.chatRaw("https://custom/v1", "key-custom", "model-custom", any(), any(), any()) }
    }

    @Test
    fun `auth failure skips retry and goes to fallback`() = runTest {
        coEvery { resolver.primary() } returns conn("custom")
        coEvery { resolver.fallback() } returns conn("openrouter")
        coEvery { client.chatRaw("https://custom/v1", any(), any(), any(), any(), any()) } returns
            Result.failure(LlmHttpException(401))
        coEvery { client.chatRaw("https://openrouter/v1", any(), any(), any(), any(), any()) } returns
            Result.success(okMessage())
        val r = backend.chat(listOf(AgentMessage.User("q")), null)
        assertEquals("привет", r.getOrThrow().content)
        coVerify(exactly = 1) { client.chatRaw("https://custom/v1", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `all attempts fail - LlmError carries message for the LAST error`() = runTest {
        coEvery { resolver.primary() } returns conn("custom")
        coEvery { resolver.fallback() } returns conn("openrouter")
        coEvery { client.chatRaw("https://custom/v1", any(), any(), any(), any(), any()) } returns
            Result.failure(LlmHttpException(500))
        coEvery { client.chatRaw("https://openrouter/v1", any(), any(), any(), any(), any()) } returns
            Result.failure(LlmHttpException(429))
        val e = backend.chat(listOf(AgentMessage.User("q")), null).exceptionOrNull()
        assertEquals("Лимит запросов исчерпан, попробуй позже", (e as LlmError).userMessage)
    }

    @Test
    fun `no primary - not configured`() = runTest {
        coEvery { resolver.primary() } returns null
        assertFalse(backend.isConfigured())
        val e = backend.chat(listOf(AgentMessage.User("q")), null).exceptionOrNull()
        assertTrue(e is LlmError)
    }

    @Test fun toWire_encodes_all_roles() {
        val wire = LlmAgentBackend.toWire(listOf(
            AgentMessage.System("s"),
            AgentMessage.User("u"),
            AgentMessage.Assistant(null, listOf(AgentToolCall("id1", "f", """{"a":1}"""))),
            AgentMessage.Tool("id1", """{"ok":true}"""),
        ))
        assertEquals(4, wire.length())
        assertEquals("system", wire.getJSONObject(0).getString("role"))
        val asst = wire.getJSONObject(2)
        assertTrue(asst.isNull("content"))
        assertEquals("f", asst.getJSONArray("tool_calls").getJSONObject(0)
            .getJSONObject("function").getString("name"))
        assertEquals("id1", wire.getJSONObject(3).getString("tool_call_id"))
    }

    @Test fun parseReply_extracts_text_and_calls() {
        val msg = JSONObject("""{"content":"hello","tool_calls":[
            {"id":"c1","type":"function","function":{"name":"get_vehicle_state","arguments":"{}"}}]}""")
        val reply = LlmAgentBackend.parseReply(msg)
        assertEquals("hello", reply.content)
        assertEquals("get_vehicle_state", reply.toolCalls.single().name)
    }

    @Test fun parseReply_null_content_with_calls() {
        val msg = JSONObject("""{"content":null,"tool_calls":[
            {"id":"c1","type":"function","function":{"name":"f","arguments":"{}"}}]}""")
        val reply = LlmAgentBackend.parseReply(msg)
        assertNull(reply.content)
        assertEquals(1, reply.toolCalls.size)
    }

    // --- provider extras: reasoning/thinking off, usage in the stream ---

    @Test
    fun `providerExtras disables reasoning for openrouter`() {
        val or = LlmAgentBackend.providerExtras(conn(LlmConnectionResolver.ID_OPENROUTER), streaming = true)!!
        assertEquals("minimal", or.getJSONObject("reasoning").getString("effort"))
        assertTrue(or.getJSONObject("reasoning").getBoolean("exclude"))
        assertTrue(or.getJSONObject("stream_options").getBoolean("include_usage"))
    }

    @Test
    fun `providerExtras for google streaming sets reasoning_effort minimal and stream_options`() {
        val googleConn = LlmConnection(
            LlmConnectionResolver.ID_GOOGLE,
            "Google",
            LlmConnectionResolver.GOOGLE_BASE_URL,
            "g",
            LlmConnectionResolver.DEFAULT_GOOGLE_MODEL,
        )
        val extras = LlmAgentBackend.providerExtras(googleConn, streaming = true)!!
        assertEquals(2, extras.length())
        assertEquals("minimal", extras.getString("reasoning_effort"))
        assertEquals(1, extras.getJSONObject("stream_options").length())
        assertTrue(extras.getJSONObject("stream_options").getBoolean("include_usage"))
        assertFalse(extras.has("reasoning"))
        assertFalse(extras.has("provider"))
    }

    @Test
    fun `providerExtras for google non-streaming sets only reasoning_effort minimal`() {
        val googleConn = LlmConnection(
            LlmConnectionResolver.ID_GOOGLE,
            "Google",
            LlmConnectionResolver.GOOGLE_BASE_URL,
            "g",
            LlmConnectionResolver.DEFAULT_GOOGLE_MODEL,
        )
        val extras = LlmAgentBackend.providerExtras(googleConn, streaming = false)!!
        assertEquals(1, extras.length())
        assertEquals("minimal", extras.getString("reasoning_effort"))
        assertFalse(extras.has("stream_options"))
        assertFalse(extras.has("reasoning"))
        assertFalse(extras.has("provider"))
    }

    @Test
    fun `cachesStaticPrefix is false for google connection`() {
        val googleConn = LlmConnection(
            LlmConnectionResolver.ID_GOOGLE,
            "Google",
            LlmConnectionResolver.GOOGLE_BASE_URL,
            "g",
            "gemini-3.5-flash-lite",
        )
        assertFalse(LlmAgentBackend.cachesStaticPrefix(googleConn))
    }

    // stream_options is only legal with stream=true — a non-streaming turn (askDetached, i.e.
    // automations) would be rejected outright if it carried the field.
    @Test
    fun `providerExtras omits stream_options off the streaming path`() {
        val or = LlmAgentBackend.providerExtras(conn(LlmConnectionResolver.ID_OPENROUTER), streaming = false)!!
        assertEquals("minimal", or.getJSONObject("reasoning").getString("effort"))
        assertFalse(or.has("stream_options"))
    }

    @Test
    fun `providerExtras sends nothing extra to a custom endpoint`() {
        assertNull(LlmAgentBackend.providerExtras(conn(LlmConnectionResolver.ID_CUSTOM), streaming = true))
    }

    // #167: the custom slot sends whatever the user typed, so a DeepSeek-style endpoint can be
    // told to skip reasoning.
    @Test
    fun `providerExtras forwards user extras for a custom endpoint`() {
        val extras = LlmAgentBackend.providerExtras(
            conn(LlmConnectionResolver.ID_CUSTOM, extraJson = """{"thinking": false, "top_p": 0.5}"""),
            streaming = true,
        )!!
        assertFalse(extras.getBoolean("thinking"))
        assertEquals(0.5, extras.getDouble("top_p"), 0.0001)
    }

    @Test
    fun `parseExtraJson strips reserved request fields but keeps provider knobs`() {
        val obj = LlmAgentBackend.parseExtraJson(
            """{"model":"x","messages":[],"tools":[],"stream":false,"thinking":false,"top_p":0.5}"""
        )!!
        assertFalse(obj.has("model"))
        assertFalse(obj.has("messages"))
        assertFalse(obj.has("tools"))
        assertFalse(obj.has("stream"))
        assertEquals(false, obj.getBoolean("thinking"))
        assertEquals(0.5, obj.getDouble("top_p"), 0.0)
    }

    @Test
    fun `parseExtraJson returns null for blank and malformed input`() {
        assertNull(LlmAgentBackend.parseExtraJson(""))
        assertNull(LlmAgentBackend.parseExtraJson("   \n  "))
        assertNull(LlmAgentBackend.parseExtraJson("{\"thinking\": "))
        assertNull(LlmAgentBackend.parseExtraJson("не json"))
        // A bare array is valid JSON but cannot be merged into the request body.
        assertNull(LlmAgentBackend.parseExtraJson("[1, 2]"))
    }

    @Test
    fun `parseExtraJson keeps every field of a valid object`() {
        val o = LlmAgentBackend.parseExtraJson("""  {"thinking": false, "nested": {"a": 1}}  """)!!
        assertFalse(o.getBoolean("thinking"))
        assertEquals(1, o.getJSONObject("nested").getInt("a"))
    }

    @Test
    fun `custom connection gets null extras`() = runTest {
        coEvery { resolver.primary() } returns conn(LlmConnectionResolver.ID_CUSTOM)
        coEvery { resolver.fallback() } returns null
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns Result.success(okMessage())
        backend.chat(listOf(AgentMessage.User("q")), null).getOrThrow()
        coVerify(exactly = 1) { client.chatRaw(any(), any(), any(), any(), any(), isNull()) }
    }

    // A 400 on a request carrying extras is retried once WITHOUT them: an upstream that does
    // not know "reasoning"/"thinking" must not silence the agent.
    @Test
    fun `400 with extras retries the same connection plain`() = runTest {
        coEvery { resolver.primary() } returns conn(LlmConnectionResolver.ID_OPENROUTER)
        coEvery { resolver.fallback() } returns null
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            Result.failure(LlmHttpException(400)),
            Result.success(okMessage()),
        )
        val r = backend.chat(listOf(AgentMessage.User("q")), null)
        assertEquals("привет", r.getOrThrow().content)
        coVerify(exactly = 1) {
            client.chatRaw(any(), any(), any(), any(), any(), match<JSONObject> { it.has("reasoning") })
        }
        coVerify(exactly = 1) { client.chatRaw(any(), any(), any(), any(), any(), isNull()) }
    }

    @Test
    fun `400 without extras is not retried`() = runTest {
        coEvery { resolver.primary() } returns conn(LlmConnectionResolver.ID_CUSTOM)
        coEvery { resolver.fallback() } returns null
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.failure(LlmHttpException(400))
        assertTrue(backend.chat(listOf(AgentMessage.User("q")), null).isFailure)
        coVerify(exactly = 1) { client.chatRaw(any(), any(), any(), any(), any(), any()) }
    }

    // --- empty reply with finish_reason=error: HTTP 200 upstream hiccup, retried like a 5xx ---

    @Test
    fun `empty reply with finish_reason error retries primary once then succeeds`() = runTest {
        coEvery { resolver.primary() } returns conn("openrouter")
        coEvery { resolver.fallback() } returns null
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            Result.success(JSONObject("""{"finish_reason":"error"}""")),
            Result.success(okMessage()),
        )
        val r = backend.chat(listOf(AgentMessage.User("q")), null)
        assertEquals("привет", r.getOrThrow().content)
        coVerify(exactly = 2) { client.chatRaw(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `empty reply with finish_reason error twice stays empty, no third call`() = runTest {
        coEvery { resolver.primary() } returns conn("openrouter")
        coEvery { resolver.fallback() } returns null
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"finish_reason":"error"}"""))
        val r = backend.chat(listOf(AgentMessage.User("q")), null)
        assertTrue(r.isSuccess)
        assertTrue(r.getOrThrow().content.isNullOrBlank())
        coVerify(exactly = 2) { client.chatRaw(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `empty reply with finish_reason error after a forwarded delta is not retried`() = runTest {
        coEvery { resolver.primary() } returns conn("custom")
        coEvery { resolver.fallback() } returns conn("openrouter")
        coEvery { client.chatStream(any(), any(), any(), any(), any(), any(), any()) } answers {
            val cb = arg<(String) -> Unit>(6)
            cb("Начало ответа. ")
            Result.success(JSONObject("""{"finish_reason":"error"}"""))
        }
        val r = backend.chat(listOf(AgentMessage.User("хай")), null) {}
        assertTrue(r.isSuccess)
        assertTrue(r.getOrThrow().content.isNullOrBlank())
        coVerify(exactly = 1) { client.chatStream(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `empty reply with finish_reason stop is not retried`() = runTest {
        coEvery { resolver.primary() } returns conn("openrouter")
        coEvery { resolver.fallback() } returns null
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"finish_reason":"stop"}"""))
        val r = backend.chat(listOf(AgentMessage.User("q")), null)
        assertTrue(r.isSuccess)
        assertTrue(r.getOrThrow().content.isNullOrBlank())
        coVerify(exactly = 1) { client.chatRaw(any(), any(), any(), any(), any(), any()) }
    }

    // --- retry/fallback time budget: a dead network must not cost the driver minutes of silence ---

    @Test
    fun `slow transient failure skips the retry but still tries the fallback`() = runTest {
        var now = 0L
        backend.nowMs = { now }
        coEvery { resolver.primary() } returns conn("custom")
        coEvery { resolver.fallback() } returns conn("openrouter")
        coEvery { client.chatRaw("https://custom/v1", any(), any(), any(), any(), any()) } answers {
            now += 15_000  // past RETRY_BUDGET_MS, still inside FALLBACK_BUDGET_MS
            Result.failure(LlmHttpException(500))
        }
        coEvery { client.chatRaw("https://openrouter/v1", any(), any(), any(), any(), any()) } returns
            Result.success(okMessage())
        val r = backend.chat(listOf(AgentMessage.User("q")), null)
        assertEquals("привет", r.getOrThrow().content)
        coVerify(exactly = 1) { client.chatRaw("https://custom/v1", any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { client.chatRaw("https://openrouter/v1", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `attempt past the fallback budget fails fast with no further calls`() = runTest {
        var now = 0L
        backend.nowMs = { now }
        coEvery { resolver.primary() } returns conn("custom")
        coEvery { resolver.fallback() } returns conn("openrouter")
        coEvery { client.chatRaw("https://custom/v1", any(), any(), any(), any(), any()) } answers {
            now += 25_000  // the call timeout burned the whole budget
            Result.failure(LlmHttpException(500))
        }
        val e = backend.chat(listOf(AgentMessage.User("q")), null).exceptionOrNull()
        assertEquals("Сервер модели недоступен, попробуй позже", (e as LlmError).userMessage)
        coVerify(exactly = 1) { client.chatRaw("https://custom/v1", any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { client.chatRaw("https://openrouter/v1", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `onDelta routes through chatStream not chatRaw`() = runTest {
        coEvery { resolver.primary() } returns conn("custom")
        coEvery { client.chatStream(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"Привет."}"""))
        val deltas = mutableListOf<String>()
        val reply = backend.chat(listOf(AgentMessage.User("хай")), null) { deltas += it }.getOrThrow()
        assertEquals("Привет.", reply.content)
        coVerify(exactly = 1) { client.chatStream(any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { client.chatRaw(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `transient stream failure before any delta retries and falls back`() = runTest {
        coEvery { resolver.primary() } returns conn("custom")
        coEvery { resolver.fallback() } returns conn("openrouter")
        coEvery { client.chatStream("https://custom/v1", any(), any(), any(), any(), any(), any()) } returns
            Result.failure(LlmHttpException(500))
        coEvery { client.chatStream("https://openrouter/v1", any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"Ок."}"""))
        val reply = backend.chat(listOf(AgentMessage.User("хай")), null) {}.getOrThrow()
        assertEquals("Ок.", reply.content)
        coVerify(exactly = 2) { client.chatStream("https://custom/v1", any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { client.chatStream("https://openrouter/v1", any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `stream failure after forwarded delta does not retry and says interrupted`() = runTest {
        coEvery { resolver.primary() } returns conn("custom")
        coEvery { resolver.fallback() } returns conn("openrouter")
        coEvery { client.chatStream(any(), any(), any(), any(), any(), any(), any()) } answers {
            val cb = arg<(String) -> Unit>(6)
            cb("Начало ответа. ")
            Result.failure(LlmHttpException(500))
        }
        val result = backend.chat(listOf(AgentMessage.User("хай")), null) {}
        val err = result.exceptionOrNull() as LlmError
        assertEquals("Ответ оборвался, попробуй ещё раз", err.userMessage)
        coVerify(exactly = 1) { client.chatStream(any(), any(), any(), any(), any(), any(), any()) }
    }

    // #363: a provider-side refusal must not read as "no connection".
    @Test
    fun `402 404 400 give their own provider-side phrases`() = runTest {
        val expected = mapOf(
            402 to "У провайдера модели закончились средства: пополни баланс или лимит ключа",
            404 to "Провайдер не нашёл модель или она не работает с инструментами, выбери другую в настройках",
            400 to "Провайдер отклонил запрос: проверь название модели в настройках или выбери другую",
        )
        for ((code, text) in expected) {
            coEvery { resolver.primary() } returns conn(LlmConnectionResolver.ID_CUSTOM)
            coEvery { resolver.fallback() } returns null
            coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
                Result.failure(LlmHttpException(code))
            val e = backend.chat(listOf(AgentMessage.User("q")), null).exceptionOrNull()
            assertEquals("HTTP $code", text, (e as LlmError).userMessage)
        }
    }

    @Test
    fun `400 on openrouter after the plain retry says the provider rejected the request`() = runTest {
        coEvery { resolver.primary() } returns conn(LlmConnectionResolver.ID_OPENROUTER)
        coEvery { resolver.fallback() } returns null
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.failure(LlmHttpException(400))
        val e = backend.chat(listOf(AgentMessage.User("q")), null).exceptionOrNull()
        assertEquals("Провайдер отклонил запрос: проверь название модели в настройках или выбери другую",
            (e as LlmError).userMessage)
        coVerify(exactly = 2) { client.chatRaw(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `network failure still says no connection`() = runTest {
        coEvery { resolver.primary() } returns conn(LlmConnectionResolver.ID_CUSTOM)
        coEvery { resolver.fallback() } returns null
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.failure(java.io.IOException("boom"))
        val e = backend.chat(listOf(AgentMessage.User("q")), null).exceptionOrNull()
        assertEquals("Нет связи с сервером, скажи простую команду", (e as LlmError).userMessage)
    }

    @Test
    fun `socket timeout after forwarded delta never retries or falls back`() = runTest {
        coEvery { resolver.primary() } returns conn("custom")
        coEvery { resolver.fallback() } returns conn("openrouter")
        coEvery { client.chatStream("https://custom/v1", any(), any(), any(), any(), any(), any()) } answers {
            val cb = arg<(String) -> Unit>(6)
            cb("Часть ответа ")
            Result.failure(java.net.SocketTimeoutException("mid-stream stall"))
        }
        val result = backend.chat(listOf(AgentMessage.User("q")), null) {}
        val err = result.exceptionOrNull() as LlmError
        assertEquals(LlmAgentBackend.ERR_INTERRUPTED, err.userMessage)
        coVerify(exactly = 1) { client.chatStream("https://custom/v1", any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { client.chatStream("https://openrouter/v1", any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `primary socket timeout hands straight over to fallback without retrying dead host`() = runTest {
        coEvery { resolver.primary() } returns conn("custom")
        coEvery { resolver.fallback() } returns conn("openrouter")
        coEvery { client.chatStream("https://custom/v1", any(), any(), any(), any(), any(), any()) } returns
            Result.failure(java.net.SocketTimeoutException("LLM TTFB timeout"))
        coEvery { client.chatStream("https://openrouter/v1", any(), any(), any(), any(), any(), any()) } returns
            Result.success(okMessage())

        val reply = backend.chat(listOf(AgentMessage.User("q")), null) {}.getOrThrow()
        assertEquals("привет", reply.content)
        coVerify(exactly = 1) { client.chatStream("https://custom/v1", any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { client.chatStream("https://openrouter/v1", any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `chatRaw without onDelta enforces first-body-byte TTFB timeout on stalled body and succeeds on fallback`() = kotlinx.coroutines.runBlocking {
        val primaryServer = okhttp3.mockwebserver.MockWebServer().apply {
            // Immediate 200 OK headers followed by a 5s stalled body: TTFB timer must stay armed
            // until the first body byte arrives and hand over to fallback well before 5s.
            enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBodyDelay(5, java.util.concurrent.TimeUnit.SECONDS)
                    .setBody("""{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"слишком поздно"}}]}""")
            )
            start()
        }
        val fallbackServer = okhttp3.mockwebserver.MockWebServer().apply {
            enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"запасной ответ"}}]}""")
            )
            start()
        }
        try {
            val realClient = OpenRouterClient(okhttp3.OkHttpClient()).apply { ttfbTimeoutMs = 250L }
            val localResolver = mockk<LlmConnectionResolver> {
                coEvery { primary() } returns conn("custom", primaryServer.url("/v1").toString().trimEnd('/'))
                coEvery { fallback() } returns conn("openrouter", fallbackServer.url("/v1").toString().trimEnd('/'))
            }
            val realBackend = LlmAgentBackend(realClient, localResolver)
            val t0 = System.nanoTime()
            val reply = realBackend.chat(listOf(AgentMessage.User("q")), tools = null, onDelta = null).getOrThrow()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertEquals("запасной ответ", reply.content)
            assertTrue("Fallback must trigger on ~250ms TTFB, not 5s body delay (took ${elapsedMs}ms)", elapsedMs < 2_500L)
            assertEquals(1, primaryServer.requestCount)
            assertEquals(1, fallbackServer.requestCount)
        } finally {
            primaryServer.shutdown()
            fallbackServer.shutdown()
        }
    }

    @Test
    fun `chatRaw skips short TTFB deadline for openrouter server-side web_search`() = kotlinx.coroutines.runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer().apply {
            enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBodyDelay(350, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .setBody("""{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"результат поиска"}}]}""")
            )
            start()
        }
        try {
            val realClient = OpenRouterClient(okhttp3.OkHttpClient()).apply { ttfbTimeoutMs = 120L }
            val tools = JSONArray().put(JSONObject().put("type", "openrouter:web_search"))
            val res = realClient.chatRaw(
                server.url("/v1").toString().trimEnd('/'),
                "k", "m", JSONArray().put(JSONObject().put("role", "user").put("content", "q")), tools, null,
            ).getOrThrow()
            assertEquals("результат поиска", res.getString("content"))
        } finally {
            server.shutdown()
        }
    }
}
