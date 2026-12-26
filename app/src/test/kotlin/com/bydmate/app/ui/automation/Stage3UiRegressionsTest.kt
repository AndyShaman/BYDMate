package com.bydmate.app.ui.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.automation.ScheduleSpec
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class Stage3UiRegressionsTest {

    private val testDispatcher = StandardTestDispatcher()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val ruleDao = mockk<RuleDao>(relaxed = true)
    private val ruleLogDao = mockk<RuleLogDao>(relaxed = true)
    private val placeRepository = mockk<PlaceRepository>(relaxed = true)
    private val dispatcher = mockk<ActionDispatcher>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        ShadowToast.reset()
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

    private fun newViewModel(clock: () -> Long) = AutomationViewModel(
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
        it.elapsedNow = clock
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

    private fun waitAction(timeoutSeconds: Int = 5) = ActionDef(
        command = WaitConditionAction.KIND,
        displayName = "wait",
        kind = WaitConditionAction.KIND,
        payload = WaitConditionSpec(
            condition = internetCondition("1"),
            timeoutSeconds = timeoutSeconds,
            onTimeout = WaitConditionAction.ON_TIMEOUT_STOP,
        ).toJson(),
    )

    @Test
    fun `waitExactScheduleErrorRes returns localized error for exact schedule and null for range`() {
        val exact = TriggerDef("", "", "==", ScheduleSpec(480, 480, emptySet()).toJson(), "08:00", kind = "time_range")
        assertEquals(R.string.auto_ui_wait_exact_schedule, waitExactScheduleErrorRes(exact))

        listOf("ru", "be", "en", "es", "pl", "pt", "zh").forEach { lang ->
            LocalePreferences(ctx).setLanguage(lang)
            val text = ctx.appLocalizedContext().getString(R.string.auto_ui_wait_exact_schedule)
            assertTrue("blank error in $lang", text.isNotBlank())
            assertFalse("em-dash in $lang: $text", text.contains('—'))
        }

        val range = TriggerDef("", "", "==", ScheduleSpec(480, 540, emptySet()).toJson(), "08:00-09:00", kind = "time_range")
        assertNull(waitExactScheduleErrorRes(range))
        assertNull(waitExactScheduleErrorRes(internetCondition("1")))
    }

    @Test
    fun `AutomationViewModel testRun counts unexecuted tail actions when wait_condition stops on timeout`() {
        val calls = AtomicInteger(0)
        val vm = newViewModel { if (calls.incrementAndGet() <= 2) 0L else 6_000L }
        val lc = ctx.appLocalizedContext()
        val reason = lc.getString(R.string.auto_log_wait_timeout_stop, 5)

        vm.openNewRule()
        vm.updateEditing {
            copy(actions = listOf(waitAction(5), ActionDef("车窗关闭", "a2"), ActionDef("车窗关闭", "a3"), ActionDef("车窗关闭", "a4")))
        }
        vm.testRun()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(lc.getString(R.string.automation_test_run_failed, 4, 4, reason), ShadowToast.getTextOfLatestToast())

        ShadowToast.reset()
        calls.set(0)
        vm.updateEditing {
            copy(actions = listOf(ActionDef("车窗关闭", "a1"), waitAction(5), ActionDef("车窗关闭", "a3"), ActionDef("车窗关闭", "a4")))
        }
        vm.testRun()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(lc.getString(R.string.automation_test_run_failed, 3, 4, reason), ShadowToast.getTextOfLatestToast())
    }
}
