package com.bydmate.app.ui.yearinreview

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.domain.yearinreview.BonusMetricKind
import com.bydmate.app.domain.yearinreview.MiddleRightMetric
import com.bydmate.app.domain.yearinreview.YearFact
import com.bydmate.app.domain.yearinreview.YearInReviewCalculator
import com.bydmate.app.domain.yearinreview.YearInReviewSummary
import com.bydmate.app.domain.yearinreview.YearRole
import com.bydmate.app.util.appLanguageTag
import com.bydmate.app.util.appLocalizedContext
import java.time.DayOfWeek
import java.time.Month
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Localized, render-ready copy for every slot of the 1080x1920 Year-in-Review card. */
@Suppress("LongParameterList") // flat render-ready copy bundle for the 7-slot Year-in-Review card
data class YearInReviewCardCopy(
    val badgeText: String,
    val eyebrowText: String,
    val roleFirstWord: String,
    val roleRestText: String,
    val subtitleText: String,
    val heroPrimaryValue: String,
    val heroPrimaryUnit: String,
    val heroSubtitle: String,
    val heroRecordBadge: String?,
    val heroEvProgressFraction: Float?,
    val heroEvBarLeft: String?,
    val heroEvBarRight: String?,
    val midLeftValue: String,
    val midLeftSubtitle: String,
    val midRightValue: String,
    val midRightSubtitle: String,
    val bot1Value: String,
    val bot1Label: String,
    val bot2Value: String,
    val bot2Label: String,
    val bot3Value: String,
    val bot3Label: String,
    val bot3IsGoldSoh: Boolean,
    val factLines: List<String>,
    val brandSlogan: String,
    val brandUrl: String,
)

/** Builds localized [YearInReviewCardCopy] across all 7 app locales from [YearInReviewSummary]. */
object YearInReviewStrings {

    private const val REVIEW_YEAR = "2026"
    private const val BRAND_URL = "bydmate.app"
    private const val DMI_HIGH_EV_SHARE = 0.50
    private val DOT_DECIMAL_LANGS = setOf("en", "zh")

    private val roleResources: Map<YearRole, Pair<Int, Int>> = mapOf(
        YearRole.FIRST_MILES to (R.string.yir_role_first_miles_title to R.string.yir_role_first_miles_subtitle),
        YearRole.HYBRID_TRICKSTER to (
            R.string.yir_role_hybrid_trickster_title to R.string.yir_role_hybrid_trickster_subtitle
            ),
        YearRole.ALL_RANGE_TANK to (
            R.string.yir_role_all_range_tank_title to R.string.yir_role_all_range_tank_subtitle
            ),
        YearRole.ECO_NINJA to (R.string.yir_role_eco_ninja_title to R.string.yir_role_eco_ninja_subtitle),
        YearRole.KILOWATT_BOSS to (R.string.yir_role_kilowatt_boss_title to R.string.yir_role_kilowatt_boss_subtitle),
        YearRole.HIGHWAY_VOYAGER to (
            R.string.yir_role_highway_voyager_title to R.string.yir_role_highway_voyager_subtitle
            ),
        YearRole.NIGHT_PHANTOM to (R.string.yir_role_night_phantom_title to R.string.yir_role_night_phantom_subtitle),
        YearRole.DAWN_DRIVER to (R.string.yir_role_dawn_driver_title to R.string.yir_role_dawn_driver_subtitle),
        YearRole.WEEKEND_KING to (R.string.yir_role_weekend_king_title to R.string.yir_role_weekend_king_subtitle),
        YearRole.MOBILE_LOUNGE to (R.string.yir_role_mobile_lounge_title to R.string.yir_role_mobile_lounge_subtitle),
        YearRole.FAST_CHARGE_HUNTER to (
            R.string.yir_role_fast_charge_hunter_title to R.string.yir_role_fast_charge_hunter_subtitle
            ),
        YearRole.HOME_CHARGER_ZEN to (
            R.string.yir_role_home_charger_zen_title to R.string.yir_role_home_charger_zen_subtitle
            ),
        YearRole.CITY_SPRINTER to (R.string.yir_role_city_sprinter_title to R.string.yir_role_city_sprinter_subtitle),
        YearRole.NONSTOP_DRIVER to (
            R.string.yir_role_nonstop_driver_title to R.string.yir_role_nonstop_driver_subtitle
            ),
        YearRole.STEADY_FORCE to (R.string.yir_role_steady_force_title to R.string.yir_role_steady_force_subtitle),
    )

