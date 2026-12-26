package com.bydmate.app.perf

import com.bydmate.app.data.autoservice.AdbBatchReader
import com.bydmate.app.data.autoservice.AdbOnDeviceClient
import com.bydmate.app.data.autoservice.AutoserviceClient
import com.bydmate.app.data.autoservice.AutoserviceClientImpl
import com.bydmate.app.data.nativestack.BatchMode
import com.bydmate.app.data.nativestack.BatchReadGate
import com.bydmate.app.data.nativestack.FidMap
import com.bydmate.app.data.nativestack.NativeParsReader
import com.bydmate.app.data.nativestack.TieredFidBatch
import com.bydmate.app.data.nativestack.kindMonitor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.BatchReadItem
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.PriorityMutex
import com.bydmate.app.data.vehicle.priorityForTransaction
import com.bydmate.app.helper.HelperBinderProtocol
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave3PerfTest {

    @Test
    fun `PriorityMutex lets interactive driver command preempt queued background polls`() = runTest {
        val mutex = PriorityMutex()
        val order = mutableListOf<String>()
        val holdGate = CompletableDeferred<Unit>()
        val holderEntered = CompletableDeferred<Unit>()

        val holder = launch {
            mutex.withLock(PriorityMutex.Priority.BACKGROUND) {
                holderEntered.complete(Unit)
                holdGate.await()
                order += "holder"
            }
        }
        holderEntered.await()
        assertTrue(mutex.isLocked)

        val bg1 = launch { mutex.withLock(PriorityMutex.Priority.BACKGROUND) { order += "bg1" } }
        val bg2 = launch { mutex.withLock(PriorityMutex.Priority.BACKGROUND) { order += "bg2" } }
        val driver = launch { mutex.withLock(PriorityMutex.Priority.INTERACTIVE) { order += "driver" } }
        testScheduler.runCurrent()

        holdGate.complete(Unit)
        holder.join()
        driver.join()
        bg1.join()
        bg2.join()

        assertFalse(mutex.isLocked)
        assertEquals(listOf("holder", "driver", "bg1", "bg2"), order)
    }

    @Test
    fun `PriorityMutex handles waiter cancellation without stalling subsequent waiters`() = runTest {
        val mutex = PriorityMutex()
        val holdGate = CompletableDeferred<Unit>()
        val holderEntered = CompletableDeferred<Unit>()
        val ran = CompletableDeferred<Boolean>()

        val holder = launch {
            mutex.withLock(PriorityMutex.Priority.BACKGROUND) {
                holderEntered.complete(Unit)
                holdGate.await()
            }
        }
        holderEntered.await()

        val cancelled = launch { mutex.withLock(PriorityMutex.Priority.INTERACTIVE) { error("cancelled") } }
        val survivor = launch { mutex.withLock(PriorityMutex.Priority.BACKGROUND) { ran.complete(true) } }
        testScheduler.runCurrent()

        cancelled.cancel()
        testScheduler.runCurrent()
        holdGate.complete(Unit)

        holder.join()
        survivor.join()
        assertTrue(ran.await())
        assertFalse(mutex.isLocked)
    }

    @Test
    fun `priorityForTransaction separates driver writes from background poll and diagnostics`() {
        assertEquals(PriorityMutex.Priority.BACKGROUND, priorityForTransaction(HelperBinderProtocol.TX_READ_BATCH))
        assertEquals(PriorityMutex.Priority.BACKGROUND, priorityForTransaction(HelperBinderProtocol.TX_READ_TOP_PROCS))
        assertEquals(PriorityMutex.Priority.INTERACTIVE, priorityForTransaction(HelperBinderProtocol.TX_WRITE))
        assertEquals(PriorityMutex.Priority.INTERACTIVE, priorityForTransaction(HelperBinderProtocol.TX_PRESS_BACK))
    }

    @Test
    fun `AdbBatchReader chunks 50 reads into 3 shell calls and parses Android 10 and 14 Parcel formats`() = runTest {
        val adb = mockk<AdbOnDeviceClient>()
        val items = (0 until 50).map { i -> BatchReadItem(tx = 5, dev = 1001, fid = 1000 + i) }
        var execCalls = 0
        coEvery { adb.exec(any()) } answers {
            execCalls++
            val cmd = firstArg<String>()
            val indices = Regex("""@BM:(\d+)""").findAll(cmd).map { it.groupValues[1].toInt() }.toList()
            buildString {
                for (idx in indices) {
                    appendLine("@BM:$idx")
                    when {
                        idx == 3 -> appendLine("Result: Parcel(ffffffff 00000000 '....')") // failed item
                        idx % 2 == 0 -> appendLine("Result: Parcel(00000000 0000002a   '....*...')") // Android 10
                        else -> appendLine("Result: Parcel(    00000000 00000064   '....d...')") // Android 14
                    }
                }
            }
        }

        val results = AdbBatchReader.readBatch(adb, items)
        assertNotNull(results)
        assertEquals("50 items / 24 per chunk = 3 exec calls", 3, execCalls)
        assertEquals(50, results!!.size)
        assertEquals(0 to 0x2a, results[0])
        assertEquals(0 to 0x64, results[1])
        assertEquals(-1 to 0, results[3])
    }

    @Test
    fun `AdbBatchReader returns null when adb exec fails`() = runTest {
        val adb = mockk<AdbOnDeviceClient>()
        coEvery { adb.exec(any()) } returns null
        val items = listOf(BatchReadItem(5, 1001, 100))
        assertNull(AdbBatchReader.readBatch(adb, items))
    }

    @Test
    fun `NativeParsReader tiered polling reads slow fields every 15s and preserves them on intermediate fast ticks`() = runTest {
        val requestedSizes = mutableListOf<Int>()
        var extTempWord = 21
        val helper = mockk<HelperClient>()
        coEvery { helper.readBatch(any()) } answers {
            val items = firstArg<List<BatchReadItem>>()
            requestedSizes += items.size
            val byAddr = FidMap.entries.associateBy { Triple(it.transact, it.device, it.fid) }
            items.map { item ->
                val field = byAddr[Triple(item.tx, item.dev, item.fid)]?.field
                when {
                    field == "exteriorTemp" -> 0 to extTempWord
                    item.tx == 7 -> 0 to java.lang.Float.floatToRawIntBits(60.0f)
                    else -> 0 to 50
                }
            }
        }
        val gate = mockk<BatchReadGate> { coEvery { mode() } returns BatchMode.ACTIVE }
        val settings = mockk<SettingsRepository> { coEvery { getBatteryCapacity() } returns 72.9 }
        val reader = NativeParsReader(mockk<AutoserviceClient>(), settings, helper, gate, kindMonitor())
        var nowMs = 1_000L
        reader.elapsedNow = { nowMs }

        // Tick 1: full batch (all FidMap entries), reads exteriorTemp=21.
        val t1 = reader.fetch()
        assertNotNull(t1)
        assertEquals(FidMap.entries.size, requestedSizes[0])
        assertEquals(21, t1!!.exteriorTemp)

        // Tick 2 (+1s): fast batch only (fewer items), still carries exteriorTemp=21 from last full tick.
        nowMs += 1_000L
        extTempWord = 24
        val t2 = reader.fetch()
        assertNotNull(t2)
        assertTrue("fast tick must poll fewer items than full", requestedSizes[1] < FidMap.entries.size)
        assertEquals(FidMap.entries.size - TieredFidBatch.SLOW_FIELDS.size, requestedSizes[1])
        assertEquals("slow field preserved from last full tick", 21, t2!!.exteriorTemp)

        // Tick 3 (+15s): full batch again, picks up updated exteriorTemp=24.
        nowMs += TieredFidBatch.SLOW_POLL_INTERVAL_MS
        val t3 = reader.fetch()
        assertNotNull(t3)
        assertEquals(FidMap.entries.size, requestedSizes[2])
        assertEquals(24, t3!!.exteriorTemp)
    }

    @Test
    fun `NativeParsReader fetchViaAdb uses chunked batch transport on AutoserviceClientImpl`() = runTest {
        val adb = mockk<AdbOnDeviceClient>()
        coEvery { adb.isConnected() } returns true
        coEvery { adb.exec(any()) } answers {
            val cmd = firstArg<String>()
            if (cmd.contains("@BM:")) {
                val indices = Regex("""@BM:(\d+)""").findAll(cmd).map { it.groupValues[1].toInt() }.toList()
                buildString {
                    for (idx in indices) {
                        appendLine("@BM:$idx")
                        val wordHex = if (cmd.contains("service call autoservice 7")) {
                            "%08x".format(java.lang.Float.floatToRawIntBits(75.0f))
                        } else {
                            "00000032"
                        }
                        appendLine("Result: Parcel(00000000 $wordHex   '....')")
                    }
                }
            } else {
                // isAvailable probe (SoH)
                "Result: Parcel(00000000 00000062   '...b')"
            }
        }
        val autoservice = AutoserviceClientImpl(adb)
        val gate = mockk<BatchReadGate> { coEvery { mode() } returns BatchMode.OFF }
        val settings = mockk<SettingsRepository> { coEvery { getBatteryCapacity() } returns 72.9 }
        val reader = NativeParsReader(autoservice, settings, mockk(relaxed = true), gate, kindMonitor())

        val data = reader.fetch()
        assertNotNull(data)
        // 1 probe (isAvailable) + 4 chunks (95 / 24 = 4) + at most 1 hvCurrent fallback = <= 6 execs (vs 95+ before!)
        coVerify(atMost = 6) { adb.exec(any()) }
    }
}
