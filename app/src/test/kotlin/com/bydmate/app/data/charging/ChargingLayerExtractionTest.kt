package com.bydmate.app.data.charging

import com.bydmate.app.data.charging.BetaMapClient
import com.bydmate.app.data.charging.ChargerConnector
import com.bydmate.app.data.charging.ChargerSearchClient
import com.bydmate.app.data.charging.ChargerSelection
import com.bydmate.app.data.charging.ChargerSource
import com.bydmate.app.data.charging.ChargerStation
import com.bydmate.app.data.charging.LatLon
import com.bydmate.app.data.charging.MalankaGatewayClient
import com.bydmate.app.data.charging.StationStatus
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Wave 5B RED tests: clean extraction of the Belarus charging data layer (BetaMapClient,
 * MalankaGatewayClient, Overpass, ChargerSearchClient, ChargerStation, ChargerSelection)
 * into com.bydmate.app.data.charging without agent-layer coupling.
 */
class ChargingLayerExtractionTest {

    private lateinit var betaServer: MockWebServer
    private lateinit var gatewayServer: MockWebServer
    private lateinit var overpassServer: MockWebServer
    private lateinit var client: ChargerSearchClient

    private val betaFixture: String by lazy {
        requireNotNull(javaClass.classLoader?.getResource("beta/map-rsc-national-library.txt")).readText()
    }

    @Before
    fun setUp() {
        betaServer = MockWebServer().apply { dispatcher = failFast(); start() }
        gatewayServer = MockWebServer().apply { dispatcher = failFast(); start() }
        overpassServer = MockWebServer().apply { dispatcher = failFast(); start() }
        client = ChargerSearchClient(OkHttpClient()).apply {
            endpoints = listOf(overpassServer.url("/api/interpreter").toString())
            beta.url = betaServer.url("/map").toString()
            gateway.baseUrl = gatewayServer.url("/central-system/api/v1/").toString()
        }
    }

    @After
    fun tearDown() {
        betaServer.shutdown()
        gatewayServer.shutdown()
        overpassServer.shutdown()
    }

    private fun failFast() = QueueDispatcher().apply {
        setFailFast(MockResponse().setResponseCode(503))
    }

    @Test
    fun `domain models and clients instantiate inside data charging package`() {
        val connector = ChargerConnector(
            standard = "GBT_DC",
            powerKw = 60.0,
            status = "available",
            pricePerKwh = 0.73,
            currency = "BYN",
        )
        val station = ChargerStation(
            name = "Dana Mall",
            address = "Минск, ул. П. Мстиславца, 11",
            operator = "Malanka",
            lat = 53.933,
            lon = 27.651,
            connectors = listOf(connector),
            status = StationStatus.FREE,
            statusAtMs = 1_000L,
        )
        val point = LatLon(53.9313, 27.6461)
        val http = OkHttpClient()
        val beta = BetaMapClient(http)
        val gateway = MalankaGatewayClient(http)
        val search = ChargerSearchClient(http)

        val summary = ChargerSelection.summarize(station.connectors.orEmpty(), ChargeConnector.GBT)
        assertEquals(1, summary?.free)
        assertEquals(StationStatus.FREE, summary?.status)
        assertEquals("beta.by", ChargerSource.BETA.code)
        assertEquals(53.9313, point.lat, 1e-6)
        assertTrue(beta.url.contains("beta.by"))
        assertTrue(gateway.baseUrl.contains("malankabn.by"))
        assertTrue(search.endpoints.isNotEmpty())
    }

    @Test
    fun `findInArea returns typed Result Found with stations inside radius`() = runTest {
        betaServer.dispatcher = QueueDispatcher()
        betaServer.enqueue(MockResponse().setBody(betaFixture))

        val result: Result<ChargerSearchClient.Found> =
            client.findInArea(53.9313, 27.6461, 1_000, ChargeConnector.GBT)
        val found = result.getOrThrow()

        assertEquals(ChargerSource.BETA, found.source)
        assertEquals(7, found.stations.size)
        val first: ChargerStation = found.stations.first()
        val typedConnectors: List<ChargerConnector> = first.connectors.orEmpty()
        assertTrue(typedConnectors.isNotEmpty())
        assertEquals(0, gatewayServer.requestCount)
        assertEquals(0, overpassServer.requestCount)
    }

    @Test
    fun `belarusSnapshot exposes cached BetaMapClient Snapshot without duplicate HTTP fetches`() = runTest {
        betaServer.dispatcher = QueueDispatcher()
        betaServer.enqueue(MockResponse().setBody(betaFixture))

        val initial: BetaMapClient.Snapshot = client.belarusSnapshot().getOrThrow()
        assertFalse(initial.fromCache)
        assertEquals(8, initial.stations.size)
        assertEquals(1, betaServer.requestCount)

        val cached: BetaMapClient.Snapshot = client.belarusSnapshot().getOrThrow()
        assertTrue(cached.fromCache)
        assertEquals(8, cached.stations.size)
        assertEquals(1, betaServer.requestCount)
    }
}
