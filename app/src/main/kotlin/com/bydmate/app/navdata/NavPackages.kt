package com.bydmate.app.navdata

/** Yandex guidance app package variants (donor YANDEX_PKGS split into two sets). */
object NavPackages {
    val YANDEX_NAVI = setOf(
        "ru.yandex.yandexnavi",
        "ru.yandex.yandexnavi.inhouse",
        "ru.yandex.yandexnavi.rustore",
    )

    val YANDEX_MAPS = setOf(
        "ru.yandex.yandexmaps",
        "ru.yandex.yandexmaps.beta",
        "ru.yandex.yandexmaps.inhouse",
        "ru.yandex.yandexmaps.rustore",
    )

    /** All packages treated as guidance sources (a11y feed, notification mirror, HUD). */
    val GUIDANCE_SOURCES = YANDEX_NAVI + YANDEX_MAPS

    /** Maps.me family: the store build first, the legacy one second (fleet cars differ). */
    val MAPSME = setOf(
        "com.mapswithme.maps.pro",
        "com.mapswithme.maps",
    )

    /**
     * Organic Maps: the open-source Maps.me fork. It is the only family member that still
     * registers the mapsme:// scheme — the Google .pro build (v18.1.3) dropped it, so routes
     * there degrade to opening the destination point on the map.
     */
    val ORGANIC_MAPS = setOf("app.organicmaps")

    /**
     * The whole Maps.me settings choice: Organic Maps first (it keeps the full mapsme:// route
     * dialect), then the Google builds. A car with both runs the route through Organic Maps.
     */
    val MAPSME_FAMILY = ORGANIC_MAPS + MAPSME

    /**
     * Packages the navigate action's a11y reads may look at ([NaviGoButton], the route screen):
     * the guidance sources plus the Maps.me family. The cluster mirror keeps its own stricter
     * [GUIDANCE_SOURCES] — its parsers know the Yandex notification shapes only, and a
     * maps.me-family window would feed them garbage.
     */
    val NAVIGATE_A11Y_PACKAGES = GUIDANCE_SOURCES + MAPSME_FAMILY
}
