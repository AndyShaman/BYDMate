package com.bydmate.app.data.vehicle

import com.bydmate.app.data.nativestack.FidAddresses
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Front wiper service position (chat case 266, Seagull catalog): raise (1) only on P at 0 km/h,
 * checked again right before the send; park (2) at any time. The support flag must read 2.
 */
class WiperServiceChannelTest {
    private val writes = mutableListOf<Pair<String, Int>>()
    private val readFids = mutableListOf<Int>()
    private var writeOutcome = WriteOutcome.REAL
    private var has: Int? = 2
    private var autoWipers: Int? = null
    private var throwOnHas = false
    /** Service state reads in order (1 = service, 2 = parked); empty = the read fails. */
    private val states = ArrayDeque<Int?>()
    private var gearNow: Int? = PARK
    private var speedNow: Int? = 0
    /** What the transport's own reader sees right before the send; by default the same car. */
    private var lockedGear: () -> Int? = { gearNow }
    private var lockedSpeed: () -> Float? = { speedNow?.toFloat() }
    private val gear = FidAddresses.of("gear")
    private val autoWipersAddr = FidAddresses.of("autoWipers")

    private val locked = object : LockedReader {
        override suspend fun readFloat(dev: Int, fid: Int): Float? = lockedSpeed()
        override suspend fun readInt(dev: Int, fid: Int): Int? =
            if (dev == gear.device && fid == gear.fid) lockedGear() else error("unexpected locked read $dev/$fid")
    }

    private val writer = GuardedWriter { name, value, beforeSend ->
        if (beforeSend(locked)) { writes += name to value; writeOutcome } else WriteOutcome.TRANSIENT
    }

    private fun channel(vararg state: Int?): WiperServiceChannel {
        states.clear()
        states.addAll(state.toList())
        readFids.clear()
        return WiperServiceChannel(
            writer,
            WiperReader { dev, fid ->
                readFids += fid
                if (dev == autoWipersAddr.device && fid == autoWipersAddr.fid) {
                    return@WiperReader autoWipers
                }
                assertEquals(WriteAllowlist.WIPER_DEV, dev)
                when (fid) {
                    WriteAllowlist.WIPER_SERVICE_HAS_FID -> if (throwOnHas) error("boom") else has
                    WriteAllowlist.WIPER_SERVICE_STATE_FID -> states.removeFirstOrNull()
                    else -> error("unexpected fid $fid")
                }
            },
            speed = { speedNow },
            gear = { gearNow },
        )
    }

