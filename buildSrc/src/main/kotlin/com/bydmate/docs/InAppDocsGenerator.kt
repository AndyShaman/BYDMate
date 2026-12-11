package com.bydmate.docs

import java.util.Locale

/**
 * Pure-Kotlin build-time generator turning README/CHANGELOG markdown files into
 * structured JSON assets bundled into the APK (zero third-party dependencies).
 */
object InAppDocsGenerator {

    val PRIVATE_TERM_REGEX: Regex = Regex(
        pattern = """[Кк]анал[а-яё]* [Аа]лис|[Аа]лис[а-яё]* [Кк]анал|[Уу]мн[а-яё]* [Дд]ом|[Aa]lice [Cc]hannel|[Ss]mart ?[Hh]ome|duckdns|bydmate-alice|bydmate-bridge|bridge\.ai-handler""",
        options = setOf(RegexOption.IGNORE_CASE),
    )

    private val RELEASE_HEADING_REGEX = Regex("""^## \[([^\]]+)](?:\s*-\s*(.+))?$""")
    private val MAJOR_VERSION_REGEX = Regex("""^v?(\d+)\.""")
    private val GROUP_HEADING_REGEX = Regex("""^###\s+(.+)$""")
    private val COMPARE_LINK_REGEX = Regex("""^\[[^\]]+]:\s+https?://\S+""")
    private val UNORDERED_ITEM_REGEX = Regex("""^\s*[-*]\s+(.+)$""")
    private val ORDERED_ITEM_REGEX = Regex("""^\s*\d+\.\s+(.+)$""")
    private val SUBHEADING_REGEX = Regex("""^(#{3,6})\s+(.+)$""")
    private val HR_REGEX = Regex("""^\s*([-*_])\1{2,}\s*$""")
    private val TABLE_SEPARATOR_REGEX = Regex("""^\|\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?$""")
    private val MARKDOWN_IMAGE_LINE_REGEX = Regex("""^\s*!\[[^\]]*]\([^)]+\)\s*$""")
    private val INTERNAL_ANCHOR_LINK_REGEX = Regex("""\[([^\]]*)]\(#([^)\s]+)\)""")
    private val INLINE_IMAGE_REGEX = Regex("""!\[[^\]]*]\([^)]+\)""")
    private val MARKDOWN_LINK_REGEX = Regex("""\[([^\]]+)]\(([^)]+)\)""")
    private val ANGLE_URL_REGEX = Regex("""<(https?://[^>]+)>""")
    private val BOLD_ASTERISK_REGEX = Regex("""\*\*(.+?)\*\*""")
    private val BOLD_UNDERSCORE_REGEX = Regex("""__(.+?)__""")
    private val INLINE_CODE_REGEX = Regex("""`([^`]+)`""")
    private val ITALIC_ASTERISK_REGEX = Regex("""(?<!\*)\*(?!\s)([^*]+?)(?<!\s)\*(?!\*)""")
    private val HTML_TAG_REGEX = Regex("""</?[a-zA-Z][^>]*>""")
    private val HTML_CHROME_LINE_REGEX = Regex("""^\s*(</?(?:div|img|br|details|summary)(?:\s+[^>]*)?/?>\s*)+$""", RegexOption.IGNORE_CASE)
    private val README_SWITCHER_REGEX = Regex("""README(?:\.[a-z]{2})?\.md""", RegexOption.IGNORE_CASE)
    private val JSON_UNICODE_ESCAPE_REGEX = Regex("""\\u([0-9a-fA-F]{4})""")

    private val SKIPPED_GUIDE_SECTION_IDS = setOf("скриншоты", "screenshots")

    private val DESTINATION_BY_SECTION_ID: Map<String, String> = mapOf(
        "автоматизация" to "automation",
        "automation" to "automation",
        "вывод-на-приборку" to "cluster",
        "projection-to-cluster" to "cluster",
        "hud" to "hud",
        "камеры-слепых-зон" to "blind_spot",
        "blind-spot-cameras" to "blind_spot",
        "голосовой-ai-агент" to "assistant",
        "voice-ai-agent" to "assistant",
        "плавающий-виджет" to "widget",
        "floating-widget" to "widget",
        "разделение-экрана" to "split",
        "split-screen" to "split",
        "тарифы-и-стоимость" to "tariffs",
        "tariffs-and-cost" to "tariffs",
        "экран-машина" to "tech",
        "the-car-screen" to "tech",
        "диагностика-ошибки-в-блоках" to "tech",
        "diagnostics-module-faults" to "tech",
        "прошивки-блоков" to "tech",
        "ecu-firmware" to "tech",
        "датчики-колёс" to "tech",
        "tyre-sensors" to "tech",
        "здоровье-батареи-soh" to "tech",
        "battery-health-soh" to "tech",
        "установка" to "status",
        "install" to "status",
        "что-делать-при-ошибках" to "status",
        "troubleshooting" to "status",
        "сохранение-конфигурации-и-telegram-бот" to "data_services",
        "configuration-backup-and-telegram-bot" to "data_services",
        "abrp--live-телеметрия" to "data_services",
        "abrp-live-telemetry" to "data_services",
        "поддержать-проект" to "donate",
        "sponsor-the-project" to "donate",
    )

