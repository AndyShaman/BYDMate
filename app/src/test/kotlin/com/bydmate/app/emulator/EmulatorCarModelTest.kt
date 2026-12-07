package com.bydmate.app.emulator

import com.bydmate.app.data.nativestack.FidAddresses
import com.bydmate.app.data.nativestack.ParamDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wire encoding of [EmulatorCarModel], round-tripped through the same decoders the poll and
 * the snapshots use ([ParamDecoder] via [FidAddresses]). Pure JVM: the model holds no android.*
 * types, so no Robolectric here. The car is static — writes are the only thing that moves it.
 */
class EmulatorCarModelTest {

    private fun model(): EmulatorCarModel = EmulatorCarModel()

    private fun rawOf(field: String, model: EmulatorCarModel = model()): Int =
        model.rawWord(FidAddresses.device(field), FidAddresses.fid(field))
            ?: error("no raw word for $field")

    /** Hybrid fields resolve through their own table, not the EV one. */
    private fun rawOfHybrid(field: String, model: EmulatorCarModel = model()): Int =
        model.rawWord(FidAddresses.hybrid.device(field), FidAddresses.hybrid.fid(field))
            ?: error("no raw word for $field")

    @Test
    fun `soc is a getFloat percent and decodes back`() {
        val model = model()
        val raw = rawOf("soc", model)
        assertEquals(72.0, ParamDecoder.decodeFloat(raw, decoderOf("soc"))!!, 0.01)
    }

    @Test
    fun `mileage travels in tenths of a km`() {
        val model = model()
        val raw = rawOf("mileage", model)
        assertEquals(41230.5, ParamDecoder.decodeScaled(raw, FidAddresses.scale("mileage"))!!, 0.01)
    }

    @Test
    fun `battery temp carries the minus-forty CAN offset`() {
        val model = model()
        val raw = rawOf("maxBatTemp", model)
        assertEquals(23, ParamDecoder.decodeInt(raw, decoderOf("maxBatTemp")))
    }

    @Test
    fun `car starts parked`() {
        val model = model()
        assertEquals(1, rawOf("gear", model))
        assertEquals(0.0, ParamDecoder.decodeFloat(rawOf("speed", model), decoderOf("speed"))!!, 0.01)
        assertEquals(1, rawOf("powerState", model))
    }

    @Test
    fun `hybrid fields read as EV sentinels`() {
        val model = model()
        assertEquals(255, rawOfHybrid("fuelPercent", model))
        assertEquals(2046, rawOfHybrid("fuelRangeKm", model))
        assertEquals(8191, rawOfHybrid("engineRpm", model))
        // The EV range decodes to a real number: not the 2046 absence word.
        assertEquals(295.0, ParamDecoder.decodeInt(rawOfHybrid("evRangeKm", model), decoderOf("evRangeKm"))!!.toDouble(), 0.01)
    }

    @Test
    fun `gear shifts through writes, reverse included`() {
        val model = model()
        val gear = FidAddresses.of("gear")
        // Gear codes per AutomationCatalog: 1=P 2=R 3=N 4=D.
        assertTrue(model.applyWrite(gear.device, gear.fid, 2))
        assertEquals(2, rawOf("gear", model))
        assertTrue(model.applyWrite(gear.device, gear.fid, 4))
        assertEquals(4, rawOf("gear", model))
        // Same value again: accepted no-op, not an action.
        assertFalse(model.applyWrite(gear.device, gear.fid, 4))
    }

    @Test
    fun `writes land on command fields and are refused on static fields`() {
        val model = model()
        val window = FidAddresses.of("windowFL")
        assertTrue(model.applyWrite(window.device, window.fid, 50))
        assertEquals(50.0, model.value("windowFL"), 0.01)
        // Same value again: accepted no-op, not an action.
        assertFalse(model.applyWrite(window.device, window.fid, 50))
        // soc is static-car state: no write reaches it.
        val soc = FidAddresses.of("soc")
        assertFalse(model.applyWrite(soc.device, soc.fid, 99))
        assertEquals(72.0, model.value("soc"), 0.01)
    }

    @Test
    fun `unknown address has no raw word`() {
        assertNull(model().rawWord(9999, 9999))
    }

    private fun decoderOf(field: String) =
        (com.bydmate.app.data.nativestack.FidMap.byField[field]
            ?: com.bydmate.app.data.nativestack.FidMap.hybrid.associateBy { it.field }[field]
            ?: error("no FidMap entry for $field")).decoder
}