    fun buildCardCopy(
        context: Context,
        summary: YearInReviewSummary,
        defaultModelName: String,
    ): YearInReviewCardCopy {
        val lc = context.appLocalizedContext()
        val langTag = context.appLanguageTag()
        val locale = Locale.forLanguageTag(langTag)
        val useComma = langTag !in DOT_DECIMAL_LANGS

        val (titleRes, subtitleRes) = roleResources.getValue(summary.role)
        val (roleFirstWord, roleRestText) = splitRoleTitle(lc.getString(titleRes))
        val hero = buildHeroSlot(lc, summary, useComma)
        val mid = buildMiddleSlots(lc, summary, useComma)
        val bot = buildBottomSlots(lc, summary, useComma)

        return YearInReviewCardCopy(
            badgeText = lc.getString(if (summary.isHybrid) R.string.yir_badge_dmi else R.string.yir_badge_club),
            eyebrowText = buildEyebrow(summary, defaultModelName, locale),
            roleFirstWord = roleFirstWord,
            roleRestText = roleRestText,
            subtitleText = lc.getString(subtitleRes),
            heroPrimaryValue = hero.primaryValue,
            heroPrimaryUnit = hero.primaryUnit,
            heroSubtitle = hero.subtitle,
            heroRecordBadge = hero.recordBadge,
            heroEvProgressFraction = hero.evProgressFraction,
            heroEvBarLeft = hero.evBarLeft,
            heroEvBarRight = hero.evBarRight,
            midLeftValue = mid.leftValue,
            midLeftSubtitle = mid.leftSubtitle,
            midRightValue = mid.rightValue,
            midRightSubtitle = mid.rightSubtitle,
            bot1Value = bot.col1Value,
            bot1Label = bot.col1Label,
            bot2Value = bot.col2Value,
            bot2Label = bot.col2Label,
            bot3Value = bot.col3Value,
            bot3Label = bot.col3Label,
            bot3IsGoldSoh = bot.col3IsGoldSoh,
            factLines = summary.facts.map { YearInReviewFactFormatter.format(lc, it, locale, useComma) },
            brandSlogan = lc.getString(R.string.yir_brand_slogan),
            brandUrl = BRAND_URL,
        )
    }

    internal fun splitRoleTitle(title: String): Pair<String, String> {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return "" to ""
        val spaceIdx = trimmed.indexOf(' ')
        val hyphenIdx = trimmed.indexOf('-')
        return when {
            hyphenIdx > 0 && (spaceIdx < 0 || hyphenIdx < spaceIdx) ->
                trimmed.substring(0, hyphenIdx + 1) to trimmed.substring(hyphenIdx + 1)
            spaceIdx > 0 ->
                trimmed.substring(0, spaceIdx + 1) to trimmed.substring(spaceIdx + 1)
            trimmed.length > 2 ->
                trimmed.substring(0, 2) to trimmed.substring(2)
            else ->
                trimmed to ""
        }
    }

    private fun buildEyebrow(
        summary: YearInReviewSummary,
        defaultModelName: String,
        locale: Locale,
    ): String {
        val span = formatDateSpan(summary.firstTripMonth, summary.lastTripMonth, locale)
        val model = defaultModelName.trim().ifEmpty { "BYD" }
        return "${model.uppercase(locale)} · $span"
    }

    private fun formatDateSpan(first: Month?, last: Month?, locale: Locale): String {
        if (first == null) return REVIEW_YEAR
        val firstShort = shortMonth(first, locale)
        val effectiveLast = last ?: first
        return if (first == effectiveLast) {
            "$firstShort $REVIEW_YEAR"
        } else {
            "$firstShort - ${shortMonth(effectiveLast, locale)} $REVIEW_YEAR"
        }
    }

