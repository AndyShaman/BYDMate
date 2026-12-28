package com.bydmate.app.domain.calculator

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.ui.settings.SettingsSearchIndex
import com.bydmate.app.ui.widget.WidgetFuelUnit
import com.bydmate.app.ui.widget.WidgetPreferences
import com.bydmate.app.ui.widget.widgetFuelText
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class FuelTankEstimateTest {

    @Test
    fun `parseTankLiters accepts 20 to 150 L with dot or comma and rejects blank or out-of-range`() {
        assertNull(FuelTankMath.parseTankLiters(null))
        assertNull(FuelTankMath.parseTankLiters(""))
        assertNull(FuelTankMath.parseTankLiters("   "))
        assertNull(FuelTankMath.parseTankLiters("abc"))
        assertNull(FuelTankMath.parseTankLiters("0"))
        assertNull(FuelTankMath.parseTankLiters("19.9"))
        assertNull(FuelTankMath.parseTankLiters("150.1"))
        assertNull(FuelTankMath.parseTankLiters("-60"))
        assertNull(FuelTankMath.parseTankLiters("NaN"))

        assertEquals(20.0, FuelTankMath.parseTankLiters("20")!!, 1e-6)
        assertEquals(60.0, FuelTankMath.parseTankLiters(" 60 ")!!, 1e-6)
        assertEquals(65.5, FuelTankMath.parseTankLiters("65,5")!!, 1e-6)
        assertEquals(150.0, FuelTankMath.parseTankLiters("150")!!, 1e-6)
    }

    @Test
    fun `estimate computes remaining and to-full liters consistently across 0 to 100 percent`() {
        assertEquals(FuelTankEstimate(39, 21), FuelTankMath.estimate(65, 60.0))
        assertEquals(FuelTankEstimate(0, 65), FuelTankMath.estimate(0, 65.0))
        assertEquals(FuelTankEstimate(65, 0), FuelTankMath.estimate(100, 65.0))
        assertNull(FuelTankMath.estimate(null, 60.0))
        assertNull(FuelTankMath.estimate(-1, 60.0))
        assertNull(FuelTankMath.estimate(101, 60.0))
        assertNull(FuelTankMath.estimate(255, 60.0)) // EV sentinel
        assertNull(FuelTankMath.estimate(50, null))
        assertNull(FuelTankMath.estimate(50, 10.0))

        for (tank in listOf(45.0, 55.5, 60.0, 65.0, 85.0)) {
            val total = tank.roundToInt()
            for (pct in 0..100) {
                val est = FuelTankMath.estimate(pct, tank)!!
                assertEquals("sum mismatch for tank=$tank pct=$pct", total, est.remainingLiters + est.toFullLiters)
            }
        }
    }

    @Test
    fun `widgetFuelText respects unit toggle and falls back to percent when tank volume is unset`() {
        assertEquals("65%", widgetFuelText(65, 60.0, WidgetFuelUnit.PERCENT, "л"))
        assertEquals("~39л", widgetFuelText(65, 60.0, WidgetFuelUnit.LITERS, "л"))
        assertEquals("~39L", widgetFuelText(65, 60.0, WidgetFuelUnit.LITERS, "L"))
        assertEquals("65%", widgetFuelText(65, null, WidgetFuelUnit.LITERS, "л"))
        assertEquals("—", widgetFuelText(null, 60.0, WidgetFuelUnit.LITERS, "л"))
        assertEquals("—", widgetFuelText(null, null, WidgetFuelUnit.PERCENT, "л"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `WidgetPreferences fuelUnitFlow emits live updates to an active collector`() = runTest {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val rawPrefs = ctx.getSharedPreferences("widget_fuel_unit_test", Context.MODE_PRIVATE)
        rawPrefs.edit().clear().commit()
        val wp = WidgetPreferences(rawPrefs)

        val observed = mutableListOf<WidgetFuelUnit>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            wp.fuelUnitFlow().collect { observed += it }
        }
        assertEquals(listOf(WidgetFuelUnit.PERCENT), observed)

        wp.setFuelUnit(WidgetFuelUnit.LITERS)
        wp.setFuelUnit(WidgetFuelUnit.PERCENT)
        assertEquals(
            listOf(WidgetFuelUnit.PERCENT, WidgetFuelUnit.LITERS, WidgetFuelUnit.PERCENT),
            observed,
        )

        rawPrefs.edit().putString(WidgetPreferences.KEY_FUEL_UNIT, "unknown_future").commit()
        assertEquals(WidgetFuelUnit.PERCENT, wp.getFuelUnit())
        collectJob.cancel()
    }

    @Test
    fun `SettingsSearchIndex hides hybrid fuel entries on EV and exposes them on HYBRID`() {
        assertTrue(SettingsSearchIndex.search("бак", isHybrid = false).isEmpty())
        assertTrue(SettingsSearchIndex.search("литры", isHybrid = false).isEmpty())

        val hybridTankIds = SettingsSearchIndex.search("бак", isHybrid = true).map { it.id }
        assertTrue("car_fuel_tank" in hybridTankIds)
        assertTrue("screens_widget_fuel_unit" in hybridTankIds)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `SettingsRepository reads and observes live fuel tank liters updates with null default`() = runTest {
        val store = mutableMapOf<String, String>()
        val dao = object : SettingsDao {
            override suspend fun get(key: String): String? = store[key]
            override suspend fun getMany(keys: List<String>): List<SettingEntity> =
                keys.mapNotNull { k -> store[k]?.let { SettingEntity(k, it) } }
            override fun observe(key: String): Flow<String?> = flowOf(store[key])
            override suspend fun set(entity: SettingEntity) { store[entity.key] = entity.value ?: "" }
            override suspend fun setAll(settings: List<SettingEntity>) { settings.forEach { set(it) } }
        }
        val repo = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))

        val observed = mutableListOf<Double?>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            repo.observeFuelTankLiters().collect { observed += it }
        }
        assertEquals(listOf(null), observed)
        assertNull(repo.getFuelTankLiters())

        repo.setString(SettingsRepository.KEY_FUEL_TANK_LITERS, "65")
        assertEquals(65.0, repo.getFuelTankLiters()!!, 1e-6)
        assertEquals(listOf(null, 65.0), observed)

        repo.setString(SettingsRepository.KEY_FUEL_TANK_LITERS, "10")
        assertNull(repo.getFuelTankLiters())
        assertEquals(listOf(null, 65.0, null), observed)

        repo.setString(SettingsRepository.KEY_FUEL_TANK_LITERS, "")
        assertNull(repo.getFuelTankLiters())
        collectJob.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `observeFuelTankLitersFor skips storage on EV and UNKNOWN, streams on HYBRID, cancels on EV, and catches errors`() = runTest {
        val store = mutableMapOf(SettingsRepository.KEY_FUEL_TANK_LITERS to "60")
        var tankReadCount = 0
        val dao = object : SettingsDao {
            override suspend fun get(key: String): String? {
                if (key == SettingsRepository.KEY_FUEL_TANK_LITERS) tankReadCount++
                return store[key]
            }
            override suspend fun getMany(keys: List<String>): List<SettingEntity> =
                keys.mapNotNull { k -> store[k]?.let { SettingEntity(k, it) } }
            override fun observe(key: String): Flow<String?> = flowOf(store[key])
            override suspend fun set(entity: SettingEntity) { store[entity.key] = entity.value ?: "" }
            override suspend fun setAll(settings: List<SettingEntity>) { settings.forEach { set(it) } }
        }
        val repo = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
        val kindFlow = MutableStateFlow(VehicleKind.EV)
        val observed = mutableListOf<Double?>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            repo.observeFuelTankLitersFor(kindFlow).collect { observed += it }
        }

        // EV and UNKNOWN must emit null without touching Room.
        assertEquals(listOf(null), observed)
        assertEquals(0, tankReadCount)
        kindFlow.value = VehicleKind.UNKNOWN
        assertEquals(0, tankReadCount)

        // Switching to HYBRID subscribes and streams live updates.
        kindFlow.value = VehicleKind.HYBRID
        assertEquals(1, tankReadCount)
        assertEquals(listOf(null, 60.0), observed)
        repo.setString(SettingsRepository.KEY_FUEL_TANK_LITERS, "65")
        assertEquals(listOf(null, 60.0, 65.0), observed)

        // Leaving HYBRID cancels the storage subscription and emits null; further writes stay silent.
        kindFlow.value = VehicleKind.EV
        assertEquals(listOf(null, 60.0, 65.0, null), observed)
        repo.setString(SettingsRepository.KEY_FUEL_TANK_LITERS, "70")
        assertEquals(listOf(null, 60.0, 65.0, null), observed)
        job.cancel()

        // A Room failure on HYBRID degrades safely to null instead of crashing the collector.
        val failingDao = object : SettingsDao {
            override suspend fun get(key: String): String? = error("room unavailable")
            override suspend fun getMany(keys: List<String>): List<SettingEntity> = emptyList()
            override fun observe(key: String): Flow<String?> = flowOf(null)
            override suspend fun set(entity: SettingEntity) = Unit
            override suspend fun setAll(settings: List<SettingEntity>) = Unit
        }
        val failingRepo = SettingsRepository(failingDao, mockk<LocalePreferences>(relaxed = true))
        val errObserved = mutableListOf<Double?>()
        val errJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            failingRepo.observeFuelTankLitersFor(MutableStateFlow(VehicleKind.HYBRID)).collect { errObserved += it }
        }
        assertEquals(listOf(null), errObserved)
        errJob.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `WidgetPreferences fuelUnitFlowFor registers listener and reads key only while HYBRID`() = runTest {
        val raw = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("widget_fuel_unit_gated_test", Context.MODE_PRIVATE)
        raw.edit().clear().putString(WidgetPreferences.KEY_FUEL_UNIT, WidgetFuelUnit.LITERS.key).commit()

        var reads = 0
        var regs = 0
        var unregs = 0
        val spy = object : SharedPreferences by raw {
            override fun getString(key: String?, defValue: String?): String? {
                if (key == WidgetPreferences.KEY_FUEL_UNIT) reads++
                return raw.getString(key, defValue)
            }
            override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {
                regs++; raw.registerOnSharedPreferenceChangeListener(l)
            }
            override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {
                unregs++; raw.unregisterOnSharedPreferenceChangeListener(l)
            }
        }
        val wp = WidgetPreferences(spy)
        val kindFlow = MutableStateFlow(VehicleKind.EV)
        val observed = mutableListOf<WidgetFuelUnit>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            wp.fuelUnitFlowFor(kindFlow).collect { observed += it }
        }

        // EV and UNKNOWN must neither read KEY_FUEL_UNIT nor register a listener.
        assertEquals(listOf(WidgetFuelUnit.PERCENT), observed)
        assertEquals(0, reads)
        assertEquals(0, regs)
        kindFlow.value = VehicleKind.UNKNOWN
        assertEquals(0, reads + regs)

        // HYBRID registers once, reads LITERS, and streams updates; leaving HYBRID unregisters.
        kindFlow.value = VehicleKind.HYBRID
        assertEquals(1, regs)
        assertEquals(0, unregs)
        wp.setFuelUnit(WidgetFuelUnit.PERCENT)
        wp.setFuelUnit(WidgetFuelUnit.LITERS)
        kindFlow.value = VehicleKind.EV
        assertEquals(1, unregs)
        assertEquals(
            listOf(
                WidgetFuelUnit.PERCENT,
                WidgetFuelUnit.LITERS,
                WidgetFuelUnit.PERCENT,
                WidgetFuelUnit.LITERS,
                WidgetFuelUnit.PERCENT,
            ),
            observed,
        )
        job.cancel()
    }
}
