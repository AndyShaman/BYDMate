package com.bydmate.app.ui.settings

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.RemoveRedEye
import androidx.compose.material.icons.outlined.Splitscreen
import androidx.compose.material.icons.outlined.ViewInAr
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.camera.BlindSpotPreferences
import com.bydmate.app.cluster.ClusterEntryPoint
import com.bydmate.app.cluster.ClusterProjectionManager
import com.bydmate.app.hud.HudController
import com.bydmate.app.ui.components.SectionBackRow
import com.bydmate.app.ui.components.SummaryTile
import com.bydmate.app.ui.widget.WidgetPreferences
import com.bydmate.app.ui.widget.WidgetVisibilityMode
import dagger.hilt.android.EntryPointAccessors

/**
 * Settings -> Screens & Widget:
 * Overview of 5 [SummaryTile]s opening dedicated subpages for widget, cluster, HUD, blind spot, and split screen.
 */
@Composable
internal fun ScreensWidgetSection(
    viewModel: SettingsViewModel,
    activeSubpage: String?,
    onSelectSubpage: (String?) -> Unit,
) {
    BackHandler(enabled = activeSubpage != null) {
        onSelectSubpage(null)
    }

    if (activeSubpage != null) {
        SectionBackRow(
            parentTitle = stringResource(R.string.settings_section_screens_widget_title),
            onBack = { onSelectSubpage(null) },
        )
        when (activeSubpage) {
            SettingsSearchIndex.SUBPAGE_WIDGET -> WidgetSection()
            SettingsSearchIndex.SUBPAGE_CLUSTER -> ClusterProjectionSection()
            SettingsSearchIndex.SUBPAGE_HUD -> HudProjectionSection()
            SettingsSearchIndex.SUBPAGE_BLIND_SPOT -> BlindSpotCard()
            SettingsSearchIndex.SUBPAGE_SPLIT -> SplitSection(viewModel)
            else -> ScreensWidgetOverview(onSelectSubpage = onSelectSubpage)
        }
    } else {
        ScreensWidgetOverview(onSelectSubpage = onSelectSubpage)
    }
}

