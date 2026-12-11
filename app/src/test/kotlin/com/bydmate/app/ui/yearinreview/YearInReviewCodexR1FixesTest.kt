package com.bydmate.app.ui.yearinreview

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.backup.TelegramError
import com.bydmate.app.data.backup.TelegramSinkException
import com.bydmate.app.data.backup.TgBackupConfig
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.car.ResolvedDashboardBg
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.BatterySnapshotDao
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.local.dao.TripCounterStats
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.dao.TripTombstoneDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.kindMonitor
import com.bydmate.app.data.remote.InsightsManager
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.cost.CostCalculator
import com.bydmate.app.domain.yearinreview.MiddleRightMetric
import com.bydmate.app.domain.yearinreview.YearFact
import com.bydmate.app.domain.yearinreview.YearInReviewCalculator
import com.bydmate.app.domain.yearinreview.YearInReviewExporter
import com.bydmate.app.domain.yearinreview.YearInReviewInput
import com.bydmate.app.domain.yearinreview.YearInReviewLoaded
import com.bydmate.app.domain.yearinreview.YearInReviewRepository
import com.bydmate.app.domain.yearinreview.YearInReviewSummary
import com.bydmate.app.domain.yearinreview.YearRole
import com.bydmate.app.keypage.CarLanAddressSource
import com.bydmate.app.keypage.ImagePreviewCopy
import com.bydmate.app.keypage.LogDownloadMode
import com.bydmate.app.keypage.LogDownloadServer
import com.bydmate.app.ui.dashboard.DashboardViewModel
import com.bydmate.app.ui.settings.SettingsDestination
import com.bydmate.app.ui.settings.SettingsSearchIndex
import com.bydmate.app.ui.settings.SettingsSection
import com.bydmate.app.ui.theme.LightBydColors
import com.bydmate.app.ui.theme.LightSeasonalBadgeColors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass", "TooManyFunctions")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class YearInReviewCodexR1FixesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val utc: ZoneId = ZoneId.of("UTC")

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        LocalePreferences(ctx).setLanguage("en")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `R1-09 DM-i with null hevKm and null fuelLiters does not fabricate 100 pct EV or HYBRID_TRICKSTER or fake zero-fuel record`() {
        val trips = (1..20).map { day ->
            val start = ts(2026, 6, day, 12)
            TripEntity(
                startTs = start,
                endTs = start + 3_600_000L,
                distanceKm = 40.0,
                kwhConsumed = 6.0,
                avgSpeedKmh = 40.0,
                fuelLiters = null,
                hevKm = null,
            )
        }
        val summary = YearInReviewCalculator.calculate(
            YearInReviewInput(
                trips = trips,
                vehicleKind = VehicleKind.HYBRID,
                zone = utc,
            ),
        )
        assertFalse(summary.hasHybridSplitData)
        assertNotEquals(YearRole.HYBRID_TRICKSTER, summary.role)
        assertNotEquals(YearRole.ALL_RANGE_TANK, summary.role)
        assertNull(summary.bestEcoTripKwhPer100)

        val copy = YearInReviewStrings.buildCardCopy(ctx, summary, "Song Plus")
        assertFalse(copy.heroPrimaryValue.contains("100%"))
        assertNull(copy.heroEvProgressFraction)
        assertNotEquals("0 L", copy.midLeftValue)
        assertNotEquals("0 L", copy.bot2Value)
    }

    @Test
    fun `R1-10 non-finite and corrupt numeric values are filtered before aggregation and never produce NaN or crash Canvas`() {
        val trips = listOf(
            TripEntity(startTs = ts(2026, 3, 1, 10), endTs = ts(2026, 3, 1, 11), distanceKm = Double.POSITIVE_INFINITY, kwhConsumed = 5.0),
            TripEntity(startTs = ts(2026, 3, 2, 10), endTs = ts(2026, 3, 2, 11), distanceKm = 25.0, kwhConsumed = -50.0),
            TripEntity(startTs = ts(2026, 3, 3, 10), endTs = ts(2026, 3, 3, 11), distanceKm = 20.0, kwhConsumed = 99_999.0),
            TripEntity(startTs = ts(2026, 3, 4, 10), endTs = Long.MAX_VALUE, distanceKm = 15.0, kwhConsumed = 3.0),
            TripEntity(startTs = ts(2026, 3, 5, 10), endTs = ts(2026, 3, 5, 11), distanceKm = 30.0, kwhConsumed = 5.4, avgSpeedKmh = 45.0),
            TripEntity(startTs = ts(2026, 3, 6, 10), endTs = ts(2026, 3, 6, 11), distanceKm = 40.0, kwhConsumed = 7.2, avgSpeedKmh = 45.0),
        )
        val charges = listOf(
            ChargeEntity(startTs = ts(2026, 3, 5, 22), endTs = ts(2026, 3, 6, 2), kwhCharged = Double.POSITIVE_INFINITY, maxPowerKw = Double.NaN, type = "DC", status = "COMPLETED"),
            ChargeEntity(startTs = ts(2026, 3, 6, 22), endTs = ts(2026, 3, 7, 2), kwhCharged = 10.0, maxPowerKw = Double.NaN, type = "AC", status = "COMPLETED"),
        )
        val summary = YearInReviewCalculator.calculate(
            YearInReviewInput(
                trips = trips,
                charges = charges,
                latestSohIn2026 = Double.NaN,
                customGoodThreshold = Double.NaN,
                customBadThreshold = -5.0,
                zone = utc,
            ),
        )
        assertTrue(summary.totalKm.isFinite() && summary.totalKm >= 0.0)
        assertTrue(summary.totalKwh.isFinite() && summary.totalKwh >= 0.0)
        assertTrue(summary.avgConsKwhPer100.isFinite() && summary.avgConsKwhPer100 >= 0.0)
        assertTrue(summary.acShare.isFinite() && summary.acShare >= 0.0)
        assertTrue(summary.dcShare.isFinite() && summary.dcShare >= 0.0)
        assertTrue(summary.totalDurationHours.isFinite() && summary.totalDurationHours >= 0.0)
        assertNull(summary.qualifiedSoh)

        val bitmap = YearInReviewCardRenderer.renderBitmap(
            context = ctx,
            summary = summary,
            visual = ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_3),
            defaultModelName = "Leopard 3",
        )
        assertEquals(1080, bitmap.width)
        assertEquals(1920, bitmap.height)
        bitmap.recycle()
    }

    @Test
    fun `R1-12 body class uses detectedAutoType over manual silhouette preset and R1-11 UNKNOWN infers HYBRID from fuel trips`() {
        val bgStore = DashboardBackgroundStore(ctx).apply {
            setManualPreset(CarPresetId.LEOPARD_3)
            onAutoTypeDetected(SEAL_AUTO_TYPE)
        }
        val evTrips = weekdayTrips(count = 20, distanceKm = 60.0, kwhPer100 = 15.8)
        val evRepo = buildRepository(trips = evTrips, vehicleKind = VehicleKind.EV, bgStore = bgStore)
        assertEquals(VehicleKind.EV, evRepo.vehicleKind.value)

        val evLoaded = runBlocking { evRepo.load2026(nowMs = ts(2026, 12, 10, 12), zone = utc) }
        assertNotEquals(YearRole.ECO_NINJA, evLoaded.summary.role)

        val fuelTrips = weekdayTrips(count = 10, distanceKm = 60.0, kwhPer100 = 10.0, fuelLiters = 4.0, hevKm = 30.0)
        val unknownRepo = buildRepository(trips = fuelTrips, vehicleKind = VehicleKind.UNKNOWN, bgStore = bgStore)
        val unknownLoaded = runBlocking { unknownRepo.load2026(nowMs = ts(2026, 12, 10, 12), zone = utc) }
        assertTrue(unknownLoaded.summary.isHybrid)
        assertTrue(unknownLoaded.summary.hasHybridSplitData)
        assertTrue(YearInReviewRepository::class.java.declaredMethods.none { it.name == "has2026Trip" })
    }

    @Test
    fun `R1-13 free zero-cost trips count toward cost coverage and unpriced-fuel DM-i trips are excluded`() {
        val evTrips = listOf(
            TripEntity(startTs = ts(2026, 4, 1, 10), endTs = ts(2026, 4, 1, 11), distanceKm = 40.0, kwhConsumed = 6.0, cost = 4.0),
            TripEntity(startTs = ts(2026, 4, 2, 10), endTs = ts(2026, 4, 2, 11), distanceKm = 20.0, kwhConsumed = 3.0, cost = 0.0),
            TripEntity(startTs = ts(2026, 4, 3, 10), endTs = ts(2026, 4, 3, 11), distanceKm = 40.0, kwhConsumed = 6.0, cost = null),
        )
        val evSummary = YearInReviewCalculator.calculate(YearInReviewInput(trips = evTrips, zone = utc))
        assertNotNull(evSummary.costPer100Km)
        assertEquals(4.0 / 60.0 * 100.0, evSummary.costPer100Km!!, 0.01)

        val dmiTrips = listOf(
            TripEntity(
                startTs = ts(2026, 4, 4, 10),
                endTs = ts(2026, 4, 4, 11),
                distanceKm = 50.0,
                kwhConsumed = 4.0,
                fuelLiters = 3.0,
                hevKm = 25.0,
                cost = 2.0,
                fuelCost = null,
            ),
        )
        val dmiSummary = YearInReviewCalculator.calculate(
            YearInReviewInput(trips = dmiTrips, vehicleKind = VehicleKind.HYBRID, zone = utc),
        )
        assertNull(dmiSummary.costPer100Km)
    }

    @Test
    fun `R1-15 untyped charges do not inflate DC share or trigger AC_SHARE and PeakDcPower uses DC only`() {
        val trips = weekdayTrips(count = 12, distanceKm = 60.0, kwhPer100 = 18.0)
        val untypedCharges = (1..9).map { day ->
            ChargeEntity(startTs = ts(2026, 5, day, 14), kwhCharged = 20.0, maxPowerKw = 120.0, type = null, status = "COMPLETED")
        }
        val dcCharge = ChargeEntity(startTs = ts(2026, 5, 10, 14), kwhCharged = 20.0, maxPowerKw = 50.0, type = "DC", status = "COMPLETED")
        val mixedSummary = YearInReviewCalculator.calculate(
            YearInReviewInput(trips = trips, charges = untypedCharges + dcCharge, zone = utc),
        )
        assertEquals(0.10, mixedSummary.dcShare, 0.001)
        assertNotEquals(YearRole.FAST_CHARGE_HUNTER, mixedSummary.role)
        assertEquals(50.0, mixedSummary.maxChargePowerKw!!, 0.001)
        assertTrue(mixedSummary.facts.none { it is YearFact.PeakDcPower })

        val untypedOnlySummary = YearInReviewCalculator.calculate(
            YearInReviewInput(trips = trips, charges = untypedCharges.take(5), zone = utc),
        )
        assertNotEquals(MiddleRightMetric.AC_SHARE, untypedOnlySummary.middleRightMetric)
        assertNotEquals(MiddleRightMetric.DC_SHARE, untypedOnlySummary.middleRightMetric)
    }

    @Test
    fun `R1-17 facts fix DM-i PeakHour suppression, NightHomeCharging count gate, and TopWeekday exact 1_20 boundary`() {
        val dmiNightTrips = (1..5).map { day ->
            val start = ts(2026, 7, day, 23)
            TripEntity(startTs = start, endTs = start + 1_800_000L, distanceKm = 20.0, kwhConsumed = 2.0, fuelLiters = 1.0, hevKm = 10.0)
        }
        val dmiSummary = YearInReviewCalculator.calculate(
            YearInReviewInput(trips = dmiNightTrips, vehicleKind = VehicleKind.HYBRID, zone = utc),
        )
        assertTrue(dmiSummary.facts.contains(YearFact.PeakHour(23)))

        val threeNightAc = (1..3).map { day ->
            ChargeEntity(startTs = ts(2026, 7, day, 23), kwhCharged = 20.0, type = "AC", status = "COMPLETED")
        }
        val nightAcSummary = YearInReviewCalculator.calculate(
            YearInReviewInput(trips = dmiNightTrips.take(2), charges = threeNightAc, zone = utc),
        )
        assertTrue(nightAcSummary.facts.contains(YearFact.NightHomeCharging))

        val febMonday = LocalDate.of(2026, 2, 2)
        val weekdayTrips = listOf(
            tripOnDate(febMonday, 60.0),
            tripOnDate(febMonday, 60.0, hour = 14),
        ) + (1..6).map { offset -> tripOnDate(febMonday.plusDays(offset.toLong()), 580.0 / 6.0) }
        val weekdaySummary = YearInReviewCalculator.calculate(YearInReviewInput(trips = weekdayTrips, zone = utc))
        assertTrue(weekdaySummary.facts.contains(YearFact.TopWeekday(DayOfWeek.MONDAY)))
    }

    @Test
    fun `R1-02 QR and Telegram use isolated temp files and R2 marketing filename includes model and timestamp`() {
        val realExporter = YearInReviewExporter(ctx)
        val bytesA = PNG_HEADER + byteArrayOf(0x01, 0x02)
        val bytesB = PNG_HEADER + byteArrayOf(0x03, 0x04)
        val stamp = ts(2026, 12, 10, 19)
        val leopardName = YearInReviewExporter.buildFileName("Leopard 3", nowMs = stamp, zone = utc)
        assertEquals("BYDMate-BYD-Leopard-3-2026-20261210-190000.png", leopardName)
        assertEquals(
            "BYDMate-BYD-Song-Plus-2026-20261210-190000.png",
            YearInReviewExporter.buildFileName("BYD Song Plus", nowMs = stamp, zone = utc),
        )
        assertEquals(
            "BYDMate-BYD-2026-20261210-190000.png",
            YearInReviewExporter.buildFileName("Generic SUV", nowMs = stamp, zone = utc),
        )
        val fileA = realExporter.writeShareCachePng(bytesA, leopardName)
        val fileB = realExporter.writeShareCachePng(bytesB, leopardName)
        assertNotEquals(fileA.absolutePath, fileB.absolutePath)
        assertEquals(leopardName, fileA.name)
        assertEquals(leopardName, fileB.name)
        assertArrayEquals(bytesA, fileA.readBytes())
        assertArrayEquals(bytesB, fileB.readBytes())

        val savedBytes = slot<ByteArray>()
        val savedName = slot<String>()
        val exporterMock = mockk<YearInReviewExporter>(relaxed = true) {
            every { saveToDownloads(capture(savedBytes), capture(savedName)) } returns
                Result.success("Download/$leopardName")
        }
        val vm = buildYearInReviewViewModel(exporter = exporterMock)
        pollUntil { !vm.uiState.value.loading }

        vm.saveLocally()
        pollUntil { !vm.uiState.value.savingLocal && vm.uiState.value.statusMessage != null }

        assertTrue(savedBytes.isCaptured && savedBytes.captured.isNotEmpty())
        assertTrue(
            "Expected marketing+timestamp filename, got ${savedName.captured}",
            savedName.captured.matches(Regex("^BYDMate-BYD-Leopard-3-2026-\\d{8}-\\d{6}\\.png$")),
        )
    }

    @Test
    fun `R1-03 loadInitial exception does not crash ViewModel and R1-08 TelegramBackupSink rejects empty file and bad token`() {
        val failingRepo = mockk<YearInReviewRepository>(relaxed = true) {
            every { vehicleKind } returns MutableStateFlow(VehicleKind.EV)
            coEvery { load2026(any(), any()) } throws IllegalStateException("db broken")
        }
        val vm = YearInReviewViewModel(
            appContext = ctx,
            repository = failingRepo,
            exporter = mockk(relaxed = true),
            settingsRepository = mockk(relaxed = true),
            telegramBackupSink = mockk(relaxed = true),
            lanAddressSource = CarLanAddressSource { "127.0.0.1" },
        )
        pollUntil { !vm.uiState.value.loading }
        assertFalse(vm.uiState.value.loading)
        assertTrue(vm.uiState.value.loadFailed)
        assertFalse(vm.uiState.value.hasData)
        assertNotNull(vm.uiState.value.statusMessage)

        val server = MockWebServer()
        server.start()
        try {
            val sink = TelegramBackupSink(OkHttpClient(), server.url("/").toString().trimEnd('/'))
            val emptyFile = tmp.newFile("empty.png")
            val emptyRes = runBlocking { sink.sendPhoto("123:abc", 42L, emptyFile, "caption") }
            assertEquals(TelegramError.BAD_RESPONSE, (emptyRes.exceptionOrNull() as TelegramSinkException).error)

            val validFile = tmp.newFile("valid.png").apply { writeBytes(PNG_HEADER) }
            val badTokenRes = runBlocking { sink.sendPhoto("123:abc\nbad", 42L, validFile, "caption") }
            assertEquals(TelegramError.BAD_TOKEN, (badTokenRes.exceptionOrNull() as TelegramSinkException).error)
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `R1-07 YearInReviewExporter falls back to legacy Downloads on MediaStore exception`() {
        val throwingProvider = object : ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri {
                throw IllegalArgumentException("MediaStore Downloads unavailable")
            }
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        }
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, throwingProvider)

        val result = YearInReviewExporter(ctx).saveToDownloads(PNG_HEADER)
        assertTrue("Expected legacy fallback Result.success, got ${result.exceptionOrNull()}", result.isSuccess)
        val savedPath = result.getOrThrow()
        val savedFile = File(savedPath)
        try {
            assertTrue(savedPath.endsWith(YearInReviewExporter.DEFAULT_FILE_NAME))
            assertArrayEquals(PNG_HEADER, savedFile.readBytes())
        } finally {
            savedFile.delete()
        }
    }

    @Test
    fun `R1-25 LogDownloadServer renders localized ImagePreviewCopy and serves BYDMate-2026 png`() {
        val isolatedDir = tmp.newFolder("s-1")
        val pngFile = File(isolatedDir, "BYDMate-2026.png").apply { writeBytes(PNG_HEADER) }
        val server = LogDownloadServer(
            file = pngFile,
            onEnded = {},
            mode = LogDownloadMode.IMAGE_PREVIEW_PAGE,
            imagePreviewCopy = ImagePreviewCopy(
                title = "Podsumowanie 2026",
                saveButtonLabel = "Zapisz",
                saveHint = "Wskazowka",
                langTag = "pl",
            ),
        )
        try {
            val port = server.start()
            val token = server.token

            val pageConn = openHttp(port, "/card/$token", "GET")
            assertEquals(200, pageConn.responseCode)
            val html = pageConn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            assertTrue(html.contains("<html lang=\"pl\">"))
            assertTrue(html.contains("Podsumowanie 2026"))
            assertTrue(html.contains("Zapisz"))
            assertTrue(html.contains("Wskazowka"))
            pageConn.disconnect()

            val dlConn = openHttp(port, "/card/$token/download", "GET")
            assertEquals(200, dlConn.responseCode)
            val disp = dlConn.getHeaderField("Content-Disposition").orEmpty()
            assertTrue(disp.contains("BYDMate-2026.png"))
            dlConn.disconnect()
        } finally {
            server.stop()
        }
    }

    @Test
    fun `R1-25 R1-26 R1-29 plurals, decimal comma in cost, Polish search keyword, and light-theme WCAG contrast`() {
        assertEquals("4,20 €", YearInReviewCalculator.formatCompactCost(4.2, "€", useComma = true))

        val oneTripSummary = YearInReviewCalculator.calculate(
            YearInReviewInput(
                trips = listOf(TripEntity(startTs = ts(2026, 6, 1, 12), endTs = ts(2026, 6, 1, 13), distanceKm = 25.0, kwhConsumed = 4.5)),
                zone = utc,
            ),
        )
        LocalePreferences(ctx).setLanguage("ru")
        val ruCopy = YearInReviewStrings.buildCardCopy(ctx, oneTripSummary, "Leopard 3")
        assertFalse(ruCopy.midLeftSubtitle.contains("1 поездок"))
        assertFalse(ruCopy.bot1Value.contains("1 дней"))

        LocalePreferences(ctx).setLanguage("en")
        val enCopy = YearInReviewStrings.buildCardCopy(ctx, oneTripSummary, "Leopard 3")
        assertFalse(enCopy.midLeftSubtitle.contains("1 trips"))
        assertFalse(enCopy.bot1Value.contains("1 days"))

        val expectedDest = SettingsDestination(SettingsSection.HELP_ABOUT, SettingsSearchIndex.SUBPAGE_YEAR_IN_REVIEW)
        val yirMatches = SettingsSearchIndex.search("Podsumowanie 2026")
        assertTrue(yirMatches.any { it.destination == expectedDest })
        assertNotNull(yirMatches.first { it.destination == expectedDest }.titleRes)

        // R2 Russian plural for idle climate hours: 93 -> "93 часа", 1 -> "1 час", 95 -> "95 часов"
        LocalePreferences(ctx).setLanguage("ru")
        val pluralSummary = sampleSummary().copy(
            facts = listOf(YearFact.IdleClimate(93), YearFact.IdleClimate(1)),
        )
        val pluralCopy = YearInReviewStrings.buildCardCopy(ctx, pluralSummary, "Leopard 3")
        assertTrue("Expected '93 часа', got ${pluralCopy.factLines}", pluralCopy.factLines[0].startsWith("93 часа "))
        assertTrue("Expected '1 час', got ${pluralCopy.factLines}", pluralCopy.factLines[1].startsWith("1 час "))
        LocalePreferences(ctx).setLanguage("en")

        val fg = LightSeasonalBadgeColors.label.toArgb()
        assertTrue(ColorUtils.calculateContrast(fg, LightBydColors.navyDark.toArgb()) >= 4.5)
        assertTrue(ColorUtils.calculateContrast(fg, LightBydColors.navyDeep.toArgb()) >= 4.5)

        val throwingDao = mockk<TripDao>(relaxed = true) {
            every { getAll() } returns flowOf(emptyList())
            every { getByDateRange(any(), any()) } returns flowOf(emptyList())
            every { getRecent(any()) } returns flowOf(emptyList())
            every { observeCounterStats(any(), any()) } returns flowOf(TripCounterStats(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L))
            every { observeHasDrivingTripInRange(any(), any(), any(), any()) } returns flow<Boolean> { throw IllegalStateException("db broken") }
        }
        val tripRepo = TripRepository(throwingDao, mockk<TripPointDao>(relaxed = true), mockk<TripTombstoneDao>(relaxed = true), mockk<AppDatabase>(relaxed = true))
        val vm = buildDashboardViewModel(tripRepo)
        testDispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.uiState.value.showSeasonal2026)
        assertNotNull(runCatching { tripRepo.observeHasDrivingTripInRange(0L, 1L) }.getOrNull())
    }

    @Test
    fun `R2 fixes hybrid unknown hevKm with positive fuel, charge tile mixed types, unmapped autoType preserving manual preset, and DriveHoursDays dedup`() {
        // F9: hybrid trips with fuelLiters > 0 and hevKm == null must NOT count as 100% EV
        val unknownHevFuelTrips = (1..10).map { day ->
            val start = ts(2026, 6, day, 12)
            TripEntity(
                startTs = start,
                endTs = start + 3_600_000L,
                distanceKm = 80.0,
                kwhConsumed = 4.0,
                fuelLiters = 5.0,
                hevKm = null,
            )
        }
        val f9Summary = YearInReviewCalculator.calculate(
            YearInReviewInput(trips = unknownHevFuelTrips, vehicleKind = VehicleKind.HYBRID, zone = utc),
        )
        assertFalse("fuel > 0 with hevKm == null must not fabricate hybrid split", f9Summary.hasHybridSplitData)
        assertEquals(0.0, f9Summary.evKmShare, 0.001)
        assertNotEquals(YearRole.HYBRID_TRICKSTER, f9Summary.role)

        // Charge tile R2: 6 total completed charges (3 AC + 3 untyped) still selects AC_SHARE
        val trips = weekdayTrips(count = 12, distanceKm = 60.0, kwhPer100 = 18.0)
        val mixedCharges = (1..3).map { day ->
            ChargeEntity(startTs = ts(2026, 5, day, 23), kwhCharged = 30.0, type = "AC", status = "COMPLETED")
        } + (4..6).map { day ->
            ChargeEntity(startTs = ts(2026, 5, day, 14), kwhCharged = 15.0, type = null, status = "COMPLETED")
        }
        val mixedSummary = YearInReviewCalculator.calculate(
            YearInReviewInput(trips = trips, charges = mixedCharges, zone = utc),
        )
        assertEquals(MiddleRightMetric.AC_SHARE, mixedSummary.middleRightMetric)

        // F12: unmapped detectedAutoType must NOT override user's manual preset (SEAL sedan vs GENERIC_SUV)
        val bgStore = DashboardBackgroundStore(ctx).apply {
            setManualPreset(CarPresetId.SEAL)
            onAutoTypeDetected(999_999)
        }
        val sedanTrips = weekdayTrips(count = 20, distanceKm = 60.0, kwhPer100 = 15.8)
        val f12Repo = buildRepository(trips = sedanTrips, vehicleKind = VehicleKind.EV, bgStore = bgStore)
        val f12Loaded = runBlocking { f12Repo.load2026(nowMs = ts(2026, 12, 10, 12), zone = utc) }
        assertEquals("Seal", f12Loaded.defaultModelName)
        assertNotEquals(YearRole.ECO_NINJA, f12Loaded.summary.role)

        // F17: EV bottom bar already displays total hours, so DriveHoursDays fact must be suppressed
        val longHoursTrips = (1..60).map { idx ->
            val start = ts(2026, 2, 1, 10) + idx * 86_400_000L
            TripEntity(
                startTs = start,
                endTs = start + 5_400_000L, // 1.5h each -> 90h total
                distanceKm = 60.0,
                kwhConsumed = 10.8,
                avgSpeedKmh = 40.0,
            )
        }
        val evHoursSummary = YearInReviewCalculator.calculate(
            YearInReviewInput(trips = longHoursTrips, vehicleKind = VehicleKind.EV, zone = utc),
        )
        assertTrue(evHoursSummary.facts.none { it is YearFact.DriveHoursDays })
    }

    private fun ts(year: Int, month: Int, day: Int, hour: Int): Long =
        ZonedDateTime.of(year, month, day, hour, 0, 0, 0, utc).toInstant().toEpochMilli()

    private fun tripOnDate(date: LocalDate, distanceKm: Double, hour: Int = 12): TripEntity {
        val start = ts(date.year, date.monthValue, date.dayOfMonth, hour)
        return TripEntity(startTs = start, endTs = start + 3_600_000L, distanceKm = distanceKm, kwhConsumed = distanceKm * 0.16, avgSpeedKmh = 45.0)
    }

    private fun weekdayTrips(
        count: Int,
        distanceKm: Double,
        kwhPer100: Double,
        fuelLiters: Double? = null,
        hevKm: Double? = null,
    ): List<TripEntity> {
        val result = ArrayList<TripEntity>(count)
        var date = LocalDate.of(2026, 2, 1)
        while (result.size < count) {
            if (date.dayOfWeek != DayOfWeek.SATURDAY && date.dayOfWeek != DayOfWeek.SUNDAY) {
                val start = ts(date.year, date.monthValue, date.dayOfMonth, 12)
                result += TripEntity(
                    startTs = start,
                    endTs = start + ((distanceKm / 45.0) * 3_600_000.0).toLong(),
                    distanceKm = distanceKm,
                    kwhConsumed = distanceKm * kwhPer100 / 100.0,
                    kwhPer100km = kwhPer100,
                    avgSpeedKmh = 45.0,
                    fuelLiters = fuelLiters,
                    hevKm = hevKm,
                )
            }
            date = date.plusDays(1)
        }
        return result
    }

    private fun buildRepository(trips: List<TripEntity>, vehicleKind: VehicleKind, bgStore: DashboardBackgroundStore): YearInReviewRepository {
        val tripDao = mockk<TripDao>(relaxed = true) { every { getByDateRange(any(), any()) } returns flowOf(trips) }
        val chargeDao = mockk<ChargeDao>(relaxed = true) { coEvery { getInRangeAsc(any(), any()) } returns emptyList() }
        val idleDao = mockk<IdleDrainDao>(relaxed = true) { coEvery { getSince(any()) } returns emptyList() }
        val batDao = mockk<BatterySnapshotDao>(relaxed = true) { every { getAll() } returns flowOf(emptyList()) }
        val ruleDao = mockk<RuleDao>(relaxed = true) { coEvery { getEnabled() } returns emptyList() }
        val settingsRepo = mockk<SettingsRepository>(relaxed = true) {
            coEvery { getBatteryCapacity() } returns 72.9
            coEvery { getCustomConsumptionGoodThreshold() } returns null
            coEvery { getCustomConsumptionBadThreshold() } returns null
            coEvery { getCurrencySymbol() } returns "BYN"
            coEvery { getTgBackupConfig() } returns TgBackupConfig("", null, "", "")
        }
        return YearInReviewRepository(tripDao, chargeDao, idleDao, batDao, ruleDao, settingsRepo, kindMonitor(vehicleKind), bgStore)
    }

    private fun buildYearInReviewViewModel(exporter: YearInReviewExporter): YearInReviewViewModel {
        val loaded = YearInReviewLoaded(
            summary = sampleSummary(),
            visual = ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_3),
            defaultModelName = "Leopard 3",
            detectedAutoType = 164,
            telegramConfigured = false,
        )
        val repository = mockk<YearInReviewRepository>(relaxed = true) {
            every { vehicleKind } returns MutableStateFlow(VehicleKind.EV)
            coEvery { load2026(any(), any()) } returns loaded
        }
        return YearInReviewViewModel(ctx, repository, exporter, mockk(relaxed = true), mockk(relaxed = true), CarLanAddressSource { "127.0.0.1" })
    }

    private fun buildDashboardViewModel(tripRepo: TripRepository): DashboardViewModel {
        val settingsRepo = SettingsRepository(mockk<SettingsDao>(relaxed = true), mockk<LocalePreferences>(relaxed = true))
        val adbMonitor = mockk<AdbVerdictMonitor>(relaxed = true) {
            every { verdict } returns MutableStateFlow(null)
            every { checking } returns MutableStateFlow(false)
        }
        val costCalc = mockk<CostCalculator>(relaxed = true) { every { pricingVersion } returns MutableStateFlow(0L) }
        val tariffDao = mockk<TariffPeriodDao>(relaxed = true) { coEvery { getAllAsc() } returns emptyList() }
        return DashboardViewModel(
            appContext = ctx,
            tripRepository = tripRepo,
            settingsRepository = settingsRepo,
            idleDrainDao = mockk<IdleDrainDao>(relaxed = true),
            insightsManager = mockk<InsightsManager>(relaxed = true),
            batteryStateRepository = mockk<BatteryStateRepository>(relaxed = true),
            adbVerdictMonitor = adbMonitor,
            tripCounterResets = TripCounterResets(settingsRepo),
            vehicleKindMonitor = kindMonitor(VehicleKind.EV),
            tariffPeriodDao = tariffDao,
            costCalculator = costCalc,
            dashboardBackgroundStore = DashboardBackgroundStore(ctx),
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

    private fun openHttp(port: Int, path: String, method: String): HttpURLConnection =
        (URI.create("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 2_000
            readTimeout = 2_000
            instanceFollowRedirects = false
        }

    private fun sampleSummary(): YearInReviewSummary = YearInReviewSummary(
        role = YearRole.ECO_NINJA,
        palette = YearRole.ECO_NINJA.palette,
        isHybrid = false,
        tripCount = 100,
        totalKm = 2_000.0,
        totalKwh = 310.0,
        totalDurationHours = 45.0,
        activeDays = 50,
        maxDayStreak = 7,
        avgConsKwhPer100 = 15.5,
        bestEcoTripKwhPer100 = 12.1,
        longestTripKm = 180.0,
        avgSpeedKmh = 44.0,
        peakHour = 18,
        firstTripMonth = Month.MARCH,
        lastTripMonth = Month.DECEMBER,
        chargeCount = 20,
        acShare = 0.8,
        dcShare = 0.2,
        nightAcShare = 0.6,
        maxChargePowerKw = 60.0,
        idleHours = 4.0,
        idleKwh = 8.0,
        qualifiedSoh = 98.0,
        costPer100Km = 25.0,
        currencySymbol = "BYN",
        fullCycles = 4.2,
        totalFuelLiters = 0.0,
        totalHevKm = 0.0,
        evKm = 2_000.0,
        evKmShare = 1.0,
        hybridLitersPer100 = 0.0,
        hybridKwhPer100 = 0.0,
        maxZeroFuelStreak = 0,
        middleRightMetric = MiddleRightMetric.AC_SHARE,
        bonusMetric = com.bydmate.app.domain.yearinreview.BonusMetricKind.HIGH_SOH,
        facts = listOf(YearFact.NightHomeCharging),
    )

    companion object {
        private const val SEAL_AUTO_TYPE = 138
        private val PNG_HEADER = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        )
    }
}