    private fun shortMonth(month: Month, locale: Locale): String =
        month.getDisplayName(TextStyle.SHORT_STANDALONE, locale)
            .trimEnd('.')
            .uppercase(locale)

    private fun buildHeroSlot(lc: Context, summary: YearInReviewSummary, useComma: Boolean): HeroSlot {
        val showHybridMetrics = summary.isHybrid && summary.hasHybridSplitData
        if (!showHybridMetrics) {
            return HeroSlot(
                primaryValue = YearInReviewFormatters.fmt1(summary.avgConsKwhPer100, useComma),
                primaryUnit = lc.getString(R.string.yir_unit_kwh),
                subtitle = lc.getString(R.string.yir_hero_ev_subtitle),
                recordBadge = summary.bestEcoTripKwhPer100?.let {
                    lc.getString(R.string.yir_hero_record_badge, YearInReviewFormatters.fmt1(it, useComma))
                },
                evProgressFraction = null,
                evBarLeft = null,
                evBarRight = null,
            )
        }
        val fraction = summary.evKmShare.toFloat().coerceIn(0f, 1f)
        val evLeft = lc.getString(R.string.yir_hero_dmi_ev_bar, YearInReviewFormatters.fmtInt(summary.evKm.roundToLong()))
        val iceRight = lc.getString(
            R.string.yir_hero_dmi_ice_bar,
            YearInReviewFormatters.fmtInt(summary.totalHevKm.roundToLong()),
        )
        return if (summary.evKmShare >= DMI_HIGH_EV_SHARE) {
            val evPct = (summary.evKmShare * 100.0).roundToInt().coerceIn(0, 100)
            HeroSlot(
                primaryValue = "$evPct%",
                primaryUnit = lc.getString(R.string.yir_hero_dmi_on_ev),
                subtitle = "",
                recordBadge = null,
                evProgressFraction = fraction,
                evBarLeft = evLeft,
                evBarRight = iceRight,
            )
        } else {
            val kwhStr = YearInReviewFormatters.fmt1(summary.hybridKwhPer100, useComma)
            val litersStr = YearInReviewFormatters.fmt1(summary.hybridLitersPer100, useComma)
            HeroSlot(
                primaryValue = "$kwhStr + $litersStr",
                primaryUnit = lc.getString(R.string.yir_unit_liters),
                subtitle = lc.getString(R.string.yir_hero_dmi_combined_sub),
                recordBadge = null,
                evProgressFraction = fraction,
                evBarLeft = evLeft,
                evBarRight = iceRight,
            )
        }
    }

    private fun buildMiddleSlots(lc: Context, summary: YearInReviewSummary, useComma: Boolean): MiddleSlots {
        val showHybridMetrics = summary.isHybrid && summary.hasHybridSplitData
        val kmValue = lc.getString(R.string.yir_value_km, YearInReviewFormatters.fmtInt(summary.totalKm.roundToLong()))
        val tripsSub = lc.resources.getQuantityString(
            R.plurals.yir_trips_count,
            summary.tripCount,
            YearInReviewFormatters.fmtInt(summary.tripCount.toLong()),
        )

        if (showHybridMetrics) {
            val (leftVal, leftSub) = if (summary.evKmShare >= DMI_HIGH_EV_SHARE) {
                lc.getString(
                    R.string.yir_value_hybrid_cons,
                    YearInReviewFormatters.fmt1(summary.hybridKwhPer100, useComma),
                    YearInReviewFormatters.fmt1(summary.hybridLitersPer100, useComma),
                ) to lc.getString(R.string.yir_hero_dmi_combined_sub)
            } else {
                lc.getString(
                    R.string.yir_value_fuel_liters,
                    YearInReviewFormatters.fmtInt(summary.totalFuelLiters.roundToLong()),
                ) to lc.getString(R.string.yir_label_fuel_year)
            }
            return MiddleSlots(leftVal, leftSub, kmValue, tripsSub)
        }

        val (rightVal, rightSub) = when (summary.middleRightMetric) {
            MiddleRightMetric.AC_SHARE ->
                lc.getString(R.string.yir_value_ac_share, (summary.acShare * 100.0).roundToInt()) to
                    lc.getString(R.string.yir_label_ac_share)
            MiddleRightMetric.DC_SHARE ->
                lc.getString(R.string.yir_value_dc_share, (summary.dcShare * 100.0).roundToInt()) to
                    lc.getString(R.string.yir_label_dc_share)
            MiddleRightMetric.PEAK_HOUR ->
                YearInReviewFormatters.formatHour(summary.peakHour ?: 0) to
                    lc.getString(R.string.yir_label_peak_hour)
            MiddleRightMetric.DRIVE_HOURS ->
                lc.getString(
                    R.string.yir_value_hours,
                    YearInReviewFormatters.fmtInt(summary.totalDurationHours.roundToLong()),
                ) to lc.getString(R.string.yir_label_behind_wheel)
        }
        return MiddleSlots(kmValue, tripsSub, rightVal, rightSub)
    }

