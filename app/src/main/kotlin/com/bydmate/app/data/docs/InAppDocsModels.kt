package com.bydmate.app.data.docs

import java.util.Locale

enum class ChangelogGroupKind {
    ADDED,
    CHANGED,
    FIXED,
    OTHER;

    companion object {
        fun fromWire(value: String?): ChangelogGroupKind =
            when (value?.trim()?.lowercase(Locale.ROOT)) {
                "added" -> ADDED
                "changed" -> CHANGED
                "fixed" -> FIXED
                else -> OTHER
            }
    }
}

data class ChangelogGroup(
    val kind: ChangelogGroupKind,
    val title: String,
    val items: List<String>,
)

data class ChangelogRelease(
    val version: String,
    val date: String,
    val groups: List<ChangelogGroup>,
)

data class ChangelogDoc(
    val lang: DocLanguage,
    val releases: List<ChangelogRelease>,
) {
    companion object {
        fun empty(lang: DocLanguage): ChangelogDoc = ChangelogDoc(lang = lang, releases = emptyList())
    }
}

data class GuideQuickChip(
    val label: String,
    val anchor: String,
)

sealed interface GuideBlock {
    data class Heading(val level: Int, val id: String, val text: String) : GuideBlock
    data class Paragraph(val text: String) : GuideBlock
    data class BulletList(val ordered: Boolean, val items: List<String>) : GuideBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : GuideBlock
    data class CodeBlock(val language: String, val code: String) : GuideBlock
    data class Callout(val text: String) : GuideBlock
}

data class GuideSection(
    val id: String,
    val title: String,
    val destinationId: String?,
    val blocks: List<GuideBlock>,
    val subAnchors: List<String>,
    val searchText: String,
)

data class GuideDoc(
    val lang: DocLanguage,
    val title: String,
    val subtitle: String,
    val quickChips: List<GuideQuickChip>,
    val sections: List<GuideSection>,
) {
    companion object {
        fun empty(lang: DocLanguage): GuideDoc = GuideDoc(
            lang = lang,
            title = "",
            subtitle = "",
            quickChips = emptyList(),
            sections = emptyList(),
        )
    }
}

data class GuideSearchHit(
    val sectionId: String,
    val sectionTitle: String,
    val snippet: String,
    val score: Int,
    val destinationId: String? = null,
)
