package com.bydmate.app.data.automation

import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.data.local.LocalePreferences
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
import com.bydmate.app.util.appLocalizedContext
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Stage3AuditRegressionsTest {

    @get:Rule val trace = TraceRecorder()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Suppress("UNCHECKED_CAST")
    private val lastDataFlow: MutableStateFlow<DiParsData?> =
        TrackingService::class.java.getDeclaredField("_lastData")
            .apply { isAccessible = true }.get(null) as MutableStateFlow<DiParsData?>

    @Suppress("UNCHECKED_CAST")
    private val lastLocationFlow: MutableStateFlow<Location?> =
        TrackingService::class.java.getDeclaredField("_lastLocation")
            .apply { isAccessible = true }.get(null) as MutableStateFlow<Location?>

    @Before fun setUp() { LocalePreferences(ctx).setLanguage("ru") }

    @After
    fun tearDown() {
        lastDataFlow.value = null
        lastLocationFlow.value = null
        unmockkObject(ConfirmOverlayManager)
    }

    private fun edgeLines() = trace.events()
        .map { it.replace(Regex(" #\\d+"), "").replace(Regex(" +"), " ") }
        .filter { it.startsWith("auto rule ") }

    private fun paramTrigger(param: String, op: String, value: String) =
        TriggerDef(param, "", op, value, param)

    private fun serviceStartTrigger() = TriggerDef("", "", "", "", "start", kind = "service_start")

    private fun buttonTrigger(id: Int = 1) =
        TriggerDef("button_press", "", "==", id.toString(), "Btn $id", kind = "button_press")

    private fun btTrigger(kind: String, mac: String, displayName: String = mac) =
        TriggerDef(AutomationEngine.TRIGGER_PARAM_BT_DEVICE, "", "==", mac, displayName, kind = kind)

    private fun internetTrigger(value: String, displayName: String = "Интернет сейчас") =
        TriggerDef("", "", "==", value, displayName, kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED)

    private fun placeTrigger(kind: String, placeId: Long, placeName: String, displayName: String) =
        TriggerDef("", "", "==", "", displayName, kind = kind, placeId = placeId, placeName = placeName)

    private fun locationAt(lat: Double, lon: Double) =
        Location("test").apply { latitude = lat; longitude = lon }

    private fun simpleRule(
        id: Long,
        triggers: List<TriggerDef>,
        constraints: List<TriggerDef> = emptyList(),
        actions: List<ActionDef> = listOf(ActionDef("notify", "n", "notification")),
    ) = RuleEntity(
        id = id,
        name = "rule-$id",
        triggers = TriggerDef.listToJson(triggers),
        constraints = TriggerDef.listToJson(constraints),
        actions = ActionDef.listToJson(actions),
        cooldownSeconds = 0,
    )

    private class Fixture(
        val engine: AutomationEngine,
        val ruleDao: RuleDao,
        val ruleLogDao: RuleLogDao,
        val dispatcher: ActionDispatcher,
        val logs: MutableList<RuleLogEntity>,
        val probePending: AtomicBoolean = AtomicBoolean(false),
    )

    private fun createFixture(
        rulesProvider: () -> List<RuleEntity>,
        byIdProvider: (Long) -> RuleEntity? = { id -> rulesProvider().firstOrNull { it.id == id } },
        onlineProvider: () -> Boolean = { false },
        btProvider: () -> Set<String>? = { emptySet() },
        places: List<PlaceEntity> = emptyList(),
    ): Fixture {
        val logs = Collections.synchronizedList(mutableListOf<RuleLogEntity>())
        val probePendingState = AtomicBoolean(false)
        val ruleDao = mockk<RuleDao>(relaxed = true) {
            coEvery { getEnabled() } answers { rulesProvider() }
            coEvery { getById(any()) } answers { byIdProvider(firstArg()) }
        }
        val ruleLogDao = mockk<RuleLogDao>(relaxed = true) {
            coEvery { insert(any()) } answers { logs += firstArg<RuleLogEntity>(); logs.size.toLong() }
        }
        val dispatcher = mockk<ActionDispatcher>(relaxed = true) {
            coEvery { dispatch(any(), any()) } returns DispatchResult(true)
        }
        val netMon = mockk<NetworkAvailableMonitor> {
            every { lastAvailableAt } returns 0L
            every { probePending } answers { probePendingState.get() }
            every { isOnline } answers { onlineProvider() }
        }
        val engine = AutomationEngine(
            ruleDao = ruleDao,
            ruleLogDao = ruleLogDao,
            actionDispatcher = dispatcher,
            placeRepository = mockk<PlaceRepository> { coEvery { getAllSnapshot() } returns places },
            networkAvailableMonitor = netMon,
            context = ctx,
            appStrings = AppStrings(ctx),
        ).apply {
            interactiveProvider = { true }
            connectedBtAddressesOrNull = btProvider
            connectedBtAddresses = { btProvider().orEmpty() }
        }
        return Fixture(engine, ruleDao, ruleLogDao, dispatcher, logs, probePendingState)
    }

    private fun sendConfirmBroadcast(ruleId: Long) {
        val intent = Intent(AutomationEngine.ACTION_CONFIRM)
            .setPackage(ctx.packageName)
            .putExtra(AutomationEngine.EXTRA_NOTIF_ID, 5000 + ruleId.toInt())
        ctx.sendBroadcast(intent)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    // --- F-01: service_start boot connectivity constraints ---

    @Test
    fun `service_start with bt_connected waits during 30s boot window and fires when phone connects`() = runBlocking {
        val mac = "AA:BB:CC:DD:EE:FF"
        var btState: Set<String> = emptySet()
        var elapsed = 1_000L
        val rule = simpleRule(1, listOf(serviceStartTrigger()), listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, mac, "Phone")))
        val fx = createFixture({ listOf(rule) }, btProvider = { btState }).also { it.engine.elapsedMs = { elapsed } }

        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fx.logs.size)
        assertFalse(edgeLines().any { it.contains("skip:constraint") })

        btState = setOf(mac); elapsed = 6_000L
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.dispatcher.dispatch(any(), any()) }
    }

    @Test
    fun `service_start with bt_connected logs one skip row after 30s window expires and ignores later connect`() = runBlocking {
        val mac = "AA:BB:CC:DD:EE:FF"
        var btState: Set<String> = emptySet()
        var elapsed = 1_000L
        val rule = simpleRule(1, listOf(serviceStartTrigger()), listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, mac, "Phone")))
        val fx = createFixture({ listOf(rule) }, btProvider = { btState }).also { it.engine.elapsedMs = { elapsed } }

        fx.engine.evaluate(diParsData(), null)
        elapsed = 20_000L
        fx.engine.evaluate(diParsData(), null)
        assertEquals(0, fx.logs.size)

        elapsed = 32_000L
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertFalse(fx.logs.single().success)
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=poll"))

        btState = setOf(mac); elapsed = 35_000L
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(1, fx.logs.size)
    }

    @Test
    fun `service_start with internet_connected online waits even when probePending is false and fires once online`() = runBlocking {
        var online = false
        var elapsed = 1_000L
        val rule = simpleRule(1, listOf(serviceStartTrigger()), listOf(internetTrigger("1")))
        val fx = createFixture({ listOf(rule) }, onlineProvider = { online }).also { it.engine.elapsedMs = { elapsed } }

        fx.engine.evaluate(diParsData(), null)
        elapsed = 8_000L
        fx.engine.evaluate(diParsData(), null)
        assertEquals(0, fx.logs.size)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        online = true; elapsed = 12_000L
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    @Test
    fun `service_start with bt_disconnected or internet offline waits through boot window, cancels if connected early, and fires at window end if still absent`() = runBlocking {
        val mac = "AA:BB:CC:DD:EE:FF"
        // Subcase A: BT connects early in boot window -> refuses immediately.
        var btA: Set<String>? = emptySet()
        var elapsedA = 1_000L
        val ruleA = simpleRule(1, listOf(serviceStartTrigger()), listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED, mac, "Phone")))
        val fxA = createFixture({ listOf(ruleA) }, btProvider = { btA }).also { it.engine.elapsedMs = { elapsedA } }
        fxA.engine.evaluate(diParsData(), null)
        assertEquals(0, fxA.logs.size)
        btA = setOf(mac); elapsedA = 6_000L
        fxA.engine.evaluate(diParsData(), null)
        coVerify(timeout = 2_000, exactly = 1) { fxA.ruleLogDao.insert(any()) }
        btA = emptySet(); elapsedA = 32_000L
        fxA.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fxA.ruleDao.updateLastTriggered(any(), any()) }

        // Subcase B: internet offline stays absent -> settles and fires at window end.
        var elapsedB = 1_000L
        val ruleB = simpleRule(2, listOf(serviceStartTrigger()), listOf(internetTrigger("0")))
        val fxB = createFixture({ listOf(ruleB) }).also { it.engine.elapsedMs = { elapsedB } }
        fxB.engine.evaluate(diParsData(), null)
        elapsedB = 15_000L
        fxB.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fxB.ruleDao.updateLastTriggered(any(), any()) }
        elapsedB = 32_000L
        fxB.engine.evaluate(diParsData(), null)
        coVerify(exactly = 1) { fxB.ruleDao.updateLastTriggered(2, any()) }

        // Subcase C: BT stays unknown (null) -> does not fire, logs 1 skip row.
        var elapsedC = 1_000L
        val ruleC = simpleRule(3, listOf(serviceStartTrigger()), listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED, mac, "Phone")))
        val fxC = createFixture({ listOf(ruleC) }, btProvider = { null }).also { it.engine.elapsedMs = { elapsedC } }
        fxC.engine.evaluate(diParsData(), null)
        assertEquals(0, fxC.logs.size)
        elapsedC = 32_000L
        fxC.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fxC.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fxC.ruleLogDao.insert(any()) }
    }

    @Test
    fun `service_start negative boot connectivity settles on fresh state at window close without firing late sensors`() = runBlocking {
        val mac = "AA:BB:CC:DD:EE:FF"
        // Subcase A: bt_disconnected starts unknown (null) and settles to emptySet on closing poll -> fires once.
        var btA: Set<String>? = null
        var elapsedA = 1_000L
        val ruleA = simpleRule(1, listOf(serviceStartTrigger()), listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED, mac, "Phone")))
        val fxA = createFixture({ listOf(ruleA) }, btProvider = { btA }).also { it.engine.elapsedMs = { elapsedA } }
        fxA.engine.evaluate(diParsData(), null)
        elapsedA = 20_000L
        fxA.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fxA.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fxA.logs.size)
        elapsedA = 32_000L
        btA = emptySet()
        fxA.engine.evaluate(diParsData(), null)
        coVerify(exactly = 1) { fxA.ruleDao.updateLastTriggered(1, any()) }
        assertEquals(0, fxA.logs.count { !it.success })

        // Subcase B: AND(bt_disconnected, ExtTemp < 0) must not fire when ExtTemp only arrives at window close.
        var btB: Set<String>? = null
        var elapsedB = 1_000L
        val ruleB = simpleRule(
            2,
            listOf(serviceStartTrigger()),
            listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED, mac, "Phone"), paramTrigger("ExtTemp", "<", "0")),
        ).copy(constraintLogic = "AND")
        val fxB = createFixture({ listOf(ruleB) }, btProvider = { btB }).also { it.engine.elapsedMs = { elapsedB } }
        fxB.engine.evaluate(diParsData(exteriorTemp = null), null)
        assertEquals(0, fxB.logs.size)
        elapsedB = 32_000L
        btB = emptySet()
        fxB.engine.evaluate(diParsData(exteriorTemp = -5), null)
        coVerify(exactly = 0) { fxB.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fxB.ruleLogDao.insert(any()) }

        // Subcase C: internet_connected="0" with probePending=true during window settles to offline at close -> fires once.
        var elapsedC = 1_000L
        val ruleC = simpleRule(3, listOf(serviceStartTrigger()), listOf(internetTrigger("0")))
        val fxC = createFixture(
            { listOf(ruleC) },
            onlineProvider = { false },
        ).also {
            it.probePending.set(true)
            it.engine.elapsedMs = { elapsedC }
        }
        fxC.engine.evaluate(diParsData(), null)
        elapsedC = 20_000L
        fxC.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fxC.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fxC.logs.size)
        elapsedC = 32_000L
        fxC.probePending.set(false)
        fxC.engine.evaluate(diParsData(), null)
        coVerify(exactly = 1) { fxC.ruleDao.updateLastTriggered(3, any()) }
        assertEquals(0, fxC.logs.count { !it.success })
    }

    @Test
    fun `service_start OR bt_disconnected and ExtTemp does not fire late when phone already connected`() = runBlocking {
        val mac = "AA:BB:CC:DD:EE:FF"
        var elapsedD = 1_000L
        val ruleD = simpleRule(
            4,
            listOf(serviceStartTrigger()),
            listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED, mac, "Phone"), paramTrigger("ExtTemp", "<", "0")),
        ).copy(constraintLogic = "OR")
        val fxD = createFixture({ listOf(ruleD) }, btProvider = { setOf(mac) }).also { it.engine.elapsedMs = { elapsedD } }
        fxD.engine.evaluate(diParsData(exteriorTemp = null), null)
        assertEquals(0, fxD.logs.size)
        elapsedD = 32_000L
        fxD.engine.evaluate(diParsData(exteriorTemp = -5), null)
        coVerify(exactly = 0) { fxD.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fxD.ruleLogDao.insert(any()) }
    }

    @Test
    fun `service_start OR bt_disconnected and ExtTemp does not fire on late temp when phone connects at window close`() = runBlocking {
        val mac = "AA:BB:CC:DD:EE:FF"
        var btState: Set<String>? = null
        var elapsed = 1_000L
        val rule = simpleRule(
            5,
            listOf(serviceStartTrigger()),
            listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED, mac, "Phone"), paramTrigger("ExtTemp", "<", "0")),
        ).copy(constraintLogic = "OR")
        val fx = createFixture({ listOf(rule) }, btProvider = { btState }).also { it.engine.elapsedMs = { elapsed } }

        fx.engine.evaluate(diParsData(exteriorTemp = null), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fx.logs.size)

        elapsed = 32_000L
        btState = setOf(mac)
        fx.engine.evaluate(diParsData(exteriorTemp = -5), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
    }

    @Test
    fun `service_start OR bt_disconnected and internet online does not fire on late online at window close`() = runBlocking {
        val mac = "AA:BB:CC:DD:EE:FF"
        // Part A: late positive connectivity at window close while phone connects must not fire.
        var btA: Set<String>? = emptySet()
        var onlineA = false
        var elapsedA = 1_000L
        val ruleA = simpleRule(
            6,
            listOf(serviceStartTrigger()),
            listOf(
                btTrigger(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED, mac, "Phone"),
                TriggerDef("internet_connected", "", "==", "1", "net", kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED),
            ),
        ).copy(constraintLogic = "OR")
        val fxA = createFixture({ listOf(ruleA) }, onlineProvider = { onlineA }, btProvider = { btA })
            .also { it.engine.elapsedMs = { elapsedA } }

        fxA.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fxA.ruleDao.updateLastTriggered(any(), any()) }
        assertEquals(0, fxA.logs.size)

        elapsedA = 32_000L
        btA = setOf(mac)
        onlineA = true
        fxA.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fxA.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(timeout = 2_000, exactly = 1) { fxA.ruleLogDao.insert(any()) }

        // Part B: confirmed absent link at window close still fires the rule once.
        var btB: Set<String>? = null
        var elapsedB = 1_000L
        val ruleB = simpleRule(
            7,
            listOf(serviceStartTrigger()),
            listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED, mac, "Phone"), paramTrigger("ExtTemp", "<", "0")),
        ).copy(constraintLogic = "OR")
        val fxB = createFixture({ listOf(ruleB) }, btProvider = { btB }).also { it.engine.elapsedMs = { elapsedB } }

        fxB.engine.evaluate(diParsData(exteriorTemp = null), null)
        elapsedB = 32_000L
        btB = emptySet()
        fxB.engine.evaluate(diParsData(exteriorTemp = null), null)
        coVerify(exactly = 1) { fxB.ruleDao.updateLastTriggered(7, any()) }
    }

    @Test
    fun `service_start with AND bt_connected and ExtTemp lt 0 refuses immediately when ExtTemp already fails`() = runBlocking {
        val mac = "AA:BB:CC:DD:EE:FF"
        var btState: Set<String> = emptySet()
        var elapsed = 1_000L
        val rule = simpleRule(
            1, listOf(serviceStartTrigger()),
            listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, mac, "Phone"), paramTrigger("ExtTemp", "<", "0")),
        ).copy(constraintLogic = "AND")
        val fx = createFixture({ listOf(rule) }, btProvider = { btState }).also { it.engine.elapsedMs = { elapsed } }

        fx.engine.evaluate(diParsData(exteriorTemp = 15), null)
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertTrue(edgeLines().contains("auto rule id=1 edge=skip:constraint src=poll"))

        btState = setOf(mac); elapsed = 6_000L
        fx.engine.evaluate(diParsData(exteriorTemp = -5), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
    }

    // --- F-03: once_at late start sensor warmup ---

    @Test
    fun `once_at started 20 minutes after scheduled moment still gets 30s sensor warmup`() = runBlocking {
        val momentValue = OneShotTrigger.format(LocalDateTime.of(2026, 10, 1, 8, 30))
        val momentMs = OneShotTrigger.momentMs(momentValue)!!
        var enabled = true
        var now = momentMs + 20 * 60_000L
        var elapsed = 1_000L
        val rule = simpleRule(1, listOf(TriggerDef(OneShotTrigger.PARAM, "", "==", momentValue, "once", kind = OneShotTrigger.KIND)), listOf(paramTrigger("ExtTemp", "<", "0")))
        val fx = createFixture({ if (enabled) listOf(rule) else emptyList() }).also { it.engine.nowMs = { now }; it.engine.elapsedMs = { elapsed } }
        coEvery { fx.ruleDao.setEnabled(1L, false) } answers { enabled = false }

        fx.engine.evaluate(diParsData(exteriorTemp = null), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(exactly = 0) { fx.ruleDao.setEnabled(any(), any()) }
        assertEquals(0, fx.logs.size)

        now = momentMs + 20 * 60_000L + 6_000L; elapsed = 7_000L
        fx.engine.evaluate(diParsData(exteriorTemp = -5), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
        coVerify(exactly = 1) { fx.ruleDao.setEnabled(1L, false) }
    }

    @Test
    fun `once_at started 20 minutes late disables and logs once if sensor stays missing past 30s`() = runBlocking {
        val momentValue = OneShotTrigger.format(LocalDateTime.of(2026, 10, 1, 8, 30))
        val momentMs = OneShotTrigger.momentMs(momentValue)!!
        var enabled = true
        var now = momentMs + 20 * 60_000L
        var elapsed = 1_000L
        val rule = simpleRule(1, listOf(TriggerDef(OneShotTrigger.PARAM, "", "==", momentValue, "once", kind = OneShotTrigger.KIND)), listOf(paramTrigger("ExtTemp", "<", "0")))
        val fx = createFixture({ if (enabled) listOf(rule) else emptyList() }).also { it.engine.nowMs = { now }; it.engine.elapsedMs = { elapsed } }
        coEvery { fx.ruleDao.setEnabled(1L, false) } answers { enabled = false }

        fx.engine.evaluate(diParsData(exteriorTemp = null), null)
        assertEquals(0, fx.logs.size)

        now = momentMs + 20 * 60_000L + 31_000L; elapsed = 32_000L
        fx.engine.evaluate(diParsData(exteriorTemp = -5), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        coVerify(exactly = 1) { fx.ruleDao.setEnabled(1L, false) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
    }

    // --- F-05 + Codex R2 #2: confirmBeforeExecute checks generation, currency, requirePark ---

    @Test
    fun `confirmBeforeExecute overlay and notification do not run after cancelAllRuns`() = runBlocking {
        mockkObject(ConfirmOverlayManager)
        val onConfirm = slot<() -> Unit>()
        var showOverlay = true
        every { ConfirmOverlayManager.show(any(), any(), any(), capture(onConfirm), any(), any()) } answers { showOverlay }
        val rule1 = simpleRule(1, listOf(buttonTrigger(1))).copy(confirmBeforeExecute = true)
        val fx = createFixture({ listOf(rule1) })

        fx.engine.onButtonPress(1)
        fx.engine.cancelAllRuns()
        onConfirm.captured.invoke()
        delay(50L)

        showOverlay = false
        fx.engine.onButtonPress(1)
        fx.engine.cancelAllRuns()
        sendConfirmBroadcast(1L)
        delay(50L)

        // Multi-rule press where rule 1 finishes and cancelAllRuns fires during rule 2 isStillEnabled / updateLastTriggered before confirmThenRun (Codex R2 #2).
        val rule1Done = simpleRule(1, listOf(buttonTrigger(1)), actions = listOf(ActionDef("notify", "n", "notification")))
        val rule2Confirm = simpleRule(2, listOf(buttonTrigger(1)), actions = listOf(ActionDef("车窗关闭", "Close"))).copy(confirmBeforeExecute = true)
        val fx2 = createFixture({ listOf(rule1Done, rule2Confirm) })
        val enabledCalls = AtomicInteger(0)
        coEvery { fx2.ruleDao.getEnabled() } coAnswers {
            if (enabledCalls.incrementAndGet() == 2) fx2.engine.cancelAllRuns()
            listOf(rule1Done, rule2Confirm)
        }
        showOverlay = true
        fx2.engine.onButtonPress(1)
        if (onConfirm.isCaptured) onConfirm.captured.invoke()
        delay(50L)

        // Same race on the notification fallback path when cancelAllRuns fires during updateLastTriggered.
        val fx3 = createFixture({ listOf(rule1Done, rule2Confirm) })
        coEvery { fx3.ruleDao.updateLastTriggered(2L, any()) } coAnswers { fx3.engine.cancelAllRuns() }
        showOverlay = false
        fx3.engine.onButtonPress(1)
        sendConfirmBroadcast(2L)
        delay(50L)

        coVerify(exactly = 0) { fx.dispatcher.dispatch(any(), any()) }
        coVerify(exactly = 0) { fx2.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        coVerify(exactly = 0) { fx3.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
    }

    @Test
    fun `confirmBeforeExecute skips when rule was disabled edited or deleted before Yes tap and keeps once_at`() = runBlocking {
        mockkObject(ConfirmOverlayManager)
        val onConfirm = slot<() -> Unit>()
        var showOverlay = true
        every { ConfirmOverlayManager.show(any(), any(), any(), capture(onConfirm), any(), any()) } answers { showOverlay }
        val base = simpleRule(1, listOf(buttonTrigger(1))).copy(confirmBeforeExecute = true)
        val stored = AtomicReference<RuleEntity?>(base)
        val fx = createFixture({ listOfNotNull(stored.get()) }, byIdProvider = { id -> stored.get()?.takeIf { it.id == id } })

        listOf(base.copy(enabled = false), base.copy(actions = ActionDef.listToJson(listOf(ActionDef("车窗打开", "Open")))), null).forEach { m ->
            showOverlay = true; stored.set(base); fx.engine.onButtonPress(1); stored.set(m); onConfirm.captured.invoke(); delay(40L)
            showOverlay = false; stored.set(base); fx.engine.onButtonPress(1); stored.set(m); sendConfirmBroadcast(1L); delay(40L)
        }
        coVerify(exactly = 0) { fx.dispatcher.dispatch(any(), any()) }

        // Control case: once_at self-disabling at fire time still runs on Yes tap.
        val momentValue = OneShotTrigger.format(LocalDateTime.of(2026, 10, 1, 8, 30))
        val onceRule = simpleRule(2, listOf(TriggerDef(OneShotTrigger.PARAM, "", "==", momentValue, "once", kind = OneShotTrigger.KIND))).copy(confirmBeforeExecute = true)
        val onceStored = AtomicReference(onceRule)
        val fxOnce = createFixture({ onceStored.get().takeIf { it.enabled }?.let(::listOf).orEmpty() }, byIdProvider = { id -> onceStored.get().takeIf { it.id == id } })
        fxOnce.engine.nowMs = { OneShotTrigger.momentMs(momentValue)!! + 1_000L }
        coEvery { fxOnce.ruleDao.setEnabled(2L, false) } answers { onceStored.set(onceStored.get().copy(enabled = false)) }
        showOverlay = true
        fxOnce.engine.evaluate(diParsData(), null)
        assertFalse(onceStored.get().enabled)
        onConfirm.captured.invoke()
        coVerify(timeout = 2_000, exactly = 1) { fxOnce.dispatcher.dispatch(any(), any()) }
    }

    @Test
    fun `confirmBeforeExecute re-checks requirePark on Yes tap and logs skip when gear is no longer P`() = runBlocking {
        mockkObject(ConfirmOverlayManager)
        val onConfirm = slot<() -> Unit>()
        var showOverlay = true
        every { ConfirmOverlayManager.show(any(), any(), any(), capture(onConfirm), any(), any()) } answers { showOverlay }
        val rule = simpleRule(1, listOf(buttonTrigger(1))).copy(requirePark = true, confirmBeforeExecute = true)
        val fx = createFixture({ listOf(rule) })
        var snap = diParsData(gear = 1)
        fx.engine.liveData = { snap }; lastDataFlow.value = snap

        fx.engine.onButtonPress(1)
        snap = diParsData(gear = 4); lastDataFlow.value = snap
        onConfirm.captured.invoke()
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(match { !it.success && it.actionsResult.contains("skipped") }) }

        showOverlay = false; snap = diParsData(gear = 1); lastDataFlow.value = snap
        fx.engine.onButtonPress(1)
        snap = diParsData(gear = 4); lastDataFlow.value = snap
        sendConfirmBroadcast(1L)
        coVerify(timeout = 2_000, exactly = 2) { fx.ruleLogDao.insert(match { !it.success && it.actionsResult.contains("skipped") }) }
        coVerify(exactly = 0) { fx.dispatcher.dispatch(any(), any()) }
    }

    // --- Codex R2 #5: WaitConditionRunner deadline crossed inside evaluate ---

    @Test
    fun `WaitConditionRunner times out when clock crosses deadline inside evaluate and recalculates pause after slow FAIL`() = runBlocking {
        val spec = WaitConditionSpec(internetTrigger("1"), 5, WaitConditionAction.ON_TIMEOUT_STOP)
        // Subcase A: clock crosses deadline inside evaluate() -> TIMED_OUT_STOP.
        val eA = AtomicLong(0L); val cA = AtomicInteger(0)
        assertEquals(
            WaitOutcome.TIMED_OUT_STOP,
            WaitConditionRunner.await(spec, 10L, { eA.get() }, { eA.set(4_990L) }, evaluate = {
                if (cA.incrementAndGet() == 1) ConstraintEval.FAIL else { eA.set(5_100L); ConstraintEval.PASS }
            }),
        )
        // Subcase B: slow FAIL advances clock 1_000 -> 4_500 -> next onTick gets 1.
        val eB = AtomicLong(0L); val cB = AtomicInteger(0)
        val ticks = Collections.synchronizedList(mutableListOf<Int>())
        assertEquals(
            WaitOutcome.TIMED_OUT_STOP,
            WaitConditionRunner.await(spec, 10L, { eB.get() }, { s -> ticks += s; eB.set(if (ticks.size == 1) 1_000L else 6_000L) }, evaluate = {
                if (cB.incrementAndGet() == 2) eB.set(4_500L)
                ConstraintEval.FAIL
            }),
        )
        assertEquals(listOf(5, 1), ticks)
        // Subcase C: skipSignal completed inside evaluate() while crossing deadline -> MET.
        val eC = AtomicLong(0L); val cC = AtomicInteger(0); val skip = CompletableDeferred<Unit>()
        assertEquals(
            WaitOutcome.MET,
            WaitConditionRunner.await(spec, 10L, { eC.get() }, skipSignal = skip, evaluate = {
                if (cC.incrementAndGet() > 1) {
                    eC.set(6_000L)
                    skip.complete(Unit)
                }
                ConstraintEval.FAIL
            }),
        )
    }

    // --- F-12, F-09, F-10, F-15 ---

    @Test
    fun `fireVoiceRule redacts raw Bluetooth MAC in ConstraintNotMet reason`() = runBlocking {
        val mac = "AA:BB:CC:DD:EE:FF"
        val rule = simpleRule(1, listOf(paramTrigger("Speed", ">", "0")), listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, mac, mac)))
        val fx = createFixture({ listOf(rule) }, btProvider = { emptySet() })
        val result = fx.engine.fireVoiceRule(1L, diParsData()) as VoiceFireResult.ConstraintNotMet
        assertFalse("leaked raw MAC: ${result.reason}", result.reason.contains(mac, ignoreCase = true))
    }

    @Test
    fun `constraintReason uses offline wording for internet_connected=0 and state wording for place constraint`() = runBlocking {
        val lc = ctx.appLocalizedContext()
        val ruleNet = simpleRule(1, listOf(paramTrigger("Speed", ">", "0")), listOf(internetTrigger("0")))
        val rulePlace = simpleRule(2, listOf(paramTrigger("Speed", ">", "0")), listOf(placeTrigger("place_enter", 7L, "Дача", "Въезд в «Дача»")))
        val dacha = PlaceEntity(id = 7L, name = "Дача", lat = 53.9, lon = 27.56, radiusM = 100)
        val fx = createFixture({ listOf(ruleNet, rulePlace) }, onlineProvider = { true }, places = listOf(dacha))
        lastLocationFlow.value = locationAt(54.2, 28.0)

        val netRes = fx.engine.fireVoiceRule(1L, diParsData()) as VoiceFireResult.ConstraintNotMet
        assertTrue(netRes.reason.contains(lc.getString(R.string.auto_ui_phrase_internet_offline), ignoreCase = true))
        assertFalse(netRes.reason.contains("Интернет сейчас"))

        val placeRes = fx.engine.fireVoiceRule(2L, diParsData()) as VoiceFireResult.ConstraintNotMet
        assertTrue(placeRes.reason.contains(lc.getString(R.string.auto_ui_constraint_place_in), ignoreCase = true))
        assertTrue(placeRes.reason.contains("Дача"))
        assertFalse(placeRes.reason.contains("Въезд", ignoreCase = true))
    }

    @Test
    fun `polling constraint skips throttle duplicate journal rows to once per 5 minutes while manual skips always log`() = runBlocking {
        var now = 1_000_000L
        val pollRule = simpleRule(1, listOf(paramTrigger("Speed", ">", "40")), listOf(paramTrigger("Rain", ">", "0")))
        val manualRule = simpleRule(2, listOf(buttonTrigger(1)), listOf(paramTrigger("Rain", ">", "0")))
        val fx = createFixture({ listOf(pollRule, manualRule) }).also { it.engine.nowMs = { now }; it.engine.liveData = { diParsData(rain = 0) } }

        fx.engine.evaluate(diParsData(speed = 0, rain = 0), null); fx.engine.evaluate(diParsData(speed = 50, rain = 0), null)
        now += 10_000L
        fx.engine.evaluate(diParsData(speed = 0, rain = 0), null); fx.engine.evaluate(diParsData(speed = 50, rain = 0), null)
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(match { it.ruleId == 1L }) }

        now = 1_000_000L + 5 * 60_000L + 1_000L
        fx.engine.evaluate(diParsData(speed = 0, rain = 0), null); fx.engine.evaluate(diParsData(speed = 50, rain = 0), null)
        coVerify(timeout = 2_000, exactly = 2) { fx.ruleLogDao.insert(match { it.ruleId == 1L }) }

        fx.engine.onButtonPress(1); now += 2_000L; fx.engine.onButtonPress(1)
        coVerify(timeout = 2_000, exactly = 2) { fx.ruleLogDao.insert(match { it.ruleId == 2L }) }
    }

    @Test
    fun `time_of_day trigger without GPS returns unknown and seeds cleanly on first GPS fix without false firing`() = runBlocking {
        val loc = locationAt(53.9, 27.56)
        val phase = SunTimeCalculator.currentPhase(loc).name
        val rule = simpleRule(1, listOf(TriggerDef("", "", "==", phase, phase, kind = "time_of_day")))
        val fx = createFixture({ listOf(rule) })

        lastLocationFlow.value = null
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        lastLocationFlow.value = loc
        fx.engine.evaluate(diParsData(), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
    }

    // --- Pre-release v5.2.0 audit regression tests ---

    @Test
    fun `AND rule fires once when first trigger rose while time_of_day had no GPS fix yet`() = runBlocking {
        val loc = locationAt(53.9, 27.56)
        val phase = SunTimeCalculator.currentPhase(loc).name
        val rule = simpleRule(1, listOf(paramTrigger("Gear", "==", "4"), TriggerDef("", "", "==", phase, phase, kind = "time_of_day"))).copy(triggerLogic = "AND")
        val fx = createFixture({ listOf(rule) })

        lastLocationFlow.value = null
        fx.engine.evaluate(diParsData(gear = 1), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        fx.engine.evaluate(diParsData(gear = 4), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        lastLocationFlow.value = loc
        fx.engine.evaluate(diParsData(gear = 4), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
        fx.engine.evaluate(diParsData(gear = 4), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    @Test
    fun `AND rule does not fire when first trigger was already true at startup and second answers later`() = runBlocking {
        val loc = locationAt(53.9, 27.56)
        val phase = SunTimeCalculator.currentPhase(loc).name
        val rule = simpleRule(1, listOf(paramTrigger("Gear", "==", "4"), TriggerDef("", "", "==", phase, phase, kind = "time_of_day"))).copy(triggerLogic = "AND")
        val fx = createFixture({ listOf(rule) })

        lastLocationFlow.value = null
        fx.engine.evaluate(diParsData(gear = 4), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
        lastLocationFlow.value = loc
        fx.engine.evaluate(diParsData(gear = 4), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
    }

    @Test
    fun `TriggerEdgeTracker reports seededFirstCheck when late sensor wakes up already true`() {
        val tracker = TriggerEdgeTracker()
        val trigger = TriggerDef("", "", "==", "NIGHT", "NIGHT", kind = "time_of_day")
        val first = tracker.onCheck(1L, 42, TriggerEdgeTracker.Check("AND", listOf(trigger), listOf(null), listOf(false), false, false, false))
        assertEquals(TriggerEdgeTracker.Edge(shouldFire = false, seededFirstCheck = false), first)
        val second = tracker.onCheck(1L, 42, TriggerEdgeTracker.Check("AND", listOf(trigger), listOf(true), listOf(true), true, false, false))
        assertEquals(TriggerEdgeTracker.Edge(shouldFire = false, seededFirstCheck = true), second)
    }

    @Test
    fun `AND rule does not fire and seeds when param drops to null on the tick late sensor wakes up true`() = runBlocking {
        val tracker = TriggerEdgeTracker()
        val triggers = listOf(paramTrigger("Gear", "==", "4"), TriggerDef("", "", "==", "NIGHT", "NIGHT", kind = "time_of_day"))
        fun tick(r: List<Boolean?>, p: List<Boolean>, m: Boolean) = tracker.onCheck(1L, 99, TriggerEdgeTracker.Check("AND", triggers, r, p, m, false, false))
        assertEquals(TriggerEdgeTracker.Edge(shouldFire = false, seededFirstCheck = false), tick(listOf(true, null), listOf(true, false), false))
        assertEquals(TriggerEdgeTracker.Edge(shouldFire = false, seededFirstCheck = false), tick(listOf(null, true), listOf(false, true), false))
        assertEquals(TriggerEdgeTracker.Edge(shouldFire = false, seededFirstCheck = true), tick(listOf(true, true), listOf(true, true), true))
        assertEquals(TriggerEdgeTracker.Edge(shouldFire = false, seededFirstCheck = false), tick(listOf(true, true), listOf(true, true), true))
        val loc = locationAt(53.9, 27.56); val phase = SunTimeCalculator.currentPhase(loc).name
        val rule = simpleRule(1, listOf(paramTrigger("Gear", "==", "4"), TriggerDef("", "", "==", phase, phase, kind = "time_of_day"))).copy(triggerLogic = "AND")
        val fx = createFixture({ listOf(rule) })
        lastLocationFlow.value = null; fx.engine.evaluate(diParsData(gear = 4), null)
        lastLocationFlow.value = loc; fx.engine.evaluate(diParsData(gear = null), null); fx.engine.evaluate(diParsData(gear = 4), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }
    }
}
