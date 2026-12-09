package com.bydmate.app.ui.stats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.RangeSetupRepository
import com.bydmate.app.data.repository.RealRangeRatesStore
import com.bydmate.app.data.repository.UsageLiveBridge
import com.bydmate.app.data.repository.UsageProfileRepository
import com.bydmate.app.domain.usage.RangeSetup
import com.bydmate.app.domain.usage.RealRangePolicy
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.TemperatureBand
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class StatsUiState(
    val kind: VehicleKind = VehicleKind.UNKNOWN,
    val setupDone: Boolean = false,
    /** Rates of the active vehicle profile; null until a profile and a rates row exist. */
    val rates: RealRangeRates? = null,
    val setup: RangeSetup? = null,
    /** The temperature band of the live range, null when the outside temperature is unknown. */
    val currentBand: TemperatureBand? = null,
)

@HiltViewModel
class StatsViewModel @Inject constructor(
    private val ratesStore: RealRangeRatesStore,
    private val profiles: UsageProfileRepository,
    private val usageLiveBridge: UsageLiveBridge,
    private val rangeSetup: RangeSetupRepository,
    private val vehicleKindMonitor: VehicleKindMonitor,
) : ViewModel() {
    val uiState: StateFlow<StatsUiState> = combine(
        vehicleKindMonitor.kind,
        rangeSetup.observeSetupDone(),
        // The stored rows are the trigger; the values are read again through getFor, which checks the profile.
        ratesStore.observe(),
        profiles.observe(),
        usageLiveBridge.realRange,
    ) { kind, done, _, profile, live ->
        val rates = profile?.let { runCatching { ratesStore.getFor(it.id) }.getOrNull() }
        val values = runCatching { rangeSetup.currentValues() }.getOrNull()
        StatsUiState(
            kind = kind,
            setupDone = done,
            rates = rates,
            setup = values?.let {
                RangeSetup(
                    it.engineStartPercent,
                    it.tankLitres,
                    profile?.petrolReservePercent ?: RealRangePolicy.DEFAULT_PETROL_RESERVE_PERCENT,
                )
            },
            currentBand = live?.band,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), StatsUiState())

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
