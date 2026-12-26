package com.bydmate.app.data.vehicle

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.ArrayDeque
import kotlin.coroutines.resume

/**
 * Two-tier non-reentrant coroutine lock where [Priority.INTERACTIVE] waiters (driver commands:
 * writes, steering keys, split/HUD actions) always preempt queued [Priority.BACKGROUND] waiters
 * (1 Hz poll batches, process monitor, diagnostics). FIFO is preserved within each tier.
 */
internal class PriorityMutex {

    enum class Priority { INTERACTIVE, BACKGROUND }

    private class Waiter(
        val priority: Priority,
        val cont: CancellableContinuation<Unit>,
        var granted: Boolean = false,
    )

    private val guard = Any()
    @Volatile private var locked = false
    private val highWaiters = ArrayDeque<Waiter>()
    private val normalWaiters = ArrayDeque<Waiter>()

    val isLocked: Boolean get() = locked

    suspend fun <T> withLock(priority: Priority = Priority.INTERACTIVE, action: suspend () -> T): T {
        lock(priority)
        try {
            return action()
        } finally {
            unlock()
        }
    }

    fun tryLock(): Boolean = synchronized(guard) {
        if (!locked) {
            locked = true
            true
        } else {
            false
        }
    }

    suspend fun lock(priority: Priority = Priority.INTERACTIVE) {
        val acquiredImmediately = synchronized(guard) {
            if (!locked) {
                locked = true
                true
            } else {
                false
            }
        }
        if (acquiredImmediately) return

        suspendCancellableCoroutine { cont ->
            val waiter = Waiter(priority, cont)
            var immediate = false
            synchronized(guard) {
                if (!locked) {
                    locked = true
                    waiter.granted = true
                    immediate = true
                } else {
                    queueOf(priority).addLast(waiter)
                }
            }
            if (immediate) {
                cont.resume(Unit)
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation {
                val mustHandOff = synchronized(guard) {
                    if (waiter.granted) {
                        true
                    } else {
                        queueOf(priority).remove(waiter)
                        false
                    }
                }
                if (mustHandOff) unlock()
            }
        }
    }

    fun unlock() {
        while (true) {
            val next = synchronized(guard) {
                val candidate = highWaiters.pollFirst() ?: normalWaiters.pollFirst()
                if (candidate == null) {
                    locked = false
                    null
                } else {
                    candidate.granted = true
                    candidate
                }
            } ?: return

            if (next.cont.isActive) {
                next.cont.resume(Unit)
                return
            }
            // Waiter was already cancelled between grant and resume; pass ownership to the next one.
        }
    }

    private fun queueOf(priority: Priority): ArrayDeque<Waiter> =
        if (priority == Priority.INTERACTIVE) highWaiters else normalWaiters
}
