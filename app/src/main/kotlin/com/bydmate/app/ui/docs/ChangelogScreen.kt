package com.bydmate.app.ui.docs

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import com.bydmate.app.data.docs.ChangelogDoc
import com.bydmate.app.data.docs.ChangelogGroup
import com.bydmate.app.data.docs.ChangelogGroupKind
import com.bydmate.app.data.docs.ChangelogRelease
import com.bydmate.app.data.docs.InAppDocsParser
import com.bydmate.app.ui.components.BydSegmentedChip
import com.bydmate.app.ui.theme.BydColors
import com.bydmate.app.ui.theme.BydTheme
import kotlinx.coroutines.launch

private val CHANGELOG_RAIL_WIDTH = 240.dp

@Composable
fun ChangelogScreen(
    onBack: () -> Unit,
    onMarkSeen: () -> Unit = {},
    viewModel: InAppDocsViewModel = hiltViewModel(),
) {
    val colors = BydTheme.colors
    val docLanguage by viewModel.docLanguage.collectAsStateWithLifecycle()
    val uiState by viewModel.changelogState.collectAsStateWithLifecycle()
    val isWide = LocalConfiguration.current.screenWidthDp >= DOCS_TWO_PANE_MIN_WIDTH_DP

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedVersion by rememberSaveable { mutableStateOf<String?>(null) }
    var markedSeen by remember { mutableStateOf(false) }

    LaunchedEffect(uiState) {
        val ready = uiState as? DocsUiState.Ready
        if (!markedSeen && ready != null && ready.doc.releases.isNotEmpty()) {
            markedSeen = true
            onMarkSeen()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.ensureChangelogLoaded()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        DocsTopBar(
            title = stringResource(R.string.docs_changelog_title),
            searchQuery = searchQuery,
            onSearchChange = { searchQuery = it },
            searchPlaceholder = stringResource(R.string.docs_search_changelog_placeholder),
            docLanguage = docLanguage,
            onSelectLanguage = viewModel::setDocLanguage,
            onBack = onBack,
            isWide = isWide,
            colors = colors,
        )

        Spacer(modifier = Modifier.height(12.dp))

        when (val state = uiState) {
            DocsUiState.Loading -> DocsLoadingState(
                colors = colors,
                modifier = Modifier.weight(1f),
            )
            DocsUiState.Error -> DocsMessageState(
                message = stringResource(R.string.docs_load_error),
                actionLabel = stringResource(R.string.docs_retry_button),
                onAction = viewModel::retryChangelog,
                colors = colors,
                modifier = Modifier.weight(1f),
            )
            is DocsUiState.Ready -> ChangelogBody(
                doc = state.doc,
                searchQuery = searchQuery,
                selectedVersion = selectedVersion,
                onSelectVersion = { selectedVersion = it },
                isWide = isWide,
                colors = colors,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ChangelogBody(
    doc: ChangelogDoc,
    searchQuery: String,
    selectedVersion: String?,
    onSelectVersion: (String) -> Unit,
    isWide: Boolean,
    colors: BydColors,
    modifier: Modifier = Modifier,
) {
    val isSearching = searchQuery.isNotBlank()
    val filteredReleases = remember(doc, searchQuery) {
        InAppDocsParser.searchChangelog(doc, searchQuery)
    }
    val selectedRelease = remember(doc, selectedVersion) {
        doc.releases.firstOrNull { it.version == selectedVersion } ?: doc.releases.firstOrNull()
    }
    val detailListState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    if (isSearching) {
        ChangelogSearchView(
            matches = filteredReleases,
            isWide = isWide,
            detailListState = detailListState,
            onJumpToMatchIndex = { targetIndex ->
                scope.launch { detailListState.animateScrollToItem(targetIndex) }
            },
            colors = colors,
            modifier = modifier,
        )
        return
    }

    LaunchedEffect(selectedRelease?.version) {
        detailListState.scrollToItem(0)
    }

    if (isWide) {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ChangelogVersionRail(
                releases = doc.releases,
                selectedVersion = selectedRelease?.version,
                onSelect = { _, release -> onSelectVersion(release.version) },
                colors = colors,
                modifier = Modifier
                    .width(CHANGELOG_RAIL_WIDTH)
                    .fillMaxHeight(),
            )
            ChangelogReleaseDetailCard(
                release = selectedRelease,
                listState = detailListState,
                colors = colors,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            )
        }
    } else {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 2.dp),
            ) {
                itemsIndexed(
                    items = doc.releases,
                    key = { index, release -> "chip_${index}_${release.version}" },
                    contentType = { _, _ -> "version_chip" },
                ) { _, release ->
                    BydSegmentedChip(
                        label = formatVersionLabel(release.version),
                        selected = release.version == selectedRelease?.version,
                        onClick = { onSelectVersion(release.version) },
                    )
                }
            }
            ChangelogReleaseDetailCard(
                release = selectedRelease,
                listState = detailListState,
                colors = colors,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ChangelogSearchView(
    matches: List<ChangelogRelease>,
    isWide: Boolean,
    detailListState: LazyListState,
    onJumpToMatchIndex: (Int) -> Unit,
    colors: BydColors,
    modifier: Modifier = Modifier,
) {
    if (matches.isEmpty()) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
            modifier = modifier,
        ) {
            DocsMessageState(
                message = stringResource(R.string.docs_search_empty),
                colors = colors,
            )
        }
        return
    }

    val releaseStartItemIndices = remember(matches) {
        buildList(matches.size) {
            // Item 0 is the result count header.
            var cursor = 1
            for (release in matches) {
                add(cursor)
                cursor += 1 + release.groups.size
            }
        }
    }

    if (isWide) {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ChangelogVersionRail(
                releases = matches,
                selectedVersion = null,
                onSelect = { index, _ ->
                    val target = releaseStartItemIndices.getOrElse(index) { 0 }
                    onJumpToMatchIndex(target)
                },
                colors = colors,
                modifier = Modifier
                    .width(CHANGELOG_RAIL_WIDTH)
                    .fillMaxHeight(),
            )
            ChangelogSearchResultsCard(
                matches = matches,
                listState = detailListState,
                colors = colors,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            )
        }
    } else {
        ChangelogSearchResultsCard(
            matches = matches,
            listState = detailListState,
            colors = colors,
            modifier = modifier,
        )
    }
}

@Composable
private fun ChangelogVersionRail(
    releases: List<ChangelogRelease>,
    selectedVersion: String?,
    onSelect: (Int, ChangelogRelease) -> Unit,
    colors: BydColors,
    modifier: Modifier = Modifier,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        modifier = modifier,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item(key = "versions_header", contentType = "rail_header") {
                Text(
                    text = stringResource(R.string.docs_versions_header),
                    color = colors.textMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
            itemsIndexed(
                items = releases,
                key = { index, release -> "ver_${index}_${release.version}" },
                contentType = { _, _ -> "version_row" },
            ) { index, release ->
                val isSelected = selectedVersion != null && release.version == selectedVersion
                val bg = if (isSelected) colors.accentGreenBg else Color.Transparent
                val titleColor = if (isSelected) colors.accentGreen else colors.textPrimary
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(bg, RoundedCornerShape(10.dp))
                        .semantics(mergeDescendants = true) {
                            role = Role.Tab
                            selected = isSelected
                        }
                        .clickable(role = Role.Tab) { onSelect(index, release) }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = formatVersionLabel(release.version),
                        color = titleColor,
                        fontSize = 15.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (release.date.isNotBlank()) {
                        Text(
                            text = release.date,
                            color = colors.textMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChangelogReleaseDetailCard(
    release: ChangelogRelease?,
    listState: LazyListState,
    colors: BydColors,
    modifier: Modifier = Modifier,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        modifier = modifier,
    ) {
        if (release == null) {
            DocsMessageState(
                message = stringResource(R.string.docs_search_empty),
                colors = colors,
            )
            return@Card
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "rel_header_${release.version}", contentType = "release_header") {
                Box(modifier = Modifier.widthIn(max = DOCS_READABLE_MAX_WIDTH)) {
                    ReleaseHeaderRow(release = release, colors = colors)
                }
            }
            itemsIndexed(
                items = release.groups,
                key = { gIdx, group -> "grp_${release.version}_${gIdx}_${group.kind.name}" },
                contentType = { _, _ -> "release_group" },
            ) { _, group ->
                Box(modifier = Modifier.widthIn(max = DOCS_READABLE_MAX_WIDTH)) {
                    ChangelogGroupBlock(group = group, colors = colors)
                }
            }
        }
    }
}

@Composable
private fun ChangelogSearchResultsCard(
    matches: List<ChangelogRelease>,
    listState: LazyListState,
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
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "search_count", contentType = "search_header") {
                Text(
                    text = stringResource(R.string.docs_search_results_count, matches.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.textMuted,
                    modifier = Modifier.widthIn(max = DOCS_READABLE_MAX_WIDTH),
                )
            }
            matches.forEachIndexed { rIdx, release ->
                item(
                    key = "srel_hdr_${rIdx}_${release.version}",
                    contentType = "search_release_header",
                ) {
                    Column(
                        modifier = Modifier.widthIn(max = DOCS_READABLE_MAX_WIDTH),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (rIdx > 0) {
                            HorizontalDivider(
                                color = colors.divider,
                                modifier = Modifier.padding(bottom = 4.dp),
                            )
                        }
                        ReleaseHeaderRow(release = release, colors = colors)
                    }
                }
                itemsIndexed(
                    items = release.groups,
                    key = { gIdx, group -> "sgrp_${rIdx}_${release.version}_${gIdx}_${group.kind.name}" },
                    contentType = { _, _ -> "release_group" },
                ) { _, group ->
                    Box(modifier = Modifier.widthIn(max = DOCS_READABLE_MAX_WIDTH)) {
                        ChangelogGroupBlock(group = group, colors = colors)
                    }
                }
            }
        }
    }
}

@Composable
private fun ReleaseHeaderRow(
    release: ChangelogRelease,
    colors: BydColors,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = formatVersionLabel(release.version),
            style = MaterialTheme.typography.headlineLarge,
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (release.date.isNotBlank()) {
            Text(
                text = release.date,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ChangelogGroupBlock(
    group: ChangelogGroup,
    colors: BydColors,
) {
    val dotColor = when (group.kind) {
        ChangelogGroupKind.ADDED -> colors.accentGreen
        ChangelogGroupKind.CHANGED -> colors.accentBlue
        ChangelogGroupKind.FIXED -> colors.accentOrange
        ChangelogGroupKind.OTHER -> colors.textMuted
    }
    val groupTitle = group.title.ifBlank { stringResource(R.string.docs_group_other) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = groupTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            group.items.forEach { itemText ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = "•",
                        style = MaterialTheme.typography.bodyLarge,
                        color = dotColor,
                        fontWeight = FontWeight.Bold,
                    )
                    DocsRichText(
                        text = itemText,
                        colors = colors,
                        style = MaterialTheme.typography.bodyLarge,
                        textColor = colors.textSecondary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private fun formatVersionLabel(version: String): String {
    val trimmed = version.trim()
    if (trimmed.isEmpty()) return trimmed
    return if (trimmed.first().isDigit()) "v$trimmed" else trimmed
}
