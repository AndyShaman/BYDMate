package com.bydmate.app

import com.bydmate.app.ui.dashboard.computeLeftColumnPlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Batch 2 RED tests covering DiLink safe-area insets, Leopard 3 viewport placement,
 * Settings 2-pane IA + section deduplication, Status & Monitor Variant 1a,
 * cross-screen header deduplication & equal tile heights, and Donate/i18n completeness.
 */
@Suppress("TooManyFunctions")
class CarAuditBatch2UiTest {

    private val sourceRoot: File by lazy {
        listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app source root from user.dir=${System.getProperty("user.dir")}")
    }

    private val resRoot: File by lazy {
        listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app res root from user.dir=${System.getProperty("user.dir")}")
    }

    // ── 1. System bars padding in NavigationRail layout ───────────────────────

    @Test
    fun `AppNavigation applies systemBarsPadding or safeDrawingPadding in useRail container`() {
        val src = stripComments(readAppSource("ui/navigation/AppNavigation.kt"))
        val useRailBlock = sliceBetween(src, "if (useRail) {", "} else {")
        val railContainerHeader = useRailBlock.substringBefore("if (!hideBottomBar)")
        assertTrue(
            "useRail container must apply systemBarsPadding() or safeDrawingPadding()",
            Regex("""\b(?:systemBarsPadding|safeDrawingPadding)\s*\(\s*\)""").containsMatchIn(railContainerHeader),
        )
    }

    // ── 2. Dashboard layout at Leopard 3 viewport & equal KPI heights ─────────

    @Test
    fun `computeLeftColumnPlacement keeps TRIP cards unclipped and rows below gauge at Leopard 3 viewport`() {
        val targetHeight = 804
        val rowsHeight = 179
        val cardsHeight = 307
        val placement = computeLeftColumnPlacement(
            width = 480,
            targetHeight = targetHeight,
            minGaugePx = 225,
            maxGaugePx = 270,
            rowsHeight = rowsHeight,
            cardsHeight = cardsHeight,
            rowsToCardsGapPx = 12,
        )

        assertTrue(
            "TRIP 1/2 clipped: cardsY=${placement.cardsY} + $cardsHeight > $targetHeight",
            placement.cardsY + cardsHeight <= targetHeight,
        )
        assertTrue(
            "Rows overlap SOC gauge: rowsY=${placement.rowsY} < gaugeSize=${placement.gaugeSize}",
            placement.rowsY >= placement.gaugeSize,
        )
        assertTrue(
            "Cards overlap rows: cardsY=${placement.cardsY} < rowsY=${placement.rowsY} + $rowsHeight",
            placement.cardsY >= placement.rowsY + rowsHeight,
        )
    }

    @Test
    fun `DashboardScreen stat cards Row uses IntrinsicSize Min for equal KPI heights`() {
        val dashSrc = stripComments(readAppSource("ui/dashboard/DashboardScreen.kt"))
        val statCardsSection = sliceBetween(dashSrc, "dashboard_period_all", "dashboard_recent_trips_title")
        assertTrue(
            "DashboardScreen stat cards Row must use IntrinsicSize.Min",
            Regex("""Row\s*\([\s\S]*?IntrinsicSize\.Min[\s\S]*?HybridStatCards""").containsMatchIn(statCardsSection),
        )

        val statCardBody = sliceBetween(dashSrc, "fun StatCard(", "fun PlaceholderText(")
        val cardsSrc = stripComments(readAppSource("ui/dashboard/DashboardCards.kt"))
        val hybridCardsBody = sliceBetween(cardsSrc, "fun RowScope.HybridStatCards(", "fun BatteryCell(")
        val fillsHeight = statCardBody.contains("fillMaxHeight()") ||
            (statCardsSection.contains("fillMaxHeight()") && hybridCardsBody.contains("fillMaxHeight()"))
        assertTrue(
            "StatCard / stat card Row children must fillMaxHeight() for equal KPI heights",
            fillsHeight,
        )
    }

    // ── 3. Settings clean 2-pane IA & section deduplication ───────────────────

