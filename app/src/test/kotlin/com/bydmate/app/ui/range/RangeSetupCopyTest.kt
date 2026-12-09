package com.bydmate.app.ui.range

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeSetupCopyTest {

    @Test
    fun `engine start hint shows the 20 percent gain only above 20 percent`() {
        assertNull(engineStartGainKm(20, 0.82))
        assertNull(engineStartGainKm(15, 0.82))
        assertEquals(8, engineStartGainKm(30, 0.82))
        assertEquals(5, engineStartGainKm(25, 1.0))
        assertEquals(34, engineStartGainKm(50, 1.14))
    }

    @Test
    fun `km per percent spreads the full battery estimate over the usable part`() {
        assertEquals(80.0 / 70.0, setupKmPerPercent(80.0, 30)!!, 1e-9)
        assertNull(setupKmPerPercent(80.0, 100))
    }

    @Test
    fun `engine start hint is hidden without a usable rate`() {
        assertNull(engineStartGainKm(30, 0.0))
        assertNull(engineStartGainKm(30, Double.NaN))
    }

    @Test
    fun `every new string sits in the English-only file`() {
        val file = File("src/main/res/values/strings_range_setup.xml")
        assertTrue("strings_range_setup.xml must exist", file.exists())
        val root = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(file).documentElement
        assertEquals(
            "MissingTranslation",
            root.getAttributeNS("http://schemas.android.com/tools", "ignore"),
        )
        val names = (0 until root.getElementsByTagName("string").length)
            .map { (root.getElementsByTagName("string").item(it) as org.w3c.dom.Element).getAttribute("name") }
        assertTrue(names.isNotEmpty())
        names.forEach { assertTrue("$it must be prefixed range_setup_", it.startsWith("range_setup_")) }
        val polish = File("src/main/res/values-pl")
            .walkTopDown().filter { it.isFile }.joinToString("\n") { it.readText() }
        names.forEach { assertTrue("$it must not be translated", !polish.contains("name=\"$it\"")) }
    }
}
