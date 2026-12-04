package com.bydmate.app.helper.offreport

/** Stub (red tests first). */
internal object OffWiper {
    const val DELAY_MS = 300L
    @Volatile internal var reader: (tx: Int, dev: Int, fid: Int) -> Int? = { _, _, _ -> null }
    @Volatile internal var writer: (dev: Int, fid: Int, value: Int) -> Int? = { _, _, _ -> null }
    fun arm(gearDev: Int, gearFid: Int, speedDev: Int, speedFid: Int) = Unit
    fun disarm() = Unit
    fun onPowerOff() = Unit
    internal fun resetForTest() = Unit
}
