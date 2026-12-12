package com.bydmate.app.ui.theme

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards migrated UI files against legacy dark-only theme colors, raw color literals,
 * and regressions in explicit dialog close controls.
 */
class ThemeColorGuardTest {

    private val sourceRoot: File by lazy {
        listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app")
        ).firstOrNull { it.isDirectory }
            ?: error(
                "Could not locate app source root from user.dir=${System.getProperty("user.dir")}"
            )
    }

    @Test
    fun `allUiSourceFiles discovers at least 100 ui and split Kotlin sources`() {
        val files = allUiSourceFiles()
        assertTrue("Expected at least 100 UI/split files, got ${files.size}", files.size >= 100)
        assertTrue("ui/theme files must be excluded", files.none { it.startsWith("ui/theme/") })
        assertTrue(
            "ConfirmOverlayManager.kt must be included",
            "data/automation/ConfirmOverlayManager.kt" in files
        )
        assertTrue("allUiSourceFiles must be sorted", files == files.sorted())
    }

    @Test
    fun `no legacy top-level dark color imports or wildcard theme imports in guarded files`() {
        val violations = collectViolations(allUiSourceFiles(), FORBIDDEN_IMPORT_REGEX)
        assertTrue(
            "Found forbidden legacy/wildcard theme imports:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun `no raw Color 0x hex literals in guarded files`() {
        val violations = collectViolations(allUiSourceFiles(), RAW_HEX_COLOR_REGEX)
        assertTrue(
            "Found raw Color(0x...) literals:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun `no raw Color White or Black outside explicit physical allowlist in guarded files`() {
        val checkedFiles = allUiSourceFiles().filterNot { it in PHYSICAL_WHITE_BLACK_ALLOWLIST }
        val violations = collectViolations(checkedFiles, RAW_WHITE_BLACK_REGEX)
        assertTrue(
            "Found raw Color.White / Color.Black outside allowlist:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun `no legacy deprecated top-level color vals remain in Color kt`() {
        val violations = collectViolations(listOf("ui/theme/Color.kt"), LEGACY_COLOR_VAL_REGEX)
        assertTrue(
            "Found deprecated top-level color vals in ui/theme/Color.kt:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun `no ModalBottomSheet remains anywhere in ui`() {
        val violations = collectViolations(allUiSourceFiles(), MODAL_BOTTOM_SHEET_REGEX)
        assertTrue(
            "Found forbidden ModalBottomSheet usage:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun `CardDetailDialog and PostInstallReminderDialog provide explicit left close button without tap-to-dismiss card`() {
        val issues = mutableListOf<String>()

        val cardDetailPath = "ui/components/CardDetailDialog.kt"
        val cardDetailCode = stripComments(readGuardedFile(cardDetailPath))
        if (!CLOSE_CONTROL_REGEX.containsMatchIn(cardDetailCode)) {
            issues += "$cardDetailPath: missing BydCloseButton or BydModalHeader"
        }
        if (DISMISS_ON_CARD_TAP_DEFAULT_TRUE_REGEX.containsMatchIn(cardDetailCode)) {
            issues += "$cardDetailPath: must not default dismissOnCardTap: Boolean = true"
        }

        val appNavigationPath = "ui/navigation/AppNavigation.kt"
        val appNavigationCode = stripComments(readGuardedFile(appNavigationPath))
        if (!CLOSE_CONTROL_REGEX.containsMatchIn(appNavigationCode)) {
            issues += "$appNavigationPath: PostInstallReminderDialog missing BydCloseButton or BydModalHeader"
        }

        assertTrue(
            "Dialog close-button invariants failed:\n${issues.joinToString("\n")}",
            issues.isEmpty()
        )
    }

    @Test
    fun `Batch 2 dialogs, subscreens, and SettingsScreen meet Design System v5 invariants`() {
        val issues = mutableListOf<String>()

        val settingsScreenPath = "ui/settings/SettingsScreen.kt"
        val settingsScreenCode = stripComments(readGuardedFile(settingsScreenPath))
        if (PRIMARY_COLOR_DECL_REGEX.containsMatchIn(settingsScreenCode)) {
            issues += "$settingsScreenPath: must not declare val PrimaryColor"
        }

        for (path in BATCH_2_BACK_SUBSCREENS) {
            val code = stripComments(readGuardedFile(path))
            if (!BACK_CONTROL_REGEX.containsMatchIn(code)) {
                issues += "$path: missing BydBackButton or SectionBackRow"
            }
            if (path == "ui/settings/TariffPeriodsScreen.kt" && code.contains("\"‹\"")) {
                issues += "$path: must not contain literal \"‹\""
            }
        }

        for (path in BATCH_2_CLOSE_DIALOGS) {
            val code = stripComments(readGuardedFile(path))
            if (!CLOSE_CONTROL_REGEX.containsMatchIn(code)) {
                issues += "$path: missing BydCloseButton or BydModalHeader"
            }
        }

        assertTrue(
            "Batch 2 Design System v5 invariants failed:\n${issues.joinToString("\n")}",
            issues.isEmpty()
        )
    }

    @Test
    fun `Batch 3 dialogs use BydCloseButton and Material 3 date time pickers`() {
        val issues = mutableListOf<String>()

        for (path in BATCH_3_CLOSE_DIALOGS) {
            val code = stripComments(readGuardedFile(path))
            if (!CLOSE_CONTROL_REGEX.containsMatchIn(code)) {
                issues += "$path: missing BydCloseButton or BydModalHeader"
            }
        }

        val editorDialogPath = "ui/automation/AutomationEditorDialog.kt"
        val editorDialogCode = stripComments(readGuardedFile(editorDialogPath))
        if (PLATFORM_PICKER_IMPORT_REGEX.containsMatchIn(editorDialogCode) ||
            PLATFORM_PICKER_REGEX.containsMatchIn(editorDialogCode)
        ) {
            issues += "$editorDialogPath: must use Material 3 date/time pickers instead of android.app"
        }

        assertTrue(
            "Batch 3 Design System v5 invariants failed:\n${issues.joinToString("\n")}",
            issues.isEmpty()
        )
    }

    @Test
    fun `Batch 4 dialogs, TripTemperatureScreen, TechTyres, and TripsScreen BarChart meet Design System v5 invariants`() {
        val issues = mutableListOf<String>()

        for (path in BATCH_4_CLOSE_DIALOGS) {
            val code = stripComments(readGuardedFile(path))
            if (!CLOSE_CONTROL_REGEX.containsMatchIn(code)) {
                issues += "$path: missing BydCloseButton or BydModalHeader"
            }
        }

        val tripTempPath = "ui/trips/TripTemperatureScreen.kt"
        val tripTempCode = stripComments(readGuardedFile(tripTempPath))
        if (!BACK_CONTROL_REGEX.containsMatchIn(tripTempCode)) {
            issues += "$tripTempPath: missing BydBackButton or SectionBackRow"
        }
        if (tripTempCode.contains("\"‹\"")) {
            issues += "$tripTempPath: must not contain literal \"‹\""
        }

        val techTyresPath = "ui/tech/TechTyres.kt"
        val techTyresCode = stripComments(readGuardedFile(techTyresPath))
        if (LEGACY_CAR_TOP_DRAWABLE_REGEX.containsMatchIn(techTyresCode)) {
            issues += "$techTyresPath: must not reference R.drawable.ic_tech_car_top"
        }

        val tripsScreenPath = "ui/trips/TripsScreen.kt"
        val tripsScreenCode = stripComments(readGuardedFile(tripsScreenPath))
        val hexMatch = BARCHART_LEGACY_HEX_REGEX.find(tripsScreenCode)
        if (hexMatch != null) {
            issues += "$tripsScreenPath: must not contain hardcoded BarChart hex ${hexMatch.value}"
        }

        assertTrue(
            "Batch 4 Design System v5 invariants failed:\n${issues.joinToString("\n")}",
            issues.isEmpty()
        )
    }

    private fun allUiSourceFiles(): List<String> {
        val files = mutableListOf<String>()
        for (dirName in listOf("ui", "split")) {
            val dir = File(sourceRoot, dirName)
            assertTrue("Expected directory does not exist: ${dir.path}", dir.isDirectory)
            dir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .map { it.relativeTo(sourceRoot).invariantSeparatorsPath }
                .filterNot { it.startsWith("ui/theme/") }
                .forEach { files += it }
        }
        val confirmOverlay = "data/automation/ConfirmOverlayManager.kt"
        assertTrue(
            "Expected file does not exist: ${File(sourceRoot, confirmOverlay).path}",
            File(sourceRoot, confirmOverlay).isFile
        )
        files += confirmOverlay
        val sorted = files.sorted()
        assertTrue(
            "Expected at least 100 UI/split Kotlin files, found ${sorted.size}",
            sorted.size >= 100
        )
        return sorted
    }

    private fun readGuardedFile(relativePath: String): String {
        val file = File(sourceRoot, relativePath)
        assertTrue("Guarded file does not exist: ${file.path}", file.isFile)
        return file.readText()
    }

    private fun collectViolations(relativePaths: List<String>, pattern: Regex): List<String> {
        val violations = mutableListOf<String>()
        for (relativePath in relativePaths) {
            val stripped = stripComments(readGuardedFile(relativePath))
            stripped.lines().forEachIndexed { index, line ->
                val match = pattern.find(line)
                if (match != null) {
                    violations += "$relativePath:${index + 1}: ${match.value.trim()} (${line.trim()})"
                }
            }
        }
        return violations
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
        out: StringBuilder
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
        val PHYSICAL_WHITE_BLACK_ALLOWLIST = setOf(
            // Physical black-on-white quiet zone required for QR scanner readability.
            "ui/components/QrCode.kt",
            // Physical white QR quiet-zone background behind raster QR drawables.
            "ui/settings/DonateDialog.kt",
            "split/SplitPillView.kt",
        )

        val BATCH_2_BACK_SUBSCREENS = listOf(
            "ui/settings/TariffPeriodsScreen.kt",
            "ui/debug/AgentChatScreen.kt",
            "ui/debug/VoiceJournalScreen.kt"
        )

        val BATCH_2_CLOSE_DIALOGS = listOf(
            "ui/settings/SettingsAppVoice.kt",
            "ui/places/PlaceEditDialog.kt",
            "ui/settings/ManualRangeTableDialog.kt",
            "ui/settings/DonateDialog.kt",
            "ui/settings/UpdateDialog.kt"
        )

        val BATCH_3_CLOSE_DIALOGS = listOf(
            "ui/automation/AutomationEditorDialog.kt",
            "ui/automation/AutomationJournalDialog.kt",
            "ui/automation/AutomationPickers.kt",
            "ui/setup/AssistantSetupScreen.kt"
        )

        val BATCH_4_CLOSE_DIALOGS = listOf(
            "ui/tech/DtcScanDialog.kt",
            "ui/tech/EcuFirmwareDialog.kt",
            "ui/tech/TyreIdsDialog.kt",
            "ui/charges/ChargeEditDialog.kt"
        )

        private const val LEGACY_COLOR_NAMES =
            "NavyDark|NavyDeep|NavyMid|CardSurface|CardSurfaceElevated|CardBorder|" +
                "AccentGreen|AccentBlue|AccentOrange|AccentTeal|" +
                "TextPrimary|TextSecondary|TextMuted|" +
                "SocGreen|SocYellow|SocRed|" +
                "ConsumptionGood|ConsumptionMid|ConsumptionBad|" +
                "ChartGrid|NavBarBackground|NavIndicator"

        val FORBIDDEN_IMPORT_REGEX = Regex(
            """import\s+com\.bydmate\.app\.ui\.theme\.(?:\*|(?:$LEGACY_COLOR_NAMES)\b)"""
        )

        val LEGACY_COLOR_VAL_REGEX = Regex("""\bval\s+(?:$LEGACY_COLOR_NAMES)\b""")

        val MODAL_BOTTOM_SHEET_REGEX = Regex("""\bModalBottomSheet\b""")

        val LEGACY_CAR_TOP_DRAWABLE_REGEX = Regex("""\bR\.drawable\.ic_tech_car_top\b""")

        val BARCHART_LEGACY_HEX_REGEX = Regex(
            """\b0x(?:FF64748B|FF1D2940|FF4ADE80|FF94A3B8|FF2A3A52)\b""",
            RegexOption.IGNORE_CASE
        )

        val RAW_HEX_COLOR_REGEX = Regex("""\bColor\s*\(\s*0x[0-9A-Fa-f]+""")

        val RAW_WHITE_BLACK_REGEX = Regex("""\bColor\.(White|Black)\b""")

        val CLOSE_CONTROL_REGEX = Regex("""\b(BydCloseButton|BydModalHeader)\b""")

        val BACK_CONTROL_REGEX = Regex("""\b(BydBackButton|SectionBackRow)\b""")

        val PRIMARY_COLOR_DECL_REGEX = Regex("""\bval\s+PrimaryColor\b""")

        val DISMISS_ON_CARD_TAP_DEFAULT_TRUE_REGEX = Regex(
            """dismissOnCardTap\s*:\s*Boolean\s*=\s*true"""
        )

        val PLATFORM_PICKER_REGEX = Regex(
            """\bandroid\.app\.(DatePickerDialog|TimePickerDialog)\b"""
        )

        val PLATFORM_PICKER_IMPORT_REGEX = Regex(
            """import\s+android\.app\.(DatePickerDialog|TimePickerDialog)\b"""
        )
    }
}
