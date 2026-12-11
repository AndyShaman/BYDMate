package com.bydmate.app.ui.theme

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.CustomPhotoDownscaler
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.car.DashboardBgMode
import com.bydmate.app.data.dtc.CarAutoType
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.ui.dashboard.DashboardHeaderStatus
import com.bydmate.app.ui.dashboard.dashboardHeaderStatus
import com.bydmate.app.ui.settings.AppearanceViewModel
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Codex Round 1 Batch 2 RED tests:
 * R1-05 (ThemeModeController serialized publication & manual mode priority),
 * R1-06 (ThemeModeController clears stale carSettings on query failure),
 * R1-07 (SplitPillView Light vs Dark colors via splitPillColors),
 * R1-09 (CustomPhotoDownscaler.importFromFile EXIF orientation & bounded streaming),
 * R1-10 (DashboardBackgroundStore serialized import vs mode switch/clear & concurrent imports),
 * R1-11 (DashboardBackgroundStore late CarAutoType.detected observation),
 * R1-13 (dashboardHeaderStatus ONLINE / DATA_OFFLINE / OFFLINE),
 * Read 2 #3 (dead carTint / photoScrim / dayNightDecision removed).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@Suppress("LargeClass", "TooManyFunctions")
class CodexR1Batch2ThemeAndBgTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val activeScopes = mutableListOf<CoroutineScope>()
    private val startedControllers = mutableListOf<ThemeModeController>()
    private var savedUiMode: Int = 0

    @Before
    fun setUp() {
        savedUiMode = app.resources.configuration.uiMode
        clearPrefsAndFiles()
        resetCarAutoType()
    }

    @After
    fun tearDown() {
        for (controller in startedControllers) {
            cleanupController(controller)
        }
        startedControllers.clear()
        for (scope in activeScopes) {
            scope.cancel()
        }
        activeScopes.clear()
        setAppNightMode(savedUiMode)
        clearPrefsAndFiles()
        resetCarAutoType()
    }

    private fun clearPrefsAndFiles() {
        app.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        CustomPhotoDownscaler.clearCustomPhoto(app.filesDir)
        app.filesDir.listFiles().orEmpty()
            .filter { it.name.endsWith(".tmp") }
            .forEach { it.delete() }
    }

    private fun setAppNightMode(uiMode: Int) {
        val config = Configuration(app.resources.configuration)
        config.uiMode = uiMode
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(config, app.resources.displayMetrics)
    }

    private fun newScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default).also { activeScopes += it }

    private fun cleanupController(controller: ThemeModeController) {
        controller.stop()
    }

    @Suppress("UNCHECKED_CAST")
    private fun resetCarAutoType() {
        val clazz = CarAutoType::class.java
        clazz.getDeclaredField("known").apply {
            isAccessible = true
            set(CarAutoType, null)
        }
        clazz.getDeclaredField("source").apply {
            isAccessible = true
            set(CarAutoType, "none")
        }
        val detectedField = clazz.getDeclaredField("_detected").apply { isAccessible = true }
        val flow = detectedField.get(CarAutoType) as MutableStateFlow<Int?>
        flow.value = null
    }

    private suspend fun waitUntil(timeoutMs: Long = 3_500L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            delay(25L)
        }
        return condition()
    }

    // ── R1-05: ThemeModeController serialized publication & manual priority ───

    @Test
    fun `R1-05 switching AUTO dark to LIGHT is immediate and resists in-flight and subsequent auto signals`() =
        runBlocking {
            LocalePreferences(app).setThemeMode(ThemeMode.AUTO)
            setAppNightMode(Configuration.UI_MODE_NIGHT_YES)

            val fidGate = CompletableDeferred<List<Pair<Int, Int>>?>()
            val helperClient = mockk<HelperClient>(relaxed = true)
            coEvery { helperClient.readBatch(any()) } coAnswers { fidGate.await() }

            val controller = ThemeModeController(app, LocalePreferences(app), helperClient)
                .also { startedControllers += it }
            controller.start(newScope())

            // In-flight AUTO evaluation is suspended on fidGate; switch to manual LIGHT right away.
            controller.setMode(ThemeMode.LIGHT)

            assertFalse("isDark must flip to false immediately on setMode(LIGHT)", controller.isDark.value)
            assertEquals(ThemeMode.LIGHT, controller.mode.value)
            assertEquals(DayNightSource.MANUAL_LIGHT, controller.decision.value.source)

            // Release the in-flight AUTO fid read returning Night (1) and fire another UI_MODE_NIGHT_YES.
            fidGate.complete(listOf(0 to 1))
            delay(150L)
            controller.onAndroidUiModeChanged(Configuration.UI_MODE_NIGHT_YES)
            delay(DayNightHysteresis.DEFAULT_DELAY_MS + 250L)

            assertFalse("In-flight/subsequent AUTO signals must not flip manual LIGHT back to dark", controller.isDark.value)
            assertEquals(ThemeMode.LIGHT, controller.mode.value)
            assertEquals(DayNightSource.MANUAL_LIGHT, controller.decision.value.source)
        }

    @Test
    fun `R1-05 concurrent setMode LIGHT vs onAndroidUiModeChanged NIGHT never leaves isDark true`() {
        LocalePreferences(app).setThemeMode(ThemeMode.AUTO)
        setAppNightMode(Configuration.UI_MODE_NIGHT_YES)

        val helperClient = mockk<HelperClient>(relaxed = true)
        coEvery { helperClient.readBatch(any()) } returns null

        val controller = ThemeModeController(app, LocalePreferences(app), helperClient)
            .also { startedControllers += it }
        controller.start(newScope())
        runBlocking {
            assertTrue(
                waitUntil(2_000L) {
                    controller.isDark.value && controller.decision.value.source == DayNightSource.ANDROID_UI_MODE
                },
            )
        }

        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(150) { iter ->
                controller.setMode(ThemeMode.AUTO)
                runBlocking {
                    assertTrue(waitUntil(1_000L) { controller.mode.value == ThemeMode.AUTO })
                }
                val startGate = CountDownLatch(1)
                val stopAuto = AtomicBoolean(false)

                val autoHammer = executor.submit {
                    startGate.await()
                    while (!stopAuto.get()) {
                        controller.onAndroidUiModeChanged(Configuration.UI_MODE_NIGHT_YES)
                    }
                }
                val manualSwitch = executor.submit {
                    startGate.await()
                    Thread.yield()
                    controller.setMode(ThemeMode.LIGHT)
                    stopAuto.set(true)
                }

                startGate.countDown()
                manualSwitch.get(5, TimeUnit.SECONDS)
                autoHammer.get(5, TimeUnit.SECONDS)

                assertEquals("iter=$iter mode must stay LIGHT", ThemeMode.LIGHT, controller.mode.value)
                assertFalse(
                    "iter=$iter: earlier AUTO evaluation overwrote manual LIGHT isDark=false back to true",
                    controller.isDark.value,
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }

    // ── R1-06: ThemeModeController clears stale carSettings on query failure ─

    @Test
    fun `R1-06 carSettings query exception clears stale day signal and cascades to android night`() =
        runBlocking {
            val provider = FakeCarSettingsProvider(screenMode = "0", dayOrNight = "1")
            ShadowContentResolver.registerProviderInternal("carsettings", provider)

            LocalePreferences(app).setThemeMode(ThemeMode.AUTO)
            setAppNightMode(Configuration.UI_MODE_NIGHT_YES)

            val helperClient = mockk<HelperClient>(relaxed = true)
            coEvery { helperClient.readBatch(any()) } returns null

            val controller = ThemeModeController(app, LocalePreferences(app), helperClient)
                .also { startedControllers += it }
            controller.start(newScope())

            assertTrue(
                "Expected initial CAR_SETTINGS_AUTO Light state, diagnostics=${ThemeModeController.diagnosticsLine()}",
                waitUntil(2_500L) {
                    !controller.isDark.value &&
                        controller.decision.value.source == DayNightSource.CAR_SETTINGS_AUTO
                },
            )

            // Subsequent carSettings query fails; Android is already in UI_MODE_NIGHT_YES.
            provider.throwOnQuery = SecurityException("carsettings provider denied")
            controller.onAndroidUiModeChanged(Configuration.UI_MODE_NIGHT_YES)
            app.contentResolver.notifyChange(Uri.parse("content://carsettings/global/sys_day_or_night"), null)

            assertTrue(
                "Expected stale carSettings cleared and cascade falling through to ANDROID_UI_MODE dark, " +
                    "diagnostics=${ThemeModeController.diagnosticsLine()}",
                waitUntil(3_500L) {
                    val diag = ThemeModeController.diagnosticsLine()
                    diag.contains("car_screen_mode=-") &&
                        diag.contains("car_day_or_night=-") &&
                        controller.isDark.value &&
                        controller.decision.value.source == DayNightSource.ANDROID_UI_MODE
                },
            )
        }

    // ── R1-07: SplitPillView Light vs Dark colors ────────────────────────────

    @Test
    fun `R1-07 splitPillColors provides high-contrast dark colors in Light theme and bright colors in Dark theme`() {
        val splitPillSource = readProjectSource("split/SplitPillView.kt")
        assertTrue(
            "SplitPillView.kt must define splitPillColors(colors: BydColors)",
            splitPillSource.contains("fun splitPillColors("),
        )
        assertFalse(
            "SplitPillView.kt must not hardcode Color.White",
            Regex("""\bColor\.White\b""").containsMatchIn(splitPillSource),
        )

        val splitPillKt = Class.forName("com.bydmate.app.split.SplitPillViewKt")
        val helper = splitPillKt.declaredMethods.firstOrNull {
            it.name == "splitPillColors" && it.parameterTypes.contentEquals(arrayOf(BydColors::class.java))
        }
        assertNotNull("splitPillColors(BydColors) must exist on SplitPillViewKt", helper)
        helper!!.isAccessible = true

        val lightColors = extractPillColors(helper.invoke(null, LightBydColors)!!)
        val darkColors = extractPillColors(helper.invoke(null, DarkBydColors)!!)

        assertNotEquals(
            "Light hamburger line must not be pure white",
            Color.White,
            lightColors.hamburgerLine.copy(alpha = 1f),
        )
        assertTrue(
            "Light hamburger line must have dark luminance < 0.5f, got ${lightColors.hamburgerLine.luminance()}",
            lightColors.hamburgerLine.luminance() < 0.5f,
        )
        assertTrue(
            "Light hamburger line must be visible (alpha > 0)",
            lightColors.hamburgerLine.alpha > 0f,
        )
        assertNotEquals(
            "Light pill background must not be pure white",
            Color.White,
            lightColors.pillBackground.copy(alpha = 1f),
        )
        assertTrue(
            "Light pill background must be dark/contrasting (luminance < 0.5f), got ${lightColors.pillBackground.luminance()}",
            lightColors.pillBackground.luminance() < 0.5f,
        )

        assertTrue(
            "Dark hamburger line must remain bright (luminance > 0.5f), got ${darkColors.hamburgerLine.luminance()}",
            darkColors.hamburgerLine.luminance() > 0.5f,
        )
        assertTrue(
            "Dark pill background must remain bright on dark surface (luminance > 0.5f), got ${darkColors.pillBackground.luminance()}",
            darkColors.pillBackground.luminance() > 0.5f,
        )
    }

    // ── R1-09: CustomPhotoDownscaler EXIF orientation & bounded file streaming

    @Test
    fun `R1-09 CustomPhotoDownscaler importFromFile applies EXIF 90, 270 and 180 orientations`() {
        withTempDir { dir ->
            val srcDir = File(dir, "src").apply { mkdirs() }

            val bmp90 = importAndDecodeRotated(srcDir, dir, "rot90", ExifInterface.ORIENTATION_ROTATE_90)
            try {
                assertTrue(
                    "EXIF 90 must rotate 200x100 into portrait (width < height), got ${bmp90.width}x${bmp90.height}",
                    bmp90.width < bmp90.height,
                )
                assertEquals(100, bmp90.width)
                assertEquals(200, bmp90.height)
            } finally {
                bmp90.recycle()
            }

            val bmp270 = importAndDecodeRotated(srcDir, dir, "rot270", ExifInterface.ORIENTATION_ROTATE_270)
            try {
                assertTrue(
                    "EXIF 270 must rotate 200x100 into portrait (width < height), got ${bmp270.width}x${bmp270.height}",
                    bmp270.width < bmp270.height,
                )
                assertEquals(100, bmp270.width)
                assertEquals(200, bmp270.height)
            } finally {
                bmp270.recycle()
            }

            // Source image has RED on top half and BLUE on bottom half; ROTATE_180 flips them.
            val bmp180 = importAndDecodeRotated(srcDir, dir, "rot180", ExifInterface.ORIENTATION_ROTATE_180)
            try {
                assertEquals(200, bmp180.width)
                assertEquals(100, bmp180.height)
                val topPixel = bmp180.getPixel(100, 15)
                val bottomPixel = bmp180.getPixel(100, 85)
                assertTrue(
                    "EXIF 180 must move bottom BLUE half to top, got R=${AndroidColor.red(topPixel)} B=${AndroidColor.blue(topPixel)}",
                    AndroidColor.blue(topPixel) > AndroidColor.red(topPixel),
                )
                assertTrue(
                    "EXIF 180 must move top RED half to bottom, got R=${AndroidColor.red(bottomPixel)} B=${AndroidColor.blue(bottomPixel)}",
                    AndroidColor.red(bottomPixel) > AndroidColor.blue(bottomPixel),
                )
            } finally {
                bmp180.recycle()
            }
        }
    }

    private fun importAndDecodeRotated(srcDir: File, baseDir: File, name: String, orientation: Int): Bitmap {
        val dest = File(baseDir, "dest_$name")
        val srcFile = File(srcDir, "$name.jpg")
        writeJpegWithExifOrientation(srcFile, 200, 100, orientation)
        assertEquals(orientation, ExifInterface(srcFile.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, -1))
        val res = CustomPhotoDownscaler.importFromFile(srcFile, dest, maxDim = 1280)
        assertTrue("EXIF orientation=$orientation import must succeed: $res", res.isSuccess)
        return BitmapFactory.decodeFile(res.getOrThrow().absolutePath)
            ?: error("Failed to decode output WebP for orientation=$orientation")
    }

    @Test
    fun `R1-09 CustomPhotoDownscaler importFromFile rejects oversized and invalid files preserving existing webp`() {
        withTempDir { dir ->
            val destDir = File(dir, "dest").apply { mkdirs() }
            val existingRes = CustomPhotoDownscaler.importToFile(syntheticPngBytes(64, 64), destDir)
            assertTrue(existingRes.isSuccess)
            val existingFile = CustomPhotoDownscaler.customPhotoFile(destDir)
            val sentinelBytes = existingFile.readBytes()
            assertTrue(sentinelBytes.isNotEmpty())

            val oversized = File(dir, "oversized.jpg")
            oversized.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
            RandomAccessFile(oversized, "rw").use { raf ->
                raf.setLength(CustomPhotoDownscaler.MAX_INPUT_BYTES.toLong() + 1L)
            }
            val oversizedResult = CustomPhotoDownscaler.importFromFile(oversized, destDir, maxDim = 1280)
            assertTrue("Oversized file (> MAX_INPUT_BYTES) must fail", oversizedResult.isFailure)
            assertArrayEquals(sentinelBytes, existingFile.readBytes())
            assertFalse(destDir.listFiles().orEmpty().any { it.name.endsWith(".tmp") })

            val invalid = File(dir, "not_an_image.txt").apply {
                writeText("definitely-not-an-image-payload")
            }
            val invalidResult = CustomPhotoDownscaler.importFromFile(invalid, destDir, maxDim = 1280)
            assertTrue("Non-image file must fail", invalidResult.isFailure)
            assertArrayEquals(sentinelBytes, existingFile.readBytes())
            assertFalse(destDir.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
        }
    }

    // ── R1-10: DashboardBackgroundStore serialized import / clear / concurrent ─

    @Test
    fun `R1-10 in-flight importCustomPhoto does not overwrite mode switches or resurrect cleared photo`() =
        runBlocking {
            val store = DashboardBackgroundStore(app)
            val pngBytes = syntheticPngBytes(120, 80)

            runBlockedImportThen(store, "content://test.bydmate.bg/photo1", pngBytes) { store.setAutoMode() }
            assertEquals(
                "Completed stale import must not overwrite mode back to CUSTOM_PHOTO after setAutoMode",
                DashboardBgMode.AUTO,
                store.state.value.mode,
            )

            runBlockedImportThen(store, "content://test.bydmate.bg/photo_preset", pngBytes) {
                store.setManualPreset(CarPresetId.LEOPARD_5)
            }
            assertEquals(
                "Completed stale import must not overwrite mode back to CUSTOM_PHOTO after setManualPreset",
                DashboardBgMode.PRESET,
                store.state.value.mode,
            )
            assertEquals(CarPresetId.LEOPARD_5, store.state.value.manualPreset)

            runBlockedImportThen(store, "content://test.bydmate.bg/photo2", pngBytes) { store.clearCustomPhoto() }
            assertNull(
                "Cleared customPhotoPath must stay null after stale import finishes",
                store.state.value.customPhotoPath,
            )
            assertEquals(DashboardBgMode.AUTO, store.state.value.mode)
            assertFalse(
                "Stale import must not leave resurrected custom photo file on disk",
                CustomPhotoDownscaler.customPhotoFile(app.filesDir).exists(),
            )
        }

    private suspend fun runBlockedImportThen(
        store: DashboardBackgroundStore,
        uriString: String,
        pngBytes: ByteArray,
        whileInFlight: () -> Unit,
    ) = kotlinx.coroutines.coroutineScope {
        val uri = Uri.parse(uriString)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        shadowOf(app.contentResolver).registerInputStream(uri, BlockingInputStream(pngBytes, started, release))
        val job = async(Dispatchers.IO) { store.importCustomPhoto(uri) }
        assertTrue("Import $uriString must start reading stream", started.await(3, TimeUnit.SECONDS))
        whileInFlight()
        release.countDown()
        job.await()
    }

    @Test
    fun `R1-10 concurrent custom photo imports never corrupt via shared tmp and latest generation wins`() =
        runBlocking {
            val store = DashboardBackgroundStore(app)
            val landscapeBytes = syntheticPngBytes(160, 80)
            val portraitBytes = syntheticPngBytes(80, 160)

            val uri1 = Uri.parse("content://test.bydmate.bg/concurrent1")
            val uri2 = Uri.parse("content://test.bydmate.bg/concurrent2")
            val started1 = CountDownLatch(1)
            val release1 = CountDownLatch(1)
            shadowOf(app.contentResolver).registerInputStream(
                uri1,
                BlockingInputStream(landscapeBytes, started1, release1),
            )
            shadowOf(app.contentResolver).registerInputStream(
                uri2,
                ByteArrayInputStream(portraitBytes),
            )

            val job1 = async(Dispatchers.IO) { store.importCustomPhoto(uri1) }
            assertTrue(started1.await(3, TimeUnit.SECONDS))
            val job2 = async(Dispatchers.IO) { store.importCustomPhoto(uri2) }
            delay(100L)
            release1.countDown()

            val r1 = job1.await()
            val r2 = job2.await()
            assertTrue("Import 2 must succeed: $r2", r2.isSuccess)
            assertTrue("Import 1 must not fail due to tmp collision: $r1", r1.isSuccess)

            assertEquals(DashboardBgMode.CUSTOM_PHOTO, store.state.value.mode)
            val path = store.state.value.customPhotoPath
            assertNotNull(path)
            val decoded = BitmapFactory.decodeFile(path)
            assertNotNull("Resulting WebP must decode cleanly", decoded)
            try {
                assertTrue(
                    "Latest import (80x160 portrait) must win over earlier (160x80 landscape), got ${decoded!!.width}x${decoded.height}",
                    decoded.width < decoded.height,
                )
            } finally {
                decoded?.recycle()
            }
            val leftoverTmp = app.filesDir.listFiles().orEmpty().any { it.name.endsWith(".tmp") }
            assertFalse("No leftover .tmp files allowed", leftoverTmp)
        }

    // ── R1-11: DashboardBackgroundStore observes CarAutoType.detected ────────

    @Test
    fun `R1-11 DashboardBackgroundStore automatically observes late CarAutoType detected updates`() =
        runBlocking {
            assertNull(CarAutoType.detected.value)
            assertNull(LocalePreferences(app).getLastDetectedAutoType())

            val store = DashboardBackgroundStore(app)
            assertNull(store.state.value.detectedAutoType)

            val helper = mockk<HelperClient>(relaxed = true)
            coEvery { helper.readBatch(any()) } returns listOf(0 to 260)

            assertEquals(260, CarAutoType.read(helper))
            assertEquals(260, CarAutoType.detected.value)

            assertTrue(
                "DashboardBackgroundStore must update detectedAutoType=260 automatically",
                waitUntil(2_000L) { store.state.value.detectedAutoType == 260 },
            )
            assertEquals(260, LocalePreferences(app).getLastDetectedAutoType())
        }

    // ── R1-13: Dashboard header status indicator consistency ─────────────────

    @Test
    fun `R1-13 dashboardHeaderStatus distinguishes ONLINE, DATA_OFFLINE and OFFLINE`() {
        assertEquals(
            DashboardHeaderStatus.ONLINE,
            dashboardHeaderStatus(isServiceRunning = true, vehicleDataConnected = true),
        )
        assertEquals(
            DashboardHeaderStatus.DATA_OFFLINE,
            dashboardHeaderStatus(isServiceRunning = true, vehicleDataConnected = false),
        )
        assertEquals(
            DashboardHeaderStatus.OFFLINE,
            dashboardHeaderStatus(isServiceRunning = false, vehicleDataConnected = false),
        )
        assertEquals(
            DashboardHeaderStatus.OFFLINE,
            dashboardHeaderStatus(isServiceRunning = false, vehicleDataConnected = true),
        )

        val dashboardSource = readProjectSource("ui/dashboard/DashboardScreen.kt")
        assertTrue(
            "DashboardScreen.kt must use dashboardHeaderStatus(",
            dashboardSource.contains("dashboardHeaderStatus("),
        )
        assertTrue(
            "DashboardScreen.kt must handle DashboardHeaderStatus.DATA_OFFLINE",
            dashboardSource.contains("DashboardHeaderStatus.DATA_OFFLINE"),
        )
    }

    // ── Read 2 #3: Dead carTint / photoScrim / dayNightDecision removed ──────

    @Test
    fun `Read2-3 BydColors drops carTint and photoScrim and AppearanceViewModel drops dayNightDecision`() {
        val bydColorMembers = BydColors::class.java.declaredFields.map { it.name } +
            BydColors::class.java.declaredMethods.map { it.name }
        assertFalse(
            "BydColors must not define carTint",
            bydColorMembers.any { it.contains("carTint", ignoreCase = true) },
        )
        assertFalse(
            "BydColors must not define photoScrim",
            bydColorMembers.any { it.contains("photoScrim", ignoreCase = true) },
        )

        val vmMembers = AppearanceViewModel::class.java.declaredFields.map { it.name } +
            AppearanceViewModel::class.java.declaredMethods.map { it.name }
        assertFalse(
            "AppearanceViewModel must not define dayNightDecision",
            vmMembers.any { it.contains("dayNightDecision", ignoreCase = true) },
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private data class ExtractedPillColors(
        val pillBackground: Color,
        val hamburgerLine: Color,
    )

    private fun extractPillColors(result: Any): ExtractedPillColors {
        if (result is Pair<*, *>) {
            val bg = toComposeColor(result.first)
            val line = toComposeColor(result.second)
            return ExtractedPillColors(bg, line)
        }
        val colorsByName = result.javaClass.declaredMethods
            .filter { it.parameterCount == 0 && it.name.startsWith("get") && !it.name.contains("component") }
            .mapNotNull { method ->
                method.isAccessible = true
                val raw = method.invoke(result)
                val color = runCatching { toComposeColor(raw) }.getOrNull() ?: return@mapNotNull null
                method.name.lowercase() to color
            }
        val bg = colorsByName.firstOrNull { (name, _) ->
            name.contains("bg") || name.contains("background") || name.contains("pill") || name.contains("circle")
        }?.second ?: error("Could not locate pill background color on $result ($colorsByName)")
        val line = colorsByName.firstOrNull { (name, _) ->
            name.contains("line") || name.contains("hamburger") || name.contains("icon") || name.contains("fg")
        }?.second ?: error("Could not locate hamburger line color on $result ($colorsByName)")
        return ExtractedPillColors(bg, line)
    }

    private fun toComposeColor(value: Any?): Color = when (value) {
        is Color -> value
        is Long -> Color(value.toULong())
        else -> error("Unsupported color representation: $value")
    }

    private fun readProjectSource(relativePath: String): String {
        val root = listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate sourceRoot from ${System.getProperty("user.dir")}")
        return File(root, relativePath).readText()
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("codex-r1-batch2-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun syntheticPngBytes(width: Int, height: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun writeJpegWithExifOrientation(file: File, width: Int, height: Int, orientation: Int) {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val pixels = IntArray(width * height) { idx ->
                val y = idx / width
                if (y < height / 2) AndroidColor.RED else AndroidColor.BLUE
            }
            bmp.setPixels(pixels, 0, width, 0, 0, width, height)
            FileOutputStream(file).use { out ->
                assertTrue(bmp.compress(Bitmap.CompressFormat.JPEG, 95, out))
            }
        } finally {
            bmp.recycle()
        }

        ExifInterface(file.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            saveAttributes()
        }

        if (ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, -1) != orientation) {
            val jpeg = file.readBytes()
            require(jpeg.size >= 2 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte())
            val app1 = buildExifOrientationApp1Segment(orientation)
            val out = ByteArrayOutputStream(jpeg.size + app1.size)
            out.write(jpeg, 0, 2)
            out.write(app1)
            out.write(jpeg, 2, jpeg.size - 2)
            file.writeBytes(out.toByteArray())
        }
    }

    private fun buildExifOrientationApp1Segment(orientation: Int): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xE1.toByte(), // APP1 marker
        0x00, 0x22, // segment length = 34 bytes
        'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0x00, 0x00,
        0x49, 0x49, // TIFF little-endian ("II")
        0x2A, 0x00, // TIFF magic 42
        0x08, 0x00, 0x00, 0x00, // IFD0 offset = 8
        0x01, 0x00, // 1 IFD0 entry
        0x12, 0x01, // Tag 0x0112 = Orientation
        0x03, 0x00, // Type 3 = SHORT
        0x01, 0x00, 0x00, 0x00, // Count = 1
        orientation.toByte(), 0x00, 0x00, 0x00, // Value
        0x00, 0x00, 0x00, 0x00, // Next IFD offset = 0
    )

    private class BlockingInputStream(
        bytes: ByteArray,
        private val startedLatch: CountDownLatch,
        private val releaseLatch: CountDownLatch,
    ) : FilterInputStream(ByteArrayInputStream(bytes)) {
        private var gated = false

        override fun read(): Int {
            awaitOnce()
            return super.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            awaitOnce()
            return super.read(b, off, len)
        }

        private fun awaitOnce() {
            if (!gated) {
                gated = true
                startedLatch.countDown()
                releaseLatch.await(5, TimeUnit.SECONDS)
            }
        }
    }

    private class FakeCarSettingsProvider(
        @Volatile var screenMode: String,
        @Volatile var dayOrNight: String,
    ) : ContentProvider() {
        @Volatile var throwOnQuery: RuntimeException? = null

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            throwOnQuery?.let { throw it }
            return MatrixCursor(arrayOf("name", "value")).apply {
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
