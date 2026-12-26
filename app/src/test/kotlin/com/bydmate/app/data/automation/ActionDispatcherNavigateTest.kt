package com.bydmate.app.data.automation

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.cluster.ClusterVoiceControl
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.VehicleApi
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ActionDispatcherNavigateTest {
    private val vehicleApi = mockk<VehicleApi>(relaxed = true)
    private val helper = mockk<HelperClient>(relaxed = true)
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val dispatcher = testDispatcher(vehicleApi, helper, app, appStrings = com.bydmate.app.util.AppStrings(app))

    init {
        // The fallback reasons below are asserted in Russian; another test may leave its language set.
        LocalePreferences(app).setLanguage("ru")
    }

    private fun actionDef(payload: String) =
        ActionDef(command = "", displayName = "navi", kind = "navigate", payload = payload)

    /** Dispatches [payload] and returns the result with the activity it started, if any. */
    private suspend fun open(payload: String): Pair<DispatchResult, Intent?> =
        dispatcher.dispatch(actionDef(payload), null) to shadowOf(app).nextStartedActivity

    @Test fun `with no navigator chosen the Yandex Navigator gets shortcuts, points, routes and searches`() = runTest {
        installYandex()
        open("""{"shortcut":"home"}""").let { (res, intent) ->
            assertTrue("home: success", res.success)
            assertEquals("home: action", "ru.yandex.yandexmaps.action.ROUTE_TO_HOME_SHORTCUT", intent!!.action)
            assertEquals("home: package", "ru.yandex.yandexnavi", intent.`package`)
            assertTrue("home: new task", intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        }
        open("""{"shortcut":"work"}""").let { (res, intent) ->
            assertTrue("work: success", res.success)
            assertEquals("work: action", "ru.yandex.yandexmaps.action.ROUTE_TO_WORK_SHORTCUT", intent!!.action)
        }
        open("""{"shortcut":"dacha"}""").let { (res, intent) ->
            assertFalse("unknown shortcut: fails", res.success)
            assertEquals("unknown shortcut: no activity", null, intent)
        }
        open("""{"show":true,"lat":55.75,"lon":37.62,"label":"Кафе"}""").let { (res, intent) ->
            assertTrue("show point: success", res.success)
            assertEquals("show point: action", Intent.ACTION_VIEW, intent!!.action)
            assertTrue("show point: uri", intent.dataString!!.startsWith("yandexnavi://show_point_on_map?lat=55.75&lon=37.62"))
            assertTrue("show point: desc", intent.dataString!!.contains("desc="))
        }
        open("""{"show":true,"lat":55.75,"lon":37.62}""").let { (_, intent) ->
            assertFalse("show point without label: no desc", intent!!.dataString!!.contains("desc="))
        }
        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertTrue("route: success", res.success)
            assertEquals("route: uri", "yandexnavi://build_route_on_map?lat_to=57.0&lon_to=36.0", intent!!.dataString)
        }
        open("""{"query":"кафе"}""").let { (_, intent) ->
            assertTrue("search: uri", intent!!.dataString!!.startsWith("yandexnavi://map_search?text="))
        }
        val query = "аэропорт Сочи"
        open("""{"query":"$query"}""").let { (res, intent) ->
            assertTrue("search with spaces: success", res.success)
            assertEquals("search with spaces: action", Intent.ACTION_VIEW, intent!!.action)
            assertEquals("search with spaces: uri", "yandexnavi://map_search?text=${Uri.encode(query)}", intent.dataString)
        }
    }

    /** #190: the setting sends the route to 2GIS, package pinned, longitude first. */
    @Test fun `2GIS chosen gets the route, search and point, and falls back to Yandex while missing`() = runTest {
        installYandex()
        selectNavigator(RouteNavigatorUris.DGIS)

        // 2GIS chosen but absent, Yandex on the car: the action still works, through Yandex, and says why.
        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertTrue("missing: success", res.success)
            assertTrue("missing: the reason must mention the fallback: ${res.reason}", res.reason!!.contains("2ГИС"))
            assertEquals("missing: uri", "yandexnavi://build_route_on_map?lat_to=57.0&lon_to=36.0", intent!!.dataString)
            assertEquals("missing: package", null, intent.`package`)
        }

        installDgis()
        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertTrue("route: success", res.success)
            assertEquals("route: reason", null, res.reason)
            assertEquals("route: uri", "dgis://2gis.ru/routeSearch/rsType/car/to/36.0,57.0", intent!!.dataString)
            assertEquals("route: package", "ru.dublgis.dgismobile", intent.`package`)
        }
        open("""{"query":"кафе"}""").let { (_, intent) ->
            assertTrue("search: uri", intent!!.dataString!!.startsWith("dgis://2gis.ru/search/"))
        }
        open("""{"show":true,"lat":55.75,"lon":37.62}""").let { (_, intent) ->
            assertEquals("show: uri", "dgis://2gis.ru/geo/37.62,55.75", intent!!.dataString)
        }
    }

    /** #200: the setting sends the route to Yandex Maps' own dialect, no package pin. */
    @Test fun `Yandex Maps chosen gets its own dialect, and falls back to the Navigator while missing`() = runTest {
        installYandex()
        selectNavigator(RouteNavigatorUris.MAPS)

        // Maps chosen but absent: the action still works, through Yandex Navigator, and says why.
        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertTrue("missing: success", res.success)
            assertTrue("missing: the reason must mention the fallback: ${res.reason}", res.reason!!.contains("Яндекс Карты"))
            assertEquals("missing: uri", "yandexnavi://build_route_on_map?lat_to=57.0&lon_to=36.0", intent!!.dataString)
            assertEquals("missing: package", null, intent.`package`)
        }

        installYandexMaps()
        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertTrue("route: success", res.success)
            assertEquals("route: reason", null, res.reason)
            assertEquals("route: uri", "yandexmaps://maps.yandex.ru/?rtext=~57.0,36.0&rtt=auto", intent!!.dataString)
            assertEquals("route: package", null, intent.`package`)
        }
        open("""{"query":"кафе"}""").let { (_, intent) ->
            assertTrue("search: uri", intent!!.dataString!!.startsWith("yandexmaps://maps.yandex.ru/?text="))
        }
        open("""{"show":true,"lat":55.75,"lon":37.62}""").let { (_, intent) ->
            assertEquals("show: uri", "yandexmaps://maps.yandex.ru/?pt=55.75,37.62&z=14", intent!!.dataString)
        }
        // Maps chosen also covers «поехали домой/на работу» - navigateMaps() has its own
        // ROUTE_TO_HOME/WORK dialect for that.
        open("""{"shortcut":"home"}""").let { (res, intent) ->
            assertTrue("home: success", res.success)
            assertEquals("home: action", "ru.yandex.yandexmaps.action.ROUTE_TO_HOME_SHORTCUT", intent!!.action)
            assertEquals("home: package", "ru.yandex.yandexmaps", intent.`package`)
        }
        // Review P2: with Maps chosen, «поехали домой» (go=true) must not wait for the Navigator's
        // «Поехали» button - that a11y read only ever looks at the Navigator's window. Without the
        // fix autoGoSupported stays true for any shortcut, and the dispatch fails with the
        // "не удалось проверить маршрут" a11y timeout even though Maps opened successfully.
        val go = dispatcher.dispatch(actionDef("""{"shortcut":"home","go":true}"""), null)
        assertTrue("go on a Maps shortcut must not wait for the Navigator's «Поехали»: ${go.reason}", go.success)
    }

    /** #305: the setting sends the route to Waze, package pinned, latitude first. */
    @Test fun `Waze chosen gets routes, searches and favorites, and falls back to Yandex while missing`() = runTest {
        installYandex()
        selectNavigator("waze")

        // Waze chosen but absent: the action still works, through Yandex, and says why.
        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertTrue("missing: success", res.success)
            assertTrue("missing: the reason must mention the fallback: ${res.reason}", res.reason!!.contains("Waze"))
            assertEquals("missing: uri", "yandexnavi://build_route_on_map?lat_to=57.0&lon_to=36.0", intent!!.dataString)
            assertEquals("missing: package", null, intent.`package`)
        }
        // Waze chosen but absent: Home stays on the Navigator's own shortcut, with fallback navigatorNote.
        open("""{"shortcut":"home"}""").let { (res, intent) ->
            assertEquals("missing, home: action", "ru.yandex.yandexmaps.action.ROUTE_TO_HOME_SHORTCUT", intent!!.action)
            assertTrue("missing, home: navigatorNote names Waze: ${res.navigatorNote}", res.navigatorNote!!.contains("Waze"))
        }

        installWaze()
        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertTrue("route: success", res.success)
            assertEquals("route: reason", null, res.reason)
            assertEquals("route: uri", "waze://?ll=57.0,36.0&navigate=yes", intent!!.dataString)
            assertEquals("route: package", "com.waze", intent.`package`)
        }
        open("""{"query":"кафе"}""").let { (_, intent) ->
            assertTrue("search: uri", intent!!.dataString!!.startsWith("waze://?q="))
        }
        open("""{"show":true,"lat":55.75,"lon":37.62}""").let { (_, intent) ->
            assertEquals("show: uri", "waze://?ll=55.75,37.62", intent!!.dataString)
        }
        // #334: Home/Work with Waze chosen goes to Waze's own saved favorites, not to Yandex.
        open("""{"shortcut":"home"}""").let { (res, intent) ->
            assertTrue("home: success", res.success)
            assertEquals("home: uri", "waze://?favorite=home&navigate=yes", intent!!.dataString)
            assertEquals("home: package", "com.waze", intent.`package`)
        }
        open("""{"shortcut":"work"}""").let { (_, intent) ->
            assertEquals("work: uri", "waze://?favorite=work&navigate=yes", intent!!.dataString)
        }
        // The Waze favorite link starts the route itself, and «Поехали» is pressed through the
        // Yandex Navigator's a11y window that Waze does not have: nothing waits for it.
        assertFalse("home: no auto go", dispatcher.autoGoSupported(org.json.JSONObject("""{"shortcut":"home"}""")))
        assertFalse("route: no auto go", dispatcher.autoGoSupported(org.json.JSONObject("""{"lat":57.0,"lon":36.0}""")))
    }

    /** End-to-end a11y dialog wiring: Organic Maps accepts known «ОК» confirm dialogs and refuses
     *  unknown dialogs («Скачать») as BLOCKED instead of mistaking them for active guidance. */
    @Test fun `Organic Maps auto-go wires expectDialogs for known confirms and blocks unknown dialogs`() = runTest {
        installOrganicMaps()
        selectNavigator(RouteNavigatorUris.MAPSME)
        dispatcher.currentGpsPoint = { 55.75 to 37.62 }
        fun node(text: String) = mockk<android.view.accessibility.AccessibilityNodeInfo>(relaxed = true).also {
            io.mockk.every { it.text } returns text
            io.mockk.every { it.isEnabled } returns true
            io.mockk.every { it.isClickable } returns true
            io.mockk.every { it.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) } returns true
        }
        fun omRoot(start: android.view.accessibility.AccessibilityNodeInfo? = null, dlg: android.view.accessibility.AccessibilityNodeInfo? = null) =
            mockk<android.view.accessibility.AccessibilityNodeInfo>(relaxed = true).also { r ->
                io.mockk.every { r.packageName } returns "app.organicmaps"
                io.mockk.every { r.findAccessibilityNodeInfosByText("Начать") } returns listOfNotNull(start)
                io.mockk.every { r.findAccessibilityNodeInfosByText("Start") } returns emptyList()
                io.mockk.every { r.findAccessibilityNodeInfosByViewId("android:id/button1") } returns listOfNotNull(dlg)
            }
        val prevConnected = com.bydmate.app.cluster.SteeringWheelKeyService.isConnected
        io.mockk.mockkObject(com.bydmate.app.cluster.SteeringWheelKeyService.Companion)
        try {
            com.bydmate.app.cluster.SteeringWheelKeyService.isConnected = true
            val svc = mockk<com.bydmate.app.cluster.SteeringWheelKeyService>(relaxed = true)
            io.mockk.every { com.bydmate.app.cluster.SteeringWheelKeyService.instance } returns svc
            val start1 = node("Начать"); val okBtn = node("ОК"); var step = 0
            io.mockk.every { svc.findNavigatorRoot(any()) } answers {
                when (step++) { 0 -> null; 1, 2, 3 -> omRoot(start = start1); 4, 5 -> omRoot(dlg = okBtn); else -> null }
            }
            val okRes = dispatcher.dispatch(actionDef("""{"lat":57.0,"lon":36.0,"go":true}"""), null)
            assertTrue("known OM dialog must succeed: ${okRes.reason}", okRes.success)
            io.mockk.verify(exactly = 1) { okBtn.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) }

            val start2 = node("Начать"); val dlBtn = node("Скачать"); step = 0
            io.mockk.every { svc.findNavigatorRoot(any()) } answers {
                when (step++) { 0 -> null; 1, 2, 3 -> omRoot(start = start2); else -> omRoot(dlg = dlBtn) }
            }
            val dlRes = dispatcher.dispatch(actionDef("""{"lat":57.0,"lon":36.0,"go":true}"""), null)
            assertFalse("unknown OM dialog must NOT report success", dlRes.success)
            io.mockk.verify(exactly = 0) { dlBtn.performAction(any()) }
        } finally {
            io.mockk.unmockkObject(com.bydmate.app.cluster.SteeringWheelKeyService.Companion)
            com.bydmate.app.cluster.SteeringWheelKeyService.isConnected = prevConnected
        }
    }

    /** #305 + Maps.me (2026-12): AgentTools waits for the package the intent was pinned to, so
     *  this must agree with sendNavigateIntent: pinned for an installed 2GIS/Waze (Waze
     *  Home/Work included, #334) and for Maps.me, never for Maps or Yandex. */
    @Test fun willOpenPinned_follows_the_routing() {
        installYandex()
        selectNavigator("waze")
        assertEquals(null, dispatcher.willOpenPinned(org.json.JSONObject("""{"lat":57.0,"lon":36.0}""")))

        installWaze()
        assertEquals("com.waze", dispatcher.willOpenPinned(org.json.JSONObject("""{"lat":57.0,"lon":36.0}""")))
        assertEquals(null, dispatcher.willOpenPinned(org.json.JSONObject("""{"app":"maps","lat":57.0,"lon":36.0}""")))
        assertEquals("com.waze", dispatcher.willOpenPinned(org.json.JSONObject("""{"shortcut":"home"}""")))

        // Maps.me chosen: pinned to the first installed family package — the Google build
        // while Organic Maps is absent.
        installMapsme()
        selectNavigator(RouteNavigatorUris.MAPSME)
        assertEquals(
            "com.mapswithme.maps.pro",
            dispatcher.willOpenPinned(org.json.JSONObject("""{"lat":57.0,"lon":36.0}""")),
        )

        // Organic Maps outranks the Google build in the family: the dialect follows the pin.
        installOrganicMaps()
        assertEquals(
            "app.organicmaps",
            dispatcher.willOpenPinned(org.json.JSONObject("""{"lat":57.0,"lon":36.0}""")),
        )
    }

    /** Maps.me (2026-12): the Google build speaks geo: only — the point opens, the driver
     *  builds the route himself, and the success reason says so. No GPS involved at all. */
    @Test fun `Mapsme chosen gets geo links with the manual-route note`() = runTest {
        installMapsme()
        selectNavigator(RouteNavigatorUris.MAPSME)

        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertTrue("route: success", res.success)
            assertEquals("route: uri", "geo:0,0?q=57.0,36.0", intent!!.dataString)
            assertEquals("route: package", "com.mapswithme.maps.pro", intent.`package`)
            // The Google build keeps the plain VIEW intent: no task clearing.
            assertEquals("route: no clear-task flag", 0, intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK)
            assertTrue(
                "route: the reason must tell the driver to build the route: ${res.reason}",
                res.reason!!.contains("Maps.me"),
            )
        }
        // The Google build cannot search from outside (verified live 2026-12-23: geo:0,0?q=
        // opens the map without a search) — an honest refusal, the app is not launched.
        open("""{"query":"кафе"}""").let { (res, intent) ->
            assertFalse("search: fails", res.success)
            assertEquals("search: no activity", null, intent)
            assertTrue(
                "search: the reason must name the limitation: ${res.reason}",
                res.reason!!.contains("Maps.me"),
            )
        }
        open("""{"show":true,"lat":55.75,"lon":37.62,"label":"Кафе"}""").let { (res, intent) ->
            assertTrue("show: success", res.success)
            assertEquals(
                "show: uri",
                "geo:0,0?q=55.75,37.62(%D0%9A%D0%B0%D1%84%D0%B5)",
                intent!!.dataString,
            )
        }
    }

    /** Organic Maps is the family member that still takes the mapsme:// route: full auto-route
     *  with the mandatory own start point (sll), search and pins ride the same geo: contract. */
    @Test fun `with Organic Maps installed the route rides the mapsme dialect`() = runTest {
        installOrganicMaps()
        selectNavigator(RouteNavigatorUris.MAPSME)
        dispatcher.currentGpsPoint = { 55.1 to 37.2 }

        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertTrue("route: success", res.success)
            assertEquals("route: reason", null, res.reason)
            assertEquals(
                "route: uri",
                "mapsme://route?sll=55.1,37.2&saddr=&dll=57.0,36.0&daddr=&type=vehicle",
                intent!!.dataString,
            )
            assertEquals("route: package", "app.organicmaps", intent.`package`)
            // Organic Maps with a live task drops a VIEW link handed task-to-front; clearing
            // the task sends it through the cold-start Splash path instead (live 2026-12-26).
            assertTrue(
                "route: Organic Maps intent must clear the task",
                intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK != 0,
            )
        }
        // Search and pins stay on geo: for the whole family and must NOT clear a live OM task.
        open("""{"query":"кафе"}""").let { (_, intent) ->
            assertEquals("search: uri", "geo:0,0?q=%D0%BA%D0%B0%D1%84%D0%B5", intent!!.dataString)
            assertEquals("search: no clear-task flag", 0, intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        open("""{"show":true,"lat":55.75,"lon":37.62}""").let { (_, intent) ->
            assertEquals("show: no clear-task flag", 0, intent!!.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        // show:true without coordinates must refuse honestly instead of building geo:0,0?q=NaN,NaN.
        open("""{"show":true,"query":"кафе"}""").let { (res, intent) ->
            assertFalse("show without coords fails", res.success)
            assertEquals("show without coords sends no activity", null, intent)
        }
        // Only the route needs the car's own point.
        dispatcher.currentGpsPoint = { null }
        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertFalse("route: no gps fails", res.success)
            assertEquals("route: no activity", null, intent)
        }
        open("""{"query":"кафе"}""").let { (res, intent) ->
            assertTrue("search: no gps needed", res.success)
            assertEquals("search: uri", "geo:0,0?q=%D0%BA%D0%B0%D1%84%D0%B5", intent!!.dataString)
        }
    }

    /** Maps.me has no saved Home/Work: the action names the way that does work, a BYDMate Place. */
    @Test fun `Mapsme chosen refuses the Home shortcut with the Places advice`() = runTest {
        installMapsme()
        selectNavigator(RouteNavigatorUris.MAPSME)

        open("""{"shortcut":"home"}""").let { (res, intent) ->
            assertFalse("home: fails", res.success)
            assertEquals("home: no activity", null, intent)
        }
    }

    /** The chain end to end: 2GIS chosen and missing, only Maps.me on the car, so Maps.me navigates. */
    @Test fun `a missing 2GIS falls through to Mapsme when nothing else is installed`() = runTest {
        installMapsme()
        selectNavigator(RouteNavigatorUris.DGIS)

        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertTrue("fallback: success", res.success)
            assertTrue("fallback: reason names the missing choice: ${res.reason}", res.reason!!.contains("2ГИС"))
            assertTrue(
                "fallback: the reason must carry the manual-route note: ${res.reason}",
                res.reason!!.contains("Maps.me"),
            )
            assertEquals("fallback: uri", "geo:0,0?q=57.0,36.0", intent!!.dataString)
            assertEquals("fallback: package", "com.mapswithme.maps.pro", intent.`package`)
        }
    }

    /** No known navigator at all: the honest refusal, before any split teardown. */
    @Test fun `with no navigation app installed the action refuses honestly`() = runTest {
        selectNavigator(RouteNavigatorUris.YANDEX)

        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertFalse("nothing installed: fails", res.success)
            assertEquals("nothing installed: no activity", null, intent)
        }
    }

    /** The start button is pressable on the Organic Maps route screen and the Yandex Navigator
     *  only: the Google Maps.me builds open the point, the driver builds the route himself. */
    @Test fun `autoGoSupported follows the resolved navigator`() {
        installYandex()
        installDgis()
        installMapsme()
        val route = """{"lat":57.0,"lon":36.0}"""
        val shortcut = """{"shortcut":"home"}"""

        selectNavigator(RouteNavigatorUris.YANDEX)
        assertTrue("yandex route: auto go", dispatcher.autoGoSupported(org.json.JSONObject(route)))
        assertTrue("yandex shortcut: auto go", dispatcher.autoGoSupported(org.json.JSONObject(shortcut)))

        selectNavigator(RouteNavigatorUris.MAPSME)
        assertFalse("Maps.me route on the Google build: no auto go", dispatcher.autoGoSupported(org.json.JSONObject(route)))
        assertFalse("Maps.me shortcut: no auto go", dispatcher.autoGoSupported(org.json.JSONObject(shortcut)))

        installOrganicMaps()
        assertTrue("Maps.me route on Organic Maps: auto go", dispatcher.autoGoSupported(org.json.JSONObject(route)))
        assertFalse("Maps.me shortcut on Organic Maps: no auto go", dispatcher.autoGoSupported(org.json.JSONObject(shortcut)))

        selectNavigator(RouteNavigatorUris.DGIS)
        assertFalse("dgis route: no auto go", dispatcher.autoGoSupported(org.json.JSONObject(route)))
        assertTrue(
            "dgis shortcut with Yandex installed falls back to Yandex: auto go",
            dispatcher.autoGoSupported(org.json.JSONObject(shortcut)),
        )
    }

    /** PR #600 B1: with 2GIS selected and Yandex Navigator installed, Home/Work keeps routing
     *  through Yandex Navigator as before; without Yandex installed it refuses honestly. */
    @Test fun `2GIS Home shortcut keeps using Yandex Navigator when installed and refuses when absent`() = runTest {
        installDgis()
        selectNavigator(RouteNavigatorUris.DGIS)

        // Without Yandex installed: honest refusal and autoGoSupported == false.
        assertFalse(dispatcher.autoGoSupported(org.json.JSONObject("""{"shortcut":"home"}""")))
        open("""{"shortcut":"home"}""").let { (res, intent) ->
            assertFalse("dgis shortcut without yandex fails", res.success)
            assertEquals("dgis shortcut without yandex sends no intent", null, intent)
        }

        // With Yandex installed: legacy shortcut intent goes to Yandex Navigator with honest note.
        installYandex()
        assertTrue(dispatcher.autoGoSupported(org.json.JSONObject("""{"shortcut":"home"}""")))
        open("""{"shortcut":"home"}""").let { (res, intent) ->
            assertTrue("dgis shortcut with yandex succeeds", res.success)
            assertEquals("ru.yandex.yandexmaps.action.ROUTE_TO_HOME_SHORTCUT", intent!!.action)
            assertEquals("ru.yandex.yandexnavi", intent.`package`)
            assertTrue(
                "installed 2GIS shortcut fallback must name 2GIS and Yandex without 'Не установлено': ${res.navigatorNote}",
                res.navigatorNote != null &&
                    res.navigatorNote.contains("2ГИС") &&
                    res.navigatorNote.contains("Яндекс") &&
                    !res.navigatorNote.contains("Не установлено"),
            )
        }
    }

    @Test fun `Yandex Maps as fallback propagates navigatorNote across route, search, show and shortcut, while explicit app=maps stays silent`() = runTest {
        installYandexMaps()
        selectNavigator(RouteNavigatorUris.WAZE)

        open("""{"lat":57.0,"lon":36.0}""").let { (res, intent) ->
            assertTrue(res.success)
            assertEquals("yandexmaps://maps.yandex.ru/?rtext=~57.0,36.0&rtt=auto", intent!!.dataString)
            assertTrue("fallback route note must name Waze: ${res.navigatorNote}", res.navigatorNote?.contains("Waze") == true)
        }
        open("""{"query":"кафе"}""").let { (res, intent) ->
            assertTrue(res.success)
            assertTrue(intent!!.dataString!!.startsWith("yandexmaps://maps.yandex.ru/?text="))
            assertTrue("fallback search note must name Waze: ${res.navigatorNote}", res.navigatorNote?.contains("Waze") == true)
        }
        open("""{"show":true,"lat":55.75,"lon":37.62}""").let { (res, intent) ->
            assertTrue(res.success)
            assertEquals("yandexmaps://maps.yandex.ru/?pt=55.75,37.62&z=14", intent!!.dataString)
            assertTrue("fallback show note must name Waze: ${res.navigatorNote}", res.navigatorNote?.contains("Waze") == true)
        }
        open("""{"shortcut":"home"}""").let { (res, intent) ->
            assertTrue(res.success)
            assertEquals("ru.yandex.yandexmaps.action.ROUTE_TO_HOME_SHORTCUT", intent!!.action)
            assertTrue("fallback shortcut note must name Waze: ${res.navigatorNote}", res.navigatorNote?.contains("Waze") == true)
        }
        // Explicit app="maps" overrides settings directly: never emit a missing-navigator fallback note.
        open("""{"app":"maps","lat":57.0,"lon":36.0}""").let { (res, _) ->
            assertTrue(res.success)
            assertEquals("explicit app=maps must not emit fallback navigatorNote", null, res.navigatorNote)
        }
    }

    // --- willOpenMaps: what AgentTools asks to pick the right foreground-verification app ---

    @Test fun `willOpenMaps follows an explicit app and the installed Maps setting`() {
        assertTrue("explicit app maps", dispatcher.willOpenMaps(org.json.JSONObject("""{"app":"maps"}""")))

        selectNavigator(RouteNavigatorUris.MAPS)
        assertFalse("setting maps, not installed",
            dispatcher.willOpenMaps(org.json.JSONObject("""{"lat":57.0,"lon":36.0}""")))

        installYandexMaps()
        assertTrue("setting maps, installed", dispatcher.willOpenMaps(org.json.JSONObject("""{"lat":57.0,"lon":36.0}""")))
        assertTrue("setting maps, shortcut", dispatcher.willOpenMaps(org.json.JSONObject("""{"shortcut":"home"}""")))
    }

    /** Same as [installDgis], for the Yandex Navigator: the chain needs it on board to fall back to. */
    private fun installYandex() {
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(
            android.content.ComponentName("ru.yandex.yandexnavi", "ru.yandex.yandexnavi.Main"))
        pm.addIntentFilterForActivity(
            android.content.ComponentName("ru.yandex.yandexnavi", "ru.yandex.yandexnavi.Main"),
            android.content.IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            },
        )
    }

    /** Same as [installDgis], for Maps.me's store package (2026-12). */
    private fun installMapsme() {
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(
            android.content.ComponentName("com.mapswithme.maps.pro", "com.mapswithme.maps.pro.MainActivity"))
        pm.addIntentFilterForActivity(
            android.content.ComponentName("com.mapswithme.maps.pro", "com.mapswithme.maps.pro.MainActivity"),
            android.content.IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            },
        )
    }

    /** Same as [installDgis], for Organic Maps — the family member with the mapsme:// dialect. */
    private fun installOrganicMaps() {
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(
            android.content.ComponentName("app.organicmaps", "app.organicmaps.MainActivity"))
        pm.addIntentFilterForActivity(
            android.content.ComponentName("app.organicmaps", "app.organicmaps.MainActivity"),
            android.content.IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            },
        )
    }

    private fun selectNavigator(value: String) {
        app.getSharedPreferences(RouteNavigatorUris.PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .edit().putString(RouteNavigatorUris.KEY_ROUTE_NAVIGATOR, value).commit()
    }

    /** The dispatcher probes for 2GIS with getLaunchIntentForPackage, so the shadow needs a
     *  launcher activity for that package, not just an installed-package entry. */
    private fun installDgis() {
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(
            android.content.ComponentName("ru.dublgis.dgismobile", "ru.dublgis.dgismobile.Main"))
        pm.addIntentFilterForActivity(
            android.content.ComponentName("ru.dublgis.dgismobile", "ru.dublgis.dgismobile.Main"),
            android.content.IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            },
        )
    }

    /** Same as [installDgis], for Waze (#305). */
    private fun installWaze() {
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(android.content.ComponentName("com.waze", "com.waze.FreeMapAppActivity"))
        pm.addIntentFilterForActivity(
            android.content.ComponentName("com.waze", "com.waze.FreeMapAppActivity"),
            android.content.IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            },
        )
    }

    /** Same as [installDgis], for one of the store variants of Yandex Maps (#200). */
    private fun installYandexMaps() {
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(
            android.content.ComponentName("ru.yandex.yandexmaps", "ru.yandex.yandexmaps.Main"))
        pm.addIntentFilterForActivity(
            android.content.ComponentName("ru.yandex.yandexmaps", "ru.yandex.yandexmaps.Main"),
            android.content.IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            },
        )
    }
}
