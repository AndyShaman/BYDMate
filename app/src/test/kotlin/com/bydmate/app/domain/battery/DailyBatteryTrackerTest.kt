package com.bydmate.app.domain.battery

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.data.remote.InsightStats
import com.bydmate.app.data.remote.LocalInsightEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DailyBatteryTrackerTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun res(lang: String) = context
        .createConfigurationContext(
            Configuration(context.resources.configuration).apply {
                setLocale(Locale(lang))
            },
        )
        .resources

    @Test
    fun `noise filter requires two consecutive consistent valid readings and resets on invalid`() {
        val filter = V12NoiseFilter()

        // Invalid readings are ignored
        assertNull(filter.accept(null))
        assertNull(filter.accept(0.0))
        assertNull(filter.accept(5.5))
        assertNull(filter.accept(15.6))
        assertNull(filter.accept(Double.NaN))

        // Single valid reading waits for confirmation
        assertNull(filter.accept(12.2))
        // Inconsistent jump > 1.0 V does not emit and shifts pending to 13.9
        assertNull(filter.accept(13.9))
        // Consistent pair emits maxOf(prev, curr) so a single dip does not drag min down
        assertEquals(13.9, filter.accept(13.5)!!, 1e-6)

        // Jump > 1.0 V from 13.5 -> 12.1 waits for confirmation; second 12.1 emits 12.1
        assertNull(filter.accept(12.1))
        assertEquals(12.1, filter.accept(12.1)!!, 1e-6)
    }

    @Test
    fun `noise filter emits conservative maxOf on confirmed pair and resets pending on invalid`() {
        val filter = V12NoiseFilter()

        // 12.0 followed by 12.4 (diff 0.4 <= 1.0) -> conservative maxOf = 12.4
        assertNull(filter.accept(12.0))
        assertEquals(12.4, filter.accept(12.4)!!, 1e-6)

        // Invalid reading clears pending state, so next valid reading must wait for a pair again
        assertNull(filter.accept(0.0))
        assertNull(filter.accept(12.1))
        assertEquals(12.1, filter.accept(12.1)!!, 1e-6)
    }

    @Test
    fun `mergeDailyMin12v keeps lower resting voltage when dc-dc 13_9v arrives later`() {
        assertNull(DailyBatteryRules.mergeDailyMin12v(null, null))
        assertEquals(12.6, DailyBatteryRules.mergeDailyMin12v(null, 12.6)!!, 1e-6)
        assertEquals(12.2, DailyBatteryRules.mergeDailyMin12v(12.2, null)!!, 1e-6)
        assertEquals(12.2, DailyBatteryRules.mergeDailyMin12v(12.2, 13.9)!!, 1e-6)
        assertEquals(12.1, DailyBatteryRules.mergeDailyMin12v(13.8, 12.1)!!, 1e-6)
    }

    @Test
    fun `validBmsSoh accepts 50 to 100 range and rejects invalid values`() {
        assertEquals(50.0, DailyBatteryRules.validBmsSoh(50.0)!!, 1e-6)
        assertEquals(97.4, DailyBatteryRules.validBmsSoh(97.4)!!, 1e-6)
        assertEquals(100.0, DailyBatteryRules.validBmsSoh(100.0)!!, 1e-6)

        assertNull(DailyBatteryRules.validBmsSoh(null))
        assertNull(DailyBatteryRules.validBmsSoh(0.0))
        assertNull(DailyBatteryRules.validBmsSoh(49.9))
        assertNull(DailyBatteryRules.validBmsSoh(100.1))
    }

    @Test
    fun `detectV12LowTrend deduplicates days, applies windowDays, and fires at 3 low days`() {
        // Only 2 days strictly below 12.5 (12.5 itself is healthy) -> null
        val belowThreshold = listOf(
            DailyV12Point("2026-12-18", 12.3),
            DailyV12Point("2026-12-18", 12.2), // duplicate dayKey must count once
            DailyV12Point("2026-12-17", 12.5),
            DailyV12Point("2026-12-16", 12.4),
            DailyV12Point("2026-12-15", 12.7),
            DailyV12Point("2026-12-14", 12.6),
        )
        assertNull(DailyBatteryRules.detectV12LowTrend(belowThreshold, windowDays = 5, minLowDays = 3))

        // 3 low days outside the newest 5-day window -> null
        val staleLows = listOf(
            DailyV12Point("2026-12-18", 12.7),
            DailyV12Point("2026-12-17", 12.7),
            DailyV12Point("2026-12-16", 12.6),
            DailyV12Point("2026-12-15", 12.6),
            DailyV12Point("2026-12-14", 12.7),
            DailyV12Point("2026-12-13", 12.1),
            DailyV12Point("2026-12-12", 12.1),
            DailyV12Point("2026-12-11", 12.1),
        )
        assertNull(DailyBatteryRules.detectV12LowTrend(staleLows, windowDays = 5, minLowDays = 3))

        // 3 low days within the newest 5 unique days -> alert
        val alerting = listOf(
            DailyV12Point("2026-12-18", 12.2),
            DailyV12Point("2026-12-17", 12.6),
            DailyV12Point("2026-12-16", 12.3),
            DailyV12Point("2026-12-15", 12.7),
            DailyV12Point("2026-12-14", 12.4),
        )
        val alert = DailyBatteryRules.detectV12LowTrend(alerting, windowDays = 5, minLowDays = 3)
        assertNotNull(alert)
        assertEquals(3, alert!!.lowDays)
        assertEquals(5, alert.windowDays)
        assertEquals(12.2, alert.latestMinV, 1e-6)
    }

    @Test
    fun `local insight engine emits 12v trend warning even when live dc-dc voltage is 13_9v`() {
        assertTrue(R.string.local_insight_12v_trend_warn != 0)

        val base = baseStats(voltage12v = 13.9)
        for (lang in listOf("ru", "en")) {
            val resources = res(lang)
            val baselineInsights = LocalInsightEngine.generate(base, resources, 7).insights
            val notEnoughDays = LocalInsightEngine.generate(
                base.copy(v12LowDaysCount = 2, v12TrendWindowDays = 5, v12LatestDailyMin = 12.2),
                resources,
                7,
            ).insights
            assertEquals(baselineInsights, notEnoughDays)

            val warned = LocalInsightEngine.generate(
                base.copy(v12LowDaysCount = 3, v12TrendWindowDays = 5, v12LatestDailyMin = 12.2),
                resources,
                7,
            )
            val added = warned.insights - baselineInsights.toSet()
            assertTrue("expected early 12V trend bullet for $lang: ${warned.insights}", added.size == 1)
            val bullet = added.single()
            assertTrue("expected 12.2/12,2 in '$bullet'", bullet.contains("12.2") || bullet.contains("12,2"))
        }
    }

    @Test
    fun `local insight engine keeps 12v trend warning even when 6+ higher priority bullets fire`() {
        val noisyStats = InsightStats(
            recentTripCount = 10,
            recentKm = 120.0,
            recentKwh = 36.0,
            recentAvgCons = 30.0,
            recentAvgSpeed = 80.0,
            shortTripCount = 6,
            prevTripCount = 4,
            prevKm = 60.0,
            prevAvgCons = 22.0,
            consumptionChangePct = 36.0,
            bestTripCons = 18.0,
            bestTripKm = 20.0,
            worstTripCons = 35.0,
            recentCost = 25.0,
            currencyCode = "RUB",
            drainKwh = 6.0,
            drainHours = 3.0,
            voltage12v = 13.9,
            v12TrendDelta = null,
            v12Min = null,
            cellDeltaMv = 65.0,
            avgExteriorTemp = -2,
            acKwhWeek = 5.0,
            dcKwhWeek = 40.0,
            acSessionCount = 1,
            dcSessionCount = 4,
            acCostPerKwh = 5.0,
            dcCostPerKwh = 15.0,
            chargeCostWeek = 625.0,
            nightDrainKwh = 5.0,
            nightDrainSharePct = 50.0,
            v12LowDaysCount = 3,
            v12TrendWindowDays = 5,
            v12LatestDailyMin = 12.2,
        )
        val resources = res("ru")
        val expectedWarning = resources.getString(R.string.local_insight_12v_trend_warn, 3, 5, 12.2)

        val insights = LocalInsightEngine.generate(noisyStats, resources, 7).insights
        assertTrue(
            "expected 12V trend warning '$expectedWarning' not to be evicted from $insights",
            expectedWarning in insights,
        )
    }

    private fun baseStats(voltage12v: Double? = 13.9) = InsightStats(
        recentTripCount = 10,
        recentKm = 100.0,
        recentKwh = 18.0,
        recentAvgCons = 18.0,
        recentAvgSpeed = 45.0,
        shortTripCount = 2,
        prevTripCount = 8,
        prevKm = 90.0,
        prevAvgCons = 18.0,
        consumptionChangePct = 2.0,
        bestTripCons = 14.0,
        bestTripKm = 30.0,
        worstTripCons = 24.0,
        recentCost = 0.0,
        currencyCode = "RUB",
        drainKwh = 0.0,
        drainHours = 0.0,
        voltage12v = voltage12v,
        v12TrendDelta = null,
        v12Min = null,
        cellDeltaMv = null,
        avgExteriorTemp = null,
    )
}
