package com.bydmate.app.ui.settings

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InlineCaptureCommitterTest {

    @Test
    fun `commits single capture after settleMs and not before`() = runTest {
        val committed = mutableListOf<Pair<Int, Set<Int>>>()
        val committer = InlineCaptureCommitter(this, 400L) { key, companions ->
            committed += key to companions
        }

        committer.onCapture(304, emptySet(), occupied = false)
        advanceTimeBy(399L)
        runCurrent()
        assertTrue(committed.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(304 to emptySet<Int>()), committed)
    }

    @Test
    fun `resets settle window on subsequent capture and commits latest companions once`() = runTest {
        val committed = mutableListOf<Pair<Int, Set<Int>>>()
        val committer = InlineCaptureCommitter(this, 400L) { key, companions ->
            committed += key to companions
        }

        committer.onCapture(304, emptySet(), occupied = false)
        advanceTimeBy(100L)
        runCurrent()
        committer.onCapture(304, setOf(327), occupied = false)

        advanceTimeBy(399L)
        runCurrent()
        assertTrue(committed.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(304 to setOf(327)), committed)
    }

    @Test
    fun `occupied capture cancels pending commit`() = runTest {
        val committed = mutableListOf<Pair<Int, Set<Int>>>()
        val committer = InlineCaptureCommitter(this, 400L) { key, companions ->
            committed += key to companions
        }

        committer.onCapture(304, emptySet(), occupied = false)
        advanceTimeBy(100L)
        runCurrent()
        committer.onCapture(304, setOf(327), occupied = true)

        advanceTimeBy(2_000L)
        runCurrent()
        assertTrue(committed.isEmpty())
    }

    @Test
    fun `cancel prevents pending capture from committing`() = runTest {
        val committed = mutableListOf<Pair<Int, Set<Int>>>()
        val committer = InlineCaptureCommitter(this, 400L) { key, companions ->
            committed += key to companions
        }

        committer.onCapture(304, emptySet(), occupied = false)
        advanceTimeBy(100L)
        runCurrent()
        committer.cancel()

        advanceTimeBy(2_000L)
        runCurrent()
        assertTrue(committed.isEmpty())
    }

    @Test
    fun `committer is reusable after committing`() = runTest {
        val committed = mutableListOf<Pair<Int, Set<Int>>>()
        val committer = InlineCaptureCommitter(this, 400L) { key, companions ->
            committed += key to companions
        }

        committer.onCapture(304, emptySet(), occupied = false)
        advanceTimeBy(400L)
        runCurrent()
        assertEquals(listOf(304 to emptySet<Int>()), committed)

        committer.onCapture(305, emptySet(), occupied = false)
        advanceTimeBy(400L)
        runCurrent()
        assertEquals(listOf(304 to emptySet<Int>(), 305 to emptySet()), committed)
    }
}
