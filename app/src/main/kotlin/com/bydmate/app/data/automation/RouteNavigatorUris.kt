package com.bydmate.app.data.automation

import android.net.Uri
import com.bydmate.app.navdata.NavPackages

/**
 * Deep links of the map apps the `navigate` action can open (#190, #200, #305, Maps.me 2026-12):
 * Yandex Navigator (default), 2GIS, Yandex Maps, Waze or Maps.me, chosen by the user in settings.
 *
 * The schemes disagree on everything except the intent action: Yandex takes named `lat`/`lon`
 * parameters, 2GIS takes a path segment with the LONGITUDE first, and the Maps.me family speaks
 * one of two dialects by the pinned package (see [supportsMapsmeDialect]): Organic Maps still
 * takes the strict five-parameter mapsme:// route link (mwm_url.cpp erases its pattern as
 * parameters match, a missing one makes the whole link Incorrect), while the Google Maps.me
 * builds take only the standard geo: contract — the destination point opens and the driver
 * builds the route with the button. Keeping the shapes here means the dispatcher branches once
 * on the app and never on the coordinate order.
 *
 * The navigator used is RESOLVED through one chain ([resolve]): the chosen app, and when it is
 * not installed the first installed known navigator in the UI order — Maps.me last — so the
 * action still works on cars without any Yandex app. Everything downstream consumes the resolved
 * id, never the raw setting.
 */
@Suppress("TooManyFunctions") // the resolver and one builder per deep-link shape, all dialects in one place
object RouteNavigatorUris {

    /** SharedPreferences file the voice/agent settings already live in. */
    const val PREFS_NAME = "voice"
    const val KEY_ROUTE_NAVIGATOR = "route_navigator"

    const val YANDEX = "yandex"
    const val DGIS = "dgis"

    /**
     * Third settings value (#200): the same yandexmaps:// dialect that `app="maps"` reaches
     * per-command (see below) is now also a persisted "Навигатор для маршрутов" choice, so
     * routes/search/points without an explicit `app` land here too.
     */
    const val MAPS = "maps"

    /** Fourth settings value (#305): Waze, `waze://` with the latitude first. */
    const val WAZE = "waze"

    /**
     * Fifth settings value (Maps.me 2026-12), the whole family: Organic Maps keeps the full
     * mapsme:// dialect (route + start button), the Google builds speak geo: only. Package
     * pinned intents either way; the dialect follows the pinned package.
     */
    const val MAPSME = "mapsme"

    const val YANDEX_PACKAGE = "ru.yandex.yandexnavi"
    const val DGIS_PACKAGE = "ru.dublgis.dgismobile"
    const val WAZE_PACKAGE = "com.waze"

    /** The store build the car runs; the legacy package is the second candidate (fleet cars differ). */
    const val MAPSME_PACKAGE = "com.mapswithme.maps.pro"

    /** Log/diagnostic names of the three deep links. */
    const val MODE_SEARCH = "search"
    const val MODE_SHOW = "show"
    const val MODE_ROUTE = "route"

    /** Package candidates of a navigator id, in launch priority order. */
    fun packagesOf(navigator: String): List<String> = when (normalize(navigator)) {
        DGIS -> listOf(DGIS_PACKAGE)
        WAZE -> listOf(WAZE_PACKAGE)
        MAPS -> NavPackages.YANDEX_MAPS.toList()
        MAPSME -> NavPackages.MAPSME_FAMILY.toList()
        else -> NavPackages.YANDEX_NAVI.toList()
    }

    /** Primary package of a navigator id (diagnostics, preset warnings, log names). */
    fun packageOf(navigator: String): String = packagesOf(navigator).first()

    /** The first candidate of [navigator] present on the car — the package a pinned intent
     *  lands on; null when the navigator is not installed at all. */
    fun firstInstalledPackage(navigator: String, isInstalled: (String) -> Boolean): String? =
        packagesOf(navigator).firstOrNull(isInstalled)

    /**
     * Whether [pkg] is the family member that still takes the mapsme:// route dialect — Organic
     * Maps. The Google Maps.me builds dropped custom schemes entirely (v18.1.3 manifest has
     * only geo:/ge0:/https): their route degrades to opening the destination point, the driver
     * builds the route with the button himself. Null (nothing pinned) means no.
     */
    fun supportsMapsmeDialect(pkg: String?): Boolean = pkg in NavPackages.ORGANIC_MAPS

    /** The settings order — the fallback chain walks it and Maps.me sits at its very end. */
    val UI_ORDER = listOf(YANDEX, DGIS, MAPS, WAZE, MAPSME)

    /** Stored value normalised: anything unset or unknown is the Yandex Navigator default. */
    fun normalize(value: String?): String = when (value) {
        DGIS -> DGIS
        MAPS -> MAPS
        WAZE -> WAZE
        MAPSME -> MAPSME
        else -> YANDEX
    }

