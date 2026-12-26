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

    private val pending = ArrayDeque<String>()

    val size: Int get() = synchronized(this) { pending.size }

    /** Oldest first. A copy: the caller acks each sample only after the server accepts it. */
    fun pending(): List<String> = synchronized(this) { pending.toList() }

    /**
     * Keeps [payload] until it is delivered. Returns how many oldest samples were dropped
     * to stay within [capacity].
     */
    fun enqueue(payload: String): Int = synchronized(this) {
        var dropped = 0
        while (pending.size >= capacity) {
            pending.removeFirst()
            dropped++
        }
        pending.addLast(payload)
        dropped
    }

    /** Drops the oldest entry equal to [payload] after the server accepted that send. */
    fun ack(payload: String): Boolean = synchronized(this) {
        val index = pending.indexOf(payload)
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
