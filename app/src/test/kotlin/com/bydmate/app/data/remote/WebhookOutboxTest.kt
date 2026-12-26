package com.bydmate.app.data.remote

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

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
        val failed = outbox.accept("old", sendArchive = true) { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs
        val sent = mutableListOf<String>()

        val skipped = outbox.accept("fresh", sendArchive = false) { sent += it; Result.success(Unit) }

        assertEquals(listOf("fresh"), sent)
        assertTrue(skipped.freshAccepted)
        assertEquals(0, skipped.flushed)
        assertEquals(0, skipped.pending)
        assertFalse(skipped.catchUp)

        val droppedOnFail = outbox.accept("failWhileOff", sendArchive = false) { Result.failure(IOException("down")) }
        assertFalse(droppedOnFail.freshAccepted)
        assertEquals(0, droppedOnFail.pending)

        nowMs = droppedOnFail.cooldownUntilMs
        val later = mutableListOf<String>()
        val next = outbox.accept("next", sendArchive = true) { later += it; Result.success(Unit) }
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

        val outcome1 = outbox.accept("fresh1", maxFlushPerTick = 2) { firstBatch += it; Result.success(Unit) }

        assertEquals(listOf("fresh1", "a", "b"), firstBatch)
        assertTrue(outcome1.freshAccepted)
        assertEquals(2, outcome1.flushed)
        assertEquals(1, outcome1.pending)
        assertNull(outcome1.failureMessage)

        val secondBatch = mutableListOf<String>()
        val outcome2 = outbox.accept("fresh2", maxFlushPerTick = 2) { secondBatch += it; Result.success(Unit) }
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
}