    @Test
    fun `SettingsScreen gates SettingsTopBar on !isTwoPane and integrates search into SettingsRail`() {
        val src = stripComments(readAppSource("ui/settings/SettingsScreen.kt"))
        val screenBody = sliceBetween(src, "fun SettingsScreen(", "private fun SettingsTopBar(")
        val topBarIdx = screenBody.indexOf("SettingsTopBar(")
        val gateIdx = screenBody.indexOf("!isTwoPane")
        assertTrue("SettingsTopBar must be gated on !isTwoPane", gateIdx >= 0 && topBarIdx > gateIdx)
        assertTrue(
            "SettingsTopBar must live inside an if (!isTwoPane) branch",
            Regex("""if\s*\(\s*!isTwoPane\s*\)\s*\{[\s\S]*?SettingsTopBar\s*\(""").containsMatchIn(screenBody),
        )
        assertTrue(
            "In 2-pane mode, searchQuery.isNotBlank() must render search results inside right pane alongside SettingsRail",
            Regex(
                """if\s*\(\s*isTwoPane\s*\)\s*\{[\s\S]*?Row\s*\([\s\S]*?SettingsRail\s*\([\s\S]*?searchQuery\s*=[\s\S]*?onSearchChange\s*=[\s\S]*?searchQuery\.isNotBlank\(\)[\s\S]*?SettingsSearchResultsPane\s*\([\s\S]*?SettingsDetailCard\s*\(""",
            ).containsMatchIn(screenBody),
        )

        val railBody = sliceBetween(src, "private fun SettingsRail(", "private fun RailItem(")
        assertTrue(
            "SettingsRail must declare searchQuery and onSearchChange parameters",
            railBody.contains("searchQuery: String") && railBody.contains("onSearchChange:"),
        )
        val railBeforeSections = railBody.substringBefore("SettingsSection.entries.forEach")
        assertTrue(
            "SettingsRail must embed search input at the top of the left rail",
            railBeforeSections.contains("settings_search_placeholder") ||
                railBeforeSections.contains("OutlinedTextField(") ||
                railBeforeSections.contains("SettingsSearchField("),
        )
    }

    @Test
    fun `Settings sections remove redundant headers and duplicate status button`() {
        val screensWidgetSrc = stripComments(readAppSource("ui/settings/SettingsScreensWidget.kt"))
        val swOverview = screensWidgetSrc.substringAfter("private fun ScreensWidgetOverview(")
        assertFalse(
            "ScreensWidgetOverview must not repeat settings_section_screens_widget_title",
            swOverview.contains("settings_section_screens_widget_title") || swOverview.contains("SectionHeader("),
        )

        val dataServicesSrc = stripComments(readAppSource("ui/settings/SettingsDataServices.kt"))
        val dsOverview = sliceBetween(dataServicesSrc, "private fun DataServicesOverview(", "private fun TelegramSubpage(")
        assertFalse(
            "DataServicesOverview must not repeat settings_section_data_services_title",
            dsOverview.contains("settings_section_data_services_title") || dsOverview.contains("SectionHeader("),
        )

        val appearanceSrc = stripComments(readAppSource("ui/settings/SettingsAppearance.kt"))
        val langCard = sliceBetween(appearanceSrc, "private fun AppearanceLanguageCard(", "private fun AppearanceFontScaleCard(")
        val fontCard = sliceBetween(appearanceSrc, "private fun AppearanceFontScaleCard(", "private fun AppearanceUnitsCard(")
        assertFalse("AppearanceLanguageCard must not duplicate SectionHeader", langCard.contains("SectionHeader("))
        assertFalse("AppearanceFontScaleCard must not duplicate SectionHeader", fontCard.contains("SectionHeader("))

        val helpAboutSrc = stripComments(readAppSource("ui/settings/SettingsHelpAbout.kt"))
        assertFalse(
            "SettingsHelpAbout must not render redundant settings_help_open_status button",
            helpAboutSrc.contains("settings_help_open_status"),
        )
    }

    // ── 4. Status & Monitor Variant 1a ────────────────────────────────────────

    @Test
    fun `StatusMonitor traffic light uses 3x2 grid of equal-height clickable cards without TrafficRow or BydSecondaryButton`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        assertFalse("Legacy TrafficRow composable must be removed", src.contains("fun TrafficRow("))

