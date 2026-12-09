package com.bydmate.app.ui.range

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.data.repository.ProfileCase
import com.bydmate.app.data.repository.RangeSetupRepository
import com.bydmate.app.data.repository.RangeSetupValues
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.roundToInt

data class RangeSetupUiState(
    val values: RangeSetupValues = RangeSetupValues(0, 0.0, 0.0, 0.0),
    val case: ProfileCase = ProfileCase.NONE,
    val askSameCar: Boolean = false,
    val sameCar: Boolean? = null,
    val saving: Boolean = false,
    val saved: Boolean = false,
    val error: String? = null,
)

@HiltViewModel
class RangeSetupViewModel @Inject constructor(private val repo: RangeSetupRepository) : ViewModel() {
    private val state = MutableStateFlow(RangeSetupUiState())
    val uiState: StateFlow<RangeSetupUiState> = state.asStateFlow()

    init {
        viewModelScope.launch {
            val case = repo.profileCase()
            val values = repo.currentValues()
            state.update { it.copy(values = values, case = case, askSameCar = case == ProfileCase.OTHER_INSTALLATION) }
        }
    }

    private fun snap(v: Double, step: Double, min: Double, max: Double): Double =
        ((v / step).roundToInt() * step).coerceIn(min, max)

    fun setEngineStart(v: Int) = state.update {
        it.copy(values = it.values.copy(engineStartPercent = snap(v.toDouble(), 5.0, 10.0, 70.0).toInt()))
    }

    fun setTank(v: Double) = state.update { it.copy(values = it.values.copy(tankLitres = snap(v, 1.0, 20.0, 200.0))) }

    fun setFullBatteryKm(v: Double) = state.update { it.copy(values = it.values.copy(fullBatteryKm = snap(v, 5.0, 10.0, 300.0))) }

    fun setFullTankKm(v: Double) = state.update { it.copy(values = it.values.copy(fullTankKm = snap(v, 50.0, 100.0, 2000.0))) }

    fun answerSameCar(same: Boolean) = state.update { it.copy(sameCar = same, askSameCar = false) }

    fun save() {
        val s = state.value
        if (s.saving || s.askSameCar) return
        state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            try {
                repo.save(s.values, s.sameCar)
                state.update { it.copy(saving = false, saved = true) }
            } catch (e: IllegalArgumentException) {
                fail(e)
            } catch (e: IllegalStateException) {
                fail(e)
            }
        }
    }

    private fun fail(e: Exception) = state.update { it.copy(saving = false, error = e.message ?: "Could not save") }

    fun dismiss() {
        viewModelScope.launch { repo.dismissPrompt() }
    }

    fun resetLearning() {
        viewModelScope.launch { repo.resetLearning() }
    }
}
