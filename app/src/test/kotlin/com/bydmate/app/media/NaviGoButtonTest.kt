package com.bydmate.app.media

import android.view.accessibility.AccessibilityNodeInfo
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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

    @Test fun `confirm dialog guard accepts known confirm labels and rejects download or cancel prompts`() {
        assertTrue(NaviGoButton.isKnownConfirmLabel("ОК"))
        assertTrue(NaviGoButton.isKnownConfirmLabel("OK"))
        assertTrue(NaviGoButton.isKnownConfirmLabel("ПРИНЯТЬ"))
        assertTrue(NaviGoButton.isKnownConfirmLabel("Accept"))
        assertFalse(NaviGoButton.isKnownConfirmLabel("Скачать"))
        assertFalse(NaviGoButton.isKnownConfirmLabel("Download"))
        assertFalse(NaviGoButton.isKnownConfirmLabel("Да"))
        assertFalse(NaviGoButton.isKnownConfirmLabel("Отмена"))
        assertFalse(NaviGoButton.isKnownConfirmLabel(null))
    }

    @Test fun `dialogVisible sees any Organic Maps dialog while acceptDialog clicks only known confirms`() {
        fun fakeDialogRoot(pkg: String, buttonText: String): Pair<AccessibilityNodeInfo, AccessibilityNodeInfo> {
            val button = mockk<AccessibilityNodeInfo>(relaxed = true)
            every { button.text } returns buttonText
            every { button.isEnabled } returns true
            every { button.isClickable } returns true
            every { button.performAction(AccessibilityNodeInfo.ACTION_CLICK) } returns true
            val root = mockk<AccessibilityNodeInfo>(relaxed = true)
            every { root.packageName } returns pkg
            every { root.findAccessibilityNodeInfosByViewId("android:id/button1") } returns listOf(button)
            return root to button
        }

        val (yandexRoot, yandexBtn) = fakeDialogRoot("ru.yandex.yandexnavi", "ОК")
        assertFalse(NaviGoButton.dialogVisible(yandexRoot))
        assertFalse(NaviGoButton.acceptDialog(yandexRoot))
        verify(exactly = 0) { yandexBtn.performAction(any()) }

        // Unknown OM dialog: dialogVisible MUST report true so NavigateSplitFlow yields BLOCKED
        // rather than mistaking the dialog screen for active guidance, while acceptDialog declines.
        val (downloadRoot, downloadBtn) = fakeDialogRoot("app.organicmaps", "Скачать")
        assertTrue(NaviGoButton.dialogVisible(downloadRoot))
        assertFalse(NaviGoButton.acceptDialog(downloadRoot))
        verify(exactly = 0) { downloadBtn.performAction(any()) }

        val (omRoot, omBtn) = fakeDialogRoot("app.organicmaps", "ОК")
        assertTrue(NaviGoButton.dialogVisible(omRoot))
        assertTrue(NaviGoButton.acceptDialog(omRoot))
        verify(exactly = 1) { omBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
    }
}
