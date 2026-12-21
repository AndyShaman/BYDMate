package com.bydmate.app.data.automation

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.RuleLogEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.diagnostics.TraceRecorder
import com.bydmate.app.service.TrackingService
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Stage1Round3RegressionsTest {

    @get:Rule val trace = TraceRecorder()

    @Suppress("UNCHECKED_CAST")
    private val lastLocationFlow: MutableStateFlow<Location?> =
        TrackingService::class.java.getDeclaredField("_lastLocation")
            .apply { isAccessible = true }
            .get(null) as MutableStateFlow<Location?>

    @After
    fun tearDown() {
        lastLocationFlow.value = null
    }

    private fun paramTrigger(param: String, op: String, value: String) = TriggerDef(
        param = param, chineseName = "", operator = op, value = value, displayName = param,
    )

    private fun placeTrigger(kind: String, placeId: Long, name: String) = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = "",
        displayName = name,
        kind = kind,
        placeId = placeId,
        placeName = name,
    )

    private fun locationAt(lat: Double, lon: Double) = Location("test").apply {
        latitude = lat
        longitude = lon
    }

    private class Fixture(
        val engine: AutomationEngine,
        val ruleDao: RuleDao,
        val ruleLogDao: RuleLogDao,
        val logs: MutableList<RuleLogEntity>,
    )

    private fun createFixture(
        rulesProvider: () -> List<RuleEntity>,
        netMon: NetworkAvailableMonitor,
        places: List<PlaceEntity> = emptyList(),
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
            coEvery { getRecentList(any()) } answers { logs.toList() }
        }
        val dispatcher = mockk<ActionDispatcher>(relaxed = true) {
            coEvery { dispatch(any(), any()) } returns DispatchResult(true)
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
            connectedBtAddresses = { emptySet() }
        }
        return Fixture(engine, ruleDao, ruleLogDao, logs)
    }

    // R3-P1
    @Test
    fun `OR rule Speed gt 5 OR place_enter OR network_available does not false-fire on first GPS fix and still fires on network event`() = runBlocking {
        val home = PlaceEntity(id = 7, name = "Home", lat = 53.9, lon = 27.56, radiusM = 100)
        val inside = locationAt(home.lat, home.lon)
        val outside = locationAt(54.0, 27.66)
        var netEdgeAt = 0L
        val netMon = mockk<NetworkAvailableMonitor> {
            every { lastAvailableAt } answers { netEdgeAt }
            every { probePending } returns false
            every { isOnline } returns false
        }
        val rule = RuleEntity(
            id = 1,
            name = "speed-or-home-or-net",
            triggerLogic = "OR",
            triggers = TriggerDef.listToJson(
                listOf(
                    paramTrigger("Speed", ">", "5"),
                    placeTrigger("place_enter", 7L, "Home"),
                    TriggerDef("", "", "", "", "net", kind = "network_available"),
                ),
            ),
            actions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification"))),
            cooldownSeconds = 0,
        )
        val fx = createFixture({ listOf(rule) }, netMon = netMon, places = listOf(home))

        // Poll 1: Speed already > 5, no GPS fix yet, no network edge -> seeded, 0 fires.
        lastLocationFlow.value = null
        fx.engine.evaluate(diParsData(speed = 10), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        // Poll 2: First GPS fix inside Home while Speed stays > 5, no network edge -> must NOT fire.
        lastLocationFlow.value = inside
        fx.engine.evaluate(diParsData(speed = 10), null)
        coVerify(exactly = 0) { fx.ruleDao.updateLastTriggered(any(), any()) }

        // Poll 3: Genuine network_available event -> must fire once.
        netEdgeAt = 10_000L
        fx.engine.evaluate(diParsData(speed = 10), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }
        coVerify(timeout = 2_000, exactly = 1) { fx.ruleLogDao.insert(any()) }
        delay(20)

        // Poll 4: Leave Home -> still 1 fire.
        lastLocationFlow.value = outside
        fx.engine.evaluate(diParsData(speed = 10), null)
        coVerify(exactly = 1) { fx.ruleDao.updateLastTriggered(1, any()) }

        // Poll 5: Genuine re-entry into Home -> fires a second time.
        lastLocationFlow.value = inside
        fx.engine.evaluate(diParsData(speed = 10), null)
        coVerify(exactly = 2) { fx.ruleDao.updateLastTriggered(1, any()) }
    }

    // R3-P2
    @Test
    fun `BluetoothConnectionTracker keeps addressesOrNull null when registerReceiver fails`() {
        val mockCtx = mockk<Context>(relaxed = true) {
            every { registerReceiver(any(), any()) } throws SecurityException("denied")
        }
        val fakeAdapter = mockk<BluetoothAdapter>(relaxed = true) {
            every { bondedDevices } returns emptySet()
        }
        mockkStatic(BluetoothAdapter::class)
        try {
            every { BluetoothAdapter.getDefaultAdapter() } returns fakeAdapter
            val tracker = BluetoothConnectionTracker()
            tracker.start(mockCtx)
            assertNull(tracker.addressesOrNull())
        } finally {
            unmockkStatic(BluetoothAdapter::class)
        }
    }
}
