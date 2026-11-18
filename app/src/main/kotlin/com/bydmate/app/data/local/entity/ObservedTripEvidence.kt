package com.bydmate.app.data.local.entity

import androidx.room.ColumnInfo

/** Stored checkpoint observations, independent of the trip’s full-source counters. */
data class ObservedTripEvidence(
    @ColumnInfo(name = "fuel_known_subtotal") val fuelKnownSubtotal: Double? = null,
    @ColumnInfo(name = "fuel_covered_km") val fuelCoveredKm: Double? = null,
    @ColumnInfo(name = "fuel_covered_ms") val fuelCoveredMs: Long? = null,
    @ColumnInfo(name = "fuel_missing_interval") val fuelMissingInterval: Boolean? = null,
    @ColumnInfo(name = "fuel_distance_matched_amount") val fuelDistanceMatchedAmount: Double? = null,
    @ColumnInfo(name = "electric_known_subtotal") val electricKnownSubtotal: Double? = null,
    @ColumnInfo(name = "electric_covered_km") val electricCoveredKm: Double? = null,
    @ColumnInfo(name = "electric_covered_ms") val electricCoveredMs: Long? = null,
    @ColumnInfo(name = "electric_missing_interval") val electricMissingInterval: Boolean? = null,
    @ColumnInfo(name = "electric_distance_matched_amount") val electricDistanceMatchedAmount: Double? = null,
    @ColumnInfo(name = "engine_distance_amount") val engineDistanceAmount: Double? = null,
    @ColumnInfo(name = "engine_distance_covered_km") val engineDistanceCoveredKm: Double? = null,
    @ColumnInfo(name = "engine_distance_covered_ms") val engineDistanceCoveredMs: Long? = null,
    @ColumnInfo(name = "engine_distance_provenance") val engineDistanceProvenance: String? = null,
    @ColumnInfo(name = "engine_distance_matched_amount") val engineDistanceMatchedAmount: Double? = null,
    @ColumnInfo(name = "distance_known_subtotal") val distanceKnownSubtotal: Double? = null,
    @ColumnInfo(name = "duration_ms") val observedDurationMs: Long? = null,
    @ColumnInfo(name = "distance_missing_interval") val distanceMissingInterval: Boolean? = null,
    @ColumnInfo(name = "duration_missing_interval") val durationMissingInterval: Boolean? = null,
    @ColumnInfo(name = "reset_source") val resetSource: String? = null,
)

/** Copies persisted facts without resuming the checkpoint writer. */
fun UsageCheckpointEntity.toObservedTripEvidence() = ObservedTripEvidence(
    fuelKnownSubtotal = fuelKnownSubtotal,
    fuelCoveredKm = fuelCoveredKm,
    fuelCoveredMs = fuelCoveredMs,
    fuelMissingInterval = fuelMissingInterval,
    fuelDistanceMatchedAmount = fuelDistanceMatchedAmount,
    electricKnownSubtotal = electricKnownSubtotal,
    electricCoveredKm = electricCoveredKm,
    electricCoveredMs = electricCoveredMs,
    electricMissingInterval = electricMissingInterval,
    electricDistanceMatchedAmount = electricDistanceMatchedAmount,
    engineDistanceAmount = engineDistanceAmount,
    engineDistanceCoveredKm = engineDistanceCoveredKm,
    engineDistanceCoveredMs = engineDistanceCoveredMs,
    engineDistanceProvenance = engineDistanceProvenance,
    engineDistanceMatchedAmount = engineDistanceMatchedAmount,
    distanceKnownSubtotal = distanceKnownSubtotal,
    observedDurationMs = observedDurationMs,
    distanceMissingInterval = distanceMissingInterval,
    durationMissingInterval = durationMissingInterval,
)