    private val PREFERRED_CHIPS_RU: List<Pair<String, String>> = listOf(
        "Автоматизация" to "автоматизация",
        "HUD" to "hud",
        "Приборка" to "вывод-на-приборку",
        "Слепые зоны" to "камеры-слепых-зон",
        "Помощник" to "голосовой-ai-агент",
        "Разделение" to "разделение-экрана",
        "Диагностика" to "диагностика-ошибки-в-блоках",
        "Установка" to "установка",
    )

    private val PREFERRED_CHIPS_EN: List<Pair<String, String>> = listOf(
        "Automation" to "automation",
        "HUD" to "hud",
        "Cluster" to "projection-to-cluster",
        "Blind spots" to "blind-spot-cameras",
        "Assistant" to "voice-ai-agent",
        "Split screen" to "split-screen",
        "Diagnostics" to "diagnostics-module-faults",
        "Install" to "install",
    )

    private const val MAX_QUICK_CHIPS = 8

    fun githubSlug(heading: String): String {
        val lowered = heading.lowercase(Locale.ROOT)
        val filtered = buildString(lowered.length) {
            for (ch in lowered) {
                if (Character.isLetter(ch) || Character.isDigit(ch) || ch == ' ' || ch == '-') {
                    append(ch)
                }
            }
        }
        return filtered.trim().replace(' ', '-')
    }

    fun findPrivateTermViolations(
        text: String,
        fileLabel: String,
        minMajorVersion: Int? = null,
    ): List<String> {
        val violations = mutableListOf<String>()
        var inCheckedScope = true

        text.lineSequence().forEachIndexed { index, rawLine ->
            val trimmed = rawLine.trim()
            if (minMajorVersion != null) {
                val releaseMatch = RELEASE_HEADING_REGEX.matchEntire(trimmed)
                if (releaseMatch != null) {
                    val versionLabel = releaseMatch.groupValues[1].trim()
                    inCheckedScope = isVersionInCheckedScope(versionLabel, minMajorVersion)
                }
            }
            if (!inCheckedScope) return@forEachIndexed

            val hit = PRIVATE_TERM_REGEX.find(rawLine)
            if (hit != null) {
                violations.add("$fileLabel:${index + 1}: forbidden private term '${hit.value}' in: $trimmed")
            }
        }
        return violations
    }

    /**
     * Final release-time scan over the serialized JSON output (covering metadata, titles,
     * headings, and historical entries that bypass line-based markdown checks).
     */
    fun assertNoPrivateTermsInJson(json: String, label: String) {
        val decoded = decodeJsonEscapes(json)
        val hit = PRIVATE_TERM_REGEX.find(decoded)
        if (hit != null) {
            throw IllegalStateException(
                "Private feature term found in generated $label: '${hit.value}'",
            )
        }
    }

    private fun decodeJsonEscapes(json: String): String {
        val unescapedUnicode = JSON_UNICODE_ESCAPE_REGEX.replace(json) { m ->
            m.groupValues[1].toInt(16).toChar().toString()
        }
        return unescapedUnicode
            .replace("\\\"", "\"")
            .replace("\\n", "\n")
            .replace("\\r", "\r")
            .replace("\\t", "\t")
            .replace("\\/", "/")
            .replace("\\\\", "\\")
    }

    fun generateChangelogJson(
        markdown: String,
        lang: String,
        sourceName: String,
        failOnPrivateTerms: Boolean = false,
        strictMinMajorVersion: Int? = null,
    ): String {
        if (failOnPrivateTerms) {
            val violations = findPrivateTermViolations(markdown, sourceName, strictMinMajorVersion)
            if (violations.isNotEmpty()) {
                throw IllegalStateException(
                    "Private terms found in $sourceName:\n" + violations.joinToString("\n"),
                )
            }
        }

        val releases = parseChangelogReleases(markdown)
        val sb = StringBuilder()
        sb.append("{\"lang\":")
        appendJsonString(sb, lang)
        sb.append(",\"releases\":[")
        releases.forEachIndexed { rIdx, release ->
            if (rIdx > 0) sb.append(',')
            sb.append("{\"version\":")
            appendJsonString(sb, release.version)
            sb.append(",\"date\":")
            appendJsonString(sb, release.date)
            sb.append(",\"groups\":[")
            release.groups.forEachIndexed { gIdx, group ->
                if (gIdx > 0) sb.append(',')
                sb.append("{\"kind\":")
                appendJsonString(sb, group.kind)
                sb.append(",\"title\":")
                appendJsonString(sb, group.title)
                sb.append(",\"items\":[")
                group.items.forEachIndexed { iIdx, item ->
                    if (iIdx > 0) sb.append(',')
                    appendJsonString(sb, item)
                }
                sb.append("]}")
            }
            sb.append("]}")
        }
        sb.append("]}")
        return sb.toString()
    }

