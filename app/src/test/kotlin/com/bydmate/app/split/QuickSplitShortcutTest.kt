package com.bydmate.app.split

import com.bydmate.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QuickSplitShortcutTest {

    @Test fun `the shortcut pair puts Waze in the main pane and Pocket Casts beside it`() {
        assertEquals("com.waze", QuickSplitShortcut.PAIR.widePkg)
        assertEquals("au.com.shiftyjelly.pocketcasts", QuickSplitShortcut.PAIR.narrowPkg)
    }

    @Test fun `a successful start shows nothing`() {
        assertNull(QuickSplitShortcut.errorMessage(SplitStartResult.OK, false, false))
    }

    @Test fun `each failure maps to the message the widget tap shows`() {
        assertEquals(
            R.string.split_feature_disabled,
            QuickSplitShortcut.errorMessage(SplitStartResult.DISABLED, false, false),
        )
        assertEquals(
            R.string.split_launch_failed,
            QuickSplitShortcut.errorMessage(SplitStartResult.LAUNCH_FAILED, false, false),
        )
        assertEquals(
            R.string.split_launch_failed_adb,
            QuickSplitShortcut.errorMessage(SplitStartResult.LAUNCH_FAILED, false, adbBlocked = true),
        )
        assertEquals(
            R.string.split_freeform_reboot_hint,
            QuickSplitShortcut.errorMessage(SplitStartResult.FREEFORM_UNAVAILABLE, false, false),
        )
        assertEquals(
            R.string.split_freeform_unsupported_hint,
            QuickSplitShortcut.errorMessage(SplitStartResult.FREEFORM_UNAVAILABLE, true, false),
        )
    }
}
