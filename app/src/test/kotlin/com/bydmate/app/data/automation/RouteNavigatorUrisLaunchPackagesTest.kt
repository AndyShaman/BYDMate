package com.bydmate.app.data.automation

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * «Открой навигатор» tries the chosen app first and then the installed known navigators in the
 * UI order, Maps.me last (2026-12): the old unconditional Yandex tail is gone, the chain only
 * extends when the head is missing. `{ true }` here models "everything installed" — the order
 * itself is the contract.
 */
class RouteNavigatorUrisLaunchPackagesTest {

    private val everything: (String) -> Boolean = { true }

    @Test fun yandex_choice_tries_the_navigator_variants_then_the_rest_in_ui_order() {
        assertEquals(
            listOf(
                "ru.yandex.yandexnavi", "ru.yandex.yandexnavi.inhouse", "ru.yandex.yandexnavi.rustore",
                "ru.dublgis.dgismobile",
                "ru.yandex.yandexmaps", "ru.yandex.yandexmaps.beta",
                "ru.yandex.yandexmaps.inhouse", "ru.yandex.yandexmaps.rustore",
                "com.waze",
                "app.organicmaps",
                "com.mapswithme.maps.pro", "com.mapswithme.maps",
            ),
            RouteNavigatorUris.launchPackages(RouteNavigatorUris.YANDEX, everything),
        )
    }

    @Test fun maps_choice_tries_the_maps_packages_then_the_rest_in_ui_order() {
        assertEquals(
            listOf(
                "ru.yandex.yandexmaps", "ru.yandex.yandexmaps.beta",
                "ru.yandex.yandexmaps.inhouse", "ru.yandex.yandexmaps.rustore",
                "ru.yandex.yandexnavi", "ru.yandex.yandexnavi.inhouse", "ru.yandex.yandexnavi.rustore",
                "ru.dublgis.dgismobile",
                "com.waze",
                "app.organicmaps",
                "com.mapswithme.maps.pro", "com.mapswithme.maps",
            ),
            RouteNavigatorUris.launchPackages(RouteNavigatorUris.MAPS, everything),
        )
    }

    @Test fun dgis_and_waze_try_their_own_package_then_the_rest_in_ui_order() {
        assertEquals(
            listOf(
                "ru.dublgis.dgismobile",
                "ru.yandex.yandexnavi", "ru.yandex.yandexnavi.inhouse", "ru.yandex.yandexnavi.rustore",
                "ru.yandex.yandexmaps", "ru.yandex.yandexmaps.beta",
                "ru.yandex.yandexmaps.inhouse", "ru.yandex.yandexmaps.rustore",
                "com.waze",
                "app.organicmaps",
                "com.mapswithme.maps.pro", "com.mapswithme.maps",
            ),
            RouteNavigatorUris.launchPackages(RouteNavigatorUris.DGIS, everything),
        )
        assertEquals(
            listOf(
                "com.waze",
                "ru.yandex.yandexnavi", "ru.yandex.yandexnavi.inhouse", "ru.yandex.yandexnavi.rustore",
                "ru.dublgis.dgismobile",
                "ru.yandex.yandexmaps", "ru.yandex.yandexmaps.beta",
                "ru.yandex.yandexmaps.inhouse", "ru.yandex.yandexmaps.rustore",
                "app.organicmaps",
                "com.mapswithme.maps.pro", "com.mapswithme.maps",
            ),
            RouteNavigatorUris.launchPackages(RouteNavigatorUris.WAZE, everything),
        )
    }

    @Test fun missing_or_unknown_choice_starts_from_the_yandex_navigator() {
        val expected = RouteNavigatorUris.launchPackages(RouteNavigatorUris.YANDEX, everything)
        assertEquals(expected, RouteNavigatorUris.launchPackages(null, everything))
        assertEquals(expected, RouteNavigatorUris.launchPackages("", everything))
        assertEquals(expected, RouteNavigatorUris.launchPackages("2gis", everything))
    }

    /** The chain tail carries only the navigators that are actually on the car: an installed
     *  Maps.me family member brings its whole package list (Organic Maps first). */
    @Test fun only_installed_navigators_extend_the_list() {
        val onlyDgisAndMapsme: (String) -> Boolean =
            { it == "ru.dublgis.dgismobile" || it == "com.mapswithme.maps.pro" }
        assertEquals(
            listOf(
                "ru.yandex.yandexnavi", "ru.yandex.yandexnavi.inhouse", "ru.yandex.yandexnavi.rustore",
                "ru.dublgis.dgismobile",
                "app.organicmaps",
                "com.mapswithme.maps.pro", "com.mapswithme.maps",
            ),
            RouteNavigatorUris.launchPackages(RouteNavigatorUris.YANDEX, onlyDgisAndMapsme),
        )
    }

    /** Maps.me chosen: the family packages lead (Organic Maps first), the rest follows in the UI order. */
    @Test fun mapsme_choice_tries_both_packages_then_the_rest_in_ui_order() {
        val yandexFirst: (String) -> Boolean = { it == "ru.yandex.yandexnavi" }
        assertEquals(
            listOf(
                "app.organicmaps",
                "com.mapswithme.maps.pro", "com.mapswithme.maps",
                "ru.yandex.yandexnavi", "ru.yandex.yandexnavi.inhouse", "ru.yandex.yandexnavi.rustore",
            ),
            RouteNavigatorUris.launchPackages(RouteNavigatorUris.MAPSME, yandexFirst),
        )
    }
}
