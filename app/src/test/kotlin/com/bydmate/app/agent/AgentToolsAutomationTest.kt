package com.bydmate.app.agent

import android.content.Context
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.RuleConstraints
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.automation.WaitConditionAction
import com.bydmate.app.data.automation.WaitConditionSpec
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.voice.VoiceGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolsAutomationTest {

    private val gate = mockk<VoiceGate>()
    private val battery = mockk<BatteryStateRepository>()
    private val range = mockk<RangeCalculator>()
    private val tripDao = mockk<TripDao>()
    private val chargeDao = mockk<ChargeDao>()
    private val dispatcher = mockk<ActionDispatcher>()
    private val ruleDao = mockk<RuleDao> { coEvery { getCount() } returns 0 }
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
    )

    private fun call(name: String, args: String) = AgentToolCall("1", name, args)

    private fun rule(
        id: Long,
        name: String,
        enabled: Boolean,
        triggerDisplay: String = "SOC < 20%",
        actionDisplay: String = "Закрыть окна",
    ) = RuleEntity(
        id = id,
        name = name,
        enabled = enabled,
        triggers = TriggerDef.listToJson(listOf(
            TriggerDef(param = "soc", chineseName = "电量", operator = "<", value = "20",
                displayName = triggerDisplay))),
        actions = ActionDef.listToJson(listOf(
            ActionDef(command = "windows_close_all", displayName = actionDisplay))),
    )

    // --- list_automations ---

    @Test fun list_automations_empty() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val out = JSONObject(tools().execute(call("list_automations", "{}")))
        assertEquals(0, out.getJSONArray("automations").length())
    }

    @Test fun list_automations_includes_disabled_with_display_names() = runTest {
        coEvery { ruleDao.getAllList() } returns listOf(
            rule(1, "Ночной режим", enabled = true),
            rule(2, "Выключено", enabled = false),
        )
        val out = JSONObject(tools().execute(call("list_automations", "{}")))
        val arr = out.getJSONArray("automations")
        assertEquals(2, arr.length())
        val first = arr.getJSONObject(0)
        assertEquals("Ночной режим", first.getString("name"))
        assertTrue(first.getBoolean("enabled"))
        assertEquals("SOC < 20%", first.getString("triggers"))
        assertEquals("Закрыть окна", first.getString("actions"))
        val second = arr.getJSONObject(1)
        assertEquals("Выключено", second.getString("name"))
        assertTrue(!second.getBoolean("enabled"))
    }

    // --- set_automation_enabled ---

    @Test fun set_automation_enabled_true_matches_case_insensitive() = runTest {
        coEvery { ruleDao.getAllList() } returns listOf(rule(5, "Проветрить", enabled = false))
        coEvery { ruleDao.setEnabled(5, true) } returns Unit
        val out = JSONObject(tools().execute(
            call("set_automation_enabled", """{"name":"проветрить","enabled":true}""")))
        assertTrue(out.getBoolean("ok"))
        assertEquals("проветрить", out.getString("name"))
        assertTrue(out.getBoolean("enabled"))
        coVerify { ruleDao.setEnabled(5, true) }
    }

    @Test fun set_automation_enabled_false() = runTest {
        coEvery { ruleDao.getAllList() } returns listOf(rule(6, "Фрунк", enabled = true))
        coEvery { ruleDao.setEnabled(6, false) } returns Unit
        val out = JSONObject(tools().execute(
            call("set_automation_enabled", """{"name":"Фрунк","enabled":false}""")))
        assertTrue(out.getBoolean("ok"))
        assertTrue(!out.getBoolean("enabled"))
        coVerify { ruleDao.setEnabled(6, false) }
    }

    @Test fun set_automation_enabled_not_found() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val out = JSONObject(tools().execute(
            call("set_automation_enabled", """{"name":"нет такой","enabled":true}""")))
        assertTrue(out.has("error"))
        coVerify(exactly = 0) { ruleDao.setEnabled(any(), any()) }
    }

    @Test fun set_automation_enabled_duplicate_name_reports_error() = runTest {
        coEvery { ruleDao.getAllList() } returns listOf(
            rule(1, "Дубль", enabled = true),
            rule(2, "дубль", enabled = false),
        )
        val out = JSONObject(tools().execute(
            call("set_automation_enabled", """{"name":"Дубль","enabled":true}""")))
        assertTrue(out.has("error"))
        coVerify(exactly = 0) { ruleDao.setEnabled(any(), any()) }
    }

    private fun unresolvedPlaceTrigger() = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = "",
        displayName = "В месте «Дача»",
        kind = "place_enter",
        placeId = null,
        placeName = "Дача",
    )

    @Test fun set_automation_enabled_true_refuses_incomplete_rule() = runTest {
        val waitAction = ActionDef(
            command = WaitConditionAction.KIND,
            displayName = "wait",
            kind = WaitConditionAction.KIND,
            payload = WaitConditionSpec(
                condition = unresolvedPlaceTrigger(),
                timeoutSeconds = 30,
                onTimeout = WaitConditionAction.ON_TIMEOUT_CONTINUE,
            ).toJson(),
        )
        val incompleteRules = listOf(
            rule(11, "Без места", enabled = false).copy(
                constraints = TriggerDef.listToJson(listOf(unresolvedPlaceTrigger())),
            ),
            rule(12, "Ожидание без места", enabled = false).copy(
                actions = ActionDef.listToJson(listOf(waitAction)),
            ),
            rule(13, "BT без устройства", enabled = false).copy(
                triggers = TriggerDef.listToJson(listOf(
                    TriggerDef(
                        param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE,
                        chineseName = "",
                        operator = "==",
                        value = "",
                        displayName = "Bluetooth",
                        kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
                    ),
                )),
            ),
            rule(14, "Битые условия", enabled = false).copy(constraints = "{corrupt"),
        )
        assertTrue(RuleConstraints.canEnable(rule(15, "Полное", enabled = false)))
        coEvery { ruleDao.setEnabled(any(), true) } returns Unit
        for (incomplete in incompleteRules) {
            assertFalse(incomplete.name, RuleConstraints.canEnable(incomplete))
            coEvery { ruleDao.getAllList() } returns listOf(incomplete)
            val out = JSONObject(tools().execute(
                call("set_automation_enabled", """{"name":"${incomplete.name}","enabled":true}""")))
            assertTrue("${incomplete.name}: $out", out.optString("error").isNotBlank())
            assertFalse("${incomplete.name}: $out", out.optBoolean("ok", false))
            coVerify(exactly = 0) { ruleDao.setEnabled(incomplete.id, true) }
        }
    }

    @Test fun set_automation_enabled_false_allows_incomplete_rule() = runTest {
        val incomplete = rule(16, "Без места вкл", enabled = true).copy(
            constraints = TriggerDef.listToJson(listOf(unresolvedPlaceTrigger())),
        )
        assertFalse(RuleConstraints.canEnable(incomplete))
        coEvery { ruleDao.getAllList() } returns listOf(incomplete)
        coEvery { ruleDao.setEnabled(incomplete.id, false) } returns Unit
        val out = JSONObject(tools().execute(
            call("set_automation_enabled", """{"name":"${incomplete.name}","enabled":false}""")))
        assertTrue(out.getBoolean("ok"))
        assertFalse(out.getBoolean("enabled"))
        coVerify(exactly = 1) { ruleDao.setEnabled(incomplete.id, false) }
    }

    // --- exception safety + strict arg parsing (fix wave) ---

    @Test fun list_automations_dao_failure_returns_error_not_exception() = runTest {
        coEvery { ruleDao.getAllList() } throws RuntimeException("db locked")
        val out = JSONObject(tools().execute(call("list_automations", "{}")))
        assertTrue(out.has("error"))
    }

    @Test fun set_automation_enabled_dao_failure_returns_error_not_exception() = runTest {
        coEvery { ruleDao.getAllList() } throws RuntimeException("db locked")
        val out = JSONObject(tools().execute(
            call("set_automation_enabled", """{"name":"Фрунк","enabled":true}""")))
        assertTrue(out.has("error"))
    }

    @Test fun set_automation_enabled_missing_enabled_key_reports_error() = runTest {
        coEvery { ruleDao.getAllList() } returns listOf(rule(6, "Фрунк", enabled = true))
        val out = JSONObject(tools().execute(
            call("set_automation_enabled", """{"name":"Фрунк"}""")))
        assertEquals("не указано значение enabled", out.getString("error"))
        coVerify(exactly = 0) { ruleDao.setEnabled(any(), any()) }
    }

    @Test fun set_automation_enabled_string_true_works() = runTest {
        coEvery { ruleDao.getAllList() } returns listOf(rule(6, "Фрунк", enabled = false))
        coEvery { ruleDao.setEnabled(6, true) } returns Unit
        val out = JSONObject(tools().execute(
            call("set_automation_enabled", """{"name":"Фрунк","enabled":"true"}""")))
        assertTrue(out.getBoolean("ok"))
        assertTrue(out.getBoolean("enabled"))
        coVerify { ruleDao.setEnabled(6, true) }
    }

    @Test fun set_automation_enabled_empty_name_reports_russian_error() = runTest {
        val out = JSONObject(tools().execute(
            call("set_automation_enabled", """{"name":"","enabled":true}""")))
        assertEquals("не указано имя", out.getString("error"))
        coVerify(exactly = 0) { ruleDao.setEnabled(any(), any()) }
    }

    // --- create_automation ---

    private fun createArgs(
        name: String = "Ночной свет",
        trigger: String = """{"kind":"param","param":"SOC","operator":"<","value":"20"}""",
        actions: String = """[{"kind":"param","command_id":"windows_close_all"}]""",
        cooldown: String = "",
    ) = """{"name":"$name","trigger":$trigger,"actions":$actions$cooldown}"""

    @Test fun create_automation_happy_path_param_trigger_and_action() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        val out = JSONObject(tools().execute(call("create_automation", createArgs())))

        assertTrue(out.getBoolean("ok"))
        assertEquals("Ночной свет", out.getString("name"))
        assertTrue(out.getString("hint").contains("Ночной свет"))

        val saved = slot.captured
        assertEquals("Ночной свет", saved.name)
        assertTrue(saved.enabled)
        assertEquals(60, saved.cooldownSeconds)
        val triggers = TriggerDef.listFromJson(saved.triggers)
        assertEquals(1, triggers.size)
        assertEquals("SOC", triggers[0].param)
        assertEquals("<", triggers[0].operator)
        assertEquals("20", triggers[0].value)
        val actions = ActionDef.listFromJson(saved.actions)
        assertEquals(1, actions.size)
        assertEquals("车窗关闭", actions[0].command)
        assertEquals("param", actions[0].kind)
    }

    // Wave 4: the model reads this line back so the driver hears what was actually created.
    @Test fun create_automation_returns_a_spoken_summary_of_the_rule() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        coEvery { ruleDao.insert(any()) } returns 1L

        val out = JSONObject(tools().execute(call("create_automation", createArgs())))

        val summary = out.getString("rule")
        assertTrue(summary, summary.contains("Ночной свет"))
        assertTrue(summary, summary.contains("SOC"))
        assertTrue(summary, summary.contains("20"))
        assertTrue(summary, summary.contains("окна", ignoreCase = true))
    }

    @Test fun create_automation_accepts_go_home_and_youtube_actions() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        val out = JSONObject(tools().execute(call("create_automation", createArgs(
            actions = """[{"kind":"go_home"},{"kind":"youtube","query":"джаз"}]"""))))

        assertTrue(out.toString(), out.getBoolean("ok"))
        val actions = ActionDef.listFromJson(slot.captured.actions)
        assertEquals("go_home", actions[0].kind)
        assertEquals("youtube", actions[1].kind)
        val payload = JSONObject(actions[1].payload!!)
        assertEquals("джаз", payload.getString("query"))
        assertEquals("play", payload.getString("mode"))
    }

    @Test fun create_automation_accepts_go_back() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        val out = JSONObject(tools().execute(call("create_automation", createArgs(
            actions = """[{"kind":"go_back"}]"""))))

        assertTrue(out.toString(), out.getBoolean("ok"))
        assertEquals("go_back", ActionDef.listFromJson(slot.captured.actions)[0].kind)
    }

    @Test fun create_automation_place_trigger_found_sets_place_id_and_name() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        coEvery { places.getAllSnapshot() } returns listOf(PlaceEntity(id = 3, name = "Дом", lat = 55.0, lon = 37.0))
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        val out = JSONObject(tools().execute(call("create_automation", createArgs(
            trigger = """{"kind":"place_enter","place_name":"дом"}"""))))

        assertTrue(out.getBoolean("ok"))
        val trigger = TriggerDef.listFromJson(slot.captured.triggers).first()
        assertEquals(3L, trigger.placeId)
        assertEquals("Дом", trigger.placeName)
        assertEquals("place_enter", trigger.kind)
    }

    @Test fun create_automation_cooldown_is_coerced_to_minimum_1() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation", createArgs(cooldown = ""","cooldown_seconds":0""")))

        assertEquals(1, slot.captured.cooldownSeconds)
    }

    @Test fun create_automation_cooldown_below_old_minimum_is_kept() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation", createArgs(cooldown = ""","cooldown_seconds":10""")))

        assertEquals(10, slot.captured.cooldownSeconds)
    }

    // --- create_automation: refused input, an error and no insert ---

    private class RefusedCase(
        val label: String,
        val args: String,
        val existing: List<RuleEntity> = emptyList(),
        val apps: List<Pair<String, String>>? = null,
        val errorEquals: String? = null,
        val errorContains: String? = null,
    )

    private val voiceTrigger = TriggerDef(param = "Voice", chineseName = "语音", operator = "==",
        value = "тёплый приём", displayName = "тёплый приём", kind = "voice")

    private val refusedCases by lazy {
        listOf(
            RefusedCase("youtube without a query",
                createArgs(actions = """[{"kind":"youtube"}]"""), errorContains = "YouTube"),
            RefusedCase("place trigger not found",
                createArgs(trigger = """{"kind":"place_exit","place_name":"Дача"}"""),
                errorEquals = "место не найдено: Дача"),
            // "button_press" became a real kind, so pin the else-branch with a genuinely unknown kind.
            RefusedCase("invalid trigger kind",
                createArgs(trigger = """{"kind":"foo"}"""), errorContains = "недопустимый тип триггера"),
            RefusedCase("duplicate name",
                createArgs(name = "Ночной свет"),
                existing = listOf(rule(1, "ночной свет", enabled = true))),
            RefusedCase("cap of 50 rules reached", createArgs(),
                existing = List(50) { rule(it.toLong(), "r$it", enabled = true) }),
            RefusedCase("invalid phone",
                createArgs(actions = """[{"kind":"call","phone":"123"}]""")),
            RefusedCase("invalid url",
                createArgs(actions = """[{"kind":"url","url":"example.com"}]""")),
            RefusedCase("media_volume garbage",
                createArgs(actions = """[{"kind":"media_volume","op":"loud"}]"""),
                errorEquals = "не указан уровень громкости (действие 1)"),
            RefusedCase("delay without ms",
                createArgs(actions = """[{"kind":"delay"}]"""),
                errorEquals = "не указана длительность паузы (мс, 0..86400000)"),
            RefusedCase("navigate missing lon",
                createArgs(actions = """[{"kind":"navigate","lat":55.7}]"""),
                errorEquals = "не указаны координаты lat/lon"),
            RefusedCase("yandex_music without mode",
                createArgs(actions = """[{"kind":"yandex_music"}]"""),
                errorEquals = "не указан режим Я.Музыки"),
            RefusedCase("sentry without on",
                createArgs(actions = """[{"kind":"sentry"}]"""),
                errorEquals = "не указано состояние охранного режима"),
            RefusedCase("voice trigger with empty phrase",
                createArgs(trigger = """{"kind":"voice","phrase":"  "}""")),
            RefusedCase("voice trigger taken by another rule",
                createArgs(trigger = """{"kind":"voice","phrase":"Тёплый приём!"}"""),
                existing = listOf(rule(id = 7L, name = "Voice rule", enabled = true).copy(
                    triggers = TriggerDef.listToJson(listOf(voiceTrigger)))),
                errorContains = "уже использ"),
            RefusedCase("button_press with button 0",
                createArgs(trigger = """{"kind":"button_press","button":0}""")),
            RefusedCase("button_press with button 5",
                createArgs(trigger = """{"kind":"button_press","button":5}""")),
            RefusedCase("button_press without a button",
                createArgs(trigger = """{"kind":"button_press"}""")),
            RefusedCase("app_launch with an unknown app",
                createArgs(actions = """[{"kind":"app_launch","app":"тетрис"}]"""),
                apps = listOf("Шахматы" to "com.example.chess"), errorContains = "не найдено"),
            RefusedCase("app_launch without app field",
                createArgs(actions = """[{"kind":"app_launch"}]""")),
            RefusedCase("time_range with invalid weekdays",
                createArgs(trigger = """{"kind":"time_range","value":"08:00-10:00","weekdays":[0,8]}""")),
            RefusedCase("cluster_projection missing on",
                createArgs(actions = """[{"kind":"cluster_projection"}]""")),
            RefusedCase("hotspot missing on",
                createArgs(actions = """[{"kind":"hotspot"}]""")),
            RefusedCase("speak with empty text",
                createArgs(actions = """[{"kind":"speak","text":""}]""")),
            RefusedCase("agent_query with empty prompt",
                createArgs(actions = """[{"kind":"agent_query","prompt":""}]""")),
    )
    }

    @Test fun `create_automation refuses invalid input with an error and no insert`() = runTest {
        for (c in refusedCases) {
            coEvery { ruleDao.getAllList() } returns c.existing
            coEvery { places.getAllSnapshot() } returns emptyList()
            val t = tools()
            c.apps?.let { apps -> t.launcherAppsProvider = { apps } }

            val out = JSONObject(t.execute(call("create_automation", c.args)))

            assertTrue("case: ${c.label}: $out", out.has("error"))
            c.errorEquals?.let { assertEquals("case: ${c.label}", it, out.getString("error")) }
            c.errorContains?.let {
                assertTrue("case: ${c.label}: $out", out.getString("error").contains(it))
            }
            coVerify(exactly = 0) { ruleDao.insert(any()) }
        }
    }

    // --- create_automation: payload contract fix wave ---

    @Test fun create_automation_call_action_sets_auto_dial() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation", createArgs(
            actions = """[{"kind":"call","phone":"+79161234567"}]""")))

        val action = ActionDef.listFromJson(slot.captured.actions).first()
        assertTrue(JSONObject(action.payload!!).getBoolean("autoDial"))
    }

    @Test fun create_automation_media_volume_mute_is_accepted() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        coEvery { ruleDao.insert(any()) } returns 1L

        val out = JSONObject(tools().execute(call("create_automation", createArgs(
            actions = """[{"kind":"media_volume","op":"mute"}]"""))))

        assertTrue(out.getBoolean("ok"))
    }

    @Test fun create_automation_media_volume_relative_step_is_accepted() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        coEvery { ruleDao.insert(any()) } returns 1L

        val out = JSONObject(tools().execute(call("create_automation", createArgs(
            actions = """[{"kind":"media_volume","op":"-2"}]"""))))

        assertTrue(out.getBoolean("ok"))
    }

    // --- create_automation: voice and button_press triggers ---

    @Test fun `create with voice trigger saves phrase`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val out = JSONObject(tools().execute(call("create_automation",
            createArgs(trigger = """{"kind":"voice","phrase":"тёплый приём"}"""))))
        assertTrue(out.getBoolean("ok"))
        val t = TriggerDef.listFromJson(saved.captured.triggers).single()
        assertEquals("voice", t.kind)
        assertEquals("Voice", t.param)
        assertEquals("тёплый приём", t.value)
        assertEquals("тёплый приём", t.displayName)
    }

    // Automations resolve before built-in commands, so a built-in phrase is taken over, not refused.
    @Test fun `voice trigger with a builtin command phrase is accepted`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        coEvery { ruleDao.insert(any()) } returns 1L
        val out = JSONObject(tools().execute(call("create_automation",
            createArgs(trigger = """{"kind":"voice","phrase":"открой окна"}"""))))
        assertTrue(out.toString(), out.getBoolean("ok"))
    }

    @Test fun `create with button press trigger saves button number`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val out = JSONObject(tools().execute(call("create_automation",
            createArgs(trigger = """{"kind":"button_press","button":2}"""))))
        assertTrue(out.getBoolean("ok"))
        val t = TriggerDef.listFromJson(saved.captured.triggers).single()
        assertEquals("button_press", t.kind)
        assertEquals("button", t.param)
        assertEquals("2", t.value)
    }

    // --- create_automation: app_launch action and time_range weekdays ---

    @Test fun `create with app_launch action resolves app by label`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val t = tools()
        t.launcherAppsProvider = { listOf("Шахматы" to "com.example.chess", "Радио" to "com.example.radio") }
        val out = JSONObject(t.execute(call("create_automation",
            createArgs(actions = """[{"kind":"app_launch","app":"шахматы"}]"""))))
        assertTrue(out.getBoolean("ok"))
        val a = ActionDef.listFromJson(saved.captured.actions).single()
        assertEquals("app_launch", a.kind)
        val payload = JSONObject(a.payload!!)
        assertEquals("com.example.chess", payload.getString("packageName"))
        assertEquals("Шахматы", payload.getString("appLabel"))
    }

    @Test fun `time_range trigger saves weekdays`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val out = JSONObject(tools().execute(call("create_automation",
            createArgs(trigger = """{"kind":"time_range","value":"08:00-10:00","weekdays":[1,2,3,4,5]}"""))))
        assertTrue(out.getBoolean("ok"))
        val t = TriggerDef.listFromJson(saved.captured.triggers).single()
        val spec = ScheduleSpec.fromJson(t.value)!!
        assertEquals(setOf(1, 2, 3, 4, 5), spec.days)
    }

    @Test fun `time_range trigger without weekdays keeps every-day default`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val out = JSONObject(tools().execute(call("create_automation",
            createArgs(trigger = """{"kind":"time_range","value":"08:00-10:00"}"""))))
        assertTrue(out.getBoolean("ok"))
        val spec = ScheduleSpec.fromJson(TriggerDef.listFromJson(saved.captured.triggers).single().value)!!
        assertTrue(spec.days.isEmpty())
    }

    @Test fun create_automation_notification_action_normalizes_legacy_kind_and_play_sound() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val out = JSONObject(tools().execute(AgentToolCall("1", "create_automation",
            """{"name":"тестзвук","trigger":{"kind":"voice","phrase":"тест"},"actions":[{"kind":"notification_sound","title":"Привет","text":"мир"}],"play_sound":true}""")))
        assertTrue(out.optBoolean("ok"))
        val actions = ActionDef.listFromJson(saved.captured.actions)
        assertEquals("notification", actions[0].kind)
        assertEquals("notification", actions[0].command)
        assertTrue(saved.captured.playSound)
    }

    // --- create_automation: cluster_projection, speak, agent_query ---

    @Test fun create_automation_cluster_projection_on_persists_payload_1() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation",
            createArgs(actions = """[{"kind":"cluster_projection","on":true}]""")))

        val action = ActionDef.listFromJson(slot.captured.actions).first()
        assertEquals("cluster_projection", action.kind)
        assertEquals("1", action.payload)
    }

    @Test fun create_automation_cluster_projection_off_persists_payload_0() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation",
            createArgs(actions = """[{"kind":"cluster_projection","on":false}]""")))

        val action = ActionDef.listFromJson(slot.captured.actions).first()
        assertEquals("cluster_projection", action.kind)
        assertEquals("0", action.payload)
    }

    @Test fun create_automation_hotspot_on_persists_payload_1() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation",
            createArgs(actions = """[{"kind":"hotspot","on":true}]""")))

        val action = ActionDef.listFromJson(slot.captured.actions).first()
        assertEquals("hotspot", action.kind)
        assertEquals("1", action.payload)
    }

    @Test fun create_automation_split_screen_close_and_toggle_persist_kinds_without_payload() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation", createArgs(
            actions = """[{"kind":"split_screen_close"},{"kind":"split_screen_toggle"}]""")))

        val actions = ActionDef.listFromJson(slot.captured.actions)
        assertEquals(listOf("split_screen_close", "split_screen_toggle"), actions.map { it.kind })
        assertEquals(listOf(null, null), actions.map { it.payload })
    }

    @Test fun create_automation_speak_persists_text_in_payload() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation",
            createArgs(actions = """[{"kind":"speak","text":"привет"}]""")))

        val action = ActionDef.listFromJson(slot.captured.actions).first()
        assertEquals("speak", action.kind)
        assertEquals("привет", JSONObject(action.payload!!).getString("text"))
    }

    @Test fun create_automation_agent_query_persists_prompt_in_payload() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation",
            createArgs(actions = """[{"kind":"agent_query","prompt":"какой заряд"}]""")))

        val action = ActionDef.listFromJson(slot.captured.actions).first()
        assertEquals("agent_query", action.kind)
        assertEquals("какой заряд", JSONObject(action.payload!!).getString("prompt"))
    }

    // --- create_automation: П7 confirm-gate dangerous actions ---

    @Test fun create_automation_call_action_sets_confirm_before_execute_true() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation", createArgs(
            actions = """[{"kind":"call","phone":"+79161234567"}]""")))

        assertTrue(slot.captured.confirmBeforeExecute)
    }

    @Test fun create_automation_sentry_off_action_sets_confirm_before_execute_true() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation", createArgs(
            actions = """[{"kind":"sentry","on":false}]""")))

        assertTrue(slot.captured.confirmBeforeExecute)
    }

    @Test fun create_automation_non_dangerous_actions_leave_confirm_before_execute_false() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val slot = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(slot)) } returns 1L

        tools().execute(call("create_automation", createArgs()))

        assertFalse(slot.captured.confirmBeforeExecute)
    }

    @Test fun create_automation_schema_time_of_day_value_has_enum() = runTest {
        coEvery { ruleDao.getEnabled() } returns emptyList()
        coEvery { settingsRepository.getString(SettingsRepository.KEY_EXA_API_KEY, "") } returns "exa-key"

        val arr = tools().schemas()
        var found = false
        for (i in 0 until arr.length()) {
            val fn = arr.getJSONObject(i).getJSONObject("function")
            if (fn.getString("name") == "create_automation") {
                val valueSchema = fn.getJSONObject("parameters").getJSONObject("properties")
                    .getJSONObject("trigger").getJSONObject("properties").getJSONObject("value")
                // Must be a real JSON "enum" array, not just a text description mentioning
                // the values — walk anyOf branches (or the property itself) looking for one.
                val candidates = if (valueSchema.has("anyOf")) {
                    val anyOf = valueSchema.getJSONArray("anyOf")
                    (0 until anyOf.length()).map { anyOf.getJSONObject(it) }
                } else {
                    listOf(valueSchema)
                }
                val enumValues = candidates.firstOrNull { it.has("enum") }
                    ?.getJSONArray("enum")
                    ?.let { e -> (0 until e.length()).map { e.getString(it) } }
                assertEquals(listOf("dawn", "day", "dusk", "night"), enumValues)
                found = true
            }
        }
        assertTrue(found)
    }
}
