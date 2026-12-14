package com.bydmate.app.data.remote

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.testDispatcher
import com.bydmate.app.data.loop.SharedAdaptiveLoop
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.VehicleApi
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * Safety lock for AlicePollingManager: remote commands from Alice use ActionDispatcher.gateCommand,
 * reading speed fresh from the car (never a stale poll snapshot) and still acking blocked commands
 * so the relay does not retry forever.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AlicePollingSafetyTest {

    private lateinit var server: MockWebServer
    private lateinit var settings: SettingsRepository
    private lateinit var vehicleApi: VehicleApi
    private lateinit var dispatcher: ActionDispatcher
    private lateinit var manager: AlicePollingManager
    private var freshSpeed: Int? = null
    private var freshGear: Int? = 1

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        val baseUrl = server.url("").toString().trimEnd('/')
        settings = mockk()
        coEvery { settings.getString(SettingsRepository.KEY_ALICE_ENDPOINT, "") } returns baseUrl
        coEvery { settings.getString(SettingsRepository.KEY_ALICE_API_KEY, "") } returns "test-key"
        vehicleApi = mockk()
        coEvery { vehicleApi.dispatch(any()) } returns Result.success(Unit)
        dispatcher = testDispatcher(
            vehicleApi = vehicleApi,
            context = ApplicationProvider.getApplicationContext<Context>(),
        ).apply {
            readSpeedNow = { freshSpeed }
            readGearNow = { freshGear }
        }
        manager = AlicePollingManager(settings, mockk<SharedAdaptiveLoop>(relaxed = true), vehicleApi, dispatcher)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun enqueueCommands(vararg items: Pair<String, String>) {
        val array = JSONArray()
        items.forEach { (id, cmd) ->
            array.put(JSONObject().put("id", id).put("command", cmd))
        }
        server.enqueue(MockResponse().setBody(JSONObject().put("commands", array).toString()))
        server.enqueue(MockResponse().setBody("""{"ok":true}""")) // /api/ack
    }

    private fun takeAckIds(): Set<String> {
        val pollReq = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull("expected GET /api/poll", pollReq)
        val ackReq = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull("expected POST /api/ack", ackReq)
        assertEquals("/api/ack", ackReq!!.path)
        val arr = JSONObject(ackReq.body.readUtf8()).getJSONArray("ids")
        return (0 until arr.length()).map { arr.getString(it) }.toSet()
    }

    @Test
    fun `poll blocks gated commands when fresh speed read fails even with stale speed 0 and acks exact ids`() = runTest {
        // Stale cached snapshot still claims speed=0, but the fresh speed read fails (null): must fail closed.
        manager.latestData = diParsData(speed = 0)
        freshSpeed = null
        enqueueCommands(
            "1" to "车窗全开",
            "2" to "天窗打开100",
            "3" to "前备箱打开",
            "4" to "发送CAN123",
            "5" to "车窗关闭",
        )

        manager.poll()

        coVerify(exactly = 0) { vehicleApi.dispatch("车窗全开") }
        coVerify(exactly = 0) { vehicleApi.dispatch("天窗打开100") }
        coVerify(exactly = 0) { vehicleApi.dispatch("前备箱打开") }
        coVerify(exactly = 0) { vehicleApi.dispatch("发送CAN123") }
        coVerify(exactly = 1) { vehicleApi.dispatch("车窗关闭") }
        assertEquals(setOf("1", "2", "3", "4", "5"), takeAckIds())
    }

    @Test
    fun `poll enforces sunroof frunk and window speed thresholds from fresh speed read`() = runTest {
        freshSpeed = 90
        enqueueCommands(
            "a" to "天窗打开50",
            "b" to "前备箱打开",
            "c" to "车窗全开",
        )
        manager.poll()
        coVerify(exactly = 0) { vehicleApi.dispatch("天窗打开50") }
        coVerify(exactly = 0) { vehicleApi.dispatch("前备箱打开") }
        coVerify(exactly = 1) { vehicleApi.dispatch("车窗全开") }
        assertEquals(setOf("a", "b", "c"), takeAckIds())

        freshSpeed = 130
        enqueueCommands("d" to "车窗全开")
        manager.poll()
        coVerify(exactly = 1) { vehicleApi.dispatch("车窗全开") }
        assertEquals(setOf("d"), takeAckIds())

        freshSpeed = 0
        freshGear = 4
        enqueueCommands("e1" to "前备箱打开")
        manager.poll()
        coVerify(exactly = 0) { vehicleApi.dispatch("前备箱打开") }
        assertEquals(setOf("e1"), takeAckIds())

        freshGear = null
        enqueueCommands("e2" to "前备箱打开")
        manager.poll()
        coVerify(exactly = 0) { vehicleApi.dispatch("前备箱打开") }
        assertEquals(setOf("e2"), takeAckIds())

        freshGear = 1
        enqueueCommands("e" to "前备箱打开")
        manager.poll()
        coVerify(exactly = 1) { vehicleApi.dispatch("前备箱打开") }
        assertEquals(setOf("e"), takeAckIds())
    }
}
