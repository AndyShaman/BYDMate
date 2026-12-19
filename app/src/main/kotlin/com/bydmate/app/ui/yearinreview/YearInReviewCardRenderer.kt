package com.bydmate.app.ui.yearinreview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.res.ResourcesCompat
import com.bydmate.app.R
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.CarVisualCatalog
import com.bydmate.app.data.car.CustomPhotoDownscaler
import com.bydmate.app.data.car.ResolvedDashboardBg
import com.bydmate.app.domain.yearinreview.YearInReviewSummary
import com.bydmate.app.domain.yearinreview.YearPalette
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/**
 * Renders the collectible 1080x1920 Variant 1A Year-in-Review PNG card locally on Android Canvas
 * using bundled static Oswald (display/numbers) and Golos Text (UI/Cyrillic copy) typefaces.
 */
object YearInReviewCardRenderer {

    const val CARD_WIDTH = 1080
    const val CARD_HEIGHT = 1920

    fun renderBitmap(
        context: Context,
        summary: YearInReviewSummary,
        visual: ResolvedDashboardBg,
        defaultModelName: String,
        detectedAutoType: Int? = null,
    ): Bitmap {
        val copy = YearInReviewStrings.buildCardCopy(
            context = context,
            summary = summary,
            defaultModelName = defaultModelName,
        )
        val palette = CardPalette.from(summary.palette)
        val fonts = CardFonts.load(context)
        val bitmap = Bitmap.createBitmap(CARD_WIDTH, CARD_HEIGHT, Bitmap.Config.ARGB_8888)
        var succeeded = false
        try {
            val canvas = Canvas(bitmap)
            val iconBmp = CardBitmapLoader.decodeLauncherIcon(context)
            try {
                CardBackdropDrawer.drawBackground(canvas, palette)
                CardBackdropDrawer.drawHeader(canvas, palette, fonts, copy, iconBmp)
                CardBackdropDrawer.drawRoleHeader(canvas, palette, fonts, summary, copy)
                CardVisualHeroDrawer.drawShowcaseAndHero(canvas, context, palette, fonts, copy, visual, detectedAutoType)
                CardStatsDrawer.drawMiddleTiles(canvas, palette, fonts, copy)
                CardStatsDrawer.drawBottomBar(canvas, palette, fonts, copy)
                CardStatsDrawer.drawFacts(canvas, palette, fonts, copy)
                CardBackdropDrawer.drawFooter(canvas, palette, fonts, copy, iconBmp)
            } finally {
                iconBmp?.recycle()
            }
            succeeded = true
            return bitmap
        } finally {
            if (!succeeded) {
                bitmap.recycle()
            }
        }
    }

    fun encodePng(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
            throw IOException("Failed to encode Year-in-Review PNG")
        }
        return out.toByteArray()
    }
}

