package com.bydmate.app.ui.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.RuleShare
import com.bydmate.app.data.automation.SharedRule
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.repository.PlaceRepository
import io.mockk.coEvery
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class AutomationViewModelConstraintsR1Test {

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

    private fun ruleWithConstraint() = RuleEntity(
        id = 7,
        name = "Test",
        triggers = TriggerDef.listToJson(listOf(TriggerDef("Speed", "车速", ">", "10", "Speed"))),
        actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
        constraintLogic = "OR",
        constraints = TriggerDef.listToJson(listOf(TriggerDef("Gear", "挡位", "==", "1", "P"))),
    )

    // F1a (P1)
    @Test
    fun `shareEditing preserves constraintLogic and constraints from opened rule`() {
        val vm = newViewModel()

        vm.openEditRule(ruleWithConstraint())
        vm.shareEditing()

        val shared = vm.uiState.value.pendingShare
        assertNotNull(shared)
        assertEquals("OR", shared!!.constraintLogic)
        assertEquals(1, shared.constraints.size)
        assertEquals("Gear", shared.constraints.first().param)
    }

    // F1b (P1)
    @Test
    fun `saveDeletedRuleAsNew preserves constraintLogic and constraints`() {
        val inserted = slot<RuleEntity>()
        coEvery { ruleDao.getById(7L) } returns null
        coEvery { ruleDao.insert(capture(inserted)) } returns 8L
        val vm = newViewModel()

        vm.openEditRule(ruleWithConstraint())
        vm.saveRule()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value.editorRuleDeleted)

        vm.saveDeletedRuleAsNew()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(inserted.isCaptured)
        assertEquals("OR", inserted.captured.constraintLogic)
        assertEquals("Gear", TriggerDef.listFromJson(inserted.captured.constraints).single().param)
    }

    // F10-ViewModel (P2)
    @Test
    fun `resolveImportConstraintPlace resolves place constraint and enables import`() {
        val vm = newViewModel()
        val rule = SharedRule.fromEntity(
            RuleEntity(
                name = "PlaceConstraintImport",
                triggers = TriggerDef.listToJson(listOf(TriggerDef("Speed", "车速", ">", "10", "Speed", kind = "param"))),
                actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
                constraints = TriggerDef.listToJson(
                    listOf(
                        TriggerDef(
                            param = "",
                            chineseName = "",
                            operator = "==",
                            value = "",
                            displayName = "Въезд в «Дача»",
                            kind = "place_enter",
                            placeId = 11L,
                            placeName = "Дача",
                        ),
                    ),
                ),
            ),
        )
        val file = File.createTempFile("rule-v3-", ".json", ctx.cacheDir)
        try {
            file.writeText(RuleShare.exportJson(rule, "5.1.1"))
            vm.pickImportFile(file)
            testDispatcher.scheduler.advanceUntilIdle()

            val draft = vm.uiState.value.importDraft
            assertNotNull(draft)
            assertEquals(listOf(0), draft!!.rule.unresolvedConstraintPlaceIndexes())
            assertTrue(draft.rule.hasUnresolved())

            vm.resolveImportConstraintPlace(
                draft.token,
                0,
                PlaceEntity(id = 42L, name = "Дача", lat = 54.0, lon = 27.0),
            )
            val updated = vm.uiState.value.importDraft!!
            assertEquals(42L, updated.rule.constraints[0].placeId)
            assertFalse(updated.rule.hasUnresolved())

            vm.setImportEnableNow(true)
            assertTrue(vm.uiState.value.importDraft!!.enableNow)
        } finally {
            file.delete()
        }
    }
}
