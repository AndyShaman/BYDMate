package com.bydmate.app.helper.cells

import android.os.Parcel
import android.os.SystemClock
import kotlin.math.abs

/**
 * Wire types of the per-cell battery stream, shared by the daemon (which listens to the vendor
 * GB device) and the app (which shows and stores the cells). Kept out of both so the frame
 * parsing and the marshalling can be tested without either side.
 *
 * The stream is read-only: one listener on dev 1039 for [CellStreamProtocol.GB_STREAM_FID]. The
 * BMS pushes 18-byte frames, ~135 a second (Leopard 3, 2026-10-28): voltage frames carry three
 * cells each, temperature frames six sensors each.
 *
 * DiLink 3/4 (Android 10) pushes the same pages in a shorter frame, see [widenShortFrame], and
 * slower: about ten voltage frames a second, so one pass over 178 cells takes 6 seconds.
 */
object CellStreamProtocol {
    const val GB_DEVICE = 1039
    const val GB_STREAM_FID = 0x9900001F.toInt()

    /** getInt (transact 5) on [GB_DEVICE]: declared cell and temperature sensor counts. */
    const val FID_CELL_COUNT = 1134559240
    const val FID_TEMP_COUNT = 1134559248

    const val FRAME_LEN = 18

    /** The DiLink 3/4 frame: no 4-byte counter between the header and the index. */
    const val SHORT_FRAME_LEN = 14
    const val TYPE_VOLTAGES = 0x3D
    const val TYPE_TEMPS = 0x3C

    /** Index of the summary frame inside the voltage stream: not cells, skipped. */
    const val INDEX_SUMMARY_SKIP = 0xFD

    /** A one-byte count saturates here: the real pack size has to be inferred from the frames. */
    const val COUNT_SATURATED = 255

    /** A sensor no frame has reported: kept apart from a real 0 °C. */
    const val TEMP_MISSING = Int.MIN_VALUE

    internal const val OFFSET_TYPE = 3
    internal const val OFFSET_CHANNEL = 5
    internal const val HEADER_LEN = 6
    internal const val CELL_CHANNEL: Byte = 2
    internal const val OFFSET_INDEX = 10
    internal const val OFFSET_PAYLOAD = 11
    internal const val CELLS_PER_FRAME = 3
    internal const val TEMPS_PER_FRAME = 6
    const val TEMP_OFFSET_C = 40
    internal const val MV_SENTINEL = 0xFFFF
    const val TEMP_SENTINEL = 0xFF

    /** Upper bound of one index byte times the values per frame; also caps the parcel arrays. */
    internal const val MAX_CELLS = 256 * CELLS_PER_FRAME
    internal const val MAX_TEMPS = 256 * TEMPS_PER_FRAME
}

/** What one listen/unlisten call did on the daemon side. */
data class CellListenResult(val status: Int, val detail: String = "") {
    companion object {
        const val STATUS_OK = 0
        /** The firmware has no GB device, no listener API, or refuses the stream fid. */
        const val STATUS_UNSUPPORTED = 1
        /** The vendor call threw (permission, binder): may work another time. */
        const val STATUS_FAILED = -1
    }
}

/**
 * The cells as assembled so far. A cell no frame has reported yet is 0, such a sensor
 * [CellStreamProtocol.TEMP_MISSING]; the arrays are
 * sized by the declared count, or by the highest position seen when the count is saturated or absent.
 * [voltageFrames] and [voltageUpdatedAtElapsedMs] count voltage frames only: temperature frames
 * alone must not make frozen voltages look fresh.
 */
class CellStreamSnapshot(
    val framesReceived: Int,
    val updatedAtElapsedMs: Long,
    val cellsMv: IntArray,
    val tempsC: IntArray,
    val voltageFrames: Int = 0,
    val voltageUpdatedAtElapsedMs: Long = 0L,
) {
    override fun equals(other: Any?): Boolean =
        other is CellStreamSnapshot &&
            framesReceived == other.framesReceived &&
            updatedAtElapsedMs == other.updatedAtElapsedMs &&
            cellsMv.contentEquals(other.cellsMv) &&
            tempsC.contentEquals(other.tempsC) &&
            voltageFrames == other.voltageFrames &&
            voltageUpdatedAtElapsedMs == other.voltageUpdatedAtElapsedMs

    override fun hashCode(): Int {
        var h = framesReceived
        h = 31 * h + updatedAtElapsedMs.hashCode()
        h = 31 * h + cellsMv.contentHashCode()
        h = 31 * h + tempsC.contentHashCode()
        h = 31 * h + voltageFrames
        h = 31 * h + voltageUpdatedAtElapsedMs.hashCode()
        return h
    }

    override fun toString(): String =
        "CellStreamSnapshot(frames=$framesReceived, at=$updatedAtElapsedMs, cells=${cellsMv.size}, temps=${tempsC.size}, " +
            "voltageFrames=$voltageFrames, voltageAt=$voltageUpdatedAtElapsedMs)"
}

