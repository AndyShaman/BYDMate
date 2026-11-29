package com.bydmate.app.media

import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.media.ClusterCoverSync.Port
import com.bydmate.app.media.ClusterCoverSync.Reply
import com.bydmate.app.media.ClusterMusicSync.Outcome
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class ClusterCoverSyncTest {

    private sealed class Call {
        data class Set(val png: ByteArray) : Call()
        data object Reassert : Call()
        data object Clear : Call()
    }

    private class FakePort : Port {
        val calls = mutableListOf<Call>()
        var setReply: () -> Reply? = { Reply(HelperBinderProtocol.COVER_OK) }
        var reassertReply: () -> Reply? = { Reply(HelperBinderProtocol.COVER_OK) }
        var clearReply: () -> Reply? = { Reply(HelperBinderProtocol.COVER_OK) }

        override suspend fun set(png: ByteArray): Reply? {
            calls += Call.Set(png.copyOf())
            return setReply()
        }

        override suspend fun reassert(): Reply? {
            calls += Call.Reassert
            return reassertReply()
        }

        override suspend fun clear(): Reply? {
            calls += Call.Clear
            return clearReply()
        }

        fun setCount() = calls.count { it is Call.Set }
        fun reassertCount() = calls.count { it is Call.Reassert }
        fun clearCount() = calls.count { it is Call.Clear }
    }

    private fun fakePng(seed: Byte): ByteArray {
        val magic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        return magic + ByteArray(32) { seed }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun `first show of a track with a cover sets it once`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        val png = fakePng(1)

        sync.onStep(Outcome.SHOWN, "track1", png)

        assertEquals(1, port.setCount())
        assertTrue((port.calls.single() as Call.Set).png.contentEquals(png))
        assertTrue(sync.dirty)
        assertEquals(1, sync.sends)
        assertEquals(sha256(png), sync.displayedHash)
        assertFalse(sync.unsupported)
    }

    @Test fun `subsequent polls of the same track with the same png make no more set calls`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        val png = fakePng(1)

        sync.onStep(Outcome.SHOWN, "track1", png)
        port.calls.clear()
        sync.onStep(Outcome.NONE, "track1", png)
        sync.onStep(Outcome.TICKED, "track1", png.copyOf())

        assertTrue(port.calls.isEmpty())
        assertEquals(1, sync.sends)
    }

    @Test fun `track change to another cover sets the new png`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        val png1 = fakePng(1)
        val png2 = fakePng(2)

        sync.onStep(Outcome.SHOWN, "track1", png1)
        port.calls.clear()
        sync.onStep(Outcome.SHOWN, "track2", png2)

        assertEquals(1, port.setCount())
        assertTrue((port.calls.single() as Call.Set).png.contentEquals(png2))
        assertEquals(2, sync.sends)
        assertEquals(sha256(png2), sync.displayedHash)
        assertTrue(sync.dirty)
    }

    @Test fun `track change to coverless track clears only when dirty`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)

        sync.onStep(Outcome.SHOWN, "track1", fakePng(1))
        port.calls.clear()
        sync.onStep(Outcome.SHOWN, "track2", null)

        assertEquals(1, port.clearCount())
        assertEquals(1, port.calls.size)
        assertFalse(sync.dirty)
        assertNull(sync.displayedHash)

        port.calls.clear()
        sync.onStep(Outcome.SHOWN, "track3", null)
        assertTrue(port.calls.isEmpty())
    }

    @Test fun `cover arriving late sets on the subsequent poll`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        val png = fakePng(1)

        sync.onStep(Outcome.SHOWN, "track1", null)
        assertTrue(port.calls.isEmpty())
        assertFalse(sync.dirty)
        assertNull(sync.displayedHash)

        sync.onStep(Outcome.TICKED, "track1", png)
        assertEquals(1, port.setCount())
        assertTrue(sync.dirty)
        assertEquals(1, sync.sends)
        assertEquals(sha256(png), sync.displayedHash)
    }

    @Test fun `track change to a track with the same png bytes makes no call`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        val png = fakePng(1)

        sync.onStep(Outcome.SHOWN, "track1", png)
        port.calls.clear()
        sync.onStep(Outcome.SHOWN, "track2", png.copyOf())

        assertTrue(port.calls.isEmpty())
        assertEquals(1, sync.sends)
        assertTrue(sync.dirty)
        assertEquals(sha256(png), sync.displayedHash)
    }

    @Test fun `reassert outcomes reassert only when a cover is shown`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)

        sync.onStep(Outcome.REASSERTED, "track1", null)
        sync.onStep(Outcome.SOURCE_REASSERTED, "track1", null)
        sync.onStep(Outcome.SESSIONS_REASSERTED, "track1", null)
        assertTrue(port.calls.isEmpty())

        val png = fakePng(1)
        sync.onStep(Outcome.SHOWN, "track1", png)
        port.calls.clear()

        sync.onStep(Outcome.REASSERTED, "track1", png)
        sync.onStep(Outcome.SOURCE_REASSERTED, "track1", png)
        sync.onStep(Outcome.SESSIONS_REASSERTED, "track1", png)
        assertEquals(3, port.reassertCount())
        assertEquals(3, port.calls.size)
    }

    @Test fun `cleared while dirty clears once and stays quiet afterwards`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)

        sync.onStep(Outcome.SHOWN, "track1", fakePng(1))
        port.calls.clear()
        sync.onStep(Outcome.CLEARED, null, null)

        assertEquals(1, port.clearCount())
        assertFalse(sync.dirty)
        assertNull(sync.displayedHash)

        port.calls.clear()
        sync.onStep(Outcome.NONE, null, null)
        sync.onStep(Outcome.CLEARED, null, null)
        assertTrue(port.calls.isEmpty())
    }

    @Test fun `handed off drops local state without calling clear and later show sets again`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        val png = fakePng(1)

        sync.onStep(Outcome.SHOWN, "track1", png)
        port.calls.clear()
        sync.onStep(Outcome.HANDED_OFF, null, null)

        assertTrue(port.calls.isEmpty())
        assertFalse(sync.dirty)
        assertNull(sync.displayedHash)

        sync.onStep(Outcome.SHOWN, "track1", png)
        assertEquals(1, port.setCount())
        assertTrue(sync.dirty)
        assertEquals(2, sync.sends)
        assertEquals(sha256(png), sync.displayedHash)
    }

    @Test fun `COVER_UNSUPPORTED latches unsupported and suppresses all later calls`() = runTest {
        val port = FakePort().apply {
            setReply = { Reply(HelperBinderProtocol.COVER_UNSUPPORTED) }
        }
        val sync = ClusterCoverSync(port)
        val png = fakePng(1)

        sync.onStep(Outcome.SHOWN, "track1", png)
        assertTrue(sync.unsupported)
        assertFalse(sync.dirty)
        assertEquals(0, sync.sends)

        port.calls.clear()
        sync.onStep(Outcome.SHOWN, "track2", fakePng(2))
        sync.onStep(Outcome.TICKED, "track2", fakePng(2))
        sync.onStep(Outcome.REASSERTED, "track2", fakePng(2))
        sync.onStep(Outcome.CLEARED, null, null)
        assertTrue(port.calls.isEmpty())
    }

    @Test fun `two refusals then ok keep supported while three refusals or failures latch unsupported`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        val png1 = fakePng(1)
        val png2 = fakePng(2)

        port.setReply = { Reply(HelperBinderProtocol.COVER_REFUSED) }
        sync.onStep(Outcome.SHOWN, "track1", png1)
        sync.onStep(Outcome.SHOWN, "track1", png1)
        assertFalse(sync.unsupported)

        port.setReply = { Reply(HelperBinderProtocol.COVER_OK) }
        sync.onStep(Outcome.SHOWN, "track1", png1)
        assertFalse(sync.unsupported)
        assertEquals(1, sync.sends)

        port.setReply = { Reply(HelperBinderProtocol.COVER_REFUSED) }
        sync.onStep(Outcome.SHOWN, "track2", png2)
        sync.onStep(Outcome.SHOWN, "track2", png2)
        assertFalse(sync.unsupported)
        sync.onStep(Outcome.SHOWN, "track2", png2)
        assertTrue(sync.unsupported)

        port.calls.clear()
        sync.onStep(Outcome.SHOWN, "track3", fakePng(3))
        assertTrue(port.calls.isEmpty())

        // Mixed COVER_REFUSED + COVER_FAILED in a row also latches unsupported on the third.
        val mixedPort = FakePort()
        val mixedSync = ClusterCoverSync(mixedPort)
        val replies = ArrayDeque(
            listOf(
                Reply(HelperBinderProtocol.COVER_REFUSED),
                Reply(HelperBinderProtocol.COVER_FAILED),
                Reply(HelperBinderProtocol.COVER_REFUSED),
            ),
        )
        mixedPort.setReply = { replies.removeFirst() }
        repeat(3) { mixedSync.onStep(Outcome.SHOWN, "track1", png1) }
        assertTrue(mixedSync.unsupported)
    }

    @Test fun `null set reply keeps state unchanged and retries without latching unsupported`() = runTest {
        val port = FakePort().apply { setReply = { null } }
        val sync = ClusterCoverSync(port)
        val png = fakePng(1)

        repeat(10) {
            sync.onStep(Outcome.SHOWN, "track1", png)
            assertFalse(sync.dirty)
            assertNull(sync.displayedHash)
            assertFalse(sync.unsupported)
            assertEquals(0, sync.sends)
        }
        assertEquals(10, port.setCount())

        port.setReply = { Reply(HelperBinderProtocol.COVER_OK) }
        sync.onStep(Outcome.SHOWN, "track1", png)
        assertEquals(11, port.setCount())
        assertTrue(sync.dirty)
        assertEquals(sha256(png), sync.displayedHash)
        assertEquals(1, sync.sends)
        assertFalse(sync.unsupported)
    }

    @Test fun `null clear reply keeps dirty so next null-track step retries clear`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)

        sync.onStep(Outcome.SHOWN, "track1", fakePng(1))
        port.calls.clear()
        port.clearReply = { null }

        sync.onStep(Outcome.CLEARED, null, null)
        assertEquals(1, port.clearCount())
        assertTrue(sync.dirty)

        port.clearReply = { Reply(HelperBinderProtocol.COVER_OK) }
        sync.onStep(Outcome.NONE, null, null)
        assertEquals(2, port.clearCount())
        assertFalse(sync.dirty)
        assertNull(sync.displayedHash)
    }

    @Test fun `dumpLine reports default, shown, and unsupported states`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        assertEquals("cover=default dirty=false sends=0", sync.dumpLine())

        sync.onStep(Outcome.SHOWN, "track1", fakePng(1))
        assertEquals("cover=shown dirty=true sends=1", sync.dumpLine())

        sync.onStep(Outcome.CLEARED, null, null)
        assertEquals("cover=default dirty=false sends=1", sync.dumpLine())

        val unsupportedPort = FakePort().apply {
            setReply = { Reply(HelperBinderProtocol.COVER_UNSUPPORTED) }
        }
        val unsupportedSync = ClusterCoverSync(unsupportedPort)
        unsupportedSync.onStep(Outcome.SHOWN, "track1", fakePng(1))
        assertEquals("cover=unsupported dirty=false sends=0", unsupportedSync.dumpLine())
    }

    // The UI7 watch (or the non-UI7 reassert) can show the next track first; the poll then sees
    // it as NONE / TICKED, and the previous track's cover must not stay on it.
    @Test fun `a new track first seen on a steady poll without a cover clears the previous one`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        sync.onStep(Outcome.SHOWN, "track1", fakePng(1))
        port.calls.clear()

        sync.onStep(Outcome.NONE, "track1", null)
        assertTrue(port.calls.isEmpty())
        assertTrue(sync.dirty)

        sync.onStep(Outcome.NONE, "track2", null)
        assertEquals(1, port.clearCount())
        assertFalse(sync.dirty)

        port.calls.clear()
        sync.onStep(Outcome.TICKED, "track2", null)
        assertTrue(port.calls.isEmpty())
    }

    // Once latched off the cover is never touched again until restart, so a cover still shown
    // at the latch is put back to the stock note right then instead of staying on later tracks.
    @Test fun `latching off after a shown cover clears it once`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        sync.onStep(Outcome.SHOWN, "track1", fakePng(1))
        port.setReply = { Reply(HelperBinderProtocol.COVER_FAILED) }
        sync.onStep(Outcome.SHOWN, "track2", fakePng(2))
        sync.onStep(Outcome.SHOWN, "track2", fakePng(2))
        port.calls.clear()

        sync.onStep(Outcome.SHOWN, "track2", fakePng(2))

        assertTrue(sync.unsupported)
        assertEquals(1, port.setCount())
        assertEquals(1, port.clearCount())
        assertTrue(port.calls.last() is Call.Clear)
        assertFalse(sync.dirty)
        assertNull(sync.displayedHash)

        port.calls.clear()
        sync.onStep(Outcome.SHOWN, "track3", fakePng(3))
        sync.onStep(Outcome.CLEARED, null, null)
        assertTrue(port.calls.isEmpty())
    }

    @Test fun `latching off on refused reasserts clears the shown cover once`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        sync.onStep(Outcome.SHOWN, "track1", fakePng(1))
        port.reassertReply = { Reply(HelperBinderProtocol.COVER_REFUSED) }
        port.calls.clear()

        repeat(3) { sync.onStep(Outcome.REASSERTED, "track1", null) }

        assertTrue(sync.unsupported)
        assertEquals(3, port.reassertCount())
        assertEquals(1, port.clearCount())
        assertFalse(sync.dirty)
    }

    // The UI7 watch and the non-UI7 reassert carry no picture: while the poll still encodes the
    // new track's cover, a watch step for that track must not put the stock note in between.
    @Test fun `a watch step for a new track whose cover is still encoding makes no call`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        sync.onStep(Outcome.SHOWN, "track1", fakePng(1))
        port.calls.clear()

        sync.onWatch(Outcome.NONE, "track2")
        sync.onWatch(Outcome.TICKED, "track2")

        assertTrue(port.calls.isEmpty())
        assertTrue(sync.dirty)
    }

    @Test fun `a watch step still reasserts, clears and hands off`() = runTest {
        val port = FakePort()
        val sync = ClusterCoverSync(port)
        sync.onStep(Outcome.SHOWN, "track1", fakePng(1))
        port.calls.clear()

        sync.onWatch(Outcome.REASSERTED, "track1")
        assertEquals(1, port.reassertCount())

        sync.onWatch(Outcome.NONE, null)
        assertEquals(1, port.clearCount())
        assertFalse(sync.dirty)

        sync.onStep(Outcome.SHOWN, "track2", fakePng(2))
        port.calls.clear()
        sync.onWatch(Outcome.HANDED_OFF, "track2")
        assertTrue(port.calls.isEmpty())
        assertFalse(sync.dirty)
    }
}
