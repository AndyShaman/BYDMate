package com.bydmate.app.ui.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.OneShotTrigger
import com.bydmate.app.data.automation.PowerOffWiperRule
import com.bydmate.app.data.automation.RuleConstraints
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.repository.PlaceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class ConstraintsEditorLogicTest {

    private val testDispatcher = StandardTestDispatcher()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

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
    }

    @After
    fun tearDown() {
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
        testDispatcher.scheduler.advanceUntilIdle()
    }

    private fun param(name: String, op: String, value: String, displayName: String = name) =
        TriggerDef(param = name, chineseName = "", operator = op, value = value, displayName = displayName, kind = "param")

    private val button = newButtonPressTrigger(1)
    private val btConnected = TriggerDef(
        param = "Bluetooth",
        chineseName = "",
        operator = "==",
        value = "AA:BB:CC:DD:EE:FF",
        displayName = "Phone",
        kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
    )
    private val serviceStart = TriggerDef("ServiceStart", "", "==", "true", "", kind = "service_start")
    private val timeOfDay = TriggerDef("TimeOfDay", "", "==", "NIGHT", "", kind = "time_of_day")
    private val exactSchedule = TriggerDef("Schedule", "", "==", ScheduleSpec(480, 480, emptySet()).toJson(), "", kind = "time_range")
    private val oneShot = TriggerDef(OneShotTrigger.PARAM, "", "==", "2026-12-30T08:00", "", kind = OneShotTrigger.KIND)
    private val powerOff = TriggerDef("PowerOff", "", "==", "true", "", kind = PowerOffWiperRule.KIND)
    private val internet = TriggerDef(
        param = "InternetConnected",
        chineseName = "",
        operator = "==",
        value = "1",
        displayName = "",
        kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
    )
    private val closeWindows = ActionDef("车窗关闭", "Close")

    @Test
    fun `movableTriggerIndexes returns state triggers only under AND with event or BT or place triggers`() {
        val extTemp = param("ExtTemp", "<", "0")
        val speed = param("Speed", ">", "10")

        assertEquals(listOf(1), movableTriggerIndexes(listOf(button, extTemp), "AND"))
        assertEquals(emptyList<Int>(), movableTriggerIndexes(listOf(btConnected, extTemp), "AND"))
        assertEquals(emptyList<Int>(), movableTriggerIndexes(listOf(serviceStart, extTemp, timeOfDay), "AND"))
        assertEquals(emptyList<Int>(), movableTriggerIndexes(listOf(extTemp, speed), "AND"))
        assertEquals(emptyList<Int>(), movableTriggerIndexes(listOf(button, exactSchedule), "AND"))
    }

    @Test
    fun `movableTriggerIndexes returns emptyList under OR so button OR rain is never broken`() {
        val rain = param("Rain", ">", "0")

        assertEquals(emptyList<Int>(), movableTriggerIndexes(listOf(button, rain), "OR"))
        assertEquals(emptyList<Int>(), movableTriggerIndexes(listOf(btConnected, rain), "OR"))
    }

    @Test
    fun `defaultTriggerLogicOnAdd defaults to OR for 2nd trigger on new rule and preserves AND on existing or one-shot rule`() {
        val extTemp = param("ExtTemp", "<", "0")

        assertEquals("OR", defaultTriggerLogicOnAdd(EditingRule(isNew = true, triggerLogic = "AND", triggers = listOf(button)), extTemp))
        assertEquals("OR", defaultTriggerLogicOnAdd(EditingRule(isNew = true, triggerLogic = "AND", triggers = listOf(extTemp)), param("SOC", "<", "20")))

        assertEquals("AND", defaultTriggerLogicOnAdd(EditingRule(isNew = true, triggerLogic = "AND", triggers = listOf(oneShot)), extTemp))
        assertEquals("AND", defaultTriggerLogicOnAdd(EditingRule(isNew = true, triggerLogic = "AND", triggers = listOf(extTemp)), oneShot))
        assertEquals("AND", defaultTriggerLogicOnAdd(EditingRule(isNew = true, triggerLogic = "AND", triggers = listOf(powerOff)), extTemp))
        assertEquals("AND", defaultTriggerLogicOnAdd(EditingRule(isNew = true, triggerLogic = "AND", triggers = listOf(extTemp)), powerOff))

        assertEquals("AND", defaultTriggerLogicOnAdd(EditingRule(isNew = false, triggerLogic = "AND", triggers = listOf(extTemp)), button))
        assertEquals("AND", defaultTriggerLogicOnAdd(EditingRule(isNew = true, triggerLogic = "AND", triggers = emptyList()), extTemp))
        assertEquals("AND", defaultTriggerLogicOnAdd(EditingRule(isNew = true, triggerLogic = "AND", triggers = listOf(button, extTemp)), timeOfDay))
    }

    @Test
    fun `moveTriggersToConstraints moves movable param trigger into constraints and preserves button trigger`() {
        val extTemp = param("ExtTemp", "<", "0")
        val vm = newViewModel()
        vm.openNewRule()
        vm.updateEditing {
            copy(
                name = "Button in cold",
                triggerLogic = "AND",
                triggers = listOf(button, extTemp),
                actions = listOf(closeWindows),
                rawCorruptConstraints = "{corrupt",
            )
        }

        vm.moveTriggersToConstraints()

        val editing = vm.uiState.value.editing
        assertEquals(listOf(button), editing.triggers)
        assertEquals(listOf(extTemp), editing.constraints)
        assertNull(editing.rawCorruptConstraints)

        // Respect MAX_CONSTRAINTS: moving beyond 5 is a no-op.
        val full = List(RuleConstraints.MAX_CONSTRAINTS) { idx -> param("SOC", ">", "${idx + 10}") }
        vm.updateEditing {
            copy(
                triggers = listOf(button, extTemp),
                constraints = full,
            )
        }
        vm.moveTriggersToConstraints()
        assertEquals(listOf(button, extTemp), vm.uiState.value.editing.triggers)
        assertEquals(full, vm.uiState.value.editing.constraints)
    }

    @Test
    fun `saveRule refuses invalid constraints and saves valid constraints with catalog names`() {
        val inserted = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(inserted)) } returns 1L
        val vm = newViewModel()

        // Exact-minute time_range constraint is refused.
        vm.openNewRule()
        vm.updateEditing {
            copy(
                name = "Exact schedule constraint",
                triggers = listOf(button),
                actions = listOf(closeWindows),
                constraints = listOf(exactSchedule),
            )
        }
        vm.saveRule()
        assertNotNull(vm.uiState.value.editorError)
        coVerify(exactly = 0) { ruleDao.insert(any()) }

        // Blank BT constraint is refused.
        vm.updateEditing {
            copy(constraints = listOf(btConnected.copy(value = "")))
        }
        vm.saveRule()
        assertNotNull(vm.uiState.value.editorError)
        coVerify(exactly = 0) { ruleDao.insert(any()) }

        // More than MAX_CONSTRAINTS is refused.
        vm.updateEditing {
            copy(constraints = List(RuleConstraints.MAX_CONSTRAINTS + 1) { param("SOC", ">", "20") })
        }
        vm.saveRule()
        assertNotNull(vm.uiState.value.editorError)
        coVerify(exactly = 0) { ruleDao.insert(any()) }

        // List parameter with invalid operator in constraint is refused.
        vm.updateEditing {
            copy(constraints = listOf(param("Gear", ">", "1")))
        }
        vm.saveRule()
        assertNotNull(vm.uiState.value.editorError)
        coVerify(exactly = 0) { ruleDao.insert(any()) }

        // Valid constraints save with constraintLogic and normalized catalog displayName.
        val staleTemp = param("ExtTemp", "<", "0", displayName = "stale name")
        vm.updateEditing {
            copy(
                name = "Valid constrained rule",
                triggerLogic = "AND",
                triggers = listOf(button),
                actions = listOf(closeWindows),
                constraintLogic = "OR",
                constraints = listOf(staleTemp, internet),
            )
        }
        vm.saveRule()
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(vm.uiState.value.editorError)
        assertTrue(inserted.isCaptured)
        assertEquals("OR", inserted.captured.constraintLogic)
        val savedConstraints = TriggerDef.listFromJson(inserted.captured.constraints)
        assertEquals(2, savedConstraints.size)
        assertEquals(withCatalogName(staleTemp, ctx).displayName, savedConstraints[0].displayName)
        assertEquals(AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED, savedConstraints[1].kind)
    }
}
