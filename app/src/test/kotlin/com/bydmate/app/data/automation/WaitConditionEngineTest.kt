package com.bydmate.app.data.automation

import android.content.Context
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
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WaitConditionEngineTest {

    private fun paramTrigger(param: String, op: String, value: String) = TriggerDef(
        param = param,
        chineseName = "",
        operator = op,
        value = value,
        displayName = param,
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
        timeoutSeconds: Int = WaitConditionAction.DEFAULT_TIMEOUT_SECONDS,
        onTimeout: String = WaitConditionAction.ON_TIMEOUT_STOP,
    ): ActionDef {
        val spec = WaitConditionSpec(
            condition = condition,
            timeoutSeconds = timeoutSeconds,
            onTimeout = onTimeout,
        )
        return ActionDef(
            command = WaitConditionAction.KIND,
            displayName = "wait",
            kind = WaitConditionAction.KIND,
            payload = spec.toJson(),
        )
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
            waitPollMs = 10L
        }
        return Fixture(engine, ruleDao, ruleLogDao, dispatcher, logs)
    }

    @Test
    fun `WaitConditionSpec round-trips JSON and rejects invalid timeout, onTimeout, event kind and exact schedule`() {
        val valid = WaitConditionSpec(
            condition = internetCondition("1"),
            timeoutSeconds = 30,
            onTimeout = WaitConditionAction.ON_TIMEOUT_STOP,
        )
        val parsed = WaitConditionSpec.fromJson(valid.toJson())
        assertNotNull(parsed)
        assertEquals(valid.timeoutSeconds, parsed!!.timeoutSeconds)
        assertEquals(valid.onTimeout, parsed.onTimeout)
        assertEquals(AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED, parsed.condition.kind)
        assertEquals("1", parsed.condition.value)

        assertNull(WaitConditionSpec.fromJson(null))
        assertNull(WaitConditionSpec.fromJson(""))
        assertNull(WaitConditionSpec.fromJson("{not-json"))
        assertNull(WaitConditionSpec.fromJson("""{"timeoutSeconds":30,"onTimeout":"stop"}"""))

        assertNull(
            WaitConditionSpec.fromJson(
                WaitConditionSpec(internetCondition("1"), timeoutSeconds = 4, onTimeout = WaitConditionAction.ON_TIMEOUT_STOP).toJson(),
            ),
        )
        assertNull(
            WaitConditionSpec.fromJson(
                WaitConditionSpec(internetCondition("1"), timeoutSeconds = 301, onTimeout = WaitConditionAction.ON_TIMEOUT_STOP).toJson(),
            ),
        )
        assertNull(
            WaitConditionSpec.fromJson(
                WaitConditionSpec(internetCondition("1"), timeoutSeconds = 30, onTimeout = "boom").toJson(),
            ),
        )

        val eventTrigger = TriggerDef("button_press", "", "==", "1", "Btn", kind = "button_press")
        assertNull(WaitConditionSpec.fromJson(WaitConditionSpec(eventTrigger, 30, WaitConditionAction.ON_TIMEOUT_STOP).toJson()))

        val exactSchedule = TriggerDef(
            param = "",
            chineseName = "",
            operator = "==",
            value = ScheduleSpec(480, 480, emptySet()).toJson(),
            displayName = "08:00",
            kind = "time_range",
        )
        assertNull(WaitConditionSpec.fromJson(WaitConditionSpec(exactSchedule, 30, WaitConditionAction.ON_TIMEOUT_STOP).toJson()))
    }

    @Test
    fun `wait_condition passes immediately when condition is already true`() = runBlocking {
        val nextAction = ActionDef("车窗关闭", "Close")
        val rule = RuleEntity(
            id = 1,
            name = "wait-immediate",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            actions = ActionDef.listToJson(listOf(waitAction(internetCondition("1"), timeoutSeconds = 30), nextAction)),
            cooldownSeconds = 0,
        )
        val checks = AtomicInteger(0)
        val fx = createFixture(
            rulesProvider = { listOf(rule) },
            onlineProvider = {
                checks.incrementAndGet()
                true
            },
        )

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)

        coVerify(timeout = 2_000, exactly = 1) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertTrue(fx.logs.single().success)
        assertEquals(1, checks.get())
    }

    @Test
    fun `wait_condition waits until condition becomes true then executes next action`() = runBlocking {
        val online = AtomicBoolean(false)
        val rule = RuleEntity(
            id = 2,
            name = "wait-poll",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            actions = ActionDef.listToJson(
                listOf(
                    waitAction(internetCondition("1"), timeoutSeconds = 30, onTimeout = WaitConditionAction.ON_TIMEOUT_STOP),
                    ActionDef("车窗关闭", "Close"),
                ),
            ),
            cooldownSeconds = 0,
        )
        val fx = createFixture(
            rulesProvider = { listOf(rule) },
            onlineProvider = { online.get() },
        )

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)

        delay(30L)
        coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }

        online.set(true)

        coVerify(timeout = 2_000, exactly = 1) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertTrue(fx.logs.single().success)
    }

    @Test
    fun `wait_condition timeout with onTimeout stop aborts remaining actions and logs failure`() = runBlocking {
        val elapsed = AtomicLong(1_000L)
        val onlineChecks = AtomicInteger(0)
        val rule = RuleEntity(
            id = 3,
            name = "wait-timeout-stop",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            actions = ActionDef.listToJson(
                listOf(
                    waitAction(internetCondition("1"), timeoutSeconds = 5, onTimeout = WaitConditionAction.ON_TIMEOUT_STOP),
                    ActionDef("车窗关闭", "Close"),
                ),
            ),
            cooldownSeconds = 0,
        )
        val fx = createFixture(
            rulesProvider = { listOf(rule) },
            onlineProvider = {
                if (onlineChecks.incrementAndGet() >= 2) {
                    elapsed.set(7_000L)
                }
                false
            },
        )
        fx.engine.elapsedMs = { elapsed.get() }

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)

        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        assertFalse(fx.logs.single().success)
    }

    @Test
    fun `wait_condition timeout with onTimeout continue proceeds to next action`() = runBlocking {
        val elapsed = AtomicLong(1_000L)
        val onlineChecks = AtomicInteger(0)
        val rule = RuleEntity(
            id = 4,
            name = "wait-timeout-continue",
            triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
            actions = ActionDef.listToJson(
                listOf(
                    waitAction(internetCondition("1"), timeoutSeconds = 5, onTimeout = WaitConditionAction.ON_TIMEOUT_CONTINUE),
                    ActionDef("车窗关闭", "Close"),
                ),
            ),
            cooldownSeconds = 0,
        )
        val fx = createFixture(
            rulesProvider = { listOf(rule) },
            onlineProvider = {
                if (onlineChecks.incrementAndGet() >= 2) {
                    elapsed.set(7_000L)
                }
                false
            },
        )
        fx.engine.elapsedMs = { elapsed.get() }

        fx.engine.evaluate(diParsData(turnSignal = 1), null)
        fx.engine.evaluate(diParsData(turnSignal = 2), null)

        coVerify(timeout = 2_000, exactly = 1) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        assertTrue(fx.logs.single().success)
    }

    @Test
    fun `post-wait requirePark re-check fails closed when gear leaves P or liveData becomes null during wait`() = runBlocking {
        // Sub-case A: gear moves from P (1) to D (4) while waiting.
        run {
            val online = AtomicBoolean(false)
            val checks = AtomicInteger(0)
            val liveSnapshot = AtomicReference<DiParsData?>(diParsData(gear = 1, turnSignal = 2))
            val rule = RuleEntity(
                id = 5,
                name = "wait-park-changed",
                requirePark = true,
                triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
                actions = ActionDef.listToJson(
                    listOf(
                        waitAction(internetCondition("1"), timeoutSeconds = 30, onTimeout = WaitConditionAction.ON_TIMEOUT_STOP),
                        ActionDef("主驾打开100", "open"),
                    ),
                ),
                cooldownSeconds = 0,
            )
            val fx = createFixture(
                rulesProvider = { listOf(rule) },
                onlineProvider = {
                    checks.incrementAndGet()
                    online.get()
                },
            )
            fx.engine.liveData = { liveSnapshot.get() }

            fx.engine.evaluate(diParsData(gear = 1, turnSignal = 1), null)
            fx.engine.evaluate(diParsData(gear = 1, turnSignal = 2), null)
            awaitTrue { checks.get() >= 2 }

            liveSnapshot.set(diParsData(gear = 4, turnSignal = 2))
            online.set(true)

            coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
            coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "主驾打开100" }, any()) }
            assertFalse("expected failure when gear left P", fx.logs.single().success)
        }

        // Sub-case B: liveData becomes null while waiting.
        run {
            val online = AtomicBoolean(false)
            val checks = AtomicInteger(0)
            val liveSnapshot = AtomicReference<DiParsData?>(diParsData(gear = 1, turnSignal = 2))
            val rule = RuleEntity(
                id = 6,
                name = "wait-park-null",
                requirePark = true,
                triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
                actions = ActionDef.listToJson(
                    listOf(
                        waitAction(internetCondition("1"), timeoutSeconds = 30, onTimeout = WaitConditionAction.ON_TIMEOUT_STOP),
                        ActionDef("主驾打开100", "open"),
                    ),
                ),
                cooldownSeconds = 0,
            )
            val fx = createFixture(
                rulesProvider = { listOf(rule) },
                onlineProvider = {
                    checks.incrementAndGet()
                    online.get()
                },
            )
            fx.engine.liveData = { liveSnapshot.get() }

            fx.engine.evaluate(diParsData(gear = 1, turnSignal = 1), null)
            fx.engine.evaluate(diParsData(gear = 1, turnSignal = 2), null)
            awaitTrue { checks.get() >= 2 }

            liveSnapshot.set(null)
            online.set(true)

            coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
            coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "主驾打开100" }, any()) }
            assertFalse("expected failure when liveData became null", fx.logs.single().success)
        }
    }

    @Test
    fun `cancelAllRuns and rule disable abort an active wait_condition without running subsequent actions`() = runBlocking {
        // Sub-case A: cancelAllRuns() while waiting.
        run {
            val online = AtomicBoolean(false)
            val checks = AtomicInteger(0)
            val rule = RuleEntity(
                id = 7,
                name = "wait-cancel-all",
                triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
                actions = ActionDef.listToJson(
                    listOf(
                        waitAction(internetCondition("1"), timeoutSeconds = 60, onTimeout = WaitConditionAction.ON_TIMEOUT_STOP),
                        ActionDef("车窗关闭", "Close"),
                    ),
                ),
                cooldownSeconds = 0,
            )
            val fx = createFixture(
                rulesProvider = { listOf(rule) },
                onlineProvider = {
                    checks.incrementAndGet()
                    online.get()
                },
            )

            fx.engine.evaluate(diParsData(turnSignal = 1), null)
            fx.engine.evaluate(diParsData(turnSignal = 2), null)
            awaitTrue { checks.get() >= 2 }

            fx.engine.cancelAllRuns()
            delay(30L)
            online.set(true)
            delay(80L)

            coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        }

        // Sub-case B: rule removed from getEnabled() and evaluate() runs while waiting.
        run {
            val enabled = AtomicBoolean(true)
            val online = AtomicBoolean(false)
            val checks = AtomicInteger(0)
            val rule = RuleEntity(
                id = 8,
                name = "wait-disable-rule",
                triggers = TriggerDef.listToJson(listOf(paramTrigger("TurnSignal", "==", "2"))),
                actions = ActionDef.listToJson(
                    listOf(
                        waitAction(internetCondition("1"), timeoutSeconds = 60, onTimeout = WaitConditionAction.ON_TIMEOUT_STOP),
                        ActionDef("车窗关闭", "Close"),
                    ),
                ),
                cooldownSeconds = 0,
            )
            val fx = createFixture(
                rulesProvider = { if (enabled.get()) listOf(rule) else emptyList() },
                onlineProvider = {
                    checks.incrementAndGet()
                    online.get()
                },
            )

            fx.engine.evaluate(diParsData(turnSignal = 1), null)
            fx.engine.evaluate(diParsData(turnSignal = 2), null)
            awaitTrue { checks.get() >= 2 }

            enabled.set(false)
            fx.engine.evaluate(diParsData(turnSignal = 2), null)
            delay(30L)
            online.set(true)
            delay(80L)

            coVerify(exactly = 0) { fx.dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
        }
    }

    @Test
    fun `WaitConditionRunner skips early via skipSignal and returns MET`() = runBlocking {
        val spec = WaitConditionSpec(internetCondition("1"), timeoutSeconds = 60, onTimeout = WaitConditionAction.ON_TIMEOUT_STOP)
        val skip = CompletableDeferred<Unit>()
        val outcome = withTimeout(2_000L) {
            WaitConditionRunner.await(
                spec = spec,
                pollMs = 10L,
                elapsedMs = { 0L },
                onTick = { skip.complete(Unit) },
                skipSignal = skip,
                evaluate = { ConstraintEval.FAIL },
            )
        }
        assertEquals(WaitOutcome.MET, outcome)
    }
}
