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
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AutomationEngineConstraintsTest {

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

    private fun btTrigger(kind: String, mac: String) = TriggerDef(
        param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE,
        chineseName = "",
        operator = "==",
        value = mac,
        displayName = mac,
        kind = kind,
    )

    private fun internetTrigger(value: String) = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = value,
        displayName = "internet",
        kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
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
        val dispatcher: ActionDispatcher,
        val logs: MutableList<RuleLogEntity>,
        val powerOffWiper: PowerOffWiperRule,
    )

    private fun createFixture(
        rulesProvider: () -> List<RuleEntity>,
        onlineProvider: () -> Boolean = { false },
        btProvider: () -> Set<String> = { emptySet() },
        places: List<PlaceEntity> = emptyList(),
        dispatcher: ActionDispatcher = mockk(relaxed = true) {
            coEvery { dispatch(any(), any()) } returns DispatchResult(true)
        },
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
        }
        val netMon = mockk<NetworkAvailableMonitor> {
            every { lastAvailableAt } returns 0L
            every { probePending } returns false
            every { isOnline } answers { onlineProvider() }
        }
        val powerOffWiper = PowerOffWiperRule()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = AutomationEngine(
            ruleDao = ruleDao,
            ruleLogDao = ruleLogDao,
            actionDispatcher = dispatcher,
            placeRepository = mockk<PlaceRepository> { coEvery { getAllSnapshot() } returns places },
            networkAvailableMonitor = netMon,
            context = ctx,
            appStrings = com.bydmate.app.util.AppStrings(ctx),
            powerOffWiper = powerOffWiper,
        ).apply {
            interactiveProvider = { true }
            connectedBtAddresses = btProvider
        }
        return Fixture(engine, ruleDao, ruleLogDao, dispatcher, logs, powerOffWiper)
    }

    @Test
    fun `edge outcome SKIP_CONSTRAINT has label skip constraint`() {
        assertEquals("skip:constraint", EdgeOutcome.SKIP_CONSTRAINT.label)
    }

    @Test
    fun `bt_connected with unmet seat constraint does not latch and fires only on reconnect`() = runBlocking {
        var connected = emptySet<String>()
        val rule = RuleEntity(
            id = 1,
            name = "seat-bt",
            triggers = TriggerDef.listToJson(listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, "AA:BB"))),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("OccupancyFL", "==", "2"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, btProvider = { connected })

        fx.engine.evaluate(diParsData().copy(occupancyFL = 1), null)
        connected = setOf("AA:BB")
        fx.engine.evaluate(diParsData().copy(occupancyFL = 1), null)

        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertFalse(fx.logs.single().success)
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=poll"))

        // Seat becomes occupied while BT stays connected: must NOT fire.
        fx.engine.evaluate(diParsData().copy(occupancyFL = 2), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        // Disconnect then reconnect while seat is occupied: MUST fire once.
        connected = emptySet()
        fx.engine.evaluate(diParsData().copy(occupancyFL = 2), null)
        connected = setOf("AA:BB")
        fx.engine.evaluate(diParsData().copy(occupancyFL = 2), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    @Test
    fun `constraint logic AND gates on internet_connected online and param`() = runBlocking {
        var online = false
        val rule = RuleEntity(
            id = 1,
            name = "and-net",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            constraintLogic = "AND",
            constraints = TriggerDef.listToJson(listOf(internetTrigger("1"), paramTrigger("ExtTemp", ">", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, onlineProvider = { online })

        fx.engine.evaluate(diParsData(turnSignal = 1, exteriorTemp = 5), null)
        fx.engine.evaluate(diParsData(turnSignal = 2, exteriorTemp = 5), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        online = true
        fx.engine.evaluate(diParsData(turnSignal = 1, exteriorTemp = -2), null)
        fx.engine.evaluate(diParsData(turnSignal = 2, exteriorTemp = -2), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        fx.engine.evaluate(diParsData(turnSignal = 1, exteriorTemp = 5), null)
        fx.engine.evaluate(diParsData(turnSignal = 2, exteriorTemp = 5), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    @Test
    fun `internet_connected value 0 matches only when offline`() = runBlocking {
        var online = true
        val rule = RuleEntity(
            id = 1,
            name = "offline-only",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            constraints = TriggerDef.listToJson(listOf(internetTrigger("0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, onlineProvider = { online })

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        online = false
        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    @Test
    fun `constraint logic OR passes when any of internet bt place_enter or param holds`() = runBlocking {
        val home = PlaceEntity(id = 7, name = "Home", lat = 53.9, lon = 27.56, radiusM = 100)
        var online = false
        var connected = emptySet<String>()
        val rule = RuleEntity(
            id = 1,
            name = "or-constraints",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            constraintLogic = "OR",
            constraints = TriggerDef.listToJson(
                listOf(
                    internetTrigger("1"),
                    btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, "BB:CC"),
                    placeTrigger("place_enter", 7L, "Home"),
                    paramTrigger("ExtTemp", "<", "0"),
                ),
            ),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture(
            { listOf(rule) },
            onlineProvider = { online },
            btProvider = { connected },
            places = listOf(home),
        )

        lastLocationFlow.value = locationAt(54.5, 28.0)
        fx.engine.evaluate(diParsData(turnSignal = 1, exteriorTemp = 10), null)
        fx.engine.evaluate(diParsData(turnSignal = 2, exteriorTemp = 10), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        connected = setOf("BB:CC")
        fx.engine.evaluate(diParsData(turnSignal = 1, exteriorTemp = 10), null)
        fx.engine.evaluate(diParsData(turnSignal = 2, exteriorTemp = 10), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(match { it.success }) }
        delay(20)

        connected = emptySet()
        lastLocationFlow.value = locationAt(home.lat, home.lon)
        fx.engine.evaluate(diParsData(turnSignal = 1, exteriorTemp = 10), null)
        fx.engine.evaluate(diParsData(turnSignal = 2, exteriorTemp = 10), null)
        coVerify(exactly = 2) { fx.ruleDao.updateLastTriggered(1, any()) }
        coVerify(timeout = 2_000, exactly = 2) { fx.ruleLogDao.insert(match { it.success }) }
        delay(20)

        lastLocationFlow.value = locationAt(54.5, 28.0)
        online = true
        fx.engine.evaluate(diParsData(turnSignal = 1, exteriorTemp = 10), null)
        fx.engine.evaluate(diParsData(turnSignal = 2, exteriorTemp = 10), null)
        coVerify(exactly = 3) { fx.ruleDao.updateLastTriggered(1, any()) }
        coVerify(timeout = 2_000, exactly = 3) { fx.ruleLogDao.insert(match { it.success }) }
    }

    @Test
    fun `place_exit constraint allows execution outside place and blocks inside`() = runBlocking {
        val home = PlaceEntity(id = 7, name = "Home", lat = 53.9, lon = 27.56, radiusM = 100)
        val rule = RuleEntity(
            id = 1,
            name = "outside-home",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            constraints = TriggerDef.listToJson(listOf(placeTrigger("place_exit", 7L, "Home"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, places = listOf(home))

        lastLocationFlow.value = locationAt(home.lat, home.lon)
        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        lastLocationFlow.value = locationAt(54.5, 28.0)
        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    @Test
    fun `OR trigger fires on per-trigger edge when second BT connects while first stays connected`() = runBlocking {
        var connected = setOf("AA")
        val rule = RuleEntity(
            id = 1,
            name = "either-phone",
            triggerLogic = "OR",
            triggers = TriggerDef.listToJson(
                listOf(
                    btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, "AA"),
                    btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, "BB"),
                ),
            ),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, btProvider = { connected })

        fx.engine.evaluate(diParsData(), null) // seed: AA=true, BB=false
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        connected = setOf("AA", "BB") // BB rises false -> true while AA stays true
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }

        fx.engine.evaluate(diParsData(), null) // steady state
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    @Test
    fun `AND trigger still fires on combined false to true edge`() = runBlocking {
        val rule = RuleEntity(
            id = 1,
            name = "both-params",
            triggerLogic = "AND",
            triggers = TriggerDef.listToJson(
                listOf(paramTrigger("ExtTemp", ">", "20"), paramTrigger("Speed", ">", "40")),
            ),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })

        fx.engine.evaluate(diParsData(exteriorTemp = 25, speed = 10), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        fx.engine.evaluate(diParsData(exteriorTemp = 25, speed = 50), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    @Test
    fun `null glitch on param trigger does not re-fire when value returns`() = runBlocking {
        val rule = RuleEntity(
            id = 1,
            name = "rain-guard",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("Rain", ">", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })

        fx.engine.evaluate(diParsData(rain = 0), null)
        fx.engine.evaluate(diParsData(rain = 2), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }

        fx.engine.evaluate(diParsData(rain = null), null)
        fx.engine.evaluate(diParsData(rain = 2), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    @Test
    fun `service_start with ExtTemp constraint warms up on null and fires when value arrives`() = runBlocking {
        var elapsed = 1_000L
        val rule = RuleEntity(
            id = 1,
            name = "start-frost",
            triggers = TriggerDef.listToJson(
                listOf(TriggerDef("", "", "", "", "start", kind = "service_start")),
            ),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("ExtTemp", "<", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })
        fx.engine.elapsedMs = { elapsed }

        fx.engine.evaluate(diParsData(exteriorTemp = null), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fx.logs.size)

        elapsed = 6_000L
        fx.engine.evaluate(diParsData(exteriorTemp = -5), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
        assertFalse(edgeLines().any { it.contains("skip:constraint") })
    }

    @Test
    fun `service_start with ExtTemp constraint consumes on real fail and logs one skip row`() = runBlocking {
        var elapsed = 1_000L
        val rule = RuleEntity(
            id = 1,
            name = "start-warm",
            triggers = TriggerDef.listToJson(
                listOf(TriggerDef("", "", "", "", "start", kind = "service_start")),
            ),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("ExtTemp", "<", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })
        fx.engine.elapsedMs = { elapsed }

        fx.engine.evaluate(diParsData(exteriorTemp = null), null)
        elapsed = 4_000L
        fx.engine.evaluate(diParsData(exteriorTemp = 15), null)

        repeat(3) { step ->
            elapsed = 7_000L + step * 3_000L
            fx.engine.evaluate(diParsData(exteriorTemp = -5), null)
        }

        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertFalse(fx.logs.single().success)
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=poll"))
    }

    @Test
    fun `once_at with false constraint disables rule and logs single skip row`() = runBlocking {
        val momentValue = OneShotTrigger.format(LocalDateTime.of(2026, 10, 1, 8, 30))
        val momentMs = OneShotTrigger.momentMs(momentValue)!!
        var enabled = true
        val rule = RuleEntity(
            id = 1,
            name = "once-frost",
            triggers = TriggerDef.listToJson(
                listOf(TriggerDef(OneShotTrigger.PARAM, "", "==", momentValue, "once", kind = OneShotTrigger.KIND)),
            ),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("ExtTemp", "<", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ if (enabled) listOf(rule) else emptyList() })
        fx.engine.nowMs = { momentMs + 60_000L }
        coEvery { fx.ruleDao.setEnabled(1L, false) } answers { enabled = false }

        repeat(4) {
            fx.engine.evaluate(diParsData(exteriorTemp = 15), null)
        }

        coVerify(exactly = 1) { fx.ruleDao.setEnabled(1L, false) }
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertFalse(fx.logs.single().success)
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=poll"))
    }

    @Test
    fun `manual onButtonPress honors constraint and returns matched count`() = runBlocking {
        var current = diParsData(gear = 1, exteriorTemp = 15)
        val rule = RuleEntity(
            id = 1,
            name = "btn-frost",
            triggers = TriggerDef.listToJson(listOf(TriggerDef("button_press", "", "==", "2", "Btn 2", kind = "button_press"))),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("ExtTemp", "<", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })
        fx.engine.liveData = { current }
        lastDataFlow.value = current

        assertEquals(1, fx.engine.onButtonPress(2))
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(exactly = 0) { fx.dispatcher.dispatch(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=button_press"))

        current = diParsData(gear = 1, exteriorTemp = -5)
        lastDataFlow.value = current
        assertEquals(1, fx.engine.onButtonPress(2))
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
        coVerify(exactly = 1) { fx.dispatcher.dispatch(any(), any()) }
    }

    @Test
    fun `manual onSteeringKeyPress honors constraint and returns matched count`() = runBlocking {
        var current = diParsData(gear = 1).copy(occupancyFL = 1)
        val rule = RuleEntity(
            id = 1,
            name = "key-seat",
            triggers = TriggerDef.listToJson(
                listOf(TriggerDef(AutomationEngine.TRIGGER_PARAM_STEERING_KEY, "", "==", "305", "Key 305", kind = AutomationEngine.TRIGGER_KIND_STEERING_KEY)),
            ),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("OccupancyFL", "==", "2"))),
            actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })
        fx.engine.liveData = { current }
        lastDataFlow.value = current

        assertEquals(1, fx.engine.onSteeringKeyPress(305, double = false))
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(exactly = 0) { fx.dispatcher.dispatch(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=steering_key"))

        current = diParsData(gear = 1).copy(occupancyFL = 2)
        lastDataFlow.value = current
        assertEquals(1, fx.engine.onSteeringKeyPress(305, double = false))
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
        coVerify(exactly = 1) { fx.dispatcher.dispatch(any(), any()) }
    }

    @Test
    fun `fireVoiceRule returns ConstraintNotMet with reason on unmet constraint`() = runBlocking {
        val rule = RuleEntity(
            id = 7,
            name = "voice-frost",
            triggers = TriggerDef.listToJson(listOf(TriggerDef("Voice", "语音", "==", "тепло", "тепло", kind = "voice"))),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("ExtTemp", "<", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
        )
        val fx = createFixture({ listOf(rule) })

        val result = fx.engine.fireVoiceRule(7L, diParsData(gear = 1, exteriorTemp = 15))
        assertTrue(result is VoiceFireResult.ConstraintNotMet)
        assertTrue((result as VoiceFireResult.ConstraintNotMet).reason.isNotBlank())
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(exactly = 0) { fx.dispatcher.dispatch(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertTrue(edgeLines().contains("auto rule id=7 edge=skip:constraint src=voice"))
    }

    @Test
    fun `fireVoiceRule checks requirePark before constraints`() = runBlocking {
        val rule = RuleEntity(
            id = 7,
            name = "voice-park-first",
            requirePark = true,
            triggers = TriggerDef.listToJson(listOf(TriggerDef("Voice", "语音", "==", "тепло", "тепло", kind = "voice"))),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("ExtTemp", "<", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
        )
        val fx = createFixture({ listOf(rule) })

        val result = fx.engine.fireVoiceRule(7L, diParsData(gear = 4, exteriorTemp = 15))
        assertEquals(VoiceFireResult.ParkRequired, result)
    }

    @Test
    fun `powerOffWiperHolds respects constraints`() = runBlocking {
        val rule = RuleEntity(
            id = 1,
            name = "wipers-frost",
            triggers = TriggerDef.listToJson(
                listOf(TriggerDef("", "", "", "", "off", kind = PowerOffWiperRule.KIND)),
            ),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("ExtTemp", "<", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef(PowerOffWiperRule.ACTION, "up"))),
        )
        val fx = createFixture({ listOf(rule) })

        fx.engine.evaluate(diParsData(exteriorTemp = 10), null)
        assertFalse(fx.powerOffWiper.wanted)

        fx.engine.evaluate(diParsData(exteriorTemp = -3), null)
        assertTrue(fx.powerOffWiper.wanted)
    }

    @Test
    fun `post-delay requirePark re-check blocks trunk action and logs failure`() = runBlocking {
        var current = diParsData(gear = 1, exteriorTemp = 10)
        val dispatcher = mockk<ActionDispatcher> {
            coEvery { dispatch(match { it.kind == "delay" }, any()) } coAnswers {
                current = diParsData(gear = 4, exteriorTemp = 25)
                delay(20)
                DispatchResult(true)
            }
            coEvery { dispatch(match { it.kind != "delay" }, any()) } returns DispatchResult(true)
        }
        val rule = RuleEntity(
            id = 1,
            name = "park-delay-trunk",
            requirePark = true,
            triggers = TriggerDef.listToJson(listOf(paramTrigger("ExtTemp", ">", "20"))),
            actions = ActionDef.listToJson(
                listOf(
                    ActionDef("", "wait", "delay", "20"),
                    ActionDef("开后备箱", "Open trunk", "param"),
                ),
            ),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, dispatcher = dispatcher)
        fx.engine.liveData = { current }

        fx.engine.evaluate(current, null)
        current = diParsData(gear = 1, exteriorTemp = 25)
        fx.engine.evaluate(current, null)

        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        coVerify(exactly = 0) { dispatcher.dispatch(match { it.command == "开后备箱" }, any()) }
        assertFalse(fx.logs.single().success)
    }
}