private data class CardFonts(
    val displayBold: Typeface,
    val displaySemiBold: Typeface,
    val uiMedium: Typeface,
    val uiSemiBold: Typeface,
    val uiBold: Typeface,
) {
    companion object {
        fun load(context: Context): CardFonts = CardFonts(
            displayBold = loadFontOrFallback(context, R.font.yir_oswald_bold) {
                Typeface.create("sans-serif-condensed", Typeface.BOLD)
            },
            displaySemiBold = loadFontOrFallback(context, R.font.yir_oswald_semibold) {
                Typeface.create("sans-serif-condensed", Typeface.BOLD)
            },
            uiMedium = loadFontOrFallback(context, R.font.yir_golos_medium) {
                Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
            uiSemiBold = loadFontOrFallback(context, R.font.yir_golos_semibold) {
                Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
            uiBold = loadFontOrFallback(context, R.font.yir_golos_bold) {
                Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            },
        )

        private fun loadFontOrFallback(
            context: Context,
            fontRes: Int,
            fallback: () -> Typeface,
        ): Typeface = runCatching { ResourcesCompat.getFont(context, fontRes) }.getOrNull() ?: fallback()
    }
}

private object CardLayout {
    const val W = YearInReviewCardRenderer.CARD_WIDTH.toFloat()
    const val H = YearInReviewCardRenderer.CARD_HEIGHT.toFloat()
    const val MARGIN = 56f
    const val CONTENT_W = W - MARGIN * 2f
    const val RIGHT = W - MARGIN

    // Exact 1A vertical rhythm on 1080x1920 matching approved comparison mock
    const val HERO_TOP = 790f
    const val HERO_BOTTOM = 1038f
    const val HERO_RADIUS = 34f

    const val MID_TOP = 1066f
    const val MID_BOTTOM = 1274f
    const val MID_GAP = 24f

    const val BOT_TOP = 1302f
    const val BOT_BOTTOM = 1486f

    const val FACTS_TOP = 1506f
    const val FACTS_BOTTOM = 1756f

    const val FOOTER_TOP = 1768f
}

private data class CardPalette(
    val bgTop: Int,
    val bgMid: Int,
    val bgBottom: Int,
    val surface: Int,
    val border: Int,
    val accent: Int,
    val accentGradStart: Int,
    val accentGradEnd: Int,
    val onAccent: Int,
    val muted: Int,
    val sub: Int,
) {
    companion object {
        const val GOLD_SOH = 0xFFF7BA1E.toInt()
        const val RECORD_PILL_BG = 0xFF14120C.toInt()

        fun from(palette: YearPalette): CardPalette = when (palette) {
            YearPalette.LIME -> CardPalette(
                bgTop = 0xFF0F1907.toInt(),
                bgMid = 0xFF0C1407.toInt(),
                bgBottom = 0xFF070B05.toInt(),
                surface = 0xFF0E1509.toInt(),
                border = 0xFFBCF22D.toInt(),
                accent = 0xFFBCF22D.toInt(),
                accentGradStart = 0xFFCFF84C.toInt(),
                accentGradEnd = 0xFF9AD914.toInt(),
                onAccent = 0xFF0F1606.toInt(),
                muted = 0xFFA4B596.toInt(),
                sub = 0xFFCDDCC2.toInt(),
            )
            YearPalette.AMBER -> CardPalette(
                bgTop = 0xFF1A1204.toInt(),
                bgMid = 0xFF140F05.toInt(),
                bgBottom = 0xFF0B0904.toInt(),
                surface = 0xFF140F06.toInt(),
                border = 0xFFF7BA1E.toInt(),
                accent = 0xFFF7BA1E.toInt(),
                accentGradStart = 0xFFFFD13B.toInt(),
                accentGradEnd = 0xFFE9A310.toInt(),
                onAccent = 0xFF141005.toInt(),
                muted = 0xFFB7AA8E.toInt(),
                sub = 0xFFD7CCBA.toInt(),
            )
            YearPalette.CYAN -> CardPalette(
                bgTop = 0xFF061822.toInt(),
                bgMid = 0xFF06131B.toInt(),
                bgBottom = 0xFF040B10.toInt(),
                surface = 0xFF08151D.toInt(),
                border = 0xFF2DD6F5.toInt(),
                accent = 0xFF2DD6F5.toInt(),
                accentGradStart = 0xFF5BE4FF.toInt(),
                accentGradEnd = 0xFF12B4D6.toInt(),
                onAccent = 0xFF06151B.toInt(),
                muted = 0xFF93B4C4.toInt(),
                sub = 0xFFC6DCE8.toInt(),
            )
        }
    }
}

private object CardBackdropDrawer {

    fun drawBackground(canvas: Canvas, palette: CardPalette) {
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                0f,
                CardLayout.H,
                intArrayOf(palette.bgTop, palette.bgMid, palette.bgBottom),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, CardLayout.W, CardLayout.H, bgPaint)

        // Subtle diagonal light beams across upper poster
        drawDiagonalBeam(canvas, 460f, 0f, 820f, 0f, 160f, 860f, -120f, 860f, CardTextHelpers.withAlpha(palette.accent, 0x1D))
        drawDiagonalBeam(canvas, 840f, 0f, 1080f, 0f, 520f, 800f, 340f, 800f, CardTextHelpers.withAlpha(palette.accent, 0x12))

        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = CardTextHelpers.withAlpha(palette.accent, 0x24)
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        canvas.drawLine(910f, 0f, 590f, 380f, linePaint)
        canvas.drawLine(1080f, 360f, 810f, 670f, linePaint)

        // Soft radial accent glow behind car showcase
        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                CardLayout.W / 2f,
                630f,
                460f,
                intArrayOf(
                    CardTextHelpers.withAlpha(palette.accent, 0x3D),
                    CardTextHelpers.withAlpha(palette.accent, 0x16),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(CardLayout.W / 2f, 630f, 460f, glowPaint)
    }

    fun drawHeader(
        canvas: Canvas,
        palette: CardPalette,
        fonts: CardFonts,
        copy: YearInReviewCardCopy,
        iconBmp: Bitmap?,
    ) {
        val iconRect = RectF(CardLayout.MARGIN, 52f, CardLayout.MARGIN + 82f, 134f)
        drawRoundedIcon(canvas, iconBmp, iconRect, 20f, palette)

        val brandPaint = CardTextHelpers.paint(fonts.uiBold, 48f, Color.WHITE).apply {
            letterSpacing = -0.02f
        }
        val brandFm = brandPaint.fontMetrics
        val brandBaseline = iconRect.centerY() - (brandFm.ascent + brandFm.descent) / 2f
        canvas.drawText("BYDMate", iconRect.right + 22f, brandBaseline, brandPaint)

        val badgePaint = CardTextHelpers.paint(fonts.uiBold, 27f, palette.onAccent).apply {
            letterSpacing = 0.04f
        }
        val fittedBadge = CardTextHelpers.fitText(
            badgePaint,
            copy.badgeText.uppercase(),
            maxWidth = 440f,
            startSize = 27f,
            minSize = 18f,
        )
        val pillW = (badgePaint.measureText(fittedBadge) + 60f).coerceAtLeast(210f)
        val pillRect = RectF(CardLayout.RIGHT - pillW, 61f, CardLayout.RIGHT, 125f)

        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.accent
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(pillRect, 18f, 18f, pillPaint)

        val fm = badgePaint.fontMetrics
        val baseline = pillRect.centerY() - (fm.ascent + fm.descent) / 2f
        badgePaint.textAlign = Paint.Align.CENTER
        canvas.drawText(fittedBadge, pillRect.centerX(), baseline, badgePaint)
    }

    fun drawRoleHeader(
        canvas: Canvas,
        palette: CardPalette,
        fonts: CardFonts,
        summary: YearInReviewSummary,
        copy: YearInReviewCardCopy,
    ) {
        val eyebrowPaint = CardTextHelpers.paint(fonts.uiBold, 32f, palette.accent).apply {
            letterSpacing = 0.05f
        }
        val fittedEyebrow = CardTextHelpers.fitText(eyebrowPaint, copy.eyebrowText, CardLayout.CONTENT_W, 32f, 19f)
        canvas.drawText(fittedEyebrow, CardLayout.MARGIN, 198f, eyebrowPaint)

        val accentTitlePaint = CardTextHelpers.paint(fonts.displayBold, 114f, palette.accent).apply {
            letterSpacing = 0.01f
        }
        val whiteTitlePaint = CardTextHelpers.paint(fonts.displayBold, 114f, Color.WHITE).apply {
            letterSpacing = 0.01f
        }
        val titleSize = fitRoleTitleLine(accentTitlePaint, whiteTitlePaint, copy.roleFirstWord, copy.roleRestText)
        val iconSize = (titleSize * 0.64f).coerceIn(42f, 72f)
        val iconGap = (titleSize * 0.20f).coerceIn(16f, 24f)
        val maxTextW = (CardLayout.CONTENT_W - iconGap - iconSize).coerceAtLeast(1f)

        val fittedFirst = CardTextHelpers.ellipsizeIfNeeded(accentTitlePaint, copy.roleFirstWord, maxTextW)
        val firstW = accentTitlePaint.measureText(fittedFirst)
        val remainingW = (maxTextW - firstW).coerceAtLeast(0f)
        val fittedRest = if (copy.roleRestText.isNotEmpty() && remainingW > 0f) {
            CardTextHelpers.ellipsizeIfNeeded(whiteTitlePaint, copy.roleRestText, remainingW)
        } else {
            ""
        }
        val restW = whiteTitlePaint.measureText(fittedRest)
        val titleBaseline = 340f
        canvas.drawText(fittedFirst, CardLayout.MARGIN, titleBaseline, accentTitlePaint)
        if (fittedRest.isNotEmpty()) {
            canvas.drawText(fittedRest, CardLayout.MARGIN + firstW, titleBaseline, whiteTitlePaint)
        }

        val iconLeft = CardLayout.MARGIN + firstW + restW + iconGap
        val iconTop = titleBaseline - iconSize * 0.92f
        val iconRect = RectF(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
        YearInReviewRoleIcons.draw(canvas, summary.role, iconRect, palette.accent)

        val subPaint = CardTextHelpers.paint(fonts.uiMedium, 36f, palette.sub)
        val fittedSub = CardTextHelpers.fitText(subPaint, copy.subtitleText, CardLayout.CONTENT_W, 36f, 22f)
        canvas.drawText(fittedSub, CardLayout.MARGIN, 398f, subPaint)
    }

    fun drawFooter(
        canvas: Canvas,
        palette: CardPalette,
        fonts: CardFonts,
        copy: YearInReviewCardCopy,
        iconBmp: Bitmap?,
    ) {
        val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x40000000
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, CardLayout.FOOTER_TOP, CardLayout.W, CardLayout.H, overlayPaint)

        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x1FFFFFFF
            strokeWidth = 2f
        }
        canvas.drawLine(0f, CardLayout.FOOTER_TOP, CardLayout.W, CardLayout.FOOTER_TOP, dividerPaint)

        val centerY = (CardLayout.FOOTER_TOP + CardLayout.H) / 2f
        val iconRect = RectF(CardLayout.MARGIN, centerY - 37f, CardLayout.MARGIN + 74f, centerY + 37f)
        drawRoundedIcon(canvas, iconBmp, iconRect, 18f, palette)

        val titlePaint = CardTextHelpers.paint(fonts.uiBold, 38f, Color.WHITE)
        canvas.drawText("BYDMate", iconRect.right + 22f, centerY - 4f, titlePaint)

        val sloganPaint = CardTextHelpers.paint(fonts.uiMedium, 27f, palette.muted)
        val fittedSlogan = CardTextHelpers.fitText(sloganPaint, copy.brandSlogan, maxWidth = 540f, startSize = 27f, minSize = 19f)
        canvas.drawText(fittedSlogan, iconRect.right + 22f, centerY + 31f, sloganPaint)

        val urlPaint = CardTextHelpers.paint(fonts.uiSemiBold, 36f, palette.sub).apply {
            textAlign = Paint.Align.RIGHT
            letterSpacing = -0.01f
        }
        val urlFm = urlPaint.fontMetrics
        val urlBaseline = centerY - (urlFm.ascent + urlFm.descent) / 2f
        canvas.drawText(copy.brandUrl, CardLayout.RIGHT, urlBaseline, urlPaint)
    }

    private fun fitRoleTitleLine(
        accentPaint: Paint,
        whitePaint: Paint,
        firstWord: String,
        restText: String,
    ): Float {
        var size = 114f
        while (size > 54f) {
            accentPaint.textSize = size
            whitePaint.textSize = size
            val iconSize = (size * 0.64f).coerceIn(42f, 72f)
            val iconGap = (size * 0.20f).coerceIn(16f, 24f)
            val totalW = accentPaint.measureText(firstWord) + whitePaint.measureText(restText) + iconGap + iconSize
            if (totalW <= CardLayout.CONTENT_W) return size
            size -= 2f
        }
        accentPaint.textSize = 54f
        whitePaint.textSize = 54f
        return 54f
    }

    @Suppress("LongParameterList") // four corners of a tilted light-beam quad
    private fun drawDiagonalBeam(
        canvas: Canvas,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        x3: Float,
        y3: Float,
        x4: Float,
        y4: Float,
        color: Int,
    ) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
            lineTo(x3, y3)
            lineTo(x4, y4)
            close()
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        canvas.drawPath(path, paint)
    }

    private fun drawRoundedIcon(
        canvas: Canvas,
        iconBmp: Bitmap?,
        rect: RectF,
        radius: Float,
        palette: CardPalette,
    ) {
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.surface
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(rect, radius, radius, bgPaint)

        if (iconBmp != null) {
            val clipPath = Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(clipPath)
            val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(iconBmp, null, rect, bmpPaint)
            canvas.restore()
        } else {
            val boltRect = RectF(
                rect.left + rect.width() * 0.26f,
                rect.top + rect.height() * 0.20f,
                rect.right - rect.width() * 0.26f,
                rect.bottom - rect.height() * 0.20f,
            )
            YearInReviewRoleIcons.drawFactBolt(canvas, boltRect, palette.accent)
        }

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x24FFFFFF
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
        }
        canvas.drawRoundRect(rect, radius, radius, borderPaint)
    }
}

