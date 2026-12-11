package com.bydmate.app.ui.yearinreview

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.backup.TgBackupConfig
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.car.ResolvedDashboardBg
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.yearinreview.BonusMetricKind
import com.bydmate.app.domain.yearinreview.MiddleRightMetric
import com.bydmate.app.domain.yearinreview.YearInReviewCalculator
import com.bydmate.app.domain.yearinreview.YearInReviewExporter
import com.bydmate.app.domain.yearinreview.YearInReviewInput
import com.bydmate.app.domain.yearinreview.YearInReviewLoaded
import com.bydmate.app.domain.yearinreview.YearInReviewRepository
import com.bydmate.app.domain.yearinreview.YearInReviewSummary
import com.bydmate.app.domain.yearinreview.YearRole
import com.bydmate.app.keypage.CarLanAddressSource
import com.bydmate.app.ui.theme.DarkHolidayUnlockColors
import com.bydmate.app.ui.theme.LightHolidayUnlockColors
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.SeasonalPersonaUnlock
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Month
import java.util.concurrent.TimeUnit
import kotlin.math.abs

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "ru")
class SeasonalPersonaUnlockTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        ctx.getSharedPreferences("voice", Context.MODE_PRIVATE).edit().clear().apply()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `seasonal personas stay hidden until unlocked unless already active`() {
        assertFalse(SeasonalPersonaUnlock.isUnlocked(ctx))
        val lockedVisible = SeasonalPersonaUnlock.visiblePersonas(
            unlocked = false,
            currentPersonaId = AgentPersona.NAVIGATOR.id,
        )
        assertFalse(AgentPersona.BAD_SANTA in lockedVisible)
        assertFalse(AgentPersona.KIND_REINDEER in lockedVisible)
        assertEquals(3, lockedVisible.size)

        // Restoring a preset that already uses a seasonal persona keeps both visible.
        val presetActiveVisible = SeasonalPersonaUnlock.visiblePersonas(
            unlocked = false,
            currentPersonaId = AgentPersona.BAD_SANTA.id,
        )
        assertTrue(AgentPersona.BAD_SANTA in presetActiveVisible)
        assertTrue(AgentPersona.KIND_REINDEER in presetActiveVisible)

        // First unlock returns true; subsequent calls return false so celebration triggers once.
        assertTrue(SeasonalPersonaUnlock.unlockIfFirstTime(ctx))
        assertTrue(SeasonalPersonaUnlock.isUnlocked(ctx))
        assertFalse(SeasonalPersonaUnlock.unlockIfFirstTime(ctx))

