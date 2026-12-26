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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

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
    fun `PriorityMutex preserves strict mutual exclusion under heavy concurrent cancellation`() = runBlocking(Dispatchers.Default) {
        val mutex = PriorityMutex()
        val activeOwners = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)

        repeat(100) { round ->
            coroutineScope {
                val jobs = (0 until 12).map { idx ->
                    val prio = if (idx % 3 == 0) PriorityMutex.Priority.INTERACTIVE else PriorityMutex.Priority.BACKGROUND
                    launch {
                        mutex.withLock(prio) {
                            val now = activeOwners.incrementAndGet()
                            maxConcurrent.accumulateAndGet(now, ::maxOf)
                            try {
                                delay((idx % 3).toLong())
                            } finally {
                                activeOwners.decrementAndGet()
                            }
                        }
                    }
                }
                // Cancel a subset of waiters mid-flight across different phases (queued, handing off, resuming).
                delay(1L)
                jobs[(round + 1) % jobs.size].cancel()
                jobs[(round + 4) % jobs.size].cancel()
                jobs[(round + 7) % jobs.size].cancel()
                jobs.forEach { it.join() }
            }
        }

        assertEquals("never more than one concurrent owner", 1, maxConcurrent.get())
        assertEquals(0, activeOwners.get())
        assertFalse("mutex must be cleanly unlocked after cancellations", mutex.isLocked)
    }

    @Test
    fun `PriorityMutex releases lock when resumed waiter is cancelled before dispatch executes`() = runTest {
        val mutex = PriorityMutex()
        var cancelledWaiterEntered = false
        var thirdWaiterEntered = false

        mutex.lock(PriorityMutex.Priority.BACKGROUND)
        val w1 = launch {
            mutex.withLock(PriorityMutex.Priority.INTERACTIVE) {
                cancelledWaiterEntered = true
            }
        }
        val w2 = launch {
            mutex.withLock(PriorityMutex.Priority.BACKGROUND) {
                thirdWaiterEntered = true
            }
        }
        testScheduler.runCurrent()

        // Unlock directly -> w1 is resumed (queued on testScheduler, not yet dispatched) ->
        // cancel w1 before dispatch -> w1's onCancellation must release the lock to w2.
        mutex.unlock()
        w1.cancel()
        testScheduler.advanceUntilIdle()
        w2.join()

        assertFalse("cancelled waiter must not enter critical section", cancelledWaiterEntered)
        assertTrue("next waiter must receive lock after pre-dispatch cancellation", thirdWaiterEntered)
        assertFalse("mutex must be unlocked at the end", mutex.isLocked)
    }

    @Test
    fun `priorityForTransaction separates driver writes from background poll and diagnostics`() {
        assertEquals(PriorityMutex.Priority.BACKGROUND, priorityForTransaction(HelperBinderProtocol.TX_READ_BATCH))
        assertEquals(PriorityMutex.Priority.BACKGROUND, priorityForTransaction(HelperBinderProtocol.TX_READ_TOP_PROCS))
        assertEquals(PriorityMutex.Priority.INTERACTIVE, priorityForTransaction(HelperBinderProtocol.TX_WRITE))
        assertEquals(PriorityMutex.Priority.INTERACTIVE, priorityForTransaction(HelperBinderProtocol.TX_PRESS_BACK))
    }

    @Test
    fun `AdbBatchReader buildCommand preserves per-item tx codes and readBatch chunks 50 reads into 3 calls`() = runTest {
        val mixedItems = listOf(
            BatchReadItem(tx = 5, dev = 1014, fid = 100),
            BatchReadItem(tx = 7, dev = 1014, fid = 200),
            BatchReadItem(tx = 9, dev = 1001, fid = 300),
        )
        val cmd = AdbBatchReader.buildCommand(mixedItems)
        assertTrue(cmd.contains("service call autoservice 5 i32 1014 i32 100"))
        assertTrue(cmd.contains("service call autoservice 7 i32 1014 i32 200"))
        assertTrue(cmd.contains("service call autoservice 9 i32 1001 i32 300"))

        val adb = mockk<AdbOnDeviceClient>()
        val items = (0 until 50).map { i ->
            BatchReadItem(tx = if (i % 2 == 0) 5 else 7, dev = 1001, fid = 1000 + i)
        }
        var batchCalls = 0
        coEvery { adb.execAutoserviceReadBatch(any()) } answers {
            batchCalls++
            val chunk = firstArg<List<BatchReadItem>>()
            buildString {
                chunk.forEachIndexed { idx, _ ->
                    appendLine("@BM:$idx")
                    when {
                        idx == 3 -> appendLine("Result: Parcel(ffffffff 00000000 '....')")
                        idx % 2 == 0 -> appendLine("Result: Parcel(00000000 0000002a   '....*...')")
                        else -> appendLine("Result: Parcel(    00000000 00000064   '....d...')")
                    }
                }
            }
        }

        val results = AdbBatchReader.readBatch(adb, items)
        assertNotNull(results)
        assertEquals("50 items / 24 per chunk = 3 batch calls", 3, batchCalls)
        assertEquals(50, results!!.size)
        assertEquals(0 to 0x2a, results[0])
        assertEquals(0 to 0x64, results[1])
        assertEquals(-1 to 0, results[3])
    }

    @Test
    fun `AdbBatchReader returns null when adb batch exec fails`() = runTest {
        val adb = mockk<AdbOnDeviceClient>()
        coEvery { adb.execAutoserviceReadBatch(any()) } returns null
        val items = listOf(BatchReadItem(5, 1001, 100))
        assertNull(AdbBatchReader.readBatch(adb, items))
    }

    @Test
    fun `NativeParsReader tiered polling reads slow fields every 15s and refreshes immediately after slow push`() = runTest {
        assertFalse("keyBatteryStatus is an automation trigger and must stay fast", "keyBatteryStatus" in TieredFidBatch.SLOW_FIELDS)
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
        val gate = mockk<BatchReadGate>(relaxed = true) { coEvery { mode() } returns BatchMode.ACTIVE }
        val settings = mockk<SettingsRepository> { coEvery { getBatteryCapacity() } returns 72.9 }
        val reader = NativeParsReader(mockk<AutoserviceClient>(), settings, helper, gate, kindMonitor())
        var nowMs = 1_000L
        reader.elapsedNow = { nowMs }

        // Tick 1: full batch (all FidMap entries), reads exteriorTemp=21.
        val t1 = reader.fetch()
        assertNotNull(t1)
        assertEquals(FidMap.entries.size, requestedSizes[0])
        assertEquals(21, t1!!.exteriorTemp)

        // Tick 2 (+1s): fast batch only, still carries exteriorTemp=21 from last full tick.
        nowMs += 1_000L
        extTempWord = 24
        val t2 = reader.fetch()
        assertNotNull(t2)
        assertEquals(FidMap.entries.size - TieredFidBatch.SLOW_FIELDS.size, requestedSizes[1])
        assertEquals("slow field preserved from last full tick", 21, t2!!.exteriorTemp)

        // Push arrives for a slow field: next tick (+1s) must force a full poll so it never rolls push back.
        nowMs += 1_000L
        TieredFidBatch.notifySlowFieldPushed("exteriorTemp")
        val tPushRefresh = reader.fetch()
        assertNotNull(tPushRefresh)
        assertEquals(FidMap.entries.size, requestedSizes[2])
        assertEquals(24, tPushRefresh!!.exteriorTemp)

        // Tick 4 (+15s): full batch again on timer, picks up updated exteriorTemp=27.
        nowMs += TieredFidBatch.SLOW_POLL_INTERVAL_MS
        extTempWord = 27
        val t4 = reader.fetch()
        assertNotNull(t4)
        assertEquals(FidMap.entries.size, requestedSizes[3])
        assertEquals(27, t4!!.exteriorTemp)
    }

    @Test
    fun `NativeParsReader fetchViaAdb uses typed chunked batch transport on AutoserviceClientImpl`() = runTest {
        val adb = mockk<AdbOnDeviceClient>()
        coEvery { adb.isConnected() } returns true
        coEvery { adb.exec(any()) } returns "Result: Parcel(00000000 00000062   '...b')"
        coEvery { adb.execAutoserviceReadBatch(any()) } answers {
            val chunk = firstArg<List<BatchReadItem>>()
            buildString {
                chunk.forEachIndexed { idx, item ->
                    appendLine("@BM:$idx")
                    val wordHex = if (item.tx == 7) {
                        "%08x".format(java.lang.Float.floatToRawIntBits(75.0f))
                    } else {
                        "00000032"
                    }
                    appendLine("Result: Parcel(00000000 $wordHex   '....')")
                }
            }
        }
        val autoservice = AutoserviceClientImpl(adb)
        val gate = mockk<BatchReadGate> { coEvery { mode() } returns BatchMode.OFF }
        val settings = mockk<SettingsRepository> { coEvery { getBatteryCapacity() } returns 72.9 }
        val reader = NativeParsReader(autoservice, settings, mockk(relaxed = true), gate, kindMonitor())

        val data = reader.fetch()
        assertNotNull(data)
        assertEquals(75, data!!.soc)
        coVerify(exactly = 4) { adb.execAutoserviceReadBatch(any()) }
        coVerify(atMost = 2) { adb.exec(any()) }
    }

    @Test
    fun `PushBatchDispatcher evaluates multiple bursts strictly in arrival order without interleaving`() = runBlocking {
        val channel = mockk<com.bydmate.app.data.push.FidPushChannel>()
        io.mockk.every { channel.fieldFor(201) } returns "doorFL"
        val evalMutex = kotlinx.coroutines.sync.Mutex()
        val observed = mutableListOf<Int?>()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val allDone = CompletableDeferred<Unit>()
        val engine = mockk<com.bydmate.app.data.automation.AutomationEngine>()
        io.mockk.every { engine.evaluateMutex } returns evalMutex
        coEvery { engine.evaluate(any(), any()) } coAnswers {
            val door = firstArg<com.bydmate.app.data.remote.DiParsData>().doorFL
            synchronized(observed) {
                observed += door
                if (observed.size == 1) firstEntered.complete(Unit)
            }
            if (observed.size == 1) releaseFirst.await()
            if (synchronized(observed) { observed.size } == 3) allDone.complete(Unit)
        }
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
        )
        try {
            val lastData = kotlinx.coroutines.flow.MutableStateFlow<com.bydmate.app.data.remote.DiParsData?>(
                com.bydmate.app.data.remote.diParsData(doorFL = 0),
            )
            val dispatcher = com.bydmate.app.service.PushBatchDispatcher(
                fidPushChannel = channel,
                automationEngine = engine,
                beltProbeLog = mockk(relaxed = true),
                lastData = lastData,
                sessionStartedAt = kotlinx.coroutines.flow.MutableStateFlow(1L),
                scope = scope,
            )

            // Burst A: door open then door close. Burst B arrives while Burst A step 1 is suspended.
            dispatcher.onBatch(
                listOf(
                    com.bydmate.app.helper.push.FidPushEvent(201, 1, 0.0, 10L),
                    com.bydmate.app.helper.push.FidPushEvent(201, 0, 0.0, 20L),
                ),
            )
            firstEntered.await()
            dispatcher.onBatch(
                listOf(
                    com.bydmate.app.helper.push.FidPushEvent(201, 1, 0.0, 30L),
                ),
            )
            releaseFirst.complete(Unit)
            kotlinx.coroutines.withTimeout(3_000L) { allDone.await() }

            assertEquals("burst B must not interleave inside burst A", listOf(1, 0, 1), observed)
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun `PushBatchDispatcher never drops discrete bursts when more than 64 arrive during evaluate stall`() = runBlocking {
        val channel = mockk<com.bydmate.app.data.push.FidPushChannel>()
        io.mockk.every { channel.fieldFor(202) } returns "gear"
        val evalMutex = kotlinx.coroutines.sync.Mutex()
        val observed = mutableListOf<Int?>()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val allDone = CompletableDeferred<Unit>()
        val totalBursts = 80
        val engine = mockk<com.bydmate.app.data.automation.AutomationEngine>()
        io.mockk.every { engine.evaluateMutex } returns evalMutex
        coEvery { engine.evaluate(any(), any()) } coAnswers {
            val gear = firstArg<com.bydmate.app.data.remote.DiParsData>().gear
            synchronized(observed) {
                observed += gear
                if (observed.size == 1) firstEntered.complete(Unit)
            }
            if (observed.size == 1) releaseFirst.await()
            if (synchronized(observed) { observed.size } == totalBursts) allDone.complete(Unit)
        }
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
        )
        try {
            val lastData = kotlinx.coroutines.flow.MutableStateFlow<com.bydmate.app.data.remote.DiParsData?>(
                com.bydmate.app.data.remote.diParsData(gear = 0),
            )
            val dispatcher = com.bydmate.app.service.PushBatchDispatcher(
                fidPushChannel = channel,
                automationEngine = engine,
                beltProbeLog = mockk(relaxed = true),
                lastData = lastData,
                sessionStartedAt = kotlinx.coroutines.flow.MutableStateFlow(1L),
                scope = scope,
            )

            dispatcher.onBatch(listOf(com.bydmate.app.helper.push.FidPushEvent(202, 1, 0.0, 1L)))
            firstEntered.await()
            for (i in 2..totalBursts) {
                val g = (i % 4) + 1
                dispatcher.onBatch(listOf(com.bydmate.app.helper.push.FidPushEvent(202, g, 0.0, i.toLong())))
            }
            releaseFirst.complete(Unit)
            kotlinx.coroutines.withTimeout(3_000L) { allDone.await() }

            assertEquals("all 80 queued bursts must be delivered without drops", totalBursts, observed.size)
            assertEquals(1, observed.first())
            assertEquals((totalBursts % 4) + 1, observed.last())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    private fun stubTieredPairs(items: List<BatchReadItem>, extTempWord: Int): List<Pair<Int, Int>> {
        val byAddr = FidMap.entries.associateBy { Triple(it.transact, it.device, it.fid) }
        return items.map { item ->
            val field = byAddr[Triple(item.tx, item.dev, item.fid)]?.field
            when {
                field == "exteriorTemp" -> 0 to extTempWord
                item.tx == 7 -> 0 to java.lang.Float.floatToRawIntBits(60.0f)
                else -> 0 to 50
            }
        }
    }

    @Test
    fun `TieredPollState discards stale fast read when slow push arrives mid-flight`() = runTest {
        var extTempWord = 20
        var triggerPushDuringFast = false
        val helper = mockk<HelperClient>()
        coEvery { helper.readBatch(any()) } answers {
            val items = firstArg<List<BatchReadItem>>()
            if (items.size < FidMap.entries.size && triggerPushDuringFast) {
                triggerPushDuringFast = false
                extTempWord = 25
                TieredFidBatch.notifySlowFieldPushed("exteriorTemp")
            }
            stubTieredPairs(items, extTempWord)
        }
        val gate = mockk<BatchReadGate>(relaxed = true) { coEvery { mode() } returns BatchMode.ACTIVE }
        val settings = mockk<SettingsRepository> { coEvery { getBatteryCapacity() } returns 72.9 }
        val reader = NativeParsReader(mockk<AutoserviceClient>(), settings, helper, gate, kindMonitor())
        var nowMs = 1_000L
        reader.elapsedNow = { nowMs }

        assertEquals(20, reader.fetch()!!.exteriorTemp)
        nowMs += 1_000L
        triggerPushDuringFast = true
        assertEquals("in-flight slow push must not roll back to 20", 25, reader.fetch()!!.exteriorTemp)
    }

    @Test
    fun `TieredPollState retries full read after forced full returns null or throws`() = runTest {
        val requestedSizes = mutableListOf<Int>()
        var extTempWord = 20
        var failNextFullWithNull = false
        var failNextFullWithThrow = false
        val helper = mockk<HelperClient>()
        coEvery { helper.readBatch(any()) } answers {
            val items = firstArg<List<BatchReadItem>>()
            requestedSizes += items.size
            val isFull = items.size == FidMap.entries.size
            if (isFull && failNextFullWithNull) {
                failNextFullWithNull = false
                return@answers null
            }
            if (isFull && failNextFullWithThrow) {
                failNextFullWithThrow = false
                throw java.io.IOException("transient binder failure")
            }
            stubTieredPairs(items, extTempWord)
        }
        val gate = mockk<BatchReadGate>(relaxed = true) { coEvery { mode() } returns BatchMode.ACTIVE }
        val settings = mockk<SettingsRepository> { coEvery { getBatteryCapacity() } returns 72.9 }
        val reader = NativeParsReader(mockk<AutoserviceClient>(relaxed = true), settings, helper, gate, kindMonitor())
        var nowMs = 1_000L
        reader.elapsedNow = { nowMs }

        assertEquals(20, reader.fetch()!!.exteriorTemp)

        nowMs += 1_000L
        extTempWord = 28
        TieredFidBatch.notifySlowFieldPushed("exteriorTemp")
        failNextFullWithNull = true
        assertNull(reader.fetch())

        nowMs += 1_000L
        assertEquals("next tick after null full read must retry full", 28, reader.fetch()!!.exteriorTemp)
        assertEquals(FidMap.entries.size, requestedSizes.last())

        nowMs += 1_000L
        extTempWord = 31
        TieredFidBatch.notifySlowFieldPushed("exteriorTemp")
        failNextFullWithThrow = true
        runCatching { reader.fetch() }

        nowMs += 1_000L
        assertEquals("next tick after throwing full read must retry full", 31, reader.fetch()!!.exteriorTemp)
        assertEquals(FidMap.entries.size, requestedSizes.last())
    }

    @Test
    fun `AdbBatchReader rejects marker-only malformed output so NativeParsReader falls back to per-fid ADB`() = runTest {
        val adb = mockk<AdbOnDeviceClient>()
        coEvery { adb.isConnected() } returns true
        // Malformed batch output: markers without any Parcel lines.
        coEvery { adb.execAutoserviceReadBatch(any()) } returns "@BM:0\n@BM:1\n"
        // Per-fid fallback replies cleanly with valid SOC float (75.0f) and int values.
        coEvery { adb.exec(any()) } answers {
            val cmd = firstArg<String>()
            if (cmd.contains("autoservice 7 ")) {
                "Result: Parcel(00000000 %08x '....')".format(java.lang.Float.floatToRawIntBits(75.0f))
            } else {
                "Result: Parcel(00000000 00000032 '....')"
            }
        }
        assertNull(AdbBatchReader.readBatch(adb, listOf(BatchReadItem(5, 1001, 100))))

        val autoservice = AutoserviceClientImpl(adb)
        val gate = mockk<BatchReadGate> { coEvery { mode() } returns BatchMode.OFF }
        val settings = mockk<SettingsRepository> { coEvery { getBatteryCapacity() } returns 72.9 }
        val reader = NativeParsReader(autoservice, settings, mockk(relaxed = true), gate, kindMonitor())

        val snapshot = reader.fetch()
        assertNotNull("malformed batch reply must fall back cleanly to per-fid ADB", snapshot)
        assertEquals(75, snapshot!!.soc)
    }

    @Test
    fun `AdbBatchReader rejects partially truncated chunk reply so NativeParsReader falls back to per-fid ADB`() = runTest {
        val adb = mockk<AdbOnDeviceClient>()
        coEvery { adb.isConnected() } returns true
        // Chunk with valid first item (SOC 75%) and truncated second item (no Parcel line).
        val truncated = "@BM:0\nResult: Parcel(00000000 42960000 '....')\n@BM:1\n"
        coEvery { adb.execAutoserviceReadBatch(any()) } returns truncated
        coEvery { adb.exec(any()) } answers {
            val cmd = firstArg<String>()
            if (cmd.contains("autoservice 7 ")) {
                "Result: Parcel(00000000 %08x '....')".format(java.lang.Float.floatToRawIntBits(75.0f))
            } else {
                "Result: Parcel(00000000 00000032 '....')"
            }
        }
        val twoItems = listOf(BatchReadItem(7, 1014, 100), BatchReadItem(5, 1014, 200))
        assertNull("truncated chunk missing Parcel for @BM:1 must return null", AdbBatchReader.readBatch(adb, twoItems))

        // Mid-line truncated Parcel (e.g. 'Result: Parcel(00000000 0000' without closing paren/word) must also return null.
        val midLineTruncated = "@BM:0\nResult: Parcel(00000000 42960000 '....')\n@BM:1\nResult: Parcel(00000000 0000"
        coEvery { adb.execAutoserviceReadBatch(any()) } returns midLineTruncated
        assertNull("mid-line truncated Parcel must return null", AdbBatchReader.readBatch(adb, twoItems))

        val autoservice = AutoserviceClientImpl(adb)
        val gate = mockk<BatchReadGate>(relaxed = true) { coEvery { mode() } returns BatchMode.OFF }
        val settings = mockk<SettingsRepository> { coEvery { getBatteryCapacity() } returns 72.9 }
        val reader = NativeParsReader(autoservice, settings, mockk(relaxed = true), gate, kindMonitor())

        val snapshot = reader.fetch()
        assertNotNull("partially truncated batch must fall back to per-fid reads", snapshot)
        assertEquals(75, snapshot!!.soc)
        assertNotNull("tail fields must still be populated via per-fid fallback", snapshot.gear)
    }

    @Test
    fun `NativeParsReader per-fid fallback invalidates cached slow fields so next batch does not roll back`() = runTest {
        var extTemp = 20
        var failBatch = false
        val byAddr = FidMap.entries.associateBy { Triple(it.transact, it.device, it.fid) }
        val extEntry = FidMap.byField.getValue("exteriorTemp")
        val adb = mockk<AdbOnDeviceClient>()
        coEvery { adb.isConnected() } returns true
        coEvery { adb.execAutoserviceReadBatch(any()) } answers {
            if (failBatch) return@answers null
            val chunk = firstArg<List<BatchReadItem>>()
            buildString {
                chunk.forEachIndexed { idx, item ->
                    appendLine("@BM:$idx")
                    val wordHex = when {
                        byAddr[Triple(item.tx, item.dev, item.fid)]?.field == "exteriorTemp" -> "%08x".format(extTemp)
                        item.tx == 7 -> "%08x".format(java.lang.Float.floatToRawIntBits(75.0f))
                        else -> "00000032"
                    }
                    appendLine("Result: Parcel(00000000 $wordHex '....')")
                }
            }
        }
        coEvery { adb.exec(any()) } answers {
            val cmd = firstArg<String>()
            val wordHex = when {
                cmd.contains(" ${extEntry.fid}") -> "%08x".format(extTemp)
                cmd.contains("autoservice 7 ") -> "%08x".format(java.lang.Float.floatToRawIntBits(75.0f))
                else -> "00000032"
            }
            "Result: Parcel(00000000 $wordHex '....')"
        }
        val autoservice = AutoserviceClientImpl(adb)
        val gate = mockk<BatchReadGate>(relaxed = true) { coEvery { mode() } returns BatchMode.OFF }
        val settings = mockk<SettingsRepository> { coEvery { getBatteryCapacity() } returns 72.9 }
        val reader = NativeParsReader(autoservice, settings, mockk(relaxed = true), gate, kindMonitor())
        var nowMs = 1_000L
        reader.elapsedNow = { nowMs }

        assertEquals(20, reader.fetch()!!.exteriorTemp)
        nowMs += 1_000L
        extTemp = 25
        failBatch = true
        assertEquals("per-fid fallback reads fresh exteriorTemp=25", 25, reader.fetch()!!.exteriorTemp)

        nowMs += 1_000L
        failBatch = false
        assertEquals("next batch after per-fid fallback must refresh full and keep 25", 25, reader.fetch()!!.exteriorTemp)
    }

    @Test
    fun `PushBatchDispatcher notifies TieredPollState on maxBatTemp and exteriorTemp pushes so next poll runs full`() = runBlocking {
        val requestedSizes = mutableListOf<Int>()
        var extTempWord = 21
        var maxBatTempWord = 39 + 40
        val byAddr = FidMap.entries.associateBy { Triple(it.transact, it.device, it.fid) }
        val helper = mockk<HelperClient>()
        coEvery { helper.readBatch(any()) } answers {
            val items = firstArg<List<BatchReadItem>>()
            requestedSizes += items.size
            items.map { item ->
                when (byAddr[Triple(item.tx, item.dev, item.fid)]?.field) {
                    "exteriorTemp" -> 0 to extTempWord
                    "maxBatTemp", "minBatTemp" -> 0 to maxBatTempWord
                    else -> if (item.tx == 7) 0 to java.lang.Float.floatToRawIntBits(60.0f) else 0 to 50
                }
            }
        }
        val gate = mockk<BatchReadGate>(relaxed = true) { coEvery { mode() } returns BatchMode.ACTIVE }
        val settings = mockk<SettingsRepository> { coEvery { getBatteryCapacity() } returns 72.9 }
        val reader = NativeParsReader(mockk<AutoserviceClient>(relaxed = true), settings, helper, gate, kindMonitor())
        var nowMs = 1_000L
        reader.elapsedNow = { nowMs }

        val channel = mockk<com.bydmate.app.data.push.FidPushChannel>()
        io.mockk.every { channel.fieldFor(301) } returns "maxBatTemp"
        io.mockk.every { channel.fieldFor(302) } returns "exteriorTemp"
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        try {
            val dispatcher = com.bydmate.app.service.PushBatchDispatcher(
                fidPushChannel = channel,
                automationEngine = mockk(relaxed = true),
                beltProbeLog = mockk(relaxed = true),
                lastData = kotlinx.coroutines.flow.MutableStateFlow(com.bydmate.app.data.remote.diParsData()),
                sessionStartedAt = kotlinx.coroutines.flow.MutableStateFlow(1L),
                scope = scope,
            )
            assertEquals(39, reader.fetch()!!.maxBatTemp)

            nowMs += 1_000L
            maxBatTempWord = 42 + 40
            dispatcher.onBatch(listOf(com.bydmate.app.helper.push.FidPushEvent(301, maxBatTempWord, 0.0, 10L)))
            assertEquals(42, reader.fetch()!!.maxBatTemp)
            assertEquals("maxBatTemp push must force full poll", FidMap.entries.size, requestedSizes.last())

            nowMs += 1_000L
            extTempWord = 26
            dispatcher.onBatch(listOf(com.bydmate.app.helper.push.FidPushEvent(302, extTempWord, 0.0, 20L)))
            assertEquals(26, reader.fetch()!!.exteriorTemp)
            assertEquals("exteriorTemp push must force full poll", FidMap.entries.size, requestedSizes.last())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }
}
