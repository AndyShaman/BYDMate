package com.bydmate.app.data.docs

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Pure JSON parser and search helpers for bundled changelog and user guide docs. */
object InAppDocsParser {

    private val WHITESPACE_REGEX = Regex("""\s+""")

    fun parseChangelog(json: String): ChangelogDoc {
        val root = JSONObject(json)
        val lang = DocLanguage.fromCode(root.optString("lang", "ru"))
        val releasesArray = root.optJSONArray("releases") ?: JSONArray()
        val releases = buildList(releasesArray.length()) {
            for (i in 0 until releasesArray.length()) {
                val relObj = releasesArray.optJSONObject(i) ?: continue
                val groupsArray = relObj.optJSONArray("groups") ?: JSONArray()
                val groups = buildList(groupsArray.length()) {
                    for (g in 0 until groupsArray.length()) {
                        val grpObj = groupsArray.optJSONObject(g) ?: continue
                        add(
                            ChangelogGroup(
                                kind = ChangelogGroupKind.fromWire(grpObj.optString("kind", "other")),
                                title = grpObj.optString("title", ""),
                                items = jsonArrayToStrings(grpObj.optJSONArray("items")),
                            ),
                        )
                    }
                }
                add(
                    ChangelogRelease(
                        version = relObj.optString("version", ""),
                        date = relObj.optString("date", ""),
                        groups = groups,
                    ),
                )
            }
        }
        return ChangelogDoc(lang = lang, releases = releases)
    }

    fun parseGuide(json: String): GuideDoc {
        val root = JSONObject(json)
        val lang = DocLanguage.fromCode(root.optString("lang", "ru"))
        val title = root.optString("title", "")
        val subtitle = root.optString("subtitle", "")

        val chipsArray = root.optJSONArray("quickChips") ?: JSONArray()
        val quickChips = buildList(chipsArray.length()) {
            for (i in 0 until chipsArray.length()) {
                val chipObj = chipsArray.optJSONObject(i) ?: continue
                val label = chipObj.optString("label", "")
                val anchor = chipObj.optString("anchor", "")
                if (label.isNotEmpty() && anchor.isNotEmpty()) {
                    add(GuideQuickChip(label = label, anchor = anchor))
                }
            }
        }

        val sectionsArray = root.optJSONArray("sections") ?: JSONArray()
        val sections = buildList(sectionsArray.length()) {
            for (i in 0 until sectionsArray.length()) {
                val secObj = sectionsArray.optJSONObject(i) ?: continue
                add(parseGuideSection(secObj))
            }
        }

        return GuideDoc(
            lang = lang,
            title = title,
            subtitle = subtitle,
            quickChips = quickChips,
            sections = sections,
        )
    }

    fun findSectionByAnchor(doc: GuideDoc, anchor: String): GuideSection? {
        val normalized = anchor.trim().removePrefix("#").lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return null
        return doc.sections.firstOrNull { it.id.equals(normalized, ignoreCase = true) }
            ?: doc.sections.firstOrNull { section ->
                section.subAnchors.any { it.equals(normalized, ignoreCase = true) }
            }
    }

    fun searchChangelog(doc: ChangelogDoc, query: String): List<ChangelogRelease> {
        val tokens = query.trim().lowercase(Locale.ROOT).split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return doc.releases

        return doc.releases.mapNotNull { release ->
            val headerHaystack = "${release.version} ${release.date}".lowercase(Locale.ROOT)
            if (tokens.all { headerHaystack.contains(it) }) {
                return@mapNotNull release
            }

            val filteredGroups = release.groups.mapNotNull { group ->
                val matchingItems = group.items.filter { item ->
                    val haystack = "${release.version} ${group.title} $item".lowercase(Locale.ROOT)
                    tokens.all { haystack.contains(it) }
                }
                if (matchingItems.isEmpty()) null else group.copy(items = matchingItems)
            }
            if (filteredGroups.isNotEmpty()) {
                return@mapNotNull release.copy(groups = filteredGroups)
            }

            // Fallback: tokens spread across multiple items within the same release.
            val wholeRelease = buildString {
                append(headerHaystack)
                for (group in release.groups) {
                    append(' ').append(group.title.lowercase(Locale.ROOT))
                    for (item in group.items) {
                        append(' ').append(item.lowercase(Locale.ROOT))
                    }
                }
            }
            if (tokens.all { wholeRelease.contains(it) }) release else null
        }
    }