@Composable
private fun ScreensWidgetOverview(onSelectSubpage: (String?) -> Unit) {
    val context = LocalContext.current
    val entryPoint = remember(context) {
        EntryPointAccessors.fromApplication(context.applicationContext, ClusterEntryPoint::class.java)
    }
    val widgetPrefs = remember(context) { WidgetPreferences(context) }
    val widgetEnabledFlow = remember(widgetPrefs) { widgetPrefs.enabledFlow() }
    val widgetEnabled by widgetEnabledFlow.collectAsStateWithLifecycle(initialValue = widgetPrefs.isEnabled())
    val widgetModeFlow = remember(widgetPrefs) { widgetPrefs.visibilityModeFlow() }
    val widgetMode by widgetModeFlow.collectAsStateWithLifecycle(initialValue = widgetPrefs.getVisibilityMode())
    val hideAppsFlow = remember(widgetPrefs) { widgetPrefs.hideInAppsFlow() }
    val hideApps by hideAppsFlow.collectAsStateWithLifecycle(initialValue = widgetPrefs.getHideInApps())
    val showAppsFlow = remember(widgetPrefs) { widgetPrefs.showInAppsFlow() }
    val showApps by showAppsFlow.collectAsStateWithLifecycle(initialValue = widgetPrefs.getShowInApps())

    val clusterPrefs = remember(context) {
        context.getSharedPreferences(ClusterProjectionManager.PREFS_NAME, Context.MODE_PRIVATE)
    }
    val clusterEnabled = clusterPrefs.getBoolean(ClusterProjectionManager.KEY_MIRROR_ENABLED, false)
    val clusterMusic = clusterPrefs.getBoolean(ClusterProjectionManager.KEY_CLUSTER_MUSIC_CARD, false)

    val hudController = remember(entryPoint) { entryPoint.hudController() }
    val hudEnabled = hudController.isEnabled()
    val hudStatus by hudController.status.collectAsState()

    val blindPrefs = remember(context) {
        context.getSharedPreferences(BlindSpotPreferences.PREFS_NAME, Context.MODE_PRIVATE)
    }
    val blindEnabled = blindPrefs.getBoolean(BlindSpotPreferences.KEY_ENABLED, false)
    val blindThreshold = blindPrefs.getInt(
        BlindSpotPreferences.KEY_THRESHOLD_KMH,
        BlindSpotPreferences.DEFAULT_THRESHOLD_KMH,
    )

    val splitPrefs = remember(entryPoint) { entryPoint.splitPreferences() }
    val splitEnabled = splitPrefs.isFeatureEnabled()

    val onLabel = stringResource(R.string.settings_display_state_on)
    val offLabel = stringResource(R.string.settings_display_state_off)
    val openLabel = stringResource(R.string.settings_tile_open)

    val widgetSecondLine = when (widgetMode) {
        WidgetVisibilityMode.ALL -> stringResource(R.string.settings_widget_visibility_all)
        WidgetVisibilityMode.BLACKLIST -> "${stringResource(R.string.settings_widget_visibility_blacklist)} (${hideApps.size})"
        WidgetVisibilityMode.WHITELIST -> "${stringResource(R.string.settings_widget_visibility_whitelist)} (${showApps.size})"
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SummaryTile(
                label = stringResource(R.string.settings_screens_tile_widget),
                value = if (widgetEnabled) onLabel else offLabel,
                secondLine = widgetSecondLine,
                actionLabel = openLabel,
                icon = Icons.Outlined.PhoneAndroid,
                accentValue = widgetEnabled,
                onClick = { onSelectSubpage(SettingsSearchIndex.SUBPAGE_WIDGET) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            SummaryTile(
                label = stringResource(R.string.settings_screens_tile_cluster),
                value = if (clusterEnabled) onLabel else offLabel,
                secondLine = if (clusterMusic) stringResource(R.string.settings_cluster_music_card_title) else null,
                actionLabel = openLabel,
                icon = Icons.Outlined.DirectionsCar,
                accentValue = clusterEnabled,
                onClick = { onSelectSubpage(SettingsSearchIndex.SUBPAGE_CLUSTER) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val hudSecondLine = if (hudEnabled) {
                when (hudStatus) {
                    HudController.Status.ON -> stringResource(R.string.settings_hud_status_on)
                    HudController.Status.CLUSTER_ONLY -> stringResource(R.string.settings_hud_status_cluster_only)
                    HudController.Status.UNSUPPORTED -> stringResource(R.string.settings_hud_status_unsupported)
                    HudController.Status.BIND_FAILED -> stringResource(R.string.settings_hud_status_bind_failed)
                    else -> stringResource(R.string.settings_hud_status_connecting)
                }
            } else {
                null
            }
            SummaryTile(
                label = stringResource(R.string.settings_screens_tile_hud),
                value = if (hudEnabled) onLabel else offLabel,
                secondLine = hudSecondLine,
                actionLabel = openLabel,
                icon = Icons.Outlined.ViewInAr,
                accentValue = hudEnabled,
                onClick = { onSelectSubpage(SettingsSearchIndex.SUBPAGE_HUD) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            SummaryTile(
                label = stringResource(R.string.settings_screens_tile_blind_spot),
                value = if (blindEnabled) onLabel else offLabel,
                secondLine = if (blindEnabled) "$blindThreshold ${stringResource(R.string.auto_unit_kmh)}" else null,
                actionLabel = openLabel,
                icon = Icons.Outlined.RemoveRedEye,
                accentValue = blindEnabled,
                onClick = { onSelectSubpage(SettingsSearchIndex.SUBPAGE_BLIND_SPOT) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SummaryTile(
                label = stringResource(R.string.settings_screens_tile_split),
                value = if (splitEnabled) onLabel else offLabel,
                actionLabel = openLabel,
                icon = Icons.Outlined.Splitscreen,
                accentValue = splitEnabled,
                onClick = { onSelectSubpage(SettingsSearchIndex.SUBPAGE_SPLIT) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            Spacer(modifier = Modifier.weight(1f))
        }
    }
}
