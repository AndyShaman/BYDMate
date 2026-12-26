package com.bydmate.app.data.automation

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The one navigator chain every consumer shares (2026-12): the chosen app, else the first
 * installed known navigator in the UI order — Maps.me LAST (the user's decision #2) — else
 * nothing, which the callers answer with the honest "навигатор не установлен" error.
 */
class RouteNavigatorUrisResolveTest {

    @Test fun `chosen and installed resolves to itself with no reason`() {
        assertEquals(
            RouteNavigatorUris.YANDEX to null,
            RouteNavigatorUris.resolve(RouteNavigatorUris.YANDEX) { it == "ru.yandex.yandexnavi" },
        )
    }

    @Test fun `chosen but missing falls to the first installed in the ui order`() {
        // 2GIS chosen, nothing but Waze on the car: waze sits after dgis in the UI order.
        assertEquals(
            RouteNavigatorUris.WAZE to RouteNavigatorUris.DGIS,
            RouteNavigatorUris.resolve(RouteNavigatorUris.DGIS) { it == "com.waze" },
        )
    }

    @Test fun `mapsme is the last resort of the chain`() {
        // Only Maps.me on the car: every earlier navigator is skipped, however the choice.
        // A null choice normalizes to yandex, so yandex is the requested id it fell from.
        for (chosen in listOf(null, RouteNavigatorUris.YANDEX, RouteNavigatorUris.DGIS, RouteNavigatorUris.MAPS)) {
            assertEquals(
                RouteNavigatorUris.MAPSME to (chosen ?: RouteNavigatorUris.YANDEX),
                RouteNavigatorUris.resolve(chosen) {
                    it == "com.mapswithme.maps.pro" || it == "com.mapswithme.maps"
                },
            )
        }
    }

    @Test fun `a missing choice is not shadowed by itself in the walk`() {
        // Yandex chosen but absent, 2GIS present: the walk skips yandex (already failed) and
        // lands on dgis — the requested id still names what was missing.
        assertEquals(
            RouteNavigatorUris.DGIS to RouteNavigatorUris.YANDEX,
            RouteNavigatorUris.resolve(RouteNavigatorUris.YANDEX) { it == "ru.dublgis.dgismobile" },
        )
    }

    @Test fun `nothing installed resolves to null with the requested id`() {
        assertEquals(
            null to RouteNavigatorUris.YANDEX,
            RouteNavigatorUris.resolve(null) { false },
        )
        assertEquals(
            null to RouteNavigatorUris.MAPSME,
            RouteNavigatorUris.resolve(RouteNavigatorUris.MAPSME) { false },
        )
    }

    @Test fun `unknown and missing choices start the chain at yandex`() {
        // Default settings: yandex chosen, yandex installed -> yandex, no fallback.
        assertEquals(
            RouteNavigatorUris.YANDEX to null,
            RouteNavigatorUris.resolve("whatever") { it == "ru.yandex.yandexnavi" },
        )
    }
}