/**
 * A 14-byte DiLink 3/4 frame in the 18-byte layout: zeroes for the missing counter, and the cell
 * and temperature pages moved from channel 0 to the channel 2 they come on elsewhere. The payload
 * is the same. Any other frame comes back as it is.
 *
 * The short layout was worked out by bolatbekb (bolatbekb/BYDMate#36) on a Han EV recording.
 */
internal fun widenShortFrame(frame: ByteArray): ByteArray {
    if (frame.size != CellStreamProtocol.SHORT_FRAME_LEN) return frame
    val wide = ByteArray(CellStreamProtocol.FRAME_LEN)
    frame.copyInto(wide, 0, 0, CellStreamProtocol.HEADER_LEN)
    frame.copyInto(wide, CellStreamProtocol.OFFSET_INDEX, CellStreamProtocol.HEADER_LEN)
    if (wide[CellStreamProtocol.OFFSET_CHANNEL].toInt() == 0) {
        wide[CellStreamProtocol.OFFSET_CHANNEL] = CellStreamProtocol.CELL_CHANNEL
    }
    return wide
}

/**
 * Folds stream frames into the latest value per cell and per sensor. Not thread-safe: the daemon
 * calls it under its own lock.
 */
class CellStreamAssembler(private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {

    private val cells = IntArray(CellStreamProtocol.MAX_CELLS)
    private val temps = IntArray(CellStreamProtocol.MAX_TEMPS) { CellStreamProtocol.TEMP_MISSING }
    private var highestCell = -1
    private var highestTemp = -1
    private var frames = 0
    private var updatedAt = 0L
    private var voltageFrames = 0
    private var voltageUpdatedAt = 0L

    /** True when the frame was a cell or temperature frame and was taken in. */
    fun onFrame(raw: ByteArray): Boolean {
        val frame = widenShortFrame(raw)
        if (!hasValidHeader(frame)) return false
        val index = frame[CellStreamProtocol.OFFSET_INDEX].toInt() and 0xFF
        if (index == CellStreamProtocol.INDEX_SUMMARY_SKIP) return false
        val now = clock()
        when (frame[CellStreamProtocol.OFFSET_TYPE].toInt() and 0xFF) {
            CellStreamProtocol.TYPE_VOLTAGES -> {
                // A frame of only empty slots is no fresh voltage reading.
                if (takeVoltages(frame, index)) {
                    voltageFrames++
                    voltageUpdatedAt = now
                }
            }
            CellStreamProtocol.TYPE_TEMPS -> takeTemps(frame, index)
            else -> return false
        }
        frames++
        updatedAt = now
        return true
    }

    fun snapshot(declaredCellCount: Int = 0, declaredTempCount: Int = 0): CellStreamSnapshot {
        val cellCount = sizeFor(declaredCellCount, highestCell, CellStreamProtocol.MAX_CELLS)
        val tempCount = sizeFor(declaredTempCount, highestTemp, CellStreamProtocol.MAX_TEMPS)
        return CellStreamSnapshot(
            framesReceived = frames,
            updatedAtElapsedMs = updatedAt,
            cellsMv = cells.copyOf(cellCount),
            tempsC = temps.copyOf(tempCount),
            voltageFrames = voltageFrames,
            voltageUpdatedAtElapsedMs = voltageUpdatedAt,
        )
    }

    fun reset() {
        cells.fill(0)
        temps.fill(CellStreamProtocol.TEMP_MISSING)
        highestCell = -1
        highestTemp = -1
        frames = 0
        updatedAt = 0L
        voltageFrames = 0
        voltageUpdatedAt = 0L
    }

    /** True when at least one slot carried a real voltage. */
    private fun takeVoltages(frame: ByteArray, index: Int): Boolean {
        var taken = false
        for (k in 0 until CellStreamProtocol.CELLS_PER_FRAME) {
            val at = CellStreamProtocol.OFFSET_PAYLOAD + k * 2
            val mv = (frame[at].toInt() and 0xFF) or ((frame[at + 1].toInt() and 0xFF) shl 8)
            if (mv == 0 || mv == CellStreamProtocol.MV_SENTINEL) continue
            val position = index * CellStreamProtocol.CELLS_PER_FRAME + k
            cells[position] = mv
            if (position > highestCell) highestCell = position
            taken = true
        }
        return taken
    }

    private fun takeTemps(frame: ByteArray, index: Int) {
        for (k in 0 until CellStreamProtocol.TEMPS_PER_FRAME) {
            val raw = frame[CellStreamProtocol.OFFSET_PAYLOAD + k].toInt() and 0xFF
            if (raw == CellStreamProtocol.TEMP_SENTINEL) continue
            val position = index * CellStreamProtocol.TEMPS_PER_FRAME + k
            temps[position] = raw - CellStreamProtocol.TEMP_OFFSET_C
            if (position > highestTemp) highestTemp = position
        }
    }

    private fun hasValidHeader(frame: ByteArray): Boolean =
        frame.size == CellStreamProtocol.FRAME_LEN &&
            frame[0].toInt() == 0x00 &&
            frame[1].toInt() == 0x00 &&
            frame[2].toInt() == 0x04 &&
            frame[4].toInt() == 0x00 &&
            frame[CellStreamProtocol.OFFSET_CHANNEL] == CellStreamProtocol.CELL_CHANNEL

    /** A declared count below the saturated byte is the pack size; otherwise the frames decide. */
    private fun sizeFor(declared: Int, highest: Int, cap: Int): Int =
        if (declared in 1 until CellStreamProtocol.COUNT_SATURATED) declared.coerceAtMost(cap) else highest + 1
}

/**
 * Whether a set of cell voltages describes the whole pack. Every cell must be reported; a
 * declared count below 255 must match exactly, and the pack voltage, when known, must agree with
 * the sum within 10 %. A saturated (or absent) count has no size to match, so the sum has to
 * agree with the pack voltage within 3 % instead, and without a pack voltage nothing is proven.
 * A saturated count also means at least 255 cells: fewer is a partial pack even when its sum
 * happens to land within 3 % (252 cells at 3.3 V against 842 V).
 */
object CellPackValidator {
    private const val DECLARED_TOLERANCE = 0.10
    private const val INFERRED_TOLERANCE = 0.03

    fun isPackSumValid(cellsMv: IntArray, hvVoltageV: Double?, declaredCellCount: Int): Boolean {
        if (cellsMv.isEmpty() || cellsMv.any { it <= 0 }) return false
        val sumV = cellsMv.sumOf { it.toLong() } / 1000.0
        val hv = hvVoltageV?.takeIf { it > 0.0 }
        val declared = declaredCellCount in 1 until CellStreamProtocol.COUNT_SATURATED
        if (declared) {
            if (cellsMv.size != declaredCellCount) return false
            return hv == null || abs(sumV - hv) / hv <= DECLARED_TOLERANCE
        }
        if (declaredCellCount >= CellStreamProtocol.COUNT_SATURATED && cellsMv.size < CellStreamProtocol.COUNT_SATURATED) {
            return false
        }
        return hv != null && abs(sumV - hv) / hv <= INFERRED_TOLERANCE
    }
}

fun writeCellListenReply(p: Parcel, result: CellListenResult) {
    p.writeInt(result.status)
    p.writeString(result.detail)
}

fun readCellListenReply(p: Parcel): CellListenResult? {
    if (p.dataAvail() < 4) return null
    val status = p.readInt()
    return CellListenResult(status, p.readString().orEmpty())
}

fun writeCellStreamSnapshot(p: Parcel, snapshot: CellStreamSnapshot) {
    p.writeInt(snapshot.framesReceived)
    p.writeLong(snapshot.updatedAtElapsedMs)
    p.writeIntArray(snapshot.cellsMv)
    p.writeIntArray(snapshot.tempsC)
    p.writeInt(snapshot.voltageFrames)
    p.writeLong(snapshot.voltageUpdatedAtElapsedMs)
}

/** Null on a short or oversized reply: the arrays are capped at what one index byte can address. */
fun readCellStreamSnapshot(p: Parcel): CellStreamSnapshot? {
    if (p.dataAvail() < 12) return null
    val frames = p.readInt()
    val updatedAt = p.readLong()
    val cells = p.createIntArray() ?: return null
    val temps = p.createIntArray() ?: return null
    if (cells.size > CellStreamProtocol.MAX_CELLS || temps.size > CellStreamProtocol.MAX_TEMPS) return null
    // A daemon from before the voltage counters sends none: its total frames stand in for them.
    val hasVoltageCounters = p.dataAvail() >= 12
    val voltageFrames = if (hasVoltageCounters) p.readInt() else frames
    val voltageUpdatedAt = if (hasVoltageCounters) p.readLong() else updatedAt
    return CellStreamSnapshot(frames, updatedAt, cells, temps, voltageFrames, voltageUpdatedAt)
}
