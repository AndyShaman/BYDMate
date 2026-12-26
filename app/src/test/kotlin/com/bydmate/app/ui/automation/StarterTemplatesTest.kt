package com.bydmate.app.ui.automation

import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.vehicle.CommandTranslator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Эко при низком заряде» is back exactly as before its removal in ec94f907 (#253). */
class StarterTemplatesTest {

    @Test fun `eco at low charge is shipped disabled with SOC below 15 and a 300 s cooldown`() {
        val rule = starterTemplates("ru").single { it.name == "Эко при низком заряде" }
        assertFalse(rule.enabled)
        assertEquals("AND", rule.triggerLogic)
        assertEquals(300, rule.cooldownSeconds)
        val trigger = TriggerDef.listFromJson(rule.triggers).single()
        assertEquals("SOC", trigger.param)
        assertEquals("<", trigger.operator)
        assertEquals("15", trigger.value)
        val action = ActionDef.listFromJson(rule.actions).single()
        assertEquals("ECO模式", action.command)
        assertEquals("ECO режим", action.displayName)
        assertTrue(CommandTranslator.resolve(action.command).isNotEmpty())
    }

    @Test fun `winter start and summer cooling wait for the BYDMate start with temperature constraints, only the sunshade for gear D`() {
        for (lang in listOf("ru", "be", "en", "es", "pl", "pt", "zh")) {
            val triggers = starterTemplates(lang).flatMap { TriggerDef.listFromJson(it.triggers) }
            val constraints = starterTemplates(lang).flatMap { TriggerDef.listFromJson(it.constraints) }
            assertTrue(lang, (triggers + constraints).none { it.param == "PowerState" })
        }
        val ru = starterTemplates("ru")
        for (name in listOf("Зимний старт", "Летнее охлаждение")) {
            val start = TriggerDef.listFromJson(ru.single { it.name == name }.triggers).single()
            assertEquals(name, "service_start", start.kind)
            assertEquals(name, "Запуск BYDMate", start.displayName)
        }
        assertEquals("ExtTemp", TriggerDef.listFromJson(ru.single { it.name == "Зимний старт" }.constraints).single().param)
        assertEquals("InsideTemp", TriggerDef.listFromJson(ru.single { it.name == "Летнее охлаждение" }.constraints).single().param)
        val climateCharge = ru.single { it.name == "Климат при зарядке" }
        assertEquals("ChargingStatus", TriggerDef.listFromJson(climateCharge.triggers).single().param)
        assertEquals("ExtTemp", TriggerDef.listFromJson(climateCharge.constraints).single().param)
        val gear = TriggerDef.listFromJson(ru.single { it.name == "Шторка при движении" }.triggers).single()
        assertEquals("Gear", gear.param)
        assertEquals("4", gear.value)
        assertEquals("Передача = D", gear.displayName)
        assertTrue(TRIGGER_PARAMS.none { it.param == "PowerState" })
    }

    @Test fun `wipers at power-off ship disabled, raise the wipers on a power-off with ExtTemp constraint below 0 C`() {
        for (rules in listOf(starterTemplates("ru"), listOf(powerOffWiperTemplate("ru")))) {
            val rule = rules.single { it.name == "Дворники при выключении" }
            assertFalse(rule.enabled)
            assertEquals("AND", rule.triggerLogic)
            val triggers = TriggerDef.listFromJson(rule.triggers)
            assertEquals(1, triggers.size)
            assertEquals(com.bydmate.app.data.automation.PowerOffWiperRule.KIND, triggers[0].kind)
            val constraint = TriggerDef.listFromJson(rule.constraints).single()
            assertEquals("ExtTemp", constraint.param)
            assertEquals("<", constraint.operator)
            assertEquals("0", constraint.value)
            val action = ActionDef.listFromJson(rule.actions).single()
            assertEquals(com.bydmate.app.data.automation.PowerOffWiperRule.ACTION, action.command)
            assertTrue(CommandTranslator.resolve(action.command).isNotEmpty())
        }
    }

    @Test fun `the rule name follows the language`() {
        assertTrue(starterTemplates("en").any { it.name == "ECO at low SOC" })
        assertTrue(starterTemplates("zh").any { it.name == "低电量ECO" })
        assertTrue(starterTemplates("be").any { it.name == "Эко при низком заряде" })
    }

    @Test fun `two Telegram report templates ship disabled with a report action and startup waits for internet`() {
        val rules = telegramReportTemplates("ru")
        assertEquals(listOf("Где машина", "Статус при запуске"), rules.map { it.name })
        val whereActions = ActionDef.listFromJson(rules[0].actions)
        assertFalse(rules[0].enabled)
        assertEquals(1, whereActions.size)
        assertEquals("telegram_report", whereActions[0].kind)
        assertTrue(whereActions[0].payload!!.contains("\"soc\""))

        val startupActions = ActionDef.listFromJson(rules[1].actions)
        assertFalse(rules[1].enabled)
        assertEquals(2, startupActions.size)
        assertEquals(com.bydmate.app.data.automation.WaitConditionAction.KIND, startupActions[0].kind)
        val waitSpec = com.bydmate.app.data.automation.WaitConditionSpec.fromJson(startupActions[0].payload)
        assertTrue(waitSpec != null)
        assertEquals(com.bydmate.app.data.automation.AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED, waitSpec!!.condition.kind)
        assertEquals("1", waitSpec.condition.value)
        assertEquals(30, waitSpec.timeoutSeconds)
        assertEquals(com.bydmate.app.data.automation.WaitConditionAction.ON_TIMEOUT_STOP, waitSpec.onTimeout)
        assertEquals("telegram_report", startupActions[1].kind)
        assertTrue(startupActions[1].payload!!.contains("\"soc\""))

        assertTrue(starterTemplates("ru").map { it.name }.containsAll(listOf("Где машина", "Статус при запуске")))
    }

    @Test fun `the Telegram report templates have their own name in every interface language`() {
        assertEquals(listOf("Дзе машына", "Стан пры запуску"), telegramReportTemplates("be").map { it.name })
        assertEquals(listOf("Gdzie jest samochód", "Stan przy uruchomieniu"), telegramReportTemplates("pl").map { it.name })
        assertEquals(listOf("Onde está o carro", "Status ao iniciar"), telegramReportTemplates("pt").map { it.name })
        assertEquals(listOf("Dónde está el coche", "Estado al iniciar"), telegramReportTemplates("es").map { it.name })
    }

    @Test fun `the Telegram report trigger and action names follow the language too`() {
        for (lang in listOf("ru", "be", "en", "es", "pl", "pt", "zh")) {
            val rules = telegramReportTemplates(lang)
            val gearTrigger = TriggerDef.listFromJson(rules[0].triggers).single()
            val startupTrigger = TriggerDef.listFromJson(rules[1].triggers).single()
            val actionName = ActionDef.listFromJson(rules[0].actions).single().displayName
            assertFalse(lang, gearTrigger.displayName.isBlank())
            assertFalse(lang, startupTrigger.displayName.isBlank())
            assertFalse(lang, actionName.isBlank())
        }
        assertEquals("Перадача = P", TriggerDef.listFromJson(telegramReportTemplates("be").first().triggers).single().displayName)
        assertEquals("Bieg = P", TriggerDef.listFromJson(telegramReportTemplates("pl").first().triggers).single().displayName)
        assertEquals("Marcha = P", TriggerDef.listFromJson(telegramReportTemplates("pt").first().triggers).single().displayName)
        assertEquals("Справаздача ў Telegram", ActionDef.listFromJson(telegramReportTemplates("be").first().actions).single().displayName)
        assertEquals("Raport w Telegramie", ActionDef.listFromJson(telegramReportTemplates("pl").first().actions).single().displayName)
        assertEquals("Relatório no Telegram", ActionDef.listFromJson(telegramReportTemplates("pt").first().actions).single().displayName)
        assertEquals("Informe en Telegram", ActionDef.listFromJson(telegramReportTemplates("es").first().actions).single().displayName)
    }
}
