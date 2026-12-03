package com.bydmate.app.data.remote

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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Safety lock for AlicePollingManager: remote commands from Alice bypass ActionDispatcher.dispatch,
 * so poll() must enforce the full speed-gate policy (windows, sunroof, frunk, unlock, terrain modes,
 * forbidden patterns) and still ack blocked commands so the relay does not retry forever.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AlicePollingSafetyTest {

    private lateinit var server: MockWebServer
    private lateinit var settings: SettingsRepository
    private lateinit var vehicleApi: VehicleApi
    private lateinit var manager: AlicePollingManager

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        val baseUrl = server.url("").toString().trimEnd('/')
        settings = mockk()
        coEvery { settings.getString(SettingsRepository.KEY_ALICE_ENDPOINT, "") } returns baseUrl
        coEvery { settings.getString(SettingsRepository.KEY_ALICE_API_KEY, "") } returns "test-key"
        vehicleApi = mockk()
        coEvery { vehicleApi.dispatch(any()) } returns Result.success(Unit)
        manager = AlicePollingManager(settings, mockk<SharedAdaptiveLoop>(relaxed = true), vehicleApi)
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

    @Test
    fun `poll blocks windows sunroof frunk and forbidden commands when speed is unknown and acks them`() = runTest {
        manager.latestData = null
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

        server.takeRequest() // GET /api/poll
        val ackReq = server.takeRequest()
        assertEquals("/api/ack", ackReq.path)
        val ids = JSONObject(ackReq.body.readUtf8()).getJSONArray("ids")
        assertEquals(5, ids.length())
    }

    @Test
    fun `poll enforces sunroof frunk and window speed thresholds while allowing standstill frunk`() = runTest {
        manager.latestData = diParsData(speed = 90)
        enqueueCommands(
            "a" to "天窗打开50",
            "b" to "前备箱打开",
            "c" to "车窗全开",
        )
        manager.poll()
        coVerify(exactly = 0) { vehicleApi.dispatch("天窗打开50") }
        coVerify(exactly = 0) { vehicleApi.dispatch("前备箱打开") }
        coVerify(exactly = 1) { vehicleApi.dispatch("车窗全开") }
        server.takeRequest(); server.takeRequest()

        manager.latestData = diParsData(speed = 130)
        enqueueCommands("d" to "车窗全开")
        manager.poll()
        coVerify(exactly = 1) { vehicleApi.dispatch("车窗全开") } // still only the speed=90 call
        server.takeRequest(); server.takeRequest()

        manager.latestData = diParsData(speed = 0)
        enqueueCommands("e" to "前备箱打开")
        manager.poll()
        coVerify(exactly = 1) { vehicleApi.dispatch("前备箱打开") }
    }
}
