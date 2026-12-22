package com.bydmate.app.ui.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.automation.RuleShare
import com.bydmate.app.data.automation.SharedRule
import com.bydmate.app.data.automation.WaitConditionAction
import com.bydmate.app.data.automation.WaitConditionSpec
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.service.TrackingService
import com.bydmate.app.util.appLocalizedContext
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class Stage3UiAndTestRunTest {

    private val testDispatcher = StandardTestDispatcher()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val zone = ZoneOffset.UTC
    private val now = LocalDateTime.of(2026, 9, 27, 10, 0).atZone(zone).toInstant().toEpochMilli()

    private val ruleDao = mockk<RuleDao>(relaxed = true)
    private val ruleLogDao = mockk<RuleLogDao>(relaxed = true)
    private val placeRepository = mockk<PlaceRepository>(relaxed = true)
    private val dispatcher = mockk<ActionDispatcher>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        LocalePreferences(ctx).setLanguage("ru")
        ctx.getSharedPreferences("automation", Context.MODE_PRIVATE).edit()
            .putBoolean("templates_inserted", true)
            .putBoolean("templates_tg_report_inserted", true)
            .putBoolean("templates_wiper_off_inserted", true)
            .commit()
        every { ruleDao.getAll() } returns MutableStateFlow<List<RuleEntity>>(emptyList())
        every { ruleLogDao.getRecent(any()) } returns flowOf(emptyList())
        every { ruleLogDao.getLastPerRule() } returns flowOf(emptyList())
        every { placeRepository.getAll() } returns MutableStateFlow<List<PlaceEntity>>(emptyList())
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(success = true)
        TrackingService.liveOnlineProvider = { false }
    }

    @After
    fun tearDown() {
        TrackingService.liveOnlineProvider = { false }
        Dispatchers.resetMain()
    }

    private fun newViewModel() = AutomationViewModel(
        ruleDao = ruleDao,
        ruleLogDao = ruleLogDao,
        placeRepository = placeRepository,
        vehicleApi = mockk(relaxed = true),
        actionDispatcher = dispatcher,
        settingsRepository = mockk(relaxed = true),
        context = ctx,
    ).also {
        it.ioDispatcher = testDispatcher
        it.waitPollMs = 10L
        testDispatcher.scheduler.advanceUntilIdle()
    }

    private fun internetCondition(value: String = "1") = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = value,
        displayName = "Internet",
        kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
    )

    private fun waitAction(condition: TriggerDef, timeoutSeconds: Int = 60) = ActionDef(
        command = WaitConditionAction.KIND,
        displayName = "wait",
        kind = WaitConditionAction.KIND,
        payload = WaitConditionSpec(
            condition = condition,
            timeoutSeconds = timeoutSeconds,
            onTimeout = WaitConditionAction.ON_TIMEOUT_STOP,
        ).toJson(),
    )

    @Test
    fun `AutomationViewModel testRun displays testWaitBanner and skipTestWait proceeds immediately to next action`() {
        val vm = newViewModel()
        vm.openNewRule()
        vm.updateEditing {
            copy(
                actions = listOf(
                    waitAction(internetCondition("1"), timeoutSeconds = 60),
                    ActionDef("车窗关闭", "Close"),
                ),
            )
        }

        vm.testRun()
        testDispatcher.scheduler.advanceTimeBy(20L)
        testDispatcher.scheduler.runCurrent()

        val banner = vm.uiState.value.testWaitBanner
        assertNotNull(banner)
        assertEquals(1, banner!!.step)
        assertEquals(2, banner.totalSteps)
        assertTrue(banner.conditionText.isNotBlank())
        assertTrue(banner.remainingSeconds in 1..60)
        assertTrue(vm.uiState.value.testRunning)

        vm.skipTestWait()
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(vm.uiState.value.testWaitBanner)
        assertFalse(vm.uiState.value.testRunning)
        coVerify(exactly = 1) { dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
    }

    @Test
    fun `AutomationViewModel testRun cancelTestRun aborts wait_condition without dispatching next action`() {
        val vm = newViewModel()
        vm.openNewRule()
        vm.updateEditing {
            copy(
                actions = listOf(
                    waitAction(internetCondition("1"), timeoutSeconds = 60),
                    ActionDef("车窗关闭", "Close"),
                ),
            )
        }

        vm.testRun()
        testDispatcher.scheduler.advanceTimeBy(20L)
        testDispatcher.scheduler.runCurrent()
        assertNotNull(vm.uiState.value.testWaitBanner)

        vm.cancelTestRun()
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(vm.uiState.value.testWaitBanner)
        assertFalse(vm.uiState.value.testRunning)
        coVerify(exactly = 0) { dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
    }

    @Test
    fun `AutomationViewModel resolveImportWaitPlace resolves place inside wait_condition and enables import`() {
        val vm = newViewModel()
        val placeWait = TriggerDef(
            param = "",
            chineseName = "",
            operator = "==",
            value = "",
            displayName = "Въезд в «Дача»",
            kind = "place_enter",
            placeId = 11L,
            placeName = "Дача",
        )
        val rule = SharedRule.fromEntity(
            RuleEntity(
                name = "WaitPlaceImport",
                triggers = TriggerDef.listToJson(listOf(TriggerDef("Speed", "车速", ">", "10", "Speed", kind = "param"))),
                actions = ActionDef.listToJson(
                    listOf(
                        waitAction(placeWait, timeoutSeconds = 30),
                        ActionDef("车窗关闭", "Close"),
                    ),
                ),
            ),
        )
        val file = File.createTempFile("rule-wait-v3-", ".json", ctx.cacheDir)
        try {
            file.writeText(RuleShare.exportJson(rule, "5.2.0"))
            vm.pickImportFile(file)
            testDispatcher.scheduler.advanceUntilIdle()

            val draft = vm.uiState.value.importDraft
            assertNotNull(draft)
            assertEquals(listOf(0), draft!!.rule.unresolvedWaitPlaceIndexes())
            assertTrue(draft.rule.hasUnresolved())

            vm.resolveImportWaitPlace(
                draft.token,
                0,
                PlaceEntity(id = 42L, name = "Дача", lat = 54.0, lon = 27.0),
            )
            val updated = vm.uiState.value.importDraft!!
            val updatedSpec = WaitConditionSpec.fromJson(updated.rule.actions[0].payload)
            assertEquals(42L, updatedSpec!!.condition.placeId)
            assertEquals(emptyList<Int>(), updated.rule.unresolvedWaitPlaceIndexes())
            assertFalse(updated.rule.hasUnresolved())

            vm.setImportEnableNow(true)
            assertTrue(vm.uiState.value.importDraft!!.enableNow)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `RuleText and RuleImportSummary format wait_condition action and trigger holdSeconds in RU and EN`() {
        val wait = waitAction(internetCondition("1"), timeoutSeconds = 30)
        val plainTrigger = TriggerDef("Rain", "", ">", "0", "Rain", kind = "param", holdSeconds = 0)
        val holdTrigger = plainTrigger.copy(holdSeconds = 10)

        LocalePreferences(ctx).setLanguage("ru")
        val ruLc = ctx.appLocalizedContext()
        val ruWaitAction = actionText(wait, ruLc)
        val ruWaitSummary = RuleImportSummary.action(wait, ctx)
        val ruPlainCond = conditionText(plainTrigger, ruLc, now, zone)
        val ruHoldCond = conditionText(holdTrigger, ruLc, now, zone)
        val ruPlainSummary = RuleImportSummary.trigger(plainTrigger, ctx, now, zone)
        val ruHoldSummary = RuleImportSummary.trigger(holdTrigger, ctx, now, zone)

        assertTrue(ruWaitAction, ruWaitAction.contains("30"))
        assertTrue(ruWaitSummary, ruWaitSummary.contains("30"))
        assertTrue(ruHoldCond, ruHoldCond.contains("10"))
        assertNotEquals(ruPlainCond, ruHoldCond)
        assertTrue(ruHoldSummary, ruHoldSummary.contains("10"))
        assertNotEquals(ruPlainSummary, ruHoldSummary)

        LocalePreferences(ctx).setLanguage("en")
        val enLc = ctx.appLocalizedContext()
        val enWaitAction = actionText(wait, enLc)
        val enWaitSummary = RuleImportSummary.action(wait, ctx)
        val enPlainCond = conditionText(plainTrigger, enLc, now, zone)
        val enHoldCond = conditionText(holdTrigger, enLc, now, zone)
        val enPlainSummary = RuleImportSummary.trigger(plainTrigger, ctx, now, zone)
        val enHoldSummary = RuleImportSummary.trigger(holdTrigger, ctx, now, zone)

        assertTrue(enWaitAction, enWaitAction.contains("30"))
        assertTrue(enWaitSummary, enWaitSummary.contains("30"))
        assertNotEquals(ruWaitAction, enWaitAction)
        assertNotEquals(ruWaitSummary, enWaitSummary)
        assertTrue(enHoldCond, enHoldCond.contains("10"))
        assertNotEquals(enPlainCond, enHoldCond)
        assertTrue(enHoldSummary, enHoldSummary.contains("10"))
        assertNotEquals(enPlainSummary, enHoldSummary)
    }
}
