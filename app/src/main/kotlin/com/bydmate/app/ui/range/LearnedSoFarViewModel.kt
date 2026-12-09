package com.bydmate.app.ui.range

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.data.local.dao.UsageWindowCount
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.ProfileCase
import com.bydmate.app.data.repository.RangeSetupRepository
import com.bydmate.app.data.repository.RealRangeRatesStore
import com.bydmate.app.data.repository.SeedSummary
import com.bydmate.app.data.repository.UsageProfileRepository
import com.bydmate.app.domain.usage.RealRangeRates
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.roundToInt

/** What the "Learned so far" card shows: all-temperature totals of both sources. */
data class LearnedSoFar(
    val km: Int,
    val drives: Int,
    val sinceMs: Long,
    val batteryKmPerPercent: Double?,
    val petrolLitresPer100Km: Double?,
)

data class LearnedSoFarUiState(
    val learned: LearnedSoFar? = null,
    /** Past trips the first Save learned from; null when the seed did not run or used no trips. */
    val seedTrips: Int? = null,
    val profileCase: ProfileCase = ProfileCase.NONE,
    val profileRevision: Long? = null,
    val counts: List<UsageWindowCount> = emptyList(),
    val rates: RealRangeRates? = null,
    val seed: SeedSummary? = null,
) {
    fun diagnostics(screen: ScreenMetrics, nowWallMs: Long): List<String> =
        LearningDiagnostics.format(profileCase, profileRevision, counts, rates, seed, screen, nowWallMs)
}

@HiltViewModel
class LearnedSoFarViewModel @Inject constructor(
    private val ratesStore: RealRangeRatesStore,
    private val rangeSetup: RangeSetupRepository,
    private val profiles: UsageProfileRepository,
    private val db: AppDatabase,
    vehicleKindMonitor: VehicleKindMonitor,
) : ViewModel() {
    val isHybrid: StateFlow<Boolean> = vehicleKindMonitor.kind
        .map { it == VehicleKind.HYBRID }
        .stateIn(viewModelScope, SharingStarted.Eagerly, vehicleKindMonitor.kind.value == VehicleKind.HYBRID)

    val uiState: StateFlow<LearnedSoFarUiState> = combine(ratesStore.observe(), profiles.observe()) { _, _ -> }
        .map { load() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), LearnedSoFarUiState())

    suspend fun load(): LearnedSoFarUiState {
        val profile = profiles.get()
        val rates = profile?.let { ratesStore.getFor(it.id) }
        val seed = rangeSetup.seedSummary()
        return LearnedSoFarUiState(
            learned = rates?.let(::learnedOf),
            // A reset after the seed starts learning again, so the seed no longer explains the numbers.
            seedTrips = seed?.takeIf { s -> rates == null || rates.learningSinceMs <= s.atMs }
                ?.let { it.electricTrips + it.petrolTrips }?.takeIf { it > 0 },
            profileCase = rangeSetup.profileCase(),
            profileRevision = profile?.revision,
            counts = profile?.let { db.drivingUsageWindowDao().windowCounts(it.id) } ?: emptyList(),
            rates = rates,
            seed = seed,
        )
    }

    private fun learnedOf(r: RealRangeRates): LearnedSoFar {
        val e = r.electric.all
        val p = r.petrol.all
        return LearnedSoFar(
            km = (e.learnedKm + p.learnedKm).roundToInt(),
            drives = r.learnedDrives,
            sinceMs = r.learningSinceMs,
            // Stored rates are consumption: battery % per km and litres per km.
            batteryKmPerPercent = (1.0 / e.rate).takeIf { e.rate > 0.0 && e.rate.isFinite() },
            petrolLitresPer100Km = (p.rate * LITRES_PER_100_KM).takeIf { p.rate > 0.0 && p.rate.isFinite() },
        )
    }

    /** Learned rates go back to the estimates. Drives and trips stay. */
    fun resetLearning(): Job = viewModelScope.launch { rangeSetup.resetLearning() }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val LITRES_PER_100_KM = 100.0
    }
}
