package com.bydmate.app.service

import com.bydmate.app.data.autoservice.AutoserviceClient
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.remote.IternioTelemetryClient
import com.bydmate.app.data.remote.WebhookTelemetryClient
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class LiveTelemetrySenderWebhookTest {

    private fun drivingData(soc: Int = 70): DiParsData = diParsData(soc = soc).copy(
        speed = 50,
        gear = 4,
    )

    private fun fakeSettings(initial: Map<String, String>): Pair<SettingsRepository, MutableMap<String, String>> {
        val store = initial.toMutableMap()
        val repo = mockk<SettingsRepository>(relaxed = true)
        coEvery { repo.getString(any(), any()) } answers {
            val key = firstArg<String>()
            val default = secondArg<String>()
            store[key] ?: default
        }
        coEvery { repo.getBatteryCapacity() } returns 72.9
        return repo to store
    }

    private fun buildTelemetryClient(): IternioTelemetryClient {
        val client = mockk<IternioTelemetryClient>(relaxed = true)
        every {
            client.buildTelemetry(any(), any(), any(), any(), any(), any(), any())
        } answers {
            val data = firstArg<DiParsData>()
            val ts = arg<Long>(6)
            JSONObject().put("soc", data.soc).put("utc", ts / 1000L)
        }
        return client
    }

    private fun buildSender(
        settings: SettingsRepository,
        scope: TestScope,
        iternio: IternioTelemetryClient,
        webhook: WebhookTelemetryClient,
        clock: () -> Long,
    ): LiveTelemetrySender = LiveTelemetrySender(
        settingsRepository = settings,
        serviceScope = scope,
        autoserviceClient = mockk<AutoserviceClient>(relaxed = true),
        iternioTelemetryClient = iternio,
        webhookTelemetryClient = webhook,
    ).apply {
        nowMs = clock
        locationFlow = MutableStateFlow(null)
    }

    @Test
    fun `slow webhook does not block ABRP and due webhook samples queue while webhook is in flight`() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        var clock = 10_000L
        val (settings, _) = fakeSettings(
            mapOf(
                SettingsRepository.KEY_ABRP_ENABLED to "true",
                SettingsRepository.KEY_ABRP_USER_TOKEN to "abrp-tok",
                SettingsRepository.KEY_WEBHOOK_ENABLED to "true",
                SettingsRepository.KEY_WEBHOOK_URL to "https://hook.example/a",
            ),
        )
        val abrpSent = mutableListOf<Long>()
        val iternio = buildTelemetryClient()
        coEvery { iternio.sendTelemetry(any(), any(), any()) } answers {
            abrpSent += arg<JSONObject>(2).getLong("utc")
            Result.success(Unit)
        }
        val firstWebhookGate = CompletableDeferred<Result<Unit>>()
        val webhookPosts = mutableListOf<String>()
        val webhook = mockk<WebhookTelemetryClient>()
        coEvery { webhook.sendBody(any(), any(), any()) } coAnswers {
            webhookPosts += arg<String>(2)
            if (webhookPosts.size == 1) firstWebhookGate.await() else Result.success(Unit)
        }
        val sender = buildSender(settings, scope, iternio, webhook) { clock }

        // Tick 1: starts both ABRP and blocking webhook POST.
        sender.maybeSendIternioTelemetry(drivingData(70), clock)
        scope.advanceUntilIdle()
        assertEquals(listOf(10L), abrpSent)
        assertEquals(1, webhookPosts.size)

        // Tick 2 (1 s later) while first webhook POST is blocked: ABRP still delivers, and the
        // slow-but-working webhook stages utc:11 rather than dumping it straight into the outage queue.
        clock = 11_000L
        sender.maybeSendIternioTelemetry(drivingData(69), clock)
        scope.advanceUntilIdle()
        assertEquals(listOf(10L, 11L), abrpSent)
        assertEquals(0, sender.webhookPendingCount)

        // Release first webhook POST as healthy: staged tick is discarded so a slow working link
        // never builds an unbounded backlog; next tick delivers utc:12 cleanly.
        firstWebhookGate.complete(Result.success(Unit))
        scope.advanceUntilIdle()
        assertEquals(0, sender.webhookPendingCount)

        clock = 12_000L
        sender.maybeSendIternioTelemetry(drivingData(68), clock)
        scope.advanceUntilIdle()
        assertEquals(0, sender.webhookPendingCount)
        assertEquals(2, webhookPosts.size)
        assertTrue(webhookPosts[1].contains("\"utc\":12"))
    }

    @Test
    fun `archive toggle defaults to true and turning it off prevents buffering`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        var clock = 10_000L
        val (settings, store) = fakeSettings(
            mapOf(
                SettingsRepository.KEY_WEBHOOK_ENABLED to "true",
                SettingsRepository.KEY_WEBHOOK_URL to "https://hook.example/a",
                // KEY_WEBHOOK_SEND_ARCHIVE intentionally omitted to verify default = true.
            ),
        )
        val webhook = mockk<WebhookTelemetryClient>()
        coEvery { webhook.sendBody(any(), any(), any()) } returns Result.failure(IOException("down"))

        val sender = LiveTelemetrySender(
            settingsRepository = settings,
            serviceScope = scope,
            autoserviceClient = mockk<AutoserviceClient>(relaxed = true),
            iternioTelemetryClient = buildTelemetryClient(),
            webhookTelemetryClient = webhook,
        ).apply {
            nowMs = { clock }
            locationFlow = MutableStateFlow(null)
        }

        sender.maybeSendIternioTelemetry(drivingData(70), clock)
        scope.advanceUntilIdle()
        assertEquals("default send_archive must buffer failed sample", 1, sender.webhookPendingCount)

        // Turn archive off: next tick clears buffer and does not enqueue further failed samples.
        store[SettingsRepository.KEY_WEBHOOK_SEND_ARCHIVE] = "false"
        clock = 75_000L
        sender.maybeSendIternioTelemetry(drivingData(69), clock)
        scope.advanceUntilIdle()
        assertEquals(0, sender.webhookPendingCount)
    }

    @Test
    fun `changing webhook url clears old buffered samples so they never go to the new server`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        var clock = 10_000L
        val (settings, store) = fakeSettings(
            mapOf(
                SettingsRepository.KEY_WEBHOOK_ENABLED to "true",
                SettingsRepository.KEY_WEBHOOK_URL to "https://server-a.example/hook",
                SettingsRepository.KEY_WEBHOOK_SEND_LOCATION to "true",
            ),
        )
        val delivered = mutableListOf<Pair<String, String>>()
        val webhook = mockk<WebhookTelemetryClient>()
        coEvery { webhook.sendBody(any(), any(), any()) } coAnswers {
            val url = firstArg<String>()
            val body = arg<String>(2)
            if (url.contains("server-a")) {
                Result.failure(IOException("server-a down"))
            } else {
                delivered += url to body
                Result.success(Unit)
            }
        }

        val sender = LiveTelemetrySender(
            settingsRepository = settings,
            serviceScope = scope,
            autoserviceClient = mockk<AutoserviceClient>(relaxed = true),
            iternioTelemetryClient = buildTelemetryClient(),
            webhookTelemetryClient = webhook,
        ).apply {
            nowMs = { clock }
            locationFlow = MutableStateFlow(null)
        }

        sender.maybeSendIternioTelemetry(drivingData(70), clock)
        scope.advanceUntilIdle()
        assertEquals(1, sender.webhookPendingCount)

        store[SettingsRepository.KEY_WEBHOOK_URL] = "https://server-b.example/hook"
        clock = 11_000L
        sender.maybeSendIternioTelemetry(drivingData(69), clock)
        scope.advanceUntilIdle()

        assertEquals(0, sender.webhookPendingCount)
        assertEquals(1, delivered.size)
        assertEquals("https://server-b.example/hook", delivered.single().first)
        assertTrue(delivered.single().second.contains("\"utc\":11"))
    }

    @Test
    fun `changing webhook url during a failing in-flight post neither leaks old sample nor cools down new server`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(dispatcher)
            var clock = 10_000L
            val (settings, store) = fakeSettings(
                mapOf(
                    SettingsRepository.KEY_WEBHOOK_ENABLED to "true",
                    SettingsRepository.KEY_WEBHOOK_URL to "https://server-a.example/hook",
                    SettingsRepository.KEY_WEBHOOK_SEND_LOCATION to "true",
                ),
            )
            val serverAGate = CompletableDeferred<Result<Unit>>()
            val delivered = mutableListOf<Pair<String, String>>()
            val webhook = mockk<WebhookTelemetryClient>()
            coEvery { webhook.sendBody(any(), any(), any()) } coAnswers {
                val url = firstArg<String>()
                val body = arg<String>(2)
                if (url.contains("server-a")) {
                    serverAGate.await()
                } else {
                    delivered += url to body
                    Result.success(Unit)
                }
            }

            val sender = LiveTelemetrySender(
                settingsRepository = settings,
                serviceScope = scope,
                autoserviceClient = mockk<AutoserviceClient>(relaxed = true),
                iternioTelemetryClient = buildTelemetryClient(),
                webhookTelemetryClient = webhook,
            ).apply {
                nowMs = { clock }
                locationFlow = MutableStateFlow(null)
            }

            // Start in-flight request to server A.
            sender.maybeSendIternioTelemetry(drivingData(70), clock)
            scope.advanceUntilIdle()

            // User switches to server B before server A times out.
            store[SettingsRepository.KEY_WEBHOOK_URL] = "https://server-b.example/hook"
            store[SettingsRepository.KEY_WEBHOOK_SEND_LOCATION] = "false"
            serverAGate.complete(Result.failure(IOException("server-a timeout")))
            scope.advanceUntilIdle()

            assertEquals("failed server-a payload must not enter queue for server-b", 0, sender.webhookPendingCount)

            // Next tick goes to server B immediately (no 60 s cooldown from server A's timeout).
            clock = 11_000L
            sender.maybeSendIternioTelemetry(drivingData(69), clock)
            scope.advanceUntilIdle()

            assertEquals(1, delivered.size)
            assertEquals("https://server-b.example/hook", delivered.single().first)
            assertTrue(delivered.single().second.contains("\"utc\":11"))
        }

    @Test
    fun `timed-out sample is flushed before newer samples buffered while it was in flight`() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        var clock = 10_000L
        val (settings, _) = fakeSettings(
            mapOf(
                SettingsRepository.KEY_WEBHOOK_ENABLED to "true",
                SettingsRepository.KEY_WEBHOOK_URL to "https://hook.example/a",
            ),
        )
        val firstGate = CompletableDeferred<Result<Unit>>()
        val posts = mutableListOf<String>()
        val webhook = mockk<WebhookTelemetryClient>()
        coEvery { webhook.sendBody(any(), any(), any()) } coAnswers {
            val body = arg<String>(2)
            posts += body
            if (posts.size == 1) firstGate.await() else Result.success(Unit)
        }
        val sender = buildSender(settings, scope, buildTelemetryClient(), webhook) { clock }

        // Tick 1 (utc:10) hangs; Tick 2 (utc:11) stages while Tick 1 is in flight; sub-interval
        // poll (11.2 s) must NOT stage a duplicate.
        sender.maybeSendIternioTelemetry(drivingData(70), clock)
        scope.advanceUntilIdle()
        clock = 11_000L
        sender.maybeSendIternioTelemetry(drivingData(69), clock)
        scope.advanceUntilIdle()
        clock = 11_200L
        sender.maybeSendIternioTelemetry(drivingData(69), clock)
        scope.advanceUntilIdle()

        // Tick 1 times out at t=25s; both utc:10 and utc:11 are now queued in chronological order.
        clock = 25_000L
        firstGate.complete(Result.failure(IOException("timeout")))
        scope.advanceUntilIdle()
        assertEquals(2, sender.webhookPendingCount)

        // After 60 s cooldown, fresh utc:85 succeeds and flushes utc:10 BEFORE utc:11.
        clock = 86_000L
        sender.maybeSendIternioTelemetry(drivingData(68), clock)
        scope.advanceUntilIdle()
        assertEquals(0, sender.webhookPendingCount)
        assertEquals(4, posts.size)
        assertTrue("fresh goes first: ${posts[1]}", posts[1].contains("\"utc\":86"))
        assertTrue("older timed-out utc:10 must precede utc:11: ${posts[2]}", posts[2].contains("\"utc\":10"))
        assertTrue("newer utc:11 follows utc:10: ${posts[3]}", posts[3].contains("\"utc\":11"))
    }

    @Test
    fun `in-flight sample built for server A is dropped when URL switches to B mid-build`() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        var clock = 10_000L
        val (settings, store) = fakeSettings(
            mapOf(
                SettingsRepository.KEY_WEBHOOK_ENABLED to "true",
                SettingsRepository.KEY_WEBHOOK_URL to "https://server-a.example/hook",
                SettingsRepository.KEY_WEBHOOK_SEND_LOCATION to "true",
            ),
        )
        val firstGate = CompletableDeferred<Result<Unit>>()
        val buildGate = CompletableDeferred<Double>()
        var capCalls = 0
        coEvery { settings.getBatteryCapacity() } coAnswers {
            if (++capCalls == 2) buildGate.await() else 72.9
        }
        val delivered = mutableListOf<Pair<String, String>>()
        val webhook = mockk<WebhookTelemetryClient>()
        coEvery { webhook.sendBody(any(), any(), any()) } coAnswers {
            val url = firstArg<String>()
            val body = arg<String>(2)
            if (url.contains("server-a")) {
                firstGate.await()
            } else {
                delivered += url to body
                Result.success(Unit)
            }
        }
        val sender = buildSender(settings, scope, buildTelemetryClient(), webhook) { clock }

        // Tick 1 starts in-flight POST to server A.
        sender.maybeSendIternioTelemetry(drivingData(70), clock)
        scope.advanceUntilIdle()

        // Tick 2 starts enqueueWebhookInFlight with server A settings, suspends during buildWebhookBody.
        clock = 11_000L
        sender.maybeSendIternioTelemetry(drivingData(69), clock)
        scope.advanceUntilIdle()

        // While Tick 2 is suspended building body A, user switches to server B and Tick 1 fails.
        store[SettingsRepository.KEY_WEBHOOK_URL] = "https://server-b.example/hook"
        store[SettingsRepository.KEY_WEBHOOK_SEND_LOCATION] = "false"
        firstGate.complete(Result.failure(IOException("server-a down")))
        scope.advanceUntilIdle()

        // Now Tick 2 finishes building body A: atomic scope check must reject it.
        buildGate.complete(72.9)
        scope.advanceUntilIdle()
        assertEquals("stale server-a body must not enter server-b queue", 0, sender.webhookPendingCount)

        // Server B receives only fresh utc:12.
        clock = 12_000L
        sender.maybeSendIternioTelemetry(drivingData(68), clock)
        scope.advanceUntilIdle()
        assertEquals(1, delivered.size)
        assertEquals("https://server-b.example/hook", delivered.single().first)
        assertTrue(delivered.single().second.contains("\"utc\":12"))
    }

    @Test
    fun `parked state drains more than 10 archived samples in a single recovery tick`() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        var clock = 10_000L
        val (settings, _) = fakeSettings(
            mapOf(
                SettingsRepository.KEY_WEBHOOK_ENABLED to "true",
                SettingsRepository.KEY_WEBHOOK_URL to "https://hook.example/a",
            ),
        )
        var serverUp = false
        val posts = mutableListOf<String>()
        val webhook = mockk<WebhookTelemetryClient>()
        coEvery { webhook.sendBody(any(), any(), any()) } coAnswers {
            if (!serverUp) {
                Result.failure(IOException("down"))
            } else {
                posts += arg<String>(2)
                Result.success(Unit)
            }
        }
        val sender = buildSender(settings, scope, buildTelemetryClient(), webhook) { clock }

        // Accumulate 15 samples during a 15-second driving outage.
        for (i in 0 until 15) {
            sender.maybeSendIternioTelemetry(drivingData(70), clock)
            scope.advanceUntilIdle()
            clock += 1_000L
        }
        assertEquals(15, sender.webhookPendingCount)

        // Car parks (gear=1, speed=0) after cooldown expires: one parked tick drains all 15 (> 10).
        serverUp = true
        clock = 80_000L
        val parked = diParsData(soc = 70).copy(speed = 0, gear = 1)
        sender.maybeSendIternioTelemetry(parked, clock)
        scope.advanceUntilIdle()

        assertEquals("parked tick must drain >10 buffered samples", 0, sender.webhookPendingCount)
        assertEquals(16, posts.size)
    }

    @Test
    fun `slow mobile server after outage still drains buffered points monotonically while driving`() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        var clock = 10_000L
        val (settings, _) = fakeSettings(
            mapOf(
                SettingsRepository.KEY_WEBHOOK_ENABLED to "true",
                SettingsRepository.KEY_WEBHOOK_URL to "https://hook.example/a",
            ),
        )
        var serverUp = false
        val webhook = mockk<WebhookTelemetryClient>()
        coEvery { webhook.sendBody(any(), any(), any()) } coAnswers {
            if (!serverUp) {
                Result.failure(IOException("tunnel"))
            } else {
                // Slow 1.5 s server response (> 1 s driving interval).
                clock += 1_500L
                Result.success(Unit)
            }
        }
        val sender = buildSender(settings, scope, buildTelemetryClient(), webhook) { clock }

        // Outage builds 3 buffered points.
        for (i in 0 until 3) {
            sender.maybeSendIternioTelemetry(drivingData(70 - i), clock)
            scope.advanceUntilIdle()
            clock += 1_000L
        }
        assertEquals(3, sender.webhookPendingCount)

        // Link recovers slowly (1.5 s per POST): 3 ticks drain 3 -> 2 -> 1 -> 0 monotonically.
        serverUp = true
        clock = 80_000L
        for (expectedRemaining in listOf(2, 1, 0)) {
            sender.maybeSendIternioTelemetry(drivingData(65), clock)
            scope.advanceUntilIdle()
            assertEquals(expectedRemaining, sender.webhookPendingCount)
            clock += 1_000L
        }
    }

    @Test
    fun `toggling archive or location off then back on between parked ticks still clears queued GPS samples`() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        var clock = 40_000L
        val settings = SettingsRepository(com.bydmate.app.data.local.dao.FakeSettingsDao(), mockk(relaxed = true))
        settings.setStrings(
            mapOf(
                SettingsRepository.KEY_WEBHOOK_ENABLED to "true",
                SettingsRepository.KEY_WEBHOOK_URL to "https://hook.example/a",
                SettingsRepository.KEY_WEBHOOK_SEND_LOCATION to "true",
                SettingsRepository.KEY_WEBHOOK_SEND_ARCHIVE to "true",
            ),
        )
        var serverUp = false
        val postedBodies = mutableListOf<String>()
        val webhook = mockk<WebhookTelemetryClient>()
        coEvery { webhook.sendBody(any(), any(), any()) } answers {
            if (!serverUp) Result.failure(IOException("down"))
            else { postedBodies += arg<String>(2); Result.success(Unit) }
        }
        val gpsFix = mockk<android.location.Location>(relaxed = true) {
            every { latitude } returns 53.9
            every { longitude } returns 27.5
            every { time } answers { clock }
        }
        val sender = buildSender(settings, scope, buildTelemetryClient(), webhook) { clock }.apply {
            locationFlow = MutableStateFlow(gpsFix)
        }
        val parked = diParsData(soc = 70).copy(speed = 0, gear = 1)

        // Archive OFF -> ON between parked ticks WITHOUT touching webhookPendingCount.
        sender.maybeSendIternioTelemetry(parked, clock)
        scope.advanceUntilIdle()
        settings.setString(SettingsRepository.KEY_WEBHOOK_SEND_ARCHIVE, "false")
        settings.setString(SettingsRepository.KEY_WEBHOOK_SEND_ARCHIVE, "true")
        serverUp = true
        clock += 65_000L
        sender.maybeSendIternioTelemetry(parked.copy(soc = 69), clock)
        scope.advanceUntilIdle()
        assertEquals("only the fresh sample may be delivered after off -> on", 1, postedBodies.size)
        assertTrue(postedBodies.single().contains("\"soc\":69"))

        // Location sharing OFF -> ON between parked ticks.
        postedBodies.clear()
        serverUp = false
        clock += 35_000L
        sender.maybeSendIternioTelemetry(parked.copy(soc = 68), clock)
        scope.advanceUntilIdle()
        settings.setString(SettingsRepository.KEY_WEBHOOK_SEND_LOCATION, "false")
        settings.setString(SettingsRepository.KEY_WEBHOOK_SEND_LOCATION, "true")
        serverUp = true
        clock += 65_000L
        sender.maybeSendIternioTelemetry(parked.copy(soc = 67), clock)
        scope.advanceUntilIdle()
        assertEquals("location off -> on must not deliver queued GPS sample", 1, postedBodies.size)
        assertTrue(postedBodies.single().contains("\"soc\":67"))
    }

    @Test
    fun `off then on mid-flight aborts archive flush and rejects stale in-flight enqueue`() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        var clock = 10_000L
        val settings = SettingsRepository(
            com.bydmate.app.data.local.dao.FakeSettingsDao(),
            mockk(relaxed = true),
        )
        settings.setString(SettingsRepository.KEY_WEBHOOK_ENABLED, "true")
        settings.setString(SettingsRepository.KEY_WEBHOOK_URL, "https://hook.example/a")
        settings.setString(SettingsRepository.KEY_WEBHOOK_SEND_LOCATION, "true")
        settings.setString(SettingsRepository.KEY_WEBHOOK_SEND_ARCHIVE, "true")

        var serverUp = false
        val firstRecoverySent = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Unit>()
        val postedBodies = mutableListOf<String>()
        val webhook = mockk<WebhookTelemetryClient>()
        coEvery { webhook.sendBody(any(), any(), any()) } coAnswers {
            val body = arg<String>(2)
            if (!serverUp) {
                Result.failure(IOException("down"))
            } else {
                postedBodies += body
                if (postedBodies.size == 1) {
                    firstRecoverySent.complete(Unit)
                    releaseRecovery.await()
                }
                Result.success(Unit)
            }
        }
        val sender = buildSender(settings, scope, buildTelemetryClient(), webhook) { clock }

        // Build 2 queued GPS samples during outage.
        sender.maybeSendIternioTelemetry(drivingData(70), clock)
        scope.advanceUntilIdle()
        clock = 75_000L
        sender.maybeSendIternioTelemetry(drivingData(69), clock)
        scope.advanceUntilIdle()
        assertEquals(2, sender.webhookPendingCount)

        // Link recovers: live sample (soc=68) starts posting and suspends BEFORE archive flush begins.
        serverUp = true
        clock = 140_000L
        sender.maybeSendIternioTelemetry(drivingData(68), clock)
        scope.advanceUntilIdle()
        firstRecoverySent.await()

        // While live sample is suspended in-flight, user toggles location OFF -> ON (bumps epoch)
        // AND a concurrent driving tick arrives (tries to enqueueInFlight).
        settings.setString(SettingsRepository.KEY_WEBHOOK_SEND_LOCATION, "false")
        settings.setString(SettingsRepository.KEY_WEBHOOK_SEND_LOCATION, "true")
        clock = 141_000L
        sender.maybeSendIternioTelemetry(drivingData(67), clock)
        releaseRecovery.complete(Unit)
        scope.advanceUntilIdle()

        assertEquals("archive flush must abort after mid-flight off -> on", 1, postedBodies.size)
        assertTrue(postedBodies.single().contains("\"soc\":68"))
        assertEquals("outbox must remain empty after mid-flight off -> on", 0, sender.webhookPendingCount)
    }

    @Test
    fun `off then on before launched webhook coroutine executes drops the pre-reset sample`() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        var clock = 40_000L
        val settings = SettingsRepository(com.bydmate.app.data.local.dao.FakeSettingsDao(), mockk(relaxed = true))
        settings.setStrings(
            mapOf(
                SettingsRepository.KEY_WEBHOOK_ENABLED to "true",
                SettingsRepository.KEY_WEBHOOK_URL to "https://hook.example/a",
                SettingsRepository.KEY_WEBHOOK_SEND_LOCATION to "true",
                SettingsRepository.KEY_WEBHOOK_SEND_ARCHIVE to "true",
            ),
        )
        val postedBodies = mutableListOf<String>()
        val webhook = mockk<WebhookTelemetryClient>()
        coEvery { webhook.sendBody(any(), any(), any()) } answers {
            postedBodies += arg<String>(2)
            Result.success(Unit)
        }
        val sender = buildSender(settings, scope, buildTelemetryClient(), webhook) { clock }

        // Enqueue coroutine onto StandardTestDispatcher without advancing yet, then toggle OFF -> ON
        // before the launched coroutine runs.
        sender.maybeSendIternioTelemetry(drivingData(70), clock)
        settings.setString(SettingsRepository.KEY_WEBHOOK_SEND_LOCATION, "false")
        settings.setString(SettingsRepository.KEY_WEBHOOK_SEND_LOCATION, "true")
        scope.advanceUntilIdle()

        assertTrue("sample accepted before OFF -> ON must be dropped before posting", postedBodies.isEmpty())
    }
}
