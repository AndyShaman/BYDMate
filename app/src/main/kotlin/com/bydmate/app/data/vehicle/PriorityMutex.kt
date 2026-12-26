package com.bydmate.app.data.vehicle

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.ArrayDeque

/**
 * Two-tier non-reentrant coroutine lock where [Priority.INTERACTIVE] waiters (driver commands:
 * writes, steering keys, split/HUD actions) always preempt queued [Priority.BACKGROUND] waiters
 * (1 Hz poll batches, process monitor, diagnostics). FIFO is preserved within each tier.
 *
 * Cancellation safety: ownership handoff uses [CancellableContinuation.tryResume] with an
 * `onCancellation` handler that calls [unlock] if the resumed coroutine is cancelled before
 * entering its critical section. Queue cancellation only removes un-popped waiters and never
 * calls [unlock], guaranteeing a single owner at all times.
 */
@OptIn(InternalCoroutinesApi::class)
internal class PriorityMutex {

    enum class Priority { INTERACTIVE, BACKGROUND }

    private class Waiter(
        val priority: Priority,
        val cont: CancellableContinuation<Unit>,
    )

    private val guard = Any()
    @Volatile private var locked = false
    private val highWaiters = ArrayDeque<Waiter>()
    private val normalWaiters = ArrayDeque<Waiter>()

    val isLocked: Boolean get() = locked

    fun tryLock(): Boolean = synchronized(guard) {
        if (!locked) {
            locked = true
            true
        } else {
            false
        }
    }

    suspend fun <T> withLock(priority: Priority = Priority.INTERACTIVE, action: suspend () -> T): T {
        lock(priority)
        try {
            return action()
        } finally {
            unlock()
        }
    }

    suspend fun lock(priority: Priority = Priority.INTERACTIVE) {
        if (tryLock()) return

        suspendCancellableCoroutine { cont ->
            val waiter = Waiter(priority, cont)
            // Register cancellation cleanup BEFORE publishing waiter into the queue so unlock()
            // can never race ahead of invokeOnCancellation. Never calls unlock(): ownership is
            // never granted to an un-popped waiter.
            cont.invokeOnCancellation {
                synchronized(guard) { queueOf(priority).remove(waiter) }
            }
            var acquiredHere = false
            synchronized(guard) {
                if (!cont.isActive) return@suspendCancellableCoroutine
                if (!locked) {
                    locked = true
                    acquiredHere = true
                } else {
                    queueOf(priority).addLast(waiter)
                }
            }
            if (acquiredHere) {
                val token = cont.tryResume(Unit, null) { _, _, _ -> unlock() }
                if (token != null) {
                    cont.completeResume(token)
                } else {
                    unlock()
                }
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
                    candidate
                }
            } ?: return

            // Atomically transfer ownership only if the continuation is still active. If cancelled
            // after tryResume succeeds (before dispatch executes), onCancellation releases the lock.
            val token = next.cont.tryResume(Unit, null) { _, _, _ -> unlock() }
            if (token != null) {
                next.cont.completeResume(token)
                return
            }
            // Candidate was already cancelled before grant; loop to hand off to the next waiter.
        }
    }

    private fun queueOf(priority: Priority): ArrayDeque<Waiter> =
        if (priority == Priority.INTERACTIVE) highWaiters else normalWaiters
}