    fun searchGuide(doc: GuideDoc, query: String, limit: Int = 10): List<GuideSearchHit> {
        if (limit <= 0) return emptyList()
        val tokens = query.trim().lowercase(Locale.ROOT).split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        val normalizedQuery = tokens.joinToString(" ")

        return doc.sections.mapNotNull { section ->
            val score = scoreSection(section, normalizedQuery, tokens)
            if (score <= 0) return@mapNotNull null
            GuideSearchHit(
                sectionId = section.id,
                sectionTitle = section.title,
                snippet = buildSnippet(section, normalizedQuery, tokens),
                score = score,
                destinationId = section.destinationId,
            )
        }
            .sortedByDescending { it.score }
            .take(limit)
    }

    private fun parseGuideSection(obj: JSONObject): GuideSection {
        val destinationId = if (obj.isNull("destinationId")) {
            null
        } else {
            obj.optString("destinationId", "").takeIf { it.isNotBlank() }
        }
        val blocksArray = obj.optJSONArray("blocks") ?: JSONArray()
        val blocks = buildList(blocksArray.length()) {
            for (i in 0 until blocksArray.length()) {
                val blockObj = blocksArray.optJSONObject(i) ?: continue
                parseGuideBlock(blockObj)?.let(::add)
            }
        }
        return GuideSection(
            id = obj.optString("id", ""),
            title = obj.optString("title", ""),
            destinationId = destinationId,
            blocks = blocks,
            subAnchors = jsonArrayToStrings(obj.optJSONArray("subAnchors")),
            searchText = obj.optString("searchText", ""),
        )
    }

    private fun parseGuideBlock(obj: JSONObject): GuideBlock? =
        when (obj.optString("type", "")) {
            "heading" -> GuideBlock.Heading(
                level = obj.optInt("level", 3),
                id = obj.optString("id", ""),
                text = obj.optString("text", ""),
            )
            "paragraph" -> GuideBlock.Paragraph(
                text = obj.optString("text", ""),
            )
            "list" -> GuideBlock.BulletList(
                ordered = obj.optBoolean("ordered", false),
                items = jsonArrayToStrings(obj.optJSONArray("items")),
            )
            "table" -> {
                val rowsArray = obj.optJSONArray("rows") ?: JSONArray()
                val rows = buildList(rowsArray.length()) {
                    for (r in 0 until rowsArray.length()) {
                        add(jsonArrayToStrings(rowsArray.optJSONArray(r)))
                    }
                }
                GuideBlock.Table(
                    headers = jsonArrayToStrings(obj.optJSONArray("headers")),
                    rows = rows,
                )
            }
            "code" -> GuideBlock.CodeBlock(
                language = obj.optString("language", ""),
                code = obj.optString("code", ""),
            )
            "callout" -> GuideBlock.Callout(
                text = obj.optString("text", ""),
            )
            else -> null
        }

    private fun jsonArrayToStrings(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return buildList(array.length()) {
            for (i in 0 until array.length()) {
                add(array.optString(i, ""))
            }
        }
    }

    private fun scoreSection(
        section: GuideSection,
        normalizedQuery: String,
        tokens: List<String>,
    ): Int {
        val titleLower = section.title.lowercase(Locale.ROOT)
        val bodyLower = section.searchText.lowercase(Locale.ROOT)
        if (!tokens.all { titleLower.contains(it) || bodyLower.contains(it) }) {
            return 0
        }

        var score = 0
        if (titleLower == normalizedQuery) score += 100
        if (titleLower.contains(normalizedQuery)) score += 60
        if (bodyLower.contains(normalizedQuery)) score += 20

        for (token in tokens) {
            if (titleLower.contains(token)) score += 25
            if (bodyLower.contains(token)) score += 5
        }
        return score
    }

    private fun buildSnippet(
        section: GuideSection,
        normalizedQuery: String,
        tokens: List<String>,
    ): String {
        val source = section.searchText.ifBlank { section.title }
        if (source.isEmpty()) return ""

        val lower = source.lowercase(Locale.ROOT)
        val matchIndex = lower.indexOf(normalizedQuery)
            .takeIf { it >= 0 }
            ?: tokens.firstNotNullOfOrNull { t -> lower.indexOf(t).takeIf { it >= 0 } }
            ?: 0

        val rawStart = (matchIndex - 40).coerceAtLeast(0)
        val rawEnd = (rawStart + 140).coerceAtMost(source.length)

        val start = if (rawStart > 0) {
            val nextSpace = source.indexOf(' ', rawStart)
            if (nextSpace in rawStart until matchIndex) nextSpace + 1 else rawStart
        } else {
            0
        }
        val end = if (rawEnd < source.length) {
            val prevSpace = source.lastIndexOf(' ', rawEnd)
            if (prevSpace > start + 20) prevSpace else rawEnd
        } else {
            source.length
        }

        val excerpt = source.substring(start, end).trim()
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < source.length) "…" else ""
        return "$prefix$excerpt$suffix"
    }
}