private object CardVisualHeroDrawer {

    @Suppress("LongParameterList") // cohesive showcase + hero block drawing coordinating overlap order
    fun drawShowcaseAndHero(
        canvas: Canvas,
        context: Context,
        palette: CardPalette,
        fonts: CardFonts,
        copy: YearInReviewCardCopy,
        visual: ResolvedDashboardBg,
        detectedAutoType: Int?,
    ) {
        drawHeroBlock(canvas, palette, fonts, copy)

        if (visual is ResolvedDashboardBg.CustomPhoto) {
            val photoBmp = CardBitmapLoader.decodeSampledFile(visual.path, YearInReviewCardRenderer.CARD_WIDTH)
            if (photoBmp != null) {
                try {
                    drawCustomPhotoFrame(canvas, photoBmp, palette)
                } finally {
                    photoBmp.recycle()
                }
                return
            }
        }

        val preset = when (visual) {
            is ResolvedDashboardBg.Preset -> visual.preset
            else -> CarVisualCatalog.presetForAutoType(detectedAutoType)
        }
        drawPresetCarOverlay(canvas, context, preset)
    }

    private fun drawHeroBlock(
        canvas: Canvas,
        palette: CardPalette,
        fonts: CardFonts,
        copy: YearInReviewCardCopy,
    ) {
        val heroRect = RectF(CardLayout.MARGIN, CardLayout.HERO_TOP, CardLayout.RIGHT, CardLayout.HERO_BOTTOM)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                heroRect.left,
                heroRect.top,
                heroRect.right,
                heroRect.bottom,
                palette.accentGradStart,
                palette.accentGradEnd,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRoundRect(heroRect, CardLayout.HERO_RADIUS, CardLayout.HERO_RADIUS, fillPaint)

        if (copy.heroEvProgressFraction != null) {
            drawDmiHeroContent(canvas, palette, fonts, copy)
        } else {
            drawEvHeroContent(canvas, palette, fonts, copy)
        }
    }

