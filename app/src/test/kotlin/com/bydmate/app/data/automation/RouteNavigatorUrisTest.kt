package com.bydmate.app.data.automation

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #190: the Yandex links must stay byte-for-byte what every released build sent, and the 2GIS
 * ones must carry the longitude first — the mistake this object exists to make impossible.
 * Robolectric because the query encoder is android.net.Uri.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RouteNavigatorUrisTest {

    @Test fun `unknown and missing values resolve to yandex`() {
        assertEquals(RouteNavigatorUris.YANDEX, RouteNavigatorUris.normalize(null))
        assertEquals(RouteNavigatorUris.YANDEX, RouteNavigatorUris.normalize(""))
        assertEquals(RouteNavigatorUris.YANDEX, RouteNavigatorUris.normalize("2gis"))
        assertEquals(RouteNavigatorUris.DGIS, RouteNavigatorUris.normalize("dgis"))
    }

    @Test fun `packages follow the selection`() {
        assertEquals("ru.yandex.yandexnavi", RouteNavigatorUris.packageOf(RouteNavigatorUris.YANDEX))
        assertEquals("ru.dublgis.dgismobile", RouteNavigatorUris.packageOf(RouteNavigatorUris.DGIS))
    }

    @Test fun `yandex links are unchanged`() {
        assertEquals(
            "yandexnavi://map_search?text=%D0%BA%D0%B0%D1%84%D0%B5",
            RouteNavigatorUris.search(RouteNavigatorUris.YANDEX, "кафе"),
        )
        assertEquals(
            "yandexnavi://show_point_on_map?lat=55.75&lon=37.62&zoom=14",
            RouteNavigatorUris.showPoint(RouteNavigatorUris.YANDEX, 55.75, 37.62, null),
        )
        assertEquals(
            "yandexnavi://show_point_on_map?lat=55.75&lon=37.62&zoom=14&desc=%D0%9A%D0%B0%D1%84%D0%B5",
            RouteNavigatorUris.showPoint(RouteNavigatorUris.YANDEX, 55.75, 37.62, "Кафе"),
        )
        assertEquals(
            "yandexnavi://build_route_on_map?lat_to=57.0&lon_to=36.0",
            RouteNavigatorUris.route(RouteNavigatorUris.YANDEX, 57.0, 36.0),
        )
    }

    @Test fun `2gis links take the longitude first`() {
        assertEquals(
            "dgis://2gis.ru/geo/37.62,55.75",
            RouteNavigatorUris.showPoint(RouteNavigatorUris.DGIS, 55.75, 37.62, "Кафе"),
        )
        assertEquals(
            "dgis://2gis.ru/routeSearch/rsType/car/to/36.0,57.0",
            RouteNavigatorUris.route(RouteNavigatorUris.DGIS, 57.0, 36.0),
        )
    }

    @Test fun `2gis search encodes spaces and cyrillic`() {
        assertEquals(
            "dgis://2gis.ru/search/%D0%BA%D0%B0%D1%84%D0%B5%20%D1%83%20%D0%B4%D0%BE%D0%BC%D0%B0",
            RouteNavigatorUris.search(RouteNavigatorUris.DGIS, "кафе у дома"),
        )
    }

    /** The pin caption is a Yandex-only parameter; the 2GIS geo link must not grow one. */
    @Test fun `2gis show point ignores the label`() {
        assertEquals(
            RouteNavigatorUris.showPoint(RouteNavigatorUris.DGIS, 55.75, 37.62, null),
            RouteNavigatorUris.showPoint(RouteNavigatorUris.DGIS, 55.75, 37.62, "Кафе"),
        )
    }

    /** #200: the Maps dialect is per-command and never reachable from the settings value. */
    @Test fun `maps links use the yandexmaps scheme`() {
        assertEquals("yandexmaps://maps.yandex.ru/?rtext=~55.75,37.62&rtt=auto",
            RouteNavigatorUris.mapsRoute(55.75, 37.62))
        assertEquals("yandexmaps://maps.yandex.ru/?pt=55.75,37.62&z=14",
            RouteNavigatorUris.mapsShowPoint(55.75, 37.62))
        assertEquals("yandexmaps://maps.yandex.ru/?text=%D0%BA%D0%B0%D1%84%D0%B5",
            RouteNavigatorUris.mapsSearch("кафе"))
    }

    /** #200: Maps grew into the third settings value, alongside its per-command app="maps" use. */
    @Test fun `maps is a valid settings selection`() {
        assertEquals(RouteNavigatorUris.MAPS, RouteNavigatorUris.normalize(RouteNavigatorUris.MAPS))
    }

    /** #305: Waze is the fourth settings value; its links put the latitude first. */
    @Test fun `waze is a valid settings selection with its own package`() {
        assertEquals("waze", RouteNavigatorUris.normalize("waze"))
        assertEquals("com.waze", RouteNavigatorUris.packageOf("waze"))
    }

    @Test fun `waze links take the latitude first`() {
        assertEquals("waze://?ll=57.0,36.0&navigate=yes", RouteNavigatorUris.route("waze", 57.0, 36.0))
        assertEquals("waze://?ll=55.75,37.62", RouteNavigatorUris.showPoint("waze", 55.75, 37.62, "Кафе"))
    }

    @Test fun `waze search encodes spaces and cyrillic`() {
        assertEquals(
            "waze://?q=%D0%BA%D0%B0%D1%84%D0%B5%20%D1%83%20%D0%B4%D0%BE%D0%BC%D0%B0",
            RouteNavigatorUris.search("waze", "кафе у дома"),
        )
    }

    /** Maps.me is the fifth settings value: Organic Maps first (the mapsme:// dialect), then
     *  the Google store and legacy builds. */
    @Test fun `mapsme is a valid settings selection with its own packages`() {
        assertEquals("mapsme", RouteNavigatorUris.normalize("mapsme"))
        assertEquals(
            listOf("app.organicmaps", "com.mapswithme.maps.pro", "com.mapswithme.maps"),
            RouteNavigatorUris.packagesOf(RouteNavigatorUris.MAPSME),
        )
        assertEquals(true, RouteNavigatorUris.supportsMapsmeDialect("app.organicmaps"))
        assertEquals(false, RouteNavigatorUris.supportsMapsmeDialect("com.mapswithme.maps.pro"))
        assertEquals(false, RouteNavigatorUris.supportsMapsmeDialect(null))
    }

    /**
     * Organic Maps' route link is the strict five-parameter dialect (mwm_url.cpp erases its
     * pattern as parameters match): sll, saddr, dll, daddr, type — in this exact order,
     * latitude first.
     */
    @Test fun `mapsme route link carries the strict parameter order with the mandatory sll`() {
        assertEquals(
            "mapsme://route?sll=55.1,37.2&saddr=&dll=57.0,36.0&daddr=&type=vehicle",
            RouteNavigatorUris.mapsmeRoute(57.0, 36.0, fromLat = 55.1, fromLon = 37.2),
        )
    }

    /** The Google builds' only entry: the geo: point with the optional caption in parentheses. */
    @Test fun `mapsme point rides the geo contract with the optional caption`() {
        assertEquals(
            "geo:0,0?q=57.0,36.0",
            RouteNavigatorUris.mapsmePoint(57.0, 36.0, null),
        )
        assertEquals(
            "geo:0,0?q=57.0,36.0(%D0%9A%D0%B0%D1%84%D0%B5)",
            RouteNavigatorUris.mapsmePoint(57.0, 36.0, "Кафе"),
        )
    }

    @Test fun `mapsme search rides the geo contract`() {
        assertEquals(
            "geo:0,0?q=%D0%BA%D0%B0%D1%84%D0%B5",
            RouteNavigatorUris.mapsmeSearch("кафе"),
        )
    }
}
