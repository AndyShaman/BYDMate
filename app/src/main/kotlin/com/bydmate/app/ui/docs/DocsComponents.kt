package com.bydmate.app.ui.docs

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.data.docs.DocLanguage
import com.bydmate.app.ui.components.BydBackButton
import com.bydmate.app.ui.components.BydSecondaryButton
import com.bydmate.app.ui.theme.BydColors

internal const val DOCS_TWO_PANE_MIN_WIDTH_DP = 720
internal val DOCS_READABLE_MAX_WIDTH = 760.dp
private const val WIDE_TABLE_COLUMN_THRESHOLD = 3
private val SCROLLABLE_TABLE_COL_WIDTH = 192.dp

@Composable
internal fun DocsTopBar(
    title: String,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    searchPlaceholder: String,
    docLanguage: DocLanguage,
    onSelectLanguage: (DocLanguage) -> Unit,
    onBack: () -> Unit,
    isWide: Boolean,
    colors: BydColors,
) {
    if (isWide) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BydBackButton(
                onClick = onBack,
                modifier = Modifier.size(56.dp),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.headlineLarge,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            DocsSearchField(
                query = searchQuery,
                onQueryChange = onSearchChange,
                placeholder = searchPlaceholder,
                colors = colors,
                modifier = Modifier
                    .widthIn(min = 220.dp, max = 340.dp)
                    .heightIn(min = 48.dp),
            )
            DocsLanguageToggle(
                selected = docLanguage,
                onSelect = onSelectLanguage,
                colors = colors,
            )
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BydBackButton(
                    onClick = onBack,
                    modifier = Modifier.size(56.dp),
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                DocsLanguageToggle(
                    selected = docLanguage,
                    onSelect = onSelectLanguage,
                    colors = colors,
                )
            }
            DocsSearchField(
                query = searchQuery,
                onQueryChange = onSearchChange,
                placeholder = searchPlaceholder,
                colors = colors,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            )
        }
    }
}

@Composable
private fun DocsSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    colors: BydColors,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = {
            Text(
                text = placeholder,
                color = colors.textMuted,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Outlined.Search,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(20.dp),
            )
        },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(
                    onClick = { onQueryChange("") },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.settings_search_clear),
                        tint = colors.textSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        } else {
            null
        },
        singleLine = true,
        shape = RoundedCornerShape(10.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = colors.textPrimary,
            unfocusedTextColor = colors.textPrimary,
            focusedBorderColor = colors.accentGreen,
            unfocusedBorderColor = colors.cardBorder,
            cursorColor = colors.accentGreen,
            focusedContainerColor = colors.cardSurface,
            unfocusedContainerColor = colors.cardSurface,
        ),
        modifier = modifier,
    )
}

