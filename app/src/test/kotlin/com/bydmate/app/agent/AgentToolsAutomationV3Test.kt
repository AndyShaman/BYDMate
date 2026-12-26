package com.bydmate.app.agent

import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.data.automation.RuleConstraints
import com.bydmate.app.data.automation.RuleJournal
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.automation.WaitConditionAction
import com.bydmate.app.data.automation.WaitConditionSpec
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.RuleLogEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.repository.PlaceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolsAutomationV3Test {

    private val ruleDao = mockk<RuleDao> { coEvery { getCount() } returns 0 }
    private val places = mockk<PlaceRepository>()

    private fun tools(btDevices: List<PairedBluetoothDevice> = emptyList()) = agentTools(
        ruleDao = ruleDao,
        placeRepository = places,
    ).also {
        it.pairedBtDevicesProvider = { btDevices }
    }

    private fun call(name: String, args: String) = AgentToolCall("1", name, args)

    private fun createArgs(
        name: String = "Правило",
        trigger: String = """{"kind":"service_start"}""",
        actions: String = """[{"kind":"go_home"}]""",
        extra: String = "",
    ) = """{"name":"$name","trigger":$trigger,"actions":$actions$extra}"""

    private fun jsonArrayToStrings(arr: JSONArray): List<String> =
        (0 until arr.length()).map { arr.getString(it) }

    // --- Constraints: logic and spoken summary ---

    @Test
    fun `create_automation persists constraints with OR logic and speaks them in summary`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val constraints = """[{"kind":"param","param":"ExtTemp","operator":"<","value":"0"},""" +
            """{"kind":"internet_connected","online":true}]"""
        val out = JSONObject(tools().execute(call(
            "create_automation",
            createArgs(name = "Мороз", extra = constraintsExtra(constraints, "OR")),
        )))
        assertTrue(out.toString(), out.optBoolean("ok"))
        assertEquals("OR", saved.captured.constraintLogic)
        val parsed = TriggerDef.listFromJson(saved.captured.constraints)
        assertEquals(2, parsed.size)
        assertEquals("param", parsed[0].kind)
        assertEquals("ExtTemp", parsed[0].param)
        assertEquals("<", parsed[0].operator)
        assertEquals("0", parsed[0].value)
        assertEquals(AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED, parsed[1].kind)
        assertEquals("1", parsed[1].value)
        assertTrue(out.getString("rule"), out.getString("rule").contains("только если", ignoreCase = true))
    }

    @Test
    fun `create_automation persists constraints with AND logic by default`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val constraints = """[{"kind":"param","param":"ExtTemp","operator":"<","value":"0"},""" +
            """{"kind":"internet_connected","online":true}]"""
        val out = JSONObject(tools().execute(call(
            "create_automation",
            createArgs(name = "Мороз И", extra = ""","constraints":$constraints"""),
        )))
        assertTrue(out.toString(), out.optBoolean("ok"))
        assertEquals("AND", saved.captured.constraintLogic)
        assertEquals(2, TriggerDef.listFromJson(saved.captured.constraints).size)
        assertTrue(out.getString("rule"), out.getString("rule").contains("только если", ignoreCase = true))
    }

    // --- Constraints: offline internet, place, time_of_day, time_range window ---

    @Test
    fun `create_automation supports offline internet place time_of_day and time_range constraints`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        coEvery { places.getAllSnapshot() } returns listOf(PlaceEntity(id = 42, name = "Дом", lat = 55.0, lon = 37.0))
        val saved = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val constraints = """[""" +
            """{"kind":"internet_connected","online":false},""" +
            """{"kind":"place_enter","place_name":"Дом"},""" +
            """{"kind":"time_of_day","value":"night"},""" +
            """{"kind":"time_range","value":"22:00-07:00","weekdays":[1,2,3,4,5]}""" +
            """]"""
        val out = JSONObject(tools().execute(call(
            "create_automation",
            createArgs(name = "Ночь дома", extra = ""","constraints":$constraints"""),
        )))
        assertTrue(out.toString(), out.optBoolean("ok"))
        val parsed = TriggerDef.listFromJson(saved.captured.constraints)
        assertEquals(4, parsed.size)
        assertEquals("0", parsed[0].value)
        assertEquals(42L, parsed[1].placeId)
        assertEquals("NIGHT", parsed[2].value)
        val schedule = ScheduleSpec.fromJson(parsed[3].value)
        assertNotNull(schedule)
        assertEquals(setOf(1, 2, 3, 4, 5), schedule!!.days)
    }

    @Test
    fun `create_automation rejects exact minute time_range inside constraints`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val constraints = """[{"kind":"time_range","value":"08:00-08:00"}]"""
        val out = JSONObject(tools().execute(call(
            "create_automation",
            createArgs(extra = ""","constraints":$constraints"""),
        )))
        assertTrue(out.toString(), out.has("error"))
        coVerify(exactly = 0) { ruleDao.insert(any()) }
    }

    // --- Bluetooth device resolution without leaking MAC ---

    @Test
    fun `create_automation resolves paired BT device in constraint and trigger without leaking MAC`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = mutableListOf<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val bt = listOf(PairedBluetoothDevice(BT_NAME, BT_MAC))

        val outConstraint = JSONObject(tools(bt).execute(call(
            "create_automation",
            createArgs(
                name = "Без телефона",
                extra = ""","constraints":[{"kind":"bt_disconnected","device_name":"iphone andy"}]""",
            ),
        )))
        val outTrigger = JSONObject(tools(bt).execute(call(
            "create_automation",
            createArgs(
                name = "С телефоном",
                trigger = """{"kind":"bt_connected","device_name":"iPhone Andy"}""",
            ),
        )))
        assertTrue(outConstraint.toString(), outConstraint.optBoolean("ok"))
        assertTrue(outTrigger.toString(), outTrigger.optBoolean("ok"))
        assertBtResolved(
            AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED,
            TriggerDef.listFromJson(saved[0].constraints).single(),
            outConstraint,
        )
        assertBtResolved(
            AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
            TriggerDef.listFromJson(saved[1].triggers).single(),
            outTrigger,
        )
    }

    @Test
    fun `create_automation rejects unknown and ambiguous BT device names without leaking MAC`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val single = listOf(PairedBluetoothDevice(BT_NAME, BT_MAC))
        val dup = listOf(PairedBluetoothDevice(BT_NAME, BT_MAC), PairedBluetoothDevice(BT_NAME, BT_MAC_2))

        val unknownOut = JSONObject(tools(single).execute(call(
            "create_automation",
            createArgs(extra = ""","constraints":[{"kind":"bt_connected","device_name":"Unknown Buds"}]"""),
        )))
        val dupOut = JSONObject(tools(dup).execute(call(
            "create_automation",
            createArgs(trigger = """{"kind":"bt_connected","device_name":"iPhone Andy"}"""),
        )))
        assertTrue(unknownOut.toString(), unknownOut.has("error"))
        assertFalse(unknownOut.toString(), unknownOut.toString().contains(BT_MAC))
        assertTrue(dupOut.toString(), dupOut.has("error"))
        assertFalse(dupOut.toString(), dupOut.toString().contains(BT_MAC))
        assertFalse(dupOut.toString(), dupOut.toString().contains(BT_MAC_2))
        coVerify(exactly = 0) { ruleDao.insert(any()) }
    }

    // --- Invalid constraints ---

    @Test
    fun `create_automation rejects instant event over max bad logic and hold in constraint`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val sixConstraints = (1..6).joinToString(",") {
            """{"kind":"param","param":"ExtTemp","operator":"<","value":"$it"}"""
        }
        val badCases = listOf(
            "instant event" to ""","constraints":[{"kind":"service_start"}]""",
            "over max 5" to ""","constraints":[$sixConstraints]""",
            "bad logic" to ""","constraint_logic":"XOR","constraints":[{"kind":"internet_connected","online":true}]""",
            "hold in constraint" to ""","constraints":[{"kind":"param","param":"ExtTemp","operator":"<","value":"0","hold_seconds":10}]""",
        )
        for ((label, extra) in badCases) {
            val out = JSONObject(tools().execute(call("create_automation", createArgs(extra = extra))))
            assertTrue("$label: $out", out.has("error"))
        }
        coVerify(exactly = 0) { ruleDao.insert(any()) }
    }

    // --- hold_seconds on param trigger ---

    @Test
    fun `create_automation persists hold_seconds on param trigger without duplicating label`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val out = JSONObject(tools().execute(call(
            "create_automation",
            createArgs(
                name = "Быстро",
                trigger = """{"kind":"param","param":"Speed","operator":">","value":"60","hold_seconds":30}""",
            ),
        )))
        assertTrue(out.toString(), out.optBoolean("ok"))
        val trigger = TriggerDef.listFromJson(saved.captured.triggers).single()
        assertEquals(30, trigger.holdSeconds)
        assertFalse(trigger.displayName, trigger.displayName.contains("держится", ignoreCase = true))
        assertTrue(out.getString("rule"), out.getString("rule").contains("30"))
    }

    @Test
    fun `create_automation rejects invalid hold_seconds values and non-param targets`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val badTriggers = listOf(
            "non-param" to """{"kind":"service_start","hold_seconds":30}""",
            "too big" to """{"kind":"param","param":"Speed","operator":">","value":"60","hold_seconds":601}""",
            "negative" to """{"kind":"param","param":"Speed","operator":">","value":"60","hold_seconds":-5}""",
            "string" to """{"kind":"param","param":"Speed","operator":">","value":"60","hold_seconds":"30"}""",
            "fraction" to """{"kind":"param","param":"Speed","operator":">","value":"60","hold_seconds":12.5}""",
        )
        for ((label, trigger) in badTriggers) {
            val out = JSONObject(tools().execute(call("create_automation", createArgs(trigger = trigger))))
            assertTrue("$label: $out", out.has("error"))
        }
        coVerify(exactly = 0) { ruleDao.insert(any()) }
    }

    // --- wait_condition action ---

    @Test
    fun `create_automation creates wait_condition action with explicit continue and default stop`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = mutableListOf<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val explicit = """[{"kind":"wait_condition","condition":{"kind":"internet_connected","online":true},""" +
            """"timeout_seconds":45,"on_timeout":"continue"}]"""
        val defaults = """[{"kind":"wait_condition","condition":{"kind":"internet_connected","online":true}}]"""

        val out1 = JSONObject(tools().execute(call("create_automation", createArgs("Ждать 1", actions = explicit))))
        val out2 = JSONObject(tools().execute(call("create_automation", createArgs("Ждать 2", actions = defaults))))
        assertTrue(out1.toString(), out1.optBoolean("ok"))
        assertTrue(out2.toString(), out2.optBoolean("ok"))

        val action1 = ActionDef.listFromJson(saved[0].actions).single()
        assertEquals(WaitConditionAction.KIND, action1.kind)
        val spec1 = WaitConditionSpec.fromJson(action1.payload)!!
        assertEquals(45, spec1.timeoutSeconds)
        assertEquals(WaitConditionAction.ON_TIMEOUT_CONTINUE, spec1.onTimeout)
        assertEquals(AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED, spec1.condition.kind)
        assertEquals("1", spec1.condition.value)

        val spec2 = WaitConditionSpec.fromJson(ActionDef.listFromJson(saved[1].actions).single().payload)!!
        assertEquals(WaitConditionAction.DEFAULT_TIMEOUT_SECONDS, spec2.timeoutSeconds)
        assertEquals(WaitConditionAction.ON_TIMEOUT_STOP, spec2.onTimeout)
    }

    @Test
    fun `create_automation rejects invalid wait_condition timeout mode and condition`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val validCond = """"condition":{"kind":"internet_connected","online":true}"""
        val badActions = listOf(
            "too short" to """[{"kind":"wait_condition",$validCond,"timeout_seconds":4}]""",
            "too long" to """[{"kind":"wait_condition",$validCond,"timeout_seconds":301}]""",
            "fraction" to """[{"kind":"wait_condition",$validCond,"timeout_seconds":12.5}]""",
            "bad mode" to """[{"kind":"wait_condition",$validCond,"on_timeout":"skip"}]""",
            "missing condition" to """[{"kind":"wait_condition","timeout_seconds":30}]""",
            "instant event" to """[{"kind":"wait_condition","condition":{"kind":"service_start"}}]""",
            "exact minute" to """[{"kind":"wait_condition","condition":{"kind":"time_range","value":"08:00-08:00"}}]""",
        )
        for ((label, actions) in badActions) {
            val out = JSONObject(tools().execute(call("create_automation", createArgs(actions = actions))))
            assertTrue("$label: $out", out.has("error"))
        }
        coVerify(exactly = 0) { ruleDao.insert(any()) }
    }

    // --- Builder guide, list_automations, and schemas ---

    @Test
    fun `get_automation_builder_guide documents v3 fields and paired BT names without MAC`() = runTest {
        val bt = listOf(PairedBluetoothDevice("Pixel Watch", WATCH_MAC))
        val guide = JSONObject(tools(bt).execute(call("get_automation_builder_guide", "{}")))

        val constraintKinds = jsonArrayToStrings(guide.getJSONArray("constraint_kinds")).toSet()
        assertEquals(RuleConstraints.ALLOWED_CONSTRAINT_KINDS, constraintKinds)
        val actions = guide.getJSONObject("actions")
        assertTrue(jsonArrayToStrings(actions.getJSONArray("kinds")).contains(WaitConditionAction.KIND))
        val docs = guide.optString("notes") + " " + actions.optString("fields")
        assertTrue(docs, docs.contains("hold_seconds"))
        assertTrue(docs, docs.contains(WaitConditionAction.KIND))
        val paired = guide.getJSONArray("paired_bt_devices").toString()
        assertTrue(paired, paired.contains("Pixel Watch"))
        assertFalse(guide.toString(), guide.toString().contains(WATCH_MAC))
    }

    @Test
    fun `list_automations returns constraint_logic and hold duration and schemas stay compact`() = runTest {
        val heldTrigger = TriggerDef(
            param = "Speed",
            chineseName = "车速",
            operator = ">",
            value = "60",
            displayName = "Speed > 60",
            holdSeconds = 20,
        )
        val constraint = TriggerDef(
            param = "Internet",
            chineseName = "",
            operator = "==",
            value = "1",
            displayName = "Есть интернет",
            kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
        )
        coEvery { ruleDao.getAllList() } returns listOf(
            RuleEntity(
                id = 1,
                name = "Трасса",
                enabled = true,
                triggers = TriggerDef.listToJson(listOf(heldTrigger)),
                actions = ActionDef.listToJson(listOf(ActionDef(command = "go_home", displayName = "Домой"))),
                constraintLogic = "OR",
                constraints = TriggerDef.listToJson(listOf(constraint)),
            ),
        )
        val out = JSONObject(tools().execute(call("list_automations", "{}")))
        val first = out.getJSONArray("automations").getJSONObject(0)
        assertEquals("OR", first.getString("constraint_logic"))
        assertTrue(first.getString("constraints"), first.getString("constraints").contains("Есть интернет"))
        assertTrue(first.getString("triggers"), first.getString("triggers").contains("20"))

        val schemas = agentToolSchemas(includeAutomationTools = true)
        assertTrue("schemas too big: ${schemas.toString().length}", schemas.toString().length <= MAX_SCHEMAS_CHARS)
        val createProps = findCreateAutomationProps(schemas)
        assertTrue(createProps.has("constraints"))
        assertTrue(createProps.has("constraint_logic"))
        assertTrue(createProps.getJSONObject("trigger").getJSONObject("properties").has("hold_seconds"))
    }

    // --- Codex R1 review regression tests ---

    @Test
    fun `createAutomation redacts MAC echoed in unknown constraint kind`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val cases = listOf(
            "constraints" to createArgs(extra = ""","constraints":[{"kind":"$BT_MAC"}]"""),
            "wait_condition" to createArgs(
                actions = """[{"kind":"wait_condition","condition":{"kind":"$BT_MAC"}}]""",
            ),
        )
        val leaked = mutableListOf<String>()
        for ((label, args) in cases) {
            val out = JSONObject(tools().execute(call("create_automation", args)))
            assertTrue("$label: $out", out.has("error"))
            if (out.toString().contains(BT_MAC, ignoreCase = true)) {
                leaked += "$label: $out"
            }
        }
        assertTrue("MAC leaked in error response: ${leaked.joinToString(" | ")}", leaked.isEmpty())
    }

    @Test
    fun `createAutomation resolves paired BT device inside wait_condition without leaking MAC`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val saved = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(saved)) } returns 1L
        val bt = listOf(
            PairedBluetoothDevice("Pixel 9", WATCH_MAC),
            PairedBluetoothDevice(BT_MAC, BT_MAC),
        )
        val actions = """[{"kind":"wait_condition","condition":{"kind":"bt_connected","device_name":"Pixel 9"}}]"""

        val createOut = JSONObject(tools(bt).execute(call(
            "create_automation",
            createArgs(name = "Ждать Pixel", actions = actions),
        )))
        assertTrue(createOut.toString(), createOut.optBoolean("ok"))

        val action = ActionDef.listFromJson(saved.captured.actions).single()
        val spec = WaitConditionSpec.fromJson(action.payload)!!
        assertEquals(WATCH_MAC, spec.condition.value)

        coEvery { ruleDao.getAllList() } returns listOf(saved.captured)
        val listOut = JSONObject(tools(bt).execute(call("list_automations", "{}")))

        for ((label, json) in listOf("create_automation" to createOut.toString(), "list_automations" to listOut.toString())) {
            assertFalse("$label leaked $WATCH_MAC: $json", json.contains(WATCH_MAC, ignoreCase = true))
            assertFalse("$label leaked $BT_MAC: $json", json.contains(BT_MAC, ignoreCase = true))
        }
    }

    @Test
    fun `createAutomation rejects whole-number floats and booleans for hold_seconds and timeout_seconds`() = runTest {
        coEvery { ruleDao.getAllList() } returns emptyList()
        val validCond = """"condition":{"kind":"internet_connected","online":true}"""
        val badCases = listOf(
            "hold_seconds float" to createArgs(
                trigger = """{"kind":"param","param":"Speed","operator":">","value":"60","hold_seconds":30.0}""",
            ),
            "hold_seconds bool" to createArgs(
                trigger = """{"kind":"param","param":"Speed","operator":">","value":"60","hold_seconds":true}""",
            ),
            "timeout_seconds float" to createArgs(
                actions = """[{"kind":"wait_condition",$validCond,"timeout_seconds":30.0}]""",
            ),
            "timeout_seconds bool" to createArgs(
                actions = """[{"kind":"wait_condition",$validCond,"timeout_seconds":true}]""",
            ),
        )
        for ((label, rawArgs) in badCases) {
            val out = JSONObject(tools().execute(call("create_automation", rawArgs)))
            assertTrue("$label: $out", out.has("error"))
        }
        coVerify(exactly = 0) { ruleDao.insert(any()) }
    }

    @Test
    fun `btMacRedaction hides MAC in underscore-prefixed device names across guide, create, and list`() = runTest {
        val bt = listOf(
            PairedBluetoothDevice("Pixel 9", WATCH_MAC),
            PairedBluetoothDevice(UNDERSCORE_MAC_NAME, BT_MAC),
        )
        val btTrigger = TriggerDef(
            param = "Bluetooth",
            chineseName = "",
            operator = "==",
            value = BT_MAC,
            displayName = UNDERSCORE_MAC_NAME,
            kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
        )
        val rule = RuleEntity(
            id = 2,
            name = "OBD",
            enabled = true,
            triggers = TriggerDef.listToJson(listOf(btTrigger)),
            actions = ActionDef.listToJson(listOf(ActionDef(command = "go_home", displayName = "Домой"))),
        )
        coEvery { ruleDao.getAllList() } returns listOf(rule)

        val guide = JSONObject(tools(bt).execute(call("get_automation_builder_guide", "{}")))
        val createOut = JSONObject(tools(bt).execute(call(
            "create_automation",
            createArgs(extra = ""","constraints":[{"kind":"$UNDERSCORE_MAC_NAME"}]"""),
        )))
        val listOut = JSONObject(tools(bt).execute(call("list_automations", "{}")))

        val issues = mutableListOf<String>()
        if (!guide.getJSONArray("paired_bt_devices").toString().contains("Pixel 9")) {
            issues += "guide missing Pixel 9: $guide"
        }
        if (guide.toString().contains(BT_MAC, ignoreCase = true)) {
            issues += "guide leaked $BT_MAC: $guide"
        }
        if (!createOut.has("error")) {
            issues += "create_automation missing error: $createOut"
        }
        if (createOut.toString().contains(BT_MAC, ignoreCase = true)) {
            issues += "create_automation leaked $BT_MAC: $createOut"
        }
        if (listOut.toString().contains(BT_MAC, ignoreCase = true)) {
            issues += "list_automations leaked $BT_MAC: $listOut"
        }
        if (!listOut.toString().contains("OBD_<bt>")) {
            issues += "list_automations missing OBD_<bt>: $listOut"
        }
        assertTrue(issues.joinToString(" | "), issues.isEmpty())
    }

    // --- Pre-release v5.2.0 audit regression tests ---

    @Test
    fun `listAutomations redacts MAC inside last_run journal payload for wait_condition`() = runTest {
        val btCond = TriggerDef(
            param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE,
            chineseName = "",
            operator = "==",
            value = WATCH_MAC,
            displayName = "Pixel 9",
            kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
        )
        val waitAction = ActionDef(
            command = "",
            displayName = "Ждать Pixel 9",
            kind = WaitConditionAction.KIND,
            payload = WaitConditionSpec(btCond).toJson(),
        )
        val rule = RuleEntity(
            id = 10L,
            name = "Ждать телефон",
            enabled = true,
            triggers = TriggerDef.listToJson(listOf(TriggerDef("", "", "", "", "start", kind = "service_start"))),
            actions = ActionDef.listToJson(listOf(waitAction)),
        )
        coEvery { ruleDao.getAllList() } returns listOf(rule)
        val logDao = mockk<RuleLogDao> {
            every { getLastPerRule() } returns flowOf(
                listOf(
                    RuleLogEntity(
                        id = 1L,
                        ruleId = rule.id,
                        ruleName = rule.name,
                        triggeredAt = 1_700_000_000_000L,
                        triggersSnapshot = "{}",
                        actionsResult = JSONArray().put(RuleJournal.recordedAction(waitAction)).toString(),
                        success = false,
                    ),
                ),
            )
        }
        val bt = listOf(PairedBluetoothDevice("Pixel 9", WATCH_MAC))
        val out = tools(bt).also { it.injectRuleLogDao(logDao) }.execute(call("list_automations", "{}"))
        assertFalse("MAC leaked in list_automations: $out", out.contains(WATCH_MAC, ignoreCase = true))
        assertTrue("Expected <bt> placeholder in list_automations: $out", out.contains("<bt>"))
    }

    @Test
    fun `createAutomation constraints items schema declares non-empty properties for Gemini`() {
        val schemas = agentToolSchemas(includeAutomationTools = true)
        assertTrue("schemas too big: ${schemas.toString().length}", schemas.toString().length <= MAX_SCHEMAS_CHARS)
        val createFn = (0 until schemas.length())
            .map { schemas.getJSONObject(it).getJSONObject("function") }
            .first { it.getString("name") == "create_automation" }
        assertTrue("create_automation too big: ${createFn.toString().length}", createFn.toString().length < 1_200)
        val items = createFn.getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("constraints")
            .getJSONObject("items")
        assertEquals("object", items.getString("type"))
        val itemProps = items.optJSONObject("properties")
        assertNotNull("constraints.items.properties missing for Gemini", itemProps)
        assertTrue("constraints.items.properties must not be empty", itemProps!!.length() > 0)
        assertEquals("string", itemProps.getJSONObject("kind").getString("type"))
        assertTrue(jsonArrayToStrings(items.getJSONArray("required")).contains("kind"))
    }

    private fun constraintsExtra(constraintsJson: String, logic: String): String =
        ""","constraint_logic":"$logic","constraints":$constraintsJson"""

    private fun assertBtResolved(expectedKind: String, trigger: TriggerDef, out: JSONObject) {
        assertEquals(expectedKind, trigger.kind)
        assertEquals(BT_MAC, trigger.value)
        assertTrue(trigger.displayName, trigger.displayName.contains(BT_NAME))
        assertFalse(trigger.displayName, trigger.displayName.contains(BT_MAC))
        assertFalse(out.toString(), out.toString().contains(BT_MAC))
    }

    private fun findCreateAutomationProps(schemas: JSONArray): JSONObject {
        for (i in 0 until schemas.length()) {
            val fn = schemas.getJSONObject(i).getJSONObject("function")
            if (fn.getString("name") == "create_automation") {
                return fn.getJSONObject("parameters").getJSONObject("properties")
            }
        }
        error("create_automation schema not found")
    }

    private companion object {
        const val BT_NAME = "iPhone Andy"
        const val BT_MAC = "AA:BB:CC:DD:EE:FF"
        const val BT_MAC_2 = "AA:BB:CC:DD:EE:00"
        const val WATCH_MAC = "11:22:33:44:55:66"
        const val UNDERSCORE_MAC_NAME = "OBD_$BT_MAC"
        const val MAX_SCHEMAS_CHARS = 15_000
    }
}
