package com.bydmate.app.data.remote

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LocalInsightEngineTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun res(lang: String) = context
        .createConfigurationContext(
            android.content.res.Configuration(context.resources.configuration).apply {
                setLocale(java.util.Locale(lang))
            },
        )
        .resources

    @Test
    fun `stable consumption produces stable title`() {
        val stats = baseStats(consumptionChangePct = 2.0)
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(result.title.contains("стабилен", ignoreCase = true))
        assertEquals(18.0, extractAvgFromSummary(result.summary), 0.1)
    }

    /** #511: no trip with battery consumption in the window: nothing may claim "0.0 kWh/100" or a stable 0. */
    @Test
    fun `a window without consumption data claims no consumption`() {
        val stats = baseStats().copy(
            recentAvgCons = 0.0, consumptionChangePct = null,
            bestTripCons = null, bestTripKm = null, worstTripCons = null,
        )
        for (lang in listOf("ru", "en")) {
            for (days in listOf(7, 30)) {
                val result = LocalInsightEngine.generate(stats, res(lang), days)
                val all = listOf(result.title, result.summary) + result.insights
                assertTrue(all.toString(), all.none { it.contains("0.0") || it.contains("0,0") })
                assertTrue(result.title, !result.title.contains("стабилен", ignoreCase = true) && !result.title.contains("stable", ignoreCase = true))
            }
        }
    }

    @Test
    fun `consumption rise with short trips`() {
        val stats = baseStats(
            consumptionChangePct = 12.0,
            shortTripCount = 6,
            recentTripCount = 10,
        )
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(result.title.contains("▲"))
        assertTrue(result.summary.contains("коротк", ignoreCase = true))
        assertTrue(result.insights.any { it.contains("короче 5 км") })
    }

    @Test
    fun `consumption drop title`() {
        val stats = baseStats(consumptionChangePct = -8.0)
        val result = LocalInsightEngine.generate(stats, res("en"), 7)
        assertTrue(result.title.contains("down", ignoreCase = true))
    }

    @Test
    fun `12v critical overrides consumption title`() {
        val stats = baseStats(consumptionChangePct = 20.0, voltage12v = 11.5)
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(result.title.contains("12V", ignoreCase = true))
    }

    @Test
    fun `12v just below 12 5 gets the below normal bullet`() {
        // 12.40..12.49 used to fall between the two bullets and produced neither.
        val stats = baseStats(consumptionChangePct = 2.0, voltage12v = 12.45)
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(!result.title.contains("критично", ignoreCase = true))
        assertTrue("below normal bullet at 12.45 V", result.insights.any { it.contains("ниже нормы") })
    }

    @Test
    fun `12v below normal bullet prints the reading with two decimals`() {
        // 12.45..12.49 read «сейчас 12,5 В — ниже нормы 12.5 В» with one decimal. The ru resources
        // format with a decimal comma, so two decimals read «12,45».
        val stats = baseStats(consumptionChangePct = 2.0, voltage12v = 12.45)
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        val bullet = result.insights.first { it.contains("ниже нормы") }
        assertTrue(bullet, bullet.contains("12,45"))
    }

    @Test
    fun `12v below 12 0 gets the critical title, not the below normal bullet`() {
        val stats = baseStats(consumptionChangePct = 2.0, voltage12v = 11.9)
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue("critical title at 11.9 V", result.title.contains("критично", ignoreCase = true))
        assertTrue(result.insights.none { it.contains("ниже нормы") })
    }

    @Test
    fun `12v at 12 5 gets the normal bullet`() {
        val stats = baseStats(consumptionChangePct = 2.0, voltage12v = 12.5)
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(!result.title.contains("критично", ignoreCase = true))
        assertTrue(result.insights.none { it.contains("ниже нормы") })
        assertTrue("normal bullet at 12.5 V", result.insights.any { it.contains("в норме") })
    }

    @Test
    fun `idle drain insight when significant`() {
        val stats = baseStats(
            recentKwh = 20.0,
            drainKwh = 5.0,
            drainHours = 4.0,
        )
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(result.insights.any { it.contains("стоянке") || it.contains("кВт") })
    }

    @Test
    fun `night idle insight when significant`() {
        val stats = baseStats().copy(
            drainKwh = 6.0,
            nightDrainKwh = 4.5,
            nightDrainSharePct = 75.0,
        )
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(
            result.title.contains("ночн", ignoreCase = true) ||
                result.insights.any { it.contains("Ночью") || it.contains("22:00") },
        )
    }

    @Test
    fun `dc more expensive than ac insight`() {
        val stats = baseStats().copy(
            acKwhWeek = 15.0,
            dcKwhWeek = 25.0,
            acSessionCount = 2,
            dcSessionCount = 3,
            acCostPerKwh = 5.0,
            dcCostPerKwh = 12.0,
            currencyCode = "RUB",
        )
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(result.insights.any { it.contains("DC", ignoreCase = true) })
    }

    @Test
    fun `dc heavy usage insight`() {
        val stats = baseStats().copy(
            acKwhWeek = 5.0,
            dcKwhWeek = 40.0,
            dcSessionCount = 4,
        )
        val result = LocalInsightEngine.generate(stats, res("en"), 7)
        assertTrue(result.insights.any { it.contains("DC", ignoreCase = true) })
    }

    @Test
    fun `consumption drop adds improvement bullet`() {
        val stats = baseStats(consumptionChangePct = -10.0)
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(result.insights.any { it.contains("снизился", ignoreCase = true) })
    }

    @Test
    fun `returns up to five insights`() {
        val stats = baseStats(
            consumptionChangePct = 12.0,
            shortTripCount = 6,
            recentTripCount = 10,
            recentKwh = 25.0,
            drainKwh = 5.0,
            drainHours = 3.0,
        ).copy(
            recentKm = 320.0,
            prevKm = 200.0,
            recentAvgSpeed = 80.0,
            recentCost = 500.0,
            nightDrainKwh = 4.5,
            nightDrainSharePct = 75.0,
            acKwhWeek = 20.0,
            dcKwhWeek = 30.0,
            acSessionCount = 2,
            dcSessionCount = 3,
            acCostPerKwh = 5.0,
            dcCostPerKwh = 12.0,
            avgExteriorTemp = -2,
        )
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(result.insights.size >= 4)
        assertTrue(result.insights.size <= 5)
    }

    @Test
    fun `monthly period uses month wording not week`() {
        val stats = baseStats(consumptionChangePct = 2.0).copy(
            recentKm = 1200.0,
            recentCost = 1000.0,
        )
        val result = LocalInsightEngine.generate(stats, res("ru"), 30)
        val combined = result.title + result.summary + result.insights.joinToString()
        assertTrue(!combined.contains("недел", ignoreCase = true))
        assertTrue(result.summary.contains("месяц"))
        assertTrue(result.insights.any { it.contains("месяц") })
    }

    @Test
    fun `ac only bullet uses month wording not week in monthly period`() {
        val stats = baseStats(consumptionChangePct = 2.0).copy(
            acKwhWeek = 40.0,
            acSessionCount = 3,
        )
        val result = LocalInsightEngine.generate(stats, res("ru"), 30)
        val combined = result.title + result.summary + result.insights.joinToString()
        assertTrue(!combined.contains("недел", ignoreCase = true))
        assertTrue(result.insights.any { it.contains("AC") && it.contains("месяц") })
    }

    @Test
    fun `cell delta at 90 mV and above produces imbalance insight`() {
        for (mv in listOf(90.0, 95.0)) {
            val stats = baseStats(consumptionChangePct = 2.0).copy(cellDeltaMv = mv)
            val result = LocalInsightEngine.generate(stats, res("ru"), 7)
            assertTrue("critical title expected at $mv mV", result.title.contains("разброс", ignoreCase = true))
        }
    }

    @Test
    fun `cell delta in warning band gets bullet but not critical title`() {
        // 60 mV was critical under the old 50 mV threshold (#113)
        val stats = baseStats(consumptionChangePct = 2.0).copy(cellDeltaMv = 60.0)
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(!result.title.contains("разброс", ignoreCase = true))
        assertTrue(result.insights.any { it.contains("банок") })
    }

    @Test
    fun `cell delta below 50 mV raises no text at all`() {
        // 40 mV fell into the old 31-50 bullet band; healthy under the new spec (#113)
        val stats = baseStats(consumptionChangePct = 2.0).copy(cellDeltaMv = 40.0)
        val result = LocalInsightEngine.generate(stats, res("ru"), 7)
        assertTrue(!result.title.contains("разброс", ignoreCase = true))
        assertTrue(result.insights.none { it.contains("банок") })
    }

    @Test
    fun `mileage bullet threshold scales with period`() {
        val stats = baseStats(consumptionChangePct = 2.0).copy(recentKm = 300.0)
        val weekly = LocalInsightEngine.generate(stats, res("ru"), 7)
        val monthly = LocalInsightEngine.generate(stats, res("ru"), 30)
        assertTrue(weekly.insights.any { it.contains("300") })
        assertTrue(monthly.insights.none { it.contains("300") })
    }

    private fun baseStats(
        consumptionChangePct: Double? = null,
        shortTripCount: Int = 2,
        recentTripCount: Int = 10,
        recentKwh: Double = 18.0,
        drainKwh: Double = 0.0,
        drainHours: Double = 0.0,
        voltage12v: Double? = 12.6,
    ) = InsightStats(
        recentTripCount = recentTripCount,
        recentKm = 100.0,
        recentKwh = recentKwh,
        recentAvgCons = 18.0,
        recentAvgSpeed = 45.0,
        shortTripCount = shortTripCount,
        prevTripCount = 8,
        prevKm = 90.0,
        prevAvgCons = if (consumptionChangePct != null) {
            18.0 / (1.0 + consumptionChangePct / 100.0)
        } else 17.0,
        consumptionChangePct = consumptionChangePct,
        bestTripCons = 14.0,
        bestTripKm = 30.0,
        worstTripCons = 24.0,
        recentCost = 0.0,
        currencyCode = "RUB",
        drainKwh = drainKwh,
        drainHours = drainHours,
        voltage12v = voltage12v,
        v12TrendDelta = null,
        v12Min = null,
        cellDeltaMv = null,
        avgExteriorTemp = null,
    )

    private fun extractAvgFromSummary(summary: String): Double {
        val match = Regex("""(\d+[.,]\d+)""").find(summary)
        return match?.groupValues?.get(1)?.replace(',', '.')?.toDouble() ?: 0.0
    }
}