    @Test fun `a support flag other than 2 is not equipped and writes nothing`() = runTest {
        for (value in listOf(0, 1, 3, 65535)) {
            has = value
            assertEquals("has=$value", WiperServiceChannel.Result.NOT_EQUIPPED, channel(2).raise().result)
            assertEquals("has=$value", WiperServiceChannel.Result.NOT_EQUIPPED, channel(0).park().result)
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun `an unreadable support flag is unreachable and writes nothing`() = runTest {
        for (value in listOf(null, -10011)) {
            has = value
            assertEquals("has=$value", WiperServiceChannel.Result.UNREACHABLE, channel(2).raise().result)
        }
        has = 2
        throwOnHas = true
        assertEquals(WiperServiceChannel.Result.UNREACHABLE, channel(2).raise().result)
        assertTrue(writes.isEmpty())
    }

    @Test fun `raise on P at standstill writes 1 once and the service state confirms it`() = runTest {
        val out = channel(2, 2, 1).raise()
        assertEquals(listOf("wiper_service_up" to 1), writes)
        assertEquals(WiperServiceChannel.Result.OK, out.result)
        assertTrue(out.written)
        assertEquals(1, out.state)
    }

    @Test fun `raise outside P or while moving writes nothing`() = runTest {
        val cases = listOf<Pair<Int?, Int?>>(4 to 0, 3 to 0, null to 0, PARK to 1, PARK to null)
        for ((g, kmh) in cases) {
            gearNow = g
            speedNow = kmh
            val out = channel(2).raise()
            assertEquals("gear=$g speed=$kmh", WiperServiceChannel.Result.BLOCKED, out.result)
            assertFalse(out.written)
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun `raise is held when the car leaves P or starts moving right before the send`() = runTest {
        lockedGear = { 4 }
        val outGear = channel(2).raise()
        assertEquals(WiperServiceChannel.Result.BLOCKED, outGear.result)
        assertFalse(outGear.written)
        lockedGear = { gearNow }
        lockedSpeed = { 2.5f }
        val outSpeed = channel(2).raise()
        assertEquals(WiperServiceChannel.Result.BLOCKED, outSpeed.result)
        lockedSpeed = { null }
        assertEquals(WiperServiceChannel.Result.BLOCKED, channel(2).raise().result)
        assertTrue(writes.isEmpty())
    }

    @Test fun `park works in any gear and at any speed`() = runTest {
        gearNow = 4
        speedNow = 60
        lockedGear = { error("park must not read the gear at the send") }
        val out = channel(1, 2).park()
        assertEquals(listOf("wiper_service_park" to 2), writes)
        assertEquals(WiperServiceChannel.Result.OK, out.result)
        assertEquals(2, out.state)
    }

    @Test fun `a wiper already where it should be is OK without a write`() = runTest {
        assertEquals(WiperServiceChannel.Result.OK, channel(1).raise().result)
        assertEquals(WiperServiceChannel.Result.OK, channel(2).park().result)
        assertTrue(writes.isEmpty())
    }

    @Test fun `an unreadable state before does not stop a raise on P`() = runTest {
        val out = channel(null, 1).raise()
        assertEquals(listOf("wiper_service_up" to 1), writes)
        assertEquals(WiperServiceChannel.Result.OK, out.result)
    }

    @Test fun `a write the transport could not send is unreachable`() = runTest {
        writeOutcome = WriteOutcome.TRANSIENT
        val out = channel(2).raise()
        assertEquals(WiperServiceChannel.Result.UNREACHABLE, out.result)
        assertFalse(out.written)
    }

    @Test fun `a state that stays parked after the write is no effect`() = runTest {
        val out = channel(2, 2, 2, 2, 2, 2, 2).raise()
        assertEquals(WiperServiceChannel.Result.NO_EFFECT, out.result)
        assertTrue(out.written)
    }

    @Test fun `a state that does not read after the write is unconfirmed`() = runTest {
        val out = channel(2).raise()
        assertEquals(WiperServiceChannel.Result.UNCONFIRMED, out.result)
        assertTrue(out.written)
    }

    @Test fun `raise is held when the car leaves P while the speed is read right before the send`() = runTest {
        // The last check read the gear first: a shift during the speed read went out on the old P.
        lockedSpeed = { lockedGear = { 4 }; 0f }
        val out = channel(2).raise()
        assertEquals(WiperServiceChannel.Result.BLOCKED, out.result)
        assertTrue(writes.isEmpty())
    }

    @Test fun `an unknown state that stays the same after the write is unconfirmed, not no effect`() = runTest {
        val out = channel(0, 0, 0, 0, 0, 0, 0).raise()
        assertEquals(WiperServiceChannel.Result.UNCONFIRMED, out.result)
    }

    @Test fun `a send whose answer was lost is still read back`() = runTest {
        writeOutcome = WriteOutcome.TRANSIENT
        val out = channel(2, 1).raise()
        assertEquals(listOf("wiper_service_up" to 1), writes)
        assertEquals(WiperServiceChannel.Result.OK, out.result)
        assertTrue(out.written)
    }

    @Test fun `issue 527 - park succeeds when state is raised even if HAS_FID is not 2`() = runTest {
        val fixtureLines = checkNotNull(
            javaClass.classLoader?.getResourceAsStream("native-stack-fixtures/wiper-park-527-songplus.txt")
        ) { "missing wiper-park-527-songplus.txt" }
            .bufferedReader()
            .readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        val upOkLine = fixtureLines.first { it.startsWith("wiper_service_up ") && it.contains("verdict=OK") }
        val parkFailLine = fixtureLines.first { it.startsWith("wiper_service_park ") && it.contains("verdict=no wiper service") }
        val raisedState = Regex("""rb=(\d+)""").find(upOkLine)!!.groupValues[1].toInt()
        val parkTarget = Regex("""req=(\d+)""").find(parkFailLine)!!.groupValues[1].toInt()
        val fixtureFid = Regex("""fid=(\d+)""").find(upOkLine)!!.groupValues[1].toInt()
        assertEquals(WriteAllowlist.WIPER_SERVICE_SET_FID, fixtureFid)

        for (value in listOf(0, 1, 3, 65535, null)) {
            writes.clear()
            has = value
            val out = channel(raisedState, parkTarget).park()
            assertEquals("has=$value writes", listOf("wiper_service_park" to parkTarget), writes)
            assertEquals("has=$value result", WiperServiceChannel.Result.OK, out.result)
            assertTrue("has=$value written", out.written)
            assertEquals("has=$value state", parkTarget, out.state)
            assertEquals(WriteAllowlist.WIPER_SERVICE_STATE_FID, readFids.first())
            assertFalse(
                "has=$value must bypass WIPER_SERVICE_HAS_FID when state is already raised",
                WriteAllowlist.WIPER_SERVICE_HAS_FID in readFids,
            )
        }
    }

    @Test fun `issue 527 - park still returns NOT_EQUIPPED when HAS_FID != 2 and state is not raised`() = runTest {
        has = 65535
        for (state in listOf(0, 2, 65535, null)) {
            assertEquals("state=$state", WiperServiceChannel.Result.NOT_EQUIPPED, channel(state).park().result)
        }
        assertTrue(writes.isEmpty())
    }

    @Test fun `raise with no effect when auto wipers are on returns BLOCKED with auto_wipers verdict`() = runTest {
        autoWipers = 1
        val out = channel(2, 2, 2, 2, 2, 2, 2).raise()
        assertEquals(WiperServiceChannel.Result.BLOCKED, out.result)
        assertEquals("auto_wipers", out.verdict)
        assertTrue(out.written)
        assertEquals(2, out.state)
    }

    @Test fun `raise with no effect when auto wipers are off or unreadable stays NO_EFFECT`() = runTest {
        for (value in listOf(0, null, 65535, -10011)) {
            autoWipers = value
            val out = channel(2, 2, 2, 2, 2, 2, 2).raise()
            assertEquals("autoWipers=$value", WiperServiceChannel.Result.NO_EFFECT, out.result)
        }
    }

    @Test fun `happy-path raise and park do not read autoWipers`() = runTest {
        autoWipers = 1
        assertEquals(WiperServiceChannel.Result.OK, channel(2, 1).raise().result)
        assertFalse("happy-path raise must not read autoWipers", autoWipersAddr.fid in readFids)
        assertEquals(WiperServiceChannel.Result.NO_EFFECT, channel(1, 1, 1, 1, 1, 1, 1).park().result)
        assertFalse("park must not read autoWipers", autoWipersAddr.fid in readFids)
    }

    private companion object {
        const val PARK = 1
    }
}