        val unlockedVisible = SeasonalPersonaUnlock.visiblePersonas(
            unlocked = true,
            currentPersonaId = AgentPersona.NAVIGATOR.id,
        )
        assertEquals(5, unlockedVisible.size)
        assertTrue(AgentPersona.BAD_SANTA in unlockedVisible)
        assertTrue(AgentPersona.KIND_REINDEER in unlockedVisible)
    }

    @Test
    fun `successful saveLocally unlocks and shows celebration once, while failed save does not`() {
        val failingExporter = mockk<YearInReviewExporter>(relaxed = true) {
            every { saveToDownloads(any(), any()) } returns Result.failure(IOException("disk full"))
        }
        val failingVm = buildVm(exporter = failingExporter)
        pollUntil { !failingVm.uiState.value.loading }

        failingVm.saveLocally()
        pollUntil { !failingVm.uiState.value.savingLocal && failingVm.uiState.value.statusMessage != null }
        assertFalse(SeasonalPersonaUnlock.isUnlocked(ctx))
        assertFalse(failingVm.uiState.value.showPersonaUnlockCelebration)

        val okExporter = mockk<YearInReviewExporter>(relaxed = true) {
            every { saveToDownloads(any(), any()) } returns Result.success("Download/BYDMate-BYD-Leopard-3-2026-20261210-201500.png")
        }
        val vm = buildVm(exporter = okExporter)
        pollUntil { !vm.uiState.value.loading }

        vm.saveLocally()
        pollUntil { !vm.uiState.value.savingLocal && vm.uiState.value.showPersonaUnlockCelebration }
        assertTrue(SeasonalPersonaUnlock.isUnlocked(ctx))
        assertTrue(vm.uiState.value.showPersonaUnlockCelebration)

        vm.selectHolidayPersona(AgentPersona.BAD_SANTA)
        assertEquals(AgentPersona.BAD_SANTA, vm.uiState.value.selectedHolidayPersona)
        assertEquals(
            AgentPersona.BAD_SANTA.id,
            ctx.getSharedPreferences("voice", Context.MODE_PRIVATE).getString("agent_persona", null),
        )

        vm.dismissPersonaUnlockCelebration()
        assertFalse(vm.uiState.value.showPersonaUnlockCelebration)

        // Second save must NOT re-trigger the celebration overlay.
        vm.saveLocally()
        pollUntil { !vm.uiState.value.savingLocal && vm.uiState.value.statusMessage != null }
        assertFalse(vm.uiState.value.showPersonaUnlockCelebration)
    }

    @Test
    fun `QR share unlocks on dialog close only when QR server actually started, never on noWifi`() {
        val sharePng = tmp.newFile("qr_unlock.png").apply { writeBytes(PNG_HEADER) }
        val exporter = mockk<YearInReviewExporter>(relaxed = true) {
            every { writeShareCachePng(any(), any()) } returns sharePng
        }

        // No Wi-Fi -> closing QR must not unlock.
        val noWifiVm = buildVm(exporter = exporter, lanAddressSource = CarLanAddressSource { null })
        pollUntil { !noWifiVm.uiState.value.loading }
        noWifiVm.openQrShare()
        pollUntil { noWifiVm.uiState.value.qrSession.noWifi }
        noWifiVm.closeQrShare()
        assertFalse(SeasonalPersonaUnlock.isUnlocked(ctx))
        assertFalse(noWifiVm.uiState.value.showPersonaUnlockCelebration)

        // Valid Wi-Fi -> while QR is open celebration stays hidden; closing QR triggers it.
        val vm = buildVm(exporter = exporter, lanAddressSource = CarLanAddressSource { "127.0.0.1" })
        pollUntil { !vm.uiState.value.loading }
        try {
            vm.openQrShare()
            pollUntil { vm.uiState.value.qrSession.url != null }
            assertFalse("Must not cover active QR code while open", vm.uiState.value.showPersonaUnlockCelebration)

            vm.closeQrShare()
            assertTrue(SeasonalPersonaUnlock.isUnlocked(ctx))
            assertTrue(vm.uiState.value.showPersonaUnlockCelebration)
            assertTrue("First jingle consumption must succeed", vm.consumeUnlockJingle())
            assertFalse("Recomposition must not replay jingle for same celebration", vm.consumeUnlockJingle())
        } finally {
            vm.closeQrShare()
        }
    }

    @Test
    fun `QR ok followed by refresh with noWifi does not unlock on close`() {
        val exporter = mockk<YearInReviewExporter>(relaxed = true) {
            every { writeShareCachePng(any(), any()) } answers {
                tmp.newFile("qr_${System.nanoTime()}.png").apply { writeBytes(PNG_HEADER) }
            }
        }
        var lanIp: String? = "127.0.0.1"
        val vm = buildVm(exporter = exporter, lanAddressSource = CarLanAddressSource { lanIp })
        pollUntil { !vm.uiState.value.loading }

        try {
            vm.openQrShare()
            pollUntil { vm.uiState.value.qrSession.url != null }

            lanIp = null
            vm.openQrShare()
            pollUntil { vm.uiState.value.qrSession.noWifi }

            vm.closeQrShare()
            assertFalse("Refresh to noWifi must clear previous QR unlock state", SeasonalPersonaUnlock.isUnlocked(ctx))
            assertFalse(vm.uiState.value.showPersonaUnlockCelebration)

            // P3-1: onDispose (allowCelebration=false) while QR was active unlocks personas WITHOUT burning celebration.
            lanIp = "127.0.0.1"
            vm.openQrShare()
            pollUntil { vm.uiState.value.qrSession.url != null }
            vm.closeQrShare(allowCelebration = false)
            assertTrue("Personas must still unlock when screen disposes mid-QR", SeasonalPersonaUnlock.isUnlocked(ctx))
            assertFalse("Disposing screen must not show celebration overlay", vm.uiState.value.showPersonaUnlockCelebration)
            assertTrue("Celebration must still be available on next explicit share", SeasonalPersonaUnlock.unlockIfFirstTime(ctx))
        } finally {
            vm.closeQrShare()
        }
    }

    @Test
    fun `hybrid split hides EV share when half of km burned fuel without hevKm and holiday Santa CTA meets WCAG AA`() {
        val utc = java.time.ZoneOffset.UTC
        val evOnly = (1..5).map { d ->
            val t = java.time.ZonedDateTime.of(2026, 6, d, 10, 0, 0, 0, utc).toInstant().toEpochMilli()
            TripEntity(startTs = t, endTs = t + 3_600_000L, distanceKm = 100.0, kwhConsumed = 15.0, fuelLiters = 0.0, hevKm = 0.0)
        }
        val unmeasuredFuel = (6..10).map { d ->
            val t = java.time.ZonedDateTime.of(2026, 6, d, 10, 0, 0, 0, utc).toInstant().toEpochMilli()
            TripEntity(startTs = t, endTs = t + 3_600_000L, distanceKm = 100.0, kwhConsumed = 2.0, fuelLiters = 6.5, hevKm = null)
        }
        val summary = YearInReviewCalculator.calculate(
            YearInReviewInput(trips = evOnly + unmeasuredFuel, vehicleKind = VehicleKind.HYBRID, zone = utc),
        )
        assertFalse("Unmeasured fuel-burning trips must suppress fabricated 100% EV split", summary.hasHybridSplitData)
        assertEquals(0.0, summary.evKmShare, 0.001)

        // F21: WCAG AA contrast >= 4.5:1 on both dark and light Santa CTA / 18+ badge.
        assertTrue(
            "Dark Santa button contrast must be >= 4.5:1",
            contrastRatio(DarkHolidayUnlockColors.santaAccent, DarkHolidayUnlockColors.onSantaAccent) >= 4.5,
        )
        assertTrue(
            "Light Santa button contrast must be >= 4.5:1",
            contrastRatio(LightHolidayUnlockColors.santaAccent, LightHolidayUnlockColors.onSantaAccent) >= 4.5,
        )
    }

    @Test
    fun `restoring seasonal persona via SetupPresetApplier keeps personas visible after switching and preserves first-share celebration`() =
        kotlinx.coroutines.test.runTest {
            val writtenVoice = mutableMapOf<String, Any>()
            val runtime = mockk<com.bydmate.app.data.setup.SetupPresetRuntime>(relaxed = true) {
                every { readEnvironment() } returns com.bydmate.app.data.setup.SetupEnvironment()
                coEvery { readSnapshot() } returns mapOf(
                    com.bydmate.app.data.setup.SetupField.ASSISTANT_AGENT_PERSONA to
                        com.bydmate.app.data.setup.SetupValue.Str(AgentPersona.NAVIGATOR.id),
                )
                every { writeVoicePrefs(any()) } answers { writtenVoice.putAll(firstArg()) }
            }
            val preset = com.bydmate.app.data.setup.SetupPreset(
                name = "holiday",
                values = mapOf(
                    com.bydmate.app.data.setup.SetupField.ASSISTANT_AGENT_PERSONA to
                        com.bydmate.app.data.setup.SetupValue.Str(AgentPersona.BAD_SANTA.id),
                ),
            )
            val applier = com.bydmate.app.data.setup.SetupPresetApplier(runtime)
            applier.apply(applier.preview(preset))

            assertEquals(true, writtenVoice[SeasonalPersonaUnlock.KEY_SEASONAL_PERSONAS_UNLOCKED])
            // Simulate those prefs applied: switching to NAVIGATOR keeps seasonal personas visible,
            // AND the user's first Year-in-Review share still triggers the celebration once.
            ctx.getSharedPreferences("voice", Context.MODE_PRIVATE).edit()
                .putBoolean(SeasonalPersonaUnlock.KEY_SEASONAL_PERSONAS_UNLOCKED, true)
                .putString("agent_persona", AgentPersona.NAVIGATOR.id)
                .apply()
            assertTrue(SeasonalPersonaUnlock.isUnlocked(ctx))
            assertTrue(
                AgentPersona.BAD_SANTA in SeasonalPersonaUnlock.visiblePersonas(
                    unlocked = SeasonalPersonaUnlock.isUnlocked(ctx),
                    currentPersonaId = AgentPersona.NAVIGATOR.id,
                ),
            )
            assertTrue("First share after preset restore should still celebrate once", SeasonalPersonaUnlock.unlockIfFirstTime(ctx))
            assertFalse("Second share must not celebrate again", SeasonalPersonaUnlock.unlockIfFirstTime(ctx))
        }

    @Test
    fun `AUTO background mode with unknown autoType preserves manualPreset in YearInReviewRepository`() =
        kotlinx.coroutines.test.runTest {
            val bgStore = DashboardBackgroundStore(ctx).apply {
                setManualPreset(CarPresetId.SEAL)
                setAutoMode()
                onAutoTypeDetected(999_999)
            }
            assertEquals(ResolvedDashboardBg.Preset(CarPresetId.GENERIC_SUV), bgStore.state.value.resolvedVisual())

            val tripDao = mockk<com.bydmate.app.data.local.dao.TripDao>(relaxed = true) {
                every { getByDateRange(any(), any()) } returns kotlinx.coroutines.flow.flowOf(emptyList())
            }
            val chargeDao = mockk<com.bydmate.app.data.local.dao.ChargeDao>(relaxed = true) {
                coEvery { getInRangeAsc(any(), any()) } returns emptyList()
            }
            val idleDao = mockk<com.bydmate.app.data.local.dao.IdleDrainDao>(relaxed = true) {
                coEvery { getSince(any()) } returns emptyList()
            }
            val battDao = mockk<com.bydmate.app.data.local.dao.BatterySnapshotDao>(relaxed = true) {
                every { getAll() } returns kotlinx.coroutines.flow.flowOf(emptyList())
            }
            val ruleDao = mockk<com.bydmate.app.data.local.dao.RuleDao>(relaxed = true) {
                coEvery { getEnabled() } returns emptyList()
            }
            val kindMonitor = mockk<com.bydmate.app.data.nativestack.VehicleKindMonitor>(relaxed = true) {
                every { kind } returns MutableStateFlow(VehicleKind.EV)
                coEvery { awaitCache() } returns Unit
            }
            val settingsRepo = mockk<SettingsRepository>(relaxed = true) {
                coEvery { getBatteryCapacity() } returns 72.9
                coEvery { getCurrencySymbol() } returns "₽"
                coEvery { getTgBackupConfig() } returns TgBackupConfig("", null, "", "")
            }
            val repo = YearInReviewRepository(tripDao, chargeDao, idleDao, battDao, ruleDao, settingsRepo, kindMonitor, bgStore)
            val loaded = repo.load2026(
                nowMs = java.time.ZonedDateTime.of(2026, 12, 10, 12, 0, 0, 0, java.time.ZoneOffset.UTC).toInstant().toEpochMilli(),
                zone = java.time.ZoneOffset.UTC,
            )
            assertEquals("Seal", loaded.defaultModelName)
            assertEquals(ResolvedDashboardBg.Preset(CarPresetId.SEAL), loaded.visual)
        }

    private fun contrastRatio(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color): Double {
        fun lin(c: Float): Double = if (c <= 0.03928f) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        fun lum(color: androidx.compose.ui.graphics.Color): Double =
            0.2126 * lin(color.red) + 0.7152 * lin(color.green) + 0.0722 * lin(color.blue)
        val l1 = maxOf(lum(a), lum(b))
        val l2 = minOf(lum(a), lum(b))
        return (l1 + 0.05) / (l2 + 0.05)
    }

    @Test
    fun `successful sendToTelegram unlocks and opens celebration`() {
        val sharePng = tmp.newFile("tg_unlock.png").apply { writeBytes(PNG_HEADER) }
        val exporter = mockk<YearInReviewExporter>(relaxed = true) {
            every { writeShareCachePng(any(), any()) } returns sharePng
        }
        val settingsRepo = mockk<SettingsRepository>(relaxed = true) {
            coEvery { getTgBackupConfig() } returns TgBackupConfig("tok", 42L, "bot", "chat")
        }
        val sink = mockk<TelegramBackupSink>(relaxed = true) {
            coEvery { sendPhoto(any(), any(), any(), any()) } returns Result.success(Unit)
        }
        val vm = buildVm(exporter = exporter, settingsRepository = settingsRepo, telegramBackupSink = sink)
        pollUntil { !vm.uiState.value.loading }

        vm.sendToTelegram()
        pollUntil { !vm.uiState.value.sendingTelegram && vm.uiState.value.showPersonaUnlockCelebration }
        assertTrue(SeasonalPersonaUnlock.isUnlocked(ctx))
        assertTrue(vm.uiState.value.showPersonaUnlockCelebration)
    }

    @Test
    fun `HolidayJinglePlayer synthesizes ~3s Jingle Bells PCM cleanly without clipping`() {
        val pcm = HolidayJinglePlayer.synthesizeJingleBellsPcm()
        val durationSec = pcm.size.toDouble() / HolidayJinglePlayer.SAMPLE_RATE_HZ
        assertTrue("Expected ~2.5-3.2s jingle, got $durationSec s", durationSec in 2.5..3.2)
        val maxAbs = pcm.maxOf { abs(it.toInt()) }
        assertTrue("Expected audible bell amplitude, got $maxAbs", maxAbs > 5_000)
        assertTrue("Expected headroom without hard clipping, got $maxAbs", maxAbs < Short.MAX_VALUE)
    }

    private fun buildVm(
        exporter: YearInReviewExporter = mockk(relaxed = true),
        settingsRepository: SettingsRepository = mockk(relaxed = true),
        telegramBackupSink: TelegramBackupSink = mockk(relaxed = true),
        lanAddressSource: CarLanAddressSource = CarLanAddressSource { "127.0.0.1" },
    ): YearInReviewViewModel {
        val loaded = YearInReviewLoaded(
            summary = sampleSummary(),
            visual = ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_3),
            defaultModelName = "Leopard 3",
            detectedAutoType = 164,
            telegramConfigured = true,
        )
        val repo = mockk<YearInReviewRepository>(relaxed = true) {
            every { vehicleKind } returns MutableStateFlow(VehicleKind.EV)
            coEvery { load2026(any(), any()) } returns loaded
        }
        return YearInReviewViewModel(ctx, repo, exporter, settingsRepository, telegramBackupSink, lanAddressSource)
    }

    private fun pollUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            if (condition()) return
            Thread.sleep(20)
        }
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue("Condition not met within ${timeoutMs}ms", condition())
    }

    private fun sampleSummary(): YearInReviewSummary = YearInReviewSummary(
        role = YearRole.ECO_NINJA,
        palette = YearRole.ECO_NINJA.palette,
        isHybrid = false,
        tripCount = 120,
        totalKm = 4_200.0,
        totalKwh = 640.0,
        totalDurationHours = 90.0,
        activeDays = 80,
        maxDayStreak = 12,
        avgConsKwhPer100 = 15.2,
        bestEcoTripKwhPer100 = 11.8,
        longestTripKm = 320.0,
        avgSpeedKmh = 48.0,
        peakHour = 18,
        firstTripMonth = Month.MARCH,
        lastTripMonth = Month.DECEMBER,
        chargeCount = 24,
        acShare = 0.75,
        dcShare = 0.25,
        nightAcShare = 0.65,
        maxChargePowerKw = 95.0,
        idleHours = 18.0,
        idleKwh = 32.0,
        qualifiedSoh = 99.0,
        costPer100Km = 42.0,
        currencySymbol = "₽",
        fullCycles = 8.8,
        totalFuelLiters = 0.0,
        totalHevKm = 0.0,
        evKm = 4_200.0,
        evKmShare = 1.0,
        hybridLitersPer100 = 0.0,
        hybridKwhPer100 = 0.0,
        maxZeroFuelStreak = 0,
        middleRightMetric = MiddleRightMetric.AC_SHARE,
        bonusMetric = BonusMetricKind.HIGH_SOH,
        facts = emptyList(),
    )

    companion object {
        private val PNG_HEADER = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        )
    }
}
