package com.bydmate.app.data.usage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class UsagePersistenceQueueTest {
    @Test fun `failed observation is replaced by latest same leg and boundary keeps order`() = runBlocking {
        val queue = UsagePersistenceQueue<String>(4)
        val written = mutableListOf<String>()
        queue.observation("leg", "first")
        try { queue.drain { throw IllegalStateException("db") } } catch (_: IllegalStateException) { }
        queue.observation("leg", "latest")
        queue.event("window")
        queue.observation("leg", "after-window")
        queue.event("close")
        queue.drain { written.add(it) }
        assertEquals(listOf("latest", "window", "after-window", "close"), written)
    }

    @Test fun `capacity rejects distinct events without dropping queued work`() = runBlocking {
        val queue = UsagePersistenceQueue<String>(2)
        queue.event("a"); queue.event("b")
        assertThrows(IllegalStateException::class.java) { queue.event("c") }
        val written = mutableListOf<String>()
        queue.drain { written.add(it) }
        assertEquals(listOf("a", "b"), written)
    }
}
