package com.bydmate.app.data.automation

import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.RuleLogEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.diagnostics.TraceRecorder
import com.bydmate.app.service.TrackingService
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Stage1Round2RegressionsTest {

    @get:Rule val trace = TraceRecorder()

    @Suppress("UNCHECKED_CAST")
    private val lastDataFlow: MutableStateFlow<DiParsData?> =
        TrackingService::class.java.getDeclaredField("_lastData")
            .apply { isAccessible = true }
            .get(null) as MutableStateFlow<DiParsData?>

    @Suppress("UNCHECKED_CAST")
    private val lastLocationFlow: MutableStateFlow<Location?> =
        TrackingService::class.java.getDeclaredField("_lastLocation")
            .apply { isAccessible = true }
            .get(null) as MutableStateFlow<Location?>

    @After
    fun tearDown() {
        lastDataFlow.value = null
        lastLocationFlow.value = null
    }

    private fun edgeLines() = trace.events()
        .map { it.replace(Regex(" #\\d+"), "").replace(Regex(" +"), " ") }
        .filter { it.startsWith("auto rule ") }

    private fun paramTrigger(param: String, op: String, value: String) = TriggerDef(
        param = param, chineseName = "", operator = op, value = value, displayName = param,
    )

    private fun btTrigger(kind: String, mac: String, displayName: String = mac) = TriggerDef(
        param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE,
        chineseName = "",
        operator = "==",
        value = mac,
        displayName = displayName,
        kind = kind,
    )

    private fun placeTrigger(kind: String, placeId: Long, name: String) = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = "",
        displayName = name,
        kind = kind,
        placeId = placeId,
        placeName = name,
    )

    private fun locationAt(lat: Double, lon: Double) = Location("test").apply {
        latitude = lat
        longitude = lon
    }

    private class Fixture(
        val engine: AutomationEngine,
        val ruleDao: RuleDao,
        val ruleLogDao: RuleLogDao,
        val logs: MutableList<RuleLogEntity>,
    )

    private fun createFixture(
        rulesProvider: () -> List<RuleEntity>,
        btProvider: () -> Set<String> = { emptySet() },
        places: List<PlaceEntity> = emptyList(),
    ): Fixture {
        val logs = Collections.synchronizedList(mutableListOf<RuleLogEntity>())
        val ruleDao = mockk<RuleDao>(relaxed = true) {
            coEvery { getEnabled() } answers { rulesProvider() }
            coEvery { getById(any()) } answers { rulesProvider().firstOrNull { it.id == firstArg() } }
        }
        val ruleLogDao = mockk<RuleLogDao>(relaxed = true) {
            coEvery { insert(any()) } answers {
                logs += firstArg<RuleLogEntity>()
                logs.size.toLong()
            }
            coEvery { getRecentList(any()) } answers { logs.toList() }
        }
        val netMon = mockk<NetworkAvailableMonitor> {
            every { lastAvailableAt } returns 0L
            every { probePending } returns false
            every { isOnline } returns false
        }
        val dispatcher = mockk<ActionDispatcher>(relaxed = true) {
            coEvery { dispatch(any(), any()) } returns DispatchResult(true)
        }
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = AutomationEngine(
            ruleDao = ruleDao,
            ruleLogDao = ruleLogDao,
            actionDispatcher = dispatcher,
            placeRepository = mockk<PlaceRepository> { coEvery { getAllSnapshot() } returns places },
            networkAvailableMonitor = netMon,
            context = ctx,
            appStrings = AppStrings(ctx),
            powerOffWiper = PowerOffWiperRule(),
        ).apply {
            interactiveProvider = { true }
            connectedBtAddresses = btProvider
        }
        return Fixture(engine, ruleDao, ruleLogDao, logs)
    }

    // R2-F1a (P1)
    @Test
    fun `blank or whitespace constraints string fails closed`() = runBlocking {
        val emptyRule = RuleEntity(
            id = 1,
            name = "empty-constraints",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            constraints = "",
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val whitespaceRule = RuleEntity(
            id = 2,
            name = "whitespace-constraints",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            constraints = "   ",
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(emptyRule, whitespaceRule) })

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)

        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 2) { fx.ruleLogDao.insert(any()) }
        assertTrue(fx.logs.all { !it.success })
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=poll"))
        assertTrue(edgeLines().contains("auto rule id=2 edge=skip:constraint src=poll"))
    }

    // R2-F1b (P1)
    @Test
    fun `SharedRule fromEntityOrNull returns null for corrupt or blank constraints`() {
        val base = RuleEntity(
            name = "check-constraints",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("Speed", ">", "10"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
        )

        assertNull(SharedRule.fromEntityOrNull(base.copy(constraints = "{bad")))
        assertNull(SharedRule.fromEntityOrNull(base.copy(constraints = "")))
        assertNotNull(SharedRule.fromEntityOrNull(base.copy(constraints = "[]")))
    }

    // R2-F2 (P1)
    @Test
    fun `OR rule Speed gt 5 OR place_enter does not false-fire on first GPS fix while speed already gt 5`() = runBlocking {
        val home = PlaceEntity(id = 7, name = "Home", lat = 53.9, lon = 27.56, radiusM = 100)
        val inside = locationAt(home.lat, home.lon)
        val outside = locationAt(54.0, 27.66)
        val rule = RuleEntity(
            id = 1,
            name = "speed-or-home",
            triggerLogic = "OR",
            triggers = TriggerDef.listToJson(
                listOf(paramTrigger("Speed", ">", "5"), placeTrigger("place_enter", 7L, "Home")),
            ),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, places = listOf(home))

        // Poll 1: Speed already > 5, no GPS fix yet -> seeded, 0 fires.
        lastLocationFlow.value = null
        fx.engine.evaluate(diParsData(speed = 10), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        // Poll 2: First GPS fix inside Home while Speed stays > 5 -> must NOT fire.
        lastLocationFlow.value = inside
        fx.engine.evaluate(diParsData(speed = 10), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        // Poll 3: Leave Home -> 0 fires.
        lastLocationFlow.value = outside
        fx.engine.evaluate(diParsData(speed = 10), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        // Poll 4: Genuine re-entry into Home -> fires once.
        lastLocationFlow.value = inside
        fx.engine.evaluate(diParsData(speed = 10), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    // R2-F2 (P1)
    @Test
    fun `OR rule Speed gt 5 OR place_enter fires when Speed rises on the same poll as first GPS fix`() = runBlocking {
        val home = PlaceEntity(id = 7, name = "Home", lat = 53.9, lon = 27.56, radiusM = 100)
        val inside = locationAt(home.lat, home.lon)
        val rule = RuleEntity(
            id = 1,
            name = "speed-rise-with-first-gps",
            triggerLogic = "OR",
            triggers = TriggerDef.listToJson(
                listOf(paramTrigger("Speed", ">", "5"), placeTrigger("place_enter", 7L, "Home")),
            ),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, places = listOf(home))

        lastLocationFlow.value = null
        fx.engine.evaluate(diParsData(speed = 0), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        // Speed genuinely rose 0 -> 10 on the same poll as the first GPS fix.
        lastLocationFlow.value = inside
        fx.engine.evaluate(diParsData(speed = 10), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    // R2-F3 (P1)
    @Test
    fun `Bluetooth MAC in displayName is redacted from RuleShare export and diagnostic journal dump`() = runBlocking {
        val triggerMac = "AA:BB:CC:DD:EE:FF"
        val constraintMac = "11:22:33:44:55:66"

        // Part A: RuleShare export must redact MAC even when it is placed in displayName.
        val sharedRule = SharedRule(
            name = "bt-mac-redact",
            triggerLogic = "AND",
            triggers = listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, triggerMac, triggerMac)),
            actions = listOf(ActionDef("notify", "n", "notification")),
            cooldownSeconds = 60,
            requirePark = false,
            confirmBeforeExecute = false,
            fireOncePerTrip = false,
            playSound = false,
            constraints = listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, triggerMac, triggerMac)),
        )
        val exported = RuleShare.exportJson(sharedRule, "5.1.1")
        assertFalse(
            "exported JSON must not contain BT MAC in displayName",
            exported.contains(triggerMac, ignoreCase = true),
        )

        // Part B: RuleJournal dump must redact MACs from both triggersSnapshot and skip reason.
        var btConnected = emptySet<String>()
        val rule = RuleEntity(
            id = 1,
            name = "bt-journal-redact",
            triggers = TriggerDef.listToJson(
                listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, triggerMac, triggerMac)),
            ),
            constraints = TriggerDef.listToJson(
                listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, constraintMac, constraintMac)),
            ),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, btProvider = { btConnected })

        fx.engine.evaluate(diParsData(), null)
        btConnected = setOf(triggerMac)
        fx.engine.evaluate(diParsData(), null)

        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=poll"))

        val lines = fx.engine.journalDumpLines()
        assertTrue(lines.isNotEmpty() && lines.none { it == "(journal empty)" })
        assertTrue(
            "journal dump must not contain constraint BT MAC: $lines",
            lines.none { it.contains(constraintMac, ignoreCase = true) },
        )
        assertTrue(
            "journal dump must not contain trigger BT MAC: $lines",
            lines.none { it.contains(triggerMac, ignoreCase = true) },
        )
    }

    // R2-F4 (P2)
    @Test
    fun `service_start logs single skip row when 30s window expires with SENSOR_MISSING`() = runBlocking {
        var elapsed = 1_000L
        val rule = RuleEntity(
            id = 1,
            name = "start-ext-temp-expiry",
            triggers = TriggerDef.listToJson(listOf(TriggerDef("", "", "", "", "start", kind = "service_start"))),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("ExtTemp", "<", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })
        fx.engine.elapsedMs = { elapsed }

        // Poll 1: waits for ExtTemp.
        fx.engine.evaluate(diParsData(exteriorTemp = null), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fx.logs.size)

        // Poll 2: still within 30s window, still waiting.
        elapsed = 20_000L
        fx.engine.evaluate(diParsData(exteriorTemp = null), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fx.logs.size)

        // Poll 3: 30s window expired with SENSOR_MISSING -> logs one skip row and emits skip:constraint.
        elapsed = 32_000L
        fx.engine.evaluate(diParsData(exteriorTemp = null), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertFalse(fx.logs.single().success)
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=poll"))

        // Poll 4: sensor arrives after expiry -> already consumed, no fire and no extra log.
        elapsed = 35_000L
        fx.engine.evaluate(diParsData(exteriorTemp = -5), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(1, fx.logs.size)
    }

    // R2-F5 (P2)
    @Test
    fun `RuleShare parse rejects v3 file with more than 5 constraints as Invalid`() {
        val constraints = JSONArray().apply {
            for (i in 0..5) {
                put(paramTrigger("ExtTemp", "<", i.toString()).toJson())
            }
        }
        val body = JSONObject().apply {
            put("name", "Too many constraints")
            put("trigger_logic", "AND")
            put("triggers", JSONArray().put(paramTrigger("Speed", ">", "10").toJson()))
            put("actions", JSONArray().put(ActionDef("车窗关闭", "Close").toJson()))
            put("constraint_logic", "AND")
            put("constraints", constraints)
        }
        val json = JSONObject().apply {
            put("format", RuleShare.FORMAT)
            put("version", RuleShare.VERSION)
            put("app_version", "5.1.1")
            put("rule", body)
        }.toString(2)

        assertEquals(RuleParseResult.Invalid, RuleShare.parse(json, "Звонок"))
    }

    // R2-F6 (P2)
    @Test
    fun `unknown Bluetooth state returns SENSOR_MISSING for bt_disconnected instead of PASS`() = runBlocking {
        // Part A: tracker before start() has unknown state.
        assertNull(BluetoothConnectionTracker().addressesOrNull())

        // Part B: service_start waits while BT state is unknown (null), then fires once confirmed disconnected.
        var btState: Set<String>? = null
        var elapsed = 1_000L
        val rule = RuleEntity(
            id = 1,
            name = "start-bt-disconnected",
            triggers = TriggerDef.listToJson(listOf(TriggerDef("", "", "", "", "start", kind = "service_start"))),
            constraints = TriggerDef.listToJson(
                listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED, "AA:BB:CC:DD:EE:FF", "Phone")),
            ),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })
        fx.engine.elapsedMs = { elapsed }
        fx.engine.connectedBtAddressesOrNull = { btState }

        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fx.logs.size)
        assertFalse(edgeLines().any { it.contains("skip:constraint") })

        elapsed = 6_000L
        btState = emptySet()
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fx.logs.size)

        elapsed = 32_000L
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }
}
