package com.bydmate.app.ui.yearinreview

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bydmate.app.R
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.HolidayUnlockColors
import com.bydmate.app.ui.theme.holidayUnlockColors
import com.bydmate.app.voice.AgentPersona
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

private const val CONFETTI_COUNT = 84
private const val SNOWFLAKE_COUNT = 32
private const val CELEBRATION_SEED = 20261231
private const val CONFETTI_DURATION_SEC = 4.5f
private const val WIDE_MODAL_MIN_DP = 620

/**
 * Approved Variant A centered surprise modal shown once after the user shares or saves their 2026
 * Year-in-Review card: plays Jingle Bells chime, bursts festive confetti + falling snow on Canvas,
 * and lets the driver activate either Bad Santa 18+ or Kind Reindeer in one tap.
 */
@Composable
fun HolidayPersonaUnlockOverlay(
    selectedPersona: AgentPersona?,
    onSelectPersona: (AgentPersona) -> Unit,
    onDismiss: () -> Unit,
    shouldPlayJingle: () -> Boolean = { true },
) {
    val colors = BydTheme.colors
    val unlockColors = holidayUnlockColors(colors.isLight)

    DisposableEffect(Unit) {
        val handle = if (shouldPlayJingle()) HolidayJinglePlayer.playJingleBells() else null
        onDispose { handle?.stop() }
    }

    val enterProgress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        enterProgress.animateTo(1f, animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing))
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(unlockColors.scrim),
            contentAlignment = Alignment.Center,
        ) {
            FestiveConfettiCanvas(
                palette = unlockColors.confetti,
                snowColor = unlockColors.snow,
                modifier = Modifier.fillMaxSize(),
            )

            val scale = 0.92f + 0.08f * enterProgress.value
            val modalAlpha = enterProgress.value.coerceIn(0f, 1f)
            HolidayGiftModal(
                selectedPersona = selectedPersona,
                unlockColors = unlockColors,
                onSelectPersona = onSelectPersona,
                onDismiss = onDismiss,
                modifier = Modifier
                    .padding(horizontal = 20.dp, vertical = 16.dp)
                    .widthIn(max = 820.dp)
                    .fillMaxWidth()
                    .scale(scale)
                    .alpha(modalAlpha),
            )
        }
    }
}

