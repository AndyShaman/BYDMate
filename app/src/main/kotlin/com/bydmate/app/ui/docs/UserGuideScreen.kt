package com.bydmate.app.ui.docs

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.data.docs.GuideBlock
import com.bydmate.app.data.docs.GuideDoc
import com.bydmate.app.data.docs.GuideQuickChip
import com.bydmate.app.data.docs.GuideSearchHit
import com.bydmate.app.data.docs.GuideSection
import com.bydmate.app.data.docs.InAppDocsParser
import com.bydmate.app.ui.components.BydSecondaryButton
import com.bydmate.app.ui.components.BydSegmentedChip
import com.bydmate.app.ui.theme.BydColors
import com.bydmate.app.ui.theme.BydTheme
import kotlinx.coroutines.launch

private val GUIDE_TOC_WIDTH = 260.dp
private const val GUIDE_SEARCH_LIMIT = 12

@Composable
fun UserGuideScreen(
    onBack: () -> Unit,
    onNavigateTarget: (DocsNavigationTarget) -> Unit,
    viewModel: InAppDocsViewModel = hiltViewModel(),
) {
    val colors = BydTheme.colors
    val docLanguage by viewModel.docLanguage.collectAsStateWithLifecycle()
    val uiState by viewModel.guideState.collectAsStateWithLifecycle()
    val isWide = LocalConfiguration.current.screenWidthDp >= DOCS_TWO_PANE_MIN_WIDTH_DP

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedSectionId by rememberSaveable { mutableStateOf<String?>(null) }
    var lastDestinationId by rememberSaveable { mutableStateOf<String?>(null) }
    var lastSectionIndex by rememberSaveable { mutableIntStateOf(0) }
    var narrowDetailOpen by rememberSaveable { mutableStateOf(false) }
    var pendingSubAnchor by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        viewModel.ensureGuideLoaded()
    }

    val handleBack: () -> Unit = {
        if (!isWide && narrowDetailOpen && searchQuery.isBlank()) {
            narrowDetailOpen = false
        } else {
            onBack()
        }
    }

    BackHandler(enabled = !isWide && narrowDetailOpen && searchQuery.isBlank()) {
        narrowDetailOpen = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        DocsTopBar(
            title = stringResource(R.string.docs_guide_title),
            searchQuery = searchQuery,
            onSearchChange = { searchQuery = it },
            searchPlaceholder = stringResource(R.string.docs_search_guide_placeholder),
            docLanguage = docLanguage,
            onSelectLanguage = viewModel::setDocLanguage,
            onBack = handleBack,
            isWide = isWide,
            colors = colors,
        )

        Spacer(modifier = Modifier.height(10.dp))

        when (val state = uiState) {
            DocsUiState.Loading -> DocsLoadingState(
                colors = colors,
                modifier = Modifier.weight(1f),
            )
            DocsUiState.Error -> DocsMessageState(
                message = stringResource(R.string.docs_load_error),
                actionLabel = stringResource(R.string.docs_retry_button),
                onAction = viewModel::retryGuide,
                colors = colors,
                modifier = Modifier.weight(1f),
            )
            is DocsUiState.Ready -> UserGuideBody(
                doc = state.doc,
                searchQuery = searchQuery,
                selectedSectionId = selectedSectionId,
                lastDestinationId = lastDestinationId,
                lastSectionIndex = lastSectionIndex,
                pendingSubAnchor = pendingSubAnchor,
                narrowDetailOpen = narrowDetailOpen,
                isWide = isWide,
                colors = colors,
                onSelectSection = { section, subAnchor ->
                    selectedSectionId = section.id
                    lastDestinationId = section.destinationId
                    val idx = state.doc.sections.indexOf(section)
                    if (idx >= 0) lastSectionIndex = idx
                    searchQuery = ""
                    narrowDetailOpen = true
                    pendingSubAnchor = subAnchor
                },
                onConsumeSubAnchor = { pendingSubAnchor = null },
                onNavigateTarget = onNavigateTarget,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun UserGuideBody(
    doc: GuideDoc,
    searchQuery: String,
    selectedSectionId: String?,
    lastDestinationId: String?,
    lastSectionIndex: Int,
    pendingSubAnchor: String?,
    narrowDetailOpen: Boolean,
    isWide: Boolean,
    colors: BydColors,
    onSelectSection: (GuideSection, String?) -> Unit,
    onConsumeSubAnchor: () -> Unit,
    onNavigateTarget: (DocsNavigationTarget) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeSection = remember(doc, selectedSectionId, lastDestinationId, lastSectionIndex) {
        doc.sections.firstOrNull { it.id == selectedSectionId }
            ?: lastDestinationId?.let { dest -> doc.sections.firstOrNull { it.destinationId == dest } }
            ?: doc.sections.getOrNull(lastSectionIndex)
            ?: doc.sections.firstOrNull()
    }

    val tocListState = rememberLazyListState()
    val detailListState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    val jumpToSection: (GuideSection, String?) -> Unit = { section, subAnchor ->
        val sameSectionTop = section.id == activeSection?.id && subAnchor == null
        onSelectSection(section, subAnchor)
        val tocIdx = doc.sections.indexOf(section)
        if (tocIdx >= 0) {
            scope.launch { tocListState.animateScrollToItem(tocIdx) }
        }
        if (sameSectionTop) {
            scope.launch { detailListState.animateScrollToItem(0) }
        }
    }

    val jumpToAnchor: (String) -> Unit = { anchor ->
        val resolved = InAppDocsParser.findSectionByAnchor(doc, anchor)
        if (resolved != null) {
            val normalized = anchor.trim().removePrefix("#")
            val subAnchor = normalized.takeUnless { it.equals(resolved.id, ignoreCase = true) }
            jumpToSection(resolved, subAnchor)
        }
    }

    LaunchedEffect(activeSection?.id, pendingSubAnchor) {
        val section = activeSection ?: return@LaunchedEffect
        val targetBlockIndex = if (!pendingSubAnchor.isNullOrBlank()) {
            section.blocks.indexOfFirst { block ->
                block is GuideBlock.Heading && block.id.equals(pendingSubAnchor, ignoreCase = true)
            }
        } else {
            -1
        }
        if (targetBlockIndex >= 0) {
            // Item 0 is the section header.
            detailListState.scrollToItem(targetBlockIndex + 1)
        } else {
            detailListState.scrollToItem(0)
        }
        if (pendingSubAnchor != null) {
            onConsumeSubAnchor()
        }
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (doc.quickChips.isNotEmpty()) {
            GuideQuickChipsRow(
                chips = doc.quickChips,
                doc = doc,
                activeSectionId = if (searchQuery.isBlank()) activeSection?.id else null,
                onClickChip = { chip -> jumpToAnchor(chip.anchor) },
            )
        }

        if (searchQuery.isNotBlank()) {
            val hits = remember(doc, searchQuery) {
                InAppDocsParser.searchGuide(doc, searchQuery, limit = GUIDE_SEARCH_LIMIT)
            }
            GuideSearchResultsCard(
                hits = hits,
                onPickHit = { hit ->
                    val target = doc.sections.firstOrNull { it.id == hit.sectionId }
                    if (target != null) {
                        jumpToSection(target, null)
                    }
                },
                colors = colors,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        } else if (isWide) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                GuideTocCard(
                    sections = doc.sections,
                    activeSectionId = activeSection?.id,
                    listState = tocListState,
                    onSelect = { section -> jumpToSection(section, null) },
                    colors = colors,
                    modifier = Modifier
                        .width(GUIDE_TOC_WIDTH)
                        .fillMaxHeight(),
                )
                GuideSectionDetailCard(
                    section = activeSection,
                    listState = detailListState,
                    onAnchorClick = jumpToAnchor,
                    onNavigateTarget = onNavigateTarget,
                    colors = colors,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }
        } else if (!narrowDetailOpen) {
            GuideTocCard(
                sections = doc.sections,
                activeSectionId = activeSection?.id,
                listState = tocListState,
                onSelect = { section -> jumpToSection(section, null) },
                colors = colors,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        } else {
            GuideSectionDetailCard(
                section = activeSection,
                listState = detailListState,
                onAnchorClick = jumpToAnchor,
                onNavigateTarget = onNavigateTarget,
                colors = colors,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun GuideQuickChipsRow(
    chips: List<GuideQuickChip>,
    doc: GuideDoc,
    activeSectionId: String?,
    onClickChip: (GuideQuickChip) -> Unit,
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 2.dp),
    ) {
        itemsIndexed(
            items = chips,
            key = { index, chip -> "qchip_${index}_${chip.anchor}" },
            contentType = { _, _ -> "quick_chip" },
        ) { _, chip ->
            val resolvedId = remember(doc, chip.anchor) {
                InAppDocsParser.findSectionByAnchor(doc, chip.anchor)?.id
            }
            BydSegmentedChip(
                label = chip.label,
                selected = activeSectionId != null && resolvedId == activeSectionId,
                onClick = { onClickChip(chip) },
            )
        }
    }
}

@Composable
private fun GuideTocCard(
    sections: List<GuideSection>,
    activeSectionId: String?,
    listState: LazyListState,
    onSelect: (GuideSection) -> Unit,
    colors: BydColors,
    modifier: Modifier = Modifier,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        modifier = modifier,
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item(key = "toc_header", contentType = "toc_header") {
                Text(
                    text = stringResource(R.string.docs_toc_header),
                    color = colors.textMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
            itemsIndexed(
                items = sections,
                key = { index, section -> "toc_${index}_${section.id}" },
                contentType = { _, _ -> "toc_item" },
            ) { _, section ->
                val isSelected = section.id == activeSectionId
                val bg = if (isSelected) colors.accentGreenBg else Color.Transparent
                val fg = if (isSelected) colors.accentGreen else colors.textSecondary
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(bg, RoundedCornerShape(10.dp))
                        .semantics(mergeDescendants = true) {
                            role = Role.Tab
                            selected = isSelected
                        }
                        .clickable(role = Role.Tab) { onSelect(section) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = section.title,
                        color = fg,
                        fontSize = 14.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun GuideSearchResultsCard(
    hits: List<GuideSearchHit>,
    onPickHit: (GuideSearchHit) -> Unit,
    colors: BydColors,
    modifier: Modifier = Modifier,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        modifier = modifier,
    ) {
        if (hits.isEmpty()) {
            DocsMessageState(
                message = stringResource(R.string.docs_search_empty),
                colors = colors,
            )
            return@Card
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "guide_search_count", contentType = "search_header") {
                Text(
                    text = stringResource(R.string.docs_search_results_count, hits.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.textMuted,
                    modifier = Modifier.widthIn(max = DOCS_READABLE_MAX_WIDTH),
                )
            }
            itemsIndexed(
                items = hits,
                key = { index, hit -> "hit_${index}_${hit.sectionId}" },
                contentType = { _, _ -> "search_hit" },
            ) { _, hit ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.cardSurfaceElevated,
                    border = BorderStroke(1.dp, colors.cardBorder),
                    modifier = Modifier
                        .widthIn(max = DOCS_READABLE_MAX_WIDTH)
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .semantics(mergeDescendants = true) { role = Role.Button }
                        .clickable(role = Role.Button) { onPickHit(hit) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = hit.sectionTitle,
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.textPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (hit.snippet.isNotBlank()) {
                                Text(
                                    text = hit.snippet,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.textSecondary,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = null,
                            tint = colors.textSecondary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideSectionDetailCard(
    section: GuideSection?,
    listState: LazyListState,
    onAnchorClick: (String) -> Unit,
    onNavigateTarget: (DocsNavigationTarget) -> Unit,
    colors: BydColors,
    modifier: Modifier = Modifier,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        modifier = modifier,
    ) {
        if (section == null) {
            DocsMessageState(
                message = stringResource(R.string.docs_search_empty),
                colors = colors,
            )
            return@Card
        }

        val target = remember(section.destinationId) {
            DocsDestinationMapper.resolve(section.destinationId)
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "sec_hdr_${section.id}", contentType = "section_header") {
                Column(
                    modifier = Modifier
                        .widthIn(max = DOCS_READABLE_MAX_WIDTH)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = section.title,
                        style = MaterialTheme.typography.headlineLarge,
                        color = colors.textPrimary,
                    )
                    if (target != null) {
                        BydSecondaryButton(
                            text = actionLabelForTarget(target),
                            icon = Icons.AutoMirrored.Outlined.OpenInNew,
                            onClick = { onNavigateTarget(target) },
                        )
                    }
                }
            }

            itemsIndexed(
                items = section.blocks,
                key = { index, _ -> "blk_${section.id}_$index" },
                contentType = { _, block -> block.contentTypeKey() },
            ) { _, block ->
                Box(
                    modifier = Modifier
                        .widthIn(max = DOCS_READABLE_MAX_WIDTH)
                        .fillMaxWidth(),
                ) {
                    GuideBlockView(
                        block = block,
                        colors = colors,
                        onAnchorClick = onAnchorClick,
                    )
                }
            }
        }
    }
}

@Composable
private fun GuideBlockView(
    block: GuideBlock,
    colors: BydColors,
    onAnchorClick: (String) -> Unit,
) {
    when (block) {
        is GuideBlock.Heading -> {
            val fontSize = if (block.level <= 3) 17.sp else 15.sp
            Text(
                text = block.text,
                color = colors.textPrimary,
                fontSize = fontSize,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 23.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        is GuideBlock.Paragraph -> {
            DocsRichText(
                text = block.text,
                colors = colors,
                style = MaterialTheme.typography.bodyLarge,
                textColor = colors.textSecondary,
                onAnchorClick = onAnchorClick,
            )
        }
        is GuideBlock.BulletList -> {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                block.items.forEachIndexed { idx, itemText ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = if (block.ordered) "${idx + 1}." else "•",
                            style = MaterialTheme.typography.bodyLarge,
                            color = colors.accentGreen,
                            fontWeight = FontWeight.SemiBold,
                        )
                        DocsRichText(
                            text = itemText,
                            colors = colors,
                            style = MaterialTheme.typography.bodyLarge,
                            textColor = colors.textSecondary,
                            onAnchorClick = onAnchorClick,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
        is GuideBlock.Table -> {
            DocsTableCard(
                headers = block.headers,
                rows = block.rows,
                colors = colors,
                onAnchorClick = onAnchorClick,
            )
        }
        is GuideBlock.CodeBlock -> {
            DocsCodeBlockCard(
                language = block.language,
                code = block.code,
                colors = colors,
            )
        }
        is GuideBlock.Callout -> {
            DocsCalloutCard(
                text = block.text,
                colors = colors,
                onAnchorClick = onAnchorClick,
            )
        }
    }
}

@Composable
private fun actionLabelForTarget(target: DocsNavigationTarget): String = when (target) {
    is DocsNavigationTarget.OpenSettings -> stringResource(R.string.docs_action_open_settings)
    is DocsNavigationTarget.OpenTab -> stringResource(R.string.docs_action_open_screen)
    DocsNavigationTarget.OpenTariffPeriods -> stringResource(R.string.docs_action_open_tariffs)
    DocsNavigationTarget.OpenDonate -> stringResource(R.string.docs_action_open_donate)
}

private fun GuideBlock.contentTypeKey(): String = when (this) {
    is GuideBlock.Heading -> "heading"
    is GuideBlock.Paragraph -> "paragraph"
    is GuideBlock.BulletList -> "list"
    is GuideBlock.Table -> "table"
    is GuideBlock.CodeBlock -> "code"
    is GuideBlock.Callout -> "callout"
}
