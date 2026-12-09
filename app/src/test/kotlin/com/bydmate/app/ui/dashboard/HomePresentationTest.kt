package com.bydmate.app.ui.dashboard

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.domain.usage.RateBasis
import com.bydmate.app.domain.usage.RealRange
import com.bydmate.app.domain.usage.RealRangeEvidence
import com.bydmate.app.domain.usage.RealRangePart
import com.bydmate.app.domain.usage.RealRangeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HomePresentationTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val now = 10_000_000_000L

    @Suppress("LongParameterList") // test factory: every override is optional
    private fun part(
        km: Double, low: Double, high: Double, evidence: RealRangeEvidence = RealRangeEvidence.LEARNED,
        learnedKm: Double = 1240.0, rough: Boolean = false, carKm: Int? = null,
    ) = RealRangePart(km, low, high, rough, evidence, learnedKm, RateBasis.ALL_TEMPERATURES, carKm)

    private fun live(
        e: RealRangePart = part(28.0, 25.0, 31.0, carKm = 74),
        p: RealRangePart = part(635.0, 600.0, 660.0, carKm = 860),
        effect: Int? = null,
    ) = RealRange(
        RealRangeStatus.LIVE, e, p, e.km + p.km, e.lowKm + p.lowKm, e.highKm + p.highKm,
        null, effect, null,
    )

    private fun hybrid(range: RealRange?, extra: DashboardUiState.() -> DashboardUiState = { this }) =
        DashboardUiState(
            vehicleKind = VehicleKind.HYBRID, realRange = range, soc = 64, fuelPercent = 78,
            exteriorTemp = 3, rangeEngineStartPercent = 30, rangeTankLitres = 83.0,
        ).extra()

    @Test fun `hybrid hero shows combined rounded to 10 and the car's total small`() {
        val hero = homeHero(ctx, hybrid(live()), now)
        assertEquals("660 km", hero.heroText)
        assertEquals("Likely 630–690 km · car shows 934 km", hero.bandText)
    }

    @Test fun `each source line shows its own evidence`() {
        val hero = homeHero(ctx, hybrid(live()), now)
        assertEquals("Battery", hero.electric!!.title)
        assertEquals("64% · stops at 30%", hero.electric!!.detail)
        assertEquals("28 km", hero.electric!!.kmText)
        assertEquals("car 74", hero.electric!!.carText)
        assertEquals("Petrol", hero.petrol!!.title)
        assertEquals("78% · about 65 L", hero.petrol!!.detail)
        assertEquals("635 km", hero.petrol!!.kmText)
        assertEquals("car 860", hero.petrol!!.carText)
    }

    @Test fun `rough band is named a rough guess`() {
        val e = part(28.0, 20.0, 36.0, rough = true)
        val p = part(550.0, 540.0, 800.0, rough = true)
        val hero = homeHero(ctx, hybrid(live(e, p)), now)
        assertEquals("Rough guess 560–840 km", hero.bandText)
    }

    @Test fun `hero label is the weaker source`() {
        val learned = part(28.0, 25.0, 31.0, RealRangeEvidence.LEARNED, 1240.0)
        val estimate = part(635.0, 600.0, 660.0, RealRangeEvidence.YOUR_ESTIMATE, 0.0)
        val learning = part(635.0, 600.0, 660.0, RealRangeEvidence.LEARNING, 64.0)
        assertEquals("Using your estimates", homeHero(ctx, hybrid(live(learned, estimate)), now).evidenceLabel)
        assertEquals("Learning · 64 km", homeHero(ctx, hybrid(live(learned, learning)), now).evidenceLabel)
        assertEquals("Learned from 1,240 km", homeHero(ctx, hybrid(live(learned, learned)), now).evidenceLabel)
    }

    @Test fun `last known shows minutes ago`() {
        val base = live()
        val range = base.copy(status = RealRangeStatus.LAST_KNOWN, lastKnownAtWallMs = now - 12 * 60_000L)
        val hero = homeHero(ctx, hybrid(range), now)
        assertEquals("Last known · 12 min ago", hero.statusText)
        assertEquals("660 km", hero.heroText)
    }

    @Test fun `waiting when nothing is known`() {
        val waiting = RealRange(RealRangeStatus.WAITING, null, null, null, null, null, null, null, null)
        val hero = homeHero(ctx, hybrid(waiting), now)
        assertEquals("Waiting for car data", hero.statusText)
        assertNull(hero.heroText)
        assertNull(hero.electric)
        assertNull(hero.petrol)
    }

    @Test fun `a car without a range yet says waiting`() {
        val unknown = homeHero(ctx, DashboardUiState(vehicleKind = VehicleKind.UNKNOWN, estimatedRangeKm = null), now)
        assertNull(unknown.heroText)
        assertEquals("Waiting for car data", unknown.statusText)
        val ev = homeHero(ctx, DashboardUiState(vehicleKind = VehicleKind.EV, estimatedRangeKm = null), now)
        assertEquals("Waiting for car data", ev.statusText)
    }

    @Test fun `EV hero keeps the estimate and has no petrol line`() {
        val state = DashboardUiState(vehicleKind = VehicleKind.EV, estimatedRangeKm = 312.4)
        val hero = homeHero(ctx, state, now)
        assertEquals("312 km", hero.heroText)
        assertNull(hero.petrol)
        assertNull(hero.evidenceLabel)
        assertNull(hero.temperatureText)
    }

    @Test fun `temperature line hidden without effect`() {
        assertNull(homeHero(ctx, hybrid(live(effect = null)), now).temperatureText)
        assertEquals(
            "3 °C. Your battery range is about 18% shorter than in mild weather.",
            homeHero(ctx, hybrid(live(effect = 18)), now).temperatureText,
        )
    }

    @Test fun `hybrid drive splits battery and petrol km`() {
        val state = hybrid(live()) {
            copy(
                sessionStartedAt = now - 41 * 60_000L, tripDistanceKm = 24.0, currentEngineKm = 5.0,
                currentPetrol = HybridPetrolPresentation(0.6, null, litresPartial = false, ratePartial = false),
            )
        }
        val drive = homeDrive(ctx, state, now)
        assertEquals(HomeDriveKind.THIS_DRIVE, drive.kind)
        assertEquals("41 min", drive.durationText)
        assertEquals("24 km", drive.distanceText)
        assertEquals("19 km", drive.batteryText)
        assertEquals("5 km · 0.6 L", drive.petrolText)
    }

    @Test fun `hybrid without a session shows the last drive`() {
        val trip = TripEntity(startTs = 1L, distanceKm = 12.0, socStart = 100, socEnd = 85, hevKm = 0.0, fuelLiters = 0.0)
        val drive = homeDrive(ctx, hybrid(live()) { copy(lastTrip = trip) }, now)
        assertEquals(HomeDriveKind.LAST_DRIVE, drive.kind)
        assertEquals("12 km", drive.distanceText)
        assertEquals("12 km · 15%", drive.batteryText)
        assertEquals("0 km · 0.0 L", drive.petrolText)
        assertNotNull(drive.title)
    }

    @Test fun `EV drive shows km and kWh per 100 km`() {
        val state = DashboardUiState(
            vehicleKind = VehicleKind.EV, sessionStartedAt = now - 65 * 60_000L, tripDistanceKm = 30.0, consumption = 15.25,
        )
        val drive = homeDrive(ctx, state, now)
        assertEquals(HomeDriveKind.THIS_DRIVE, drive.kind)
        assertEquals("30 km", drive.distanceText)
        assertEquals("1 h 5 min", drive.durationText)
        assertEquals("15.3 kWh/100 km", drive.consumptionText)
        assertNull(drive.batteryText)
        assertNull(drive.petrolText)
    }
}
