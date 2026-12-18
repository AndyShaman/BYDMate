@file:Suppress("TooManyFunctions") // Design System v5 base component library (11 composable primitives)

package com.bydmate.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bydmate.app.R
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ScaledDialogContent

private val TouchTargetMin = 48.dp
private val PrimaryCtaHeight = 52.dp
private val CloseHitbox = 56.dp
private val CloseCircle = 48.dp
private val IconSize = 24.dp
private val RadiusCard = 12.dp
private val RadiusField = 10.dp
private val RadiusPill = 99.dp
private const val LARGE_FONT_SCALE = 1.25f

/**
 * Standard top-left modal close button: 56 dp touch hitbox around a 48 dp circle.
 */
@Composable
fun BydCloseButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String = stringResource(R.string.trip_detail_close),
) {
    val colors = BydTheme.colors
    Box(
        modifier = modifier
            .size(CloseHitbox)
            .clip(CircleShape)
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(CloseCircle)
                .background(colors.cardSurfaceElevated, CircleShape)
                .border(1.dp, colors.cardBorder, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = null,
                tint = colors.textPrimary,
                modifier = Modifier.size(IconSize),
            )
        }
    }
}

/**
 * Standard top-left back button (>= 48 dp touch target) for nested screens.
 */
@Composable
fun BydBackButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    contentDescription: String = label ?: stringResource(R.string.welcome_back_button),
) {
    val colors = BydTheme.colors
    if (label.isNullOrBlank()) {
        Box(
            modifier = modifier
                .size(TouchTargetMin)
                .clip(CircleShape)
                .background(colors.cardSurfaceElevated, CircleShape)
                .border(1.dp, colors.cardBorder, CircleShape)
                .semantics {
                    role = Role.Button
                    this.contentDescription = contentDescription
                }
                .clickable(role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                contentDescription = null,
                tint = colors.textPrimary,
                modifier = Modifier.size(IconSize),
            )
        }
    } else {
        Row(
            modifier = modifier
                .heightIn(min = TouchTargetMin)
                .widthIn(min = TouchTargetMin)
                .clip(RoundedCornerShape(RadiusField))
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    this.contentDescription = contentDescription
                }
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(IconSize),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Standard modal header with [BydCloseButton] anchored on the left, title/subtitle, and optional trailing actions.
 */
@Composable
fun BydModalHeader(
    title: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    closeContentDescription: String = stringResource(R.string.trip_detail_close),
    subtitleColor: Color = BydTheme.colors.textSecondary,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = BydTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = CloseHitbox),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BydCloseButton(
            onClick = onClose,
            contentDescription = closeContentDescription,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = subtitleColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            trailing()
        }
    }
}

/**
 * Primary CTA button (52 dp minimum height) using contrast-verified accent/danger ink tokens.
 */
@Composable
fun BydPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    destructive: Boolean = false,
) {
    val colors = BydTheme.colors
    val container = if (destructive) colors.socRed else colors.accentGreen
    val content = if (destructive) colors.onDanger else colors.onAccent
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(RadiusCard),
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = container.copy(alpha = 0.35f),
            disabledContentColor = content.copy(alpha = 0.65f),
        ),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        modifier = modifier
            .heightIn(min = PrimaryCtaHeight)
            .semantics { role = Role.Button },
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier
                    .padding(end = 8.dp)
                    .size(IconSize),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Secondary outlined button (>= 48 dp minimum height) on elevated surface.
 */
@Composable
fun BydSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val colors = BydTheme.colors
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(RadiusCard),
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.cardSurfaceElevated,
            contentColor = colors.textPrimary,
            disabledContainerColor = colors.cardSurfaceElevated.copy(alpha = 0.5f),
            disabledContentColor = colors.textMuted,
        ),
        border = BorderStroke(1.dp, colors.cardBorder),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        modifier = modifier
            .heightIn(min = TouchTargetMin)
            .semantics { role = Role.Button },
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier
                    .padding(end = 8.dp)
                    .size(IconSize),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Single-select pill chip (>= 48 dp height) with WCAG-verified [BydColors.onAccent] contrast when selected.
 */
