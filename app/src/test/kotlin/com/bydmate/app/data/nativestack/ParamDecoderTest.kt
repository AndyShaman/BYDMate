package com.bydmate.app.data.nativestack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParamDecoderTest {

    @Test fun `int_raw passes through`() {
        assertEquals(42, ParamDecoder.decodeInt(42, Decoder.INT_RAW))
    }

    @Test fun `float_volt decodes float bits`() {
        // 12.6f → 0x4149999A
        val bits = java.lang.Float.floatToRawIntBits(12.6f)
        assertEquals(12.6f.toDouble(), ParamDecoder.decodeFloat(bits, Decoder.FLOAT_VOLT)!!, 0.001)
    }

    @Test fun `sentinel int returns null`() {
        assertNull(ParamDecoder.decodeInt(-10011, Decoder.INT_RAW))
        assertNull(ParamDecoder.decodeInt(0xFFFFD8E5.toInt(), Decoder.INT_RAW))
    }

    // Phase 0 climate/seat/light fids on Leopard 3 permanently return -10011
    // (wrong-direction sentinel). INT_ENUM must reject it exactly like INT_RAW,
    // since SentinelDecoder runs before the decoder-kind branch.
    @Test fun `sentinel int returns null for int_enum`() {
        assertNull(ParamDecoder.decodeInt(-10011, Decoder.INT_ENUM))
        assertNull(ParamDecoder.decodeInt(0xFFFFD8E5.toInt(), Decoder.INT_ENUM))
    }

    @Test fun `int_percent clamps invalid range`() {
        assertEquals(50, ParamDecoder.decodeInt(50, Decoder.INT_PERCENT))
        assertNull(ParamDecoder.decodeInt(200, Decoder.INT_PERCENT))
    }

    @Test fun `int_temp_c plausible range`() {
        assertEquals(-20, ParamDecoder.decodeInt(-20, Decoder.INT_TEMP_C))
        assertEquals(60, ParamDecoder.decodeInt(60, Decoder.INT_TEMP_C))
        assertNull(ParamDecoder.decodeInt(200, Decoder.INT_TEMP_C))
    }

    @Test fun `int_temp_c_ofs40 subtracts 40 within plausible range`() {
        // Battery temp fids (dev=1014) encode °C with a -40 CAN offset.
        // raw 51 → 11°C, raw 50 → 10°C (matches D+ 10/11/11 and competitor offsets).
        assertEquals(11, ParamDecoder.decodeInt(51, Decoder.INT_TEMP_C_OFS40))
        assertEquals(10, ParamDecoder.decodeInt(50, Decoder.INT_TEMP_C_OFS40))
        assertEquals(16, ParamDecoder.decodeInt(56, Decoder.INT_TEMP_C_OFS40))
        // 200 → 160 out of plausible decoded range → null
        assertNull(ParamDecoder.decodeInt(200, Decoder.INT_TEMP_C_OFS40))
        // sentinel rejected before offset
        assertNull(ParamDecoder.decodeInt(-10011, Decoder.INT_TEMP_C_OFS40))
    }

    /** BMS remaining energy: the word the car answered on Leopard 3, and the float sentinel. */
    @Test fun `float_kwh decodes the remaining-energy word and rejects the sentinel`() {
        assertEquals(72.0, ParamDecoder.decodeFloat(0x42900000, Decoder.FLOAT_KWH)!!, 0.001)
        assertNull(ParamDecoder.decodeFloat(0xBF800000.toInt(), Decoder.FLOAT_KWH))
    }

    @Test fun `int_scaled applies scale factor`() {
        assertEquals(1234.5, ParamDecoder.decodeScaled(12345, 0.1)!!, 0.001)
        assertEquals(3.456, ParamDecoder.decodeScaled(3456, 0.001)!!, 0.0001)
        assertNull(ParamDecoder.decodeScaled(-10011, 0.1))
    }

    @Test fun `float_liters accepts zero and positive values, normalizes negative zero, rejects negative and sentinels`() {
        assertEquals(0.0, ParamDecoder.decodeFloat(0, Decoder.FLOAT_LITERS)!!, 0.0001)
        val negZero = ParamDecoder.decodeFloat(java.lang.Float.floatToRawIntBits(-0.0f), Decoder.FLOAT_LITERS)!!
        assertEquals(0.0, negZero, 0.0001)
        assertTrue("negative zero must normalize to +0.0", 1.0 / negZero > 0.0)
        assertEquals(0.3, ParamDecoder.decodeFloat(java.lang.Float.floatToRawIntBits(0.3f), Decoder.FLOAT_LITERS)!!, 0.001)
        assertNull(ParamDecoder.decodeFloat(java.lang.Float.floatToRawIntBits(-0.1f), Decoder.FLOAT_LITERS))
        assertNull(ParamDecoder.decodeFloat(0xBF800000.toInt(), Decoder.FLOAT_LITERS))
        assertNull(ParamDecoder.decodeFloat(java.lang.Float.floatToRawIntBits(Float.NaN), Decoder.FLOAT_LITERS))
        assertNull(ParamDecoder.decodeFloat(java.lang.Float.floatToRawIntBits(Float.POSITIVE_INFINITY), Decoder.FLOAT_LITERS))
    }
}
