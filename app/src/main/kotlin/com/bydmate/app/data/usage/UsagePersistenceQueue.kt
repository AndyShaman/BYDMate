package com.bydmate.app.data.usage

/** Ordered events with replaceable observations between event boundaries. */
internal class UsagePersistenceQueue<T>(private val capacity: Int) {
    private data class Entry<T>(val key: String?, val value: T)
    private val entries = ArrayDeque<Entry<T>>()

    fun requireSpace(count: Int) { check(entries.size + count <= capacity) { "Usage persistence queue is full" } }

    fun observation(key: String, value: T) {
        val last = entries.lastOrNull()
        if (last?.key == key) {
            entries.removeLast()
            entries.addLast(Entry(key, value))
        } else {
            check(entries.size < capacity) { "Usage persistence queue is full" }
            entries.addLast(Entry(key, value))
        }
    }

    fun event(value: T) {
        check(entries.size < capacity) { "Usage persistence queue is full" }
        entries.addLast(Entry(null, value))
    }

    suspend fun drain(write: suspend (T) -> Unit) {
        while (entries.isNotEmpty()) {
            write(entries.first().value)
            entries.removeFirst()
        }
    }
}
