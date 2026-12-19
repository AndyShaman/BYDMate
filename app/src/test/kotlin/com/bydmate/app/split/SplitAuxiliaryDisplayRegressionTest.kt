package com.bydmate.app.split

import android.content.ComponentName
import android.graphics.Rect
import com.bydmate.app.data.vehicle.FreeformLaunchResult
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.RaiseOutcome
import com.bydmate.app.data.vehicle.Split37AreaInfo
import com.bydmate.app.data.vehicle.Split37Root
import com.bydmate.app.data.vehicle.SplitTaskState
import com.bydmate.app.helper.FakeConfig
import com.bydmate.app.helper.FakeTask
import com.bydmate.app.helper.FakeWin
import com.bydmate.app.helper.findTaskState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression for the DiLink 4.0 field dump (BYD Han EV, 2026-12-09): a multi-task navigation
 * package spawns a secondary Activity on an auxiliary virtual display (displayId=2, t7) while its
 * main split pane task (t5) stays alive in freeform on display 0. Covers watchdog ticks, startup
 * confirmation, same-package changeApp, backdrop reassert (including task recreation), and native
 * 3:7 split ticks, while preserving genuine cluster departure detection.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SplitAuxiliaryDisplayRegressionTest {

    private val fixture: List<String> by lazy {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream(FIXTURE)) {
            "missing fixture $FIXTURE"
        }
        stream.bufferedReader().readLines()
    }

    private class RecordingPrefs : SplitPreferences {
        private var saved: SplitPair? = null
        private var enabled: Boolean = true
        override fun getLastPair(): SplitPair? = saved
        override fun saveLastPair(pair: SplitPair) { saved = pair }
        override fun clearLastPair() { saved = null }
        override fun isFeatureEnabled(): Boolean = enabled
        override fun setFeatureEnabled(enabled: Boolean) { this.enabled = enabled }
    }

    private class StubBackdrop : SplitBackdrop {
        private var visible = false
        override suspend fun show(): Boolean { visible = true; return true }
        override fun hide() { visible = false }
    }

    private class RecordingJournal : SplitJournal {
        val lines = mutableListOf<String>()
        override fun append(payload: String) { lines += payload }
        override fun read(): List<String> = lines
    }

    private data class ParsedDump(
        val narrowPkg: String,
        val widePkg: String,
        val narrowTaskId: Int,
        val wideTaskId: Int,
        val wideMode: Int,
        val auxActivity: String,
        val auxTaskId: Int,
        val auxMode: Int,
        val auxDisplayId: Int,
        val auxRect: Rect,
    )

    private fun parseFixture(): ParsedDump {
        val startLine = fixture.first { "start narrow=" in it && "wide=" in it }
        val pkgMatch = requireNotNull(Regex("""narrow=(\S+) wide=(\S+)""").find(startLine))
        val wideRecord = fixture.first { "MapsActivity," in it && "windowingMode =" in it }
        val wideMatch = requireNotNull(Regex("""windowingMode =(\d+) t(\d+)""").find(wideRecord))
        val narrowMove = fixture.first { "move(task=" in it }
        val narrowMatch = requireNotNull(Regex("""move\(task=(\d+)\)""").find(narrowMove))
        val auxConfig = fixture.first { "Override config changes" in it && "for displayId=" in it }
        val auxRectMatch = requireNotNull(Regex("""mBounds=Rect\((\d+), (\d+) - (\d+), (\d+)\)""").find(auxConfig))
        val auxDispMatch = requireNotNull(Regex("""for displayId=(\d+)""").find(auxConfig))
        val auxRecord = fixture.first { "LimitedMapsActivity," in it && "windowingMode =" in it }
        val auxRecMatch = requireNotNull(Regex("""u0 [^/]+/([^,]+),.*windowingMode =(\d+) t(\d+)""").find(auxRecord))
        return ParsedDump(
            narrowPkg = pkgMatch.groupValues[1],
            widePkg = pkgMatch.groupValues[2],
            narrowTaskId = narrowMatch.groupValues[1].toInt(),
            wideTaskId = wideMatch.groupValues[2].toInt(),
            wideMode = wideMatch.groupValues[1].toInt(),
            auxActivity = auxRecMatch.groupValues[1],
            auxTaskId = auxRecMatch.groupValues[3].toInt(),
            auxMode = auxRecMatch.groupValues[2].toInt(),
            auxDisplayId = auxDispMatch.groupValues[1].toInt(),
            auxRect = Rect(
                auxRectMatch.groupValues[1].toInt(),
                auxRectMatch.groupValues[2].toInt(),
                auxRectMatch.groupValues[3].toInt(),
                auxRectMatch.groupValues[4].toInt(),
            ),
        )
    }

    private fun task(
        component: ComponentName,
        taskId: Int,
        mode: Int,
        displayId: Int,
        rect: Rect,
    ) = FakeTask(
        top = component,
        taskId = taskId,
        displayId = displayId,
        configuration = FakeConfig(FakeWin(mode, 1, rect)),
    )

    private fun SplitBounds.toRect() = Rect(left, top, right, bottom)

    private fun helperBackedBy(tasksProvider: () -> List<Any>): HelperClient =
        mockk<HelperClient>(relaxed = true).also { helper ->
            coEvery { helper.forceStop(any()) } returns true
            coEvery { helper.launchFreeform(any(), any(), any(), any(), any(), any(), any()) } returns FreeformLaunchResult.OK
            coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any(), any()) } returns RaiseOutcome.RAISED
            coEvery { helper.getTaskState(any(), any(), any()) } answers {
                val pkg = firstArg<String>()
                val preferredTaskId = secondArg<Int>()
                val preferredDisplayId = thirdArg<Int>()
                findTaskState(pkg, preferredTaskId, preferredDisplayId) { tasksProvider() }?.let {
                    SplitTaskState(it.taskId, it.windowingMode, it.left, it.top, it.right, it.bottom, it.displayId)
                } ?: SplitTaskState(-1, 0, 0, 0, 0, 0, 0)
            }
        }

    @Test
    fun `auxiliary display task ahead in MRU does not trigger false departed over live split pane`() = runTest {
        val dump = parseFixture()
        val (wideBounds, narrowBounds) = boundsFor(SplitSide.RIGHT)
        val wideMainTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, dump.wideMode, 0, wideBounds.toRect(),
        )
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 5, 0, narrowBounds.toRect(),
        )
        val wideAuxTask = task(
            ComponentName(dump.widePkg, dump.auxActivity),
            dump.auxTaskId, dump.auxMode, dump.auxDisplayId, dump.auxRect,
        )

        var atmTasks: List<Any> = listOf(narrowMainTask, wideMainTask)
        val helper = helperBackedBy { atmTasks }
        val journal = RecordingJournal()
        val mgr = SplitSessionManager(
            helper, RecordingPrefs(), StubBackdrop(), backgroundScope,
            tickDelayMs = 1_000, journal = journal,
        )
        val pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.RIGHT)
        assertEquals(SplitStartResult.OK, mgr.start(pair))
        assertEquals(SplitSessionState.Active(pair, dump.narrowTaskId, dump.wideTaskId), mgr.state.value)

        val events = mutableListOf<SplitEvent>()
        val collectJob = backgroundScope.launch { mgr.events.collect { events += it } }
        runCurrent()

        // LimitedMapsActivity spawns in t7 on displayId=2 and jumps ahead of t5 in MRU order
        // while t5 remains alive in freeform on display 0.
        atmTasks = listOf(wideAuxTask, narrowMainTask, wideMainTask)

        advanceTimeBy(1_500)
        runCurrent()

        assertTrue(
            "expected no PaneClosed/departed while wide task ${dump.wideTaskId} is still alive on display 0; " +
                "events=$events journal=${journal.lines}",
            events.isEmpty(),
        )
        assertTrue(
            "journal should not record false departure: ${journal.lines}",
            journal.lines.none { "departed" in it },
        )
        assertEquals(SplitSessionState.Active(pair, dump.narrowTaskId, dump.wideTaskId), mgr.state.value)
        collectJob.cancel()
    }

    @Test
    fun `genuine cluster departure via same-task move still emits PaneClosed`() = runTest {
        val dump = parseFixture()
        val (wideBounds, narrowBounds) = boundsFor(SplitSide.RIGHT)
        val wideMainTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, dump.wideMode, 0, wideBounds.toRect(),
        )
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 5, 0, narrowBounds.toRect(),
        )

        var atmTasks: List<Any> = listOf(narrowMainTask, wideMainTask)
        val helper = helperBackedBy { atmTasks }
        val journal = RecordingJournal()
        val mgr = SplitSessionManager(
            helper, RecordingPrefs(), StubBackdrop(), backgroundScope,
            tickDelayMs = 1_000, journal = journal,
        )
        val pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.RIGHT)
        assertEquals(SplitStartResult.OK, mgr.start(pair))

        val events = mutableListOf<SplitEvent>()
        val collectJob = backgroundScope.launch { mgr.events.collect { events += it } }
        runCurrent()

        // The split pane task itself (t5) moves to cluster display 1.
        val wideMovedToCluster = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, 1, 1, Rect(0, 0, 1280, 480),
        )
        atmTasks = listOf(wideMovedToCluster, narrowMainTask)

        advanceTimeBy(1_500)
        runCurrent()

        assertEquals(listOf(SplitEvent.PaneClosed(Pane.WIDE)), events)
        assertTrue(journal.lines.any { "departed WIDE ${dump.widePkg} display=1 -> picker" in it })
        collectJob.cancel()
    }

    @Test
    fun `genuine cluster departure via REMOVE plus RELAUNCH with new taskId still emits PaneClosed`() = runTest {
        val dump = parseFixture()
        val (wideBounds, narrowBounds) = boundsFor(SplitSide.RIGHT)
        val wideMainTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, dump.wideMode, 0, wideBounds.toRect(),
        )
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 5, 0, narrowBounds.toRect(),
        )

        var atmTasks: List<Any> = listOf(narrowMainTask, wideMainTask)
        val helper = helperBackedBy { atmTasks }
        val journal = RecordingJournal()
        val mgr = SplitSessionManager(
            helper, RecordingPrefs(), StubBackdrop(), backgroundScope,
            tickDelayMs = 1_000, journal = journal,
        )
        val pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.RIGHT)
        assertEquals(SplitStartResult.OK, mgr.start(pair))

        val events = mutableListOf<SplitEvent>()
        val collectJob = backgroundScope.launch { mgr.events.collect { events += it } }
        runCurrent()

        // Original split task t5 is gone and a new task t9 appears on cluster display 1.
        val wideRelaunchedOnCluster = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            9, 1, 1, Rect(0, 0, 1280, 480),
        )
        atmTasks = listOf(wideRelaunchedOnCluster, narrowMainTask)

        advanceTimeBy(1_500)
        runCurrent()

        assertEquals(listOf(SplitEvent.PaneClosed(Pane.WIDE)), events)
        assertTrue(journal.lines.any { "departed WIDE ${dump.widePkg} display=1 -> picker" in it })
        collectJob.cancel()
    }

    @Test
    fun `onBackdropResurfaced passes known taskId, tracks recreated id, and stays pinned on next tick`() = runTest {
        val dump = parseFixture()
        val (wideBounds, narrowBounds) = boundsFor(SplitSide.RIGHT)
        val wideMainTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, dump.wideMode, 0, wideBounds.toRect(),
        )
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 5, 0, narrowBounds.toRect(),
        )
        val wideAuxTask = task(
            ComponentName(dump.widePkg, dump.auxActivity),
            dump.auxTaskId, dump.auxMode, dump.auxDisplayId, dump.auxRect,
        )
        val wideRecreatedTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            37, dump.wideMode, 0, wideBounds.toRect(),
        )

        var atmTasks: List<Any> = listOf(narrowMainTask, wideMainTask)
        val helper = helperBackedBy { atmTasks }
        val journal = RecordingJournal()
        val mgr = SplitSessionManager(
            helper, RecordingPrefs(), StubBackdrop(), backgroundScope,
            tickDelayMs = 1_000, journal = journal,
        )
        val pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.RIGHT)
        assertEquals(SplitStartResult.OK, mgr.start(pair))

        // Auxiliary task t7 is MRU ahead of t5; during reassert, raise recreates t5 -> t37 on display 0.
        atmTasks = listOf(wideAuxTask, narrowMainTask, wideMainTask)
        coEvery { helper.raiseFreeformTaskDetailed(dump.widePkg, 0, any(), dump.wideTaskId) } answers {
            atmTasks = listOf(wideAuxTask, narrowMainTask, wideRecreatedTask)
            RaiseOutcome.RAISED
        }

        val events = mutableListOf<SplitEvent>()
        val collectJob = backgroundScope.launch { mgr.events.collect { events += it } }
        runCurrent()

        mgr.onBackdropResurfaced()

        // Raise received the known split pane id (5), bounds applied to recreated id (37),
        // and Active updated wideTaskId from 5 to 37.
        coVerify(atLeast = 1) { helper.raiseFreeformTaskDetailed(dump.widePkg, 0, any(), dump.wideTaskId) }
        coVerify(atLeast = 1) { helper.setTaskBounds(37, wideBounds.left, wideBounds.top, wideBounds.right, wideBounds.bottom) }
        assertEquals(SplitSessionState.Active(pair, dump.narrowTaskId, 37), mgr.state.value)

        // Next watchdog tick stays pinned to 37 and ignores t7 on display 2.
        advanceTimeBy(1_500)
        runCurrent()

        assertTrue("expected no false departure after task recreation; events=$events", events.isEmpty())
        assertTrue(journal.lines.none { "departed" in it })
        collectJob.cancel()
    }

    @Test
    fun `onBackdropResurfaced skips setTaskBounds and preserves Active when post-raise state is on foreign display`() = runTest {
        val dump = parseFixture()
        val (wideBounds, narrowBounds) = boundsFor(SplitSide.RIGHT)
        val wideMainTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, dump.wideMode, 0, wideBounds.toRect(),
        )
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 5, 0, narrowBounds.toRect(),
        )
        val wideAuxTask = task(
            ComponentName(dump.widePkg, dump.auxActivity),
            dump.auxTaskId, dump.auxMode, dump.auxDisplayId, dump.auxRect,
        )

        var atmTasks: List<Any> = listOf(narrowMainTask, wideMainTask)
        val helper = helperBackedBy { atmTasks }
        val mgr = SplitSessionManager(
            helper, RecordingPrefs(), StubBackdrop(), backgroundScope,
            tickDelayMs = 60_000,
        )
        val pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.RIGHT)
        assertEquals(SplitStartResult.OK, mgr.start(pair))

        // During raise, main task t5 disappears and only auxiliary task t7 on display 2 remains.
        coEvery { helper.raiseFreeformTaskDetailed(dump.widePkg, 0, any(), dump.wideTaskId) } answers {
            atmTasks = listOf(wideAuxTask, narrowMainTask)
            RaiseOutcome.RAISED
        }

        mgr.onBackdropResurfaced()

        coVerify(exactly = 0) { helper.setTaskBounds(dump.auxTaskId, any(), any(), any(), any()) }
        assertEquals(SplitSessionState.Active(pair, dump.narrowTaskId, dump.wideTaskId), mgr.state.value)
    }

    @Test
    fun `watchdog updates tracked taskId and snaps live task when pane task recreates on display 0`() = runTest {
        val dump = parseFixture()
        val (wideBounds, narrowBounds) = boundsFor(SplitSide.RIGHT)
        val wideMainTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, dump.wideMode, 0, wideBounds.toRect(),
        )
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 5, 0, narrowBounds.toRect(),
        )
        val wideAuxTask = task(
            ComponentName(dump.widePkg, dump.auxActivity),
            dump.auxTaskId, dump.auxMode, dump.auxDisplayId, dump.auxRect,
        )
        val wideRecreatedDrifted = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            37, dump.wideMode, 0, Rect(10, 84, 1270, 990),
        )

        var atmTasks: List<Any> = listOf(narrowMainTask, wideMainTask)
        val helper = helperBackedBy { atmTasks }
        val mgr = SplitSessionManager(
            helper, RecordingPrefs(), StubBackdrop(), backgroundScope,
            tickDelayMs = 1_000,
        )
        val pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.RIGHT)
        assertEquals(SplitStartResult.OK, mgr.start(pair))

        // App recreated its main task (5 -> 37) with drifted bounds on display 0 WHILE auxiliary
        // task t7 on display 2 is ALREADY ahead in MRU order. Watchdog must still stay on display 0,
        // update Active to 37, snap bounds on 37, and not fire a false departure.
        val events = mutableListOf<SplitEvent>()
        val collectJob = backgroundScope.launch { mgr.events.collect { events += it } }
        runCurrent()

        atmTasks = listOf(wideAuxTask, wideRecreatedDrifted, narrowMainTask)
        advanceTimeBy(1_100)
        runCurrent()

        assertTrue("expected no false departure when t5 recreates as t37 behind MRU t7; events=$events", events.isEmpty())
        assertEquals(SplitSessionState.Active(pair, dump.narrowTaskId, 37), mgr.state.value)
        coVerify(atLeast = 1) { helper.setTaskBounds(37, wideBounds.left, wideBounds.top, wideBounds.right, wideBounds.bottom) }

        // Next tick stays pinned to 37 with t7 still ahead in MRU.
        val wideRecreatedAligned = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            37, dump.wideMode, 0, wideBounds.toRect(),
        )
        atmTasks = listOf(wideAuxTask, narrowMainTask, wideRecreatedAligned)
        advanceTimeBy(1_100)
        runCurrent()

        assertTrue("expected no false departure after watchdog tracked new taskId 37; events=$events", events.isEmpty())
        collectJob.cancel()
    }

    @Test
    fun `start raises existing display 0 task without force-stop when auxiliary display 2 task is ahead in MRU`() = runTest {
        val dump = parseFixture()
        val (wideBounds, narrowBounds) = boundsFor(SplitSide.RIGHT)
        val wideMainTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, dump.wideMode, 0, wideBounds.toRect(),
        )
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 5, 0, narrowBounds.toRect(),
        )
        val wideAuxTask = task(
            ComponentName(dump.widePkg, dump.auxActivity),
            dump.auxTaskId, dump.auxMode, dump.auxDisplayId, dump.auxRect,
        )

        // Both tasks already exist before start(), with auxiliary t7 ahead of main t5 in MRU order.
        val atmTasks: List<Any> = listOf(wideAuxTask, narrowMainTask, wideMainTask)
        val helper = helperBackedBy { atmTasks }
        val mgr = SplitSessionManager(
            helper, RecordingPrefs(), StubBackdrop(), backgroundScope,
            tickDelayMs = 60_000,
        )
        val pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.RIGHT)

        assertEquals(SplitStartResult.OK, mgr.start(pair))
        coVerify(exactly = 0) { helper.forceStop(dump.widePkg) }
        coVerify(atLeast = 1) { helper.raiseFreeformTaskDetailed(dump.widePkg, 0, any(), dump.wideTaskId) }
        assertEquals(SplitSessionState.Active(pair, dump.narrowTaskId, dump.wideTaskId), mgr.state.value)
    }

    @Test
    fun `start ignores pre-existing auxiliary task on display 2 and latches main display freeform task`() = runTest {
        val dump = parseFixture()
        val (wideBounds, narrowBounds) = boundsFor(SplitSide.RIGHT)
        val wideMainTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, dump.wideMode, 0, wideBounds.toRect(),
        )
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 5, 0, narrowBounds.toRect(),
        )
        val wideAuxTask = task(
            ComponentName(dump.widePkg, dump.auxActivity),
            dump.auxTaskId, dump.auxMode, dump.auxDisplayId, dump.auxRect,
        )

        // Auxiliary task t7 on display 2 appears before t5 settles on display 0 during confirm.
        var confirmCalls = 0
        var atmTasks: List<Any> = listOf(wideAuxTask)
        val helper = mockk<HelperClient>(relaxed = true)
        coEvery { helper.forceStop(any()) } returns true
        coEvery { helper.launchFreeform(any(), any(), any(), any(), any(), any(), any()) } answers {
            val pkg = firstArg<String>()
            if (pkg == dump.narrowPkg) atmTasks = listOf(wideAuxTask, narrowMainTask)
            FreeformLaunchResult.OK
        }
        coEvery { helper.getTaskState(any(), any(), any()) } answers {
            val pkg = firstArg<String>()
            val preferredTaskId = secondArg<Int>()
            val preferredDisplayId = thirdArg<Int>()
            if (pkg == dump.widePkg && preferredDisplayId == 0) {
                confirmCalls++
                if (confirmCalls >= 4) {
                    // t5 appears behind t7 in MRU order on display 0.
                    atmTasks = listOf(wideAuxTask, narrowMainTask, wideMainTask)
                }
            }
            findTaskState(pkg, preferredTaskId, preferredDisplayId) { atmTasks }?.let {
                SplitTaskState(it.taskId, it.windowingMode, it.left, it.top, it.right, it.bottom, it.displayId)
            } ?: SplitTaskState(-1, 0, 0, 0, 0, 0, 0)
        }

        val mgr = SplitSessionManager(
            helper, RecordingPrefs(), StubBackdrop(), backgroundScope,
            tickDelayMs = 60_000,
        )
        val pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.RIGHT)

        assertEquals(SplitStartResult.OK, mgr.start(pair))
        // Latched wideTaskId must be 5 (display 0), never 7 (display 2).
        assertEquals(SplitSessionState.Active(pair, dump.narrowTaskId, dump.wideTaskId), mgr.state.value)
    }

    @Test
    fun `changeApp re-selecting same app does not force-stop or latch auxiliary task on display 2`() = runTest {
        val dump = parseFixture()
        val (wideBounds, narrowBounds) = boundsFor(SplitSide.RIGHT)
        val wideMainTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, dump.wideMode, 0, wideBounds.toRect(),
        )
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 5, 0, narrowBounds.toRect(),
        )
        val wideAuxTask = task(
            ComponentName(dump.widePkg, dump.auxActivity),
            dump.auxTaskId, dump.auxMode, dump.auxDisplayId, dump.auxRect,
        )

        var atmTasks: List<Any> = listOf(narrowMainTask, wideMainTask)
        val helper = helperBackedBy { atmTasks }
        val mgr = SplitSessionManager(
            helper, RecordingPrefs(), StubBackdrop(), backgroundScope,
            tickDelayMs = 60_000,
        )
        val pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.RIGHT)
        assertEquals(SplitStartResult.OK, mgr.start(pair))

        // t7 on display 2 jumps ahead of t5 on display 0; user re-picks widePkg in picker.
        atmTasks = listOf(wideAuxTask, narrowMainTask, wideMainTask)

        assertEquals(SplitStartResult.OK, mgr.changeApp(Pane.WIDE, dump.widePkg))
        coVerify(exactly = 0) { helper.forceStop(dump.widePkg) }
        assertEquals(SplitSessionState.Active(pair, dump.narrowTaskId, dump.wideTaskId), mgr.state.value)
    }

    @Test
    fun `changeApp re-selecting same app after cluster departure picks new display 0 task without dismissing cluster task`() = runTest {
        val dump = parseFixture()
        val (wideBounds, narrowBounds) = boundsFor(SplitSide.RIGHT)
        val wideMainTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, dump.wideMode, 0, wideBounds.toRect(),
        )
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 5, 0, narrowBounds.toRect(),
        )
        val wideOnCluster = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, 1, 2, Rect(0, 0, 1280, 480),
        )
        val wideNewOnMain = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            37, dump.wideMode, 0, wideBounds.toRect(),
        )

        var atmTasks: List<Any> = listOf(narrowMainTask, wideMainTask)
        val helper = helperBackedBy { atmTasks }
        val mgr = SplitSessionManager(
            helper, RecordingPrefs(), StubBackdrop(), backgroundScope,
            tickDelayMs = 60_000,
        )
        val pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.RIGHT)
        assertEquals(SplitStartResult.OK, mgr.start(pair))

        // Task 5 moved to cluster display 2; user re-picks the same package and launchFreeform
        // starts a fresh task 37 on display 0 while task 5 remains on display 2.
        atmTasks = listOf(wideOnCluster, narrowMainTask)
        coEvery { helper.launchFreeform(dump.widePkg, 0, any(), any(), any(), any(), any()) } answers {
            atmTasks = listOf(wideOnCluster, wideNewOnMain, narrowMainTask)
            FreeformLaunchResult.OK
        }

        assertEquals(SplitStartResult.OK, mgr.changeApp(Pane.WIDE, dump.widePkg))
        assertEquals(SplitSessionState.Active(pair, dump.narrowTaskId, 37), mgr.state.value)
        // Old task 5 lives on cluster display 2, so dismissReplacedTask must not flip it to fullscreen.
        coVerify(exactly = 0) { helper.setTaskWindowingMode(dump.wideTaskId, 1, any()) }
    }

    @Test
    fun `split37 tick stays pinned to pane task when auxiliary display task is ahead in MRU`() = runTest {
        val dump = parseFixture()
        val narrowRoot = Split37Root(101, 18, 84, 642, 984)
        val wideRoot = Split37Root(102, 660, 84, 1902, 984)
        val fullRoot = Split37Root(100, 0, 0, 1920, 1080)

        val wideMainTask = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            dump.wideTaskId, 1, 0, Rect(660, 84, 1902, 984),
        )
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 1, 0, Rect(18, 84, 642, 984),
        )
        val wideAuxTask = task(
            ComponentName(dump.widePkg, dump.auxActivity),
            dump.auxTaskId, dump.auxMode, dump.auxDisplayId, dump.auxRect,
        )

        val atmTasks: List<Any> = listOf(wideAuxTask, narrowMainTask, wideMainTask)
        val helper = helperBackedBy { atmTasks }
        coEvery { helper.split37AreaInfo() } returns Split37AreaInfo(3, narrowRoot, wideRoot, fullRoot)
        coEvery { helper.split37TaskArea(dump.narrowTaskId) } returns 1
        coEvery { helper.split37TaskArea(dump.wideTaskId) } returns 2

        val journal = RecordingJournal()
        val engine = Split37Engine(
            helper = helper,
            journal = journal,
            systemProperty = { "1" },
        )
        val session = Split37Engine.Session(
            pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.LEFT),
            narrowTaskId = dump.narrowTaskId,
            wideTaskId = dump.wideTaskId,
            narrowRoot = narrowRoot,
            wideRoot = wideRoot,
            fullRootId = fullRoot.rootTaskId,
        )

        val outcome = engine.tick(session)

        assertEquals(false, outcome.sessionEnded)
        assertEquals(Split37Engine.PaneState.IN_PANE, outcome.narrow)
        assertEquals(Split37Engine.PaneState.IN_PANE, outcome.wide)
        assertTrue(
            "expected no foreign-display note while pane task ${dump.wideTaskId} is alive on display 0: ${journal.lines}",
            journal.lines.none { "display=" in it },
        )
    }

    @Test
    fun `split37 tick tracks recreated pane task when auxiliary display task is ahead in MRU`() = runTest {
        val dump = parseFixture()
        val narrowRoot = Split37Root(101, 18, 84, 642, 984)
        val wideRoot = Split37Root(102, 660, 84, 1902, 984)
        val fullRoot = Split37Root(100, 0, 0, 1920, 1080)
        val narrowMainTask = task(
            ComponentName(dump.narrowPkg, "dev.brahmkshatriya.echo.MainActivity"),
            dump.narrowTaskId, 1, 0, Rect(18, 84, 642, 984),
        )
        val wideAuxTask = task(
            ComponentName(dump.widePkg, dump.auxActivity),
            dump.auxTaskId, dump.auxMode, dump.auxDisplayId, dump.auxRect,
        )
        val wideRecreated = task(
            ComponentName(dump.widePkg, "com.google.android.maps.MapsActivity"),
            37, 1, 0, Rect(660, 84, 1902, 984),
        )
        val helper = helperBackedBy { listOf(wideAuxTask, narrowMainTask, wideRecreated) }
        coEvery { helper.split37AreaInfo() } returns Split37AreaInfo(3, narrowRoot, wideRoot, fullRoot)
        coEvery { helper.split37TaskArea(dump.narrowTaskId) } returns 1
        coEvery { helper.split37TaskArea(37) } returns 2

        val journal = RecordingJournal()
        val engine = Split37Engine(helper, journal, systemProperty = { "1" })
        val session = Split37Engine.Session(
            pair = SplitPair(dump.narrowPkg, dump.widePkg, SplitSide.LEFT),
            narrowTaskId = dump.narrowTaskId,
            wideTaskId = dump.wideTaskId,
            narrowRoot = narrowRoot,
            wideRoot = wideRoot,
            fullRootId = fullRoot.rootTaskId,
        )

        val outcome = engine.tick(session)

        assertEquals(false, outcome.sessionEnded)
        assertEquals(Split37Engine.PaneState.IN_PANE, outcome.wide)
        assertEquals(37, outcome.session.wideTaskId)
        assertTrue(
            "expected no foreign-display note on task recreation behind MRU aux task: ${journal.lines}",
            journal.lines.none { "display=" in it },
        )
    }

    private companion object {
        const val FIXTURE = "native-stack-fixtures/split-auxiliary-display-han-20261209.txt"
    }
}