    fun generateGuideJson(
        markdown: String,
        lang: String,
        sourceName: String,
        failOnPrivateTerms: Boolean = false,
        validateAnchors: Boolean = true,
    ): String {
        if (failOnPrivateTerms) {
            val violations = findPrivateTermViolations(markdown, sourceName, minMajorVersion = null)
            if (violations.isNotEmpty()) {
                throw IllegalStateException(
                    "Private terms found in $sourceName:\n" + violations.joinToString("\n"),
                )
            }
        }

        val parsed = parseGuideDocument(markdown, lang)
        if (validateAnchors) {
            validateGuideAnchors(parsed, sourceName)
        }
        return serializeGuide(parsed)
    }

    // -------------------------------------------------------------------------
    // Changelog parsing
    // -------------------------------------------------------------------------

    private data class ParsedChangelogGroup(
        val kind: String,
        val title: String,
        val items: MutableList<String> = mutableListOf(),
    )

    private data class ParsedChangelogRelease(
        val version: String,
        val date: String,
        val groups: MutableList<ParsedChangelogGroup> = mutableListOf(),
    )

    private fun isVersionInCheckedScope(versionLabel: String, minMajorVersion: Int): Boolean {
        if (versionLabel.equals("Unreleased", ignoreCase = true)) return true
        val majorMatch = MAJOR_VERSION_REGEX.find(versionLabel) ?: return true
        val major = majorMatch.groupValues[1].toIntOrNull() ?: return true
        return major >= minMajorVersion
    }

    private fun mapGroupKind(title: String): String =
        when (title.trim().lowercase(Locale.ROOT)) {
            "новое", "added" -> "added"
            "изменено", "changed" -> "changed"
            "исправления", "исправлено", "fixed" -> "fixed"
            else -> "other"
        }

