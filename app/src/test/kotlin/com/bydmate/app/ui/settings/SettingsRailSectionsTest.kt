package com.bydmate.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Places moved to the Automation header: the Settings rail keeps ten sections (range first). */
class SettingsRailSectionsTest {

    @Test fun `settings rail has ten sections, range first, and no places`() {
        assertEquals(10, SettingsSection.entries.size)
        assertEquals(SettingsSection.RANGE, SettingsSection.entries.first())
        assertFalse(SettingsSection.entries.any { it.name == "PLACES" })
    }
}
