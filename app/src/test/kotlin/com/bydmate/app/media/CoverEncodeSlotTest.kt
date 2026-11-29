package com.bydmate.app.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// The cover read runs beside the text card's poll: a player's content provider that never
// answers must not hold the poll (#425), and only one read per track runs at a time.
@OptIn(ExperimentalCoroutinesApi::class)
class CoverEncodeSlotTest {

    @Test fun `a cover read that never returns does not hold the caller`() = runTest {
        val slot = CoverEncodeSlot(backgroundScope)
        val never = CompletableDeferred<Unit>()
        var started = 0

        slot.submit("track1") { started++; never.await() }
        runCurrent()

        assertEquals(1, started)
        assertFalse(never.isCompleted)
    }

    @Test fun `the same track while its read runs starts nothing new`() = runTest {
        val slot = CoverEncodeSlot(backgroundScope)
        val gate = CompletableDeferred<Unit>()
        var started = 0

        slot.submit("track1") { started++; gate.await() }
        runCurrent()
        slot.submit("track1") { started++; gate.await() }
        runCurrent()

        assertEquals(1, started)
    }

    @Test fun `a new track cancels the running read and starts its own`() = runTest {
        val slot = CoverEncodeSlot(backgroundScope)
        var firstCancelled = false
        var secondStarted = false

        slot.submit("track1") {
            try { CompletableDeferred<Unit>().await() } finally { firstCancelled = true }
        }
        runCurrent()
        slot.submit("track2") { secondStarted = true }
        runCurrent()

        assertTrue(firstCancelled)
        assertTrue(secondStarted)
    }

    @Test fun `after a read finishes the same track can be read again`() = runTest {
        val slot = CoverEncodeSlot(backgroundScope)
        var started = 0

        slot.submit("track1") { started++ }
        runCurrent()
        slot.submit("track1") { started++ }
        runCurrent()

        assertEquals(2, started)
    }

    @Test fun `cancel stops the running read`() = runTest {
        val slot = CoverEncodeSlot(backgroundScope)
        var cancelled = false

        slot.submit("track1") {
            try { CompletableDeferred<Unit>().await() } finally { cancelled = true }
        }
        runCurrent()
        slot.cancel()
        runCurrent()

        assertTrue(cancelled)
    }

    @Test fun `a failing read is reported and does not break the next one`() = runTest {
        val errors = mutableListOf<Throwable>()
        val slot = CoverEncodeSlot(backgroundScope) { errors += it }
        var secondRan = false

        slot.submit("track1") { error("provider died") }
        runCurrent()
        slot.submit("track2") { secondRan = true }
        runCurrent()

        assertEquals(1, errors.size)
        assertTrue(secondRan)
    }
}
