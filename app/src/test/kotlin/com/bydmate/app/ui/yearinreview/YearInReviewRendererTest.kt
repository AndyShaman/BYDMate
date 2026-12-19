package com.bydmate.app.ui.yearinreview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.ResolvedDashboardBg
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.domain.yearinreview.BonusMetricKind
import com.bydmate.app.domain.yearinreview.MiddleRightMetric
import com.bydmate.app.domain.yearinreview.YearFact
import com.bydmate.app.domain.yearinreview.YearInReviewSummary
import com.bydmate.app.domain.yearinreview.YearPalette
import com.bydmate.app.domain.yearinreview.YearRole
import java.io.File
import java.io.FileOutputStream
import java.time.DayOfWeek
import java.time.Month
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class YearInReviewRendererTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun resetAppLanguage() {
        LocalePreferences(ctx).setLanguage("en")
    }

    @Test
    fun `buildCardCopy resolves Russian and English EV Eco Ninja card with gold SoH and bydmate_app footer`() {
        val summary = baseSummary(
            role = YearRole.ECO_NINJA,
            bonusMetric = BonusMetricKind.HIGH_SOH,
            facts = listOf(YearFact.NightHomeCharging, YearFact.IdleClimate(38)),
        ).copy(
            qualifiedSoh = 99.0,
            bestEcoTripKwhPer100 = 11.4,
            firstTripMonth = Month.APRIL,
            lastTripMonth = Month.DECEMBER,
        )

        LocalePreferences(ctx).setLanguage("ru")
        val ruCopy: YearInReviewCardCopy = YearInReviewStrings.buildCardCopy(
            context = ctx,
            summary = summary,
            defaultModelName = "Leopard 3",
        )
        assertTrue(ruCopy.badgeText.contains("2026"))
        assertTrue(ruCopy.eyebrowText.contains("LEOPARD 3"))
        assertTrue(ruCopy.eyebrowText.contains("2026"))
        val ruRole = (ruCopy.roleFirstWord + ruCopy.roleRestText).uppercase()
        assertTrue(ruRole.contains("ЭКО") && ruRole.contains("НИНДЗЯ"))
        assertEquals("Второй мозг вашего BYD", ruCopy.brandSlogan)
        assertEquals("bydmate.app", ruCopy.brandUrl)
        assertTrue(ruCopy.bot3IsGoldSoh)
        assertTrue(ruCopy.bot3Value.contains("99%") && ruCopy.bot3Value.contains("SoH"))
        assertNotNull(ruCopy.heroRecordBadge)
        assertTrue(ruCopy.heroRecordBadge!!.contains("11"))
        assertNull(ruCopy.heroEvProgressFraction)
        assertEquals(2, ruCopy.factLines.size)
        assertRussianCopyPopulatedAndWithoutEmDash(ruCopy)

        LocalePreferences(ctx).setLanguage("en")
        val enCopy = YearInReviewStrings.buildCardCopy(ctx, summary, "Leopard 3")
        assertEquals("The second brain for your BYD", enCopy.brandSlogan)
        val enRole = (enCopy.roleFirstWord + enCopy.roleRestText).uppercase()
        assertTrue(enRole.contains("ECO") && enRole.contains("NINJA"))
        assertEquals("bydmate.app", enCopy.brandUrl)

        LocalePreferences(ctx).setLanguage("ru")
        val hoursSummary = summary.copy(facts = listOf(YearFact.DriveHoursDays(hours = 93, days = 4)))
        val hoursCopy = YearInReviewStrings.buildCardCopy(ctx, hoursSummary, "Leopard 3")
        assertTrue(
            "Expected Russian plural '93 часа за рулём', got: ${hoursCopy.factLines}",
            hoursCopy.factLines.single().contains("93 часа за рулём"),
        )
    }

    @Test
    fun `buildCardCopy hides SoH below 97 and adapts DM-i hero for high and low EV share`() {
        LocalePreferences(ctx).setLanguage("ru")
        val bossSummary = baseSummary(
            role = YearRole.KILOWATT_BOSS,
            bonusMetric = BonusMetricKind.COST_PER_100,
        ).copy(
            qualifiedSoh = null,
            costPer100Km = 48.0,
            currencySymbol = "₽",
        )
        val bossCopy = YearInReviewStrings.buildCardCopy(ctx, bossSummary, "Leopard 3")
        assertFalse(bossCopy.bot3IsGoldSoh)
        assertFalse(bossCopy.bot3Value.contains("SoH", ignoreCase = true))
        assertTrue(bossCopy.bot3Value.contains("48") && bossCopy.bot3Value.contains("₽"))

        val highEvDmi = baseSummary(
            role = YearRole.HYBRID_TRICKSTER,
            isHybrid = true,
        ).copy(
            totalKm = 16200.0,
            evKm = 13930.0,
            totalHevKm = 2270.0,
            evKmShare = 0.86,
        )
        val highEvCopy = YearInReviewStrings.buildCardCopy(ctx, highEvDmi, "Song Plus")
        assertTrue(highEvCopy.badgeText.contains("DM-i"))
        assertTrue(highEvCopy.heroPrimaryValue.contains("86%"))
        assertNotNull(highEvCopy.heroEvProgressFraction)
        assertEquals(0.86f, highEvCopy.heroEvProgressFraction!!, 0.02f)
        assertFalse(highEvCopy.heroEvBarLeft.isNullOrBlank())
        assertFalse(highEvCopy.heroEvBarRight.isNullOrBlank())

        val lowEvDmi = baseSummary(
            role = YearRole.ALL_RANGE_TANK,
            isHybrid = true,
        ).copy(
            totalKm = 16000.0,
            evKm = 5600.0,
            totalHevKm = 10400.0,
            evKmShare = 0.35,
            hybridKwhPer100 = 10.2,
            hybridLitersPer100 = 3.8,
        )
        val lowEvCopy = YearInReviewStrings.buildCardCopy(ctx, lowEvDmi, "Leopard 5")
        assertTrue(lowEvCopy.heroPrimaryValue.contains("10") && lowEvCopy.heroPrimaryValue.contains("3"))
        assertFalse(lowEvCopy.heroPrimaryValue.contains("35%"))
        assertNotNull(lowEvCopy.heroEvProgressFraction)
        assertEquals(0.35f, lowEvCopy.heroEvProgressFraction!!, 0.02f)
    }

    @Test
    fun `all 15 roles and 13 facts resolve non-blank copy across all 7 app locales without missing strings`() {
        val locales = listOf("ru", "be", "en", "es", "pl", "pt", "zh")
        val all13Facts = allThirteenFacts()
        assertEquals(15, YearRole.entries.size)
        assertEquals(13, all13Facts.size)

        for (lang in locales) {
            LocalePreferences(ctx).setLanguage(lang)
            for (role in YearRole.entries) {
                val summary = baseSummary(
                    role = role,
                    isHybrid = role == YearRole.HYBRID_TRICKSTER || role == YearRole.ALL_RANGE_TANK,
                )
                val copy = YearInReviewStrings.buildCardCopy(ctx, summary, "Leopard 3")
                assertTrue("[$lang/$role] roleFirstWord blank", copy.roleFirstWord.isNotBlank())
                assertTrue("[$lang/$role] subtitleText blank", copy.subtitleText.isNotBlank())
                assertTrue("[$lang/$role] brandSlogan blank", copy.brandSlogan.isNotBlank())
                assertEquals("[$lang/$role] brandUrl", "bydmate.app", copy.brandUrl)
                assertNoPlaceholders(lang, copy.roleFirstWord)
                assertNoPlaceholders(lang, copy.subtitleText)
                assertNoPlaceholders(lang, copy.brandSlogan)
            }
            for (factChunk in all13Facts.chunked(2)) {
                val summary = baseSummary(facts = factChunk)
                val copy = YearInReviewStrings.buildCardCopy(ctx, summary, "Leopard 3")
                assertEquals("[$lang] factLines size", factChunk.size, copy.factLines.size)
                copy.factLines.forEach { line ->
                    assertTrue("[$lang] fact line blank", line.isNotBlank())
                    assertNoPlaceholders(lang, line)
                }
            }
        }
    }

    @Test
    fun `renderBitmap and encodePng produce valid 1080x1920 PNG for Preset, CustomPhoto, None, and all 3 palettes`() {
        LocalePreferences(ctx).setLanguage("ru")
        val tempPhoto = createTempPngFile()
        try {
            val scenarios = listOf(
                Triple(baseSummary(YearRole.ECO_NINJA), ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_3), null),
                Triple(baseSummary(YearRole.KILOWATT_BOSS), ResolvedDashboardBg.None, 164),
                Triple(baseSummary(YearRole.NIGHT_PHANTOM), ResolvedDashboardBg.Preset(CarPresetId.SEAL), null),
                Triple(
                    baseSummary(YearRole.ECO_NINJA),
                    ResolvedDashboardBg.CustomPhoto(tempPhoto.absolutePath, 1L),
                    null,
                ),
                Triple(
                    baseSummary(YearRole.HYBRID_TRICKSTER, isHybrid = true).copy(
                        evKmShare = 0.86,
                        evKm = 13930.0,
                        totalHevKm = 2270.0,
                    ),
                    ResolvedDashboardBg.Preset(CarPresetId.SONG_PLUS),
                    null,
                ),
            )
            assertEquals(1080, YearInReviewCardRenderer.CARD_WIDTH)
            assertEquals(1920, YearInReviewCardRenderer.CARD_HEIGHT)

            for ((summary, visual, autoType) in scenarios) {
                val bitmap = YearInReviewCardRenderer.renderBitmap(
                    context = ctx,
                    summary = summary,
                    visual = visual,
                    defaultModelName = "Leopard 3",
                    detectedAutoType = autoType,
                )
                try {
                    assertEquals(YearInReviewCardRenderer.CARD_WIDTH, bitmap.width)
                    assertEquals(YearInReviewCardRenderer.CARD_HEIGHT, bitmap.height)
                    val png = YearInReviewCardRenderer.encodePng(bitmap)
                    assertTrue("PNG size too small: ${png.size}", png.size > 5_000)
                    assertArrayEquals(PNG_MAGIC_BYTES, png.copyOfRange(0, PNG_MAGIC_BYTES.size))
                } finally {
                    bitmap.recycle()
                }
            }
        } finally {
            tempPhoto.delete()
        }
    }

    @Test
    fun `issue 545 - square 1to1 custom photo fits inside card frame without cropping top or bottom`() {
        val file = createBandedSquarePng()
        try {
            val rendered = YearInReviewCardRenderer.renderBitmap(
                context = ctx,
                summary = baseSummary(YearRole.ECO_NINJA),
                visual = ResolvedDashboardBg.CustomPhoto(file.absolutePath, 1L),
                defaultModelName = "Yuan Plus",
                detectedAutoType = null,
            )
            try {
                val (redCount, blueCount) = countRedAndBlueCenterPixels(rendered)
                assertTrue("top red band was cropped (redCount=$redCount)", redCount >= 5)
                assertTrue("bottom blue band was cropped (blueCount=$blueCount)", blueCount >= 5)
                assertSquarePhotoHorizontallyCentered(rendered)
            } finally {
                rendered.recycle()
            }
        } finally {
            file.delete()
        }
    }

    private fun assertSquarePhotoHorizontallyCentered(rendered: Bitmap) {
        val leftPhoto = rendered.getPixel(400, 600)
        val rightPhoto = rendered.getPixel(680, 600)
        assertTrue(
            "left photo edge not bright green: r=${Color.red(leftPhoto)} g=${Color.green(leftPhoto)}",
            Color.green(leftPhoto) > 200 && Color.red(leftPhoto) < 60,
        )
        assertTrue(
            "right photo edge not bright green: r=${Color.red(rightPhoto)} g=${Color.green(rightPhoto)}",
            Color.green(rightPhoto) > 200 && Color.red(rightPhoto) < 60,
        )
        val leftBackdrop = rendered.getPixel(130, 600)
        val rightBackdrop = rendered.getPixel(950, 600)
        assertTrue(
            "left backdrop not dimmed: g=${Color.green(leftBackdrop)}",
            Color.green(leftBackdrop) < 100,
        )
        assertTrue(
            "right backdrop not dimmed: g=${Color.green(rightBackdrop)}",
            Color.green(rightBackdrop) < 100,
        )
    }

    private fun countRedAndBlueCenterPixels(rendered: Bitmap): Pair<Int, Int> {
        var redCount = 0
        var blueCount = 0
        for (y in 438..760) {
            val px = rendered.getPixel(540, y)
            if (Color.red(px) > 200 && Color.green(px) < 60 && Color.blue(px) < 60) redCount++
            if (Color.blue(px) > 200 && Color.red(px) < 60 && Color.green(px) < 60) blueCount++
        }
        return redCount to blueCount
    }

    private fun createBandedSquarePng(): File {
        val file = File.createTempFile("yir_square_1to1_", ".png", ctx.cacheDir)
        val src = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
        try {
            for (y in 0 until 300) {
                val color = when {
                    y < 30 -> 0xFFFF0000.toInt()
                    y < 270 -> 0xFF00FF00.toInt()
                    else -> 0xFF0000FF.toInt()
                }
                for (x in 0 until 300) src.setPixel(x, y, color)
            }
            FileOutputStream(file).use { out ->
                assertTrue(src.compress(Bitmap.CompressFormat.PNG, 100, out))
            }
        } finally {
            src.recycle()
        }
        return file
    }

    private fun assertRussianCopyPopulatedAndWithoutEmDash(copy: YearInReviewCardCopy) {
        val fields = listOf(
            copy.badgeText,
            copy.eyebrowText,
            copy.roleFirstWord,
            copy.roleRestText,
            copy.subtitleText,
            copy.heroPrimaryValue,
            copy.heroPrimaryUnit,
            copy.heroSubtitle,
            copy.midLeftValue,
            copy.midLeftSubtitle,
            copy.midRightValue,
            copy.midRightSubtitle,
            copy.bot1Value,
            copy.bot1Label,
            copy.bot2Value,
            copy.bot2Label,
            copy.bot3Value,
            copy.bot3Label,
            copy.brandSlogan,
        ) + copy.factLines + listOfNotNull(copy.heroRecordBadge, copy.heroEvBarLeft, copy.heroEvBarRight)
        fields.forEach { text ->
            assertFalse("Unexpected em-dash in Russian text: $text", text.contains('\u2014'))
        }
        assertTrue(copy.heroPrimaryValue.isNotBlank() && copy.heroPrimaryUnit.isNotBlank())
        assertTrue(copy.midLeftValue.isNotBlank() && copy.midRightValue.isNotBlank())
        assertTrue(copy.bot1Value.isNotBlank() && copy.bot2Value.isNotBlank() && copy.bot3Label.isNotBlank())
    }

    private fun assertNoPlaceholders(lang: String, text: String) {
        assertFalse(
            "[$lang] unresolved placeholder in: $text",
            PLACEHOLDER_REGEX.containsMatchIn(text),
        )
    }

    private fun createTempPngFile(): File {
        val file = File.createTempFile("yir_custom_bg_", ".png", ctx.cacheDir)
        val bmp = Bitmap.createBitmap(200, 120, Bitmap.Config.ARGB_8888)
        try {
            FileOutputStream(file).use { out ->
                assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
            }
        } finally {
            bmp.recycle()
        }
        return file
    }

    private fun allThirteenFacts(): List<YearFact> = listOf(
        YearFact.DriveHoursDays(hours = 240, days = 180),
        YearFact.IdleClimate(hours = 38),
        YearFact.CostPer100(costPer100Km = 48.0, currencySymbol = "₽"),
        YearFact.NightHomeCharging,
        YearFact.PeakDcPower(maxKw = 118),
        YearFact.LongestTrip(km = 640),
        YearFact.PeakHour(hour = 18),
        YearFact.TopWeekday(dayOfWeek = DayOfWeek.FRIDAY),
        YearFact.TopMonth(month = Month.JULY, km = 2450),
        YearFact.DayStreak(days = 24),
        YearFact.HighSohCycles(cycles = 42, sohPercent = 99),
        YearFact.ZeroFuelStreak(trips = 35),
        YearFact.ActiveRules(count = 5),
    )

    private fun baseSummary(
        role: YearRole = YearRole.ECO_NINJA,
        isHybrid: Boolean = false,
        bonusMetric: BonusMetricKind = BonusMetricKind.HIGH_SOH,
        facts: List<YearFact> = listOf(YearFact.NightHomeCharging, YearFact.IdleClimate(38)),
    ): YearInReviewSummary = YearInReviewSummary(
        role = role,
        palette = role.palette,
        isHybrid = isHybrid,
        tripCount = 412,
        totalKm = 16200.0,
        totalKwh = 2480.0,
        totalDurationHours = 310.0,
        activeDays = 215,
        maxDayStreak = 24,
        avgConsKwhPer100 = 15.3,
        bestEcoTripKwhPer100 = 11.4,
        longestTripKm = 640.0,
        avgSpeedKmh = 52.0,
        peakHour = 18,
        firstTripMonth = Month.JANUARY,
        lastTripMonth = Month.DECEMBER,
        chargeCount = 96,
        acShare = 0.68,
        dcShare = 0.32,
        nightAcShare = 0.74,
        maxChargePowerKw = 118.0,
        idleHours = 38.0,
        idleKwh = 74.0,
        qualifiedSoh = 99.0,
        costPer100Km = 48.0,
        currencySymbol = "₽",
        fullCycles = 34.0,
        totalFuelLiters = if (isHybrid) 120.0 else 0.0,
        totalHevKm = if (isHybrid) 2270.0 else 0.0,
        evKm = if (isHybrid) 13930.0 else 16200.0,
        evKmShare = if (isHybrid) 0.86 else 1.0,
        hybridLitersPer100 = if (isHybrid) 3.8 else 0.0,
        hybridKwhPer100 = if (isHybrid) 10.2 else 0.0,
        maxZeroFuelStreak = if (isHybrid) 35 else 0,
        middleRightMetric = MiddleRightMetric.AC_SHARE,
        bonusMetric = bonusMetric,
        facts = facts,
    )

    companion object {
        private val PNG_MAGIC_BYTES = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
        )
        private val PLACEHOLDER_REGEX = Regex("%(\\d+\\$)?[sdfox]")
    }
}
