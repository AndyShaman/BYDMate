package com.bydmate.app.ui.automation

import androidx.annotation.StringRes
import com.bydmate.app.R
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef

/** One entry of the Templates gallery: a rule to copy into "Your rules", with a one-line description. */
data class TemplateCard(val key: String, val rule: RuleEntity, @StringRes val descriptionRes: Int)

/** Where a template stands against the rules the driver already has. */
sealed interface TemplateStatus {
    data object NotAdded : TemplateStatus
    data object InRulesEnabled : TemplateStatus
    data class InRulesDisabled(val ruleId: Long) : TemplateStatus
}

/** Warm start name: English in every language. */
internal const val WARM_START_NAME = "Warm start"

private val CARD_KEYS = listOf(
    "close_windows_highway" to R.string.auto_tpl_desc_close_windows_highway,
    "winter_start" to R.string.auto_tpl_desc_winter_start,
    "eco_low_soc" to R.string.auto_tpl_desc_eco_low_soc,
    "summer_cooling" to R.string.auto_tpl_desc_summer_cooling,
    "sunshade_driving" to R.string.auto_tpl_desc_sunshade_driving,
    "climate_charging" to R.string.auto_tpl_desc_climate_charging,
    "tg_where_car" to R.string.auto_tpl_desc_tg_where_car,
    "tg_status_start" to R.string.auto_tpl_desc_tg_status_start,
)

private val TEMPLATE_LANGS = listOf("zh", "en", "be", "pl", "pt")

/** Warm start first, then the eight starter and Telegram templates, named in [lang]. */
fun templateCards(lang: String): List<TemplateCard> {
    val starters = starterTemplates(lang)
    return buildList {
        add(TemplateCard("warm_start", warmStartTemplate(), R.string.auto_tpl_desc_warm_start))
        starters.forEachIndexed { i, rule ->
            val (key, res) = CARD_KEYS[i]
            add(TemplateCard(key, rule, res))
        }
    }
}

/**
 * Seat and steering-wheel heating when the car starts and the cabin is cold. Enabled: it is added
 * on purpose from the gallery. The seat action drops at level 0.
 */
fun warmStartTemplate(
    cabinBelowC: Int = 6,
    driverSeatLevel: Int = 3,
    passengerSeat: Boolean = false,
    wheelHeat: Boolean = true,
): RuleEntity {
    val actions = buildList {
        if (driverSeatLevel > 0) {
            add(ActionDef(LevelFamily.SEAT_HEAT_DRIVER.command(driverSeatLevel), "Driver Heat $driverSeatLevel"))
        }
        if (passengerSeat) add(ActionDef(LevelFamily.SEAT_HEAT_PASSENGER.command(3), "Passenger Heat 3"))
        if (wheelHeat) add(ActionDef("方向盘加热", "Steering Wheel Heat On"))
    }
    return RuleEntity(
        name = WARM_START_NAME,
        enabled = true,
        triggerLogic = "AND",
        triggers = TriggerDef.listToJson(listOf(
            TriggerDef("ServiceStart", "服务启动", "==", "true", "BYDMate startup", kind = "service_start"),
            TriggerDef("InsideTemp", "车内温度", "<", "$cabinBelowC", "Cabin Temp < $cabinBelowC°C"),
        )),
        actions = ActionDef.listToJson(actions),
        cooldownSeconds = 600,
        fireOncePerTrip = true,
    )
}

/** The card's name in every app language, so a rule made under another language still matches. */
fun templateNames(card: TemplateCard): Set<String> =
    if (card.key == "warm_start") setOf(WARM_START_NAME)
    else {
        val index = CARD_KEYS.indexOfFirst { it.first == card.key }
        TEMPLATE_LANGS.map { starterTemplates(it)[index].name }.toSet()
    }

/** Exact name match; a renamed rule is not matched. */
fun templateStatus(card: TemplateCard, rules: List<RuleEntity>): TemplateStatus {
    val names = templateNames(card)
    val matches = rules.filter { it.name in names }
    return when {
        matches.isEmpty() -> TemplateStatus.NotAdded
        matches.any { it.enabled } -> TemplateStatus.InRulesEnabled
        else -> TemplateStatus.InRulesDisabled(matches.first().id)
    }
}