        val trafficSection = sliceBetween(src, "private fun ServiceTrafficLightCard(", "private fun HeadUnitMonitorCard(")
        assertFalse("Traffic cards must not use SettingDivider()", trafficSection.contains("SettingDivider("))
        assertFalse("Traffic cards must not nest BydSecondaryButton", trafficSection.contains("BydSecondaryButton("))
        assertTrue("Traffic 3x2 grid rows must use IntrinsicSize.Min", trafficSection.contains("IntrinsicSize.Min"))
        assertTrue("Traffic cards must stretch via fillMaxHeight()", trafficSection.contains("fillMaxHeight()"))
        val rowIntrinsicCount = Regex("""Row\s*\([\s\S]*?IntrinsicSize\.Min""").findAll(trafficSection).count()
        assertTrue(
            "Traffic light must render a 3x2 grid (chunked(3) or 2 IntrinsicSize.Min rows)",
            trafficSection.contains("chunked(3)") || rowIntrinsicCount >= 2,
        )
        assertTrue("Actionable traffic cards must be clickable", trafficSection.contains("clickable("))
        assertTrue(
            "Actionable traffic cards must use a chevron icon",
            trafficSection.contains("KeyboardArrowRight") || trafficSection.contains("ChevronRight"),
        )
    }

    @Test
    fun `HeadUnitMonitorCard replaces PSS tile with Disk storage tile and equal tile heights`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        assertFalse(
            "HeadUnitMonitorCard must not reference settings_hu_app_pss_label",
            src.contains("settings_hu_app_pss_label"),
        )

        val huSection = sliceBetween(src, "private fun HeadUnitMonitorCard(", "private fun HuTopProcessesTable(")
        assertTrue("HeadUnitMonitorCard metric row must use IntrinsicSize.Min", huSection.contains("IntrinsicSize.Min"))
        assertTrue("HeadUnitMonitorCard tiles must use fillMaxHeight()", huSection.contains("fillMaxHeight()"))
        assertTrue("HeadUnitMonitorCard must display snapshot.storageFreeMb", huSection.contains("storageFreeMb"))
        assertTrue("HeadUnitMonitorCard must display snapshot.storageTotalMb", huSection.contains("storageTotalMb"))
        assertTrue("HeadUnitMonitorCard must display snapshot.storageUsedPercent", huSection.contains("storageUsedPercent"))
        assertTrue("HeadUnitMonitorCard must use settings_hu_storage_label", huSection.contains("settings_hu_storage_label"))
        assertTrue("HeadUnitMonitorCard must use settings_hu_storage_free_of", huSection.contains("settings_hu_storage_free_of"))
    }

    @Test
    fun `HuTopProcessesTable uses prepareProcessList, clickable CPU and RAM column sort, bounded LazyColumn, and self highlight`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        assertTrue("Must call HuMetricsParser.prepareProcessList", src.contains("HuMetricsParser.prepareProcessList"))
        assertTrue("Must read statusVm.processSort", src.contains("processSort"))
        assertTrue("Must call statusVm.setProcessSort", src.contains("setProcessSort"))

        val procSection = sliceBetween(src, "private fun HuTopProcessesTable(", "private fun thermalStatusLabel(")
        assertTrue("Must support HuProcessSort.CPU", procSection.contains("HuProcessSort.CPU"))
        assertTrue("Must support HuProcessSort.RAM", procSection.contains("HuProcessSort.RAM"))
        assertFalse("Must not render duplicate BydSegmentedChip sort buttons", procSection.contains("BydSegmentedChip"))
        assertFalse("Must not render duplicate FilterChip sort buttons", procSection.contains("FilterChip"))
        assertFalse("Must not render duplicate BydSecondaryButton sort buttons", procSection.contains("BydSecondaryButton"))
        assertTrue(
            "CPU and RAM column headers must be directly clickable",
            Regex("""clickable\b[\s\S]*?HuProcessSort\.(?:CPU|RAM)""").containsMatchIn(procSection) &&
                Regex("""clickable\b""").findAll(procSection).count() >= 2,
        )
        assertTrue("Process list must use LazyColumn", procSection.contains("LazyColumn"))
        assertTrue(
            "Process list must constrain scrollable height around 5 rows",
            Regex("""\b(?:heightIn\s*\(\s*max\s*=|height\s*\()""").containsMatchIn(procSection),
        )
        assertTrue("Process rows must highlight proc.isSelfApp", procSection.contains("isSelfApp"))
        assertTrue("Self app row must reference settings_hu_self_app_badge", procSection.contains("settings_hu_self_app_badge"))
    }

    @Test
    fun `StatusMonitorSection discovers latest recorded log on storage for QR download`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        val statusSection = sliceBetween(src, "internal fun StatusMonitorSection(", "private fun ServiceTrafficLightCard(")
        assertTrue(
            "StatusMonitorSection must trigger statusVm.refreshLatestRecordedLog()",
            statusSection.contains("refreshLatestRecordedLog("),
        )
        assertTrue(
            "StatusMonitorSection must observe statusVm.latestRecordedLog",
            statusSection.contains("latestRecordedLog"),
        )
        assertTrue(
            "QR log download must fall back to latestRecordedLog?.path when state.lastLogPath is null",
            Regex("""state\.lastLogPath\s*\?:\s*latestRecordedLog\??\.path""").containsMatchIn(statusSection),
        )
    }

    // ── 5. Cross-screen header deduplication & equal tile heights ─────────────

    @Test
    fun `TechPanelScreen Header omits redundant tech_title and shows offline indicator only when online == false`() {
        val src = stripComments(readAppSource("ui/tech/TechPanelScreen.kt"))
        val headerBody = sliceBetween(src, "private fun Header(", "internal fun TechCard(")
        assertFalse("TechPanelScreen Header must not render R.string.tech_title", headerBody.contains("R.string.tech_title"))
        assertFalse("TechPanelScreen Header must not render R.string.tech_status_online", headerBody.contains("R.string.tech_status_online"))
        assertTrue(
            "TechPanelScreen Header must only show compact indicator when online == false",
            Regex("""online\s*==\s*false""").containsMatchIn(headerBody) &&
                headerBody.contains("R.string.tech_status_offline"),
        )
    }

    @Test
    fun `TechPanelScreen TechRow sets maxLines = 1 and softWrap = false on value Text`() {
        val src = stripComments(readAppSource("ui/tech/TechPanelScreen.kt"))
        val techRowBody = sliceBetween(src, "internal fun TechRow(", "internal fun PairRow(")
        val valueTextBlock = techRowBody.substringAfterLast("Text(")
        assertTrue(
            "TechRow value Text must set maxLines = 1",
            Regex("""maxLines\s*=\s*1\b""").containsMatchIn(valueTextBlock),
        )
        assertTrue(
            "TechRow value Text must set softWrap = false",
            Regex("""softWrap\s*=\s*false\b""").containsMatchIn(valueTextBlock),
        )
    }

    @Test
    fun `AutomationScreen removes redundant automation_tab_title from header`() {
        val src = stripComments(readAppSource("ui/automation/AutomationScreen.kt"))
        assertFalse(
            "AutomationScreen must not render redundant R.string.automation_tab_title",
            src.contains("R.string.automation_tab_title"),
        )
    }

    @Test
    fun `SummaryTile in BydComponents enforces minimum height of at least 108 dp`() {
        val src = stripComments(readAppSource("ui/components/BydComponents.kt"))
        val summaryTileBody = sliceBetween(src, "fun SummaryTile(", "fun SectionMoreRow(")
        val match = Regex("""heightIn\s*\(\s*min\s*=\s*(\d+)\.dp\s*\)""").find(summaryTileBody)
        assertNotNull("SummaryTile must specify heightIn(min = N.dp)", match)
        val minDp = match!!.groupValues[1].toInt()
        assertTrue("SummaryTile heightIn(min) must be >= 108.dp, found ${minDp}.dp", minDp >= 108)
    }

    @Test
    fun `TripsScreen ColumnHeaders sets maxLines = 1 and softWrap = false on every header Text`() {
        val src = stripComments(readAppSource("ui/trips/TripsScreen.kt"))
        val colHeadersBody = sliceBetween(src, "private fun ColumnHeaders(", "private fun TripRow(")
        val textCalls = extractCallArgs(colHeadersBody, "Text(")
        assertTrue("Expected at least 7 ColumnHeaders Text calls, got ${textCalls.size}", textCalls.size >= 7)
        textCalls.forEachIndexed { index, args ->
            assertTrue(
                "ColumnHeaders Text #$index must set maxLines = 1: $args",
                Regex("""maxLines\s*=\s*1\b""").containsMatchIn(args),
            )
            assertTrue(
                "ColumnHeaders Text #$index must set softWrap = false: $args",
                Regex("""softWrap\s*=\s*false\b""").containsMatchIn(args),
            )
        }
    }

    // ── 6. DonateDialog & Localization completeness ───────────────────────────

    @Test
    fun `all 7 locales mention Lava top in donate bodies and include all Batch 2 string keys`() {
        val donateSrc = stripComments(readAppSource("ui/settings/DonateDialog.kt"))
        assertTrue(donateSrc.contains("donate_auto_body") && donateSrc.contains("donate_settings_body"))

        val missing = mutableListOf<String>()
        for (dirName in ALL_LOCALE_DIRS) {
            val stringsFile = File(resRoot, "$dirName/strings.xml")
            assertTrue("Missing $dirName/strings.xml", stringsFile.isFile)
            val strings = parseStringsXml(stringsFile)

            for (donateKey in listOf("donate_settings_body", "donate_auto_body")) {
                val value = strings[donateKey]
                if (value.isNullOrBlank()) {
                    missing += "$dirName: missing $donateKey"
                } else if (!value.contains("lava.top", ignoreCase = true)) {
                    missing += "$dirName: $donateKey does not mention Lava.top ($value)"
                }
            }

            for (newKey in BATCH_2_STRING_KEYS) {
                if (strings[newKey].isNullOrBlank()) {
                    missing += "$dirName: missing $newKey"
                }
            }
        }

        assertEquals(
            "Localization completeness failures:\n${missing.joinToString("\n")}",
            emptyList<String>(),
            missing,
        )
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun readAppSource(relativePath: String): String {
        val file = File(sourceRoot, relativePath)
        assertTrue("Expected source file does not exist: ${file.path}", file.isFile)
        return file.readText()
    }

    private fun sliceBetween(source: String, startMarker: String, endMarker: String): String {
        assertTrue("Missing start marker '$startMarker'", source.contains(startMarker))
        val afterStart = source.substringAfter(startMarker)
        assertTrue("Missing end marker '$endMarker' after '$startMarker'", afterStart.contains(endMarker))
        return afterStart.substringBefore(endMarker)
    }

    private fun extractCallArgs(source: String, callPrefix: String): List<String> {
        val calls = mutableListOf<String>()
        var searchFrom = 0
        var idx = source.indexOf(callPrefix, searchFrom)
        while (idx >= 0) {
            val openParen = idx + callPrefix.length - 1
            val closeParen = findClosingParen(source, openParen)
            if (closeParen < 0) break
            calls += source.substring(openParen + 1, closeParen)
            searchFrom = closeParen + 1
            idx = source.indexOf(callPrefix, searchFrom)
        }
        return calls
    }

    private fun findClosingParen(source: String, openParen: Int): Int {
        var depth = 0
        for (i in openParen until source.length) {
            when (source[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun parseStringsXml(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>(nodes.length)
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name")
            if (name.isNotBlank()) {
                map[name] = el.textContent ?: ""
            }
        }
        return map
    }

    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            i = when {
                source.startsWith("//", i) -> skipLineComment(source, i)
                source.startsWith("/*", i) -> skipBlockComment(source, i, out)
                source.startsWith("\"\"\"", i) -> copyTripleQuoted(source, i, out)
                source[i] == '"' || source[i] == '\'' -> copyQuotedLiteral(source, i, source[i], out)
                else -> {
                    out.append(source[i])
                    i + 1
                }
            }
        }
        return out.toString()
    }

    private fun skipLineComment(source: String, startIndex: Int): Int {
        val newlineIndex = source.indexOf('\n', startIndex + 2)
        return if (newlineIndex == -1) source.length else newlineIndex
    }

    private fun skipBlockComment(source: String, startIndex: Int, out: StringBuilder): Int {
        var i = startIndex + 2
        var depth = 1
        while (i < source.length && depth > 0) {
            when {
                source.startsWith("/*", i) -> {
                    depth++
                    i += 2
                }
                source.startsWith("*/", i) -> {
                    depth--
                    i += 2
                }
                else -> {
                    if (source[i] == '\n') out.append('\n')
                    i++
                }
            }
        }
        return i
    }

    private fun copyTripleQuoted(source: String, startIndex: Int, out: StringBuilder): Int {
        val closeIndex = source.indexOf("\"\"\"", startIndex + 3)
        val endIndex = if (closeIndex == -1) source.length else closeIndex + 3
        out.append(source, startIndex, endIndex)
        return endIndex
    }

    private fun copyQuotedLiteral(
        source: String,
        startIndex: Int,
        quote: Char,
        out: StringBuilder,
    ): Int {
        out.append(quote)
        var i = startIndex + 1
        while (i < source.length) {
            val c = source[i]
            out.append(c)
            if (c == '\\' && i + 1 < source.length) {
                out.append(source[i + 1])
                i += 2
            } else {
                i++
                if (c == quote) break
            }
        }
        return i
    }

    private companion object {
        val ALL_LOCALE_DIRS = listOf(
            "values",
            "values-be",
            "values-en",
            "values-es",
            "values-pl",
            "values-pt",
            "values-zh",
        )

        val BATCH_2_STRING_KEYS = listOf(
            "settings_hu_storage_label",
            "settings_hu_storage_free_of",
            "settings_hu_cpu_sub",
            "settings_hu_self_app_badge",
            "settings_status_all_ok_summary",
        )
    }
}
