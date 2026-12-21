package com.bydmate.app.data.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.RuleLogEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Stage3ReviewRegressionsTest {

    private fun paramTrigger(param: String, op: String, value: String, holdSeconds: Int = 0) = TriggerDef(
        param = param,
        chineseName = "",
        operator = op,
        value = value,
        displayName = param,
        kind = "param",
        holdSeconds = holdSeconds,
    )

    private fun internetCondition(value: String = "1") = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = value,
        displayName = "internet",
        kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
    )

    private fun waitAction(
        condition: TriggerDef = internetCondition("1"),
        timeoutSeconds: Int = 30,
        onTimeout: String = WaitConditionAction.ON_TIMEOUT_STOP,
    ) = ActionDef(
        command = WaitConditionAction.KIND,
        displayName = "wait",
        kind = WaitConditionAction.KIND,
        payload = WaitConditionSpec(condition, timeoutSeconds, onTimeout).toJson(),
    )

    private suspend fun awaitTrue(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) delay(5L)
        }
    }

    private class Fixture(
        val engine: AutomationEngine,
        val ruleDao: RuleDao,
        val ruleLogDao: RuleLogDao,
        val dispatcher: ActionDispatcher,
        val powerOffWiper: PowerOffWiperRule,
        val logs: MutableList<RuleLogEntity>,
    )

    private fun createFixture(
        enabledProvider: () -> List<RuleEntity>,
        byIdProvider: (Long) -> RuleEntity? = { id -> enabledProvider().firstOrNull { it.id == id } },
        onlineProvider: () -> Boolean = { false },
    ): Fixture {
        val logs = Collections.synchronizedList(mutableListOf<RuleLogEntity>())
        val ruleDao = mockk<RuleDao>(relaxed = true) {
            coEvery { getEnabled() } answers { enabledProvider() }
            coEvery { getById(any()) } answers { byIdProvider(firstArg()) }
        }
        val ruleLogDao = mockk<RuleLogDao>(relaxed = true) {
            coEvery { insert(any()) } answers {
                logs += firstArg<RuleLogEntity>()
                logs.size.toLong()
            }
        }
        val dispatcher = mockk<ActionDispatcher>(relaxed = true) {
            coEvery { dispatch(any(), any()) } returns DispatchResult(true)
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
            placeRepository = mockk<PlaceRepository> { coEvery { getAllSnapshot() } returns emptyList() },
            networkAvailableMonitor = netMon,
            context = ctx,
            appStrings = AppStrings(ctx),
            powerOffWiper = powerOffWiper,
        ).apply {
            interactiveProvider = { true }
            waitPollMs = 10L
        }
        return Fixture(engine, ruleDao, ruleLogDao, dispatcher, powerOffWiper, logs)
    }

    private fun waitRule(id: Long, actions: List<ActionDef>, timeoutSeconds: Int = 30) = RuleEntity(
        id = id,
        name = "rule-$id",
        triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
        actions = ActionDef.listToJson(listOf(waitAction(timeoutSeconds = timeoutSeconds)) + actions),
        cooldownSeconds = 0,
    )

    private fun onceAtRule(id: Long, momentValue: String, actions: List<ActionDef>) = RuleEntity(
        id = id,
        name = "once-$id",
        triggers = TriggerDef.listToJson(
            listOf(TriggerDef(OneShotTrigger.PARAM, "", "==", momentValue, "once", kind = OneShotTrigger.KIND)),
        ),
        actions = ActionDef.listToJson(actions),
        cooldownSeconds = 0,
    )

    private fun baseShareJson(): JSONObject {
        val rule = SharedRule.fromEntity(
            RuleEntity(
                name = "hold-check",
                triggers = TriggerDef.listToJson(listOf(paramTrigger("Speed", ">", "10", holdSeconds = 5))),
                actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
            ),
        )
        return JSONObject(RuleShare.exportJson(rule, "5.2.0"))
    }

    private fun runHoldEdgeCycle(logic: String) {
        val hold = TriggerHoldTracker()
        val edge = TriggerEdgeTracker()
        val trig = paramTrigger("Rain", ">", "0", holdSeconds = 10)
        fun step(raw: Boolean?, t: Long): Boolean {
            val h = hold.evaluate(1L, 77, 0, 10, raw, t)
            val ans = h ?: false
            return edge.onCheck(
                1L, 77,
                TriggerEdgeTracker.Check(logic, listOf(trig), listOf(h), listOf(ans), ans, false, false),
            ).shouldFire
        }
        assertFalse(step(false, 0L))
        assertFalse(step(true, 5_000L))
        assertTrue(step(true, 15_000L))
        assertFalse(step(null, 20_000L))
        assertFalse("expected alreadyHeld reset after 12s null gap ($logic)", step(true, 32_000L))
        assertTrue("expected fresh edge after holding 10s again ($logic)", step(true, 42_000L))
    }

    // --- Finding 1: Disable/Edit/Delete during wait_condition without calling evaluate() ---

    @Test
    fun `disabling rule during wait_condition aborts without calling evaluate`() = runBlocking {
        val enabled = AtomicBoolean(true)
        val online = AtomicBoolean(false)
        val checks = AtomicInteger(0)
        val rule = waitRule(11L, listOf(ActionDef("车窗关闭", "Close")))
        val fx = createFixture(
            enabledProvider = { if (enabled.get()) listOf(rule) else emptyList() },
            byIdProvider = { id -> if (id == rule.id) rule.copy(enabled = enabled.get()) else null },
            onlineProvider = { checks.incrementAndGet(); online.get() },
        )

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)
        awaitTrue { checks.get() >= 2 }

        enabled.set(false)
        online.set(true)
        delay(80L)

        coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        coVerify(exactly = 0) { fx.ruleLogDao.insert(any()) }
    }

    @Test
    fun `editing rule during wait_condition aborts without calling evaluate`() = runBlocking {
        val online = AtomicBoolean(false)
        val checks = AtomicInteger(0)
        val rule = waitRule(12L, listOf(ActionDef("车窗关闭", "Close")))
        val stored = AtomicReference<RuleEntity?>(rule)
        val fx = createFixture(
            enabledProvider = { listOfNotNull(stored.get()) },
            byIdProvider = { id -> stored.get()?.takeIf { it.id == id } },
            onlineProvider = { checks.incrementAndGet(); online.get() },
        )

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)
        awaitTrue { checks.get() >= 2 }

        stored.set(rule.copy(actions = ActionDef.listToJson(listOf(waitAction(), ActionDef("车窗打开", "Open")))))
        online.set(true)
        delay(80L)

        coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗打开" }, any()) }
        coVerify(exactly = 0) { fx.ruleLogDao.insert(any()) }
    }

    @Test
    fun `deleting rule during wait_condition aborts without calling evaluate`() = runBlocking {
        val online = AtomicBoolean(false)
        val checks = AtomicInteger(0)
        val rule = waitRule(13L, listOf(ActionDef("车窗关闭", "Close")))
        val stored = AtomicReference<RuleEntity?>(rule)
        val fx = createFixture(
            enabledProvider = { listOfNotNull(stored.get()) },
            byIdProvider = { id -> stored.get()?.takeIf { it.id == id } },
            onlineProvider = { checks.incrementAndGet(); online.get() },
        )

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)
        awaitTrue { checks.get() >= 2 }

        stored.set(null)
        online.set(true)
        delay(80L)

        coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        coVerify(exactly = 0) { fx.ruleLogDao.insert(any()) }
    }

    @Test
    fun `once_at rule self-disabling on fire completes wait_condition`() = runBlocking {
        val momentValue = OneShotTrigger.format(LocalDateTime.of(2026, 10, 1, 8, 30))
        val momentMs = OneShotTrigger.momentMs(momentValue)!!
        val rule = onceAtRule(14L, momentValue, listOf(waitAction(), ActionDef("车窗关闭", "Close")))
        val stored = AtomicReference(rule)
        val online = AtomicBoolean(false)
        val checks = AtomicInteger(0)
        val fx = createFixture(
            enabledProvider = { stored.get().takeIf { it.enabled }?.let(::listOf).orEmpty() },
            byIdProvider = { id -> stored.get().takeIf { it.id == id } },
            onlineProvider = { checks.incrementAndGet(); online.get() },
        )
        fx.engine.nowMs = { momentMs + 1_000L }
        coEvery { fx.ruleDao.setEnabled(14L, false) } answers {
            stored.set(stored.get().copy(enabled = false))
        }

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        awaitTrue { checks.get() >= 2 }
        assertFalse(stored.get().enabled)

        online.set(true)
        coVerify(timeout = 2_000, exactly = 1) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
    }

    @Test
    fun `once_at rule edited during wait_condition aborts without dispatching`() = runBlocking {
        val momentValue = OneShotTrigger.format(LocalDateTime.of(2026, 10, 1, 8, 30))
        val momentMs = OneShotTrigger.momentMs(momentValue)!!
        val rule = onceAtRule(15L, momentValue, listOf(waitAction(), ActionDef("车窗关闭", "Close")))
        val stored = AtomicReference(rule)
        val online = AtomicBoolean(false)
        val checks = AtomicInteger(0)
        val fx = createFixture(
            enabledProvider = { stored.get().takeIf { it.enabled }?.let(::listOf).orEmpty() },
            byIdProvider = { id -> stored.get().takeIf { it.id == id } },
            onlineProvider = { checks.incrementAndGet(); online.get() },
        )
        fx.engine.nowMs = { momentMs + 1_000L }
        coEvery { fx.ruleDao.setEnabled(15L, false) } answers {
            stored.set(stored.get().copy(enabled = false))
        }

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        awaitTrue { checks.get() >= 2 }

        stored.set(stored.get().copy(actions = ActionDef.listToJson(listOf(waitAction(), ActionDef("车窗打开", "Open")))))
        online.set(true)
        delay(80L)

        coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗打开" }, any()) }
    }

    // --- Finding 2: cancelAllRuns() stops remaining manual rules + concurrent launch/cancelAll ---

    @Test
    fun `cancelAllRuns during first button rule wait stops second button rule from starting`() = runBlocking {
        val btnTrigger = TriggerDef.listToJson(
            listOf(TriggerDef("button_press", "", "==", "1", "Btn", kind = "button_press")),
        )
        val rule1 = RuleEntity(
            id = 21L,
            name = "btn-1",
            triggers = btnTrigger,
            actions = ActionDef.listToJson(listOf(waitAction(timeoutSeconds = 60), ActionDef("车窗关闭", "Close"))),
            cooldownSeconds = 0,
        )
        val rule2 = RuleEntity(
            id = 22L,
            name = "btn-2",
            triggers = btnTrigger,
            actions = ActionDef.listToJson(listOf(ActionDef("车窗打开", "Open"))),
            cooldownSeconds = 0,
        )
        val online = AtomicBoolean(false)
        val checks = AtomicInteger(0)
        val fx = createFixture(
            enabledProvider = { listOf(rule1, rule2) },
            onlineProvider = { checks.incrementAndGet(); online.get() },
        )

        val pressJob = launch { fx.engine.onButtonPress(1) }
        awaitTrue { checks.get() >= 2 }

        fx.engine.cancelAllRuns()
        withTimeout(2_000L) { pressJob.join() }
        online.set(true)
        delay(80L)

        coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗打开" }, any()) }
    }

    @Test
    fun `RuleRuns concurrent launch and cancelAll leaves no orphaned active runs`() = runBlocking {
        val runs = RuleRuns()
        val rule = waitRule(25L, listOf(ActionDef("车窗关闭", "Close")))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val jobs = Collections.synchronizedList(mutableListOf<Job>())
            val cancelTask = launch(Dispatchers.Default) {
                repeat(40) { runs.cancelAll(); delay(1L) }
            }
            val launchJobs = (1..50).map {
                launch(Dispatchers.Default) {
                    jobs += runs.launch(scope, rule) { CompletableDeferred<Unit>().await() }
                }
            }
            launchJobs.forEach { it.join() }
            cancelTask.join()
            runs.cancelAll()
            withTimeout(2_000L) { jobs.forEach { it.join() } }
            assertEquals(0, runs.count(rule.id))
            assertTrue(jobs.all { it.isCompleted })
        } finally {
            scope.cancel()
        }
    }

    // --- Finding 3: Single null gap threshold in TriggerHoldTracker ---

    @Test
    fun `TriggerHoldTracker single null gap under 10s preserves partial hold while 10s or more resets`() {
        val tracker = TriggerHoldTracker()
        // Case A: 9_999 ms gap preserves 6s accumulated hold.
        assertEquals(false, tracker.evaluate(1L, 30, 0, 10, false, 0L))
        assertEquals(false, tracker.evaluate(1L, 30, 0, 10, true, 3_000L))
        assertEquals(false, tracker.evaluate(1L, 30, 0, 10, true, 9_000L))
        assertNull(tracker.evaluate(1L, 30, 0, 10, null, 12_000L))
        assertEquals(false, tracker.evaluate(1L, 30, 0, 10, true, 21_999L))
        assertEquals(true, tracker.evaluate(1L, 30, 0, 10, true, 25_999L))

        // Case B: 10_000 ms gap resets accumulated hold.
        assertEquals(false, tracker.evaluate(2L, 31, 0, 10, false, 0L))
        assertEquals(false, tracker.evaluate(2L, 31, 0, 10, true, 3_000L))
        assertEquals(false, tracker.evaluate(2L, 31, 0, 10, true, 9_000L))
        assertNull(tracker.evaluate(2L, 31, 0, 10, null, 12_000L))
        assertEquals(false, tracker.evaluate(2L, 31, 0, 10, true, 22_000L))
        assertEquals(false, tracker.evaluate(2L, 31, 0, 10, true, 26_000L))

        // Case C: 12_000 ms gap resets accumulated hold.
        assertEquals(false, tracker.evaluate(3L, 32, 0, 10, false, 0L))
        assertEquals(false, tracker.evaluate(3L, 32, 0, 10, true, 3_000L))
        assertEquals(false, tracker.evaluate(3L, 32, 0, 10, true, 9_000L))
        assertNull(tracker.evaluate(3L, 32, 0, 10, null, 12_000L))
        assertEquals(false, tracker.evaluate(3L, 32, 0, 10, true, 24_000L))
        assertEquals(false, tracker.evaluate(3L, 32, 0, 10, true, 28_000L))
    }

    @Test
    fun `TriggerHoldTracker resets alreadyHeld after single null gap of 10s or more with TriggerEdgeTracker`() {
        runHoldEdgeCycle("AND")
        runHoldEdgeCycle("OR")
    }

    // --- Finding 4: power_off rule honors holdSeconds on companion param trigger ---

    @Test
    fun `powerOffWiper rule enforces holdSeconds on param trigger`() = runBlocking {
        val elapsed = AtomicLong(0L)
        val rule = RuleEntity(
            id = 41L,
            name = "wipers-frost-hold",
            triggers = TriggerDef.listToJson(
                listOf(
                    TriggerDef("", "", "", "", "off", kind = PowerOffWiperRule.KIND),
                    paramTrigger("ExtTemp", "<", "0", holdSeconds = 30),
                ),
            ),
            actions = ActionDef.listToJson(listOf(ActionDef(PowerOffWiperRule.ACTION, "up"))),
        )
        val fx = createFixture(enabledProvider = { listOf(rule) })
        fx.engine.elapsedMs = { elapsed.get() }

        fx.engine.evaluate(diParsData(exteriorTemp = 5), null)
        assertFalse(fx.powerOffWiper.wanted)

        elapsed.set(5_000L)
        fx.engine.evaluate(diParsData(exteriorTemp = -2), null)
        assertFalse(fx.powerOffWiper.wanted)

        elapsed.set(15_000L)
        fx.engine.evaluate(diParsData(exteriorTemp = -2), null)
        assertFalse(fx.powerOffWiper.wanted)

        elapsed.set(35_000L)
        fx.engine.evaluate(diParsData(exteriorTemp = -2), null)
        assertTrue(fx.powerOffWiper.wanted)
    }

    // --- Finding 5: WaitConditionRunner enforces deadline after pause ---

    @Test
    fun `WaitConditionRunner times out when clock jumps past deadline during pause even if condition becomes true`() = runBlocking {
        val elapsed = AtomicLong(0L)
        val conditionMet = AtomicBoolean(false)
        val spec = WaitConditionSpec(
            condition = internetCondition("1"),
            timeoutSeconds = 5,
            onTimeout = WaitConditionAction.ON_TIMEOUT_STOP,
        )
        val outcome = WaitConditionRunner.await(
            spec = spec,
            pollMs = 10L,
            elapsedMs = { elapsed.get() },
            onTick = {
                elapsed.set(6_000L)
                conditionMet.set(true)
            },
            evaluate = { if (conditionMet.get()) ConstraintEval.PASS else ConstraintEval.FAIL },
        )
        assertEquals(WaitOutcome.TIMED_OUT_STOP, outcome)
    }

    // --- Finding 6: Strict integer/string parsing in WaitConditionSpec and RuleShare ---

    @Test
    fun `WaitConditionSpec rejects fractional, string or boolean timeoutSeconds and non-string onTimeout`() {
        val condJson = internetCondition("1").toJson()
        val badPayloads = listOf(
            JSONObject().put("condition", condJson).put("timeoutSeconds", 300.9).put("onTimeout", "stop"),
            JSONObject().put("condition", condJson).put("timeoutSeconds", 30.5).put("onTimeout", "stop"),
            JSONObject().put("condition", condJson).put("timeoutSeconds", "30").put("onTimeout", "stop"),
            JSONObject().put("condition", condJson).put("timeoutSeconds", true).put("onTimeout", "stop"),
            JSONObject().put("condition", condJson).put("timeoutSeconds", 30).put("onTimeout", 123),
        )
        badPayloads.forEach { json ->
            assertNull("parseRaw should reject $json", WaitConditionSpec.parseRaw(json.toString()))
            assertNull("fromJson should reject $json", WaitConditionSpec.fromJson(json.toString()))
        }
    }

    @Test
    fun `RuleShare rejects non-integer holdSeconds and accepts absent holdSeconds as 0`() {
        val badValues: List<Any> = listOf("abc", 10.5, -0.5, JSONObject.NULL, true)
        badValues.forEach { bad ->
            val json = baseShareJson()
            json.getJSONObject("rule").getJSONArray("triggers").getJSONObject(0).put("holdSeconds", bad)
            val result = RuleShare.parse(json.toString(), "Звонок")
            assertEquals("expected Invalid for holdSeconds=$bad", RuleParseResult.Invalid, result)
        }

        val absent = baseShareJson()
        absent.getJSONObject("rule").getJSONArray("triggers").getJSONObject(0).remove("holdSeconds")
        val ok = RuleShare.parse(absent.toString(), "Звонок") as RuleParseResult.Ok
        assertEquals(0, ok.rule.triggers.single().holdSeconds)
    }
}