@Composable
private fun HolidayGiftModal(
    selectedPersona: AgentPersona?,
    unlockColors: HolidayUnlockColors,
    onSelectPersona: (AgentPersona) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = colors.cardSurface,
        border = BorderStroke(1.5.dp, unlockColors.goldBorder),
        shadowElevation = 24.dp,
        modifier = modifier,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .drawWithCache {
                    val glowBrush = Brush.radialGradient(
                        colors = listOf(unlockColors.topGlow, Color.Transparent),
                        center = Offset(size.width / 2f, 0f),
                        radius = (size.width * 0.45f).coerceAtLeast(1f),
                    )
                    onDrawBehind { drawRect(brush = glowBrush) }
                }
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 26.dp, vertical = 22.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = unlockColors.goldBg,
                border = BorderStroke(1.dp, unlockColors.goldBorder),
            ) {
                Text(
                    text = "❄  " + stringResource(R.string.yir_unlock_badge),
                    color = unlockColors.gold,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.yir_unlock_title),
                    color = colors.textPrimary,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = stringResource(R.string.yir_unlock_subtitle),
                    color = colors.textSecondary,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                )
            }

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val sideBySide = maxWidth >= WIDE_MODAL_MIN_DP.dp
                if (sideBySide) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        SantaPersonaCard(
                            selected = selectedPersona == AgentPersona.BAD_SANTA,
                            unlockColors = unlockColors,
                            onSelect = { onSelectPersona(AgentPersona.BAD_SANTA) },
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                        ReindeerPersonaCard(
                            selected = selectedPersona == AgentPersona.KIND_REINDEER,
                            unlockColors = unlockColors,
                            onSelect = { onSelectPersona(AgentPersona.KIND_REINDEER) },
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SantaPersonaCard(
                            selected = selectedPersona == AgentPersona.BAD_SANTA,
                            unlockColors = unlockColors,
                            onSelect = { onSelectPersona(AgentPersona.BAD_SANTA) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        ReindeerPersonaCard(
                            selected = selectedPersona == AgentPersona.KIND_REINDEER,
                            unlockColors = unlockColors,
                            onSelect = { onSelectPersona(AgentPersona.KIND_REINDEER) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            ModalFooterRow(
                selectedPersona = selectedPersona,
                onDismiss = onDismiss,
            )
        }
    }
}

@Composable
private fun SantaPersonaCard(
    selected: Boolean,
    unlockColors: HolidayUnlockColors,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    HolidayRolePreviewCard(
        emoji = "🎅",
        title = stringResource(R.string.yir_unlock_santa_title),
        tag = stringResource(R.string.yir_unlock_santa_tag),
        description = stringResource(R.string.yir_unlock_santa_desc),
        quote = stringResource(R.string.yir_unlock_santa_quote),
        ctaLabel = if (selected) {
            stringResource(R.string.yir_unlock_selected_btn)
        } else {
            stringResource(R.string.yir_unlock_santa_cta)
        },
        cardBg = unlockColors.santaBg,
        cardBorder = unlockColors.santaBorder,
        accent = unlockColors.santaAccent,
        onAccent = unlockColors.onSantaAccent,
        quoteBg = unlockColors.quoteBg,
        selected = selected,
        onSelect = onSelect,
        modifier = modifier,
    )
}

@Composable
private fun ReindeerPersonaCard(
    selected: Boolean,
    unlockColors: HolidayUnlockColors,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    HolidayRolePreviewCard(
        emoji = "🦌",
        title = stringResource(R.string.yir_unlock_reindeer_title),
        tag = stringResource(R.string.yir_unlock_reindeer_tag),
        description = stringResource(R.string.yir_unlock_reindeer_desc),
        quote = stringResource(R.string.yir_unlock_reindeer_quote),
        ctaLabel = if (selected) {
            stringResource(R.string.yir_unlock_selected_btn)
        } else {
            stringResource(R.string.yir_unlock_reindeer_cta)
        },
        cardBg = unlockColors.reindeerBg,
        cardBorder = unlockColors.reindeerBorder,
        accent = unlockColors.reindeerAccent,
        onAccent = BydTheme.colors.onAccent,
        quoteBg = unlockColors.quoteBg,
        selected = selected,
        onSelect = onSelect,
        modifier = modifier,
    )
}

@Suppress("LongParameterList")
@Composable
private fun HolidayRolePreviewCard(
    emoji: String,
    title: String,
    tag: String,
    description: String,
    quote: String,
    ctaLabel: String,
    cardBg: Color,
    cardBorder: Color,
    accent: Color,
    onAccent: Color,
    quoteBg: Color,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = cardBg,
        border = BorderStroke(if (selected) 2.dp else 1.2.dp, if (selected) accent else cardBorder),
        modifier = modifier,
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(text = emoji, fontSize = 24.sp)
                    Text(
                        text = title,
                        color = colors.textPrimary,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = accent,
                ) {
                    Text(
                        text = tag,
                        color = onAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            Text(
                text = description,
                color = colors.textSecondary,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = quoteBg,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                ) {
                    Box(
                        modifier = Modifier
                            .width(3.dp)
                            .fillMaxHeight()
                            .background(accent),
                    )
                    Text(
                        text = quote,
                        color = colors.textPrimary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        fontStyle = FontStyle.Italic,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            Button(
                onClick = onSelect,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = accent,
                    contentColor = onAccent,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(
                    text = ctaLabel,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun ModalFooterRow(
    selectedPersona: AgentPersona?,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
    val footerText = when (selectedPersona) {
        AgentPersona.BAD_SANTA -> stringResource(
            R.string.yir_unlock_footer_picked,
            stringResource(R.string.settings_persona_bad_santa),
        )
        AgentPersona.KIND_REINDEER -> stringResource(
            R.string.yir_unlock_footer_picked,
            stringResource(R.string.settings_persona_kind_reindeer),
        )
        else -> stringResource(R.string.yir_unlock_footer_hint)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = footerText,
            color = if (selectedPersona != null) colors.accentGreen else colors.textMuted,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(
            onClick = onDismiss,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, colors.cardBorder),
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(
                text = stringResource(if (selectedPersona != null) R.string.yir_unlock_done else R.string.yir_unlock_later),
                color = colors.textPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

private data class ConfettiPiece(
    val startLeft: Boolean,
    val vxNorm: Float,
    val vyNorm: Float,
    val widthDp: Float,
    val heightDp: Float,
    val startAngleDeg: Float,
    val spinDegPerSec: Float,
    val colorIdx: Int,
)

private data class SnowFlake(
    val xNorm: Float,
    val phaseSec: Float,
    val speedNorm: Float,
    val radiusDp: Float,
    val alpha: Float,
)

@Composable
private fun FestiveConfettiCanvas(
    palette: List<Color>,
    snowColor: Color,
    modifier: Modifier = Modifier,
) {
    val confetti = remember { buildConfettiPieces() }
    val snow = remember { buildSnowFlakes() }
    val elapsedSecState = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var firstNs = -1L
        while (true) {
            withFrameNanos { frameNs ->
                if (firstNs < 0L) firstNs = frameNs
                elapsedSecState.floatValue = ((frameNs - firstNs) / 1_000_000_000.0).toFloat()
            }
        }
    }

    Canvas(modifier = modifier) {
        val elapsedSec = elapsedSecState.floatValue
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        // Gentle falling snowflakes across the backdrop
        for (flake in snow) {
            val yFrac = ((elapsedSec * flake.speedNorm + flake.phaseSec) % 1.15f) - 0.08f
            val swayPx = sin((elapsedSec * 1.4f + flake.phaseSec * 6f).toDouble()).toFloat() * 14.dp.toPx()
            val xPx = flake.xNorm * w + swayPx
            val yPx = yFrac * h
            drawCircle(
                color = snowColor.copy(alpha = flake.alpha),
                radius = flake.radiusDp.dp.toPx(),
                center = Offset(xPx, yPx),
            )
        }

        // Side-cannon confetti burst over the first ~4.5 seconds
        if (elapsedSec <= CONFETTI_DURATION_SEC && palette.isNotEmpty()) {
            val t = elapsedSec
            val gravity = 0.62f * h
            val fadeAlpha = if (t < 3.0f) 1f else (1f - (t - 3.0f) / 1.5f).coerceIn(0f, 1f)
            for (piece in confetti) {
                val originX = if (piece.startLeft) w * 0.07f else w * 0.93f
                val originY = h * 0.88f
                val x = originX + piece.vxNorm * w * t
                val y = originY + piece.vyNorm * h * t + 0.5f * gravity * t * t
                if (y > h + 40f || x < -40f || x > w + 40f) continue
                val pw = piece.widthDp.dp.toPx()
                val ph = piece.heightDp.dp.toPx()
                val color = palette[piece.colorIdx % palette.size].copy(alpha = fadeAlpha)
                rotate(degrees = piece.startAngleDeg + piece.spinDegPerSec * t, pivot = Offset(x, y)) {
                    drawRect(
                        color = color,
                        topLeft = Offset(x - pw / 2f, y - ph / 2f),
                        size = Size(pw, ph),
                    )
                }
            }
        }
    }
}

private fun buildConfettiPieces(): List<ConfettiPiece> {
    val rng = Random(CELEBRATION_SEED)
    return List(CONFETTI_COUNT) { idx ->
        val left = idx % 2 == 0
        val angleRad = if (left) {
            (-0.32 - rng.nextDouble() * 0.82)
        } else {
            (-PI + 0.32 + rng.nextDouble() * 0.82)
        }
        val speed = 0.42f + rng.nextFloat() * 0.56f
        ConfettiPiece(
            startLeft = left,
            vxNorm = (cos(angleRad) * speed).toFloat(),
            vyNorm = (sin(angleRad) * speed - 0.34f).toFloat(),
            widthDp = 6f + rng.nextFloat() * 5f,
            heightDp = 3.5f + rng.nextFloat() * 3.5f,
            startAngleDeg = rng.nextFloat() * 360f,
            spinDegPerSec = (rng.nextFloat() - 0.5f) * 340f,
            colorIdx = idx,
        )
    }
}

private fun buildSnowFlakes(): List<SnowFlake> {
    val rng = Random(CELEBRATION_SEED + 7)
    return List(SNOWFLAKE_COUNT) {
        SnowFlake(
            xNorm = rng.nextFloat(),
            phaseSec = rng.nextFloat() * 1.15f,
            speedNorm = 0.08f + rng.nextFloat() * 0.10f,
            radiusDp = 2.2f + rng.nextFloat() * 2.8f,
            alpha = 0.45f + rng.nextFloat() * 0.40f,
        )
    }
}