    private fun buildBottomSlots(lc: Context, summary: YearInReviewSummary, useComma: Boolean): BottomSlots {
        val showHybridMetrics = summary.isHybrid && summary.hasHybridSplitData
        val col1Value = lc.resources.getQuantityString(
            R.plurals.yir_days_count,
            summary.activeDays,
            YearInReviewFormatters.fmtInt(summary.activeDays.toLong()),
        )
        val col1Label = lc.getString(R.string.yir_label_active_days)

        val (col2Value, col2Label) = if (showHybridMetrics && summary.evKmShare >= DMI_HIGH_EV_SHARE) {
            lc.getString(
                R.string.yir_value_fuel_liters,
                YearInReviewFormatters.fmtInt(summary.totalFuelLiters.roundToLong()),
            ) to lc.getString(R.string.yir_label_fuel_year)
        } else {
            lc.getString(
                R.string.yir_value_hours,
                YearInReviewFormatters.fmtInt(summary.totalDurationHours.roundToLong()),
            ) to lc.getString(R.string.yir_label_on_the_road)
        }

        val bonus = resolveBonusSlot(lc, summary, useComma)
        return BottomSlots(
            col1Value = col1Value,
            col1Label = col1Label,
            col2Value = col2Value,
            col2Label = col2Label,
            col3Value = bonus.first,
            col3Label = bonus.second,
            col3IsGoldSoh = bonus.third,
        )
    }

    private fun resolveBonusSlot(
        lc: Context,
        summary: YearInReviewSummary,
        useComma: Boolean,
    ): Triple<String, String, Boolean> {
        val soh = summary.qualifiedSoh
        val cost = summary.costPer100Km
        return when {
            summary.bonusMetric == BonusMetricKind.HIGH_SOH && soh != null -> Triple(
                lc.getString(R.string.yir_value_soh, soh.roundToInt()),
                lc.getString(R.string.yir_label_soh_like_new),
                true,
            )
            summary.bonusMetric == BonusMetricKind.COST_PER_100 && cost != null -> Triple(
                YearInReviewCalculator.formatCompactCost(cost, summary.currencySymbol, useComma = useComma),
                lc.getString(R.string.yir_label_cost_per_100),
                false,
            )
            summary.bonusMetric == BonusMetricKind.FULL_CYCLES -> {
                val cyclesRounded = summary.fullCycles.roundToLong().coerceAtLeast(0L)
                Triple(
                    lc.resources.getQuantityString(
                        R.plurals.yir_cycles_count,
                        cyclesRounded.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        YearInReviewFormatters.fmtInt(cyclesRounded),
                    ),
                    lc.getString(R.string.yir_label_battery),
                    false,
                )
            }
            else -> Triple(
                lc.getString(R.string.yir_value_total_kwh, YearInReviewFormatters.fmtInt(summary.totalKwh.roundToLong())),
                lc.getString(R.string.yir_label_total_energy),
                false,
            )
        }
    }
}

