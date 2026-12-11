package com.bydmate.app.ui.docs

import com.bydmate.app.ui.settings.SettingsDestination
import com.bydmate.app.ui.settings.SettingsSearchIndex
import com.bydmate.app.ui.settings.SettingsSection
import java.util.Locale

/** In-app navigation action triggered from a User Guide section header. */
sealed interface DocsNavigationTarget {
    data class OpenTab(val route: String) : DocsNavigationTarget
    data class OpenSettings(val destination: SettingsDestination) : DocsNavigationTarget
    data object OpenTariffPeriods : DocsNavigationTarget
    data object OpenDonate : DocsNavigationTarget
}

/** Maps build-time guide section destination IDs to concrete in-app navigation targets. */
object DocsDestinationMapper {

    private val TARGETS: Map<String, DocsNavigationTarget> = mapOf(
        "automation" to DocsNavigationTarget.OpenTab("automation"),
        "tech" to DocsNavigationTarget.OpenTab("tech_panel"),
        "cluster" to DocsNavigationTarget.OpenSettings(
            SettingsDestination(SettingsSection.SCREENS_WIDGET, SettingsSearchIndex.SUBPAGE_CLUSTER),
        ),
        "hud" to DocsNavigationTarget.OpenSettings(
            SettingsDestination(SettingsSection.SCREENS_WIDGET, SettingsSearchIndex.SUBPAGE_HUD),
        ),
        "blind_spot" to DocsNavigationTarget.OpenSettings(
            SettingsDestination(SettingsSection.SCREENS_WIDGET, SettingsSearchIndex.SUBPAGE_BLIND_SPOT),
        ),
        "widget" to DocsNavigationTarget.OpenSettings(
            SettingsDestination(SettingsSection.SCREENS_WIDGET, SettingsSearchIndex.SUBPAGE_WIDGET),
        ),
        "split" to DocsNavigationTarget.OpenSettings(
            SettingsDestination(SettingsSection.SCREENS_WIDGET, SettingsSearchIndex.SUBPAGE_SPLIT),
        ),
        "assistant" to DocsNavigationTarget.OpenSettings(
            SettingsDestination(SettingsSection.ASSISTANT),
        ),
        "status" to DocsNavigationTarget.OpenSettings(
            SettingsDestination(SettingsSection.STATUS),
        ),
        "data_services" to DocsNavigationTarget.OpenSettings(
            SettingsDestination(SettingsSection.DATA_SERVICES),
        ),
        "tariffs" to DocsNavigationTarget.OpenTariffPeriods,
        "donate" to DocsNavigationTarget.OpenDonate,
    )

    fun resolve(destinationId: String?): DocsNavigationTarget? {
        val key = destinationId?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (key.isEmpty()) return null
        return TARGETS[key]
    }
}
