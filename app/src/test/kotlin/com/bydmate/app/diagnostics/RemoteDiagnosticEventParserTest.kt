package com.bydmate.app.diagnostics

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.json.JSONObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteDiagnosticEventParserTest {
    @Test fun expandedV1BatchAcceptsEveryProducerAndKeepsRepeatedActionsDistinct() {
        val body = expandedVectors.getString("acceptedExpandedBatchJson")
        assertTrue("expanded v1 batch", RemoteDiagnosticEventParser.validBatch(body.toByteArray()))
        val batch = JSONObject(body)
        val arrays = listOf(batch.getJSONArray("events"), batch.getJSONObject("logcat").getJSONArray("entries"))
        val accepted = arrays.flatMap { array ->
            (0 until array.length()).map { index ->
                val event = array.getJSONObject(index)
                requireNotNull(RemoteDiagnosticEventParser.parse(event.toString())) { event.getString("type") }
            }
        }
        val repeated = accepted.filter { it.json().optString("action") == "settings_change" }
        assertEquals(2, repeated.size)
        assertNotNull(repeated[0].occurrenceId)
        assertNotNull(repeated[1].occurrenceId)
        assertNotEquals(repeated[0].occurrenceId, repeated[1].occurrenceId)
        assertNotEquals(repeated[0].factKey(), repeated[1].factKey())
        assertEquals(repeated[0].json().apply { remove("occurrenceId") }.toString(),
            repeated[1].json().apply { remove("occurrenceId") }.toString())
        assertEquals("heating", ExpandedDiagnosticEvents.voiceActionCategory("heating"))
        assertEquals("param", ExpandedDiagnosticEvents.dispatchTarget("param"))
        assertEquals("other", ExpandedDiagnosticEvents.voiceActionCategory("synthetic unknown command id"))
        assertEquals("other", ExpandedDiagnosticEvents.dispatchTarget("synthetic unknown action kind"))
    }

    @Test fun expandedV1BatchAndEventParserRejectUnsafeFieldsAndValues() {
        val rejected = expandedVectors.getJSONArray("rejectedExpandedBatchJson")
        for (i in 0 until rejected.length()) {
            val fixture = rejected.getJSONObject(i)
            val name = fixture.getString("name")
            val body = fixture.getString("batchJson")
            assertFalse(name, RemoteDiagnosticEventParser.validBatch(body.toByteArray()))
            val events = JSONObject(body).getJSONArray("events")
            assertNull(name, RemoteDiagnosticEventParser.parse(events.getJSONObject(events.length() - 1).toString()))
        }
    }

    @Test fun `stats is a known navigate target`() {
        assertEquals("stats", ExpandedDiagnosticEvents.appActionTarget("navigate", "stats"))
    }

    @Test fun tailscaleRequestAndVpnStateFollowTheWireContract() {
        val sent = """{"type":"tailscale.request","atMs":16,"origin":"start","outcome":"sent"}"""
        val skipped = """{"type":"tailscale.request","atMs":17,"origin":"wake","outcome":"skipped","skipReason":"unpaired"}"""
        val state = """{"type":"vpn.state","atMs":18,"state":"up","change":"changed","previousStateMs":7000}"""
        val initial = """{"type":"vpn.state","atMs":18,"state":"down","change":"initial","previousStateMs":0}"""
        for (valid in listOf(sent, skipped, state, initial)) assertNotNull(valid, RemoteDiagnosticEventParser.parse(valid))
        for (origin in listOf("start", "wake", "network", "timer", "status")) {
            assertNotNull(origin, RemoteDiagnosticEventParser.parse(sent.replace("\"start\"", "\"$origin\"")))
        }
        for (outcome in listOf("sent", "receiver_missing", "send_failed", "error")) {
            assertNotNull(outcome, RemoteDiagnosticEventParser.parse(sent.replace("\"sent\"", "\"$outcome\"")))
        }
        for (reason in listOf("disabled", "invalid_endpoint", "unpaired", "awaiting_approval", "revoked", "identity_changed")) {
            assertNotNull(reason, RemoteDiagnosticEventParser.parse(skipped.replace("\"unpaired\"", "\"$reason\"")))
        }
        val rejected = mapOf(
            "unknownVpnOrigin" to sent.replace("\"start\"", "\"stale\""),
            "unknownVpnOutcome" to sent.replace("\"sent\"", "\"success\""),
            "skipReasonOnSent" to sent.replace("}", ",\"skipReason\":\"unpaired\"}"),
            "missingSkipReason" to skipped.replace(",\"skipReason\":\"unpaired\"", ""),
            "unknownSkipReason" to skipped.replace("\"unpaired\"", "\"synthetic reason\""),
            "extraVpnRequestKey" to sent.replace("}", ",\"host\":\"synthetic.example\"}"),
            "unknownVpnState" to state.replace("\"up\"", "\"connected\""),
            "unknownVpnChange" to state.replace("\"changed\"", "\"replayed\""),
            "initialWithDuration" to initial.replace("\"previousStateMs\":0", "\"previousStateMs\":5"),
            "negativeVpnDuration" to state.replace("7000", "-1"),
            "fractionalVpnDuration" to state.replace("7000", "1.5"),
            "missingVpnDuration" to state.replace(",\"previousStateMs\":7000", ""),
            "extraVpnStateKey" to state.replace("}", ",\"network\":\"tun0\"}"),
        )
        for ((name, line) in rejected) assertNull(name, RemoteDiagnosticEventParser.parse(line))
    }

    @Test fun tailscaleAndVpnEmittersProduceValidEvents() {
        val received = java.util.concurrent.LinkedBlockingQueue<RemoteDiagnosticEvent>()
        DiagnosticEmitters.install { received.offer(it) }
        try {
            DiagnosticEmitters.tailscaleRequest("start", "sent")
            DiagnosticEmitters.tailscaleRequest("wake", "skipped", "unpaired")
            DiagnosticEmitters.vpnState(up = true, initial = false, previousStateMs = 7000)
            DiagnosticEmitters.vpnState(up = false, initial = true, previousStateMs = 0)
            val events = (1..4).map { received.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!.json() }
            assertEquals(listOf("tailscale.request", "tailscale.request", "vpn.state", "vpn.state"), events.map { it.getString("type") })
            assertFalse(events[0].has("skipReason"))
            assertEquals("unpaired", events[1].getString("skipReason"))
            assertEquals("up", events[2].getString("state")); assertEquals("changed", events[2].getString("change"))
            assertEquals(7000L, events[2].getLong("previousStateMs"))
            assertEquals("down", events[3].getString("state")); assertEquals("initial", events[3].getString("change"))
        } finally { DiagnosticEmitters.install(null) }
    }

    @Test fun receiverCompatibilityVectors() {
        val vectors = JSONObject(javaClass.getResource("/diagnostics/receiver-vectors.json")!!.readText())
        assertTrue(RemoteDiagnosticEventParser.validBatch(vectors.getString("acceptedBatchJson").toByteArray()))
        val rejected = vectors.getJSONArray("rejectedBatchJson")
        for (i in 0 until rejected.length()) assertFalse("rejected $i", RemoteDiagnosticEventParser.validBatch(rejected.getString(i).toByteArray()))
    }
    @Test fun strictJsonSyntaxAndEventBoundaries() {
        val valid = """{"type":"voice.lifecycle","atMs":1,"state":"done","durationMs":0}"""
        assertNotNull(RemoteDiagnosticEventParser.parse(valid))
        for (invalid in listOf(valid + " trailing", valid.replace("\"type\"", "type"), valid.replace('"', '\''),
            valid.replace("\"durationMs\":0", "\"durationMs\":0.5"), valid.replace("\"durationMs\":0", "\"durationMs\":300001"),
            valid.replace("\"durationMs\":0", "\"durationMs\":0,\"text\":\"secret\""), valid.replace("\"atMs\":1", "\"atMs\":true"))) {
            assertNull(invalid, RemoteDiagnosticEventParser.parse(invalid))
        }
    }
    @Test fun emitterTemplatesRunOnIoAndNeverIncludeErrorMessages() {
        val received = java.util.concurrent.LinkedBlockingQueue<RemoteDiagnosticEvent>()
        val callerThread = Thread.currentThread().id
        val emitterThreads = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        DiagnosticEmitters.install { event -> emitterThreads.add(Thread.currentThread().id); received.offer(event) }
        try {
            DiagnosticEmitters.lifecycle("listening")
            for (backend in listOf("local_asr", "local_tts", "openrouter", "openclaw")) DiagnosticEmitters.request(backend, "load", 50)
            DiagnosticEmitters.failure("openclaw", IllegalArgumentException("SECRET"))
            DiagnosticEmitters.voiceFailure("speaking", object : java.io.IOException("SECRET") {})
            val events = (1..7).map { received.poll(5, java.util.concurrent.TimeUnit.SECONDS)!! }
            for (event in events) {
                org.junit.Assert.assertNotNull(RemoteDiagnosticEventParser.parse(event.json().toString()))
                assertFalse(event.json().toString().contains("SECRET"))
            }
            org.junit.Assert.assertEquals("Other", events.last().json().getString("exceptionClass"))
            assertTrue(emitterThreads.all { it != callerThread })
        } finally { DiagnosticEmitters.install(null) }
    }

    companion object {
        private val expandedVectors by lazy {
            // Load the same vectors as the Node acceptance tests, without a second checked-in copy.
            val script = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
                .map { it.resolve("tools/remote-diagnostics-receiver/test/receiver.test.mjs") }
                .first { it.isFile }
            val process = ProcessBuilder("node", script.absolutePath, "--expanded-fixtures")
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
            val body = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0) { "Receiver fixture export failed" }
            JSONObject(body)
        }
    }
}