    private fun parseChangelogReleases(markdown: String): List<ParsedChangelogRelease> {
        val rawReleases = mutableListOf<ParsedChangelogRelease>()
        var currentRelease: ParsedChangelogRelease? = null
        var currentGroup: ParsedChangelogGroup? = null

        for (rawLine in markdown.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            if (COMPARE_LINK_REGEX.matches(trimmed)) continue

            val releaseMatch = RELEASE_HEADING_REGEX.matchEntire(trimmed)
            if (releaseMatch != null) {
                currentRelease = ParsedChangelogRelease(
                    version = releaseMatch.groupValues[1].trim(),
                    date = releaseMatch.groupValues[2].trim(),
                )
                rawReleases.add(currentRelease)
                currentGroup = null
                continue
            }

            val release = currentRelease ?: continue

            val groupMatch = GROUP_HEADING_REGEX.matchEntire(trimmed)
            if (groupMatch != null) {
                val title = groupMatch.groupValues[1].trim()
                currentGroup = ParsedChangelogGroup(
                    kind = mapGroupKind(title),
                    title = title,
                )
                release.groups.add(currentGroup)
                continue
            }

            val itemMatch = UNORDERED_ITEM_REGEX.matchEntire(rawLine)
            if (itemMatch != null) {
                val rawItem = itemMatch.groupValues[1].trim()
                if (PRIVATE_TERM_REGEX.containsMatchIn(rawItem)) {
                    continue
                }
                val cleaned = cleanInlineMarkdown(rawItem)
                if (cleaned.isEmpty() || PRIVATE_TERM_REGEX.containsMatchIn(cleaned)) {
                    continue
                }
                val targetGroup = currentGroup ?: ParsedChangelogGroup(kind = "other", title = "").also {
                    currentGroup = it
                    release.groups.add(it)
                }
                targetGroup.items.add(cleaned)
            }
        }

        return rawReleases.mapNotNull { release ->
            val nonEmptyGroups = release.groups.filter { it.items.isNotEmpty() }.toMutableList()
            if (nonEmptyGroups.isEmpty()) {
                null
            } else {
                release.copy(groups = nonEmptyGroups)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Guide parsing
    // -------------------------------------------------------------------------

    private data class AnchorRef(val anchor: String, val lineNumber: Int)
    private data class PreambleChip(val label: String, val anchor: String)

    private sealed class RawGuideBlock {
        data class Heading(val level: Int, val id: String, val text: String) : RawGuideBlock()
        data class Paragraph(val text: String) : RawGuideBlock()
        data class BulletList(val ordered: Boolean, val items: List<String>) : RawGuideBlock()
        data class Table(val headers: List<String>, val rows: List<List<String>>) : RawGuideBlock()
        data class CodeBlock(val language: String, val code: String) : RawGuideBlock()
        data class Callout(val text: String) : RawGuideBlock()
    }

    private data class ParsedGuideSection(
        val id: String,
        val title: String,
        val destinationId: String?,
        val blocks: List<RawGuideBlock>,
        val subAnchors: List<String>,
        val searchText: String,
    )

    private data class ParsedGuideDoc(
        val lang: String,
        val title: String,
        val subtitle: String,
        val quickChips: List<PreambleChip>,
        val sections: List<ParsedGuideSection>,
        val referencedAnchors: List<AnchorRef>,
        val skippedAnchors: Set<String>,
    )

    private data class RawSectionChunk(
        val title: String,
        val id: String,
        val lines: MutableList<Pair<Int, String>> = mutableListOf(),
    )

    private fun parseGuideDocument(markdown: String, lang: String): ParsedGuideDoc {
        val preambleLines = mutableListOf<Pair<Int, String>>()
        val rawSections = mutableListOf<RawSectionChunk>()
        var currentSection: RawSectionChunk? = null
        var inCodeFence = false

        markdown.lines().forEachIndexed { idx, line ->
            val lineNum = idx + 1
            val trimmed = line.trim()
            if (trimmed.startsWith("```")) {
                inCodeFence = !inCodeFence
            }
            if (!inCodeFence && trimmed.startsWith("## ") && !trimmed.startsWith("### ")) {
                val rawTitle = trimmed.removePrefix("## ").trim()
                val cleanedTitle = cleanInlineMarkdown(rawTitle)
                val id = githubSlug(rawTitle)
                currentSection = RawSectionChunk(title = cleanedTitle, id = id)
                rawSections.add(currentSection!!)
            } else if (currentSection == null) {
                preambleLines.add(lineNum to line)
            } else {
                currentSection!!.lines.add(lineNum to line)
            }
        }

        val referencedAnchors = mutableListOf<AnchorRef>()
        val preambleLinks = mutableListOf<PreambleChip>()
        val (title, subtitle) = parsePreamble(preambleLines, referencedAnchors, preambleLinks)

        val skippedAnchors = mutableSetOf<String>()
        skippedAnchors.addAll(SKIPPED_GUIDE_SECTION_IDS)

        val sections = mutableListOf<ParsedGuideSection>()
        for (chunk in rawSections) {
            if (isSkippedGuideSection(chunk.id, chunk.title)) {
                skippedAnchors.add(chunk.id)
                continue
            }
            sections.add(parseGuideSection(chunk, referencedAnchors))
        }

        val knownAnchors = collectKnownAnchors(sections)
        val quickChips = buildQuickChips(lang, sections, preambleLinks, knownAnchors)

        return ParsedGuideDoc(
            lang = lang,
            title = title,
            subtitle = subtitle,
            quickChips = quickChips,
            sections = sections,
            referencedAnchors = referencedAnchors,
            skippedAnchors = skippedAnchors,
        )
    }

    private fun isSkippedGuideSection(id: String, title: String): Boolean =
        id in SKIPPED_GUIDE_SECTION_IDS ||
            title.equals("Скриншоты", ignoreCase = true) ||
            title.equals("Screenshots", ignoreCase = true)

    private fun parsePreamble(
        lines: List<Pair<Int, String>>,
        referencedAnchors: MutableList<AnchorRef>,
        preambleLinks: MutableList<PreambleChip>,
    ): Pair<String, String> {
        var title = "BYDMate"
        var boldSubtitle: String? = null
        var headingSubtitle: String? = null

        for ((lineNum, rawLine) in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || isNoiseLine(trimmed)) continue

            if (trimmed.startsWith("# ") && !trimmed.startsWith("## ")) {
                title = cleanInlineMarkdown(trimmed.removePrefix("# ").trim())
                continue
            }
            if (trimmed.startsWith("### ") && headingSubtitle == null) {
                headingSubtitle = cleanInlineMarkdown(trimmed.removePrefix("### ").trim())
                continue
            }

            collectInternalAnchors(trimmed, lineNum, referencedAnchors)
            for (match in INTERNAL_ANCHOR_LINK_REGEX.findAll(trimmed)) {
                val label = cleanInlineMarkdown(match.groupValues[1])
                val anchor = match.groupValues[2].trim().lowercase(Locale.ROOT)
                if (label.isNotEmpty() && anchor.isNotEmpty()) {
                    preambleLinks.add(PreambleChip(label = label, anchor = anchor))
                }
            }

            if (boldSubtitle == null && trimmed.startsWith("**") && trimmed.endsWith("**") && !trimmed.contains("](")) {
                boldSubtitle = cleanInlineMarkdown(trimmed)
            }
        }

        val subtitle = boldSubtitle ?: headingSubtitle ?: ""
        return title to subtitle
    }

    private fun parseGuideSection(
        chunk: RawSectionChunk,
        referencedAnchors: MutableList<AnchorRef>,
    ): ParsedGuideSection {
        val blocks = mutableListOf<RawGuideBlock>()
        val subAnchors = mutableListOf<String>()
        val lines = chunk.lines
        var i = 0

        while (i < lines.size) {
            val (lineNum, rawLine) = lines[i]
            val trimmed = rawLine.trim()

            if (trimmed.isEmpty() || isNoiseLine(trimmed)) {
                i++
                continue
            }

            // 1. Fenced code block
            if (trimmed.startsWith("```")) {
                val language = trimmed.removePrefix("```").trim()
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].second.trim().startsWith("```")) {
                    codeLines.add(lines[i].second)
                    i++
                }
                if (i < lines.size) i++ // consume closing fence
                blocks.add(RawGuideBlock.CodeBlock(language = language, code = codeLines.joinToString("\n")))
                continue
            }

            // 2. Sub-heading (### / ####)
            val subMatch = SUBHEADING_REGEX.matchEntire(trimmed)
            if (subMatch != null) {
                val level = subMatch.groupValues[1].length
                val rawHeadingText = subMatch.groupValues[2].trim()
                val id = githubSlug(rawHeadingText)
                val cleaned = cleanInlineMarkdown(rawHeadingText)
                if (id.isNotEmpty() && id !in subAnchors) {
                    subAnchors.add(id)
                }
                blocks.add(RawGuideBlock.Heading(level = level, id = id, text = cleaned))
                i++
                continue
            }

            // 3. Markdown table
            if (trimmed.startsWith("|") && i + 1 < lines.size && TABLE_SEPARATOR_REGEX.matches(lines[i + 1].second.trim())) {
                collectInternalAnchors(trimmed, lineNum, referencedAnchors)
                val headers = parseTableRow(trimmed)
                i += 2 // header + separator
                val rows = mutableListOf<List<String>>()
                while (i < lines.size) {
                    val (rowLineNum, rowRaw) = lines[i]
                    val rowTrimmed = rowRaw.trim()
                    if (!rowTrimmed.startsWith("|")) break
                    collectInternalAnchors(rowTrimmed, rowLineNum, referencedAnchors)
                    rows.add(parseTableRow(rowTrimmed))
                    i++
                }
                blocks.add(RawGuideBlock.Table(headers = headers, rows = rows))
                continue
            }

            // 4. Callout (> ...)
            if (trimmed.startsWith(">")) {
                val quoteParts = mutableListOf<String>()
                while (i < lines.size) {
                    val (qLineNum, qRaw) = lines[i]
                    val qTrimmed = qRaw.trim()
                    if (!qTrimmed.startsWith(">")) break
                    val stripped = qTrimmed.removePrefix(">").trim()
                    collectInternalAnchors(stripped, qLineNum, referencedAnchors)
                    if (stripped.isNotEmpty()) {
                        val cleaned = cleanInlineRichText(stripped)
                        if (cleaned.isNotEmpty()) quoteParts.add(cleaned)
                    }
                    i++
                }
                if (quoteParts.isNotEmpty()) {
                    blocks.add(RawGuideBlock.Callout(text = quoteParts.joinToString(" ")))
                }
                continue
            }

            // 5. Ordered list
            val orderedMatch = ORDERED_ITEM_REGEX.matchEntire(rawLine)
            if (orderedMatch != null) {
                val items = mutableListOf<String>()
                while (i < lines.size) {
                    val (itemLineNum, itemRaw) = lines[i]
                    val itemTrimmed = itemRaw.trim()
                    if (itemTrimmed.isEmpty() || isNoiseLine(itemTrimmed)) {
                        // Look ahead: continue the same ordered list if another numbered item follows.
                        val nextNonNoise = findNextNonNoiseIndex(lines, i + 1)
                        if (nextNonNoise != null && ORDERED_ITEM_REGEX.matches(lines[nextNonNoise].second)) {
                            i++
                            continue
                        }
                        break
                    }
                    val nextOrd = ORDERED_ITEM_REGEX.matchEntire(itemRaw)
                    if (nextOrd != null) {
                        val body = nextOrd.groupValues[1].trim()
                        collectInternalAnchors(body, itemLineNum, referencedAnchors)
                        val cleaned = cleanInlineRichText(body)
                        if (cleaned.isNotEmpty()) items.add(cleaned)
                        i++
                        continue
                    }
                    // Indented nested bullet or continuation inside a numbered step
                    if (itemRaw.startsWith("  ") && items.isNotEmpty()) {
                        val nestedBullet = UNORDERED_ITEM_REGEX.matchEntire(itemRaw)
                        val fragment = nestedBullet?.groupValues?.get(1)?.trim() ?: itemTrimmed
                        collectInternalAnchors(fragment, itemLineNum, referencedAnchors)
                        val cleaned = cleanInlineRichText(fragment)
                        if (cleaned.isNotEmpty()) {
                            val prefix = if (nestedBullet != null) "\n• " else " "
                            items[items.lastIndex] = items.last() + prefix + cleaned
                        }
                        i++
                        continue
                    }
                    break
                }
                if (items.isNotEmpty()) {
                    blocks.add(RawGuideBlock.BulletList(ordered = true, items = items))
                }
                continue
            }

            // 6. Unordered list
            val unorderedMatch = UNORDERED_ITEM_REGEX.matchEntire(rawLine)
            if (unorderedMatch != null) {
                val items = mutableListOf<String>()
                while (i < lines.size) {
                    val (itemLineNum, itemRaw) = lines[i]
                    val itemTrimmed = itemRaw.trim()
                    if (itemTrimmed.isEmpty() || isNoiseLine(itemTrimmed)) break
                    val nextUnord = UNORDERED_ITEM_REGEX.matchEntire(itemRaw)
                    if (nextUnord == null) break
                    val body = nextUnord.groupValues[1].trim()
                    collectInternalAnchors(body, itemLineNum, referencedAnchors)
                    val cleaned = cleanInlineRichText(body)
                    if (cleaned.isNotEmpty()) items.add(cleaned)
                    i++
                }
                if (items.isNotEmpty()) {
                    blocks.add(RawGuideBlock.BulletList(ordered = false, items = items))
                }
                continue
            }

            // 7. Paragraph
            val paraParts = mutableListOf<String>()
            while (i < lines.size) {
                val (pLineNum, pRaw) = lines[i]
                val pTrimmed = pRaw.trim()
                if (pTrimmed.isEmpty() || isNoiseLine(pTrimmed) || startsSpecialBlock(lines, i)) break
                collectInternalAnchors(pTrimmed, pLineNum, referencedAnchors)
                val cleaned = cleanInlineRichText(pTrimmed)
                if (cleaned.isNotEmpty()) paraParts.add(cleaned)
                i++
            }
            if (paraParts.isNotEmpty()) {
                blocks.add(RawGuideBlock.Paragraph(text = paraParts.joinToString(" ")))
            }
        }

        val searchText = buildSearchText(chunk.title, blocks)
        return ParsedGuideSection(
            id = chunk.id,
            title = chunk.title,
            destinationId = DESTINATION_BY_SECTION_ID[chunk.id],
            blocks = blocks,
            subAnchors = subAnchors,
            searchText = searchText,
        )
    }

