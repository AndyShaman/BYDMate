package com.bydmate.app.data.vehicle

import android.app.Application
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.data.autoservice.AutoserviceClient
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.testDispatcher
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.VehicleWriteLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.VehicleWriteLogEntity
import com.bydmate.app.data.nativestack.FidAddresses
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Last-instant beforeSend Park (gear == 1) + standstill (speed == 0) guard inside
 * HelperClientImpl's transport mutex for `front_trunk_open` and `trunk_open` (F1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VehicleApiTrunkGuardTest {

    private abstract class FakeIBinder : IBinder {
        override fun isBinderAlive(): Boolean = true
        override fun pingBinder(): Boolean = true
        override fun getInterfaceDescriptor(): String = HelperBinderProtocol.DESCRIPTOR
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        @Suppress("OVERRIDE_DEPRECATION")
        override fun dump(fd: java.io.FileDescriptor, args: Array<String>?) = Unit
        override fun dumpAsync(fd: java.io.FileDescriptor, args: Array<String>?) = Unit
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = Unit
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = true
    }

    private class TrunkGuardBinder(
        private val holdLatch: CountDownLatch? = null,
    ) : FakeIBinder() {
        val transactCount = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val firstReturned = AtomicBoolean(false)
        val guardReadHappened = CountDownLatch(1)
        val readSawFirstReturned = AtomicBoolean(false)
        val readSawMutexLocked = AtomicBoolean(false)
        val speedStatus = AtomicInteger(0)
        val speedBits = AtomicInteger(java.lang.Float.floatToRawIntBits(0f))
        val gearStatus = AtomicInteger(0)
        val gearWord = AtomicInteger(1)
        val writes = CopyOnWriteArrayList<Triple<Int, Int, Int>>()
        var mutexLockedNow: () -> Boolean = { false }

        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val callIndex = transactCount.incrementAndGet()
            if (holdLatch != null && callIndex == 1) {
                firstStarted.countDown()
                assertTrue("holdLatch never opened", holdLatch.await(LATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                reply!!.writeInt(1)
                reply.writeInt(0)
                reply.setDataPosition(0)
                firstReturned.set(true)
                return true
            }
            when (code) {
                HelperBinderProtocol.TX_READ_BATCH -> {
                    readSawFirstReturned.set(firstReturned.get())
                    readSawMutexLocked.set(mutexLockedNow())
                    guardReadHappened.countDown()
                    data.setDataPosition(0)
                    data.enforceInterface(HelperBinderProtocol.DESCRIPTOR)
                    val n = data.readInt()
                    reply!!.writeInt(n)
                    val speedAddr = FidAddresses.of("speed")
                    val gearAddr = FidAddresses.of("gear")
                    repeat(n) {
                        data.readInt() // tx
                        val dev = data.readInt()
                        val fid = data.readInt()
                        when {
                            dev == speedAddr.device && fid == speedAddr.fid -> {
                                reply.writeInt(speedStatus.get())
                                reply.writeInt(speedBits.get())
                            }
                            dev == gearAddr.device && fid == gearAddr.fid -> {
                                reply.writeInt(gearStatus.get())
                                reply.writeInt(gearWord.get())
                            }
                            else -> {
                                reply.writeInt(-1)
                                reply.writeInt(0)
                            }
                        }
                    }
                }
                HelperBinderProtocol.TX_WRITE -> {
                    data.setDataPosition(0)
                    data.enforceInterface(HelperBinderProtocol.DESCRIPTOR)
                    writes += Triple(data.readInt(), data.readInt(), data.readInt())
                    reply!!.writeInt(1)
                    reply.writeInt(0)
                }
                else -> return false
            }
            reply.setDataPosition(0)
            return true
        }
    }

    private val trunkActions = listOf("front_trunk_open", "trunk_open", "open_trunk")

    private val allowlist = WriteAllowlist(
        mapOf(
            "front_trunk_open" to WriteAllowlist.LIVE_VALIDATED.first { it.actionName == "front_trunk_open" },
            "trunk_open" to WriteEntry(
                actionName = "trunk_open",
                dev = 1001,
                writeFid = 1125122080,
                readbackFid = null,
                valueMin = 1,
                valueMax = 1,
                category = "trunk",
                validated = false,
                source = "competitor-actions",
            ),
            "open_trunk" to WriteEntry(
                actionName = "open_trunk",
                dev = 1001,
                writeFid = 1125122080,
                readbackFid = null,
                valueMin = 1,
                valueMax = 1,
                category = "trunk",
                validated = false,
                source = "competitor-actions",
            ),
        )
    )

    private val seatStore = object : SeatChannelStore {
        override fun winner() = SeatChannel.UNKNOWN
        override fun setWinner(channel: SeatChannel) = Unit
        override fun reprobeExhausted() = false
        override fun claimReprobe() = true
    }

    private val windowStore = object : WindowChannelStore {
        override fun winner() = WindowChannel.UNKNOWN
        override fun setWinner(channel: WindowChannel) = Unit
        override fun ctrlCandidateAtMs() = 0L
        override fun setCtrlCandidateAtMs(ts: Long) = Unit
    }

    private fun newApi(binder: IBinder, audit: MutableList<VehicleWriteLogEntity>): Pair<VehicleApiImpl, HelperClientImpl> {
        val client = object : HelperClientImpl() {
            override fun resolveBinder(): IBinder = binder
        }
        val dao = mockk<VehicleWriteLogDao>(relaxed = true) {
            coEvery { insert(capture(audit)) } returns Unit
        }
        val api = VehicleApiImpl(
            autoservice = mockk<AutoserviceClient>(relaxed = true),
            helper = client,
            allowlist = allowlist,
            writeLogDao = dao,
            seatStore = seatStore,
            windowStore = windowStore,
        )
        return api to client
    }

    @Before
    fun setUp() {
        FidAddresses.resetToConstants()
        LocalePreferences(ApplicationProvider.getApplicationContext()).setLanguage("ru")
    }

    @After
    fun tearDown() {
        FidAddresses.resetToConstants()
        LocalePreferences(ApplicationProvider.getApplicationContext()).setLanguage("ru")
    }

    @Test
    fun `parked and standing passes beforeSend inside transport mutex and writes to binder`() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            for (action in trunkActions) {
                val binder = TrunkGuardBinder()
                val audit = mutableListOf<VehicleWriteLogEntity>()
                val (api, client) = newApi(binder, audit)
                binder.mutexLockedNow = { client.transportLockedForTest }

                val result = api.doWrite(action, 1)

                assertTrue("$action should succeed when speed=0 and gear=P", result.isSuccess)
                assertTrue(
                    "$action must check speed/gear via beforeSend while transport mutex is held",
                    binder.readSawMutexLocked.get(),
                )
                val entry = allowlist.find(action)!!
                assertEquals(
                    "$action must write once to binder",
                    listOf(Triple(entry.dev, entry.writeFid, 1)),
                    binder.writes.toList(),
                )
            }
        }
    }

    @Test
    fun `queued trunk open sees gear switch from Park to Drive during mutex wait and refuses write`() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            for (action in trunkActions) {
                val holdLatch = CountDownLatch(1)
                val binder = TrunkGuardBinder(holdLatch)
                val audit = mutableListOf<VehicleWriteLogEntity>()
                val (api, client) = newApi(binder, audit)
                binder.mutexLockedNow = { client.transportLockedForTest }
                val queuedEntered = CountDownLatch(1)
                val entry = allowlist.find(action)!!

                val firstCall = async(Dispatchers.IO) { client.writeStatus(dev = 1000, fid = 1, value = 1) }
                try {
                    assertTrue(
                        "$action: first call never reached transact",
                        binder.firstStarted.await(LATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS),
                    )
                    client.onBeforeLock = { queuedEntered.countDown() }
                    binder.gearWord.set(4) // Drive while speed remains 0f

                    val secondCall = async(Dispatchers.IO) { api.doWrite(action, 1) }
                    assertTrue(
                        "$action: queued call never reached lock",
                        queuedEntered.await(LATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS),
                    )

                    binder.guardReadHappened.await(GUARD_RACE_WINDOW_MS, TimeUnit.MILLISECONDS)
                    holdLatch.countDown()
                    assertTrue(
                        "$action: beforeSend batch read never happened",
                        binder.guardReadHappened.await(LATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS),
                    )

                    val result = secondCall.await()
                    firstCall.await()

                    assertTrue("$action guard must wait until first call returned", binder.readSawFirstReturned.get())
                    assertTrue("$action guard must run under transport mutex", binder.readSawMutexLocked.get())
                    val err = result.exceptionOrNull()
                    assertTrue("$action expected StateBlocked, got $err", err is VehicleWriteError.StateBlocked)
                    val blocked = err as VehicleWriteError.StateBlocked
                    assertEquals(action, blocked.action)
                    assertEquals("park_required", blocked.details)
                    assertTrue(
                        "$action must not reach binder on gear=D",
                        binder.writes.none { it.first == entry.dev && it.second == entry.writeFid },
                    )
                    assertTrue(
                        "$action must log pre_send_refused",
                        audit.any { it.actionName == action && it.error == "pre_send_refused" },
                    )
                } finally {
                    holdLatch.countDown()
                }
            }
        }
    }

    @Test
    fun `moving speed in Park is refused by beforeSend with zero binder writes`() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            for (action in trunkActions) {
                val binder = TrunkGuardBinder().apply {
                    gearWord.set(1)
                    speedBits.set(java.lang.Float.floatToRawIntBits(5f))
                }
                val audit = mutableListOf<VehicleWriteLogEntity>()
                val (api, _) = newApi(binder, audit)

                val result = api.doWrite(action, 1)

                val err = result.exceptionOrNull()
                assertTrue("$action expected StateBlocked, got $err", err is VehicleWriteError.StateBlocked)
                assertTrue("$action must write nothing when moving", binder.writes.isEmpty())
                assertTrue(audit.any { it.actionName == action && it.error == "pre_send_refused" })
            }
        }
    }

    @Test
    fun `sentinel or unreadable speed or gear fails closed with zero binder writes`() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val failureCases: List<Pair<String, TrunkGuardBinder.() -> Unit>> = listOf(
                "speed_null" to { speedStatus.set(-1) },
                "speed_sentinel" to { speedBits.set(java.lang.Float.floatToRawIntBits(-1.0f)) },
                "gear_null" to { gearStatus.set(-1) },
                "gear_sentinel" to { gearWord.set(-10011) },
            )
            for (action in trunkActions) {
                for ((label, setup) in failureCases) {
                    val binder = TrunkGuardBinder().apply(setup)
                    val audit = mutableListOf<VehicleWriteLogEntity>()
                    val (api, _) = newApi(binder, audit)

                    val result = api.doWrite(action, 1)

                    val err = result.exceptionOrNull()
                    assertTrue("$action/$label expected StateBlocked, got $err", err is VehicleWriteError.StateBlocked)
                    assertTrue("$action/$label must write nothing", binder.writes.isEmpty())
                    assertTrue(audit.any { it.actionName == action && it.error == "pre_send_refused" })
                }
            }
        }
    }

    @Test
    fun `ActionDispatcher maps park_required StateBlocked to trunk strings and errorCode`() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        val strings = AppStrings(app)

        assertEquals(
            strings.get(R.string.gate_frunk_not_parked),
            ActionDispatcher.paramFailureReason(
                VehicleWriteError.StateBlocked("front_trunk_open", "park_required"),
                strings,
            ),
        )
        assertEquals(
            strings.get(R.string.gate_trunk_not_parked),
            ActionDispatcher.paramFailureReason(
                VehicleWriteError.StateBlocked("trunk_open", "park_required"),
                strings,
            ),
        )
        assertEquals(
            strings.get(R.string.gate_trunk_not_parked),
            ActionDispatcher.paramFailureReason(
                VehicleWriteError.StateBlocked("open_trunk", "park_required"),
                strings,
            ),
        )

        val cases = listOf(
            Triple("前备箱打开", "front_trunk_open", R.string.gate_frunk_not_parked),
            Triple("开后备箱", "open_trunk", R.string.gate_trunk_not_parked),
        )
        for ((command, action, expectedRes) in cases) {
            val vehicleApi = mockk<VehicleApi>(relaxed = true) {
                coEvery { dispatch(command) } returns Result.failure(
                    VehicleWriteError.StateBlocked(action, "park_required"),
                )
            }
            val dispatcher = testDispatcher(vehicleApi, mockk(relaxed = true), app, appStrings = strings).apply {
                readSpeedNow = { 0 }
                readGearNow = { 1 }
            }
            val res = dispatcher.dispatch(ActionDef(command = command, displayName = command, kind = "param"), null)
            assertFalse(res.success)
            assertEquals(strings.get(expectedRes), res.reason)
            assertEquals("park_required", res.errorCode)
        }
    }

    private companion object {
        const val TEST_TIMEOUT_MS = 10_000L
        const val LATCH_TIMEOUT_MS = 5_000L
        const val GUARD_RACE_WINDOW_MS = 200L
    }
}