    private fun drawEvHeroContent(
        canvas: Canvas,
        palette: CardPalette,
        fonts: CardFonts,
        copy: YearInReviewCardCopy,
    ) {
        val leftX = CardLayout.MARGIN + 44f
        val rightEdge = CardLayout.RIGHT - 42f

        var badgeLeft = rightEdge
        val recordBadge = copy.heroRecordBadge
        if (!recordBadge.isNullOrBlank()) {
            val badgePaint = CardTextHelpers.paint(fonts.uiBold, 36f, Color.WHITE).apply {
                letterSpacing = -0.01f
            }
            val fittedRecord = CardTextHelpers.fitText(badgePaint, recordBadge, maxWidth = 310f, startSize = 36f, minSize = 22f)
            val pillW = (badgePaint.measureText(fittedRecord) + 68f).coerceAtLeast(210f)
            val pillCenterY = 924f
            val pillRect = RectF(rightEdge - pillW, pillCenterY - 42f, rightEdge, pillCenterY + 42f)
            badgeLeft = pillRect.left - 24f

            val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = CardPalette.RECORD_PILL_BG
                style = Paint.Style.FILL
            }
            canvas.drawRoundRect(pillRect, 22f, 22f, pillBg)

            val fm = badgePaint.fontMetrics
            badgePaint.textAlign = Paint.Align.CENTER
            canvas.drawText(fittedRecord, pillRect.centerX(), pillRect.centerY() - (fm.ascent + fm.descent) / 2f, badgePaint)
        }

