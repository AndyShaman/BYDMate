package com.bydmate.app.ui.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Autostart card lives in the App section, once, and not in the Service section. */
class AutostartCardPlacementTest {
    private val source = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .map { File(it, "app/src/main/kotlin/com/bydmate/app/ui/settings/SettingsScreen.kt") }
        .first { it.isFile }.readText()

    @Test fun autostartCardIsInAppSectionOnly() {
        val app = source.substringAfter("private fun AppSection(").substringBefore("\n}\n")
        val service = source.substringAfter("private fun ServiceSection(").substringBefore("\n}\n")
        assertTrue("App section has the Autostart card", app.contains("settings_autostart_header"))
        assertTrue(app.contains("AutostartScreen.open(context)"))
        assertEquals("Service section must not have it", false, service.contains("settings_autostart_header"))
        assertEquals("Exactly one Autostart card", 1, Regex("settings_autostart_header").findAll(source).count())
    }
}
