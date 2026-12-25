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

    @Test fun `archive sending off keeps the buffer and posts only the fresh sample`() = runTest {
        val failed = outbox.accept("old") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs
        val sent = mutableListOf<String>()

        val skipped = outbox.accept("fresh", sendArchive = false) { sent += it; Result.success(Unit) }

        assertEquals(listOf("fresh"), sent)
        assertTrue(skipped.freshAccepted)
        assertEquals(0, skipped.flushed)
        assertEquals(1, skipped.pending)
        assertFalse(skipped.catchUp)

        val later = mutableListOf<String>()
        val flushed = outbox.accept("next", sendArchive = true) { later += it; Result.success(Unit) }
        assertEquals(listOf("next", "old"), later)
        assertEquals(1, flushed.flushed)
        assertTrue(flushed.catchUp)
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

    @Test fun `the next accepted sample is followed by the whole buffer oldest first`() = runTest {
        val failed = outbox.accept("a") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs - 1
        outbox.accept("b") { error("must not post while cooling down") }
        nowMs = failed.cooldownUntilMs
        val sent = mutableListOf<String>()

        val outcome = outbox.accept("fresh") { sent += it; Result.success(Unit) }

        assertEquals(listOf("fresh", "a", "b"), sent)
        assertTrue(outcome.freshAccepted)
        assertEquals(2, outcome.flushed)
        assertEquals(0, outcome.pending)
        assertEquals(0L, outcome.cooldownUntilMs)
        assertNull(outcome.failureMessage)
    }

    @Test fun `a rejected buffered sample stops the flush and stays queued`() = runTest {
        val failed = outbox.accept("a") { Result.failure(IOException("down")) }
        nowMs = failed.cooldownUntilMs - 1
        outbox.accept("b") { error("must not post while cooling down") }
        nowMs = failed.cooldownUntilMs
        val sent = mutableListOf<String>()

        val outcome = outbox.accept("fresh") { body ->
            sent += body
            if (body == "b") Result.failure(IOException("dropped")) else Result.success(Unit)
        }

        assertEquals(listOf("fresh", "a", "b"), sent)
        assertTrue(outcome.freshAccepted)
        assertEquals(1, outcome.flushed)
        assertEquals(1, outcome.pending)
        assertEquals("dropped", outcome.failureMessage)
        assertEquals(nowMs + WebhookOutbox.COOLDOWN_MS, outcome.cooldownUntilMs)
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