    private fun findNextNonNoiseIndex(lines: List<Pair<Int, String>>, startIndex: Int): Int? {
        var idx = startIndex
        while (idx < lines.size) {
            val trimmed = lines[idx].second.trim()
            if (trimmed.isNotEmpty() && !isNoiseLine(trimmed)) return idx
            idx++
        }
        return null
    }

    private fun startsSpecialBlock(lines: List<Pair<Int, String>>, index: Int): Boolean {
        val raw = lines[index].second
        val trimmed = raw.trim()
        if (trimmed.startsWith("```")) return true
        if (SUBHEADING_REGEX.matches(trimmed)) return true
        if (trimmed.startsWith(">")) return true
        if (ORDERED_ITEM_REGEX.matches(raw)) return true
        if (UNORDERED_ITEM_REGEX.matches(raw)) return true
        if (trimmed.startsWith("|") && index + 1 < lines.size && TABLE_SEPARATOR_REGEX.matches(lines[index + 1].second.trim())) {
            return true
        }
        return false
    }

    private fun isNoiseLine(trimmed: String): Boolean {
        if (HR_REGEX.matches(trimmed)) return true
        if (trimmed.contains("img.shields.io", ignoreCase = true)) return true
        if (HTML_CHROME_LINE_REGEX.matches(trimmed)) return true
        if (MARKDOWN_IMAGE_LINE_REGEX.matches(trimmed)) return true
        if (README_SWITCHER_REGEX.containsMatchIn(trimmed)) return true
        return false
    }

