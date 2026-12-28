package com.bydmate.app.data.telegram

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.backup.TelegramError
import com.bydmate.app.data.backup.TelegramSinkException
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.TripCounterStats
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.trips.TripCounterMath
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.helper.offreport.OffReportFid
import com.bydmate.app.helper.offreport.OffReportOutcome
import com.bydmate.app.helper.offreport.OffReportState
import com.bydmate.app.helper.offreport.OffReportStatus
import com.bydmate.app.util.AppStrings
import com.bydmate.app.domain.cost.CostCalculator
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Sending a report, the outbox on disk and the power-off seam, against a fake bot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TelegramReporterTest {

    private class FakeSettingsDao : SettingsDao {
        val map = mutableMapOf<String, String>()
        override suspend fun get(key: String): String? = map[key]
        override fun observe(key: String): Flow<String?> = flowOf(map[key])
        override suspend fun getMany(keys: List<String>): List<SettingEntity> =
            keys.mapNotNull { k -> map[k]?.let { SettingEntity(k, it) } }
        override suspend fun set(setting: SettingEntity) { map[setting.key] = setting.value ?: "" }
        override suspend fun setAll(settings: List<SettingEntity>) { settings.forEach { set(it) } }
    }

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val dao = FakeSettingsDao()
    private lateinit var settings: SettingsRepository
    private val sink = mockk<TelegramBackupSink>()
    private lateinit var reporter: TelegramReporter
    private val helper = mockk<HelperClient>()
    private val offState = PowerOffArmState(helper)
    private val tripRate = 0.27
    private val costCalculator = mockk<CostCalculator> { coEvery { tripRateAt(any()) } returns tripRate }
    private var now = 1_759_000_000_000L
    private val sent = mutableListOf<String>()

    private val chat = 555L

    @Before fun setUp() {
        LocalePreferences(ctx).setLanguage("ru")
        settings = SettingsRepository(dao, LocalePreferences(ctx))
        coEvery { helper.offReportStatus(any()) } returns null
        reporter = TelegramReporter(ctx, sink, settings, mockk(relaxed = true), TripCounterResets(settings), AppStrings(ctx), offState, costCalculator)
        reporter.inputs = { ReportInputs(diParsData(soc = 64), 312.0, null, null, null, null) }
        reporter.clock = { now }
        reporter.language = { "ru" }
    }

    private fun dayOf(timeMs: Long): String = TelegramReportBuilder.formatDateTime(timeMs).split(' ')[0]

    private fun connect() = runBlocking { settings.saveTgBackup("tok", "bot", chat, "Андрей") }

    private fun answer(results: List<Result<Unit>> = emptyList()) {
        val queue = ArrayDeque(results)
        coEvery { sink.sendMessage("tok", any(), any(), "HTML", false) } answers {
            sent += thirdArg<String>()
            queue.removeFirstOrNull() ?: Result.success(Unit)
        }
    }

    private fun failure(error: TelegramError, code: Int? = null) = Result.failure<Unit>(TelegramSinkException(error, code))

    private fun entry(id: String, created: Long, chatId: Long = chat, late: Boolean = true) =
        OutboxEntry(id, chatId, created, "text $id", late)

    @Test fun `no bot connected sends nothing`() = runBlocking {
        answer()
        assertEquals(TelegramReporter.SendResult.NotConnected, reporter.sendRuleReport("Где машина", ReportField.DEFAULT, ""))
        coVerify(exactly = 0) { sink.sendMessage(any(), any(), any(), any(), any()) }
    }

    @Test fun `a sent report goes out as Telegram HTML without a link preview, with the rule name`() = runBlocking {
        connect()
        answer(listOf(Result.success(Unit)))
        assertEquals(TelegramReporter.SendResult.Sent, reporter.sendRuleReport("Где машина", setOf(ReportField.SOC), ""))
        assertEquals(listOf("<b>BYDMate: Где машина</b>\n\n🔋 Заряд <b>64%</b>"), sent)
        coVerify(exactly = 1) { sink.sendMessage("tok", chat, any(), "HTML", false) }
        assertEquals(0, reporter.outboxSize())
    }

    @Test fun `no network puts the report in the outbox`() = runBlocking {
        connect()
        answer(listOf(failure(TelegramError.NO_NETWORK)))
        assertEquals(TelegramReporter.SendResult.Queued, reporter.sendRuleReport("R", setOf(ReportField.SOC), ""))
        assertEquals(1, reporter.outboxSize())
    }

    @Test fun `rate limit and server errors are temporary too`() = runBlocking {
        connect()
        answer(listOf(failure(TelegramError.HTTP, 429), failure(TelegramError.HTTP, 502)))
        assertEquals(TelegramReporter.SendResult.Queued, reporter.sendRuleReport("R", setOf(ReportField.SOC), ""))
        assertEquals(TelegramReporter.SendResult.Queued, reporter.sendRuleReport("R", setOf(ReportField.SOC), ""))
        assertEquals(2, reporter.outboxSize())
    }

    @Test fun `a gone bot fails the step and is not queued`() = runBlocking {
        connect()
        answer(listOf(failure(TelegramError.BAD_TOKEN, 401)))
        assertEquals(TelegramReporter.SendResult.Failed("BAD_TOKEN"), reporter.sendRuleReport("R", setOf(ReportField.SOC), ""))
        assertEquals(0, reporter.outboxSize())
    }

    @Test fun `the outbox keeps the ten newest reports`() = runBlocking {
        (1..12).forEach { reporter.enqueue(entry("r$it", now + it)) }
        assertEquals(TelegramReporter.OUTBOX_MAX, reporter.outboxSize())
        connect()
        answer()
        reporter.drainOutbox("test")
        assertEquals((3..12).map { "text r$it" }, sent)
    }

    @Test fun `a report already in the outbox is not queued a second time`() = runBlocking {
        reporter.enqueue(entry("a", now))
        reporter.enqueue(OutboxEntry("a", chat, now + 5, "other text"))
        assertEquals(1, reporter.outboxSize())
        connect()
        answer()
        reporter.drainOutbox("test")
        assertEquals(listOf("text a"), sent)
    }

    @Test fun `a report sent late gets the recorded time, a fresh one does not`() = runBlocking {
        connect()
        answer()
        reporter.enqueue(entry("old", now - 3 * 60_000L))
        reporter.enqueue(entry("fresh", now - 60_000L))
        reporter.drainOutbox("test")
        val stamp = TelegramReportBuilder.formatTime(now - 3 * 60_000L)
        assertEquals("text old\n\n<i>(записано в $stamp)</i>", sent[0])
        assertEquals("text fresh", sent[1])
    }

    @Test fun `a late report keeps the map link last, the mark goes right above it`() = runBlocking {
        connect()
        answer()
        val map = "📍 <a href=\"https://yandex.ru/maps/?pt=1&amp;z=16\">Открыть на карте</a>"
        reporter.enqueue(OutboxEntry("m", chat, now - 3 * 60_000L, "<b>h</b>\n\n🔋 Заряд <b>64%</b>\n\n$map"))
        reporter.drainOutbox("test")
        val stamp = TelegramReportBuilder.formatTime(now - 3 * 60_000L)
        assertEquals("<b>h</b>\n\n🔋 Заряд <b>64%</b>\n\n<i>(записано в $stamp)</i>\n\n$map", sent.single())
    }

    @Test fun `an outbox entry saved by 3_19_0 still goes out as Telegram HTML`() = runBlocking {
        settings.setTgReportOutbox("""[{"id":"old1","chat":$chat,"created":$now,"text":"<b>BYDMate: A</b>\nЗаряд 64%","late":true}]""")
        connect()
        answer()
        reporter.drainOutbox("test")
        assertEquals(listOf("<b>BYDMate: A</b>\nЗаряд 64%"), sent)
        coVerify(exactly = 1) { sink.sendMessage("tok", chat, any(), "HTML", false) }
    }

    @Test fun `a power-off report is never marked late, its header has the time`() = runBlocking {
        connect()
        answer()
        reporter.enqueue(entry("off", now - 60 * 60_000L, late = false))
        reporter.drainOutbox("test")
        assertEquals(listOf("text off"), sent)
    }

    @Test fun `a temporary failure stops the drain and keeps the rest`() = runBlocking {
        connect()
        answer(listOf(Result.success(Unit), failure(TelegramError.NO_NETWORK)))
        (1..3).forEach { reporter.enqueue(entry("r$it", now + it)) }
        reporter.drainOutbox("test")
        assertEquals(2, sent.size)
        assertEquals(2, reporter.outboxSize())
    }

    @Test fun `a permanent failure drops that report and goes on`() = runBlocking {
        connect()
        answer(listOf(failure(TelegramError.NO_CHAT, 400), Result.success(Unit)))
        (1..2).forEach { reporter.enqueue(entry("r$it", now + it)) }
        reporter.drainOutbox("test")
        assertEquals(0, reporter.outboxSize())
        assertEquals(2, sent.size)
    }

    @Test fun `reports built for another chat or with the bot gone are dropped unsent`() = runBlocking {
        answer()
        reporter.enqueue(entry("a", now))
        reporter.drainOutbox("test")
        assertEquals(0, reporter.outboxSize())
        connect()
        reporter.enqueue(entry("b", now, chatId = 777L))
        reporter.drainOutbox("test")
        assertEquals(0, reporter.outboxSize())
        assertTrue(sent.isEmpty())
    }

    @Test fun `a successful send also drains what waited`() = runBlocking {
        connect()
        answer()
        reporter.enqueue(entry("waiting", now))
        reporter.sendRuleReport("R", setOf(ReportField.SOC), "")
        assertEquals(2, sent.size)
        assertEquals(0, reporter.outboxSize())
    }

    @Test fun `the power-off report is armed only when switched on with a bot`() = runBlocking {
        assertNull(reporter.powerOffReport())
        settings.setTgReportOffEnabled(true)
        assertNull(reporter.powerOffReport())
        connect()
        settings.setTgReportOffFields(setOf(ReportField.SOC))
        val report = reporter.powerOffReport()!!
        assertEquals("tok", report.token)
        assertEquals(chat, report.chatId)
        assertEquals("<b>BYDMate: машина выключена ${dayOf(now)} в ${TelegramReportBuilder.TIME_PLACEHOLDER}</b>\n\n🔋 Заряд <b>64%</b>", report.text)
        assertEquals("<i>(записано в ${TelegramReportBuilder.TIME_PLACEHOLDER})</i>", report.lateMark)
        assertFalse(report.toString().contains("tok"))
    }

    @Test fun `an unchanged power-off report comes back as the same one, a change makes a new id`() = runBlocking {
        settings.setTgReportOffEnabled(true)
        connect()
        settings.setTgReportOffFields(setOf(ReportField.SOC))
        val first = reporter.powerOffReport()!!
        assertTrue(first === reporter.powerOffReport(first))
        reporter.inputs = { ReportInputs(diParsData(soc = 63), 312.0, null, null, null, null) }
        val second = reporter.powerOffReport(first)!!
        assertFalse(second.id == first.id)
        assertTrue(second.text.endsWith("<b>63%</b>"))
    }

    @Test fun `the power-off report is re-armed when the day changes`() = runBlocking {
        settings.setTgReportOffEnabled(true)
        connect()
        settings.setTgReportOffFields(setOf(ReportField.SOC))
        val first = reporter.powerOffReport()!!
        assertTrue(first === reporter.powerOffReport(first))
        now += 24 * 3600_000L
        val second = reporter.powerOffReport(first)!!
        assertFalse(second.id == first.id)
        assertTrue(second.text, second.text.contains(dayOf(now)))
    }

    @Test fun `the power-off report carries the odometer by the same rules`() = runBlocking {
        settings.setTgReportOffEnabled(true)
        connect()
        assertTrue("a fresh install has it on", "odometer" in settings.getTgReportOffFields().map { it.id })
        val header = "<b>BYDMate: машина выключена ${dayOf(now)} в ${TelegramReportBuilder.TIME_PLACEHOLDER}</b>"
        reporter.inputs = { ReportInputs(diParsData(soc = 64, mileage = 23_456.7), 312.0, null, null, null, null) }
        settings.setTgReportOffFields(setOf(ReportField.SOC, ReportField.fromId("odometer")!!))
        assertEquals("$header\n\n🔋 Заряд <b>64%</b>\n🧭 Пробег 23\u00A0456 км", reporter.powerOffReport()!!.text)
        reporter.inputs = { ReportInputs(diParsData(soc = 64, mileage = null), 312.0, null, null, null, null) }
        assertEquals("$header\n\n🔋 Заряд <b>64%</b>", reporter.powerOffReport()!!.text)
    }

    @Test fun `a drain that runs while a send is in flight still catches the report once it fails`() = runBlocking {
        connect()
        val proceed = CompletableDeferred<Unit>()
        var callCount = 0
        coEvery { sink.sendMessage("tok", any(), any(), "HTML", false) } coAnswers {
            callCount++
            sent += thirdArg<String>()
            if (callCount == 1) {
                proceed.await()
                failure(TelegramError.NO_NETWORK)
            } else {
                Result.success(Unit)
            }
        }
        var result: TelegramReporter.SendResult? = null
        val job = launch(Dispatchers.Unconfined) {
            result = reporter.sendRuleReport("R", setOf(ReportField.SOC), "")
        }
        // The send is parked on `proceed`; a network-regain drain runs concurrently and finds
        // nothing queued yet, since the failing report is only enqueued once the send returns.
        reporter.drainOutbox("network")
        assertEquals(0, reporter.outboxSize())
        proceed.complete(Unit)
        job.join()
        assertEquals(TelegramReporter.SendResult.Queued, result)
        assertEquals(0, reporter.outboxSize())
        assertEquals(2, sent.size)
    }

    @Test fun `a slow failing send is marked late from when it was built, not when it failed`() = runBlocking {
        connect()
        val buildMs = now
        coEvery { sink.sendMessage("tok", any(), any(), "HTML", false) } coAnswers {
            sent += thirdArg<String>()
            now += 3 * 60_000L // the network attempt takes its time before failing
            failure(TelegramError.NO_NETWORK)
        }
        assertEquals(TelegramReporter.SendResult.Queued, reporter.sendRuleReport("R", setOf(ReportField.SOC), ""))
        answer(listOf(Result.success(Unit)))
        reporter.drainOutbox("test")
        val stamp = TelegramReportBuilder.formatTime(buildMs)
        assertEquals(2, sent.size)
        assertTrue(sent[1], sent[1].endsWith("<i>(записано в $stamp)</i>"))
    }

    @Test fun `a cancelled send propagates and leaves the outbox untouched`() = runBlocking {
        connect()
        reporter.enqueue(entry("existing", now))
        coEvery { sink.sendMessage("tok", any(), any(), "HTML", false) } throws CancellationException("job cancelled")
        var caught = false
        try {
            reporter.sendRuleReport("R", setOf(ReportField.SOC), "")
        } catch (expected: CancellationException) {
            caught = true
        }
        assertTrue(caught)
        assertEquals(1, reporter.outboxSize())
    }

    @Test fun `the dump line shows the switch, the items and the outbox`() = runBlocking {
        settings.setTgReportOffEnabled(true)
        reporter.enqueue(entry("a", now))
        assertEquals(
            "telegram report: off=on fields=[location,soc,range,odometer,trip] armed=- daemon=- pending=- outbox=1",
            reporter.diagnosticsLines().first(),
        )
    }

    @Test fun `the dump shows the armed age, the daemon and what the daemon says`() = runBlocking {
        offState.armedAtMs = now - 12_000L
        offState.daemon = PowerOffArmState.DAEMON_OK
        val last = OffReportOutcome("a1", OffReportState.SENT, now, now + 1_400L, 2, "200")
        val fids = listOf(OffReportFid(1001, 315621418, "OK"), OffReportFid(1023, 315621408, "pending"))
        coEvery { helper.offReportStatus("") } returns
            OffReportStatus(OffReportOutcome("", OffReportState.UNKNOWN), "a2", now, 1, last, fids, pending = 3)
        val lines = reporter.diagnosticsLines()
        assertEquals(
            "telegram report: off=off fields=[location,soc,range,odometer,trip] armed=12s daemon=ok pending=3 outbox=0",
            lines[0],
        )
        assertEquals(
            "telegram report last_off: sent id=a1 off=${TelegramReportBuilder.formatDateTime(now)} " +
                "attempts=2 rc=200 sent_after=1400ms",
            lines[1],
        )
        assertEquals("telegram report listener: 315621418=OK 315621408=pending", lines[2])
    }

    @Test fun `the dump says so when the daemon does not answer`() = runBlocking {
        val lines = reporter.diagnosticsLines()
        assertTrue(lines[0].endsWith("daemon=- pending=- outbox=0"))
        assertEquals("telegram report last_off: -", lines[1])
        assertEquals("telegram report listener: -", lines[2])
    }

    @Test fun `the live state carries both dashboard counters, computed from their reset anchors as on the dashboard`() = runBlocking {
        val anchor1 = TripResetState(resetTs = now - 6 * 86_400_000L, corrKm = 0.0, corrKwh = 0.0, corrMs = 0L)
        settings.setTripResetState(1, anchor1)
        val stats1 = TripCounterStats(
            totalKm = 412.3, totalKwh = 90.0, totalCost = 0.0, drivingKwh = 88.2, idleKwh = 1.8, tripCount = 3,
            drivingMs = 33_600_000L, straddlingKm = 0.0, straddlingKwh = 0.0, straddlingMs = 0L, straddlingTripCount = 0,
            landedSessionKm = 0.0, landedSessionKwh = 0.0, landedSessionMs = 0L,
        )
        val stats2 = stats1.copy(totalKm = 0.0, totalKwh = 0.0, drivingKwh = 0.0, idleKwh = 0.0, tripCount = 0, drivingMs = 0L)
        val tripDao = mockk<TripDao>()
        every { tripDao.getRecent(any()) } returns flowOf(emptyList())
        every { tripDao.observeCounterStats(anchor1.resetTs, Long.MAX_VALUE) } returns flowOf(stats1)
        every { tripDao.observeCounterStats(0L, Long.MAX_VALUE) } returns flowOf(stats2)
        // A fresh holder, as in a process the dashboard never opened: the anchors come from the settings.
        val live = TelegramReporter(ctx, sink, settings, tripDao, TripCounterResets(settings), AppStrings(ctx), offState, costCalculator)
        live.clock = { now }

        val inputs = live.inputs()

        val tariff = tripRate
        assertEquals(TripCounterMath.compute(stats1, anchor1, null, null, null, false, now, tariff), inputs.trip1)
        assertEquals(anchor1.resetTs, inputs.trip1?.resetTs)
        assertEquals(0L, inputs.trip2?.resetTs)
        verify { tripDao.observeCounterStats(anchor1.resetTs, Long.MAX_VALUE) }
    }

    private val emptyStats = TripCounterStats(
        totalKm = 0.0, totalKwh = 0.0, totalCost = 0.0, drivingKwh = 0.0, idleKwh = 0.0, tripCount = 0,
        drivingMs = 0L, straddlingKm = 0.0, straddlingKwh = 0.0, straddlingMs = 0L, straddlingTripCount = 0,
        landedSessionKm = 0.0, landedSessionKwh = 0.0, landedSessionMs = 0L,
    )

    private fun monitor(kind: VehicleKind) =
        mockk<VehicleKindMonitor> { every { this@mockk.kind } returns MutableStateFlow(kind) }

    @Test fun `on a hybrid the live state carries the fuel of each counter's trips`() = runBlocking {
        val anchor1 = TripResetState(resetTs = now - 6 * 86_400_000L, corrKm = 0.0, corrKwh = 0.0, corrMs = 0L)
        settings.setTripResetState(1, anchor1)
        val tripDao = mockk<TripDao>()
        every { tripDao.getRecent(any()) } returns flowOf(emptyList())
        every { tripDao.observeCounterStats(any(), any()) } returns flowOf(emptyStats)
        every { tripDao.getByDateRange(anchor1.resetTs, now) } returns flowOf(listOf(
            TripEntity(startTs = now - 3_600_000L, distanceKm = 300.0, fuelLiters = 6.0),
            TripEntity(startTs = now - 7_200_000L, distanceKm = 120.0, fuelLiters = 1.6),
            TripEntity(startTs = now - 9_000_000L, distanceKm = 40.0),
        ))
        every { tripDao.getByDateRange(0L, now) } returns flowOf(listOf(TripEntity(startTs = 1L, distanceKm = 12.0)))
        val live = TelegramReporter(
            ctx, sink, settings, tripDao, TripCounterResets(settings), AppStrings(ctx), offState, costCalculator, monitor(VehicleKind.HYBRID),
        )
        live.clock = { now }

        val inputs = live.inputs()

        assertTrue(inputs.hybrid)
        assertEquals(7.6, inputs.trip1Fuel!!.liters, 1e-9)
        assertEquals("only the km of trips that know their litres", 420.0, inputs.trip1Fuel!!.km, 1e-9)
        assertNull("no trip of TRIP 2 has litres", inputs.trip2Fuel)

        // Same reset and trip count: the next build reuses the totals instead of reading the trips again.
        assertEquals(inputs.trip1Fuel, live.inputs().trip1Fuel)
        verify(exactly = 1) { tripDao.getByDateRange(anchor1.resetTs, now) }
    }

    @Test fun `litres attached to a counted trip show up once the fuel cache is a minute old`() = runBlocking {
        val anchor1 = TripResetState(resetTs = now - 6 * 86_400_000L, corrKm = 0.0, corrKwh = 0.0, corrMs = 0L)
        settings.setTripResetState(1, anchor1)
        val tripDao = mockk<TripDao>()
        every { tripDao.getRecent(any()) } returns flowOf(emptyList())
        every { tripDao.observeCounterStats(any(), any()) } returns flowOf(emptyStats)
        var trips = listOf(TripEntity(startTs = now - 3_600_000L, distanceKm = 300.0))
        every { tripDao.getByDateRange(any(), any()) } answers { flowOf(trips) }
        var clock = now
        val live = TelegramReporter(
            ctx, sink, settings, tripDao, TripCounterResets(settings), AppStrings(ctx), offState, costCalculator, monitor(VehicleKind.HYBRID),
        )
        live.clock = { clock }

        assertNull(live.inputs().trip1Fuel)
        // attachCounters gives the same trip its litres: the trip count does not move.
        trips = listOf(TripEntity(startTs = now - 3_600_000L, distanceKm = 300.0, fuelLiters = 6.0))
        clock = now + 59_000L
        assertNull("still the cached totals", live.inputs().trip1Fuel)
        clock = now + 60_000L
        assertEquals(6.0, live.inputs().trip1Fuel!!.liters, 1e-9)
    }

    @Test fun `on an EV the live state asks for no fuel at all`() = runBlocking {
        val tripDao = mockk<TripDao>()
        every { tripDao.getRecent(any()) } returns flowOf(emptyList())
        every { tripDao.observeCounterStats(any(), any()) } returns flowOf(emptyStats)
        val live = TelegramReporter(
            ctx, sink, settings, tripDao, TripCounterResets(settings), AppStrings(ctx), offState, costCalculator, monitor(VehicleKind.EV),
        )
        live.clock = { now }

        val inputs = live.inputs()

        assertFalse(inputs.hybrid)
        assertNull(inputs.trip1Fuel)
        verify(exactly = 0) { tripDao.getByDateRange(any(), any()) }
    }

    @Test fun `the live state carries the tariff and the currency symbol`() = runBlocking {
        val tripDao = mockk<TripDao>()
        every { tripDao.getRecent(any()) } returns flowOf(emptyList())
        every { tripDao.observeCounterStats(any(), any()) } returns flowOf(emptyStats)
        val live = TelegramReporter(ctx, sink, settings, tripDao, TripCounterResets(settings), AppStrings(ctx), offState, costCalculator)
        live.clock = { now }

        val inputs = live.inputs()

        assertEquals(tripRate, inputs.tripTariff!!, 1e-9)
        assertEquals(settings.getCurrencySymbol(), inputs.currencySymbol)
    }

    private fun sessionFlow(name: String): MutableStateFlow<Any?> {
        @Suppress("UNCHECKED_CAST")
        return com.bydmate.app.service.TrackingService::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(null) as MutableStateFlow<Any?>
    }

    @Test fun `a trip under way is priced at its session start, with no session at the clock`() = runBlocking {
        val sessionStart = now - 3_600_000L
        val calc = mockk<CostCalculator> {
            coEvery { tripRateAt(any()) } returns 0.9
            coEvery { tripRateAt(sessionStart) } returns 0.5
            coEvery { tripRateAt(now) } returns 0.8
        }
        val tripDao = mockk<TripDao>()
        every { tripDao.getRecent(any()) } returns flowOf(emptyList())
        every { tripDao.observeCounterStats(any(), any()) } returns flowOf(emptyStats)
        val live = TelegramReporter(ctx, sink, settings, tripDao, TripCounterResets(settings), AppStrings(ctx), offState, calc)
        live.clock = { now }
        val session = sessionFlow("_sessionStartedAt")
        val km = sessionFlow("_tripDistanceKm")
        val kwh = sessionFlow("_tripKwhConsumed")
        try {
            session.value = sessionStart
            km.value = 12.0
            kwh.value = 2.0

            assertEquals(0.5, live.inputs().tripTariff!!, 1e-9)

            session.value = null
            km.value = null
            kwh.value = null

            assertEquals(0.8, live.inputs().tripTariff!!, 1e-9)
        } finally {
            session.value = null
            km.value = null
            kwh.value = null
        }
    }

    @Test fun `the power-off report with a time field carries the placeholder`() = runBlocking {
        settings.setTgReportOffEnabled(true)
        connect()
        settings.setTgReportOffFields(setOf(ReportField.TRIP_TIME))
        reporter.inputs = {
            ReportInputs(diParsData(soc = 64), 312.0, null, null, LiveTrip(5.0, 1.0, now - 600_000L), null)
        }
        val text = reporter.powerOffReport()!!.text
        assertEquals(text, 2, text.split(TelegramReportBuilder.TIME_PLACEHOLDER).size - 1)
    }

    @Test fun `field gating skips DB queries and sentry read for disabled report fields`() = runBlocking {
        val tripDao = mockk<TripDao>()
        val calc = mockk<CostCalculator>()
        every { calc.pricingVersion } returns MutableStateFlow(0L)
        val live = TelegramReporter(ctx, sink, settings, tripDao, TripCounterResets(settings), AppStrings(ctx), offState, calc)
        live.clock = { now }

        // SOC-only report: zero TripDao queries, zero CostCalculator calls, sentry skipped
        val socOnly = live.liveInputs(setOf(ReportField.SOC))
        assertNull(socOnly.lastTrip)
        assertNull(socOnly.trip1)
        assertNull(socOnly.trip2)
        assertNull(socOnly.tripTariff)
        assertNull(socOnly.sentryEnabled)
        verify(exactly = 0) { tripDao.getRecent(any()) }
        verify(exactly = 0) { tripDao.observeCounterStats(any(), any()) }
        coVerify(exactly = 0) { calc.tripRateAt(any()) }

        // TRIP without TRIP_COST: queries getRecent once, skips observeCounterStats and tripRateAt
        every { tripDao.getRecent(any()) } returns flowOf(listOf(TripEntity(startTs = now - 10_000L, distanceKm = 5.0)))
        val tripOnly = live.liveInputs(setOf(ReportField.TRIP))
        assertEquals(5.0, tripOnly.lastTrip!!.distanceKm!!, 1e-9)
        assertNull(tripOnly.tripTariff)
        verify(exactly = 1) { tripDao.getRecent(any()) }
        verify(exactly = 0) { tripDao.observeCounterStats(any(), any()) }
        coVerify(exactly = 0) { calc.tripRateAt(any()) }
    }

    @Test fun `baseline cache reuses DB reads across ticks and invalidates immediately on session, reset, or pricingVersion change`() = runBlocking {
        val pricingVersion = MutableStateFlow(0L)
        var rate = 0.30
        val calc = mockk<CostCalculator> {
            every { this@mockk.pricingVersion } returns pricingVersion
            coEvery { tripRateAt(any()) } answers { rate }
        }
        val tripDao = mockk<TripDao> {
            every { getRecent(any()) } returns flowOf(listOf(TripEntity(startTs = now - 50_000L, distanceKm = 10.0)))
            every { observeCounterStats(any(), any()) } returns flowOf(emptyStats)
        }
        val resets = TripCounterResets(settings)
        resets.reset(1, now - 86_400_000L)
        resets.reset(2, now - 2 * 86_400_000L)
        var clock = now
        val live = TelegramReporter(ctx, sink, settings, tripDao, resets, AppStrings(ctx), offState, calc).apply {
            this.clock = { clock }
        }
        val fields = setOf(ReportField.TRIP, ReportField.TRIP_COST, ReportField.TRIP1, ReportField.TRIP2)
        val session = sessionFlow("_sessionStartedAt")
        try {
            session.value = now - 600_000L

            // First call populates baseline
            assertEquals(0.30, live.liveInputs(fields).tripTariff!!, 1e-9)
            coVerify(exactly = 1) { calc.tripRateAt(any()) }
            verify(exactly = 1) { tripDao.getRecent(any()) }

            // 10 s later with same key -> cached baseline reused (0 extra DB queries)
            clock += 10_000L
            assertEquals(0.30, live.liveInputs(fields).tripTariff!!, 1e-9)
            coVerify(exactly = 1) { calc.tripRateAt(any()) }
            verify(exactly = 1) { tripDao.getRecent(any()) }

            // pricingVersion bump -> immediate invalidation!
            rate = 0.45
            pricingVersion.value = 1L
            clock += 1_000L
            assertEquals(0.45, live.liveInputs(fields).tripTariff!!, 1e-9)
            coVerify(exactly = 2) { calc.tripRateAt(any()) }

            // TRIP 1 reset -> immediate invalidation!
            clock += 1_000L
            resets.reset(1, clock)
            live.liveInputs(fields)
            coVerify(exactly = 3) { calc.tripRateAt(any()) }

            // sessionStartedAt change -> immediate invalidation!
            clock += 1_000L
            session.value = clock
            live.liveInputs(fields)
            coVerify(exactly = 4) { calc.tripRateAt(any()) }
        } finally {
            session.value = null
        }
    }
}
