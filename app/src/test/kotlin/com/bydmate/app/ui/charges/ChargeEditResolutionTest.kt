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
        assertEquals("manual_soc", result.detectionSource)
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

    @Test
    fun `F9 recalculates kWh from updated batteryCapacityKwh for manual_soc, autoservice_soc_estimate, and autoservice_soc_fallback`() {
        for (source in listOf("manual_soc", "autoservice_soc_estimate", "autoservice_soc_fallback")) {
            val socCharge = ChargeEntity(
                id = 20L,
                startTs = 1_000L,
                socStart = 20,
                socEnd = 80,
                kwhCharged = 48.0,
                kwhChargedSoc = 48.0,
                detectionSource = source,
            )
            val result = ChargeEditResolution.resolve(
                original = socCharge,
                socStart = 20,
                socEnd = 80,
                enteredKwh = 48.0,
                kwhEdited = false,
                batteryCapacityKwh = 70.0,
            )
            assertTrue("expected usingSocEstimate=true for $source", result.usingSocEstimate)
            assertEquals("expected recalculated 42.0 for $source", 42.0, result.kwhCharged!!, 1e-6)
        }
    }

    @Test
    fun `F9 preserves measured or manual kWh when batteryCapacityKwh changes without editing SOC`() {
        val bmsCapCharge = ChargeEntity(
            id = 21L,
            startTs = 1_000L,
            socStart = 20,
            socEnd = 80,
            kwhCharged = 44.12,
            detectionSource = "autoservice_cap_1",
        )
        val bmsResult = ChargeEditResolution.resolve(
            original = bmsCapCharge,
            socStart = 20,
            socEnd = 80,
            enteredKwh = 44.12,
            kwhEdited = false,
            batteryCapacityKwh = 70.0,
        )
        assertFalse(bmsResult.usingSocEstimate)
        assertEquals(44.12, bmsResult.kwhCharged!!, 1e-6)

        val manualCharge = ChargeEntity(
            id = 22L,
            startTs = 1_000L,
            socStart = 20,
            socEnd = 80,
            kwhCharged = 45.5,
            detectionSource = "manual",
        )
        val manualResult = ChargeEditResolution.resolve(
            original = manualCharge,
            socStart = 20,
            socEnd = 80,
            enteredKwh = 45.5,
            kwhEdited = false,
            batteryCapacityKwh = 70.0,
        )
        assertFalse(manualResult.usingSocEstimate)
        assertEquals(45.5, manualResult.kwhCharged!!, 1e-6)
    }

    @Test
    fun `F10 editing kWh then changing and reverting SOC keeps displayed kWh matching saved value`() {
        val bms = ChargeEntity(
            id = 30L,
            startTs = 1_000L,
            socStart = 20,
            socEnd = 80,
            kwhCharged = 44.1234,
            kwhChargedSoc = 48.0,
            detectionSource = "autoservice_cap_delta",
        )

        // Step 1: User edits kWh to "45.5"
        var kwhText = "45.5"
        var kwhEdited = true
        val editedResolution = ChargeEditResolution.resolve(
            original = bms,
            socStart = 20,
            socEnd = 80,
            enteredKwh = kwhText.toDoubleOrNull(),
            kwhEdited = kwhEdited,
            batteryCapacityKwh = 80.0,
        )
        assertEquals(45.5, editedResolution.kwhCharged!!, 1e-6)

        // Step 2: User changes socStart to 25 -> kwhEdited resets AND kwhText resets to "44.12"
        val socChanged = ChargeEditResolution.onSocFieldChanged(bms, kwhText)
        kwhText = socChanged.kwhText
        kwhEdited = socChanged.kwhEdited
        assertFalse(kwhEdited)
        assertEquals("44.12", kwhText)

        // Step 3: User reverts socStart back to 20 -> displayed text is "44.12", saved is 44.1234 (not stale 45.5)
        val revertedChange = ChargeEditResolution.onSocFieldChanged(bms, kwhText)
        kwhText = revertedChange.kwhText
        kwhEdited = revertedChange.kwhEdited
        val revertedResolution = ChargeEditResolution.resolve(
            original = bms,
            socStart = 20,
            socEnd = 80,
            enteredKwh = kwhText.toDoubleOrNull(),
            kwhEdited = kwhEdited,
            batteryCapacityKwh = 80.0,
        )
        assertEquals("44.12", kwhText)
        assertFalse(revertedResolution.usingSocEstimate)
        assertEquals(44.1234, revertedResolution.kwhCharged!!, 1e-6)
    }
}