    private fun parseTableRow(rowLine: String): List<String> {
        var content = rowLine.trim()
        if (content.startsWith("|")) content = content.substring(1)
        if (content.endsWith("|")) content = content.substring(0, content.length - 1)
        return content.split('|').map { cleanInlineMarkdown(it.trim()) }
    }

    private fun collectInternalAnchors(
        line: String,
        lineNumber: Int,
        out: MutableList<AnchorRef>,
    ) {
        for (match in INTERNAL_ANCHOR_LINK_REGEX.findAll(line)) {
            val anchor = match.groupValues[2].trim().lowercase(Locale.ROOT)
            if (anchor.isNotEmpty()) {
                out.add(AnchorRef(anchor = anchor, lineNumber = lineNumber))
            }
        }
    }

    private fun collectKnownAnchors(sections: List<ParsedGuideSection>): Set<String> {
        val known = HashSet<String>()
        for (section in sections) {
            known.add(section.id)
            known.addAll(section.subAnchors)
        }
        return known
    }

    private fun validateGuideAnchors(doc: ParsedGuideDoc, sourceName: String) {
        val known = collectKnownAnchors(doc.sections)
        val broken = doc.referencedAnchors
            .filter { ref -> ref.anchor !in doc.skippedAnchors && ref.anchor !in known }
            .map { ref -> "$sourceName:${ref.lineNumber}: broken internal anchor '#${ref.anchor}'" }
        if (broken.isNotEmpty()) {
            throw IllegalStateException("Broken guide anchors in $sourceName:\n" + broken.joinToString("\n"))
        }
    }