    /**
     * The one navigator chain every consumer shares: [chosen] when installed, else the first
     * installed known navigator in [UI_ORDER] (Maps.me last, #2 of the user's decisions), else
     * nothing. Returns (resolved, requested): requested != null names the choice that was not
     * installed and triggered the fallback; resolved == null means no known navigator is
     * installed at all — callers answer with the honest "навигатор не установлен" error.
     * [isInstalled] answers "is this package on the car" (a launcher intent exists); the object
     * itself has no Android context, so the caller supplies the probe.
     */
    fun resolve(chosen: String?, isInstalled: (String) -> Boolean): Pair<String?, String?> {
        val picked = normalize(chosen)
        if (packagesOf(picked).any(isInstalled)) return picked to null
        for (id in UI_ORDER) {
            if (id == picked) continue
            if (packagesOf(id).any(isInstalled)) return id to picked
        }
        return null to picked
    }

    /**
     * Packages «навигатор» launches, tried in order (#334, #416): the packages of the chosen
     * app, then the installed known navigators in the UI order (Maps.me last) — the old
     * unconditional Yandex tail is gone, the chain only extends when the head is missing.
     */
    fun launchPackages(chosen: String?, isInstalled: (String) -> Boolean): List<String> {
        val picked = normalize(chosen)
        val tail = UI_ORDER.filter { it != picked && packagesOf(it).any(isInstalled) }
        return packagesOf(picked) + tail.flatMap { packagesOf(it) }
    }

    /** Free-text search on the map ("найди кафе"). */
    fun search(navigator: String, query: String): String = when (normalize(navigator)) {
        DGIS -> "dgis://2gis.ru/search/${Uri.encode(query)}"
        WAZE -> "waze://?q=${Uri.encode(query)}"
        else -> "yandexnavi://map_search?text=${Uri.encode(query)}"
    }

    /** Pin without a route. [label] is the pin caption — Yandex only, the 2GIS and Waze links take none. */
    fun showPoint(navigator: String, lat: Double, lon: Double, label: String?): String = when (normalize(navigator)) {
        DGIS -> "dgis://2gis.ru/geo/$lon,$lat"
        WAZE -> "waze://?ll=$lat,$lon"
        else -> buildString {
            append("yandexnavi://show_point_on_map?lat=$lat&lon=$lon&zoom=14")
            if (label != null) append("&desc=${Uri.encode(label)}")
        }
    }

    /** Car route to the point. */
    fun route(navigator: String, lat: Double, lon: Double): String = when (normalize(navigator)) {
        DGIS -> "dgis://2gis.ru/routeSearch/rsType/car/to/$lon,$lat"
        WAZE -> "waze://?ll=$lat,$lon&navigate=yes"
        else -> "yandexnavi://build_route_on_map?lat_to=$lat&lon_to=$lon"
    }

    /**
     * Waze's own saved Home or Work, route started (#334). [shortcut] is "home" or "work", the
     * two favorites Waze's public deep-link docs name.
     */
    fun wazeFavorite(shortcut: String): String = "waze://?favorite=$shortcut&navigate=yes"

    /**
     * Yandex Maps' own dialect (#200), reached either per command with `app="maps"` or, since
     * the setting grew a third value, when [MAPS] is the chosen navigator — Maps is a separate
     * app from the Navigator and speaks `yandexmaps://`. The route form leaves the start point
     * empty (`rtext=~to`, "from me"); that form is absent from Yandex' public docs but is what
     * current Maps builds honour.
     */
    fun mapsSearch(query: String): String = "yandexmaps://maps.yandex.ru/?text=${Uri.encode(query)}"

    /** Pin without a route. The `pt` dialect carries no caption, so the label stays in the log. */
    fun mapsShowPoint(lat: Double, lon: Double): String = "yandexmaps://maps.yandex.ru/?pt=$lat,$lon&z=14"

    fun mapsRoute(lat: Double, lon: Double): String = "yandexmaps://maps.yandex.ru/?rtext=~$lat,$lon&rtt=auto"

    /**
     * The mapsme:// route dialect — Organic Maps only (see [supportsMapsmeDialect]): the five
     * route parameters MUST appear in the order sll, saddr, dll, daddr, type — the parser erases
     * its pattern as parameters match, so any gap makes the whole link Incorrect. Latitude
     * first. `sll` is mandatory (unlike the others' "from me"), [fromLat]/[fromLon] feed it;
     * `type` understands vehicle/pedestrian/bicycle/transit. Intents MUST be package-pinned.
     */
    fun mapsmeRoute(lat: Double, lon: Double, fromLat: Double, fromLon: Double): String =
        "mapsme://route?sll=$fromLat,$fromLon&saddr=&dll=$lat,$lon&daddr=&type=vehicle"

    /**
     * The geo: contract the whole family takes — and the Google Maps.me builds' ONLY entry
     * (v18.1.3 dropped custom schemes; verified in the .pro manifest and live by the user):
     * the destination point opens on the map, the driver builds the route with the button.
     * [label] is the optional pin caption in parentheses after the coordinates.
     */
    fun mapsmePoint(lat: Double, lon: Double, label: String?): String =
        "geo:0,0?q=$lat,$lon" + (label?.let { "(${Uri.encode(it)})" } ?: "")

    /**
     * Free-text search, standard geo contract (no start point needed) — Organic Maps only:
     * the Google .pro v18.1.3 ignores geo: text search (verified live 2026-12-23: both raw
     * and percent-encoded queries just open the map), the dispatcher refuses search for it.
     */
    fun mapsmeSearch(query: String): String = "geo:0,0?q=${Uri.encode(query)}"
}
