package com.bydmate.app.domain.battery

/**
 * Compact storage of one cell snapshot: voltages as little-endian u16 millivolts (two bytes per
 * cell), temperatures as one signed byte per sensor in °C.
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
        ByteArray(tempsC.size) { i -> tempsC[i].coerceIn(Byte.MIN_VALUE.toInt(), Byte.MAX_VALUE.toInt()).toByte() }

    fun decodeTempsC(blob: ByteArray): IntArray = IntArray(blob.size) { i -> blob[i].toInt() }
}
