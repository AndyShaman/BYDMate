package com.bydmate.app.agent

import android.content.Context
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.voice.VoiceGate
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 2 + Wave 5B + Wave 6A: the static prefix the model re-reads on every turn. Tool schemas stay compact
 * (<= 15 KB), vehicle_control uses structured properties without dumping 124 ids, create_automation
 * stays lazy behind get_automation_builder_guide, and schemas never mutate when rules change.
 */
class AgentSchemaPrefixTest {

    private val gate = mockk<VoiceGate>()
    private val battery = mockk<BatteryStateRepository>()
    private val range = mockk<RangeCalculator>()
    private val tripDao = mockk<TripDao>()
    private val chargeDao = mockk<ChargeDao>()
    private val dispatcher = mockk<ActionDispatcher>(relaxed = true)
    private val ruleDao = mockk<RuleDao>()
    private val engine = mockk<AutomationEngine>()
    private val places = mockk<PlaceRepository>()
    private val weather = mockk<WeatherClient>()
    private val exa = mockk<ExaSearchClient>()
    private val openRouterClient = mockk<OpenRouterClient>()
    private val settingsRepository = mockk<SettingsRepository>()
    private val context = mockk<Context>(relaxed = true)

    private fun tools() = agentTools(
        gate = gate,
        batteryStateRepository = battery,
        rangeCalculator = range,
        tripDao = tripDao,
        chargeDao = chargeDao,
        actionDispatcher = dispatcher,
        ruleDao = ruleDao,
        automationEngine = engine,
        placeRepository = places,
        weatherClient = weather,
        exaSearchClient = exa,
        openRouterClient = openRouterClient,
        settingsRepository = settingsRepository,
        context = context,
    ).also { it.ruleWatchScope = CoroutineScope(Dispatchers.Unconfined) }

    private fun function(schemas: JSONArray, name: String): JSONObject? =
        (0 until schemas.length()).map { schemas.getJSONObject(it).getJSONObject("function") }
            .firstOrNull { it.getString("name") == name }

    @Test fun command_catalog_is_serialized_once() = runTest {
        coEvery { ruleDao.getEnabled() } returns emptyList()
        every { ruleDao.getAll() } returns MutableStateFlow(emptyList())
        coEvery { settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "") } returns "exa-key"
        val t = tools()
        val schemas = t.schemas()
        assertTrue("schemas len ${schemas.toString().length} > 15000", schemas.toString().length <= 15_000)

        val vc = function(schemas, "vehicle_control")!!
        val vcProps = vc.getJSONObject("parameters").getJSONObject("properties")
        assertFalse("vehicle_control must not dump idsDoc()", vc.getString("description").contains("windows_open_all"))
        assertFalse(vcProps.optJSONObject("command")?.has("enum") == true)
        listOf("device", "target", "action", "value").forEach { prop ->
            assertTrue("vehicle_control missing structured property $prop", vcProps.has(prop))
        }

        val createAuto = function(schemas, "create_automation")!!
        assertTrue("create_automation len ${createAuto.toString().length} >= 1200", createAuto.toString().length < 1_200)
        val triggerParam = createAuto.getJSONObject("parameters").getJSONObject("properties")
            .optJSONObject("trigger")?.optJSONObject("properties")?.optJSONObject("param")
        assertFalse("create_automation must not dump 49-trigger enum", triggerParam?.has("enum") == true)
        assertNotNull(function(schemas, "get_automation_builder_guide"))
        assertNull(function(t.schemas(includeAutomationTools = false), "get_automation_builder_guide"))
    }

    @Test fun schemas_are_byte_stable_until_a_rule_changes() = runTest {
        val rules = MutableStateFlow(listOf(
            RuleEntity(id = 1, name = "Ночной режим", triggers = "[]", actions = "[]"),
        ))
        coEvery { ruleDao.getEnabled() } returns rules.value
        every { ruleDao.getAll() } returns rules
        coEvery { settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "") } returns "exa-key"

        val t = tools()
        val first = t.schemas().toString()
        yield()
        assertEquals("two turns must send the exact same prefix", first, t.schemas().toString())

        rules.value = rules.value + RuleEntity(id = 2, name = "Прогрев", triggers = "[]", actions = "[]")
        yield()
        val third = t.schemas().toString()
        assertEquals("adding a rule must leave schemas byte-identical", first, third)
        assertFalse(third.contains("Прогрев"))
        assertFalse(third.contains("Ночной режим"))
    }

    @Test fun disabled_rules_stay_out_of_the_enum() = runTest {
        val rules = MutableStateFlow(listOf(
            RuleEntity(id = 1, name = "Включено", triggers = "[]", actions = "[]", enabled = true),
            RuleEntity(id = 2, name = "Выключено", triggers = "[]", actions = "[]", enabled = false),
        ))
        coEvery { ruleDao.getEnabled() } returns rules.value.filter { it.enabled }
        every { ruleDao.getAll() } returns rules
        coEvery { settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "") } returns "exa-key"

        val t = tools()
        val initial = t.schemas().toString()
        yield()
        val nameProp = function(t.schemas(), "run_automation")!!
            .getJSONObject("parameters").getJSONObject("properties").getJSONObject("name")
        assertFalse("run_automation name must not carry dynamic enum", nameProp.has("enum"))

        rules.value = rules.value.map { it.copy(enabled = !it.enabled) }
        yield()
        assertEquals("toggling rules must keep schemas byte-identical", initial, t.schemas().toString())
    }
}
