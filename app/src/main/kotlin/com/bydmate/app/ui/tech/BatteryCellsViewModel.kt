package com.bydmate.app.ui.tech

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.data.local.dao.CellSnapshotDao
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.repository.CellLiveState
import com.bydmate.app.data.repository.CellSnapshotCoordinator
import com.bydmate.app.domain.battery.CellAnalyzer
import com.bydmate.app.domain.battery.CellBlobCodec
import com.bydmate.app.domain.battery.CellHistoryPoint
import com.bydmate.app.domain.battery.PackEvaluation
import com.bydmate.app.domain.battery.PersistentLaggard
import com.bydmate.app.service.TrackingService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

enum class CellsPhase { COLLECTING, LIVE, UNAVAILABLE }

/** The tapped cell: its live deviation and its course across the stored honest snapshots. */
data class CellDetail(
    val cellIndex1Based: Int,
    val voltageMv: Int,
    val deviationMv: Int,
    val series: List<CellHistoryPoint>,
    val laggard: PersistentLaggard?,
)

data class BatteryCellsUiState(
    val phase: CellsPhase = CellsPhase.COLLECTING,
    val cellsMv: List<Int> = emptyList(),
    val tempsC: List<Int> = emptyList(),
    val soc: Int? = null,
    /** The pack's coldest sensor as the car reports it: widens the watch threshold in the cold. */
    val batTempMinC: Int? = null,
    /** Null while collecting: a partial pack gets no verdict. */
    val evaluation: PackEvaluation? = null,
    val detail: CellDetail? = null,
)

/**
 * The cells window: the coordinator's live stream judged against the live conditions, plus the
 * stored honest snapshots for the persistent-laggard verdict and the tapped cell's course.
 */
@HiltViewModel
class BatteryCellsViewModel @Inject constructor(
    private val coordinator: CellSnapshotCoordinator,
    cellSnapshotDao: CellSnapshotDao,
) : ViewModel() {

    private val selected = MutableStateFlow<Int?>(null)

    /** Newest first, as the laggard search reads it. */
    private val history = cellSnapshotDao.observeRecentHonest(HISTORY_LIMIT)
        .map { rows ->
            rows.map { CellAnalyzer.HonestCellRecord(it.timestamp, CellBlobCodec.decodeCellsMv(it.cellsMvBlob), it.batTempMin) }
        }
        .catch {
            Log.w(TAG, "history failed: ${it.message}")
            emit(emptyList())
        }

    val uiState: StateFlow<BatteryCellsUiState> =
        combine(coordinator.live, TrackingService.lastData, history, selected) { live, data, records, cell ->
            build(live, data, records, cell)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), BatteryCellsUiState())

    fun open() {
        Log.i(TAG, "ui window opened")
        selected.value = null
        coordinator.openWindow()
    }

    fun close() {
        Log.i(TAG, "ui window closed")
        selected.value = null
        coordinator.closeWindow()
    }

    /** A tap on a cell shows its course; a second tap on the same cell hides it. */
    fun toggleCell(cellIndex1Based: Int) {
        selected.value = if (selected.value == cellIndex1Based) null else cellIndex1Based
    }

    override fun onCleared() {
        coordinator.closeWindow()
    }

    private fun build(
        live: CellLiveState,
        data: DiParsData?,
        records: List<CellAnalyzer.HonestCellRecord>,
        cell: Int?,
    ): BatteryCellsUiState {
        val snapshot = when (live) {
            is CellLiveState.Live -> live.snapshot
            is CellLiveState.Collecting -> live.snapshot
            CellLiveState.Unavailable -> return BatteryCellsUiState(phase = CellsPhase.UNAVAILABLE)
            CellLiveState.Idle -> null
        }
        val cells = snapshot?.cellsMv ?: IntArray(0)
        val temps = snapshot?.tempsC?.toList().orEmpty()
        if (live !is CellLiveState.Live) {
            return BatteryCellsUiState(CellsPhase.COLLECTING, cells.toList(), temps, data?.soc, data?.minBatTemp)
        }
        // History of another pack size (a different car, a firmware that counts differently)
        // says nothing about these cells.
        val samePack = records.filter { it.cellsMv.size == cells.size }
        // The laggard verdict reads the newest few; the tapped cell's course keeps all of them.
        val laggards = CellAnalyzer.findPersistentLaggards(samePack)
        val evaluation = CellAnalyzer.evaluate(
            cellsMv = cells,
            soc = data?.soc,
            speedKmh = data?.speed?.toDouble(),
            currentA = data?.hvCurrent,
            isCharging = data?.let { CellSnapshotCoordinator.isCharging(it) } ?: false,
            batTempMinC = data?.minBatTemp,
            laggards = laggards,
        )
        val detail = cell?.takeIf { it in 1..cells.size }?.let { idx ->
            val mv = cells[idx - 1]
            CellDetail(
                cellIndex1Based = idx,
                voltageMv = mv,
                deviationMv = if (mv > 0) mv - evaluation.medianMv else 0,
                series = CellAnalyzer.cellHistorySeries(idx, samePack.reversed()),
                laggard = laggards.firstOrNull { it.cellIndex1Based == idx },
            )
        }
        return BatteryCellsUiState(CellsPhase.LIVE, cells.toList(), temps, data?.soc, data?.minBatTemp, evaluation, detail)
    }

    private companion object {
        const val TAG = "BatteryCells"
        const val HISTORY_LIMIT = 14
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