        val maxPrimaryW = (badgeLeft - leftX).coerceAtLeast(360f)
        val valPaint = CardTextHelpers.paint(fonts.displayBold, 146f, palette.onAccent).apply {
            letterSpacing = -0.01f
        }
        val unitPaint = CardTextHelpers.paint(fonts.displaySemiBold, 66f, palette.onAccent)
        fitPairedText(valPaint, unitPaint, copy.heroPrimaryValue, copy.heroPrimaryUnit, gap = 16f, maxWidth = maxPrimaryW)

        val baseline = 948f
        canvas.drawText(copy.heroPrimaryValue, leftX, baseline, valPaint)
        val valW = valPaint.measureText(copy.heroPrimaryValue)
        canvas.drawText(copy.heroPrimaryUnit, leftX + valW + 16f, baseline, unitPaint)

        val subPaint = CardTextHelpers.paint(fonts.uiSemiBold, 36f, CardTextHelpers.withAlpha(palette.onAccent, 0xD6))
        val fittedHeroSub = CardTextHelpers.fitText(subPaint, copy.heroSubtitle, CardLayout.CONTENT_W - 88f, 36f, 22f)
        canvas.drawText(fittedHeroSub, leftX, 1004f, subPaint)
    }

    private fun drawDmiHeroContent(
        canvas: Canvas,
        palette: CardPalette,
        fonts: CardFonts,
        copy: YearInReviewCardCopy,
    ) {
        val leftX = CardLayout.MARGIN + 44f
        val rightX = CardLayout.RIGHT - 44f
        val innerW = rightX - leftX

        val hasSub = copy.heroSubtitle.isNotBlank()
        val valPaint = CardTextHelpers.paint(fonts.displayBold, 102f, palette.onAccent)
        val unitPaint = CardTextHelpers.paint(fonts.displaySemiBold, 52f, palette.onAccent)
        val maxMainW = if (hasSub) innerW * 0.64f else innerW
        fitPairedText(valPaint, unitPaint, copy.heroPrimaryValue, copy.heroPrimaryUnit, gap = 14f, maxWidth = maxMainW)

        val topBaseline = 910f
        canvas.drawText(copy.heroPrimaryValue, leftX, topBaseline, valPaint)
        canvas.drawText(copy.heroPrimaryUnit, leftX + valPaint.measureText(copy.heroPrimaryValue) + 14f, topBaseline, unitPaint)

        if (hasSub) {
            val subPaint = CardTextHelpers.paint(fonts.uiSemiBold, 30f, CardTextHelpers.withAlpha(palette.onAccent, 0xCC))
            val fittedSub = CardTextHelpers.fitText(subPaint, copy.heroSubtitle, innerW * 0.34f, 30f, 18f)
            subPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(fittedSub, rightX, topBaseline, subPaint)
        }

        val barRect = RectF(leftX, 940f, rightX, 964f)
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = CardTextHelpers.withAlpha(palette.onAccent, 0x2E)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(barRect, 12f, 12f, trackPaint)

        val fraction = (copy.heroEvProgressFraction ?: 0f).coerceIn(0f, 1f)
        if (fraction > 0.01f) {
            val clipPath = Path().apply { addRoundRect(barRect, 12f, 12f, Path.Direction.CW) }
            canvas.save()
            canvas.clipPath(clipPath)
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.onAccent
                style = Paint.Style.FILL
            }
            canvas.drawRect(barRect.left, barRect.top, barRect.left + barRect.width() * fraction, barRect.bottom, fillPaint)
            canvas.restore()
        }

        val barLeftText = copy.heroEvBarLeft.orEmpty()
        val barRightText = copy.heroEvBarRight.orEmpty()
        val leftLabelPaint = CardTextHelpers.paint(fonts.uiBold, 30f, palette.onAccent)
        val fittedLeft = CardTextHelpers.fitText(leftLabelPaint, barLeftText, innerW * 0.52f, 30f, 19f)
        canvas.drawText(fittedLeft, leftX, 1008f, leftLabelPaint)

        val rightLabelPaint = CardTextHelpers.paint(fonts.uiSemiBold, 30f, CardTextHelpers.withAlpha(palette.onAccent, 0xCC))
        val fittedRight = CardTextHelpers.fitText(rightLabelPaint, barRightText, innerW * 0.45f, 30f, 19f)
        rightLabelPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(fittedRight, rightX, 1008f, rightLabelPaint)
    }

    /**
     * The whole photo, fitted without cropping (#545: a 1:1 car lost its roof and wheels to the
     * crop), over a darkened cover copy of itself so the sides are not bare bars.
     */
    private fun drawCustomPhotoFrame(canvas: Canvas, photoBmp: Bitmap, palette: CardPalette) {
        val frameRect = RectF(96f, 434f, 984f, 764f)
        val radius = 26f
        val clipPath = Path().apply { addRoundRect(frameRect, radius, radius, Path.Direction.CW) }
        val coverRect = CardBitmapLoader.centerCropRect(photoBmp.width, photoBmp.height, frameRect.width(), frameRect.height())

        canvas.save()
        canvas.clipPath(clipPath)
        val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(photoBmp, coverRect, frameRect, bmpPaint)
        val scrimPaint = Paint().apply { color = CardTextHelpers.withAlpha(palette.bgBottom, 0xCC) }
        canvas.drawRect(frameRect, scrimPaint)
        canvas.drawBitmap(
            photoBmp, null, CardBitmapLoader.centerFitRect(photoBmp.width, photoBmp.height, frameRect), bmpPaint,
        )
        canvas.restore()

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.accent
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        canvas.drawRoundRect(frameRect, radius, radius, borderPaint)
    }

    private fun drawPresetCarOverlay(canvas: Canvas, context: Context, preset: CarPresetId) {
        val carBmp = CardBitmapLoader.decodePresetCar(context, preset) ?: return
        try {
            val srcBounds = CardBitmapLoader.findOpaqueBounds(carBmp)
            val srcW = srcBounds.width().coerceAtLeast(1).toFloat()
            val srcH = srcBounds.height().coerceAtLeast(1).toFloat()

            val maxDrawW = 860f
            val maxDrawH = 382f // y: 442..824 -> tires overlap hero top (790) by ~34px
            val scale = minOf(maxDrawW / srcW, maxDrawH / srcH)
            val drawW = srcW * scale
            val drawH = srcH * scale
            val left = (CardLayout.W - drawW) / 2f
            val bottom = 824f
            val top = bottom - drawH
            val dstRect = RectF(left, top, left + drawW, bottom)

            drawWheelContactShadow(canvas, drawW)

            val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(carBmp, srcBounds, dstRect, bmpPaint)
        } finally {
            carBmp.recycle()
        }
    }

    private fun drawWheelContactShadow(canvas: Canvas, carWidth: Float) {
        val shadowHalfW = (carWidth * 0.44f).coerceIn(230f, 395f)
        val shadowRect = RectF(
            CardLayout.W / 2f - shadowHalfW,
            792f,
            CardLayout.W / 2f + shadowHalfW,
            834f,
        )
        canvas.save()
        canvas.scale(1f, shadowRect.height() / shadowRect.width(), shadowRect.centerX(), shadowRect.centerY())
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                shadowRect.centerX(),
                shadowRect.centerY(),
                shadowHalfW,
                intArrayOf(0xB8000000.toInt(), 0x44000000, Color.TRANSPARENT),
                floatArrayOf(0f, 0.56f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(shadowRect.centerX(), shadowRect.centerY(), shadowHalfW, shadowPaint)
        canvas.restore()
    }

    @Suppress("LongParameterList") // paired value + unit text size fitting
    private fun fitPairedText(
        primaryPaint: Paint,
        unitPaint: Paint,
        primaryText: String,
        unitText: String,
        gap: Float,
        maxWidth: Float,
    ) {
        val basePrimary = primaryPaint.textSize
        val baseUnit = unitPaint.textSize
        var ratio = 1f
        while (ratio > 0.45f) {
            primaryPaint.textSize = basePrimary * ratio
            unitPaint.textSize = baseUnit * ratio
            val totalW = primaryPaint.measureText(primaryText) + gap + unitPaint.measureText(unitText)
            if (totalW <= maxWidth) return
            ratio -= 0.05f
        }
    }
}

