package com.bydmate.app.data.remote

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class WebhookOutboxTest {

    private var nowMs = 1_000L
    private val outbox = WebhookOutbox(now = { nowMs })

    @Test fun `an accepted sample with an empty buffer is one post`() = runTest {
        val sent = mutableListOf<String>()

        val outcome = outbox.accept("fresh") { sent += it; Result.success(Unit) }

        assertEquals(listOf("fresh"), sent)
        assertTrue(outcome.freshAccepted)
        assertEquals(0, outcome.pending)
        assertEquals(0, outcome.flushed)
        assertFalse(outcome.held)
    }

    @Test fun `a failed sample is queued and the buffer is not posted in the same attempt`() = runTest {
        val seeded = outbox.accept("old") { Result.failure(IOException("down")) }
        nowMs = seeded.cooldownUntilMs
        val sent = mutableListOf<String>()

        val outcome = outbox.accept("fresh") { sent += it; Result.failure(IOException("still down")) }

        assertEquals(listOf("fresh"), sent)
        assertFalse(outcome.freshAccepted)
        assertEquals(2, outcome.pending)
        assertEquals(nowMs + WebhookOutbox.COOLDOWN_MS, outcome.cooldownUntilMs)
        assertEquals("still down", outcome.failureMessage)
    }

    @Test fun `samples due during the cooldown are held and not posted`() = runTest {
        val failed = outbox.accept("old") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs - 1
        val sent = mutableListOf<String>()

        val held = outbox.accept("held") { sent += it; Result.success(Unit) }

        assertTrue(sent.isEmpty())
        assertTrue(held.held)
        assertFalse(held.freshAccepted)
        assertEquals(2, held.pending)
        assertEquals(failed.cooldownUntilMs, held.cooldownUntilMs)
    }

    @Test fun `archive sending off clears existing buffer and does not accumulate during outages`() = runTest {
        val failed = outbox.accept("old", WebhookAcceptOptions(sendArchive = true)) { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs
        val sent = mutableListOf<String>()

        val skipped = outbox.accept("fresh", WebhookAcceptOptions(sendArchive = false)) { sent += it; Result.success(Unit) }

        assertEquals(listOf("fresh"), sent)
        assertTrue(skipped.freshAccepted)
        assertEquals(0, skipped.flushed)
        assertEquals(0, skipped.pending)
        assertFalse(skipped.catchUp)

        val droppedOnFail = outbox.accept("failWhileOff", WebhookAcceptOptions(sendArchive = false)) {
            Result.failure(IOException("down"))
        }
        assertFalse(droppedOnFail.freshAccepted)
        assertEquals(0, droppedOnFail.pending)

        nowMs = droppedOnFail.cooldownUntilMs
        val later = mutableListOf<String>()
        val next = outbox.accept("next", WebhookAcceptOptions(sendArchive = true)) { later += it; Result.success(Unit) }
        assertEquals(listOf("next"), later)
        assertEquals(0, next.flushed)
    }

    @Test fun `a failed sample goes out immediately after the next accepted one`() = runTest {
        val failed = outbox.accept("old") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs
        val sent = mutableListOf<String>()

        val outcome = outbox.accept("fresh") { sent += it; Result.success(Unit) }

        assertEquals(listOf("fresh", "old"), sent)
        assertTrue(outcome.freshAccepted)
        assertEquals(1, outcome.flushed)
        assertEquals(0, outcome.pending)
    }

    @Test fun `the next accepted sample is followed by buffered samples oldest first within batch limit`() = runTest {
        val failed = outbox.accept("a") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs - 1
        outbox.accept("b") { error("must not post while cooling down") }
        outbox.accept("c") { error("must not post while cooling down") }
        nowMs = failed.cooldownUntilMs
        val firstBatch = mutableListOf<String>()

        val outcome1 = outbox.accept("fresh1", WebhookAcceptOptions(maxFlushPerTick = 2)) {
            firstBatch += it; Result.success(Unit)
        }

        assertEquals(listOf("fresh1", "a", "b"), firstBatch)
        assertTrue(outcome1.freshAccepted)
        assertEquals(2, outcome1.flushed)
        assertEquals(1, outcome1.pending)
        assertNull(outcome1.failureMessage)

        val secondBatch = mutableListOf<String>()
        val outcome2 = outbox.accept("fresh2", WebhookAcceptOptions(maxFlushPerTick = 2)) {
            secondBatch += it; Result.success(Unit)
        }
        assertEquals(listOf("fresh2", "c"), secondBatch)
        assertEquals(1, outcome2.flushed)
        assertEquals(0, outcome2.pending)
    }

    @Test fun `a transient archive failure pauses only archive flush while fresh telemetry keeps flowing`() = runTest {
        val failed = outbox.accept("a") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs - 1
        outbox.accept("b") { error("must not post while cooling down") }
        nowMs = failed.cooldownUntilMs
        val sent = mutableListOf<String>()

        val outcome = outbox.accept("fresh1") { body ->
            sent += body
            if (body == "b") Result.failure(IOException("dropped")) else Result.success(Unit)
        }

        assertEquals(listOf("fresh1", "a", "b"), sent)
        assertTrue(outcome.freshAccepted)
        assertEquals(1, outcome.flushed)
        assertEquals(1, outcome.pending)
        assertEquals("dropped", outcome.failureMessage)
        assertEquals(nowMs + WebhookOutbox.COOLDOWN_MS, outcome.cooldownUntilMs)

        // Next live tick right away (1 s later) still delivers fresh sample without waiting 60 s.
        nowMs += 1_000L
        val liveSent = mutableListOf<String>()
        val liveOutcome = outbox.accept("fresh2") { liveSent += it; Result.success(Unit) }
        assertEquals(listOf("fresh2"), liveSent)
        assertTrue(liveOutcome.freshAccepted)
        assertEquals(0, liveOutcome.flushed)
        assertEquals(1, liveOutcome.pending)
    }

    @Test fun `a permanent 4xx rejection drops only the poison archived sample and continues`() = runTest {
        val failed = outbox.accept("poison") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs - 1
        outbox.accept("good") { error("must not post while cooling down") }
        nowMs = failed.cooldownUntilMs
        val sent = mutableListOf<String>()

        val outcome = outbox.accept("fresh") { body ->
            sent += body
            if (body == "poison") Result.failure(WebhookHttpException(422)) else Result.success(Unit)
        }

        assertEquals(listOf("fresh", "poison", "good"), sent)
        assertTrue(outcome.freshAccepted)
        assertEquals(1, outcome.dropped)
        assertEquals(1, outcome.flushed)
        assertEquals(0, outcome.pending)
        assertNull(outcome.failureMessage)
    }

    @Test fun `syncConfig clears queue on url change, location off, archive off, or webhook off`() = runTest {
        outbox.syncConfig(enabled = true, url = "https://a.example/hook", sendLocation = true, sendArchive = true)
        outbox.accept("gpsPointA") { Result.failure(IOException("down")) }
        assertEquals(1, outbox.pendingCount)

        // Switching URL clears old route so server B never receives server A's data.
        assertEquals(1, outbox.syncConfig(enabled = true, url = "https://b.example/hook", sendLocation = true, sendArchive = true))
        assertEquals(0, outbox.pendingCount)

        // Turning off location clears queued points that already contain GPS.
        outbox.accept("gpsPointB") { Result.failure(IOException("down")) }
        assertEquals(1, outbox.syncConfig(enabled = true, url = "https://b.example/hook", sendLocation = false, sendArchive = true))
        assertEquals(0, outbox.pendingCount)

        // Turning off webhook clears queue.
        outbox.accept("plainPointB") { Result.failure(IOException("down")) }
        assertEquals(1, outbox.syncConfig(enabled = false, url = "https://b.example/hook", sendLocation = false, sendArchive = true))
        assertEquals(0, outbox.pendingCount)
    }

    @Test fun `canContinue returning false aborts archive flush mid-batch`() = runTest {
        val failed = outbox.accept("a") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs - 1
        outbox.accept("b") { error("must not post while cooling down") }
        nowMs = failed.cooldownUntilMs

        val sent = mutableListOf<String>()
        var allow = true
        val outcome = outbox.accept(
            payload = "fresh",
            canContinue = { allow },
        ) { body ->
            sent += body
            if (body == "a") allow = false
            Result.success(Unit)
        }

        assertEquals(listOf("fresh", "a"), sent)
        assertEquals(1, outcome.flushed)
        assertEquals(1, outcome.pending)
    }

    @Test fun `a full buffer drops the oldest sample before the catch-up`() = runTest {
        val small = WebhookOutbox(queue = WebhookSendQueue(2), now = { nowMs })
        val failed = small.accept("a") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs - 1
        small.accept("b") { error("network") }
        val held = small.accept("c") { error("network") }
        nowMs = failed.cooldownUntilMs
        val sent = mutableListOf<String>()

        small.accept("fresh") { sent += it; Result.success(Unit) }

        assertEquals(1, held.dropped)
        assertEquals(listOf("fresh", "b", "c"), sent)
    }

    @Test fun `HTTP 429 on archive or fresh backs off archive for 5 minutes and caps batch size`() = runTest {
        val failed = outbox.accept("a") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs - 1
        outbox.accept("b") { error("held") }
        outbox.accept("c") { error("held") }
        nowMs = failed.cooldownUntilMs
        val sent = mutableListOf<String>()

        val outcome = outbox.accept("fresh1") { body ->
            sent += body
            if (body == "a") Result.failure(WebhookHttpException(429)) else Result.success(Unit)
        }

        assertEquals(listOf("fresh1", "a"), sent)
        assertTrue(outcome.freshAccepted)
        assertEquals(3, outcome.pending)
        assertEquals(nowMs + WebhookOutbox.ARCHIVE_RATE_LIMIT_COOLDOWN_MS, outcome.cooldownUntilMs)

        // After 60 s (normal cooldown) archive is still backed off, live flows cleanly.
        nowMs += WebhookOutbox.COOLDOWN_MS
        val liveOnly = mutableListOf<String>()
        outbox.accept("fresh2") { liveOnly += it; Result.success(Unit) }
        assertEquals(listOf("fresh2"), liveOnly)
        assertEquals(3, outbox.pendingCount)

        // After 5 min rate-limit cooldown archive resumes gently (capped at RATE_LIMITED_FLUSH_BATCH = 2).
        nowMs += WebhookOutbox.ARCHIVE_RATE_LIMIT_COOLDOWN_MS
        val resumed = mutableListOf<String>()
        val resOutcome = outbox.accept("fresh3") { resumed += it; Result.success(Unit) }
        assertEquals(listOf("fresh3", "a", "b"), resumed)
        assertEquals(WebhookOutbox.RATE_LIMITED_FLUSH_BATCH, resOutcome.flushed)
        assertEquals(1, outbox.pendingCount)

        // HTTP 429 on a fresh sample ALSO sets 5-min archive backoff so next live recovery doesn't burst.
        val fresh429 = outbox.accept("fresh4") { Result.failure(WebhookHttpException(429)) }
        assertFalse(fresh429.freshAccepted)
        nowMs = fresh429.cooldownUntilMs // +60s live cooldown elapsed, archive 5-min backoff still active
        val afterFresh429 = mutableListOf<String>()
        outbox.accept("fresh5") { afterFresh429 += it; Result.success(Unit) }
        assertEquals(listOf("fresh5"), afterFresh429)
    }

    @Test fun `timed-out sample keeps oldest-first order ahead of newer in-flight samples`() = runTest {
        val scope = WebhookScope("https://a.example/hook", sendLocation = false)
        outbox.syncConfig(enabled = true, url = scope.url, sendLocation = false, sendArchive = true)

        // t=11 and t=12 are staged in-flight while t=10 is timing out; when t=10 fails, all three
        // commit to the outage queue in chronological order [t10, t11, t12].
        val failed = outbox.accept(
            payload = "t10",
            options = WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 10_000L),
        ) {
            outbox.enqueueInFlight("t11", scope, sendArchive = true, sampleTimeMs = 11_000L)
            outbox.enqueueInFlight("t12", scope, sendArchive = true, sampleTimeMs = 12_000L)
            Result.failure(IOException("timeout"))
        }
        assertEquals(3, failed.pending)

        nowMs = failed.cooldownUntilMs
        val flushed = mutableListOf<String>()
        outbox.accept(
            payload = "t70",
            options = WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 70_000L),
        ) { flushed += it; Result.success(Unit) }
        assertEquals(listOf("t70", "t10", "t11", "t12"), flushed)
    }

    @Test fun `enqueueInFlight rejects stale scope after syncConfig moved to a new URL`() = runTest {
        val scopeA = WebhookScope("https://a.example/hook", sendLocation = true)
        outbox.syncConfig(enabled = true, url = scopeA.url, sendLocation = true, sendArchive = true)
        outbox.syncConfig(enabled = true, url = "https://b.example/hook", sendLocation = false, sendArchive = true)

        outbox.enqueueInFlight("staleGpsFromA", scopeA, sendArchive = true, sampleTimeMs = 10_000L)
        assertEquals(0, outbox.pendingCount)
    }

    @Test fun `cooling-down accept rejects stale sampleScope so server A cannot enqueue into server B`() = runTest {
        val scopeA = WebhookScope("https://a.example/hook", sendLocation = true)
        val scopeB = WebhookScope("https://b.example/hook", sendLocation = false)
        outbox.syncConfig(enabled = true, url = scopeB.url, sendLocation = false, sendArchive = true)
        // Put server B into live cooldown.
        val failedB = outbox.accept("b1", WebhookAcceptOptions(sampleScope = scopeB)) {
            Result.failure(IOException("b down"))
        }
        assertEquals(1, failedB.pending)

        // While server B is cooling down, a stale tick built for server A arrives: MUST NOT enqueue.
        nowMs = failedB.cooldownUntilMs - 1
        val heldStale = outbox.accept("gpsFromA", WebhookAcceptOptions(sampleScope = scopeA)) {
            error("must not send while cooling down")
        }
        assertTrue(heldStale.held)
        assertEquals("stale server A sample must not enter server B queue", 1, outbox.pendingCount)
    }

    @Test fun `slow server flushes at least one archived sample per accepted tick and stops after deadline`() = runTest {
        val failed = outbox.accept("a") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs - 1
        outbox.accept("b") { error("held") }
        outbox.accept("c") { error("held") }
        nowMs = failed.cooldownUntilMs

        // Each slow tick (1.5 s > 1 s interval) drains 1 archived sample instead of 0, so queue
        // monotonically shrinks 3 -> 2 -> 1 -> 0.
        val tick1 = mutableListOf<String>()
        val o1 = outbox.accept(
            payload = "fresh1",
            options = WebhookAcceptOptions(flushDeadlineMs = nowMs + 1_000L),
        ) { body ->
            tick1 += body
            nowMs += 1_500L
            Result.success(Unit)
        }
        assertEquals(listOf("fresh1", "a"), tick1)
        assertEquals(1, o1.flushed)
        assertEquals(2, o1.pending)

        val tick2 = mutableListOf<String>()
        val o2 = outbox.accept(
            payload = "fresh2",
            options = WebhookAcceptOptions(flushDeadlineMs = nowMs + 1_000L),
        ) { body ->
            tick2 += body
            nowMs += 1_500L
            Result.success(Unit)
        }
        assertEquals(listOf("fresh2", "b"), tick2)
        assertEquals(1, o2.flushed)
        assertEquals(1, o2.pending)
    }

    @Test fun `archive flush failure preserves samples staged while the failing archive request hung`() = runTest {
        val scope = WebhookScope("https://a.example/hook", sendLocation = false)
        outbox.syncConfig(enabled = true, url = scope.url, sendLocation = false, sendArchive = true)
        val initial = outbox.accept("old1", WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 1_000L)) {
            Result.failure(IOException("down"))
        }
        nowMs = initial.cooldownUntilMs

        // Fresh succeeds, archive old1 hangs while live samples t71/t72 arrive in flight, then fails.
        val outcome = outbox.accept(
            payload = "fresh70",
            options = WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 70_000L),
        ) { body ->
            if (body == "old1") {
                outbox.enqueueInFlight("t71", scope, sendArchive = true, sampleTimeMs = 71_000L)
                outbox.enqueueInFlight("t72", scope, sendArchive = true, sampleTimeMs = 72_000L)
                Result.failure(IOException("second outage timeout"))
            } else {
                Result.success(Unit)
            }
        }

        assertTrue(outcome.freshAccepted)
        assertEquals("old1 + t71 + t72 must all remain queued", 3, outbox.pendingCount)
        // After archive cooldown, all three flush oldest-first.
        nowMs = outcome.cooldownUntilMs
        val sent = mutableListOf<String>()
        outbox.accept("fresh140", WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 140_000L)) {
            sent += it; Result.success(Unit)
        }
        assertEquals(listOf("fresh140", "old1", "t71", "t72"), sent)
    }

    @Test fun `archive flush yields after first sample as soon as a new live sample arrives`() = runTest {
        val scope = WebhookScope("https://a.example/hook", sendLocation = false)
        outbox.syncConfig(enabled = true, url = scope.url, sendLocation = false, sendArchive = true)
        val first = outbox.accept("a1", WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 1_000L)) {
            Result.failure(IOException("down"))
        }
        nowMs = first.cooldownUntilMs - 1
        outbox.accept("a2", WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 2_000L)) { error("held") }
        outbox.accept("a3", WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 3_000L)) { error("held") }
        nowMs = first.cooldownUntilMs

        // Parked tick starts with 50-sample budget and 30 s deadline; car starts driving during a1.
        val sent = mutableListOf<String>()
        val outcome = outbox.accept(
            payload = "fresh",
            options = WebhookAcceptOptions(
                maxFlushPerTick = 50,
                sampleScope = scope,
                flushDeadlineMs = nowMs + 30_000L,
            ),
        ) { body ->
            sent += body
            if (body == "a1") {
                outbox.enqueueInFlight("drivingNow", scope, sendArchive = true, sampleTimeMs = nowMs + 1_000L)
            }
            Result.success(Unit)
        }

        assertEquals(
            "must stop archive after a1 and immediately deliver the waiting live sample",
            listOf("fresh", "a1", "drivingNow"),
            sent,
        )
        assertEquals(1, outcome.flushed)
        assertEquals(2, outcome.pending)
    }

    @Test fun `archive flush failure with null exception message still preserves staged samples`() = runTest {
        val scope = WebhookScope("https://a.example/hook", sendLocation = false)
        outbox.syncConfig(enabled = true, url = scope.url, sendLocation = false, sendArchive = true)
        val initial = outbox.accept("old1", WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 1_000L)) {
            Result.failure(IOException("down"))
        }
        nowMs = initial.cooldownUntilMs

        outbox.accept(
            payload = "fresh",
            options = WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 70_000L),
        ) { body ->
            if (body == "old1") {
                outbox.enqueueInFlight("stagedDuringNullMsg", scope, sendArchive = true, sampleTimeMs = 71_000L)
                // OkHttp ConnectionShutdownException carries a null message.
                Result.failure(IOException())
            } else {
                Result.success(Unit)
            }
        }

        assertEquals("old1 + stagedDuringNullMsg must stay queued", 2, outbox.pendingCount)
    }

    @Test fun `archive flush failure does not commit staged samples when canContinue turns false`() = runTest {
        val scope = WebhookScope("https://a.example/hook", sendLocation = true)
        outbox.syncConfig(enabled = true, url = scope.url, sendLocation = true, sendArchive = true)
        val initial = outbox.accept("old1", WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 1_000L)) {
            Result.failure(IOException("down"))
        }
        nowMs = initial.cooldownUntilMs

        var allowed = true
        outbox.accept(
            payload = "fresh",
            options = WebhookAcceptOptions(sampleScope = scope, sampleTimeMs = 70_000L),
            canContinue = { allowed },
        ) { body ->
            if (body == "old1") {
                outbox.enqueueInFlight("gpsStaged", scope, sendArchive = true, sampleTimeMs = 71_000L)
                allowed = false
                Result.failure(IOException("timeout"))
            } else {
                Result.success(Unit)
            }
        }

        assertEquals("revoked permission must block committing gpsStaged", 1, outbox.pendingCount)
    }

    @Test fun `concurrent window drops to serial on HTTP 429 and acks only succeeded payloads`() = runTest {
        val scope = WebhookScope("https://a.example/hook", sendLocation = false, resetEpoch = 1L)
        outbox.syncConfig(enabled = true, url = scope.url, sendLocation = false, sendArchive = true, resetEpoch = 1L)
        val queue = WebhookSendQueue()
        for (i in 0 until 8) queue.enqueue("p$i", tsMs = 1_000L + i * 1_000L)
        val concurrentOutbox = WebhookOutbox(queue = queue, now = { nowMs })
        concurrentOutbox.syncConfig(enabled = true, url = scope.url, sendLocation = false, sendArchive = true, resetEpoch = 1L)

        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val startedInWindow = AtomicInteger(0)

        val outcome = concurrentOutbox.accept(
            payload = "fresh",
            options = WebhookAcceptOptions(sampleScope = scope, maxFlushPerTick = 10),
        ) { body ->
            if (body == "fresh") return@accept Result.success(Unit)
            val nowInFlight = inFlight.incrementAndGet()
            maxConcurrent.accumulateAndGet(nowInFlight, ::maxOf)
            if (startedInWindow.incrementAndGet() == WebhookOutbox.CONCURRENT_WINDOW) gate.complete(Unit)
            gate.await()
            inFlight.decrementAndGet()
            if (body == "p2") Result.failure(WebhookHttpException(429)) else Result.success(Unit)
        }

        assertEquals("window should run K=4 concurrent posts", WebhookOutbox.CONCURRENT_WINDOW, maxConcurrent.get())
        assertEquals("p0, p1, p3 succeeded and must be acked", 3, outcome.flushed)
        assertEquals("p2 + p4..p7 must remain pending", 5, outcome.pending)
        assertEquals(listOf("p2", "p4", "p5", "p6", "p7"), queue.pending())

        // After 5-minute 429 cooldown, flush must run serially (max concurrency = 1) with cap = 2.
        nowMs = outcome.cooldownUntilMs
        val serialInFlight = AtomicInteger(0)
        val serialMax = AtomicInteger(0)
        val next = concurrentOutbox.accept(
            payload = "fresh2",
            options = WebhookAcceptOptions(sampleScope = scope, maxFlushPerTick = 10),
        ) { body ->
            if (body != "fresh2") {
                val cur = serialInFlight.incrementAndGet()
                serialMax.accumulateAndGet(cur, ::maxOf)
                serialInFlight.decrementAndGet()
            }
            Result.success(Unit)
        }
        assertEquals(1, serialMax.get())
        assertEquals(WebhookOutbox.RATE_LIMITED_FLUSH_BATCH, next.flushed)
        assertEquals(listOf("p5", "p6", "p7"), queue.pending())
    }

    @Test fun `privacy scope change during concurrent window stops further windows and leaks no GPS`() = runTest {
        val scopeWithGps = WebhookScope("https://a.example/hook", sendLocation = true, resetEpoch = 1L)
        val queue = WebhookSendQueue()
        for (i in 0 until 8) queue.enqueue("gps_$i", tsMs = 1_000L + i * 1_000L)
        val concurrentOutbox = WebhookOutbox(queue = queue, now = { nowMs })
        concurrentOutbox.syncConfig(
            enabled = true,
            url = scopeWithGps.url,
            sendLocation = true,
            sendArchive = true,
            resetEpoch = 1L,
        )

        val sent = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val started = AtomicInteger(0)

        val outcome = concurrentOutbox.accept(
            payload = "fresh",
            options = WebhookAcceptOptions(sampleScope = scopeWithGps, maxFlushPerTick = 10),
        ) { body ->
            synchronized(sent) { sent += body }
            if (body == "fresh") return@accept Result.success(Unit)
            if (started.incrementAndGet() == WebhookOutbox.CONCURRENT_WINDOW) {
                // Toggle location OFF mid-window: clears queue and advances scope.
                concurrentOutbox.syncConfig(
                    enabled = true,
                    url = scopeWithGps.url,
                    sendLocation = false,
                    sendArchive = true,
                    resetEpoch = 2L,
                )
                gate.complete(Unit)
            }
            gate.await()
            Result.success(Unit)
        }

        // Only fresh + the already-launched 4 items in window 1 may be sent; window 2 (gps_4..gps_7) must never fire.
        assertEquals(1 + WebhookOutbox.CONCURRENT_WINDOW, sent.size)
        assertTrue(sent.none { it in listOf("gps_4", "gps_5", "gps_6", "gps_7") })
        assertEquals(0, outcome.pending)
    }
}