@Composable
internal fun DocsLanguageToggle(
    selected: DocLanguage,
    onSelect: (DocLanguage) -> Unit,
    colors: BydColors,
    modifier: Modifier = Modifier,
) {
    val pillShape = RoundedCornerShape(99.dp)
    Surface(
        shape = pillShape,
        color = colors.cardSurface,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        Row(
            modifier = Modifier.padding(3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            DocLanguage.entries.forEach { lang ->
                val isSelected = lang == selected
                val bg = if (isSelected) colors.accentGreen else Color.Transparent
                val fg = if (isSelected) colors.onAccent else colors.textSecondary
                Box(
                    modifier = Modifier
                        .heightIn(min = 42.dp)
                        .widthIn(min = 48.dp)
                        .clip(pillShape)
                        .background(bg, pillShape)
                        .semantics {
                            role = Role.RadioButton
                            this.selected = isSelected
                        }
                        .clickable(role = Role.RadioButton) { onSelect(lang) }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = lang.name,
                        style = MaterialTheme.typography.labelLarge,
                        color = fg,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
internal fun DocsRichText(
    text: String,
    colors: BydColors,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    textColor: Color = colors.textPrimary,
    onAnchorClick: ((String) -> Unit)? = null,
) {
    val latestOnAnchorClick = rememberUpdatedState(onAnchorClick)
    val hasAnchorHandler = onAnchorClick != null
    val annotated = remember(text, colors, hasAnchorHandler) {
        buildAnnotatedString {
            val spans = DocsInlineSpanParser.parse(text)
            for (span in spans) {
                when (span) {
                    is DocsInlineSpan.Plain -> append(span.text)
                    is DocsInlineSpan.Bold -> {
                        withStyle(
                            SpanStyle(
                                fontWeight = FontWeight.SemiBold,
                                color = colors.textPrimary,
                            ),
                        ) {
                            append(span.text)
                        }
                    }
                    is DocsInlineSpan.Code -> {
                        withStyle(
                            SpanStyle(
                                fontFamily = FontFamily.Monospace,
                                color = colors.accentTeal,
                                background = colors.cardSurfaceElevated,
                            ),
                        ) {
                            append(" ${span.text} ")
                        }
                    }
                    is DocsInlineSpan.AnchorLink -> {
                        val linkStyle = SpanStyle(
                            color = colors.accentBlue,
                            fontWeight = FontWeight.Medium,
                            textDecoration = TextDecoration.Underline,
                        )
                        if (hasAnchorHandler) {
                            withLink(
                                LinkAnnotation.Clickable(
                                    tag = span.anchor,
                                    styles = TextLinkStyles(style = linkStyle),
                                    linkInteractionListener = {
                                        latestOnAnchorClick.value?.invoke(span.anchor)
                                    },
                                ),
                            ) {
                                append(span.label)
                            }
                        } else {
                            withStyle(linkStyle) {
                                append(span.label)
                            }
                        }
                    }
                }
            }
        }
    }
    Text(
        text = annotated,
        style = style,
        color = textColor,
        modifier = modifier,
    )
}

@Composable
internal fun DocsTableCard(
    headers: List<String>,
    rows: List<List<String>>,
    colors: BydColors,
    modifier: Modifier = Modifier,
    onAnchorClick: ((String) -> Unit)? = null,
) {
    val colCount = maxOf(headers.size, rows.maxOfOrNull { it.size } ?: 0)
    if (colCount == 0) return

    val useHorizontalScroll = colCount > WIDE_TABLE_COLUMN_THRESHOLD
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.cardSurface,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = modifier.fillMaxWidth(),
    ) {
        val contentModifier = if (useHorizontalScroll) {
            Modifier.horizontalScroll(rememberScrollState())
        } else {
            Modifier.fillMaxWidth()
        }
        Column(modifier = contentModifier) {
            if (headers.isNotEmpty()) {
                DocsTableRow(
                    cells = headers,
                    colCount = colCount,
                    isHeader = true,
                    useFixedWidth = useHorizontalScroll,
                    colors = colors,
                    onAnchorClick = onAnchorClick,
                )
                HorizontalDivider(color = colors.cardBorder)
            }
            rows.forEachIndexed { rowIndex, row ->
                DocsTableRow(
                    cells = row,
                    colCount = colCount,
                    isHeader = false,
                    useFixedWidth = useHorizontalScroll,
                    colors = colors,
                    onAnchorClick = onAnchorClick,
                )
                if (rowIndex < rows.lastIndex) {
                    HorizontalDivider(color = colors.divider)
                }
            }
        }
    }
}

@Composable
private fun DocsTableRow(
    cells: List<String>,
    colCount: Int,
    isHeader: Boolean,
    useFixedWidth: Boolean,
    colors: BydColors,
    onAnchorClick: ((String) -> Unit)?,
) {
    val rowBg = if (isHeader) colors.cardSurfaceElevated else Color.Transparent
    Row(
        modifier = Modifier
            .then(if (useFixedWidth) Modifier else Modifier.fillMaxWidth())
            .background(rowBg),
        verticalAlignment = Alignment.Top,
    ) {
        for (col in 0 until colCount) {
            val cellText = cells.getOrElse(col) { "" }
            val cellModifier = if (useFixedWidth) {
                Modifier
                    .width(SCROLLABLE_TABLE_COL_WIDTH)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            } else {
                Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            }
            if (isHeader) {
                Text(
                    text = cellText,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    modifier = cellModifier,
                )
            } else {
                DocsRichText(
                    text = cellText,
                    colors = colors,
                    style = MaterialTheme.typography.bodyMedium,
                    textColor = colors.textSecondary,
                    onAnchorClick = onAnchorClick,
                    modifier = cellModifier,
                )
            }
        }
    }
}

@Composable
internal fun DocsCodeBlockCard(
    language: String,
    code: String,
    colors: BydColors,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val copiedToast = stringResource(R.string.docs_copied_toast)
    val label = language.ifBlank { stringResource(R.string.docs_code_label) }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.cardSurface,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.cardSurfaceElevated)
                    .padding(start = 14.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = label,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .semantics(mergeDescendants = true) { role = Role.Button }
                        .clickable(role = Role.Button) {
                            clipboard.setText(AnnotatedString(code))
                            Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ContentCopy,
                        contentDescription = null,
                        tint = colors.accentGreen,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = stringResource(R.string.docs_copy_button),
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.accentGreen,
                        maxLines = 1,
                    )
                }
            }
            HorizontalDivider(color = colors.divider)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(14.dp),
            ) {
                Text(
                    text = code,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                    color = colors.textPrimary,
                )
            }
        }
    }
}

@Composable
internal fun DocsCalloutCard(
    text: String,
    colors: BydColors,
    modifier: Modifier = Modifier,
    onAnchorClick: ((String) -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.accentGreenBg,
        border = BorderStroke(1.dp, colors.accentGreenBorder),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .fillMaxHeight()
                    .background(colors.accentGreen),
            )
            DocsRichText(
                text = text,
                colors = colors,
                style = MaterialTheme.typography.bodyMedium,
                textColor = colors.textPrimary,
                onAnchorClick = onAnchorClick,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
internal fun DocsLoadingState(
    colors: BydColors,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(color = colors.accentGreen)
    }
}

@Composable
internal fun DocsMessageState(
    message: String,
    colors: BydColors,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.titleMedium,
            color = colors.textSecondary,
        )
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            BydSecondaryButton(
                text = actionLabel,
                onClick = onAction,
            )
        }
    }
}
