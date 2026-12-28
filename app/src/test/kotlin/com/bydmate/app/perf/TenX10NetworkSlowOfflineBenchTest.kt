package com.bydmate.app.perf

import com.bydmate.app.agent.AgentMessage
import com.bydmate.app.agent.LlmAgentBackend
import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.SettlementSearchClient
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.charging.ChargerSearchClient
import com.bydmate.app.data.loop.SharedAdaptiveLoop
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.AlicePollingManager
import com.bydmate.app.data.remote.IternioTelemetryClient
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.remote.WebhookAcceptOptions
import com.bydmate.app.data.remote.WebhookOutbox
import com.bydmate.app.data.remote.WebhookScope
import com.bydmate.app.data.remote.WebhookSendQueue
import com.bydmate.app.data.remote.WebhookTelemetryClient
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.VehicleApi
import com.bydmate.app.di.AppModule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX10NetworkSlowOfflineBenchTest {

    @Test
    fun b10_networkUnderBadConditions() = runBlocking {
        val prodHttp = AppModule.provideOkHttpClient()
        benchWebhookOutbox(prodHttp)
        benchWebhookQueueAndTimeouts(prodHttp)
        benchAliceBackoff(prodHttp)
        benchAliceHungCancel(prodHttp)
        benchLlmBlackholeFailover(prodHttp)
        benchSettlementSearch(prodHttp)
        benchChargerSearch(prodHttp)
    }

    private suspend fun benchWebhookOutbox(prodHttp: OkHttpClient) {
        val webhookServer = MockWebServer()
        webhookServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody("ok").setHeadersDelay(300, TimeUnit.MILLISECONDS)
        }
        webhookServer.start()
        try {
            val url = webhookServer.url("/webhook").toString()
            val scope = WebhookScope(url = url, sendLocation = false, resetEpoch = 1L)
            val queue = WebhookSendQueue()
            for (i in 0 until 50) {
                queue.enqueue("{\"seq\":$i,\"soc\":70}", tsMs = 1_000_000L + i * 1000L)
            }
            val outbox = WebhookOutbox(queue = queue, now = System::currentTimeMillis)
            outbox.syncConfig(enabled = true, url = url, sendLocation = false, sendArchive = true, resetEpoch = 1L)
            val client = WebhookTelemetryClient(prodHttp)

            var totalFlushed = 0
            var ticks = 0
            val tStart = System.nanoTime()
            while (outbox.pendingCount > 0 && ticks < 25) {
                val tickStart = System.currentTimeMillis()
                val res = outbox.accept(
                    payload = "{\"live\":$ticks}",
                    options = WebhookAcceptOptions(
                        sendArchive = true,
                        maxFlushPerTick = WebhookOutbox.DEFAULT_FLUSH_BATCH,
                        sampleScope = scope,
                        sampleTimeMs = tickStart,
                        flushDeadlineMs = tickStart + 1000L,
                    ),
                ) { body -> client.sendBody(url, null, body) }
                totalFlushed += res.flushed
                ticks++
            }
            val elapsedSec = (System.nanoTime() - tStart) / 1_000_000_000.0
            val eventsPerSec = totalFlushed / elapsedSec
            val extrap1000Sec = 1000.0 / eventsPerSec

            BaselineMetrics.emit("B10_WEBHOOK", "outbox_50_flushed", totalFlushed)
            BaselineMetrics.emit("B10_WEBHOOK", "outbox_50_ticks", ticks)
            BaselineMetrics.emit("B10_WEBHOOK", "outbox_50_elapsed_s", BaselineMetrics.fmt2(elapsedSec))
            BaselineMetrics.emit("B10_WEBHOOK", "catchup_rate_events_per_s", BaselineMetrics.fmt2(eventsPerSec))
            BaselineMetrics.emit("B10_WEBHOOK", "extrapolated_1000_events_s", BaselineMetrics.fmt1(extrap1000Sec))
            assertEquals(50, totalFlushed)
            assertTrue("Expected <= 10 catch-up ticks (was 17 serial), got $ticks", ticks <= 10)
            assertTrue("Expected >= 4.5 events/s, got $eventsPerSec", eventsPerSec >= 4.5)
        } finally {
            webhookServer.shutdown()
        }
    }

    private fun benchWebhookQueueAndTimeouts(prodHttp: OkHttpClient) {
        val fullQueue = WebhookSendQueue(capacity = 1000)
        for (i in 0 until 1000) {
            fullQueue.enqueue("{\"seq\":$i,\"soc\":75,\"lat\":53.9,\"lon\":27.56}", tsMs = i.toLong())
        }
        val allocQ0 = BaselineMetrics.threadAllocatedBytes()
        val tQ0 = System.nanoTime()
        var peekSum = 0
        repeat(1000) {
            peekSum += fullQueue.peek(WebhookOutbox.DEFAULT_FLUSH_BATCH).size
        }
        val queuePeekMs = (System.nanoTime() - tQ0) / 1_000_000.0
        val queuePeekAllocMb = (BaselineMetrics.threadAllocatedBytes() - allocQ0) / (1024.0 * 1024.0)
        assertEquals(10_000, peekSum)
        BaselineMetrics.emit("B10_WEBHOOK", "queue_peek10_1000x1000_ms", BaselineMetrics.fmt2(queuePeekMs))
        BaselineMetrics.emit("B10_WEBHOOK", "queue_peek10_1000x1000_alloc_mb", BaselineMetrics.fmt4(queuePeekAllocMb))

        val webhookClient = WebhookTelemetryClient(prodHttp)
        val iternioClient = IternioTelemetryClient(
            prodHttp,
            mockk<VehicleKindMonitor> { every { kind } returns MutableStateFlow(VehicleKind.EV) },
        )
        val wHttp = webhookClient.telemetryClient
        val iHttp = iternioClient.telemetryClient
        assertTrue(wHttp.connectionPool === prodHttp.connectionPool)
        assertTrue(iHttp.connectionPool === prodHttp.connectionPool)
        assertEquals(5_000, wHttp.connectTimeoutMillis)
        assertEquals(5_000, wHttp.readTimeoutMillis)
        assertEquals(5_000, wHttp.writeTimeoutMillis)
        assertEquals(8_000, wHttp.callTimeoutMillis)
        assertEquals(8_000, iHttp.callTimeoutMillis)
        BaselineMetrics.emit("B10_WEBHOOK", "client_connect_timeout_ms", wHttp.connectTimeoutMillis)
        BaselineMetrics.emit("B10_WEBHOOK", "client_read_timeout_ms", wHttp.readTimeoutMillis)
        BaselineMetrics.emit("B10_WEBHOOK", "client_write_timeout_ms", wHttp.writeTimeoutMillis)
        BaselineMetrics.emit("B10_WEBHOOK", "client_call_timeout_ms", wHttp.callTimeoutMillis)
    }

    private suspend fun benchAliceBackoff(prodHttp: OkHttpClient) {
        val aliceServer = MockWebServer()
        val alice503Count = AtomicInteger(0)
        aliceServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                alice503Count.incrementAndGet()
                return MockResponse().setResponseCode(503)
            }
        }
        aliceServer.start()
        try {
            val alice = newAlice(aliceServer.url("").toString().trimEnd('/'), prodHttp)
            val pollClientField = AlicePollingManager::class.java.getDeclaredField("pollClient").apply {
                isAccessible = true
            }
            val pollClient = pollClientField.get(alice) as OkHttpClient
            val separatePool = pollClient.connectionPool !== prodHttp.connectionPool

            BaselineMetrics.emit("B10_ALICE", "separate_okhttp_pool", separatePool)
            BaselineMetrics.emit("B10_ALICE", "connect_timeout_ms", pollClient.connectTimeoutMillis)
            BaselineMetrics.emit("B10_ALICE", "read_timeout_ms", pollClient.readTimeoutMillis)
            BaselineMetrics.emit("B10_ALICE", "call_timeout_ms", pollClient.callTimeoutMillis)
            assertFalse("Alice pollClient must reuse shared OkHttp connection pool", separatePool)
            assertEquals(5_000, pollClient.callTimeoutMillis)

            alice.start()
            delay(5500)
            alice.stop()
            val retries503 = alice503Count.get()
            BaselineMetrics.emit("B10_ALICE", "retries_on_503_in_5_5s", retries503)
            assertTrue("Expected <= 2 retries in 5.5s with backoff, got $retries503", retries503 <= 2)
        } finally {
            aliceServer.shutdown()
        }
    }

    private suspend fun benchAliceHungCancel(prodHttp: OkHttpClient) = runBlocking {
        val hungServer = MockWebServer()
        val reqArrived = CountDownLatch(1)
        hungServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                reqArrived.countDown()
                return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
        }
        hungServer.start()
        try {
            val alice = newAlice(hungServer.url("").toString().trimEnd('/'), prodHttp)
            val tStopTest = System.nanoTime()
            val pollJob = async(Dispatchers.IO) { runCatching { alice.poll() } }
            assertTrue("Hung server should receive poll request", reqArrived.await(2, TimeUnit.SECONDS))
            val tCancel0 = System.nanoTime()
            pollJob.cancel()
            pollJob.join()
            val stopUnblockMs = (System.nanoTime() - tCancel0) / 1_000_000.0
            val totalHungMs = (System.nanoTime() - tStopTest) / 1_000_000.0
            BaselineMetrics.emit("B10_ALICE", "hung_poll_cancel_unblock_ms", BaselineMetrics.fmt2(stopUnblockMs))
            BaselineMetrics.emit("B10_ALICE", "hung_poll_total_ms", BaselineMetrics.fmt2(totalHungMs))
            assertTrue("Expected cancel unblock < 500 ms, got ${stopUnblockMs}ms", stopUnblockMs < 500.0)
        } finally {
            hungServer.shutdown()
        }
    }

    private fun newAlice(baseUrl: String, prodHttp: OkHttpClient): AlicePollingManager {
        val aliceSettings = mockk<SettingsRepository>(relaxed = true) {
            coEvery { getString(SettingsRepository.KEY_ALICE_ENDPOINT, "") } returns baseUrl
            coEvery { getString(SettingsRepository.KEY_ALICE_API_KEY, "") } returns "key"
        }
        val fakeLoop = mockk<SharedAdaptiveLoop>(relaxed = true) {
            every { flow } returns MutableStateFlow(diParsData())
        }
        return AlicePollingManager(
            settingsRepository = aliceSettings,
            sharedAdaptiveLoop = fakeLoop,
            vehicleApi = mockk<VehicleApi>(relaxed = true),
            actionDispatcher = mockk<ActionDispatcher>(relaxed = true),
            httpClient = prodHttp,
        )
    }

    private suspend fun benchLlmBlackholeFailover(prodHttp: OkHttpClient) {
        val primaryLlm = MockWebServer()
        primaryLlm.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        primaryLlm.start()
        val fallbackLlm = MockWebServer()
        val fallbackHits = AtomicInteger(0)
        fallbackLlm.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                fallbackHits.incrementAndGet()
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setHeadersDelay(100, TimeUnit.MILLISECONDS)
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}\n\n" +
                            "data: [DONE]\n\n"
                    )
            }
        }
        fallbackLlm.start()
        try {
            val resolver = mockk<LlmConnectionResolver> {
                coEvery { primary() } returns LlmConnection(
                    id = LlmConnectionResolver.ID_CUSTOM,
                    label = "primary",
                    baseUrl = primaryLlm.url("/v1").toString(),
                    apiKey = "k1",
                    model = "m1",
                )
                coEvery { fallback() } returns LlmConnection(
                    id = LlmConnectionResolver.ID_CUSTOM,
                    label = "fallback",
                    baseUrl = fallbackLlm.url("/v1").toString(),
                    apiKey = "k2",
                    model = "m2",
                )
            }
            val backend = LlmAgentBackend(OpenRouterClient(prodHttp), resolver)
            val tLlm0 = System.nanoTime()
            val llmRes = backend.chat(
                messages = listOf(AgentMessage.User("ping")),
                tools = null,
                onDelta = {},
            )
            val llmElapsedMs = (System.nanoTime() - tLlm0) / 1_000_000.0
            BaselineMetrics.emit("B10_LLM", "primary_blackhole_elapsed_ms", BaselineMetrics.fmt2(llmElapsedMs))
            BaselineMetrics.emit("B10_LLM", "primary_blackhole_succeeded", llmRes.isSuccess)
            BaselineMetrics.emit("B10_LLM", "fallback_hits", fallbackHits.get())
            assertTrue("Expected LLM fallback to succeed", llmRes.isSuccess)
            assertEquals(1, fallbackHits.get())
            assertTrue("Expected failover <= 12000 ms, got ${llmElapsedMs}ms", llmElapsedMs <= 12_000.0)
        } finally {
            primaryLlm.shutdown()
            fallbackLlm.shutdown()
        }
    }

    private suspend fun benchSettlementSearch(prodHttp: OkHttpClient) {
        val over1 = MockWebServer()
        over1.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeadersDelay(4100, TimeUnit.MILLISECONDS)
                .setBody("{\"elements\":[]}")
        )
        over1.start()
        val over2 = MockWebServer()
        over2.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeadersDelay(200, TimeUnit.MILLISECONDS)
                .setBody(
                    "{\"elements\":[{\"type\":\"node\",\"lat\":53.9,\"lon\":27.56," +
                        "\"tags\":{\"name\":\"Minsk\",\"place\":\"city\"}}]}"
                )
        )
        over2.start()
        try {
            val settlement = SettlementSearchClient(prodHttp).apply {
                endpoints = listOf(over1.url("/api/interpreter").toString(), over2.url("/api/interpreter").toString())
            }
            val tSet0 = System.nanoTime()
            val setRes = settlement.search(53.9, 27.56, 5000, 30000)
            val setMs = (System.nanoTime() - tSet0) / 1_000_000.0
            assertTrue("SettlementSearchClient should succeed on secondary", setRes.isSuccess)
            BaselineMetrics.emit("B10_MAPS", "settlement_overpass_stall4100_fallback200_ms", BaselineMetrics.fmt2(setMs))
            assertTrue("Expected hedged Overpass <= 3500 ms, got ${setMs}ms", setMs <= 3_500.0)
        } finally {
            over1.shutdown()
            over2.shutdown()
        }
    }

    private suspend fun benchChargerSearch(prodHttp: OkHttpClient) {
        val betaServer = MockWebServer()
        val padStation = "{\"name\":\"St\",\"address\":\"Addr\",\"latitude\":53.9,\"longitude\":27.56,\"connectors\":[]},"
        val bigBody = buildString(3_700_000) {
            append("0:{\"stations\":[")
            repeat(42_000) { append(padStation) }
            append("{\"name\":\"Last\",\"address\":\"Addr\",\"latitude\":53.9,\"longitude\":27.56,\"connectors\":[]}]}")
        }
        betaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setBody(bigBody)
                    .throttleBody(60L * 1024L, 1, TimeUnit.SECONDS)
        }
        betaServer.start()

        val malankaServer = MockWebServer()
        malankaServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(200, TimeUnit.MILLISECONDS)
                    .setBody(
                        "[{\"name\":\"Malanka 1\",\"address\":\"Minsk\"," +
                            "\"latitude\":53.9001,\"longitude\":27.5601,\"status\":\"AVAILABLE\"}]"
                    )
        }
        malankaServer.start()
        try {
            val charger = ChargerSearchClient(prodHttp).apply {
                beta.url = betaServer.url("/map").toString()
                gateway.baseUrl = malankaServer.url("/api/v1/").toString()
            }
            val tChg0 = System.nanoTime()
            val chgRes = charger.find(53.9, 27.56, 5000, ChargeConnector.GBT)
            val chgMs = (System.nanoTime() - tChg0) / 1_000_000.0
            assertTrue("ChargerSearchClient should succeed via Malanka fallback", chgRes.isSuccess)
            BaselineMetrics.emit("B10_MAPS", "charger_beta_3_6mb_60kbps_vs_malanka200_ms", BaselineMetrics.fmt2(chgMs))
            BaselineMetrics.emit("B10_MAPS", "charger_answering_source", chgRes.getOrThrow().source.code)
            assertTrue("Expected raced charger failover <= 3800 ms, got ${chgMs}ms", chgMs <= 3_800.0)

            val tChgRepeat0 = System.nanoTime()
            val chgRepeatRes = charger.find(53.9, 27.56, 5000, ChargeConnector.GBT)
            val chgRepeatMs = (System.nanoTime() - tChgRepeat0) / 1_000_000.0
            assertTrue("Repeat charger call should succeed via Malanka", chgRepeatRes.isSuccess)
            BaselineMetrics.emit("B10_MAPS", "charger_repeat_call_cooldown_ms", BaselineMetrics.fmt2(chgRepeatMs))
            assertTrue("Expected repeat call <= 1500 ms, got ${chgRepeatMs}ms", chgRepeatMs <= 1_500.0)
        } finally {
            betaServer.shutdown()
            malankaServer.shutdown()
        }
    }
}
