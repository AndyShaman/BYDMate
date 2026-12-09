package com.bydmate.app.ui.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.voice.VoiceUserPhrases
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** New installs get no rules inserted; the gallery adds a template only when asked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class StarterInsertTest {

    private val testDispatcher = StandardTestDispatcher()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("automation", Context.MODE_PRIVATE)

    private val ruleDao = mockk<RuleDao>(relaxed = true)
    private val ruleLogDao = mockk<RuleLogDao>(relaxed = true)
    private val placeRepository = mockk<PlaceRepository>(relaxed = true)
    private val stored = MutableStateFlow<List<RuleEntity>>(emptyList())
    private val inserted = mutableListOf<RuleEntity>()

    @Before fun setUp() {
        Dispatchers.setMain(testDispatcher)
        LocalePreferences(ctx).setLanguage("en")
        prefs.edit().clear().commit()
        every { ruleDao.getAll() } returns stored
        every { ruleLogDao.getRecent(any()) } returns flowOf(emptyList())
        every { ruleLogDao.getLastPerRule() } returns flowOf(emptyList())
        every { placeRepository.getAll() } returns MutableStateFlow<List<PlaceEntity>>(emptyList())
        coEvery { ruleDao.getCount() } answers { stored.value.size }
        coEvery { ruleDao.insert(any()) } answers { inserted += firstArg<RuleEntity>(); inserted.size.toLong() }
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private fun vm() = AutomationViewModel(
        ruleDao = ruleDao,
        ruleLogDao = ruleLogDao,
        placeRepository = placeRepository,
        vehicleApi = mockk(relaxed = true),
        actionDispatcher = mockk<ActionDispatcher>(relaxed = true),
        settingsRepository = mockk(relaxed = true),
        context = ctx,
        userPhrases = VoiceUserPhrases(),
    ).also { testDispatcher.scheduler.advanceUntilIdle() }

    @Test fun `a fresh install inserts no rules and sets both flags`() {
        vm()
        coVerify(exactly = 0) { ruleDao.insert(any()) }
        assertTrue(inserted.isEmpty())
        assertTrue(prefs.getBoolean("templates_inserted", false))
        assertTrue(prefs.getBoolean("templates_tg_report_inserted", false))
    }

    @Test fun `a pre-3-19 install still gets only the Telegram templates`() {
        prefs.edit().putBoolean("templates_inserted", true).commit()
        vm()
        assertEquals(2, inserted.size)
        assertEquals(setOf("Where the car is", "Status at start"), inserted.map { it.name }.toSet())
        assertTrue(prefs.getBoolean("templates_tg_report_inserted", false))
    }

    @Test fun `add template inserts an enabled copy`() {
        val vm = vm()
        val card = templateCards("en").first { it.key == "eco_low_soc" }
        vm.addTemplate(card)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, inserted.size)
        assertEquals(card.rule.name, inserted.single().name)
        assertTrue(inserted.single().enabled)
    }

    @Test fun `add template respects the 50 rule limit`() {
        val vm = vm()
        stored.value = (1..50).map { RuleEntity(id = it.toLong(), name = "r$it", triggers = "[]", actions = "[]") }
        vm.addTemplate(templateCards("en").first())
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(inserted.isEmpty())
        assertTrue(vm.uiState.value.message != null)
    }

    @Test fun `turn on enables a disabled rule`() {
        val vm = vm()
        vm.turnOnRule(9)
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify { ruleDao.setEnabled(9, true) }
    }

    @Test fun `warm start inserts one enabled rule with the chosen values`() {
        val vm = vm()
        vm.addWarmStart(cabinBelowC = 8, driverSeatLevel = 2, passengerSeat = true, wheelHeat = false)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("Warm start", inserted.single().name)
        assertTrue(inserted.single().enabled)
    }
}
