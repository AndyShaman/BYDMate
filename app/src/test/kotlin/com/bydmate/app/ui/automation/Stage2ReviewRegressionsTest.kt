package com.bydmate.app.ui.automation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DriveModeCondition
import com.bydmate.app.data.automation.SharedRule
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.vehicle.DriveMode
import com.bydmate.app.util.appLocalizedContext
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class Stage2ReviewRegressionsTest {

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

    private val serviceStart = TriggerDef("ServiceStart", "", "==", "true", "", kind = "service_start")
    private val internet = TriggerDef(
        param = "InternetConnected",
        chineseName = "",
        operator = "==",
        value = "1",
        displayName = "",
        kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
    )
    private val closeWindows = ActionDef("车窗关闭", "Close")

    // S2-F1 (P1)
    @Test
    fun `canMoveTriggersToConstraints and moveTriggersToConstraints refuse move when existing constraints use OR`() {
        val extTemp = param("ExtTemp", "<", "0")
        val editing = EditingRule(
            name = "OR constraints rule",
            triggerLogic = "AND",
            triggers = listOf(serviceStart, extTemp),
            actions = listOf(closeWindows),
            constraintLogic = "OR",
            constraints = listOf(internet),
        )

        assertFalse(canMoveTriggersToConstraints(editing))

        val vm = newViewModel()
        vm.openNewRule()
        vm.updateEditing { editing }

        vm.moveTriggersToConstraints()

        val after = vm.uiState.value.editing
        assertEquals(listOf(serviceStart, extTemp), after.triggers)
        assertEquals(listOf(internet), after.constraints)
        assertEquals("OR", after.constraintLogic)
    }

    // S2-F1 (P1)
    @Test
    fun `canMoveTriggersToConstraints allows move and resets constraintLogic to AND when constraints are empty`() {
        val extTemp = param("ExtTemp", "<", "0")
        val editing = EditingRule(
            name = "Leftover OR logic",
            triggerLogic = "AND",
            triggers = listOf(serviceStart, extTemp),
            actions = listOf(closeWindows),
            constraintLogic = "OR",
            constraints = emptyList(),
        )

        assertTrue(canMoveTriggersToConstraints(editing))

        val vm = newViewModel()
        vm.openNewRule()
        vm.updateEditing { editing }

        vm.moveTriggersToConstraints()

        val after = vm.uiState.value.editing
        assertEquals(listOf(serviceStart), after.triggers)
        assertEquals(listOf(extTemp), after.constraints)
        assertEquals("AND", after.constraintLogic)
    }

    // S2-F3 (P2)
    @Test
    fun `evaluateLiveCondition uses snapshot driveModeValue so SAND mode matches after target fid is trusted`() {
        val driveModeCondition = DriveModeCondition {}
        // First agreement sample trusts the target fid for the process lifetime.
        assertEquals(3, driveModeCondition.value(legacy = 3, target = DriveMode.NORMAL.value))

        val snapshot = EditorLiveSnapshot(
            data = diParsData(driveMode = 3).copy(driveModeTarget = DriveMode.SAND.value),
            driveModeValue = driveModeCondition::value,
        )

        assertEquals(LiveMatch.YES, evaluateLiveCondition(param("DriveMode", "==", "5"), snapshot, ctx).match)
        assertEquals(LiveMatch.NO, evaluateLiveCondition(param("DriveMode", "==", "3"), snapshot, ctx).match)
    }

    // S2-F5 (P2)
    @Test
    fun `RuleImportSummary preview describes place and Bluetooth constraints as states, not events`() {
        val lc = ctx.appLocalizedContext()
        val rule = SharedRule(
            name = "State constraints preview",
            triggerLogic = "AND",
            triggers = listOf(serviceStart),
            actions = listOf(closeWindows),
            cooldownSeconds = 60,
            requirePark = false,
            confirmBeforeExecute = false,
            fireOncePerTrip = false,
            playSound = false,
            constraintLogic = "AND",
            constraints = listOf(
                TriggerDef("", "", "==", "", "", kind = "place_enter", placeName = "Дача"),
                TriggerDef("", "", "==", "", "", kind = "place_exit", placeName = "Дача"),
                TriggerDef("Bluetooth", "", "==", "", "Pixel", kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED),
                TriggerDef("Bluetooth", "", "==", "", "Pixel", kind = AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED),
            ),
        )

        val preview = RuleImportSummary.preview(rule, ctx) { false }
        assertEquals(4, preview.constraints.size)

        val placeInLabel = lc.getString(R.string.auto_ui_constraint_place_in)
        val placeOutLabel = lc.getString(R.string.auto_ui_constraint_place_out)
        val btConnectedLabel = lc.getString(R.string.auto_ui_constraint_type_bt_connected)
        val btDisconnectedLabel = lc.getString(R.string.auto_ui_constraint_type_bt_disconnected)

        assertFalse("place_enter constraint must not say 'Въезд в': ${preview.constraints[0]}", preview.constraints[0].contains("Въезд в"))
        assertTrue("place_enter constraint must contain 'Дача': ${preview.constraints[0]}", preview.constraints[0].contains("Дача"))
        assertTrue("place_enter constraint must contain '$placeInLabel': ${preview.constraints[0]}", preview.constraints[0].contains(placeInLabel, ignoreCase = true))

        assertFalse("place_exit constraint must not say 'Выезд из': ${preview.constraints[1]}", preview.constraints[1].contains("Выезд из"))
        assertTrue("place_exit constraint must contain 'Дача': ${preview.constraints[1]}", preview.constraints[1].contains("Дача"))
        assertTrue("place_exit constraint must contain '$placeOutLabel': ${preview.constraints[1]}", preview.constraints[1].contains(placeOutLabel, ignoreCase = true))

        assertTrue("bt_connected constraint must contain '$btConnectedLabel': ${preview.constraints[2]}", preview.constraints[2].contains(btConnectedLabel))
        assertTrue("bt_connected constraint must contain 'Pixel': ${preview.constraints[2]}", preview.constraints[2].contains("Pixel"))
        assertFalse("bt_connected constraint must not say 'подключилось': ${preview.constraints[2]}", preview.constraints[2].contains("подключилось"))

        assertTrue("bt_disconnected constraint must contain '$btDisconnectedLabel': ${preview.constraints[3]}", preview.constraints[3].contains(btDisconnectedLabel))
        assertTrue("bt_disconnected constraint must contain 'Pixel': ${preview.constraints[3]}", preview.constraints[3].contains("Pixel"))
        assertFalse("bt_disconnected constraint must not say 'отключилось': ${preview.constraints[3]}", preview.constraints[3].contains("отключилось"))
    }

    // S2-Extra (RuleDao.countRulesUsingPlace)
    @Test
    fun `countRulesUsingPlace counts rules referencing placeId in constraints`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val place42 = TriggerDef("", "", "==", "", "Дача", kind = "place_enter", placeId = 42L, placeName = "Дача")
            val place420 = TriggerDef("", "", "==", "", "Офис", kind = "place_enter", placeId = 420L, placeName = "Офис")

            db.ruleDao().insert(
                RuleEntity(
                    name = "Constraint place 42",
                    triggers = TriggerDef.listToJson(listOf(serviceStart)),
                    actions = "[]",
                    constraints = TriggerDef.listToJson(listOf(place42)),
                ),
            )
            db.ruleDao().insert(
                RuleEntity(
                    name = "Constraint place 420 prefix trap",
                    triggers = TriggerDef.listToJson(listOf(serviceStart)),
                    actions = "[]",
                    constraints = TriggerDef.listToJson(listOf(place420)),
                ),
            )

            assertEquals(1, db.ruleDao().countRulesUsingPlace(42L))
        } finally {
            db.close()
        }
    }
}