private object CardStatsDrawer {

    fun drawMiddleTiles(
        canvas: Canvas,
        palette: CardPalette,
        fonts: CardFonts,
        copy: YearInReviewCardCopy,
    ) {
        val tileW = (CardLayout.CONTENT_W - CardLayout.MID_GAP) / 2f
        val leftRect = RectF(CardLayout.MARGIN, CardLayout.MID_TOP, CardLayout.MARGIN + tileW, CardLayout.MID_BOTTOM)
        val rightRect = RectF(leftRect.right + CardLayout.MID_GAP, CardLayout.MID_TOP, CardLayout.RIGHT, CardLayout.MID_BOTTOM)

        drawMiddleTile(canvas, palette, fonts, leftRect, copy.midLeftValue, copy.midLeftSubtitle, Color.WHITE)
        drawMiddleTile(canvas, palette, fonts, rightRect, copy.midRightValue, copy.midRightSubtitle, palette.accent)
    }

    fun drawBottomBar(
        canvas: Canvas,
        palette: CardPalette,
        fonts: CardFonts,
        copy: YearInReviewCardCopy,
    ) {
        val rect = RectF(CardLayout.MARGIN, CardLayout.BOT_TOP, CardLayout.RIGHT, CardLayout.BOT_BOTTOM)
        drawSurfaceCard(canvas, palette, rect, radius = 30f)

        val colW = rect.width() / 3f
        val divPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x1FFFFFFF
            strokeWidth = 2f
        }
        canvas.drawLine(rect.left + colW, rect.top + 32f, rect.left + colW, rect.bottom - 32f, divPaint)
        canvas.drawLine(rect.left + colW * 2f, rect.top + 32f, rect.left + colW * 2f, rect.bottom - 32f, divPaint)

