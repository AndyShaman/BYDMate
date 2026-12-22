package com.bydmate.app.ui.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.ActionValidationError
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.ConstraintValidationError
import com.bydmate.app.data.automation.OneShotTrigger
import com.bydmate.app.data.automation.PowerOffWiperRule
import com.bydmate.app.data.automation.RuleDraftValidator
import com.bydmate.app.data.automation.RuleParseResult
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
import com.bydmate.app.util.appLocalizedContext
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class Stage3AuditUiRegressionsTest {

    @get:Rule val tmp = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val ruleDao = mockk<RuleDao>(relaxed = true)
    private val ruleLogDao = mockk<RuleLogDao>(relaxed = true)
    private val placeRepository = mockk<PlaceRepository>(relaxed = true)
    private val dispatcher = mockk<ActionDispatcher>(relaxed = true)
    private lateinit var downloads: File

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
        downloads = tmp.newFolder("Download")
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
        it.downloadsDir = { downloads }
        it.ioDispatcher = testDispatcher
        testDispatcher.scheduler.advanceUntilIdle()
    }

    private fun param(name: String, op: String, value: String) =
        TriggerDef(param = name, chineseName = "", operator = op, value = value, displayName = name, kind = "param")

    private fun btTrigger(kind: String, mac: String, displayName: String = "Pixel") = TriggerDef(
        param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE,
        chineseName = "",
        operator = "==",
        value = mac,
        displayName = displayName,
        kind = kind,
    )

    private fun placeConstraint(
        kind: String = "place_enter",
        placeId: Long? = null,
        placeName: String = "Дача",
        displayName: String = "Въезд в «$placeName»",
    ) = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = "",
        displayName = displayName,
        kind = kind,
        placeId = placeId,
        placeName = placeName,
    )

    private fun waitAction(condition: TriggerDef) = ActionDef(
        command = WaitConditionAction.KIND,
        displayName = "wait",
        kind = WaitConditionAction.KIND,
        payload = WaitConditionSpec(condition, 30, WaitConditionAction.ON_TIMEOUT_STOP).toJson(),
    )

    private fun AutomationViewModel.importJson(name: String, json: String) {
        val file = File(downloads, name).apply { writeText(json) }
        openImport()
        testDispatcher.scheduler.advanceUntilIdle()
        pickImportFile(file)
        testDispatcher.scheduler.advanceUntilIdle()
    }

    private val button = newButtonPressTrigger(1)
    private val closeWindows = ActionDef("车窗关闭", "Close")

    // --- F-02: Smart-move restricted to genuinely instant events ---

    @Test
    fun `movableTriggerIndexes refuses BT place service_start and once_at under AND and allows instant events`() {
        val extTemp = param("ExtTemp", "<", "0")
        val refused = listOf(
            placeConstraint("place_enter", 1L, "Home"),
            placeConstraint("place_exit", 1L, "Home"),
            btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, "AA:BB:CC:DD:EE:FF"),
            btTrigger(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED, "AA:BB:CC:DD:EE:FF"),
            TriggerDef("ServiceStart", "", "==", "true", "", kind = "service_start"),
            TriggerDef(OneShotTrigger.PARAM, "", "==", "2026-12-30T08:00", "", kind = OneShotTrigger.KIND),
        )
        refused.forEach { trigger ->
            assertEquals("expected emptyList for ${trigger.kind}", emptyList<Int>(), movableTriggerIndexes(listOf(trigger, extTemp), "AND"))
        }

        val allowed = listOf(
            button,
            TriggerDef("SteeringKey", "", "==", "10", "", kind = AutomationEngine.TRIGGER_KIND_STEERING_KEY),
            TriggerDef("Voice", "", "==", "привет", "", kind = "voice"),
            TriggerDef("NetworkAvailable", "", "==", "true", "", kind = "network_available"),
            TriggerDef("PowerOff", "", "==", "true", "", kind = PowerOffWiperRule.KIND),
        )
        allowed.forEach { trigger ->
            assertEquals("expected [1] for ${trigger.kind}", listOf(1), movableTriggerIndexes(listOf(trigger, extTemp), "AND"))
        }
    }

    @Test
    fun `movableTriggerIndexes excludes param triggers with positive holdSeconds under instant events`() {
        val heldRain = param("Rain", ">", "0").copy(holdSeconds = 30)
        val plainTemp = param("ExtTemp", "<", "0")
        val networkAvailable = TriggerDef("NetworkAvailable", "", "==", "true", "", kind = "network_available")
        val powerOff = TriggerDef("PowerOff", "", "==", "true", "", kind = PowerOffWiperRule.KIND)

        assertEquals(emptyList<Int>(), movableTriggerIndexes(listOf(networkAvailable, heldRain), "AND"))
        assertEquals(emptyList<Int>(), movableTriggerIndexes(listOf(powerOff, heldRain), "AND"))
        assertEquals(listOf(2), movableTriggerIndexes(listOf(button, heldRain, plainTemp), "AND"))
    }

    // --- F-04: Unselected place placeId == null ---

    @Test
    fun `RuleDraftValidator rejects placeId null in constraints and wait_condition`() {
        assertEquals(
            ConstraintValidationError.PlaceMissing,
            RuleDraftValidator.validateConstraints(listOf(placeConstraint(placeId = null))),
        )
        assertEquals(
            ActionValidationError.WaitConditionInvalid(1),
            RuleDraftValidator.validateActions(listOf(waitAction(placeConstraint(placeId = null)))),
        )
    }

    @Test
    fun `missingParts and missingInState report Missing Place across all 7 locales without em-dashes`() {
        val editing = EditingRule(
            name = "Place constraint",
            triggers = listOf(button),
            constraints = listOf(placeConstraint(placeId = null)),
            actions = listOf(closeWindows),
        )
        assertTrue(missingParts(editing, ctx).contains(Missing.Place(1, isConstraint = true)))
        assertTrue(missingInState(placeConstraint(placeId = null)).contains(Missing.Place(1, isConstraint = true)))

        val resIds = listOf(
            R.string.auto_ui_miss_constraint_place,
            R.string.auto_ui_pick_place,
            R.string.auto_ui_err_rule_incomplete,
        )
        listOf("ru", "be", "en", "es", "pl", "pt", "zh").forEach { lang ->
            LocalePreferences(ctx).setLanguage(lang)
            val lc = ctx.appLocalizedContext()
            val formattedPlace = Missing.Place(1, isConstraint = true).text(lc)
            assertTrue("formatted place missing blank in $lang", formattedPlace.isNotBlank())
            assertFalse("em-dash in formatted place ($lang): $formattedPlace", formattedPlace.contains('—'))
            resIds.forEach { resId ->
                val text = lc.getString(resId)
                assertTrue("blank string $resId in $lang", text.isNotBlank())
                assertFalse("em-dash in $resId ($lang): $text", text.contains('—'))
            }
        }
    }

    @Test
    fun `AutomationViewModel saveRule refuses unselected place constraint and toggleEnabled refuses incomplete rule`() {
        val vm = newViewModel()
        vm.openNewRule()
        vm.updateEditing {
            copy(
                name = "Missing place",
                triggers = listOf(button),
                constraints = listOf(placeConstraint(placeId = null)),
                actions = listOf(closeWindows),
            )
        }
        vm.saveRule()
        assertNotNull(vm.uiState.value.editorError)
        coVerify(exactly = 0) { ruleDao.insert(any()) }

        val badPlaceRule = RuleEntity(
            id = 1L,
            name = "bad-place",
            enabled = false,
            triggers = TriggerDef.listToJson(listOf(button)),
            constraints = TriggerDef.listToJson(listOf(placeConstraint(placeId = null))),
            actions = ActionDef.listToJson(listOf(closeWindows)),
        )
        val badBtRule = badPlaceRule.copy(
            id = 2L,
            triggers = TriggerDef.listToJson(listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, ""))),
            constraints = "[]",
        )
        val corruptRule = badPlaceRule.copy(id = 3L, constraints = "{corrupt")

        listOf(badPlaceRule, badBtRule, corruptRule).forEach { rule ->
            vm.toggleEnabled(rule)
            testDispatcher.scheduler.advanceUntilIdle()
        }
        coVerify(exactly = 0) { ruleDao.setEnabled(any(), true) }
        assertNotNull(vm.uiState.value.message)

        val enabledBadRule = badPlaceRule.copy(id = 4L, enabled = true)
        vm.toggleEnabled(enabledBadRule)
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 1) { ruleDao.setEnabled(4L, false) }
    }

    @Test
    fun `AutomationViewModel confirmImport still imports rule with unresolved constraint or wait place as disabled`() {
        val shared = SharedRule.fromEntity(
            RuleEntity(
                name = "Place import",
                triggers = TriggerDef.listToJson(listOf(button)),
                constraints = TriggerDef.listToJson(listOf(placeConstraint("place_enter", 7L, "Дача"))),
                actions = ActionDef.listToJson(listOf(waitAction(placeConstraint("place_enter", 7L, "Дача")))),
            ),
        )
        val inserted = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(inserted)) } returns 1L
        val vm = newViewModel()
        vm.importJson("bydmate_rule_place_wait.json", RuleShare.exportJson(shared, "5.2.0"))
        vm.confirmImport()
        testDispatcher.scheduler.advanceUntilIdle()

        assertNull(vm.uiState.value.importDraft)
        assertTrue(inserted.isCaptured)
        assertFalse(inserted.captured.enabled)
    }

    // --- F-06: Import rule with Bluetooth trigger in «Когда» ---

    @Test
    fun `SharedRule tracks unresolvedTriggerBtIndexes and confirmImport accepts BT trigger as disabled`() {
        val shared = SharedRule.fromEntity(
            RuleEntity(
                name = "BT trigger import",
                triggers = TriggerDef.listToJson(
                    listOf(btTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, "AA:BB:CC:DD:EE:FF", "Pixel")),
                ),
                actions = ActionDef.listToJson(listOf(closeWindows)),
            ),
        )
        val json = RuleShare.exportJson(shared, "5.2.0")
        val parsed = (RuleShare.parse(json, "Звонок") as RuleParseResult.Ok).rule
        assertEquals(listOf(0), parsed.unresolvedTriggerBtIndexes())
        assertTrue(parsed.hasUnresolved())
        assertFalse(RuleShare.toEntity(parsed, parsed.name, enableNow = true).enabled)

        val inserted = slot<RuleEntity>()
        coEvery { ruleDao.insert(capture(inserted)) } returns 1L
        val vm = newViewModel()
        vm.importJson("bydmate_rule_bt_trig.json", json)
        assertNull(vm.uiState.value.importDraft!!.error)
        vm.confirmImport()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(inserted.isCaptured)
        assertFalse(inserted.captured.enabled)
        assertEquals("", TriggerDef.listFromJson(inserted.captured.triggers).single().value)
    }

    // --- F-09: State place labels on smart-move and import resolution ---

    @Test
    fun `moveTriggersToConstraints rewrites place displayName to state wording and resolvePlaces uses state prefixes`() {
        val lc = ctx.appLocalizedContext()
        val inPrefix = lc.getString(R.string.auto_ui_constraint_place_in)
        val vm = newViewModel()
        vm.openNewRule()
        vm.updateEditing {
            copy(
                name = "Move place",
                triggerLogic = "AND",
                triggers = listOf(button, placeConstraint("place_enter", 7L, "Дача", "Въезд в «Дача»")),
                actions = listOf(closeWindows),
            )
        }
        vm.moveTriggersToConstraints()
        val moved = vm.uiState.value.editing.constraints.single()
        assertTrue("expected '$inPrefix' in '${moved.displayName}'", moved.displayName.startsWith(inPrefix))
        assertFalse(moved.displayName.contains("Въезд"))

        val dacha = PlaceEntity(id = 7L, name = "Дача", lat = 53.9, lon = 27.56, radiusM = 100)
        val rule = SharedRule(
            name = "Resolve place labels",
            triggerLogic = "AND",
            triggers = listOf(placeConstraint("place_enter", null, "Дача", "")),
            constraints = listOf(placeConstraint("place_enter", null, "Дача", "")),
            actions = listOf(waitAction(placeConstraint("place_enter", null, "Дача", ""))),
            cooldownSeconds = 60,
            requirePark = false,
            confirmBeforeExecute = false,
            fireOncePerTrip = false,
            playSound = false,
        )
        val resolved = RuleShare.resolvePlaces(
            rule = rule,
            places = listOf(dacha),
            enterPrefix = "Въезд в",
            exitPrefix = "Выезд из",
            inPrefix = "В месте",
            outPrefix = "Вне места",
        )
        assertEquals("Въезд в «Дача»", resolved.triggers.single().displayName)
        assertEquals("В месте «Дача»", resolved.constraints.single().displayName)
        assertEquals("В месте «Дача»", WaitConditionSpec.fromJson(resolved.actions.single().payload)?.condition?.displayName)
    }

    // --- F-14: removeConstraintAt resets constraintLogic to AND when <= 1 remain ---

    @Test
    fun `removeConstraintAt resets constraintLogic to AND when 0 or 1 constraints remain and keeps OR when 2+ remain`() {
        val start = EditingRule(
            constraintLogic = "OR",
            constraints = listOf(param("Speed", ">", "10"), param("SOC", "<", "20"), param("ExtTemp", "<", "0")),
        )
        val twoLeft = start.removeConstraintAt(1)
        assertEquals(2, twoLeft.constraints.size)
        assertEquals("OR", twoLeft.constraintLogic)

        val oneLeft = twoLeft.removeConstraintAt(0)
        assertEquals(1, oneLeft.constraints.size)
        assertEquals("AND", oneLeft.constraintLogic)

        val noneLeft = oneLeft.removeConstraintAt(0)
        assertEquals(0, noneLeft.constraints.size)
        assertEquals("AND", noneLeft.constraintLogic)
    }
}
