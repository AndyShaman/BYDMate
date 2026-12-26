package com.bydmate.app.data.autoservice

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AdbOnDeviceClientTest {

    private fun newClient(fake: AdbProtocol): AdbOnDeviceClientImpl {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val keyStore = AdbKeyStore(ctx)
        val client = AdbOnDeviceClientImpl(ctx, keyStore)
        client.protocolFactory = { fake }
        return client
    }

    private class FakeProtocol(
        var connectResult: Boolean = true,
        var connectThrows: Throwable? = null,
        var execResponses: Map<String, String?> = emptyMap(),
        // Fallback for any command not explicitly listed in execResponses. Defaults to a blank
        // success (what a real redirected shell command returns) so dispatch-only tests don't
        // need to enumerate the exact dynamic command string. Set to null to simulate a
        // dead-socket exec failure (AdbProtocolClient.exec returns null on any transport error).
        var execResult: String? = "",
        override var lastConnectFailure: AdbConnectFailure? = null,
    ) : AdbProtocol {
        var connectCalls = 0
        var execCalls = mutableListOf<String>()
        private var connected = false

        override fun connect(): Boolean {
            connectCalls++
            connectThrows?.let { throw it }
            connected = connectResult
            return connectResult
        }
        override fun exec(cmd: String): String? {
            execCalls += cmd
            return if (execResponses.containsKey(cmd)) execResponses[cmd] else execResult
        }
        override fun isConnected(): Boolean = connected
        override fun disconnect() {
            connected = false
        }
    }

    @Test
    fun `exec write command throws write barrier`() = runTest {
        val client = newClient(FakeProtocol())
        client.connect()
        try {
            // tx=6 is setInt — must be rejected at the boundary.
            client.exec("service call autoservice 6 i32 1014 i32 1145045032")
            fail("Expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("write barrier"))
        }
    }

    @Test
    fun `exec lets the cloud-over-wifi commands through and nothing around them`() = runTest {
        val fake = FakeProtocol()
        val client = newClient(fake)
        client.connect()
        val allowed = listOf(
            "getprop persist.sys.byd.apn_type",
            "getprop gsm.sim.operator.iso-country",
            "service call cloudmanager 7",
            "service call cloudmanager 1 i32 4",
            "service call cloudmanager 1 i32 -5",
            "am broadcast --user 0 -a com.byd.action.RADIO_CONFIG -p com.android.phone -f 0x01000000 " +
                "--es opt_name set_default_data --es apn_type triple_apn",
        )
        allowed.forEach { client.exec(it) }
        assertEquals(allowed, fake.execCalls)

        val refused = listOf(
            "getprop persist.sys.byd.apn_type; reboot",
            "getprop ro.serialno",
            "service call cloudmanager 1 i32 3",
            "service call cloudmanager 2",
            "am broadcast --user 0 -a com.byd.action.RADIO_CONFIG -p com.android.phone -f 0x01000000 " +
                "--es opt_name set_default_data --es apn_type triple_apn; reboot",
        )
        refused.forEach { cmd ->
            try {
                client.exec(cmd)
                fail("Expected the write barrier to refuse: $cmd")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("write barrier"))
            }
        }
        assertEquals(allowed, fake.execCalls)
    }

    @Test
    fun `exec disconnected returns null`() = runTest {
        val client = newClient(FakeProtocol(connectResult = false))
        // Note: not calling connect() — protocol field stays null.
        val result = client.exec("service call autoservice 5 i32 1014 i32 1145045032")
        assertNull(result)
    }

    @Test
    fun `lastConnectFailure is null before any connect`() {
        val client = newClient(FakeProtocol(lastConnectFailure = AdbConnectFailure.UNREACHABLE))
        // No connect yet: the protocol is not even created, so there is nothing to forward.
        assertNull(client.lastConnectFailure())
    }

    @Test
    fun `lastConnectFailure forwards the protocol's classification`() = runTest {
        val fake = FakeProtocol(connectResult = false)
        val client = newClient(fake)
        client.connect()

        fake.lastConnectFailure = AdbConnectFailure.AUTH_REJECTED
        assertEquals(AdbConnectFailure.AUTH_REJECTED, client.lastConnectFailure())
        fake.lastConnectFailure = null
        assertNull(client.lastConnectFailure())
    }

    @Test
    fun `connect protocol returns true returns success`() = runTest {
        val fake = FakeProtocol(connectResult = true)
        val client = newClient(fake)

        val result = client.connect()

        assertTrue(result.isSuccess)
        assertEquals(1, fake.connectCalls)
    }

    @Test
    fun `connect protocol returns false returns failure`() = runTest {
        val fake = FakeProtocol(connectResult = false)
        val client = newClient(fake)

        val result = client.connect()

        assertTrue(result.isFailure)
        assertNotNull(result.exceptionOrNull())
        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test
    fun `connect protocol throws returns failure does not crash`() = runTest {
        val fake = FakeProtocol(connectThrows = RuntimeException("kaboom"))
        val client = newClient(fake)

        val result = client.connect()

        assertTrue(result.isFailure)
        assertEquals("kaboom", result.exceptionOrNull()?.message)
    }

    @Test
    fun `spawnHelper builds app_process classpath command without dex push`() = runTest {
        val fake = FakeProtocol(connectResult = true)
        val client = newClient(fake)

        client.connect()
        val result = client.spawnHelper(TOKEN)

        assertTrue("spawnHelper should return true on successful dispatch", result)
        assertEquals("exactly one exec call should be made", 1, fake.execCalls.size)

        val cmd = fake.execCalls.single()
        assertTrue("must contain setsid", cmd.contains("setsid"))
        assertTrue("must contain CLASSPATH=", cmd.contains("CLASSPATH="))
        assertTrue("must contain app_process", cmd.contains("app_process"))
        assertTrue("must contain --nice-name=bydmate_helper", cmd.contains("--nice-name=bydmate_helper"))
        assertTrue("must contain HelperDaemon class", cmd.contains("com.bydmate.app.helper.HelperDaemon"))
        assertTrue("must contain caller uid", cmd.contains(android.os.Process.myUid().toString()))
        assertTrue("must redirect to bydmate_helper.log", cmd.contains("bydmate_helper.log"))

        // SIGHUP-race fix: the spawning shell must stay alive (poll-loop on the
        // service registry) until the detached app_process has booted and called
        // addService. Otherwise the on-device ADB closes the shell stream the
        // instant the `&` backgrounds the job, adbd SIGHUPs the still-booting JVM,
        // and the daemon dies before its first println (empty log, no registration).
        assertTrue(
            "must keep spawning shell alive until daemon registers (poll-loop)",
            cmd.contains("service list") && cmd.contains("sleep")
        )
        // A daemon that had to publish its Binder by broadcast (#64/#148) never shows up in
        // `service list`, so the loop must also break on READY in the daemon log.
        assertTrue("must also wait on READY in the daemon log", cmd.contains("grep -q READY"))
        // The spawn token is the daemon's second argument.
        assertTrue("must pass the spawn token to the daemon", cmd.contains(TOKEN))

        // Prove no dex push artifacts
        assertFalse("must not contain base64", cmd.contains("base64"))
        assertFalse("must not contain echo", cmd.contains("echo"))
        assertFalse("must not contain helper.dex", cmd.contains("helper.dex"))
    }

    @Test
    fun `killHelper selects by exact process name and never uses pgrep -f`() = runTest {
        val fake = FakeProtocol(connectResult = true)
        val client = newClient(fake)

        client.connect()
        val result = client.killHelper()

        assertTrue("killHelper should return true on successful dispatch", result)
        assertEquals("exactly one exec call should be made", 1, fake.execCalls.size)

        val cmd = fake.execCalls.single()
        // Regression guard: `pgrep -f bydmate_helper` self-matched this very kill shell's
        // cmdline (which contains "bydmate_helper"), so the loop could kill itself before
        // reaching the daemon and leave the stale daemon alive (on-car incident, APK 338).
        assertFalse("must NOT use pgrep -f (self-match bug)", cmd.contains("pgrep"))
        // Must select via ps + exact NAME (comm) equality — the discipline helperHeartbeat uses.
        assertTrue("must select via ps -A -o PID,NAME", cmd.contains("ps -A -o PID,NAME"))
        assertTrue(
            "must match the process NAME exactly (== \"bydmate_helper\")",
            cmd.contains("\$2==\"bydmate_helper\"")
        )
        assertTrue("must kill -9 the selected pids", cmd.contains("kill -9"))
    }

    @Test
    fun `spawnHelper reports failure when exec fails on a dead socket`() = runTest {
        val fake = FakeProtocol(connectResult = true, execResult = null)
        val client = newClient(fake)

        client.connect()
        val result = client.spawnHelper(TOKEN)

        assertFalse("spawnHelper must not claim success when exec returns null", result)
    }

    @Test
    fun `killHelper reports failure when exec fails on a dead socket`() = runTest {
        val fake = FakeProtocol(connectResult = true, execResult = null)
        val client = newClient(fake)

        client.connect()
        val result = client.killHelper()

        assertFalse("killHelper must not claim success when exec returns null", result)
    }

    /**
     * The spawn token is interpolated into the shell command line, so anything but
     * [A-Za-z0-9] must be refused before it can break out of it (#64/#148).
     */
    @Test
    fun `spawnHelper refuses a token that is not plain alphanumeric`() = runTest {
        val fake = FakeProtocol(connectResult = true)
        val client = newClient(fake)
        client.connect()

        for (bad in listOf("short", "", "abcd;id;abcdefghijkl", "abcdef01-2345-6789-abcd")) {
            try {
                client.spawnHelper(bad)
                fail("Expected IllegalArgumentException for token \"$bad\"")
            } catch (_: IllegalArgumentException) { /* expected */ }
        }
        assertEquals("a refused token must never reach the shell", 0, fake.execCalls.size)
    }

    @Test
    fun `helperHeartbeat connects lazily when the process has no protocol yet`() = runTest {
        // A process recreated while the daemon runs never called connect(); reporting "no daemon"
        // there sent HelperBootstrap into kill+respawn on a healthy daemon (#64/#148).
        val fake = FakeProtocol(
            connectResult = true,
            execResponses = mapOf("ps -A -o NAME" to "init\nbydmate_helper\nzygote"),
        )
        val client = newClient(fake)

        assertTrue("a live daemon must be reported even without a prior connect", client.helperHeartbeat())
        assertEquals("the protocol must be connected lazily", 1, fake.connectCalls)
    }

    @Test
    fun `helperHeartbeat stays false when the lazy connect fails`() = runTest {
        val fake = FakeProtocol(connectResult = false)
        val client = newClient(fake)

        assertFalse("no channel means no honest answer about the daemon", client.helperHeartbeat())
        assertEquals("nothing may be executed over a refused connection", 0, fake.execCalls.size)
    }

    @Test
    fun `readHelperLog connects lazily too`() = runTest {
        val fake = FakeProtocol(
            connectResult = true,
            execResponses = mapOf("cat /data/local/tmp/bydmate_helper.log" to "READY via=broadcast"),
        )
        val client = newClient(fake)

        assertEquals("READY via=broadcast", client.readHelperLog())
        assertEquals(1, fake.connectCalls)
    }

    @Test
    fun `execAutoserviceReadBatch permits typed tx 5 and 7 reads and rejects write tx 6`() = runTest {
        val fake = FakeProtocol(
            connectResult = true,
            execResult = "@BM:0\nResult: Parcel(00000000 42960000 '...B')\n@BM:1\nResult: Parcel(00000000 000003e8 '....')\n",
        )
        val client = newClient(fake)
        client.connect()

        val items = listOf(
            com.bydmate.app.data.vehicle.BatchReadItem(tx = 7, dev = 1014, fid = 1246777400),
            com.bydmate.app.data.vehicle.BatchReadItem(tx = 5, dev = 1014, fid = 1246765072),
        )
        val autoservice = AutoserviceClientImpl(client)
        val pairs = autoservice.readBatch(items)

        assertNotNull(pairs)
        assertEquals(2, pairs!!.size)
        assertEquals(0 to 0x42960000, pairs[0])
        assertEquals(0 to 0x000003e8, pairs[1])
        assertEquals(1, fake.execCalls.size)
        assertTrue("tx=7 must be preserved in command: ${fake.execCalls[0]}", fake.execCalls[0].contains("service call autoservice 7 i32 1014 i32 1246777400"))
        assertTrue("tx=5 must be preserved in command: ${fake.execCalls[0]}", fake.execCalls[0].contains("service call autoservice 5 i32 1014 i32 1246765072"))

        // Write tx=6 must still be rejected by the typed write barrier, even inside a mixed batch.
        val badBatches = listOf(
            listOf(com.bydmate.app.data.vehicle.BatchReadItem(tx = 6, dev = 1001, fid = 123)),
            listOf(
                com.bydmate.app.data.vehicle.BatchReadItem(tx = 5, dev = 1001, fid = 100),
                com.bydmate.app.data.vehicle.BatchReadItem(tx = 6, dev = 1001, fid = 123),
            ),
            listOf(com.bydmate.app.data.vehicle.BatchReadItem(tx = 5, dev = -1, fid = 100)),
            (0 until 25).map { com.bydmate.app.data.vehicle.BatchReadItem(tx = 5, dev = 1001, fid = it) },
        )
        for (bad in badBatches) {
            try {
                client.execAutoserviceReadBatch(bad)
                fail("Invalid batch must be rejected: size=${bad.size}")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }

        // tx=9 read item is permitted.
        assertNotNull(client.execAutoserviceReadBatch(listOf(com.bydmate.app.data.vehicle.BatchReadItem(tx = 9, dev = 1001, fid = 77))))
    }

    @Test
    fun `real AdbOnDeviceClientImpl works end-to-end with NativeParsReader fetchViaAdb without tripping write barrier`() = runTest {
        val fake = FakeProtocol(connectResult = true)
        val client = newClient(fake)
        client.connect()
        // Custom protocol responder returning valid SOC float (75.0f) and mileage int (1000) for
        // both single probes (isAvailable) and chunked @BM: batches.
        val smartProto = object : AdbProtocol by fake {
            override fun exec(cmd: String): String {
                fake.execCalls += cmd
                if (!cmd.contains("@BM:")) return "Result: Parcel(00000000 00000062 '...b')"
                val calls = Regex("""@BM:(\d+);\s*service call autoservice (\d+) i32 (\d+) i32 (-?\d+)""").findAll(cmd)
                return buildString {
                    for (m in calls) {
                        val idx = m.groupValues[1]
                        val tx = m.groupValues[2].toInt()
                        val wordHex = if (tx == 7) "%08x".format(java.lang.Float.floatToRawIntBits(75.0f)) else "000003e8"
                        appendLine("@BM:$idx")
                        appendLine("Result: Parcel(00000000 $wordHex '....')")
                    }
                }
            }
        }
        val realClient = newClient(smartProto)
        realClient.connect()
        val autoservice = AutoserviceClientImpl(realClient)
        val gate = io.mockk.mockk<com.bydmate.app.data.nativestack.BatchReadGate> {
            io.mockk.coEvery { mode() } returns com.bydmate.app.data.nativestack.BatchMode.OFF
        }
        val settings = io.mockk.mockk<com.bydmate.app.data.repository.SettingsRepository> {
            io.mockk.coEvery { getBatteryCapacity() } returns 72.9
        }
        val reader = com.bydmate.app.data.nativestack.NativeParsReader(
            autoservice, settings, io.mockk.mockk(relaxed = true), gate,
            com.bydmate.app.data.nativestack.kindMonitor(),
        )

        val snapshot = reader.fetch()
        assertNotNull("real ADB client batch fetch must succeed", snapshot)
        assertEquals(75, snapshot!!.soc)
        assertTrue("must use chunked batch calls (<= 6), saw ${fake.execCalls.size}", fake.execCalls.size <= 6)
        assertTrue("batch commands must include tx=7 float reads", fake.execCalls.any { it.contains("service call autoservice 7 ") })
    }

    private companion object {
        const val TOKEN = "0123456789abcdef0123456789abcdef"
    }
}
