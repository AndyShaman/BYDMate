package com.bydmate.app.domain.yearinreview

import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.CarVisualCatalog
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.car.DashboardBgMode
import com.bydmate.app.data.car.DashboardBgState
import com.bydmate.app.data.car.ResolvedDashboardBg
import com.bydmate.app.data.local.dao.BatterySnapshotDao
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.DailyBatterySnapshotDao
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.SettingsRepository
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/** Loaded 2026 Year-in-Review summary paired with dashboard visual and share readiness state. */
data class YearInReviewLoaded(
    val summary: YearInReviewSummary,
    val visual: ResolvedDashboardBg,
    val defaultModelName: String,
    val detectedAutoType: Int?,
    val telegramConfigured: Boolean,
)

/** Loads Room, settings, and vehicle metadata for the 2026 Year-in-Review calculation. */
@Singleton
class YearInReviewRepository @Suppress("LongParameterList") private constructor( // Hilt-injected read-only sources
    private val tripDao: TripDao,
    private val chargeDao: ChargeDao,
    private val idleDrainDao: IdleDrainDao,
    private val batterySnapshotDao: BatterySnapshotDao,
    private val ruleDao: RuleDao,
    private val settingsRepository: SettingsRepository,
    private val vehicleKindMonitor: VehicleKindMonitor,
    private val dashboardBackgroundStore: DashboardBackgroundStore,
    private val dailyBatterySnapshotDao: DailyBatterySnapshotDao?,
    @Suppress("UNUSED_PARAMETER") internalInit: Boolean,
) {
    @Inject
    @Suppress("LongParameterList") // Hilt-injected read-only sources
    constructor(
        tripDao: TripDao,
        chargeDao: ChargeDao,
        idleDrainDao: IdleDrainDao,
        batterySnapshotDao: BatterySnapshotDao,
        ruleDao: RuleDao,
        settingsRepository: SettingsRepository,
        vehicleKindMonitor: VehicleKindMonitor,
        dashboardBackgroundStore: DashboardBackgroundStore,
        dailyBatterySnapshotDao: DailyBatterySnapshotDao,
    ) : this(
        tripDao = tripDao,
        chargeDao = chargeDao,
        idleDrainDao = idleDrainDao,
        batterySnapshotDao = batterySnapshotDao,
        ruleDao = ruleDao,
        settingsRepository = settingsRepository,
        vehicleKindMonitor = vehicleKindMonitor,
        dashboardBackgroundStore = dashboardBackgroundStore,
        dailyBatterySnapshotDao = dailyBatterySnapshotDao,
        internalInit = false,
    )

    @Suppress("LongParameterList") // legacy test constructor without DailyBatterySnapshotDao
    constructor(
        tripDao: TripDao,
        chargeDao: ChargeDao,
        idleDrainDao: IdleDrainDao,
        batterySnapshotDao: BatterySnapshotDao,
        ruleDao: RuleDao,
        settingsRepository: SettingsRepository,
        vehicleKindMonitor: VehicleKindMonitor,
        dashboardBackgroundStore: DashboardBackgroundStore,
    ) : this(
        tripDao = tripDao,
        chargeDao = chargeDao,
        idleDrainDao = idleDrainDao,
        batterySnapshotDao = batterySnapshotDao,
        ruleDao = ruleDao,
        settingsRepository = settingsRepository,
        vehicleKindMonitor = vehicleKindMonitor,
        dashboardBackgroundStore = dashboardBackgroundStore,
        dailyBatterySnapshotDao = null,
        internalInit = false,
    )
    val vehicleKind: StateFlow<VehicleKind> get() = vehicleKindMonitor.kind

    /** Loads all 2026 data bounded by [YearInReviewWindow] and computes the Year-in-Review summary. */
    suspend fun load2026(
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): YearInReviewLoaded {
        vehicleKindMonitor.awaitCache()
        val from = YearInReviewWindow.startMs(zone)
        val to = YearInReviewWindow.queryEndMs(nowMs, zone)
        val hasRange = to >= from

        val trips = if (hasRange) tripDao.getByDateRange(from, to).first().sortedBy { it.startTs } else emptyList()
        val charges = if (hasRange) chargeDao.getInRangeAsc(from, to) else emptyList()
        val idleDrains = if (hasRange) idleDrainDao.getSince(from).filter { it.startTs <= to } else emptyList()
        val latestSoh = if (hasRange) loadLatestSoh(from, to) else null
        val activeRulesCount = ruleDao.getEnabled().size

        val bgState = dashboardBackgroundStore.state.value
        val rawVisual = bgState.resolvedVisual()
        val (carPreset, defaultModelName) = resolveCarMetadata(bgState, rawVisual)
        val visual = if (
            rawVisual is ResolvedDashboardBg.Preset &&
            rawVisual.preset == CarPresetId.GENERIC_SUV &&
            carPreset != CarPresetId.GENERIC_SUV
        ) {
            ResolvedDashboardBg.Preset(carPreset)
        } else {
            rawVisual
        }
        val effectiveVehicleKind = resolveEffectiveVehicleKind(trips)

        val input = YearInReviewInput(
            trips = trips,
            charges = charges,
            idleDrains = idleDrains,
            latestSohIn2026 = latestSoh,
            vehicleKind = effectiveVehicleKind,
            carPreset = carPreset,
            batteryCapacityKwh = settingsRepository.getBatteryCapacity(),
            customGoodThreshold = settingsRepository.getCustomConsumptionGoodThreshold(),
            customBadThreshold = settingsRepository.getCustomConsumptionBadThreshold(),
            currencySymbol = settingsRepository.getCurrencySymbol(),
            activeRulesCount = activeRulesCount,
            nowMs = nowMs,
            zone = zone,
        )
        val summary = YearInReviewCalculator.calculate(input)
        val telegramConfigured = settingsRepository.getTgBackupConfig().configured

        return YearInReviewLoaded(
            summary = summary,
            visual = visual,
            defaultModelName = defaultModelName,
            detectedAutoType = bgState.detectedAutoType,
            telegramConfigured = telegramConfigured,
        )
    }

    private suspend fun loadLatestSoh(from: Long, to: Long): Double? =
        if (dailyBatterySnapshotDao != null) {
            dailyBatterySnapshotDao.getLatestSohInRange(from, to)
        } else {
            batterySnapshotDao.getAll().first()
                .firstOrNull { it.timestamp in from..to && it.sohPercent != null }
                ?.sohPercent
        }

    private fun resolveCarMetadata(
        bgState: DashboardBgState,
        visual: ResolvedDashboardBg,
    ): Pair<CarPresetId, String> {
        val manualPreset = when (bgState.mode) {
            DashboardBgMode.PRESET -> (visual as? ResolvedDashboardBg.Preset)?.preset ?: bgState.manualPreset
            else -> bgState.manualPreset
        }
        val detectedPreset = bgState.detectedAutoType
            ?.takeIf { CarVisualCatalog.modelLabelForAutoType(it) != null }
            ?.let(CarVisualCatalog::presetForAutoType)
        val carPreset = detectedPreset
            ?: manualPreset
            ?: CarPresetId.GENERIC_SUV
        val defaultModelName = CarVisualCatalog.modelLabelForAutoType(bgState.detectedAutoType)
            ?: manualPreset?.displayName
            ?: carPreset.displayName
        return carPreset to defaultModelName
    }

    private fun resolveEffectiveVehicleKind(trips: List<TripEntity>): VehicleKind {
        val monitoredKind = vehicleKindMonitor.kind.value
        return if (monitoredKind == VehicleKind.UNKNOWN && trips.any { it.fuelLiters != null || it.hevKm != null }) {
            VehicleKind.HYBRID
        } else {
            monitoredKind
        }
    }
}
