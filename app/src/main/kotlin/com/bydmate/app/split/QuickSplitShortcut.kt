package com.bydmate.app.split

import com.bydmate.app.R

/**
 * The fixed pair behind the "Waze + Pocket Casts" home-screen icon ([QuickSplitActivity]).
 *
 * The icon goes through [SplitSessionManager.start], so the split mechanism the user picked in
 * Settings applies (native 50/50 on DiLink 5.0) and the pair becomes the last pair: the widget's
 * split tap then restores it too.
 */
object QuickSplitShortcut {

    const val WAZE_PKG = "com.waze"
    const val POCKET_CASTS_PKG = "au.com.shiftyjelly.pocketcasts"

    /** Waze in the main pane, Pocket Casts beside it. */
    val PAIR = SplitPair(narrowPkg = POCKET_CASTS_PKG, widePkg = WAZE_PKG, narrowSide = SplitSide.RIGHT)

    /** String resource to show for [result], or null when the start went through. Same mapping as the widget tap. */
    fun errorMessage(result: SplitStartResult, freeformUnsupported: Boolean, adbBlocked: Boolean): Int? =
        when (result) {
            SplitStartResult.OK -> null
            SplitStartResult.DISABLED -> R.string.split_feature_disabled
            SplitStartResult.LAUNCH_FAILED ->
                if (adbBlocked) R.string.split_launch_failed_adb else R.string.split_launch_failed
            SplitStartResult.FREEFORM_UNAVAILABLE ->
                if (freeformUnsupported) R.string.split_freeform_unsupported_hint
                else R.string.split_freeform_reboot_hint
        }
}
