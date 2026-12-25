package com.bydmate.app.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebhookSendQueueTest {

    @Test fun `default capacity is 1000`() {
        assertEquals(1000, WebhookSendQueue.CAPACITY)
    }

    @Test fun `pending is oldest first`() {
        val queue = WebhookSendQueue()

        queue.enqueue("a")
        queue.enqueue("b")

        assertEquals(listOf("a", "b"), queue.pending())
    }

    @Test fun `ack removes only the oldest equal sample`() {
        val queue = WebhookSendQueue()
        queue.enqueue("a")
        queue.enqueue("a")

        assertTrue(queue.ack("a"))

        assertEquals(listOf("a"), queue.pending())
    }

    @Test fun `ack of an unknown sample changes nothing`() {
        val queue = WebhookSendQueue()
        queue.enqueue("a")

        assertFalse(queue.ack("missing"))

        assertEquals(listOf("a"), queue.pending())
    }

    @Test fun `a full queue drops the oldest sample`() {
        val queue = WebhookSendQueue(capacity = 2)
        queue.enqueue("a")
        queue.enqueue("b")

        val dropped = queue.enqueue("c")

        assertEquals(1, dropped)
        assertEquals(listOf("b", "c"), queue.pending())
        assertEquals(2, queue.size)
    }

    @Test fun `the default queue keeps the newest 1000 and drops the oldest`() {
        val queue = WebhookSendQueue()
        repeat(1000) { queue.enqueue("p$it") }

        val dropped = queue.enqueue("overflow")

        assertEquals(1, dropped)
        assertEquals(1000, queue.size)
        assertEquals("p1", queue.pending().first())
        assertEquals("overflow", queue.pending().last())
    }
}
