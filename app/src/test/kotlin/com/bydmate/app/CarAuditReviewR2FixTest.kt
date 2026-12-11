package com.bydmate.app

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentTools
import com.bydmate.app.agent.agentTools
import com.bydmate.app.data.docs.ChangelogDoc
import com.bydmate.app.data.docs.ChangelogGroup
import com.bydmate.app.data.docs.ChangelogGroupKind
import com.bydmate.app.data.docs.ChangelogRelease
import com.bydmate.app.data.docs.DocLanguage
import com.bydmate.app.data.docs.InAppDocsRepository
import com.bydmate.app.data.headunit.HuMetricsParser
import com.bydmate.app.data.headunit.HuProcessInfo
import com.bydmate.app.data.headunit.HuProcessSort
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.diagnostics.LogRecorder
import com.bydmate.app.ui.theme.DayNightSource
import com.bydmate.app.ui.theme.ThemeMode
import com.bydmate.app.ui.theme.ThemeModeController
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * RED tests for Codex Round 2 review findings (R2-01..R2-14).
 * Compiles cleanly against 04c0c264 and fails RED on every target assertion until fixed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
@Suppress("LargeClass", "TooManyFunctions")
class CarAuditReviewR2FixTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val activeScopes = mutableListOf<CoroutineScope>()
    private val startedControllers = mutableListOf<ThemeModeController>()
    private var savedUiMode: Int = 0

    private val sourceRoot: File by lazy {
        listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app source root from user.dir=${System.getProperty("user.dir")}")
    }

    @Before
    fun setUp() {
        savedUiMode = app.resources.configuration.uiMode
        clearLocalePrefs()
    }

    @After
    fun tearDown() {
        for (controller in startedControllers) {
            controller.stop()
        }
        startedControllers.clear()
        for (scope in activeScopes) {
            scope.cancel()
        }
        activeScopes.clear()
        setAppNightMode(savedUiMode)
        clearLocalePrefs()
    }

    // ── R2-01 (C1): Unreleased-only changelog ───────────────────────────────

    @Test
    fun `R2-01 C1 get_app_changelog returns error when only Unreleased exists unless explicitly requested`() =
        runTest {
            val doc = changelogDocWithVersions("Unreleased")
            val tools = agentToolsWithChangelog(doc)

            for (argsJson in listOf("{}", """{"version":"latest"}""", """{"version":"current"}""")) {
                val out = JSONObject(tools.execute(AgentToolCall("1", "get_app_changelog", argsJson)))
                assertTrue(
                    "Expected non-blank error for $argsJson when only Unreleased exists: $out",
                    out.optString("error").isNotBlank(),
                )
                val hasUnreleased = out.has("releases") && (0 until out.getJSONArray("releases").length()).any { idx ->
                    out.getJSONArray("releases").getJSONObject(idx).optString("version")
                        .equals("Unreleased", ignoreCase = true)
                }
                assertFalse(
                    "Must not return Unreleased in releases for $argsJson: $out",
                    hasUnreleased,
                )
            }

            val explicit = JSONObject(
                tools.execute(AgentToolCall("4", "get_app_changelog", """{"version":"Unreleased"}""")),
            )
            val explicitReleases = explicit.getJSONArray("releases")
            assertEquals(1, explicitReleases.length())
            assertEquals("Unreleased", explicitReleases.getJSONObject(0).getString("version"))
        }

    // ── R2-02 (C4): Non-integer count rejection ─────────────────────────────

    @Test
    fun `R2-02 C4 get_app_changelog rejects non-integer counts and defaults to 1 while integer 2 works`() =
        runTest {
            val doc = changelogDocWithVersions("4.7.1", "4.7.0", "4.6.0")
            val tools = agentToolsWithChangelog(doc)

            for (argsJson in listOf("""{"count": 2.7}""", """{"count": "2.7"}""")) {
                val out = JSONObject(tools.execute(AgentToolCall("1", "get_app_changelog", argsJson)))
                val releases = out.getJSONArray("releases")
                assertEquals(
                    "Non-integer $argsJson must default to 1 release instead of truncating: $out",
                    1,
                    releases.length(),
                )
            }

            val validOut = JSONObject(tools.execute(AgentToolCall("2", "get_app_changelog", """{"count": 2}""")))
            assertEquals(2, validOut.getJSONArray("releases").length())
        }

    // ── R2-03 (C10): Cold-start flicker & out-of-order carsettings reads ────

    @Test
    fun `R2-03 C10 ThemeModeController avoids flicker before warmup completes and discards stale out-of-order reads`() =
        runBlocking {
            val coldStartError = runColdStartBeforeWarmupCheck()
            val outOfOrderError = runOutOfOrderCarSettingsCheck()
            val failures = listOfNotNull(coldStartError, outOfOrderError)
            assertTrue(failures.joinToString("\n"), failures.isEmpty())
        }

    // ── R2-04 (C13): tableNestedScroll checks available.y ─────────────────

    @Test
    fun `R2-04 C13 SettingsStatusMonitor tableNestedScroll checks available y in onPostScroll and onPostFling`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        val procSection = sliceBetween(src, "private fun HuTopProcessesTable(", "private fun HuProcessRow(")
        val nestedBody = sliceBetween(procSection, "val tableNestedScroll", "Surface(")
        val postScroll = sliceBetween(nestedBody, "override fun onPostScroll", "override suspend fun onPostFling")
        val postFling = nestedBody.substringAfter("override suspend fun onPostFling")

        assertTrue("onPostScroll must still reference consumed.y", postScroll.contains("consumed.y"))
        assertTrue("onPostFling must still reference consumed.y", postFling.contains("consumed.y"))

        val availableZeroCheck = Regex("""available\.y\s*(?:==|!=)\s*0(?:\.0*)?f?""")
        val swallowsScroll = Regex("""Offset\s*\(\s*0f?\s*,\s*available\.y\s*\)""").containsMatchIn(postScroll)
        val swallowsFling = Regex("""Velocity\s*\(\s*0f?\s*,\s*available\.y\s*\)""").containsMatchIn(postFling)

        assertTrue(
            "onPostScroll must check available.y (or return Offset.Zero when available.y != 0f): $postScroll",
            !swallowsScroll || availableZeroCheck.containsMatchIn(postScroll),
        )
        assertTrue(
            "onPostFling must check available.y (or return Velocity.Zero when available.y != 0f): $postFling",
            !swallowsFling || availableZeroCheck.containsMatchIn(postFling),
        )
    }

    // ── R2-05 (C15): Synthetic fallback flag, CPU sort, and UI markers ────

    @Test
    fun `R2-05 C15 HuProcessInfo exposes isSyntheticFallback, ranks below measured 0pct CPU, and renders em-dash plus PSS`() {
        assertTrue(
            "HuProcessInfo must declare isSyntheticFallback field",
            HuProcessInfo::class.java.declaredFields.any { it.name == "isSyntheticFallback" },
        )

        val sorted = HuMetricsParser.prepareProcessList(
            processes = listOf(
                HuProcessInfo(
                    pid = 100,
                    name = "com.other.app",
                    cpuPercent = 0.0,
                    rssMb = 50,
                    displayLabel = "Other App",
                ),
            ),
            appPackageName = "com.bydmate.app",
            appDisplayLabel = "BYDMate",
            appPssMb = 600,
            appPid = 9001,
            sortBy = HuProcessSort.CPU,
        )
        assertEquals(
            "Measured 0.0% CPU process (pid=100) must rank before unmeasured synthetic BYDMate (pid=9001), got $sorted",
            100,
            sorted.first().pid,
        )

        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        val rowSection = sliceBetween(src, "private fun HuProcessRow(", "private fun thermalStatusLabel(")
        assertTrue("HuProcessRow must inspect isSyntheticFallback", rowSection.contains("isSyntheticFallback"))
        assertTrue("HuProcessRow must render em-dash for unmeasured CPU", rowSection.contains("\"—\""))
        assertTrue("HuProcessRow must render PSS label for synthetic RAM", rowSection.contains("PSS"))
    }

    // ── R2-06 (C17): Table header vs row horizontal padding alignment ───────

    @Test
    fun `R2-06 C17 HuTopProcessesTable header end padding plus box horizontal padding matches HuProcessRow 12dp`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        val procSection = sliceBetween(src, "private fun HuTopProcessesTable(", "private fun HuProcessRow(")
        val rowSection = sliceBetween(src, "private fun HuProcessRow(", "private fun thermalStatusLabel(")

        val headerRow = sliceBetween(procSection, "Row(", "settings_hu_col_process")
        val headerEndDp = extractEndPaddingDp(headerRow)
        assertNotNull("Could not parse header Row end/horizontal padding in: $headerRow", headerEndDp)

        val ramHeaderBox = sliceBetween(procSection, "val ramSelected", "HorizontalDivider(")
        val ramBoxHorizDp = extractHorizontalPaddingDp(ramHeaderBox) ?: 0

        val rowModifierBlock = sliceBetween(rowSection, "Row(", "horizontalArrangement")
        val rowHorizDp = extractHorizontalPaddingDp(rowModifierBlock) ?: extractEndPaddingDp(rowModifierBlock)
        assertNotNull("Could not parse HuProcessRow horizontal padding in: $rowModifierBlock", rowHorizDp)

        assertEquals(
            "Header end ($headerEndDp.dp) + RAM Box horizontal ($ramBoxHorizDp.dp) must match HuProcessRow ($rowHorizDp.dp)",
            rowHorizDp!!,
            headerEndDp!! + ramBoxHorizDp,
        )
    }

    // ── R2-07 (C21): TrafficThreeColMinWidth >= 680.dp and title maxLines=2 ─

    @Test
    fun `R2-07 C21 TrafficThreeColMinWidth is at least 680dp and TrafficCard title allows 2 lines`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        val constants = parseDpOrIntConstants(src)
        val threshold = constants["TrafficThreeColMinWidth"]
        assertNotNull("Expected TrafficThreeColMinWidth constant in SettingsStatusMonitor.kt", threshold)
        assertTrue(
            "TrafficThreeColMinWidth must be >= 680.dp to avoid truncating 3-col titles, was $threshold.dp",
            threshold!! >= 680,
        )

        val trafficCard = sliceBetween(src, "private fun TrafficCard(", "private fun HeadUnitMonitorCard(")
        val titleBlock = sliceBetween(trafficCard, "text = spec.title", "text = spec.statusText")
        assertTrue(
            "TrafficCard title Text must allow maxLines = 2: $titleBlock",
            Regex("""maxLines\s*=\s*2\b""").containsMatchIn(titleBlock),
        )
    }

    // ── R2-08 (C23): HuMetricTile subtitle maxLines = 2 ─────────────────────

    @Test
    fun `R2-08 C23 HuMetricTile subtitle allows maxLines 2`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        val tileSection = sliceBetween(src, "private fun HuMetricTile(", "private fun HuTopProcessesTable(")
        val subtitleBlock = tileSection.substringAfter("if (!subtitle.isNullOrBlank())")
        assertTrue(
            "HuMetricTile subtitle Text must allow maxLines = 2: $subtitleBlock",
            Regex("""maxLines\s*=\s*2\b""").containsMatchIn(subtitleBlock),
        )
    }

    // ── R2-09 (C25): StatusMonitorViewModel synchronized seq check + publish ─

    @Test
    fun `R2-09 C25 StatusMonitorViewModel refreshLatestRecordedLog guards seq check and publish inside synchronized`() {
        val src = stripComments(readAppSource("ui/settings/StatusMonitorViewModel.kt"))
        val methodBody = sliceBetween(src, "fun refreshLatestRecordedLog(", "fun startLogDownload(")
        val syncIdx = methodBody.indexOf("synchronized(")
        assertTrue(
            "refreshLatestRecordedLog must guard seq check and publish inside synchronized(: $methodBody",
            syncIdx >= 0,
        )
        val syncBlock = extractFirstBraceBlock(methodBody, syncIdx)
        assertTrue(
            "synchronized block must check latestLogScanSeq: $syncBlock",
            syncBlock.contains("latestLogScanSeq"),
        )
        assertTrue(
            "synchronized block must assign _latestRecordedLog.value: $syncBlock",
            Regex("""_latestRecordedLog\.value\s*=""").containsMatchIn(syncBlock),
        )
    }

    // ── R2-10 (C26): LogRecorder preserves pre-existing colliding log files ─

    @Test
    fun `R2-10 C26 LogRecorder never overwrites or deletes pre-existing log files on exec or header failure`() =
        runBlocking {
            val saveDir = LogRecorder.candidateDirs(app).firstOrNull { dir ->
                (dir.exists() || dir.mkdirs()) && dir.canWrite()
            } ?: error("No writable candidateDir found for LogRecorder")

            val sentinel = "PREEXISTING_LOG_CONTENT"
            val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            val preExisting = mutableListOf<File>()
            val existingBefore = saveDir.listFiles().orEmpty().map { it.absolutePath }.toSet()

            try {
                val nowMs = System.currentTimeMillis()
                for (offsetSec in -1..2) {
                    val file = File(saveDir, "bydmate_logs_${fmt.format(Date(nowMs + offsetSec * 1_000L))}.txt")
                    file.writeText(sentinel)
                    preExisting += file
                }

                val execFailRecorder = LogRecorder(appContext = app) {
                    throw IOException("logcat failed")
                }
                val execResult = execFailRecorder.start { target ->
                    target.writeText("new header\n")
                }
                assertTrue("Expected StartResult.Failed on exec error, got $execResult", execResult is LogRecorder.StartResult.Failed)
                for (file in preExisting) {
                    assertTrue("Pre-existing file was deleted on exec failure: ${file.name}", file.exists())
                    assertEquals("Pre-existing file was overwritten on exec failure: ${file.name}", sentinel, file.readText())
                }

                val headerFailRecorder = LogRecorder(appContext = app) {
                    throw IOException("logcat failed")
                }
                val headerResult = headerFailRecorder.start { _ ->
                    throw IOException("header failed before opening")
                }
                assertTrue("Expected StartResult.Failed on header error, got $headerResult", headerResult is LogRecorder.StartResult.Failed)
                for (file in preExisting) {
                    assertTrue("Pre-existing file was deleted on header failure: ${file.name}", file.exists())
                    assertEquals("Pre-existing file was overwritten on header failure: ${file.name}", sentinel, file.readText())
                }
            } finally {
                preExisting.forEach { it.delete() }
                saveDir.listFiles().orEmpty()
                    .filter { it.name.startsWith("bydmate_logs_") && it.absolutePath !in existingBefore }
                    .forEach { it.delete() }
            }
        }

    // ── R2-11 (C27): WelcomeScreen steps all vertically scrollable ──────────

    @Test
    fun `R2-11 C27 WelcomeScreen LanguageStep TariffStep AdbStep and AutoStartStep all support verticalScroll`() {
        val src = stripComments(readAppSource("ui/welcome/WelcomeScreen.kt"))
        val steps = listOf(
            Triple("LanguageStep", sliceBetween(src, "private fun LanguageStep(", "private fun TariffStep("), "welcome_next_button"),
            Triple("TariffStep", sliceBetween(src, "private fun TariffStep(", "private fun AdbStep("), "welcome_next_button"),
            Triple("AdbStep", sliceBetween(src, "private fun AdbStep(", "private fun AutoStartStep("), "welcome_next_button"),
            Triple("AutoStartStep", sliceBetween(src, "private fun AutoStartStep(", "private fun SectionCard("), "welcome_finish_done"),
        )
        for ((name, body, buttonKey) in steps) {
            assertTrue("$name must use verticalScroll(", body.contains("verticalScroll("))
            assertTrue("$name must keep $buttonKey reachable", body.contains(buttonKey))
        }
    }

    // ── R2-12 (C32): TechRow value Text bounded with weight(fill = false) ───

    @Test
    fun `R2-12 C32 TechPanelScreen TechRow value Text includes weight with fill false while keeping single-line ellipsis`() {
        val src = stripComments(readAppSource("ui/tech/TechPanelScreen.kt"))
        val techRowBody = sliceBetween(src, "internal fun TechRow(", "internal fun PairRow(")
        val valueBlock = techRowBody.substringAfterLast("Text(")

        assertTrue(
            "TechRow value Text must use weight(..., fill = false) so long values cannot starve label: $valueBlock",
            Regex("""weight\s*\([^)]*fill\s*=\s*false""").containsMatchIn(valueBlock),
        )
        assertTrue(
            "TechRow value Text must keep maxLines = 1, softWrap = false, TextOverflow.Ellipsis: $valueBlock",
            Regex("""maxLines\s*=\s*1\b""").containsMatchIn(valueBlock) &&
                Regex("""softWrap\s*=\s*false\b""").containsMatchIn(valueBlock) &&
                valueBlock.contains("TextOverflow.Ellipsis"),
        )
    }

    // ── R2-13 (C37): LavaDonateCard QR size >= 172.dp ───────────────────────

    @Test
    fun `R2-13 C37 DonateDialog LavaDonateCard QR container size is at least 172dp`() {
        val src = stripComments(readAppSource("ui/settings/DonateDialog.kt"))
        val constants = parseDpOrIntConstants(src)
        val lavaCard = sliceBetween(src, "private fun LavaDonateCard(", "private fun UsdtDonateColumn(")
        val qrContainer = sliceBetween(lavaCard, "Row(", "QrCode(")
        val sizes = extractSizeDps(qrContainer, constants)

        assertTrue("Expected .size() on LavaDonateCard QR container in: $qrContainer", sizes.isNotEmpty())
        assertTrue(
            "LavaDonateCard QR container size must be >= 172.dp (target 180.dp), found $sizes",
            sizes.all { it >= 172 },
        )
    }

    // ── R2-14 (C38): DashboardScreen StatCard uses Surface + Alignment.Center

    @Test
    fun `R2-14 C38 DashboardScreen StatCard uses Surface and Alignment Center without fillMaxHeight`() {
        val dashSrc = stripComments(readAppSource("ui/dashboard/DashboardScreen.kt"))
        val statCardBody = sliceBetween(dashSrc, "internal fun StatCard(", "private fun PlaceholderText(")

        assertTrue(
            "StatCard must use Surface( so stretched KPI tiles center content cleanly: $statCardBody",
            statCardBody.contains("Surface("),
        )
        assertTrue(
            "StatCard must use Alignment.Center to vertically center stretched tiles: $statCardBody",
            statCardBody.contains("Alignment.Center"),
        )
        assertFalse(
            "StatCard must not call fillMaxHeight() internally",
            statCardBody.contains("fillMaxHeight()"),
        )
    }

    // ── R2-03 Behavioral Sub-Checks ─────────────────────────────────────────

    private suspend fun runColdStartBeforeWarmupCheck(): String? {
        val queryEntered = CountDownLatch(1)
        val releaseQuery = CountDownLatch(1)
        val queryNum = AtomicInteger(0)
        val provider = gatedCarSettingsProvider {
            if (queryNum.incrementAndGet() == 1) {
                queryEntered.countDown()
                releaseQuery.await(5, TimeUnit.SECONDS)
            }
            "2" to "0"
        }
        ShadowContentResolver.registerProviderInternal("carsettings", provider)

        val prefs = LocalePreferences(app)
        prefs.setThemeMode(ThemeMode.DARK)
        setAppNightMode(Configuration.UI_MODE_NIGHT_NO)

        val controller = ThemeModeController(app, prefs, newHelperClientReturningNull())
            .also { startedControllers += it }
        val scope = newScope()
        val observedDark = CopyOnWriteArrayList<Boolean>()
        val collector = scope.launch(Dispatchers.Unconfined) {
            controller.isDark.collect { observedDark += it }
        }
        try {
            controller.start(scope)
            if (!queryEntered.await(2, TimeUnit.SECONDS)) {
                return "Sub-check 1: cold-start carsettings query did not start in time"
            }

            controller.setMode(ThemeMode.AUTO)
            observedDark += controller.isDark.value
            delay(100L)
            releaseQuery.countDown()
            waitUntil(2_000L) {
                controller.isDark.value && controller.decision.value.source == DayNightSource.CAR_SETTINGS_FIXED
            }
            delay(100L)

            return if (!observedDark.all { it } || !controller.isDark.value) {
                "Sub-check 1: DARK -> AUTO before warmup dipped to light ($observedDark, decision=${controller.decision.value})"
            } else {
                null
            }
        } finally {
            releaseQuery.countDown()
            collector.cancel()
            controller.stop()
            scope.cancel()
        }
    }

    private suspend fun runOutOfOrderCarSettingsCheck(): String? {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondCompleted = CountDownLatch(1)
        val queryNum = AtomicInteger(0)
        val provider = gatedCarSettingsProvider {
            if (queryNum.incrementAndGet() == 1) {
                firstEntered.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                "1" to "0" // stale Day
            } else {
                secondCompleted.countDown()
                "2" to "0" // newer Night
            }
        }
        ShadowContentResolver.registerProviderInternal("carsettings", provider)

        val prefs = LocalePreferences(app)
        prefs.setThemeMode(ThemeMode.DARK)
        setAppNightMode(Configuration.UI_MODE_NIGHT_NO)

        val controller = ThemeModeController(app, prefs, newHelperClientReturningNull())
            .also { startedControllers += it }
        val scope = newScope()
        try {
            controller.start(scope)
            if (!firstEntered.await(2, TimeUnit.SECONDS)) {
                return "Sub-check 2: 1st carsettings query did not start in time"
            }

            controller.setMode(ThemeMode.AUTO)
            if (!secondCompleted.await(2, TimeUnit.SECONDS)) {
                return "Sub-check 2: 2nd carsettings query did not complete in time"
            }
            val settledNight = waitUntil(2_000L) {
                controller.isDark.value && controller.decision.value.source == DayNightSource.CAR_SETTINGS_FIXED
            }
            if (!settledNight) {
                return "Sub-check 2: 2nd query did not settle Night (isDark=${controller.isDark.value}, decision=${controller.decision.value})"
            }

            releaseFirst.countDown()
            delay(250L)

            return if (!controller.isDark.value) {
                "Sub-check 2: stale 1st carsettings Day response overwrote newer Night (decision=${controller.decision.value})"
            } else {
                null
            }
        } finally {
            releaseFirst.countDown()
            controller.stop()
            scope.cancel()
        }
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private fun gatedCarSettingsProvider(
        onQuery: () -> Pair<String, String>,
    ): ContentProvider = object : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val (screenMode, dayOrNight) = onQuery()
            return MatrixCursor(arrayOf("key", "value")).apply {
                addRow(arrayOf("sys_screen_mode", screenMode))
                addRow(arrayOf("sys_day_or_night", dayOrNight))
            }
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    private fun clearLocalePrefs() {
        app.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun setAppNightMode(uiMode: Int) {
        val config = Configuration(app.resources.configuration)
        config.uiMode = uiMode
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(config, app.resources.displayMetrics)
    }

    private fun newScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default).also { activeScopes += it }

    private suspend fun waitUntil(timeoutMs: Long = 3_500L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            delay(25L)
        }
        return condition()
    }

    private fun newHelperClientReturningNull(): HelperClient =
        mockk<HelperClient>(relaxed = true).also {
            coEvery { it.readBatch(any()) } returns null
        }

    private fun agentToolsWithChangelog(doc: ChangelogDoc): AgentTools {
        val docs = mockk<InAppDocsRepository>(relaxed = true)
        coEvery { docs.loadChangelog(any()) } returns doc
        return agentTools(context = app).also {
            it.injectV5Features(
                themeController = mockk(relaxed = true),
                headUnitMonitor = mockk(relaxed = true),
                inAppDocs = docs,
            )
        }
    }

    private fun changelogDocWithVersions(vararg versions: String): ChangelogDoc = ChangelogDoc(
        lang = DocLanguage.RU,
        releases = versions.mapIndexed { idx, ver ->
            ChangelogRelease(
                version = ver,
                date = if (ver.equals("Unreleased", ignoreCase = true)) "" else "2026-12-0${(9 - idx).coerceAtLeast(1)}",
                groups = listOf(
                    ChangelogGroup(ChangelogGroupKind.ADDED, "Новое", listOf("Изменение $ver")),
                ),
            )
        },
    )

    private fun parseDpOrIntConstants(source: String): Map<String, Int> {
        val map = mutableMapOf<String, Int>()
        Regex("""(?:const\s+)?val\s+([A-Za-z0-9_]+)\s*=\s*(\d+)(?:\.dp)?""").findAll(source).forEach { m ->
            map[m.groupValues[1]] = m.groupValues[2].toInt()
        }
        return map
    }

    private fun extractSizeDps(section: String, constants: Map<String, Int>): List<Int> {
        val result = mutableListOf<Int>()
        Regex("""\.size\s*\(\s*([A-Za-z0-9_]+)(?:\.dp)?\s*\)""").findAll(section).forEach { m ->
            val token = m.groupValues[1]
            val value = token.toIntOrNull() ?: constants[token]
            if (value != null) result += value
        }
        return result
    }

    private fun extractEndPaddingDp(section: String): Int? =
        Regex("""padding\s*\([^)]*end\s*=\s*(\d+)\.dp""").find(section)?.groupValues?.get(1)?.toIntOrNull()
            ?: extractHorizontalPaddingDp(section)

    private fun extractHorizontalPaddingDp(section: String): Int? =
        Regex("""padding\s*\([^)]*horizontal\s*=\s*(\d+)\.dp""").find(section)?.groupValues?.get(1)?.toIntOrNull()

    private fun extractFirstBraceBlock(source: String, startFrom: Int): String {
        val openIdx = source.indexOf('{', startFrom)
        if (openIdx < 0) return ""
        var depth = 0
        for (i in openIdx until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(openIdx, i + 1)
                }
            }
        }
        return source.substring(openIdx)
    }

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

    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            i = when {
                source.startsWith("//", i) -> {
                    val nl = source.indexOf('\n', i + 2)
                    if (nl == -1) source.length else nl
                }
                source.startsWith("/*", i) -> skipBlockComment(source, i, out)
                source.startsWith("\"\"\"", i) -> {
                    val close = source.indexOf("\"\"\"", i + 3)
                    val end = if (close == -1) source.length else close + 3
                    out.append(source, i, end)
                    end
                }
                source[i] == '"' || source[i] == '\'' -> copyQuotedLiteral(source, i, source[i], out)
                else -> {
                    out.append(source[i])
                    i + 1
                }
            }
        }
        return out.toString()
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
}
