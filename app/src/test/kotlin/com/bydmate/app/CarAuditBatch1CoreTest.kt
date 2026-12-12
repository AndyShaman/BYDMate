package com.bydmate.app

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteException
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentTools
import com.bydmate.app.agent.agentTools
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.docs.ChangelogDoc
import com.bydmate.app.data.docs.ChangelogGroup
import com.bydmate.app.data.docs.ChangelogGroupKind
import com.bydmate.app.data.docs.ChangelogRelease
import com.bydmate.app.data.docs.DocLanguage
import com.bydmate.app.data.docs.InAppDocsRepository
import com.bydmate.app.data.headunit.HeadUnitMonitorRepository
import com.bydmate.app.data.headunit.HuMetricsParser
import com.bydmate.app.data.headunit.HuMetricsSnapshot
import com.bydmate.app.data.headunit.HuMonitorSource
import com.bydmate.app.data.headunit.HuProcessInfo
import com.bydmate.app.data.headunit.HuProcessSort
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.diagnostics.LogRecorder
import com.bydmate.app.ui.settings.AppearanceViewModel
import com.bydmate.app.ui.theme.DayNightSource
import com.bydmate.app.ui.theme.ThemeMode
import com.bydmate.app.ui.theme.ThemeModeController
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Batch 1 RED tests for live car audit core fixes:
 * 1) ThemeModeController `key`-first carsettings query + `name` fallback + `stop()` lifecycle
 *    and AppearanceViewModel direct `setMode()` invocation (R8-safe).
 * 2) HuMetricsSnapshot disk storage fields, 40-process `top` cap, `prepareProcessList` CPU/RAM
 *    sorting & embedded BYDMate entry, and `buildDegradedSnapshot` storage forwarding.
 * 3) `LogRecorder.findLatestLogFile` auto-discovery of non-empty `bydmate_logs_*.txt` files.
 * 4) Voice agent `get_app_changelog` tool + `get_app_status` storage fields.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