@Composable
fun BydSegmentedChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(RadiusPill)
    val bg = if (selected) colors.accentGreen else colors.cardSurfaceElevated
    val fg = if (selected) colors.onAccent else colors.textSecondary
    val borderColor = if (selected) colors.accentGreen else colors.cardBorder

    Surface(
        shape = shape,
        color = bg,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .heightIn(min = TouchTargetMin)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(shape)
            .semantics(mergeDescendants = true) {
                role = Role.RadioButton
                this.selected = selected
            }
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(IconSize),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = fg,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Theme-aware dropdown selector modeled on CurrencyPicker, matching field width and in-app font scale.
 */
@Composable
fun <T> BydDropdownField(
    selectedLabel: String,
    options: List<T>,
    optionLabel: (T) -> String,
    isSelected: (T) -> Boolean,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    enabled: Boolean = true,
) {
    val colors = BydTheme.colors
    var expanded by remember { mutableStateOf(false) }
    var fieldWidthPx by remember { mutableIntStateOf(0) }
    val fieldWidth = with(LocalDensity.current) { fieldWidthPx.toDp() }
    val shape = RoundedCornerShape(RadiusField)
    val accessibilityLabel = if (label.isNullOrBlank()) selectedLabel else "$label: $selectedLabel"

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!label.isNullOrBlank()) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { fieldWidthPx = it.width }
                    .heightIn(min = TouchTargetMin)
                    .alpha(if (enabled) 1f else 0.45f)
                    .clip(shape)
                    .background(colors.cardSurface)
                    .border(1.dp, if (expanded) colors.accentGreen else colors.cardBorder, shape)
                    .semantics(mergeDescendants = true) {
                        role = Role.DropdownList
                        contentDescription = accessibilityLabel
                    }
                    .clickable(enabled = enabled, role = Role.DropdownList) { expanded = true }
                    .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = selectedLabel,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = Icons.Outlined.KeyboardArrowDown,
                    contentDescription = null,
                    tint = colors.textSecondary,
                    modifier = Modifier.size(IconSize),
                )
            }

            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                containerColor = colors.cardSurfaceElevated,
                modifier = Modifier
                    .heightIn(max = 330.dp)
                    .widthIn(min = fieldWidth),
            ) {
                ScaledDialogContent {
                    options.forEach { item ->
                        val selectedItem = isSelected(item)
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = optionLabel(item),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (selectedItem) colors.accentGreen else colors.textPrimary,
                                    fontWeight = if (selectedItem) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            onClick = {
                                expanded = false
                                onSelect(item)
                            },
                            modifier = Modifier
                                .heightIn(min = TouchTargetMin)
                                .background(if (selectedItem) colors.accentGreenBg else Color.Transparent),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Full-width back header row (>= 48 dp height) for nested settings subpages.
 */
@Composable
fun SectionBackRow(
    parentTitle: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = TouchTargetMin)
            .clip(RoundedCornerShape(RadiusField))
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = parentTitle
            }
            .clickable(role = Role.Button, onClick = onBack)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.size(IconSize),
        )
        Text(
            text = parentTitle,
            style = MaterialTheme.typography.titleMedium,
            color = colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Clickable summary tile for settings overview grids (e.g., Assistant, Screens & Widget, Data & Services).
 */
@Composable
fun SummaryTile(
    label: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    secondLine: String? = null,
    actionLabel: String? = null,
    icon: ImageVector? = null,
    accentValue: Boolean = false,
) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(RadiusCard)
    Surface(
        shape = shape,
        color = colors.cardSurfaceElevated,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = modifier
            .heightIn(min = 112.dp)
            .clip(shape)
            .semantics(mergeDescendants = true) { role = Role.Button }
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = colors.textSecondary,
                        modifier = Modifier.size(IconSize),
                    )
                }
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                color = if (accentValue) colors.accentGreen else colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!secondLine.isNullOrBlank()) {
                Text(
                    text = secondLine,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.weight(1f, fill = true))
            if (!actionLabel.isNullOrBlank()) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.accentGreen,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

/**
 * Full-width navigation row (>= 56 dp height) leading to an "Additional / More" settings subpage.
 */
@Composable
fun SectionMoreRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector = Icons.Outlined.Tune,
) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(RadiusCard)
    Surface(
        shape = shape,
        color = colors.cardSurfaceElevated,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(shape)
            .semantics(mergeDescendants = true) { role = Role.Button }
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(IconSize),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.textMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(IconSize),
            )
        }
    }
}

/** Item model for [OptionCardGrid]. */
@Immutable
data class OptionCardItem(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val icon: ImageVector? = null,
    val badge: String? = null,
)

/**
 * Adaptive single-select grid of cards that automatically reduces columns at large font scale (>= 1.25x).
 * Uses plain Column/Row for small bounded option sets without nested Lazy layouts.
 */
@Composable
fun OptionCardGrid(
    items: List<OptionCardItem>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    columns: Int = 3,
    largeFontColumns: Int = 2,
    spacing: Dp = 10.dp,
) {
    val colors = BydTheme.colors
    val isLargeFont = LocalDensity.current.fontScale >= LARGE_FONT_SCALE
    val colCount = (if (isLargeFont) largeFontColumns else columns).coerceAtLeast(1)
    val rows = items.chunked(colCount)
    val shape = RoundedCornerShape(RadiusCard)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(spacing),
    ) {
        rows.forEach { rowItems ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(spacing),
            ) {
                rowItems.forEach { item ->
                    val isSelected = item.id == selectedId
                    val bg = if (isSelected) colors.accentGreenBg else colors.cardSurfaceElevated
                    val border = if (isSelected) colors.accentGreenBorder else colors.cardBorder
                    val borderWidth = if (isSelected) 1.5.dp else 1.dp

                    Surface(
                        shape = shape,
                        color = bg,
                        border = BorderStroke(borderWidth, border),
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .heightIn(min = 56.dp)
                            .clip(shape)
                            .semantics(mergeDescendants = true) {
                                role = Role.RadioButton
                                selected = isSelected
                            }
                            .clickable(role = Role.RadioButton) { onSelect(item.id) },
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (item.icon != null) {
                                    Icon(
                                        imageVector = item.icon,
                                        contentDescription = null,
                                        tint = if (isSelected) colors.accentGreen else colors.textSecondary,
                                        modifier = Modifier.size(IconSize),
                                    )
                                }
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (isSelected) colors.accentGreen else colors.textPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (!item.badge.isNullOrBlank()) {
                                    Text(
                                        text = item.badge,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isSelected) colors.accentGreen else colors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .border(
                                                1.dp,
                                                if (isSelected) colors.accentGreenBorder else colors.cardBorder,
                                                RoundedCornerShape(RadiusPill),
                                            )
                                            .padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            if (!item.subtitle.isNullOrBlank()) {
                                Text(
                                    text = item.subtitle,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.textSecondary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                repeat(colCount - rowItems.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