private object YearInReviewFactFormatter {
    fun format(lc: Context, fact: YearFact, locale: Locale, useComma: Boolean): String = when (fact) {
        is YearFact.DriveHoursDays -> lc.resources.getQuantityString(
            R.plurals.yir_fact_drive_hours_days,
            fact.hours,
            fact.hours,
            fact.days,
        )
        is YearFact.IdleClimate -> lc.resources.getQuantityString(
            R.plurals.yir_fact_idle_climate,
            fact.hours,
            fact.hours,
        )
        is YearFact.CostPer100 -> lc.getString(
            R.string.yir_fact_cost_per_100,
            YearInReviewCalculator.formatCompactCost(fact.costPer100Km, fact.currencySymbol, useComma = useComma),
        )
        YearFact.NightHomeCharging -> lc.getString(R.string.yir_fact_night_home)
        is YearFact.PeakDcPower -> lc.getString(R.string.yir_fact_peak_dc, fact.maxKw)
        is YearFact.LongestTrip -> lc.getString(
            R.string.yir_fact_longest_trip,
            YearInReviewFormatters.fmtInt(fact.km.toLong()),
        )
        is YearFact.PeakHour -> lc.getString(R.string.yir_fact_peak_hour, YearInReviewFormatters.formatHour(fact.hour))
        is YearFact.TopWeekday -> lc.getString(R.string.yir_fact_top_weekday, fullWeekday(fact.dayOfWeek, locale))
        is YearFact.TopMonth -> lc.getString(
            R.string.yir_fact_top_month,
            fullMonth(fact.month, locale),
            YearInReviewFormatters.fmtInt(fact.km.toLong()),
        )
        is YearFact.DayStreak -> lc.getString(R.string.yir_fact_day_streak, fact.days)
        is YearFact.HighSohCycles -> lc.getString(R.string.yir_fact_high_soh_cycles, fact.cycles, fact.sohPercent)
        is YearFact.ZeroFuelStreak -> lc.getString(R.string.yir_fact_zero_fuel_streak, fact.trips)
        is YearFact.ActiveRules -> lc.getString(R.string.yir_fact_active_rules, fact.count)
    }

    private fun fullWeekday(day: DayOfWeek, locale: Locale): String =
        day.getDisplayName(TextStyle.FULL_STANDALONE, locale).replaceFirstChar { it.titlecase(locale) }

    private fun fullMonth(month: Month, locale: Locale): String =
        month.getDisplayName(TextStyle.FULL_STANDALONE, locale).replaceFirstChar { it.titlecase(locale) }
}

private object YearInReviewFormatters {
    fun fmt1(value: Double, useComma: Boolean): String {
        val raw = String.format(Locale.US, "%.1f", value)
        return if (useComma) raw.replace('.', ',') else raw
    }

    fun fmtInt(value: Long): String {
        val raw = value.toString()
        val sign = if (raw.startsWith("-")) "-" else ""
        val digits = raw.removePrefix("-")
        if (digits.length <= 3) return raw
        return sign + buildString(digits.length + digits.length / 3) {
            for (i in digits.indices) {
                if (i > 0 && (digits.length - i) % 3 == 0) append(' ')
                append(digits[i])
            }
        }
    }

    fun formatHour(hour: Int): String = String.format(Locale.US, "%02d:00", hour.coerceIn(0, 23))
}

private data class HeroSlot(
    val primaryValue: String,
    val primaryUnit: String,
    val subtitle: String,
    val recordBadge: String?,
    val evProgressFraction: Float?,
    val evBarLeft: String?,
    val evBarRight: String?,
)

private data class MiddleSlots(
    val leftValue: String,
    val leftSubtitle: String,
    val rightValue: String,
    val rightSubtitle: String,
)

private data class BottomSlots(
    val col1Value: String,
    val col1Label: String,
    val col2Value: String,
    val col2Label: String,
    val col3Value: String,
    val col3Label: String,
    val col3IsGoldSoh: Boolean,
)