        drawBottomColumn(canvas, palette, fonts, rect.left + colW * 0.5f, colW - 28f, copy.bot1Value, copy.bot1Label, Color.WHITE)
        drawBottomColumn(canvas, palette, fonts, rect.left + colW * 1.5f, colW - 28f, copy.bot2Value, copy.bot2Label, Color.WHITE)
        val col3Color = if (copy.bot3IsGoldSoh) CardPalette.GOLD_SOH else Color.WHITE
        drawBottomColumn(canvas, palette, fonts, rect.left + colW * 2.5f, colW - 28f, copy.bot3Value, copy.bot3Label, col3Color)
    }

    fun drawFacts(
        canvas: Canvas,
        palette: CardPalette,
        fonts: CardFonts,
        copy: YearInReviewCardCopy,
    ) {
        val facts = copy.factLines.take(2)
        if (facts.isEmpty()) return

        // Vertically centered inside [FACTS_TOP..FACTS_BOTTOM] so zero empty void sits above the footer
        val zoneCenterY = (CardLayout.FACTS_TOP + CardLayout.FACTS_BOTTOM) / 2f
        val rowBaselines = if (facts.size == 1) {
            floatArrayOf(zoneCenterY + 12f)
        } else {
            floatArrayOf(zoneCenterY - 26f, zoneCenterY + 52f)
        }
        val textPaint = CardTextHelpers.paint(fonts.uiMedium, 33f, 0xFFF3F5F8.toInt())
        val maxTextW = CardLayout.CONTENT_W - 54f

        facts.forEachIndexed { idx, line ->
            val baseline = rowBaselines[idx]
            val boltRect = RectF(CardLayout.MARGIN + 2f, baseline - 30f, CardLayout.MARGIN + 34f, baseline + 4f)
            YearInReviewRoleIcons.drawFactBolt(canvas, boltRect, palette.accent)

            val fittedLine = CardTextHelpers.fitText(textPaint, line, maxTextW, startSize = 33f, minSize = 21f)
            canvas.drawText(fittedLine, CardLayout.MARGIN + 52f, baseline, textPaint)
        }
    }

    @Suppress("LongParameterList") // single tile geometry + copy + accent color
    private fun drawMiddleTile(
        canvas: Canvas,
        palette: CardPalette,
        fonts: CardFonts,
        rect: RectF,
        value: String,
        subtitle: String,
        valueColor: Int,
    ) {
        drawSurfaceCard(canvas, palette, rect, radius = 30f)

        val padX = 36f
        val maxW = rect.width() - padX * 2f
        val valPaint = CardTextHelpers.paint(fonts.displayBold, 92f, valueColor).apply {
            letterSpacing = 0.005f
        }
        val fittedValue = CardTextHelpers.fitText(valPaint, value, maxW, startSize = 92f, minSize = 46f)
        canvas.drawText(fittedValue, rect.left + padX, rect.top + 114f, valPaint)

        val subPaint = CardTextHelpers.paint(fonts.uiMedium, 34f, palette.sub)
        val fittedSubtitle = CardTextHelpers.fitText(subPaint, subtitle, maxW, startSize = 34f, minSize = 21f)
        canvas.drawText(fittedSubtitle, rect.left + padX, rect.top + 168f, subPaint)
    }

    @Suppress("LongParameterList") // single centered cell in the 3-column bottom bar
    private fun drawBottomColumn(
        canvas: Canvas,
        palette: CardPalette,
        fonts: CardFonts,
        centerX: Float,
        maxWidth: Float,
        value: String,
        label: String,
        valueColor: Int,
    ) {
        val valPaint = CardTextHelpers.paint(fonts.displayBold, 68f, valueColor).apply {
            textAlign = Paint.Align.CENTER
        }
        val fittedValue = CardTextHelpers.fitText(valPaint, value, maxWidth, startSize = 68f, minSize = 32f)
        canvas.drawText(fittedValue, centerX, CardLayout.BOT_TOP + 96f, valPaint)

        val lblPaint = CardTextHelpers.paint(fonts.uiMedium, 31f, palette.muted).apply {
            textAlign = Paint.Align.CENTER
        }
        val fittedLabel = CardTextHelpers.fitText(lblPaint, label, maxWidth, startSize = 31f, minSize = 19f)
        canvas.drawText(fittedLabel, centerX, CardLayout.BOT_TOP + 146f, lblPaint)
    }

    private fun drawSurfaceCard(canvas: Canvas, palette: CardPalette, rect: RectF, radius: Float) {
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = CardTextHelpers.withAlpha(palette.surface, 0xBA)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = CardTextHelpers.withAlpha(palette.border, 0x6B)
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        canvas.drawRoundRect(rect, radius, radius, strokePaint)
    }
}

