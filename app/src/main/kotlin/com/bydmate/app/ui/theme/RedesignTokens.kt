package com.bydmate.app.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * The redesign mockups are drawn in physical pixels on the 1920-wide head unit. These helpers turn
 * a mockup px value into dp or sp with the density of the screen the app runs on, so no density is
 * hard-coded. Text uses density only, never fontScale, so the user's font-size setting still applies.
 */

fun pxToDp(px: Int, density: Float): Dp = (px / density).dp

fun pxToSp(px: Int, density: Float): TextUnit = (px / density).sp

@Composable
fun mockPx(px: Int): Dp = pxToDp(px, LocalDensity.current.density)

@Composable
fun mockSp(px: Int): TextUnit = pxToSp(px, LocalDensity.current.density)

/** Design tokens of the redesign, in mockup px. Convert with [mockPx] and [mockSp]. */
object RedesignPx {
    const val GRID = 4
    const val CARD_RADIUS = 28
    const val CARD_PADDING = 32
    const val GAP = 24

    const val TEXT_MIN = 22
    const val BODY = 24
    const val LABEL = 26
    const val TITLE = 30
    const val PAGE_TITLE = 40
    const val DRIVE_VALUE = 64
    const val HERO = 176
}

/** Tabular figures, so changing numbers keep their width. */
val TabularNumbers = TextStyle(fontFeatureSettings = "tnum")
