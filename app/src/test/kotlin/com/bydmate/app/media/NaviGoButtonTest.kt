package com.bydmate.app.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The start-guidance button is matched by TEXT: Yandex says «Поехали», Maps.me's route screen
 * carries «Начать» (p2p_start; "Start" in non-Russian locales). The comparison — no spaces, no
 * case — is what the a11y node lookup relies on.
 */
class NaviGoButtonTest {

    @Test fun `yandex keeps the single Поехали label`() {
        assertEquals(listOf("Поехали"), NaviGoButton.textsFor("yandex"))
        assertEquals(listOf("Поехали"), NaviGoButton.textsFor("dgis"))
        assertEquals(listOf("Поехали"), NaviGoButton.textsFor(null))
    }

    @Test fun `Mapsme matches Начать and its English Start`() {
        assertEquals(listOf("Начать", "Start"), NaviGoButton.textsFor("mapsme"))
    }

    @Test fun `the match ignores case and spaces`() {
        val texts = NaviGoButton.textsFor("mapsme")
        assertTrue("plain", NaviGoButton.matches("Начать", texts))
        assertTrue("spaces", NaviGoButton.matches("На  чать", texts))
        assertTrue("case", NaviGoButton.matches("начать", texts))
        assertTrue("english start", NaviGoButton.matches("start", texts))
        assertFalse("other button", NaviGoButton.matches("Стоп", texts))
        assertFalse("no text", NaviGoButton.matches(null, texts))
    }

    @Test fun `the yandex label does not match the Mapsme texts`() {
        assertFalse(NaviGoButton.matches("Поехали", NaviGoButton.textsFor("mapsme")))
        assertFalse(NaviGoButton.matches("Начать", NaviGoButton.textsFor("yandex")))
    }
}
