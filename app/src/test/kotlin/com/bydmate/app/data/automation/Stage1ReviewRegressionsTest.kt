package com.bydmate.app.data.automation

import android.content.Context
import android.location.Location
import android.net.Network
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Stage1ReviewRegressionsTest {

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

    private fun fakeNetwork(handle: Long): Network = mockk {
        every { networkHandle } returns handle
    }

    private suspend fun awaitTrue(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(5L)
            }
        }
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
            appStrings = AppStrings(ctx),
            powerOffWiper = powerOffWiper,
        ).apply {
            interactiveProvider = { true }
            connectedBtAddresses = btProvider
        }
        return Fixture(engine, ruleDao, ruleLogDao, dispatcher, logs, powerOffWiper)
    }

    // F2 (P1)
    @Test
    fun `AND trigger with null sensor does not unlock fire on stale true and still fires when sensor returns`() = runBlocking {
        val rule = RuleEntity(
            id = 1,
            name = "and-null-stale",
            triggerLogic = "AND",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("Gear", "==", "1"), paramTrigger("Rain", ">", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            requirePark = false,
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })

        fx.engine.evaluate(diParsData(gear = 1, rain = 0), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        fx.engine.evaluate(diParsData(gear = null, rain = 2), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        fx.engine.evaluate(diParsData(gear = 1, rain = 2), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    // F2 (P1)
    @Test
    fun `AND trigger already matched does not re-fire after single sensor null glitch`() = runBlocking {
        val rule = RuleEntity(
            id = 1,
            name = "and-null-glitch",
            triggerLogic = "AND",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("Gear", "==", "1"), paramTrigger("Rain", ">", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            requirePark = false,
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })

        fx.engine.evaluate(diParsData(gear = 1, rain = 2), null)
        fx.engine.evaluate(diParsData(gear = null, rain = 2), null)
        fx.engine.evaluate(diParsData(gear = 1, rain = 2), null)

        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
    }

    // F5 (P2)
    @Test
    fun `OR trigger does not fire when second sensor wakes up true from null`() = runBlocking {
        val rule = RuleEntity(
            id = 1,
            name = "or-null-wakeup",
            triggerLogic = "OR",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("Speed", ">", "50"), paramTrigger("Rain", ">", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })

        fx.engine.evaluate(diParsData(speed = 10, rain = null), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        // First real reading of Rain must seed state without firing.
        fx.engine.evaluate(diParsData(speed = 10, rain = 2), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        fx.engine.evaluate(diParsData(speed = 10, rain = 0), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        fx.engine.evaluate(diParsData(speed = 10, rain = 2), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    // F3 (P1)
    @Test
    fun `corrupt or truncated constraints JSON fails closed`() = runBlocking {
        val truncatedRule = RuleEntity(
            id = 1,
            name = "truncated-constraints",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            constraints = """[{"kind":"internet_connected"}]""",
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val invalidRule = RuleEntity(
            id = 2,
            name = "invalid-constraints",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            constraints = "{not valid json",
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(truncatedRule, invalidRule) })

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)

        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 2) { fx.ruleLogDao.insert(any()) }
        assertTrue(fx.logs.all { !it.success })
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=poll"))
        assertTrue(edgeLines().contains("auto rule id=2 edge=skip:constraint src=poll"))
    }

    // F4 (P1)
    @Test
    fun `second manual button rule reads fresh car snapshot after first rule delay`() = runBlocking {
        var currentData = diParsData(gear = 1)
        val dispatcher = mockk<ActionDispatcher> {
            coEvery { dispatch(match { it.kind == "delay" }, any()) } coAnswers {
                delay(50)
                currentData = diParsData(gear = 4)
                DispatchResult(true)
            }
            coEvery { dispatch(match { it.kind != "delay" }, any()) } returns DispatchResult(true)
        }
        val rule1 = RuleEntity(
            id = 1,
            name = "btn-delay",
            triggers = TriggerDef.listToJson(listOf(TriggerDef("button_press", "", "==", "1", "Btn 1", kind = "button_press"))),
            actions = ActionDef.listToJson(listOf(ActionDef("delay", "wait", kind = "delay", payload = """{"seconds":1}"""))),
            cooldownSeconds = 0,
        )
        val rule2 = RuleEntity(
            id = 2,
            name = "btn-parked-only",
            triggers = TriggerDef.listToJson(listOf(TriggerDef("button_press", "", "==", "1", "Btn 1", kind = "button_press"))),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("Gear", "==", "1"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule1, rule2) }, dispatcher = dispatcher)
        fx.engine.liveData = { currentData }

        fx.engine.onButtonPress(1)

        coVerify(exactly = 1) { dispatcher.dispatch(match { it.kind == "delay" }, any()) }
        coVerify(exactly = 0) { dispatcher.dispatch(match { it.kind == "notification" }, any()) }
        coVerify(timeout = 2_000) { fx.ruleLogDao.insert(match { it.ruleId == 2L && !it.success }) }
        assertTrue(edgeLines().contains("auto rule id=2 edge=skip:constraint src=button_press"))
    }

    // F6 (P2)
    @Test
    fun `service_start waits for GPS fix on place_enter constraint`() = runBlocking {
        val home = PlaceEntity(id = 7, name = "Home", lat = 53.9, lon = 27.56, radiusM = 100)
        var elapsed = 1_000L
        val rule = RuleEntity(
            id = 1,
            name = "start-home",
            triggers = TriggerDef.listToJson(listOf(TriggerDef("", "", "", "", "start", kind = "service_start"))),
            constraints = TriggerDef.listToJson(listOf(placeTrigger("place_enter", 7L, "Home"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, places = listOf(home))
        fx.engine.elapsedMs = { elapsed }

        lastLocationFlow.value = null
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fx.logs.size)
        assertFalse(edgeLines().any { it.contains("skip:constraint") })

        lastLocationFlow.value = locationAt(home.lat, home.lon)
        elapsed = 6_000L
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    // F6 (P2)
    @Test
    fun `service_start waits for GPS fix on time_of_day constraint`() = runBlocking {
        val loc = locationAt(53.9, 27.56)
        val phase = SunTimeCalculator.currentPhase(loc).name
        var elapsed = 1_000L
        val rule = RuleEntity(
            id = 1,
            name = "start-phase",
            triggers = TriggerDef.listToJson(listOf(TriggerDef("", "", "", "", "start", kind = "service_start"))),
            constraints = TriggerDef.listToJson(
                listOf(TriggerDef("", "", "==", phase, phase, kind = "time_of_day")),
            ),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) })
        fx.engine.elapsedMs = { elapsed }

        lastLocationFlow.value = null
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fx.logs.size)
        assertFalse(edgeLines().any { it.contains("skip:constraint") })

        lastLocationFlow.value = loc
        elapsed = 6_000L
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    // F7 (P2)
    @Test
    fun `once_at does not fire after 30s sensor warmup expires even if sensor later passes`() = runBlocking {
        val momentValue = OneShotTrigger.format(LocalDateTime.of(2026, 10, 1, 8, 30))
        val momentMs = OneShotTrigger.momentMs(momentValue)!!
        var enabled = true
        var now = momentMs + 29_000L
        var elapsed = 29_000L
        val rule = RuleEntity(
            id = 1,
            name = "once-warmup-expiry",
            triggers = TriggerDef.listToJson(
                listOf(TriggerDef(OneShotTrigger.PARAM, "", "==", momentValue, "once", kind = OneShotTrigger.KIND)),
            ),
            constraints = TriggerDef.listToJson(listOf(paramTrigger("ExtTemp", "<", "0"))),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ if (enabled) listOf(rule) else emptyList() })
        fx.engine.nowMs = { now }
        fx.engine.elapsedMs = { elapsed }
        coEvery { fx.ruleDao.setEnabled(1L, false) } answers { enabled = false }

        fx.engine.evaluate(diParsData(exteriorTemp = null), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(exactly = 0) { fx.ruleDao.setEnabled(any(), any()) }
        assertEquals(0, fx.logs.size)

        now = momentMs + 60_000L
        elapsed = 60_000L
        fx.engine.evaluate(diParsData(exteriorTemp = -5), null)

        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(exactly = 1) { fx.ruleDao.setEnabled(1L, false) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertFalse(fx.logs.single().success)
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=poll"))
    }

    // F8 (P2)
    @Test
    fun `NetworkAvailableMonitor keeps retrying past retryDelaysMs while network stays validated`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val monitor = NetworkAvailableMonitor(ctx).apply {
            retryDelaysMs = listOf(10L, 10L, 10L)
        }
        val net = fakeNetwork(1L)
        val attempts = AtomicInteger(0)
        monitor.probeRunner = {
            attempts.incrementAndGet() >= 5
        }
        try {
            monitor.onCapabilitiesChangedForTest(net, hasInternet = true, validated = true)
            awaitTrue(timeoutMs = 2_000L) { monitor.isOnline }
            assertTrue("expected >= 5 attempts, got ${attempts.get()}", attempts.get() >= 5)
            assertTrue(monitor.isOnline)
        } finally {
            monitor.onLostForTest(net)
        }
    }

    // F9 (P2)
    @Test
    fun `internet_connected offline constraint returns SENSOR_MISSING during initial and retry probes`() = runBlocking {
        val mockMonitor = mockk<NetworkAvailableMonitor> {
            every { isOnline } returns false
            every { probePending } returns true
        }
        assertEquals(
            ConstraintEval.SENSOR_MISSING,
            RuleConstraints.internet(internetTrigger("0"), mockMonitor),
        )

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val monitor = NetworkAvailableMonitor(ctx).apply {
            retryDelaysMs = listOf(10L)
        }
        val net = fakeNetwork(2L)
        val attempts = AtomicInteger(0)
        val retryStarted = CompletableDeferred<Unit>()
        val retryResult = CompletableDeferred<Boolean>()
        monitor.probeRunner = {
            if (attempts.incrementAndGet() == 1) {
                false
            } else {
                retryStarted.complete(Unit)
                retryResult.await()
            }
        }
        try {
            monitor.onCapabilitiesChangedForTest(net, hasInternet = true, validated = true)
            withTimeout(2_000L) { retryStarted.await() }
            assertTrue(monitor.probePending)
            assertEquals(
                ConstraintEval.SENSOR_MISSING,
                RuleConstraints.internet(internetTrigger("0"), monitor),
            )
            retryResult.complete(false)
            awaitTrue(timeoutMs = 2_000L) { !monitor.probePending }
        } finally {
            monitor.onLostForTest(net)
        }
    }

    // F10-RuleShare (P2)
    @Test
    fun `stripped BT constraint is reported as unresolved and prevents enableNow`() {
        val rule = SharedRule.fromEntity(
            RuleEntity(
                name = "bt-constraint-share",
                triggers = TriggerDef.listToJson(listOf(paramTrigger("Speed", ">", "10"))),
                actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
                constraints = TriggerDef.listToJson(
                    listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, "AA:BB:CC:DD:EE:FF", "Phone")),
                ),
            ),
        )
        val parsed = (RuleShare.parse(RuleShare.exportJson(rule, "5.1.1"), "Звонок") as RuleParseResult.Ok).rule
        assertEquals(listOf(0), parsed.unresolvedConstraintBtIndexes())
        assertTrue(parsed.hasUnresolved())
        assertFalse(RuleShare.toEntity(parsed, parsed.name, enableNow = true).enabled)
    }

    // Extra (P2)
    @Test
    fun `post-delay requirePark check fails closed when liveData returns null`() = runBlocking {
        var liveSnapshot: DiParsData? = diParsData(gear = 1)
        val dispatcher = mockk<ActionDispatcher> {
            coEvery { dispatch(match { it.kind == "delay" }, any()) } coAnswers {
                liveSnapshot = null
                DispatchResult(true)
            }
            coEvery { dispatch(match { it.kind != "delay" }, any()) } returns DispatchResult(true)
        }
        val rule = RuleEntity(
            id = 1,
            name = "btn-delay-null-park",
            requirePark = true,
            triggers = TriggerDef.listToJson(listOf(TriggerDef("button_press", "", "==", "1", "Btn 1", kind = "button_press"))),
            actions = ActionDef.listToJson(
                listOf(
                    ActionDef("delay", "wait", kind = "delay", payload = """{"seconds":1}"""),
                    ActionDef("主驾打开100", "open"),
                ),
            ),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, dispatcher = dispatcher)
        fx.engine.liveData = { liveSnapshot }

        fx.engine.onButtonPress(1)

        coVerify(exactly = 0) { dispatcher.dispatch(match { it.command == "主驾打开100" }, any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertFalse(fx.logs.single().success)
    }
}
