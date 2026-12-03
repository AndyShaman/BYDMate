package com.bydmate.app.helper.offreport

import com.bydmate.app.data.telegram.TelegramReportBuilder
import com.bydmate.app.helper.push.FID_PUSH_OK
import com.bydmate.app.helper.push.FidPushSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A fresh power-off sends any older pending reports ahead of itself, oldest first (#413). */
class OffReportOrderTest {

    @get:Rule val tmp = TemporaryFolder()

    private val level = 315621418

    private class Sent(val text: String)

    private var sink: FidPushSink? = null
    private var wall = 1_790_000_000_000L
    private var mono = 50_000L
    private val sent = mutableListOf<Sent>()
    private var answers: () -> AttemptResult = { ok }
    private val reads = mutableMapOf<Int, Int?>()
    private val queued = ArrayDeque<Runnable>()
    private lateinit var pending: PendingReports

    private val ok = AttemptResult("200", AttemptResult.Verdict.SENT)
    private val noNet = AttemptResult("io:UnknownHostException", AttemptResult.Verdict.RETRY)

    private val realRegistrar = OffReport.registrar
    private val realSender = OffReport.sender
    private val realWall = OffReport.wallClock
    private val realMono = OffReport.monoClock
    private val realSleep = OffReport.sleep
    private val realSend = OffReport.send
    private val realReader = OffReport.reader
    private val realSchedule = OffReport.schedule
    private val realPending = OffReport.pending

    @Before fun setUp() {
        OffReport.resetForTest()
        pending = PendingReports(tmp.newFolder("offreport"), syncDir = {})
        OffReport.pending = pending
        OffReport.registrar = { _, _, s -> sink = s; FID_PUSH_OK }
        OffReport.schedule = { delayMs, task -> if (delayMs == 0L) queued.addLast(task) }
        OffReport.sender = { _, _, text, _, _ ->
            sent += Sent(text)
            mono += 100
            answers()
        }
        OffReport.wallClock = { wall }
        OffReport.monoClock = { mono }
        OffReport.sleep = { mono += it }
        OffReport.send = { it.run() }
        OffReport.reader = { _, fid -> reads[fid] }
    }

    @After fun tearDown() {
        OffReport.resetForTest()
        OffReport.registrar = realRegistrar
        OffReport.sender = realSender
        OffReport.wallClock = realWall
        OffReport.monoClock = realMono
        OffReport.sleep = realSleep
        OffReport.send = realSend
        OffReport.reader = realReader
        OffReport.schedule = realSchedule
        OffReport.pending = realPending
    }

    private fun work() {
        while (queued.isNotEmpty()) queued.removeFirst().run()
    }

    private fun arm(id: String, text: String = "<b>off at ${TelegramReportBuilder.TIME_PLACEHOLDER}</b>") {
        OffReport.arm(ArmRequest(id, "tok-$id", 42L, text, "<i>(at ${TelegramReportBuilder.TIME_PLACEHOLDER})</i>"))
        work()
    }

    private fun push(fid: Int, value: Int) = sink!!.onEvent(fid, value, 0.0, mono)

    private fun cycle(id: String) {
        reads[level] = 2
        arm(id, "<b>$id off at ${TelegramReportBuilder.TIME_PLACEHOLDER}</b>")
        push(level, 2)
        push(level, 0)
    }

    @Test fun `a fresh power-off does not wait for the backoff and sends the older report first`() {
        answers = { noNet }
        cycle("a1")
        val firstOff = wall
        push(level, 2)
        wall += 60_000L
        arm("b1") // its pass meets no network: backoff
        val before = sent.size
        answers = { ok }
        push(level, 0)
        assertEquals(
            listOf(
                "<b>a1 off at ${TelegramReportBuilder.formatTime(firstOff)}</b>\n\n<i>(at ${TelegramReportBuilder.formatTime(firstOff)})</i>",
                "<b>off at ${TelegramReportBuilder.formatTime(wall)}</b>",
            ),
            sent.drop(before).map { it.text },
        )
        assertTrue(pending.list().isEmpty())
    }

    @Test fun `no network at a second power-off keeps the fresh report behind the older one`() {
        answers = { noNet }
        cycle("a1")
        wall += 60_000L
        val before = sent.size
        cycle("a2")
        assertTrue(sent.drop(before).none { it.text.startsWith("<b>a2 ") })
        assertEquals(listOf("a1", "a2"), pending.list().map { it.id })
        assertEquals(OffReportState.FAILED, OffReport.status("a2").queried.state)
    }

    @Test fun `the older report takes the window, the fresh one stays on disk for the next arm`() {
        answers = { noNet }
        cycle("a1")
        val firstOff = wall
        push(level, 2)
        wall += 60_000L
        arm("b1") // backoff
        val before = sent.size
        val secondOff = wall
        answers = { mono += OffReportRetry.DEADLINE_MS; ok }
        push(level, 0)
        assertEquals(
            listOf("<b>a1 off at ${TelegramReportBuilder.formatTime(firstOff)}</b>\n\n<i>(at ${TelegramReportBuilder.formatTime(firstOff)})</i>"),
            sent.drop(before).map { it.text },
        )
        assertEquals(listOf("b1"), pending.list().map { it.id })
        assertEquals(OffReportState.FAILED, OffReport.status("b1").queried.state)

        answers = { ok }
        push(level, 2)
        mono += OffReport.PENDING_BACKOFF_MAX_MS
        arm("c1")
        assertTrue(sent.last().text.endsWith("<i>(at ${TelegramReportBuilder.formatTime(secondOff)})</i>"))
        assertEquals(0, pending.count())
    }

    @Test fun `an older report on disk before the sender runs still goes out ahead of the fresh one`() {
        val oldOff = wall - 60_000L
        pending.save(PendingReport("old1", 42L, oldOff, "<b>old1 off</b>")) { true }
        reads[level] = 2
        var job: Runnable? = null
        OffReport.send = { job = it }
        arm("b1")
        push(level, 0)
        job!!.run()
        assertEquals(
            listOf(
                "<b>old1 off</b>\n\n<i>(at ${TelegramReportBuilder.formatTime(oldOff)})</i>",
                "<b>off at ${TelegramReportBuilder.formatTime(wall)}</b>",
            ),
            sent.map { it.text },
        )
        assertEquals(0, pending.count())
    }
}
