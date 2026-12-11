package com.bydmate.app.ui.docs

import com.bydmate.app.ui.settings.SettingsDestination
import com.bydmate.app.ui.settings.SettingsSearchIndex
import com.bydmate.app.ui.settings.SettingsSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DocsDestinationMapperTest {

    @Test
    fun `resolve maps tab destinations for automation and tech`() {
        assertEquals(
            DocsNavigationTarget.OpenTab("automation"),
            DocsDestinationMapper.resolve("automation"),
        )
        assertEquals(
            DocsNavigationTarget.OpenTab("tech_panel"),
            DocsDestinationMapper.resolve("tech"),
        )
    }

    @Test
    fun `resolve maps screens and widget subpage destinations`() {
        val expectedByDestinationId = mapOf(
            "cluster" to SettingsSearchIndex.SUBPAGE_CLUSTER,
            "hud" to SettingsSearchIndex.SUBPAGE_HUD,
            "blind_spot" to SettingsSearchIndex.SUBPAGE_BLIND_SPOT,
            "widget" to SettingsSearchIndex.SUBPAGE_WIDGET,
            "split" to SettingsSearchIndex.SUBPAGE_SPLIT,
        )

        expectedByDestinationId.forEach { (destinationId, subpage) ->
            assertEquals(
                DocsNavigationTarget.OpenSettings(
                    SettingsDestination(SettingsSection.SCREENS_WIDGET, subpage),
                ),
                DocsDestinationMapper.resolve(destinationId),
            )
        }
    }

    @Test
    fun `resolve maps top-level settings sections`() {
        assertEquals(
            DocsNavigationTarget.OpenSettings(SettingsDestination(SettingsSection.ASSISTANT)),
            DocsDestinationMapper.resolve("assistant"),
        )
        assertEquals(
            DocsNavigationTarget.OpenSettings(SettingsDestination(SettingsSection.STATUS)),
            DocsDestinationMapper.resolve("status"),
        )
        assertEquals(
            DocsNavigationTarget.OpenSettings(SettingsDestination(SettingsSection.DATA_SERVICES)),
            DocsDestinationMapper.resolve("data_services"),
        )
    }

    @Test
    fun `resolve maps tariff periods and donate targets`() {
        assertEquals(
            DocsNavigationTarget.OpenTariffPeriods,
            DocsDestinationMapper.resolve("tariffs"),
        )
        assertEquals(
            DocsNavigationTarget.OpenDonate,
            DocsDestinationMapper.resolve("donate"),
        )
    }

    @Test
    fun `resolve returns null for null empty and unknown destinationIds`() {
        assertNull(DocsDestinationMapper.resolve(null))
        assertNull(DocsDestinationMapper.resolve(""))
        assertNull(DocsDestinationMapper.resolve("unknown"))
    }

    @Test
    fun `settingsSearchIndex exposes changelog and guide subpages in HELP_ABOUT`() {
        assertTrue(SettingsSearchIndex.SUBPAGE_CHANGELOG.isNotBlank())
        assertTrue(SettingsSearchIndex.SUBPAGE_GUIDE.isNotBlank())

        val changelogDest = SettingsDestination(
            section = SettingsSection.HELP_ABOUT,
            subpage = SettingsSearchIndex.SUBPAGE_CHANGELOG,
        )
        val guideDest = SettingsDestination(
            section = SettingsSection.HELP_ABOUT,
            subpage = SettingsSearchIndex.SUBPAGE_GUIDE,
        )

        assertTrue(SettingsSearchIndex.search("что нового").any { it.destination == changelogDest })
        assertTrue(SettingsSearchIndex.search("changelog").any { it.destination == changelogDest })
        assertTrue(SettingsSearchIndex.search("инструкция").any { it.destination == guideDest })
        assertTrue(SettingsSearchIndex.search("guide").any { it.destination == guideDest })
    }
}
