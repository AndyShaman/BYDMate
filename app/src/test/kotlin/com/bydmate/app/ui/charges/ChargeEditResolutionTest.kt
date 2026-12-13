package com.bydmate.app.ui.charges

import com.bydmate.app.data.local.entity.ChargeEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargeEditResolutionTest {

    private val bmsCharge = ChargeEntity(
        id = 10L,
        startTs = 1_000L,
        socStart = 38,
        socEnd = 100,
        kwhCharged = 44.1234,
        kwhChargedSoc = 47.47,
        detectionSource = "autoservice_cap_delta",
    )

    private val newManualCharge = ChargeEntity(
        id = 0L,
        startTs = 1_000L,
        socStart = null,
        socEnd = null,
        kwhCharged = null,
        detectionSource = "manual",
    )

    @Test
    fun `editing tariff or meter on BMS charge preserves full-precision kwhCharged and detectionSource`() {
        val result = ChargeEditResolution.resolve(
            original = bmsCharge,
            socStart = 38,
            socEnd = 100,
            enteredKwh = 44.12,
            kwhEdited = false,
            batteryCapacityKwh = 76.57,
        )

        assertEquals(44.1234, result.kwhCharged!!, 1e-6)
        assertEquals(47.47, result.kwhChargedSoc!!, 1e-6)
        assertFalse(result.usingSocEstimate)
        assertEquals("autoservice_cap_delta", result.detectionSource)
    }

    @Test
    fun `editing socStart on BMS charge switches to manual_soc estimate`() {
        val result = ChargeEditResolution.resolve(
            original = bmsCharge,
            socStart = 35,
            socEnd = 100,
            enteredKwh = 44.12,
            kwhEdited = false,
            batteryCapacityKwh = 76.57,
        )

        val expected = (100 - 35) / 100.0 * 76.57
        assertTrue(result.usingSocEstimate)
        assertEquals(expected, result.kwhCharged!!, 1e-6)
        assertEquals(expected, result.kwhChargedSoc!!, 1e-6)
        assertEquals("manual_soc", result.detectionSource)
    }

    @Test
    fun `explicitly editing kWh on BMS charge without changing SOC uses manual kWh and preserves kwhChargedSoc`() {
        val result = ChargeEditResolution.resolve(
            original = bmsCharge,
            socStart = 38,
            socEnd = 100,
            enteredKwh = 45.5,
            kwhEdited = true,
            batteryCapacityKwh = 76.57,
        )

        assertFalse(result.usingSocEstimate)
        assertEquals(45.5, result.kwhCharged!!, 1e-6)
        assertEquals(47.47, result.kwhChargedSoc!!, 1e-6)
        assertEquals("manual", result.detectionSource)
    }

    @Test
    fun `clearing socEnd on BMS charge with edited kWh clears kwhChargedSoc and marks manual`() {
        val result = ChargeEditResolution.resolve(
            original = bmsCharge,
            socStart = 38,
            socEnd = null,
            enteredKwh = 44.0,
            kwhEdited = true,
            batteryCapacityKwh = 76.57,
        )

        assertFalse(result.usingSocEstimate)
        assertEquals(44.0, result.kwhCharged!!, 1e-6)
        assertNull(result.kwhChargedSoc)
        assertEquals("manual", result.detectionSource)
    }

    @Test
    fun `new manual charge with SOC range computes SOC estimate`() {
        val result = ChargeEditResolution.resolve(
            original = newManualCharge,
            socStart = 20,
            socEnd = 80,
            enteredKwh = null,
            kwhEdited = false,
            batteryCapacityKwh = 76.57,
        )

        val expected = 0.60 * 76.57
        assertTrue(result.usingSocEstimate)
        assertEquals(expected, result.kwhCharged!!, 1e-6)
        assertEquals(expected, result.kwhChargedSoc!!, 1e-6)
        assertEquals("manual", result.detectionSource)
    }

    @Test
    fun `new manual charge without SOC uses entered kWh`() {
        val result = ChargeEditResolution.resolve(
            original = newManualCharge,
            socStart = null,
            socEnd = null,
            enteredKwh = 30.0,
            kwhEdited = true,
            batteryCapacityKwh = 76.57,
        )

        assertFalse(result.usingSocEstimate)
        assertEquals(30.0, result.kwhCharged!!, 1e-6)
        assertNull(result.kwhChargedSoc)
        assertEquals("manual", result.detectionSource)
    }
}