    private fun buildQuickChips(
        lang: String,
        sections: List<ParsedGuideSection>,
        preambleLinks: List<PreambleChip>,
        knownAnchors: Set<String>,
    ): List<PreambleChip> {
        val result = mutableListOf<PreambleChip>()
        val usedAnchors = HashSet<String>()

        val preferred = if (lang.equals("ru", ignoreCase = true)) PREFERRED_CHIPS_RU else PREFERRED_CHIPS_EN
        for ((label, anchor) in preferred) {
            if (anchor in knownAnchors && usedAnchors.add(anchor)) {
                result.add(PreambleChip(label = label, anchor = anchor))
            }
        }

        if (result.isEmpty()) {
            for (link in preambleLinks) {
                if (result.size >= MAX_QUICK_CHIPS) break
                if (link.anchor in knownAnchors && usedAnchors.add(link.anchor)) {
                    result.add(link)
                }
            }
        }

        if (result.isEmpty()) {
            for (section in sections) {
                if (result.size >= MAX_QUICK_CHIPS) break
                if (usedAnchors.add(section.id)) {
                    result.add(PreambleChip(label = section.title, anchor = section.id))
                }
            }
        }

        return result.take(MAX_QUICK_CHIPS)
    }

    private fun buildSearchText(sectionTitle: String, blocks: List<RawGuideBlock>): String {
        val parts = mutableListOf<String>()
        if (sectionTitle.isNotBlank()) parts.add(sectionTitle)
        for (block in blocks) {
            when (block) {
                is RawGuideBlock.Heading -> parts.add(block.text)
                is RawGuideBlock.Paragraph -> parts.add(cleanInlineMarkdown(block.text))
                is RawGuideBlock.BulletList -> parts.addAll(block.items.map { cleanInlineMarkdown(it) })
                is RawGuideBlock.Table -> {
                    parts.addAll(block.headers.filter { it.isNotBlank() })
                    for (row in block.rows) {
                        parts.addAll(row.filter { it.isNotBlank() })
                    }
                }
                is RawGuideBlock.CodeBlock -> parts.add(block.code)
                is RawGuideBlock.Callout -> parts.add(cleanInlineMarkdown(block.text))
            }
        }
        return parts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
    }

