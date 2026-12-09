package com.bydmate.app.emulator

import java.util.concurrent.ConcurrentHashMap

/**
 * The field store of the virtual car: semantic values (km, °C, kW…) keyed by FidMap field name.
 * One instance is shared by [EmulatorCarModel] (wire encoding) and [EmulatorScenario] (the phase
 * machine), so a tick and a binder read see the same car. Every field the wire can ask for is
 * seeded at construction, and each field has exactly one writer (the scenario for its own
 * quantities, the binder for command fields) — the concurrent map alone is enough.
 */
class EmulatorValues(initial: Map<String, Double>) {

    private val values = ConcurrentHashMap(initial)

    fun get(field: String): Double = values[field] ?: 0.0

    fun set(field: String, value: Double) {
        values[field] = value
    }

    fun add(field: String, delta: Double) = set(field, get(field) + delta)

    /** Everything currently held, for the bridge's connect-time snapshot. */
    fun snapshot(): Map<String, Double> = values.toMap()
}
