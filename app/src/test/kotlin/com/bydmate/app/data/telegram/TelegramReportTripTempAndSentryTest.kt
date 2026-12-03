package com.bydmate.app.data.telegram

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.TripCounterStats
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.LastSessionRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.trips.TripCounterUi
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.domain.cost.CostCalculator
import com.bydmate.app.service.TrackingService
import com.bydmate.app.util.AppStrings
import com.bydmate.app.util.appLocalizedContext
import com.bydmate.app.util.localizedContext
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Average outside temperature in Поездка / TRIP 1 / TRIP 2 (#392) and Sentry mode status
 * (ReportField.SENTRY) in Telegram reports.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TelegramReportTripTempAndSentryTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val now = 1_759_000_000_000L
    private val em = "\u2003\u2003"
    private val allLocales = listOf("ru", "be", "en", "es", "pl", "pt", "zh")

    private fun strings(lang: String): ReportStrings {
        val lc = ctx.localizedContext(lang)
        return ReportStrings { id, args -> lc.getString(id, *args) }
    }

    private fun sessionFlow(name: String): MutableStateFlow<Any?> {
        @Suppress("UNCHECKED_CAST")
        return TrackingService::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(null) as MutableStateFlow<Any?>
    }

    @After
    fun resetStaticFlows() {
        sessionFlow("_lastData").value = null
        sessionFlow("_sessionStartedAt").value = null
        sessionFlow("_tripDistanceKm").value = null
        sessionFlow("_tripKwhConsumed").value = null
        sessionFlow("_liveWholeSession").value = true
    }

    @Test
    fun `sentry is appended at the end of ReportField, stays out of DEFAULT, and round-trips`() {
        assertEquals("sentry", ReportField.SENTRY.id)
        assertEquals(ReportField.SENTRY, ReportField.fromId("sentry"))
        assertEquals(ReportField.SENTRY, ReportField.entries.last())
        assertFalse(ReportField.SENTRY in ReportField.DEFAULT)

        val fields = setOf(ReportField.SOC, ReportField.SENTRY)
        assertEquals("soc,sentry", ReportField.toCsv(fields))
        assertEquals(fields, ReportField.parseCsv("soc,sentry"))
        val json = ReportField.toJson(fields)
        assertEquals("""["soc","sentry"]""", json.toString())
        assertEquals(fields, ReportField.fromJson(JSONArray(json.toString())))
    }

    @Test
    fun `sentry renders distinct localized on and off lines in car block across all 7 locales and skips when null`() {
        val data = diParsData(soc = 64)
        val onLines = mutableMapOf<String, String>()
        val offLines = mutableMapOf<String, String>()
        for (lang in allLocales) {
            val onReport = TelegramReportBuilder.build(
                "BYDMate", "", setOf(ReportField.SOC, ReportField.SENTRY),
                ReportInputs(data, null, null, null, null, null, sentryEnabled = true),
                lang, strings(lang), now,
            )
            val offReport = TelegramReportBuilder.build(
                "BYDMate", "", setOf(ReportField.SOC, ReportField.SENTRY),
                ReportInputs(data, null, null, null, null, null, sentryEnabled = false),
                lang, strings(lang), now,
            )
            val onLine = onReport.text.lines().single { it.startsWith("🛡️ ") }
            val offLine = offReport.text.lines().single { it.startsWith("🛡️ ") }
            assertFalse("$lang on != off", onLine == offLine)
            onLines[lang] = onLine
            offLines[lang] = offLine
            assertTrue(ReportField.SENTRY in onReport.taken)
            assertTrue(ReportField.SENTRY in offReport.taken)
        }
        assertEquals("all 7 locales have distinct sentry-on translations: $onLines", allLocales.size, onLines.values.toSet().size)
        assertEquals("all 7 locales have distinct sentry-off translations: $offLines", allLocales.size, offLines.values.toSet().size)

        // Verify Spanish resolves via LocalePreferences + appLocalizedContext as in the live UI.
        LocalePreferences(ctx).setLanguage("es")
        assertEquals("Modo centinela: activado", ctx.appLocalizedContext().getString(com.bydmate.app.R.string.tg_report_sentry_on))
        assertEquals("🛡️ Режим охраны: включён", onLines["ru"])
        assertEquals("🛡️ Режим охраны: выключен", offLines["ru"])

        val absent = TelegramReportBuilder.build(
            "BYDMate", "", setOf(ReportField.SOC, ReportField.SENTRY),
            ReportInputs(data, null, null, null, null, null, sentryEnabled = null),
            "ru", strings("ru"), now,
        )
        assertFalse(absent.text, absent.text.contains("🛡️"))
        assertTrue(ReportField.SENTRY in absent.skipped)
    }

    @Test
    fun `live trip and last trip show indented average temperature when known and omit when null`() {
        val live = LiveTrip(km = 23.4, kwh = 3.79, startedAtMs = now - 34 * 60_000L, avgTempC = -4.6)
        val liveReport = TelegramReportBuilder.build(
            "BYDMate", "", setOf(ReportField.TRIP),
            ReportInputs(diParsData(), null, null, null, live, null),
            "ru", strings("ru"), now,
        )
        assertEquals(
            listOf(
                "🚗 <b>Поездка</b>",
                "${em}23 км за 34 мин",
                "${em}Расход 16,2 кВт·ч/100 км",
                "${em}Средняя температура -5°",
            ),
            liveReport.text.lines().drop(2),
        )

        val last = TripEntity(
            startTs = now - 3_600_000L, endTs = now - 1_800_000L,
            distanceKm = 18.0, kwhPer100km = 15.0, exteriorTemp = 8, exteriorTempEnd = 13,
        )
        val lastReport = TelegramReportBuilder.build(
            "BYDMate", "", setOf(ReportField.TRIP),
            ReportInputs(diParsData(), null, null, null, null, last),
            "ru", strings("ru"), now,
        )
        assertTrue(lastReport.text, lastReport.text.lines().contains("${em}Средняя температура +11°"))

        val noTempLast = last.copy(exteriorTemp = null, exteriorTempEnd = null)
        val noTempReport = TelegramReportBuilder.build(
            "BYDMate", "", setOf(ReportField.TRIP),
            ReportInputs(diParsData(), null, null, null, null, noTempLast),
            "ru", strings("ru"), now,
        )
        assertFalse(noTempReport.text, noTempReport.text.contains("Средняя температура"))
    }

    @Test
    fun `TRIP 1 and TRIP 2 show indented average temperature across all 7 locales and omit when null`() {
        val c1 = TripCounterUi(
            km = 412.3, kwh = 88.2, drivingKwh = 88.2, idleKwh = 0.0, cost = 0.0,
            tripCount = 3, drivingMs = 3_600_000L, resetTs = 0L, avgTempC = 12.4,
        )
        val c2 = c1.copy(km = 31.6, kwh = 5.1, avgTempC = null)

        val ru = TelegramReportBuilder.build(
            "BYDMate", "", setOf(ReportField.TRIP1, ReportField.TRIP2),
            ReportInputs(diParsData(), null, null, null, null, null, trip1 = c1, trip2 = c2),
            "ru", strings("ru"), now,
        )
        val blocks = ru.text.split("\n\n")
        assertTrue("TRIP 1 carries avg temp: ${blocks[1]}", blocks[1].lines().contains("${em}Средняя температура +12°"))
        assertFalse("TRIP 2 omits avg temp: ${blocks[2]}", blocks[2].contains("Средняя температура"))

        val tempLines = allLocales.associateWith { lang ->
            TelegramReportBuilder.build(
                "BYDMate", "", setOf(ReportField.TRIP1),
                ReportInputs(diParsData(), null, null, null, null, null, trip1 = c1),
                lang, strings(lang), now,
            ).text.lines().last()
        }
        assertEquals("all 7 locales have distinct avg-temp translations: $tempLines", allLocales.size, tempLines.values.toSet().size)
        tempLines.forEach { (lang, line) -> assertTrue("$lang: $line", line.contains("+12°")) }
    }

    @Test
    fun `TelegramReporter liveInputs reads sentry switch and wires live and counter avg temperatures`() = runBlocking {
        val store = mutableMapOf<String, String>()
        val settings = mockk<SettingsRepository>(relaxed = true) {
            coEvery { getString(any(), any()) } answers { store[firstArg()] ?: secondArg() }
            coEvery { setString(any(), any()) } answers { store[firstArg()] = secondArg() }
            coEvery { getCurrencySymbol() } returns "BYN"
            coEvery { getTripResetState(any()) } returns TripResetState(0L, 0.0, 0.0, 0L)
        }
        val costCalc = mockk<CostCalculator> { coEvery { tripRateAt(any()) } returns 0.3 }
        val stats1 = TripCounterStats(
            totalKm = 100.0, totalKwh = 20.0, totalCost = 6.0, drivingKwh = 20.0, idleKwh = 0.0,
            tripCount = 2, drivingMs = 7_200_000L, straddlingKm = 0.0, straddlingKwh = 0.0,
            straddlingMs = 0L, straddlingTripCount = 0, landedSessionKm = 0.0, landedSessionKwh = 0.0,
            landedSessionMs = 0L, tempSum = 20.0, tempCount = 2,
        )
        val tripDao = mockk<TripDao> {
            every { getRecent(any()) } returns flowOf(emptyList())
            every { observeCounterStats(any(), any()) } returns flowOf(stats1)
        }
        val lastSession = LastSessionRepository(ctx).apply {
            onSessionStart(soc = 80, ts = now - 1_800_000L, exteriorTemp = 4)
        }
        sessionFlow("_lastData").value = diParsData(soc = 75, exteriorTemp = 10)
        sessionFlow("_sessionStartedAt").value = now - 1_800_000L
        sessionFlow("_tripDistanceKm").value = 12.0
        sessionFlow("_tripKwhConsumed").value = 2.0
        sessionFlow("_liveWholeSession").value = true

        val reporter = TelegramReporter(
            ctx, mockk<TelegramBackupSink>(relaxed = true), settings, tripDao,
            TripCounterResets(settings), AppStrings(ctx), mockk<PowerOffArmState>(relaxed = true), costCalc,
            vehicleKindMonitor = null, lastSessionRepository = lastSession,
        ).apply { clock = { now } }

        // Sentry absent -> null; liveTrip avgTemp = (4 + 10) / 2 = 7.0; TRIP 1 avgTemp = (20 + 7) / 3 = 9.0.
        val first = reporter.inputs()
        assertNull(first.sentryEnabled)
        assertEquals(7.0, first.liveTrip!!.avgTempC!!, 0.001)
        assertEquals(9.0, first.trip1!!.avgTempC!!, 0.001)

        // A stale open session in LastSessionRepository with a different startTs must NOT leak into a newer session.
        sessionFlow("_sessionStartedAt").value = now - 60_000L
        assertEquals(10.0, reporter.inputs().liveTrip!!.avgTempC!!, 0.001)

        // Sentry = 1 -> true; Sentry = 0 -> false; Sentry = 2 (unexpected) -> null.
        Settings.Global.putInt(ctx.contentResolver, ActionDispatcher.SENTRY_SETTING_KEY, 1)
        assertEquals(true, reporter.inputs().sentryEnabled)
        Settings.Global.putInt(ctx.contentResolver, ActionDispatcher.SENTRY_SETTING_KEY, 0)
        assertEquals(false, reporter.inputs().sentryEnabled)
        Settings.Global.putInt(ctx.contentResolver, ActionDispatcher.SENTRY_SETTING_KEY, 2)
        assertNull(reporter.inputs().sentryEnabled)
    }
}
