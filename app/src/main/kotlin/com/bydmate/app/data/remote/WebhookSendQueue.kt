package com.bydmate.app.data.remote

/**
 * Webhook samples that have not reached the server yet, oldest first.
 *
 * Past [CAPACITY] the oldest sample is dropped so a long outage keeps the newest points.
 * The buffer lives in memory: it survives a failed POST, not a process death.
 */
internal class WebhookSendQueue(
    private val capacity: Int = CAPACITY,
) {
    init {
        require(capacity >= 1)
    }

    private data class Entry(val tsMs: Long, val payload: String)

    private val pending = ArrayDeque<Entry>()

    val size: Int get() = synchronized(this) { pending.size }

    /** Oldest first. A copy: the caller acks each sample only after the server accepts it. */
    fun pending(): List<String> = synchronized(this) { pending.map { it.payload } }

    /** Oldest first, at most [limit] samples. Avoids copying the full queue on every tick. */
    fun peek(limit: Int): List<String> = synchronized(this) {
        if (limit <= 0 || pending.isEmpty()) return emptyList()
        val count = minOf(limit, pending.size)
        ArrayList<String>(count).apply {
            for (i in 0 until count) add(pending[i].payload)
        }
    }

    /**
     * Keeps [payload] until it is delivered, maintaining oldest-first order by [tsMs] even when a
     * timed-out request finishes after newer in-flight samples were already buffered. Returns how
     * many oldest samples were dropped to stay within [capacity].
     */
    fun enqueue(payload: String, tsMs: Long = Long.MAX_VALUE): Int = synchronized(this) {
        if (tsMs == Long.MAX_VALUE || pending.isEmpty() || tsMs >= pending.last().tsMs) {
            return@synchronized appendAndTrim(Entry(tsMs, payload))
        }
        if (pending.size >= capacity && tsMs <= pending.first().tsMs) {
            return@synchronized 1
        }
        val insertAt = pending.indexOfFirst { it.tsMs > tsMs }.let { if (it < 0) pending.size else it }
        pending.add(insertAt, Entry(tsMs, payload))
        var dropped = 0
        while (pending.size > capacity) {
            pending.removeFirst()
            dropped++
        }
        dropped
    }

    private fun appendAndTrim(entry: Entry): Int {
        var dropped = 0
        while (pending.size >= capacity) {
            pending.removeFirst()
            dropped++
        }
        pending.addLast(entry)
        return dropped
    }

    /** Drops the oldest entry equal to [payload] after the server accepted that send. */
    fun ack(payload: String): Boolean = synchronized(this) {
        val index = pending.indexOfFirst { it.payload == payload }
        if (index < 0) return false
        pending.removeAt(index)
        true
    }

    /** Empties the queue and returns how many samples were discarded. */
    fun clear(): Int = synchronized(this) {
        val count = pending.size
        pending.clear()
        count
    }

    companion object {
        const val CAPACITY = 1000
    }
}
