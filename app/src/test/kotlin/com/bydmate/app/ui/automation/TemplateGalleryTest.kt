package com.bydmate.app.ui.automation

import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.vehicle.CommandTranslator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Templates gallery: the Warm start rule, the nine cards and how a card matches your rules. */
class TemplateGalleryTest {

    @Test fun `warm start has service start and cabin below 6 with seat 3 and wheel heat, fire once per trip`() {
        val rule = warmStartTemplate()
        assertEquals("Warm start", rule.name)
        assertEquals("AND", rule.triggerLogic)
        assertTrue(rule.enabled)
        assertTrue(rule.fireOncePerTrip)
        assertEquals(600, rule.cooldownSeconds)
        val triggers = TriggerDef.listFromJson(rule.triggers)
        assertEquals(2, triggers.size)
        assertEquals("ServiceStart", triggers[0].param)
        assertEquals("service_start", triggers[0].kind)
        assertEquals("InsideTemp", triggers[1].param)
        assertEquals("<", triggers[1].operator)
        assertEquals("6", triggers[1].value)
        val commands = ActionDef.listFromJson(rule.actions).map { it.command }
        assertEquals(listOf("主驾座椅加热3档", "方向盘加热"), commands)
    }

    @Test fun `seat level 0 drops the seat action`() {
        val commands = ActionDef.listFromJson(warmStartTemplate(driverSeatLevel = 0).actions).map { it.command }
        assertEquals(listOf("方向盘加热"), commands)
    }

    @Test fun `passenger seat and wheel switches add and drop their actions`() {
        val rule = warmStartTemplate(cabinBelowC = 9, passengerSeat = true, wheelHeat = false)
        val commands = ActionDef.listFromJson(rule.actions).map { it.command }
        assertEquals(listOf("主驾座椅加热3档", LevelFamily.SEAT_HEAT_PASSENGER.command(3)), commands)
        assertEquals("9", TriggerDef.listFromJson(rule.triggers)[1].value)
    }

    @Test fun `every action command resolves`() {
        for (card in templateCards("en")) {
            for (action in ActionDef.listFromJson(card.rule.actions)) {
                if (action.kind == "telegram_report") continue
                assertTrue("${card.key} ${action.command}", resolves(action.command))
            }
        }
        for (action in ActionDef.listFromJson(warmStartTemplate(passengerSeat = true).actions)) {
            assertTrue(action.command, resolves(action.command))
        }
    }

    // Seat commands go through resolveSeat, every other command through resolve.
    private fun resolves(command: String) =
        CommandTranslator.resolve(command).isNotEmpty() || CommandTranslator.resolveSeat(command) != null

    @Test fun `there are nine cards with a description each`() {
        val cards = templateCards("en")
        assertEquals(
            listOf(
                "warm_start", "close_windows_highway", "winter_start", "eco_low_soc", "summer_cooling",
                "sunshade_driving", "climate_charging", "tg_where_car", "tg_status_start",
            ),
            cards.map { it.key },
        )
        assertTrue(cards.all { it.descriptionRes != 0 })
        assertEquals(9, cards.map { it.descriptionRes }.toSet().size)
    }

    @Test fun `a rule named in any language is in your rules`() {
        for (lang in listOf("zh", "en", "be", "pl", "pt")) {
            val installed = templateCards(lang).map { it.rule.copy(id = 7, enabled = true) }
            for (card in templateCards("en")) {
                assertEquals("$lang ${card.key}", TemplateStatus.InRulesEnabled, templateStatus(card, installed))
            }
        }
    }

    @Test fun `a disabled match offers turn on`() {
        val card = templateCards("en").first { it.key == "eco_low_soc" }
        val disabled = card.rule.copy(id = 42, enabled = false)
        assertEquals(TemplateStatus.InRulesDisabled(42), templateStatus(card, listOf(disabled)))
        assertEquals(TemplateStatus.NotAdded, templateStatus(card, emptyList()))
    }

    @Test fun `a renamed rule is not matched`() {
        val card = templateCards("en").first { it.key == "warm_start" }
        val renamed: RuleEntity = card.rule.copy(id = 3, name = "My morning heat")
        assertEquals(TemplateStatus.NotAdded, templateStatus(card, listOf(renamed)))
        assertNotEquals(emptySet<String>(), templateNames(card))
        assertFalse("My morning heat" in templateNames(card))
    }
}