    /** Preserves **bold**, `code`, and valid internal [label](#anchor) links for Compose rich text. */
    private fun cleanInlineRichText(raw: String): String {
        var text = raw
        text = INLINE_IMAGE_REGEX.replace(text, "")
        text = ANGLE_URL_REGEX.replace(text, "$1")
        text = MARKDOWN_LINK_REGEX.replace(text) { m ->
            val label = m.groupValues[1]
            val target = m.groupValues[2].trim()
            if (target.startsWith("#")) {
                val anchor = target.removePrefix("#").lowercase(Locale.ROOT)
                if (anchor.isNotEmpty() && anchor !in SKIPPED_GUIDE_SECTION_IDS) "[$label](#$anchor)" else label
            } else {
                label
            }
        }
        text = text.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), " ")
        text = HTML_TAG_REGEX.replace(text, "")
        text = BOLD_UNDERSCORE_REGEX.replace(text, "**$1**")
        text = ITALIC_ASTERISK_REGEX.replace(text, "$1")
        text = text
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&nbsp;", " ")
        return text.replace(Regex("[ \\t]+"), " ").trim()
    }

    private fun cleanInlineMarkdown(raw: String): String {
        var text = raw
        text = INLINE_IMAGE_REGEX.replace(text, "")
        text = ANGLE_URL_REGEX.replace(text, "$1")
        text = MARKDOWN_LINK_REGEX.replace(text, "$1")
        text = text.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), " ")
        text = HTML_TAG_REGEX.replace(text, "")
        text = INLINE_CODE_REGEX.replace(text, "$1")
        text = BOLD_ASTERISK_REGEX.replace(text, "$1")
        text = BOLD_UNDERSCORE_REGEX.replace(text, "$1")
        text = ITALIC_ASTERISK_REGEX.replace(text, "$1")
        text = text
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&nbsp;", " ")
        return text.replace(Regex("[ \\t]+"), " ").trim()
    }

    // -------------------------------------------------------------------------
    // Pure stdlib JSON serialization
    // -------------------------------------------------------------------------

    private fun serializeGuide(doc: ParsedGuideDoc): String {
        val sb = StringBuilder()
        sb.append("{\"lang\":")
        appendJsonString(sb, doc.lang)
        sb.append(",\"title\":")
        appendJsonString(sb, doc.title)
        sb.append(",\"subtitle\":")
        appendJsonString(sb, doc.subtitle)
        sb.append(",\"quickChips\":[")
        doc.quickChips.forEachIndexed { idx, chip ->
            if (idx > 0) sb.append(',')
            sb.append("{\"label\":")
            appendJsonString(sb, chip.label)
            sb.append(",\"anchor\":")
            appendJsonString(sb, chip.anchor)
            sb.append('}')
        }
        sb.append("],\"sections\":[")
        doc.sections.forEachIndexed { sIdx, section ->
            if (sIdx > 0) sb.append(',')
            sb.append("{\"id\":")
            appendJsonString(sb, section.id)
            sb.append(",\"title\":")
            appendJsonString(sb, section.title)
            sb.append(",\"destinationId\":")
            if (section.destinationId == null) {
                sb.append("null")
            } else {
                appendJsonString(sb, section.destinationId)
            }
            sb.append(",\"subAnchors\":[")
            section.subAnchors.forEachIndexed { aIdx, anchor ->
                if (aIdx > 0) sb.append(',')
                appendJsonString(sb, anchor)
            }
            sb.append("],\"searchText\":")
            appendJsonString(sb, section.searchText)
            sb.append(",\"blocks\":[")
            section.blocks.forEachIndexed { bIdx, block ->
                if (bIdx > 0) sb.append(',')
                appendGuideBlockJson(sb, block)
            }
            sb.append("]}")
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun appendGuideBlockJson(sb: StringBuilder, block: RawGuideBlock) {
        when (block) {
            is RawGuideBlock.Heading -> {
                sb.append("{\"type\":\"heading\",\"level\":")
                sb.append(block.level)
                sb.append(",\"id\":")
                appendJsonString(sb, block.id)
                sb.append(",\"text\":")
                appendJsonString(sb, block.text)
                sb.append('}')
            }
            is RawGuideBlock.Paragraph -> {
                sb.append("{\"type\":\"paragraph\",\"text\":")
                appendJsonString(sb, block.text)
                sb.append('}')
            }
            is RawGuideBlock.BulletList -> {
                sb.append("{\"type\":\"list\",\"ordered\":")
                sb.append(block.ordered)
                sb.append(",\"items\":[")
                block.items.forEachIndexed { idx, item ->
                    if (idx > 0) sb.append(',')
                    appendJsonString(sb, item)
                }
                sb.append("]}")
            }
            is RawGuideBlock.Table -> {
                sb.append("{\"type\":\"table\",\"headers\":[")
                block.headers.forEachIndexed { idx, header ->
                    if (idx > 0) sb.append(',')
                    appendJsonString(sb, header)
                }
                sb.append("],\"rows\":[")
                block.rows.forEachIndexed { rIdx, row ->
                    if (rIdx > 0) sb.append(',')
                    sb.append('[')
                    row.forEachIndexed { cIdx, cell ->
                        if (cIdx > 0) sb.append(',')
                        appendJsonString(sb, cell)
                    }
                    sb.append(']')
                }
                sb.append("]}")
            }
            is RawGuideBlock.CodeBlock -> {
                sb.append("{\"type\":\"code\",\"language\":")
                appendJsonString(sb, block.language)
                sb.append(",\"code\":")
                appendJsonString(sb, block.code)
                sb.append('}')
            }
            is RawGuideBlock.Callout -> {
                sb.append("{\"type\":\"callout\",\"text\":")
                appendJsonString(sb, block.text)
                sb.append('}')
            }
        }
    }

    private fun appendJsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }
}
