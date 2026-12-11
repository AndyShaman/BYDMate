package com.bydmate.app.ui.yearinreview

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.backup.TgBackupConfig
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.ResolvedDashboardBg
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.yearinreview.BonusMetricKind
import com.bydmate.app.domain.yearinreview.MiddleRightMetric
import com.bydmate.app.domain.yearinreview.YearFact
import com.bydmate.app.domain.yearinreview.YearInReviewExporter
import com.bydmate.app.domain.yearinreview.YearInReviewLoaded
import com.bydmate.app.domain.yearinreview.YearInReviewRepository
import com.bydmate.app.domain.yearinreview.YearInReviewSummary
import com.bydmate.app.domain.yearinreview.YearRole
import com.bydmate.app.keypage.CarLanAddressSource
import com.bydmate.app.keypage.LogDownloadEndReason
import com.bydmate.app.ui.settings.SettingsDestination
import com.bydmate.app.ui.settings.SettingsSearchIndex
import com.bydmate.app.ui.settings.SettingsSection
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Month
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class YearInReviewViewModelAndWiringTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `load populates previewBitmap and handles empty 2026 trips`() {
        val loaded = YearInReviewLoaded(
            summary = sampleSummary(),
            visual = ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_3),
            defaultModelName = "Leopard 3",
            detectedAutoType = 164,
            telegramConfigured = true,
        )
        val vm = buildViewModel(loaded = loaded)

        pollUntil { !vm.uiState.value.loading }

        val initialState: YearInReviewUiState = vm.uiState.value
        assertTrue(initialState.hasData)
        assertFalse(initialState.loadFailed)
        val firstBitmap = initialState.previewBitmap
        assertNotNull(firstBitmap)
        assertEquals(1080, firstBitmap!!.width)
        assertEquals(1920, firstBitmap.height)
        assertEquals("Leopard 3", initialState.defaultModelName)
        assertTrue(initialState.telegramConfigured)
        assertFalse(firstBitmap.isRecycled)

        val emptyVm = buildViewModel(
            loaded = loaded.copy(
                summary = emptySummary(),
                telegramConfigured = false,
            ),
        )
        pollUntil { !emptyVm.uiState.value.loading }
        assertFalse(emptyVm.uiState.value.hasData)
        assertFalse(emptyVm.uiState.value.loadFailed)
        assertNull(emptyVm.uiState.value.previewBitmap)
    }

    @Test
    fun `openQrShare starts IMAGE_PREVIEW_PAGE server at card token, handles noWifi, and closeQrShare stops server`() {
        val sharePng = tmp.newFile("yir_share_card.png").apply { writeBytes(PNG_HEADER) }
        val exporter = mockk<YearInReviewExporter>(relaxed = true) {
            every { writeShareCachePng(any(), any()) } returns sharePng
        }
        var lanIp: String? = "127.0.0.1"
        val vm = buildViewModel(
            exporter = exporter,
            lanAddressSource = CarLanAddressSource { lanIp },
        )
        pollUntil { !vm.uiState.value.loading }

        try {
            vm.openQrShare()
            pollUntil { vm.uiState.value.qrSession.url != null }

            val activeQr: YearInReviewQrState = vm.uiState.value.qrSession
            assertTrue(activeQr.visible)
            assertTrue(activeQr.url!!.contains("/card/"))
            assertFalse(activeQr.noWifi)
            assertFalse(activeQr.startFailed)
            val activeEnded: LogDownloadEndReason? = activeQr.endedReason
            assertNull(activeEnded)

            vm.closeQrShare()
            val closedQr = vm.uiState.value.qrSession
            assertFalse(closedQr.visible)
            assertNull(closedQr.url)

            lanIp = null
            vm.openQrShare()
            pollUntil { vm.uiState.value.qrSession.visible && vm.uiState.value.qrSession.noWifi }

            val noWifiQr = vm.uiState.value.qrSession
            assertTrue(noWifiQr.visible)
            assertTrue(noWifiQr.noWifi)
            assertNull(noWifiQr.url)
        } finally {
            vm.closeQrShare()
        }
    }

    @Test
    fun `sendToTelegram calls TelegramBackupSink sendPhoto and saveLocally calls YearInReviewExporter saveToDownloads`() {
        val sharePng = tmp.newFile("yir_tg_card.png").apply { writeBytes(PNG_HEADER) }
        val exporter = mockk<YearInReviewExporter>(relaxed = true) {
            every { writeShareCachePng(any(), any()) } returns sharePng
            every { saveToDownloads(any(), any()) } returns Result.success("Download/BYDMate-BYD-Leopard-3-2026-20261210-190000.png")
        }
        val settingsRepository = mockk<SettingsRepository>(relaxed = true) {
            coEvery { getTgBackupConfig() } returns TgBackupConfig("tok", 42L, "bot", "chat")
        }
        val telegramBackupSink = mockk<TelegramBackupSink>(relaxed = true) {
            coEvery { sendPhoto(any(), any(), any(), any()) } returns Result.success(Unit)
        }
        val vm = buildViewModel(
            exporter = exporter,
            settingsRepository = settingsRepository,
            telegramBackupSink = telegramBackupSink,
        )
        pollUntil { !vm.uiState.value.loading }

        vm.sendToTelegram()
        pollUntil { !vm.uiState.value.sendingTelegram && vm.uiState.value.statusMessage != null }

        coVerify(exactly = 1) { telegramBackupSink.sendPhoto("tok", 42L, any(), any()) }
        assertNotNull(vm.uiState.value.statusMessage)

        vm.dismissStatusMessage()
        assertNull(vm.uiState.value.statusMessage)

        vm.saveLocally()
        pollUntil { !vm.uiState.value.savingLocal && vm.uiState.value.statusMessage != null }

        verify(exactly = 1) {
            exporter.saveToDownloads(
                any(),
                match { it.startsWith("BYDMate-BYD-Leopard-3-2026-") && it.endsWith(".png") },
            )
        }
        assertNotNull(vm.uiState.value.statusMessage)
    }

    @Test
    fun `SettingsSearchIndex finds Year-in-Review 2026 entry and UI wiring includes Variant 2B button and zero extra toggles`() {
        assertTrue(SettingsSearchIndex.SUBPAGE_YEAR_IN_REVIEW.isNotBlank())
        val expectedDestination = SettingsDestination(
            SettingsSection.HELP_ABOUT,
            SettingsSearchIndex.SUBPAGE_YEAR_IN_REVIEW,
        )
        assertTrue(
            "Expected Russian search 'Итоги 2026' to resolve Year-in-Review entry",
            SettingsSearchIndex.search("Итоги 2026").any { it.destination == expectedDestination },
        )
        assertTrue(
            "Expected English search 'year in review' to resolve Year-in-Review entry",
            SettingsSearchIndex.search("year in review").any { it.destination == expectedDestination },
        )

        val dashboardVmSrc = locateAppSource("ui/dashboard/DashboardViewModel.kt").readText()
        assertTrue(
            "DashboardViewModel.kt must expose showSeasonal2026 visibility flag",
            dashboardVmSrc.contains("showSeasonal2026"),
        )

        val dashboardSrc = locateAppSource("ui/dashboard/DashboardScreen.kt").readText()
        assertTrue(
            "DashboardScreen.kt must reference SeasonalSnowflakeButton",
            dashboardSrc.contains("SeasonalSnowflakeButton"),
        )
        assertTrue(
            "DashboardScreen.kt must reference showSeasonal2026",
            dashboardSrc.contains("showSeasonal2026"),
        )
        assertTrue(
            "DashboardScreen.kt must place Variant 2B button at Alignment.TopStart",
            dashboardSrc.contains("Alignment.TopStart"),
        )

        val navSrc = locateAppSource("ui/navigation/AppNavigation.kt").readText()
        assertTrue("AppNavigation.kt must register YearInReviewScreen route", navSrc.contains("YearInReviewScreen"))
        val dashboardCallBlock = navSrc
            .substringAfter("DashboardScreen(")
            .substringBefore("composable(Screen.Trips.route)")
        assertTrue(
            "AppNavigation.kt must pass onOpenYearInReview to DashboardScreen",
            dashboardCallBlock.contains("onOpenYearInReview"),
        )
        val settingsCallBlock = navSrc
            .substringAfter("SettingsScreen(")
            .substringBefore("composable(ROUTE_INAPP_CHANGELOG)")
        assertTrue(
            "AppNavigation.kt must pass onOpenYearInReview to SettingsScreen",
            settingsCallBlock.contains("onOpenYearInReview"),
        )

        val helpAboutSrc = locateAppSource("ui/settings/SettingsHelpAbout.kt").readText()
        assertTrue("SettingsHelpAbout.kt must accept onOpenYearInReview", helpAboutSrc.contains("onOpenYearInReview"))
        assertTrue("SettingsHelpAbout.kt must reference yir_settings_title", helpAboutSrc.contains("yir_settings_title"))

        val yirScreenSrc = locateAppSource("ui/yearinreview/YearInReviewScreen.kt").readText()
        assertFalse("YearInReviewScreen.kt must have no Switch toggles", yirScreenSrc.contains("Switch("))
        assertFalse("YearInReviewScreen.kt must have no OutlinedTextField", yirScreenSrc.contains("OutlinedTextField("))
    }

    private fun buildViewModel(
        loaded: YearInReviewLoaded = YearInReviewLoaded(
            summary = sampleSummary(),
            visual = ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_3),
            defaultModelName = "Leopard 3",
            detectedAutoType = 164,
            telegramConfigured = true,
        ),
        exporter: YearInReviewExporter = mockk(relaxed = true),
        settingsRepository: SettingsRepository = mockk(relaxed = true),
        telegramBackupSink: TelegramBackupSink = mockk(relaxed = true),
        lanAddressSource: CarLanAddressSource = CarLanAddressSource { "127.0.0.1" },
    ): YearInReviewViewModel {
        val repository = mockk<YearInReviewRepository>(relaxed = true) {
            every { vehicleKind } returns MutableStateFlow(VehicleKind.EV)
            coEvery { load2026(any(), any()) } returns loaded
        }
        return YearInReviewViewModel(
            appContext = ctx,
            repository = repository,
            exporter = exporter,
            settingsRepository = settingsRepository,
            telegramBackupSink = telegramBackupSink,
            lanAddressSource = lanAddressSource,
        )
    }

    private fun pollUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            if (condition()) return
            Thread.sleep(20)
        }
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue("Condition was not met within ${timeoutMs}ms", condition())
    }

    private fun locateAppSource(relativePath: String): File {
        val candidates = listOf(
            File("src/main/kotlin/com/bydmate/app/$relativePath"),
            File("app/src/main/kotlin/com/bydmate/app/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File("").absolutePath}")
    }

    private fun sampleSummary(): YearInReviewSummary = YearInReviewSummary(
        role = YearRole.ECO_NINJA,
        palette = YearRole.ECO_NINJA.palette,
        isHybrid = false,
        tripCount = 412,
        totalKm = 16200.0,
        totalKwh = 2480.0,
        totalDurationHours = 310.0,
        activeDays = 215,
        maxDayStreak = 24,
        avgConsKwhPer100 = 15.3,
        bestEcoTripKwhPer100 = 11.4,
        longestTripKm = 640.0,
        avgSpeedKmh = 52.0,
        peakHour = 18,
        firstTripMonth = Month.JANUARY,
        lastTripMonth = Month.DECEMBER,
        chargeCount = 96,
        acShare = 0.68,
        dcShare = 0.32,
        nightAcShare = 0.74,
        maxChargePowerKw = 118.0,
        idleHours = 38.0,
        idleKwh = 74.0,
        qualifiedSoh = 99.0,
        costPer100Km = 48.0,
        currencySymbol = "₽",
        fullCycles = 34.0,
        totalFuelLiters = 0.0,
        totalHevKm = 0.0,
        evKm = 16200.0,
        evKmShare = 1.0,
        hybridLitersPer100 = 0.0,
        hybridKwhPer100 = 0.0,
        maxZeroFuelStreak = 0,
        middleRightMetric = MiddleRightMetric.AC_SHARE,
        bonusMetric = BonusMetricKind.HIGH_SOH,
        facts = listOf(YearFact.NightHomeCharging, YearFact.IdleClimate(38)),
    )

    private fun emptySummary(): YearInReviewSummary = sampleSummary().copy(
        role = YearRole.FIRST_MILES,
        palette = YearRole.FIRST_MILES.palette,
        tripCount = 0,
        totalKm = 0.0,
        totalKwh = 0.0,
        totalDurationHours = 0.0,
        activeDays = 0,
        maxDayStreak = 0,
        avgConsKwhPer100 = 0.0,
        bestEcoTripKwhPer100 = null,
        longestTripKm = 0.0,
        avgSpeedKmh = 0.0,
        peakHour = null,
        firstTripMonth = null,
        lastTripMonth = null,
        chargeCount = 0,
        acShare = 0.0,
        dcShare = 0.0,
        nightAcShare = 0.0,
        maxChargePowerKw = null,
        idleHours = 0.0,
        idleKwh = 0.0,
        qualifiedSoh = null,
        costPer100Km = null,
        fullCycles = 0.0,
        evKm = 0.0,
        evKmShare = 0.0,
        facts = emptyList(),
    )

    companion object {
        private val PNG_HEADER = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
            0x00,
            0x00,
            0x00,
            0x0D,
            0x49,
            0x48,
            0x44,
            0x52,
        )
    }
}
