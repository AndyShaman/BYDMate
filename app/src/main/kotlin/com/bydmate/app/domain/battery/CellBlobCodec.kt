package com.bydmate.app.domain.battery

import com.bydmate.app.helper.cells.CellStreamProtocol

/**
 * Compact storage of one cell snapshot: voltages as little-endian u16 millivolts (two bytes per
 * cell), temperatures as one byte per sensor the way the BMS sends them (°C + 40, 0xFF for a
 * missing sensor).
 */
object CellBlobCodec {

    fun encodeCellsMv(cellsMv: IntArray): ByteArray {
        val out = ByteArray(cellsMv.size * 2)
        cellsMv.forEachIndexed { i, mv ->
            val v = mv.coerceIn(0, 0xFFFF)
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    fun decodeCellsMv(blob: ByteArray): IntArray =
        IntArray(blob.size / 2) { i -> (blob[i * 2].toInt() and 0xFF) or ((blob[i * 2 + 1].toInt() and 0xFF) shl 8) }

    fun encodeTempsC(tempsC: IntArray): ByteArray =
        ByteArray(tempsC.size) { i ->
            val t = tempsC[i]
            val raw = if (t == CellStreamProtocol.TEMP_MISSING) {
                CellStreamProtocol.TEMP_SENTINEL
            } else {
                (t + CellStreamProtocol.TEMP_OFFSET_C).coerceIn(0, CellStreamProtocol.TEMP_SENTINEL - 1)
            }
            raw.toByte()
        }

    fun decodeTempsC(blob: ByteArray): IntArray = IntArray(blob.size) { i ->
        val raw = blob[i].toInt() and 0xFF
        if (raw == CellStreamProtocol.TEMP_SENTINEL) CellStreamProtocol.TEMP_MISSING else raw - CellStreamProtocol.TEMP_OFFSET_C
    }
}