private object CardBitmapLoader {

    private const val ALPHA_THRESHOLD = 16

    fun decodeLauncherIcon(context: Context): Bitmap? = runCatching {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher, opts)
    }.getOrNull()

    fun decodePresetCar(context: Context, preset: CarPresetId): Bitmap? = runCatching {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        BitmapFactory.decodeResource(context.resources, preset.drawableRes, opts)
    }.getOrNull()

    fun decodeSampledFile(path: String, maxDim: Int): Bitmap? {
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val opts = BitmapFactory.Options().apply {
                inSampleSize = CustomPhotoDownscaler.computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(path, opts)
        }.getOrNull()
    }

    fun findOpaqueBounds(bitmap: Bitmap): Rect {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return Rect(0, 0, 1, 1)

        val row = IntArray(w)
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1

        for (y in 0 until h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                if (((row[x] ushr 24) and 0xFF) <= ALPHA_THRESHOLD) continue
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        return if (maxX >= minX && maxY >= minY) {
            Rect(minX, minY, (maxX + 1).coerceAtMost(w), (maxY + 1).coerceAtMost(h))
        } else {
            Rect(0, 0, w, h)
        }
    }

    /** [dst] shrunk to the source aspect and centered in it: the whole source shows, nothing cropped. */
    fun centerFitRect(srcW: Int, srcH: Int, dst: RectF): RectF {
        if (srcW <= 0 || srcH <= 0) return RectF(dst)
        val scale = minOf(dst.width() / srcW, dst.height() / srcH)
        val w = srcW * scale
        val h = srcH * scale
        val left = dst.centerX() - w / 2f
        val top = dst.centerY() - h / 2f
        return RectF(left, top, left + w, top + h)
    }

    fun centerCropRect(srcW: Int, srcH: Int, dstW: Float, dstH: Float): Rect {
        val invalidSrc = srcW <= 0 || srcH <= 0
        val invalidDst = dstW <= 0f || dstH <= 0f
        if (invalidSrc || invalidDst) return Rect(0, 0, srcW.coerceAtLeast(1), srcH.coerceAtLeast(1))
        val srcAspect = srcW.toFloat() / srcH.toFloat()
        val dstAspect = dstW / dstH
        return if (srcAspect > dstAspect) {
            val cropW = (srcH * dstAspect).roundToInt().coerceIn(1, srcW)
            val left = (srcW - cropW) / 2
            Rect(left, 0, left + cropW, srcH)
        } else {
            val cropH = (srcW / dstAspect).roundToInt().coerceIn(1, srcH)
            val top = (srcH - cropH) / 2
            Rect(0, top, srcW, top + cropH)
        }
    }
}

private object CardTextHelpers {

    fun paint(typeface: Typeface, size: Float, color: Int): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            this.typeface = typeface
            textSize = size
            this.color = color
        }

    fun fitText(paint: Paint, text: String, maxWidth: Float, startSize: Float, minSize: Float): String {
        var size = startSize
        paint.textSize = size
        while (size > minSize && paint.measureText(text) > maxWidth) {
            size = (size - 2f).coerceAtLeast(minSize)
            paint.textSize = size
        }
        return ellipsizeIfNeeded(paint, text, maxWidth)
    }

    fun ellipsizeIfNeeded(paint: Paint, text: String, maxWidth: Float): String =
        if (maxWidth > 0f && paint.measureText(text) > maxWidth) {
            TextUtils.ellipsize(text, TextPaint(paint), maxWidth, TextUtils.TruncateAt.END).toString()
        } else {
            text
        }

    fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)
}
