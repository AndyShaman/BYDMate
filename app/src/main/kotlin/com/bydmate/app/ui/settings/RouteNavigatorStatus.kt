package com.bydmate.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.bydmate.app.R
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.navdata.NavPackages

/**
 * Status line under «Навигатор для маршрутов» for whatever navigator is chosen: installed —
 * names the app that will actually be launched (the Organic Maps / Maps.me choice names the
 * family member on the car, Organic Maps first); missing — names the installed navigator the
 * shared chain falls back to, or «X не установлен, других навигаторов нет» when none is
 * installed at all.
 */
@Composable
internal fun routeNavigatorStatusText(
    chosen: String,
    isInstalled: (String) -> Boolean,
): String {
    val (resolved, requested) = RouteNavigatorUris.resolve(chosen, isInstalled)
    val organicInstalled = NavPackages.ORGANIC_MAPS.any(isInstalled)
    val labels = mapOf(
        RouteNavigatorUris.YANDEX to stringResource(R.string.settings_route_navigator_yandex),
        RouteNavigatorUris.DGIS to stringResource(R.string.settings_route_navigator_dgis),
        RouteNavigatorUris.MAPS to stringResource(R.string.settings_route_navigator_maps),
        RouteNavigatorUris.WAZE to stringResource(R.string.settings_route_navigator_waze),
        RouteNavigatorUris.MAPSME to if (organicInstalled) {
            stringResource(R.string.settings_route_navigator_organic_maps)
        } else {
            stringResource(R.string.settings_route_navigator_mapsme)
        },
    )
    val requestedLabel = if (requested == RouteNavigatorUris.MAPSME) {
        stringResource(R.string.settings_route_navigator_organic_maps_mapsme)
    } else {
        labels.getValue(requested ?: RouteNavigatorUris.YANDEX)
    }
    return when {
        resolved == null -> stringResource(R.string.settings_route_navigator_status_missing, requestedLabel)
        requested == null -> {
            val opened = labels.getValue(resolved)
            stringResource(R.string.settings_route_navigator_status_ok, opened, opened)
        }
        else -> stringResource(
            R.string.settings_route_navigator_status_fallback, requestedLabel, labels.getValue(resolved),
        )
    }
}