@Suppress("LargeClass", "TooManyFunctions")
class CarAuditBatch1CoreTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val activeScopes = mutableListOf<CoroutineScope>()
    private val startedControllers = mutableListOf<ThemeModeController>()
    private var savedUiMode: Int = 0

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

    // ── 1. Theme switching & DiLink carsettings ─────────────────────────────

    @Test
    fun `AppearanceViewModel setThemeMode calls ThemeModeController setMode directly without relying on listener`() {
        val prefs = LocalePreferences(app)
        prefs.setThemeMode(ThemeMode.AUTO)

        // Real controller WITHOUT start() — no SharedPreferences listener is registered at all.
        val controller = ThemeModeController(app, prefs, newHelperClientReturningNull())
        val bgStore = mockk<DashboardBackgroundStore>(relaxed = true)
        val vm = AppearanceViewModel(prefs, controller, bgStore)

        vm.setThemeMode(ThemeMode.LIGHT)
        assertEquals(ThemeMode.LIGHT, controller.mode.value)
        assertFalse("LIGHT must set controller.isDark to false immediately without listener", controller.isDark.value)
        assertEquals(ThemeMode.LIGHT, vm.themeMode.value)
        assertFalse(vm.isDark.value)

        vm.setThemeMode(ThemeMode.DARK)
        assertEquals(ThemeMode.DARK, controller.mode.value)
        assertTrue("DARK must set controller.isDark to true immediately without listener", controller.isDark.value)
        assertEquals(ThemeMode.DARK, vm.themeMode.value)
        assertTrue(vm.isDark.value)

        // Also verify direct delegation via mockk so AppearanceViewModel cannot bypass setMode.
        val mockController = mockk<ThemeModeController>(relaxed = true)
        val mockVm = AppearanceViewModel(prefs, mockController, bgStore)
        mockVm.setThemeMode(ThemeMode.LIGHT)
        verify(exactly = 1) { mockController.setMode(ThemeMode.LIGHT) }
    }

    @Test
    fun `ThemeModeController stop unregisters SharedPreferences listener and ContentObservers`() = runBlocking {
        val provider = FakeCarSettingsProvider(mode = FakeCarSettingsProvider.Mode.KEY_ONLY)
        ShadowContentResolver.registerProviderInternal("carsettings", provider)

        val prefs = LocalePreferences(app)
        prefs.setThemeMode(ThemeMode.DARK)
        setAppNightMode(Configuration.UI_MODE_NIGHT_YES)

        val controller = ThemeModeController(app, prefs, newHelperClientReturningNull())
            .also { startedControllers += it }
        controller.start(newScope())
        assertTrue(waitUntil(2_000L) { controller.mode.value == ThemeMode.DARK && controller.isDark.value })

        controller.stop()
        val queriesBeforeNotify = provider.queryCount.get()

        // External SharedPreferences mutation must not reach the stopped controller.
        prefs.setThemeMode(ThemeMode.LIGHT)
        // ContentObserver notification must also be ignored once stopped.
        provider.screenMode = "1"
        app.contentResolver.notifyChange(Uri.parse("content://carsettings/global/sys_screen_mode"), null)
        delay(200L)

        assertEquals("Stopped controller must not mutate mode on external pref change", ThemeMode.DARK, controller.mode.value)
        assertTrue("Stopped controller must remain dark on external pref change", controller.isDark.value)
        assertEquals(
            "Stopped controller must unregister carsettings ContentObservers",
            queriesBeforeNotify,
            provider.queryCount.get(),
        )
    }

    @Test
    fun `ThemeModeController refreshCarSettings queries key column first on Leopard 3 DiLink 5`() = runBlocking {
        val provider = FakeCarSettingsProvider(
            mode = FakeCarSettingsProvider.Mode.KEY_ONLY,
            screenMode = "1",
            dayOrNight = "0",
        )
        ShadowContentResolver.registerProviderInternal("carsettings", provider)

        LocalePreferences(app).setThemeMode(ThemeMode.AUTO)
        setAppNightMode(Configuration.UI_MODE_NIGHT_YES)

        val controller = ThemeModeController(app, LocalePreferences(app), newHelperClientReturningNull())
            .also { startedControllers += it }
        controller.start(newScope())

        assertTrue(
            "Expected CAR_SETTINGS_FIXED Day (isDark=false) via 'key' column, diag=${ThemeModeController.diagnosticsLine()}",
            waitUntil(2_500L) {
                !controller.isDark.value && controller.decision.value.source == DayNightSource.CAR_SETTINGS_FIXED
            },
        )
        assertTrue("First carsettings query must use 'key' column", provider.queriedProjections.isNotEmpty())
        assertEquals(listOf("key", "value"), provider.queriedProjections.first())
    }

    @Test
    fun `ThemeModeController refreshCarSettings falls back to legacy name column when key column is absent`() = runBlocking {
        val provider = FakeCarSettingsProvider(
            mode = FakeCarSettingsProvider.Mode.NAME_ONLY,
            screenMode = "1",
            dayOrNight = "0",
        )
        ShadowContentResolver.registerProviderInternal("carsettings", provider)

        LocalePreferences(app).setThemeMode(ThemeMode.AUTO)
        setAppNightMode(Configuration.UI_MODE_NIGHT_YES)

        val controller = ThemeModeController(app, LocalePreferences(app), newHelperClientReturningNull())
            .also { startedControllers += it }
        controller.start(newScope())

        assertTrue(
            "Expected fallback to 'name' column -> CAR_SETTINGS_FIXED Day (isDark=false), diag=${ThemeModeController.diagnosticsLine()}",
            waitUntil(2_500L) {
                !controller.isDark.value && controller.decision.value.source == DayNightSource.CAR_SETTINGS_FIXED
            },
        )
        assertTrue(provider.queriedProjections.size >= 2)
        assertEquals(listOf("key", "value"), provider.queriedProjections[0])
        assertEquals(listOf("name", "value"), provider.queriedProjections[1])
    }

    // ── 2. Head-unit Storage + 40 Processes + CPU/RAM Sort + Embedded BYDMate

    @Test
    fun `HuMetricsSnapshot computes storageUsedMb and storageUsedPercent with safe zero defaults`() {
        val defaultSnap = HuMetricsSnapshot(
            source = HuMonitorSource.HELPER_DAEMON,
            cpuPercent = 12,
            cpuTempC = 45.0,
            memTotalMb = 12_000,
            memUsedMb = 4_000,
            memAvailableMb = 8_000,
            appPssMb = 180,
            thermalStatus = 0,
            updatedAtMs = 1_000L,
        )
        assertEquals(0L, defaultSnap.storageTotalMb)
        assertEquals(0L, defaultSnap.storageFreeMb)
        assertEquals(0L, defaultSnap.storageUsedMb)
        assertEquals(0, defaultSnap.storageUsedPercent)

        val leopardSnap = defaultSnap.copy(
            storageTotalMb = 183 * 1024L,
            storageFreeMb = 151 * 1024L,
        )
        assertEquals(32 * 1024L, leopardSnap.storageUsedMb)
        assertEquals(17, leopardSnap.storageUsedPercent)

        val clampedSnap = defaultSnap.copy(storageTotalMb = 100L, storageFreeMb = 150L)
        assertEquals(0L, clampedSnap.storageUsedMb)
        assertEquals(0, clampedSnap.storageUsedPercent)
    }

    @Test
    fun `HuMetricsParser DEFAULT_MAX_TOP_PROCESSES is at least 40 and keeps 35 toybox lines`() {
        assertTrue(
            "DEFAULT_MAX_TOP_PROCESSES must be >= 40, was ${HuMetricsParser.DEFAULT_MAX_TOP_PROCESSES}",
            HuMetricsParser.DEFAULT_MAX_TOP_PROCESSES >= 40,
        )

        val header = """
            Tasks: 312 total,   1 running, 311 sleeping,   0 stopped,   0 zombie
              PID USER         PR  NI VIRT  RES  SHR S[%CPU] %MEM     TIME+ ARGS
        """.trimIndent()
        val rows = (1..35).joinToString("\n") { idx ->
            val pid = 1000 + idx
            val cpu = String.format(java.util.Locale.US, "%.1f", 36.0 - idx * 0.5)
            val rssMb = 50 + idx * 4
            " $pid u0_a${100 + idx} 20 0 900M ${rssMb}M 40M S $cpu 1.0 0:10.00 com.example.app$idx"
        }

        val parsed = HuMetricsParser.parseTopProcesses("$header\n$rows")
        assertEquals(35, parsed.size)
        assertEquals(1001, parsed.first().pid)
        assertEquals(1035, parsed.last().pid)
    }

    @Test
    fun `HuMetricsParser prepareProcessList marks existing BYDMate without duplicating and embeds missing BYDMate`() {
        val other = HuProcessInfo(pid = 1234, name = "ru.yandex.yandexnavi", cpuPercent = 14.0, rssMb = 727, displayLabel = "Яндекс Навигатор")
        val existingSelf = HuProcessInfo(pid = 2001, name = "com.bydmate.app", cpuPercent = 6.2, rssMb = 410, displayLabel = "BYDMate")

        // Case A: BYDMate already in top output -> mark isSelfApp = true, do not duplicate.
        val withExisting = HuMetricsParser.prepareProcessList(
            processes = listOf(other, existingSelf),
            appPackageName = "com.bydmate.app",
            appDisplayLabel = "BYDMate",
            appPssMb = 583,
            appPid = 2001,
            sortBy = HuProcessSort.CPU,
        )
        assertEquals(2, withExisting.size)
        assertEquals(1, withExisting.count { it.isSelfApp })
        val markedSelf = withExisting.single { it.name == "com.bydmate.app" }
        assertTrue(markedSelf.isSelfApp)

        // Case B: BYDMate missing from top output (0% CPU) -> synthesize and embed once.
        val embeddedList = HuMetricsParser.prepareProcessList(
            processes = listOf(other),
            appPackageName = "com.bydmate.app",
            appDisplayLabel = "BYDMate",
            appPssMb = 583,
            appPid = 4455,
            sortBy = HuProcessSort.CPU,
        )
        assertEquals(2, embeddedList.size)
        assertEquals(1, embeddedList.count { it.isSelfApp })
        val embedded = embeddedList.single { it.isSelfApp }
        assertEquals(4455, embedded.pid)
        assertEquals("com.bydmate.app", embedded.name)
        assertEquals(0.0, embedded.cpuPercent, 0.001)
        assertEquals(583, embedded.rssMb)
        assertEquals("BYDMate", embedded.displayLabel)
    }

    @Test
    fun `HuMetricsParser prepareProcessList sorts by CPU and RAM with exact tie-breakers`() {
        val procs = listOf(
            HuProcessInfo(pid = 3002, name = "system_server", cpuPercent = 8.0, rssMb = 679, displayLabel = "system_server"),
            HuProcessInfo(pid = 1234, name = "ru.yandex.yandexnavi", cpuPercent = 12.0, rssMb = 727, displayLabel = "Yandex Navi"),
            HuProcessInfo(pid = 2222, name = "com.spotify.music", cpuPercent = 12.0, rssMb = 300, displayLabel = "Spotify"),
            HuProcessInfo(pid = 40, name = "com.tie.highpid", cpuPercent = 5.0, rssMb = 100, displayLabel = "TieHighPid"),
            HuProcessInfo(pid = 20, name = "com.tie.lowpid", cpuPercent = 5.0, rssMb = 100, displayLabel = "TieLowPid"),
        )

        // Case C: CPU sort (cpuPercent desc, rssMb desc, pid asc)
        val byCpu = HuMetricsParser.prepareProcessList(
            processes = procs,
            appPackageName = "com.bydmate.app",
            appDisplayLabel = "BYDMate",
            appPssMb = 695,
            appPid = 9001,
            sortBy = HuProcessSort.CPU,
        )
        assertEquals(
            listOf(1234, 2222, 3002, 20, 40, 9001),
            byCpu.map { it.pid },
        )

        // Case D: RAM sort (rssMb desc, cpuPercent desc, pid asc) — embedded BYDMate (695 MB) moves to #2.
        val ramProcs = listOf(
            HuProcessInfo(pid = 3002, name = "system_server", cpuPercent = 8.0, rssMb = 679, displayLabel = "system_server"),
            HuProcessInfo(pid = 1234, name = "ru.yandex.yandexnavi", cpuPercent = 14.0, rssMb = 727, displayLabel = "Yandex Navi"),
            HuProcessInfo(pid = 7001, name = "com.tie.lowcpu", cpuPercent = 1.0, rssMb = 300, displayLabel = "TieLowCpu"),
            HuProcessInfo(pid = 7002, name = "com.tie.highcpu", cpuPercent = 9.0, rssMb = 300, displayLabel = "TieHighCpu"),
            HuProcessInfo(pid = 90, name = "com.ram.highpid", cpuPercent = 2.0, rssMb = 100, displayLabel = "RamHighPid"),
            HuProcessInfo(pid = 30, name = "com.ram.lowpid", cpuPercent = 2.0, rssMb = 100, displayLabel = "RamLowPid"),
        )
        val byRam = HuMetricsParser.prepareProcessList(
            processes = ramProcs,
            appPackageName = "com.bydmate.app",
            appDisplayLabel = "BYDMate",
            appPssMb = 695,
            appPid = 9001,
            sortBy = HuProcessSort.RAM,
        )
        assertEquals(
            listOf(1234, 9001, 3002, 7002, 7001, 30, 90),
            byRam.map { it.pid },
        )
        assertTrue(byRam[1].isSelfApp)
    }

    @Test
    fun `HuMetricsParser buildDegradedSnapshot forwards disk storage fields`() {
        val snap = HuMetricsParser.buildDegradedSnapshot(
            memTotalMb = 12_000,
            memAvailableMb = 4_000,
            appPssMb = 142,
            thermalStatus = 1,
            storageTotalMb = 183 * 1024L,
            storageFreeMb = 151 * 1024L,
            nowMs = 1_700_000_000_000L,
        )
        assertEquals(HuMonitorSource.LOCAL_DEGRADED, snap.source)
        assertEquals(187_392L, snap.storageTotalMb)
        assertEquals(154_624L, snap.storageFreeMb)
        assertEquals(32_768L, snap.storageUsedMb)
        assertEquals(17, snap.storageUsedPercent)
    }

    // ── 3. Latest Diagnostic Log Auto-Discovery ─────────────────────────────

    @Test
    fun `LogRecorder findLatestLogFile returns newest non-empty bydmate_logs file and ignores empty or unrelated files`() {
        withTempDir { dir ->
            val older = File(dir, "bydmate_logs_20261103_073805.txt").apply {
                writeBytes(ByteArray(100) { 'a'.code.toByte() })
                setLastModified(1_700_000_100_000L)
            }
            val latest = File(dir, "bydmate_logs_20261204_162810.txt").apply {
                writeBytes(ByteArray(429) { 'b'.code.toByte() })
                setLastModified(1_700_000_200_000L)
            }
            File(dir, "bydmate_logs_20261209_090000.txt").apply {
                createNewFile() // 0 bytes — empty, MUST be ignored
                setLastModified(1_700_000_900_000L)
            }
            File(dir, "unrelated.txt").apply {
                writeBytes(ByteArray(999) { 'x'.code.toByte() })
                setLastModified(1_700_000_999_000L)
            }

            val found = LogRecorder.findLatestLogFile(listOf(dir))
            assertNotNull(found)
            assertEquals(latest.absolutePath, found!!.absolutePath)
            assertEquals("bydmate_logs_20261204_162810.txt", found.name)
            assertTrue(older.exists())
        }
    }

    @Test
    fun `LogRecorder findLatestLogFile prefers newer filename timestamp on equal mtime and handles missing or empty dirs`() {
        withTempDir { root ->
            val missingDir = File(root, "does-not-exist")
            val emptyDir = File(root, "empty").apply { mkdirs() }
            assertNull(LogRecorder.findLatestLogFile(listOf(missingDir, emptyDir)))
            assertNull(LogRecorder.findLatestLogFile(emptyList()))

            val dir1 = File(root, "dir1").apply { mkdirs() }
            val dir2 = File(root, "dir2").apply { mkdirs() }
            val sameMtime = 1_700_000_500_000L

            File(dir1, "bydmate_logs_20261103_073805.txt").apply {
                writeText("older log payload")
                setLastModified(sameMtime)
            }
            val newerByName = File(dir2, "bydmate_logs_20261204_162810.txt").apply {
                writeText("newer log payload")
                setLastModified(sameMtime)
            }

            val found = LogRecorder.findLatestLogFile(listOf(missingDir, dir1, dir2))
            assertEquals(newerByName.absolutePath, found?.absolutePath)
        }
    }

    // ── 4. Voice Agent get_app_changelog + get_app_status storage fields ────

    @Test
    fun `schemas include get_app_changelog with optional version and count within 15000 char budget`() = runTest {
        val schemas = newAgentTools().schemas()
        val serialized = schemas.toString()
        assertTrue("schemas len ${serialized.length} > 15000", serialized.length <= 15_000)

        val changelogSchema = findSchema(schemas, "get_app_changelog")
        assertNotNull("missing schema get_app_changelog", changelogSchema)

        val params = changelogSchema!!.getJSONObject("parameters")
        val props = params.getJSONObject("properties")
        assertEquals("string", props.getJSONObject("version").getString("type"))
        assertEquals("integer", props.getJSONObject("count").getString("type"))
        val required = params.optJSONArray("required") ?: JSONArray()
        assertEquals("version and count must be optional", 0, required.length())
    }

    @Test
    fun `get_app_changelog default returns latest release compactly within 1600 char budget`() = runTest {
        val docs = mockk<InAppDocsRepository>(relaxed = true)
        coEvery { docs.loadChangelog(any()) } returns sampleChangelogDoc()

        val tools = newAgentTools(inAppDocs = docs)
        val raw = tools.execute(AgentToolCall("1", "get_app_changelog", "{}"))
        assertTrue("get_app_changelog default exceeded 1600 chars: ${raw.length}", raw.length <= 1_600)

        val out = JSONObject(raw)
        assertTrue("current_version must be non-blank", out.optString("current_version").isNotBlank())
        assertTrue("lang must be non-blank", out.optString("lang").isNotBlank())

        val releases = out.getJSONArray("releases")
        assertEquals(1, releases.length())
        val latest = releases.getJSONObject(0)
        assertEquals("4.7.1", latest.getString("version"))
        assertEquals("2026-12-09", latest.getString("date"))
        assertTrue("latest release must include added items", latest.getJSONArray("added").length() > 0)
        assertTrue("latest release must include fixed items", latest.getJSONArray("fixed").length() > 0)
    }

    @Test
    fun `get_app_changelog resolves exact version with v prefix normalization and reports unknown version`() = runTest {
        val docs = mockk<InAppDocsRepository>(relaxed = true)
        coEvery { docs.loadChangelog(any()) } returns sampleChangelogDoc()
        val tools = newAgentTools(inAppDocs = docs)

        val exact = JSONObject(tools.execute(AgentToolCall("1", "get_app_changelog", """{"version":"4.7.1"}""")))
        assertEquals(1, exact.getJSONArray("releases").length())
        assertEquals("4.7.1", exact.getJSONArray("releases").getJSONObject(0).getString("version"))

        val prefixed = JSONObject(tools.execute(AgentToolCall("2", "get_app_changelog", """{"version":"v4.7.1"}""")))
        assertEquals(1, prefixed.getJSONArray("releases").length())
        assertEquals("4.7.1", prefixed.getJSONArray("releases").getJSONObject(0).getString("version"))

        val unknown = JSONObject(tools.execute(AgentToolCall("3", "get_app_changelog", """{"version":"9.9.9"}""")))
        assertTrue("unknown version must set not_found=true", unknown.getBoolean("not_found"))
        val available = unknown.getJSONArray("available_versions")
        assertTrue("available_versions must be non-empty", available.length() > 0)
        val versionList = (0 until available.length()).map { available.getString(it) }
        assertTrue("available_versions must list 4.7.1", "4.7.1" in versionList)
    }

    @Test
    fun `get_app_changelog count returns up to 3 releases clamped from 20 within 2400 char budget`() = runTest {
        val docs = mockk<InAppDocsRepository>(relaxed = true)
        coEvery { docs.loadChangelog(any()) } returns sampleChangelogDoc()
        val tools = newAgentTools(inAppDocs = docs)

        val threeRaw = tools.execute(AgentToolCall("1", "get_app_changelog", """{"count":3}"""))
        assertTrue("count=3 exceeded 2400 chars: ${threeRaw.length}", threeRaw.length <= 2_400)
        val three = JSONObject(threeRaw)
        assertEquals(3, three.getJSONArray("releases").length())

        val clampedRaw = tools.execute(AgentToolCall("2", "get_app_changelog", """{"count":20}"""))
        assertTrue("count=20 exceeded 2400 chars: ${clampedRaw.length}", clampedRaw.length <= 2_400)
        val clamped = JSONObject(clampedRaw)
        assertEquals("count=20 must clamp to max 3 releases", 3, clamped.getJSONArray("releases").length())
    }

    @Test
    fun `get_app_status with include_hu_load exposes storage_free_gb, storage_total_gb, and storage_used_percent`() = runTest {
        val headUnitMonitor = mockk<HeadUnitMonitorRepository>(relaxed = true)
        coEvery { headUnitMonitor.pollSnapshot(any()) } returns HuMetricsSnapshot(
            source = HuMonitorSource.HELPER_DAEMON,
            cpuPercent = 28,
            cpuTempC = 49.0,
            memTotalMb = 12_000,
            memUsedMb = 4_800,
            memAvailableMb = 7_200,
            appPssMb = 210,
            thermalStatus = 0,
            storageTotalMb = 187_392L,
            storageFreeMb = 154_624L,
            updatedAtMs = 1_700_000_000_000L,
        )
        val tools = newAgentTools(headUnitMonitor = headUnitMonitor)

        val out = JSONObject(tools.execute(AgentToolCall("1", "get_app_status", """{"include_hu_load":true}""")))
        val hu = out.getJSONObject("head_unit")
        assertTrue(hu.has("storage_free_gb"))
        assertTrue(hu.has("storage_total_gb"))
        assertTrue(hu.has("storage_used_percent"))
        assertEquals(151.0, hu.getDouble("storage_free_gb"), 0.2)
        assertEquals(183.0, hu.getDouble("storage_total_gb"), 0.2)
        assertEquals(17, hu.getInt("storage_used_percent"))
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private fun newAgentTools(
        headUnitMonitor: HeadUnitMonitorRepository = mockk(relaxed = true),
        inAppDocs: InAppDocsRepository = mockk(relaxed = true),
    ): AgentTools = agentTools(context = app).also {
        it.injectV5Features(
            themeController = mockk(relaxed = true),
            headUnitMonitor = headUnitMonitor,
            inAppDocs = inAppDocs,
        )
    }

    private fun findSchema(schemas: JSONArray, name: String): JSONObject? =
        (0 until schemas.length())
            .map { schemas.getJSONObject(it).getJSONObject("function") }
            .firstOrNull { it.getString("name") == name }

    private fun sampleChangelogDoc(): ChangelogDoc {
        val filler = List(12) { idx ->
            "Подробное описание пункта $idx для проверки компактного лимита контекста голосового помощника в длинном журнале изменений."
        }
        return ChangelogDoc(
            lang = DocLanguage.RU,
            releases = listOf(
                ChangelogRelease(
                    version = "4.7.1",
                    date = "2026-12-09",
                    groups = listOf(
                        ChangelogGroup(ChangelogGroupKind.ADDED, "Новое", listOf("Сортировка процессов по CPU и RAM") + filler),
                        ChangelogGroup(ChangelogGroupKind.FIXED, "Исправления", listOf("Переключение светлой и тёмной темы на Leopard 3") + filler),
                    ),
                ),
                ChangelogRelease(
                    version = "4.7.0",
                    date = "2026-12-01",
                    groups = listOf(
                        ChangelogGroup(ChangelogGroupKind.ADDED, "Новое", listOf("Монитор ресурсов ГУ") + filler),
                    ),
                ),
                ChangelogRelease(
                    version = "4.6.0",
                    date = "2026-11-20",
                    groups = listOf(
                        ChangelogGroup(ChangelogGroupKind.CHANGED, "Изменено", listOf("Обновлён голосовой ассистент") + filler),
                    ),
                ),
                ChangelogRelease(
                    version = "4.5.0",
                    date = "2026-11-10",
                    groups = listOf(
                        ChangelogGroup(ChangelogGroupKind.FIXED, "Исправления", listOf("Исправлен расчёт тарифов") + filler),
                    ),
                ),
                ChangelogRelease(
                    version = "4.4.0",
                    date = "2026-11-01",
                    groups = listOf(
                        ChangelogGroup(ChangelogGroupKind.ADDED, "Новое", listOf("Резервные копии") + filler),
                    ),
                ),
            ),
        )
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("car-audit-b1-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private class FakeCarSettingsProvider(
        private val mode: Mode,
        @Volatile var screenMode: String = "1",
        @Volatile var dayOrNight: String = "0",
    ) : ContentProvider() {
        enum class Mode { KEY_ONLY, NAME_ONLY }

        val queryCount = AtomicInteger(0)
        val queriedProjections = CopyOnWriteArrayList<List<String>>()

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            queryCount.incrementAndGet()
            queriedProjections += projection?.toList().orEmpty()
            val usesName = projection?.any { it == "name" } == true || selection?.contains("name") == true
            val usesKey = projection?.any { it == "key" } == true || selection?.contains("key") == true

            when (mode) {
                Mode.KEY_ONLY -> if (usesName) throw SQLiteException("no such column: name")
                Mode.NAME_ONLY -> if (usesKey) throw SQLiteException("no such column: key")
            }

            val keyCol = if (mode == Mode.KEY_ONLY) "key" else "name"
            return MatrixCursor(arrayOf(keyCol, "value")).apply {
                addRow(arrayOf("sys_screen_mode", screenMode))
                addRow(arrayOf("sys_day_or_night", dayOrNight))
            }
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }
}
