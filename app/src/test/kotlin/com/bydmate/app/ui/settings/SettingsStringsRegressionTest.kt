package com.bydmate.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class SettingsStringsRegressionTest {

    private val resRoot: File by lazy {
        listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app res root from user.dir=${System.getProperty("user.dir")}")
    }

    private val settingsAppearanceFile: File by lazy {
        listOf(
            File("src/main/kotlin/com/bydmate/app/ui/settings/SettingsAppearance.kt"),
            File("app/src/main/kotlin/com/bydmate/app/ui/settings/SettingsAppearance.kt"),
        ).firstOrNull { it.isFile }
            ?: error("Could not locate SettingsAppearance.kt from user.dir=${System.getProperty("user.dir")}")
    }

    private fun parseStringsXml(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>(nodes.length)
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name")
            if (name.isNotBlank()) {
                map[name] = el.textContent ?: ""
            }
        }
        return map
    }

    private fun assertKeyPresentInAllLocales(key: String) {
        for (dir in LOCALE_DIRS) {
            val file = File(resRoot, "$dir/strings.xml")
            assertTrue("Missing $dir/strings.xml", file.isFile)
            val value = parseStringsXml(file)[key]
            assertTrue("Missing or blank '$key' in $dir/strings.xml", !value.isNullOrBlank())
        }
        val ruValue = parseStringsXml(File(resRoot, "values/strings.xml"))[key].orEmpty()
        assertFalse("Russian '$key' must not contain em dash", ruValue.contains('—'))
    }

    @Test
    fun `#338 Belarusian settings_smart_home_section_title is Разумны дом`() {
        val strings = parseStringsXml(File(resRoot, "values-be/strings.xml"))
        assertEquals("Разумны дом", strings["settings_smart_home_section_title"])
    }

    @Test
    fun `#348 settings_car_custom_photo_hint exists in all 7 locales and is wired in SettingsAppearance`() {
        assertKeyPresentInAllLocales("settings_car_custom_photo_hint")
        val source = settingsAppearanceFile.readText()
        assertTrue(
            "SettingsAppearance.kt must reference R.string.settings_car_custom_photo_hint",
            source.contains("R.string.settings_car_custom_photo_hint"),
        )
    }

    @Test
    fun `#285 gate_frunk_not_parked exists in all 7 locales without em dash in Russian`() {
        assertKeyPresentInAllLocales("gate_frunk_not_parked")
    }

    @Test
    fun `#555 helper-down and telegram hints name the current Data and Services section in all locales`() {
        for (dir in LOCALE_DIRS) {
            val strings = parseStringsXml(File(resRoot, "$dir/strings.xml"))
            val section = strings["settings_section_data_services_title"].orEmpty()
            assertTrue("$dir: no Data and Services section title", section.isNotBlank())
            for (key in listOf("adb_dialog_helper_down_body", "automation_tg_report_no_bot")) {
                val text = strings[key].orEmpty()
                assertTrue("$dir: $key must point at «$section»", text.contains(section))
            }
        }
    }

    @Test
    fun `widget theme strings exist in all 7 locales without em dash in Russian`() {
        assertKeyPresentInAllLocales("settings_widget_theme_label")
        assertKeyPresentInAllLocales("settings_widget_theme_classic")
        assertKeyPresentInAllLocales("settings_widget_theme_calm")
    }

    private companion object {
        val LOCALE_DIRS = listOf(
            "values",
            "values-be",
            "values-en",
            "values-es",
            "values-pl",
            "values-pt",
            "values-zh",
        )
    }
}