class OpenRouterCallerDiagnosticTest {
    @Test fun callerEmitsMeasuredTimingAndSafeTransportFailure() = kotlinx.coroutines.runBlocking {
        val received = java.util.concurrent.LinkedBlockingQueue<RemoteDiagnosticEvent>()
        var fail = false
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            if (fail) throw java.io.IOException("SECRET exception")
            Thread.sleep(30)
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body("""{"choices":[{"message":{"content":"SECRET provider body"}}]}"""
                    .let { okhttp3.ResponseBody.create(null, it) }).build()
        }.build()
        val client = com.bydmate.app.data.remote.OpenRouterClient(http)
        DiagnosticEmitters.install { received.offer(it) }
        try {
            val messages = org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "SECRET transcript"))
            for (stream in listOf(false, true)) {
                if (stream) client.chatStream("https://example.invalid", "SECRET token", "SECRET model", messages, null) {}
                else client.chatRaw("https://example.invalid", "SECRET token", "SECRET model", messages, null)
                val event = received.poll(2, java.util.concurrent.TimeUnit.SECONDS)!!
                assertTrue(event.json().getLong("durationMs") >= 20)
                assertFalse(event.json().toString().contains("SECRET"))
            }
            fail = true
            assertTrue(client.chatRaw("https://example.invalid", "SECRET token", "SECRET model", messages, null).isFailure)
            val failure = received.poll(2, java.util.concurrent.TimeUnit.SECONDS)
            assertNotNull(failure)
            org.junit.Assert.assertEquals("connection.failure", failure!!.json().getString("type"))
            assertFalse(failure.json().toString().contains("SECRET"))
        } finally { DiagnosticEmitters.install(null) }
    }
}
