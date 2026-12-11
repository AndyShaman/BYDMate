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
        assertEquals(EmulatorCarModel.CommandResult.ACTED, model.applyWrite(gear.device, gear.fid, 2))
        assertEquals(2, rawOf("gear", model))
        assertEquals(EmulatorCarModel.CommandResult.ACTED, model.applyWrite(gear.device, gear.fid, 4))
        assertEquals(4, rawOf("gear", model))
        // Same value again: accepted no-op, not an action.
        assertEquals(EmulatorCarModel.CommandResult.NOOP, model.applyWrite(gear.device, gear.fid, 4))
    }

    @Test
    fun `writes land on command fields and are refused on static fields`() {
        val model = model()
        val window = FidAddresses.of("windowFL")
        assertEquals(EmulatorCarModel.CommandResult.ACTED, model.applyWrite(window.device, window.fid, 50))
        assertEquals(50.0, model.value("windowFL"), 0.01)
        // Same value again: accepted no-op, not an action.
        assertEquals(EmulatorCarModel.CommandResult.NOOP, model.applyWrite(window.device, window.fid, 50))
        // soc is static-car state: the app-side write is refused.
        val soc = FidAddresses.of("soc")
        assertEquals(EmulatorCarModel.CommandResult.REFUSED, model.applyWrite(soc.device, soc.fid, 99))
        assertEquals(72.0, model.value("soc"), 0.01)
    }

    @Test
    fun `bridge setSemantic owns every field, app guard does not apply`() {
        val model = model()
        assertTrue(model.setSemantic("speed", 42.0))
        assertEquals(42.0, ParamDecoder.decodeFloat(rawOf("speed", model), decoderOf("speed"))!!, 0.01)
        assertTrue(model.setSemantic("soc", 66.0))
        assertEquals(66.0, model.value("soc"), 0.01)
        assertFalse(model.setSemantic("no_such_field", 1.0))
    }

    @Test
    fun `unknown address has no raw word`() {
        assertNull(model().rawWord(9999, 9999))
    }

    @Test
    fun `bridge catalog describes every field`() {
        val model = model()
        val catalog = model.fieldCatalog()
        assertTrue(catalog.isNotEmpty())
        val soc = catalog.first { it.field == "soc" }
        assertEquals("FLOAT_PERCENT", soc.decoder)
        assertEquals(7, soc.transact)
        val snapshot = model.snapshot()
        for (entry in catalog) assertTrue(snapshot.containsKey(entry.field))
    }

    @Test
    fun `command journal and refuse mode work`() {
        val model = model()
        val events = mutableListOf<EmulatorCarModel.CommandEvent>()
        model.commandListener = { events.add(it) }
        val window = FidAddresses.of("windowFL")
        // Refuse mode: the car says no, the value does not move, the journal records it.
        model.commandPolicy = { _, _, _ -> false }
        assertEquals(EmulatorCarModel.CommandResult.REFUSED, model.applyWrite(window.device, window.fid, 50))
        assertEquals(0.0, model.value("windowFL"), 0.01)
        assertEquals(1, events.size)
        assertEquals(EmulatorCarModel.CommandResult.REFUSED, events[0].result)
        // Back to normal: the same write goes through and is journalled as an action.
        model.commandPolicy = null
        assertEquals(EmulatorCarModel.CommandResult.ACTED, model.applyWrite(window.device, window.fid, 50))
        assertEquals(2, events.size)
        assertEquals(EmulatorCarModel.CommandResult.ACTED, events[1].result)
    }

    @Test
    fun `wiper service raise answers the set write and the state read`() {
        val model = model()
        // Parked by seed; the app's automation (CommandTranslator wiper_service_up) writes the
        // SET carve-out address, and the STATE read-back mirrors it.
        assertEquals(2.0, model.value("wiperService"), 0.01)
        assertEquals(EmulatorCarModel.CommandResult.ACTED, model.applyWrite(1023, 1330642972, 1))
        assertEquals(1.0, model.value("wiperService"), 0.01)
        assertEquals(1, model.rawWord(1023, 1196425244))
        // The panel drives the same field by name.
        assertTrue(model.setSemantic("wiperService", 2.0))
        assertEquals(2, model.rawWord(1023, 1196425244))
    }

    @Test
    fun `cabin lights write through the 1023 carve-out`() {
        val model = model()
        // Плафон: 1=off 2=on (CommandTranslator interior_light_on/off).
        assertEquals(1.0, model.value("interiorLight"), 0.01)
        assertEquals(EmulatorCarModel.CommandResult.ACTED, model.applyWrite(1023, 1330643002, 2))
        assertEquals(2.0, model.value("interiorLight"), 0.01)
        // Ambient: raw carries the +1 shift — 1=off, 5 = on at max level.
        assertEquals(EmulatorCarModel.CommandResult.ACTED, model.applyWrite(1023, 1069547536, 5))
        assertEquals(5.0, model.value("ambientLight"), 0.01)
        // The panel drives both by name.
        assertTrue(model.setSemantic("ambientLight", 3.0))
        assertTrue(model.setSemantic("interiorLight", 1.0))
    }

    private fun decoderOf(field: String) =
        (com.bydmate.app.data.nativestack.FidMap.byField[field]
            ?: com.bydmate.app.data.nativestack.FidMap.hybrid.associateBy { it.field }[field]
            ?: error("no FidMap entry for $field")).decoder
}
