package com.bydmate.app.voice.online

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class WavCodecTest {

    private fun leInt(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun leShort(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()

    private fun buildWav(
        sampleRate: Int,
        numChannels: Int,
        bitsPerSample: Int,
        audioFormat: Int,
        data: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val byteRate = sampleRate * numChannels * bitsPerSample / 8
        val blockAlign = numChannels * bitsPerSample / 8
        val riffSize = 4 + (8 + 16) + (8 + data.size)
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(leInt(riffSize))
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        out.write(leInt(16))
        out.write(leShort(audioFormat))
        out.write(leShort(numChannels))
        out.write(leInt(sampleRate))
        out.write(leInt(byteRate))
        out.write(leShort(blockAlign))
        out.write(leShort(bitsPerSample))
        out.write("data".toByteArray(Charsets.US_ASCII))
        out.write(leInt(data.size))
        out.write(data)
        return out.toByteArray()
    }

    private fun sinePcm16(sampleCount: Int): ByteArray {
        val buf = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            buf.putShort((sin(2.0 * PI * i / sampleCount) * 32_000).roundToInt().toShort())
        }
        return buf.array()
    }

    @Test
    fun `decodeWav parses a mono PCM16 sine wave`() {
        val wav = buildWav(sampleRate = 16_000, numChannels = 1, bitsPerSample = 16, audioFormat = 1, data = sinePcm16(100))
        val pcm = WavCodec.decodeWav(wav)
        assertEquals(16_000, pcm.sampleRate)
        assertEquals(100, pcm.samples.size)
        assertTrue(pcm.samples.all { it in -1f..1f })
        // Sample 25 of a 100-sample sine cycle sits near the +peak (sin(pi/2) ~ 1).
        assertTrue(pcm.samples[25] > 0.9f)
    }

    @Test
    fun `decodeWav averages stereo channels down to mono`() {
        val frames = 10
        val buf = ByteBuffer.allocate(frames * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { buf.putShort(16_000); buf.putShort(-16_000) } // L/R symmetric -> avg ~0
        val wav = buildWav(sampleRate = 22_050, numChannels = 2, bitsPerSample = 16, audioFormat = 1, data = buf.array())
        val pcm = WavCodec.decodeWav(wav)
        assertEquals(22_050, pcm.sampleRate)
        assertEquals(frames, pcm.samples.size)
        assertTrue(pcm.samples.all { abs(it) < 0.001f })
    }

    @Test
    fun `decodeWav rejects IEEE float WAV`() {
        val wav = buildWav(sampleRate = 16_000, numChannels = 1, bitsPerSample = 32, audioFormat = 3, data = ByteArray(16))
        assertThrows(IllegalArgumentException::class.java) { WavCodec.decodeWav(wav) }
    }

    @Test
    fun `decodeWav rejects a non-RIFF file`() {
        assertThrows(IllegalArgumentException::class.java) { WavCodec.decodeWav(ByteArray(20)) }
    }

    @Test
    fun `decodePcm16 wraps raw PCM16LE mono bytes at the given sample rate`() {
        val pcm = WavCodec.decodePcm16(sinePcm16(50), sampleRate = 24_000)
        assertEquals(24_000, pcm.sampleRate)
        assertEquals(50, pcm.samples.size)
        assertTrue(pcm.samples.all { it in -1f..1f })
    }

    // Accepts +/-1 around +/-16384 and [-32768, -32767] for -1f so either 32767f or 32768f scaling passes.
    @Test
    fun `encodeWav writes standard 44-byte RIFF header and little-endian PCM16 samples`() {
        val wav = WavCodec.encodeWav(floatArrayOf(0f, 0.5f, -0.5f, 1f, -1f), 16_000)
        assertEquals(54, wav.size)

        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(): String = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)

        assertEquals("RIFF", tag())
        assertEquals(46, buf.int)
        assertEquals("WAVE", tag())
        assertEquals("fmt ", tag())
        assertEquals(16, buf.int)
        assertEquals(1, buf.short.toInt())
        assertEquals(1, buf.short.toInt())
        assertEquals(16_000, buf.int)
        assertEquals(32_000, buf.int)
        assertEquals(2, buf.short.toInt())
        assertEquals(16, buf.short.toInt())
        assertEquals("data", tag())
        assertEquals(10, buf.int)

        assertEquals(0, buf.short.toInt())
        val halfPos = buf.short.toInt()
        assertTrue("expected 16384 +/- 1, got $halfPos", halfPos in 16_383..16_385)
        val halfNeg = buf.short.toInt()
        assertTrue("expected -16384 +/- 1, got $halfNeg", halfNeg in -16_385..-16_383)
        assertEquals(32_767, buf.short.toInt())
        val minNeg = buf.short.toInt()
        assertTrue("expected -32768 or -32767, got $minNeg", minNeg in -32_768..-32_767)
    }

    @Test
    fun `encodeWav clips samples outside minus one to one`() {
        val wav = WavCodec.encodeWav(floatArrayOf(2f, -2f), 16_000)
        val buf = ByteBuffer.wrap(wav, 44, 4).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(32_767, buf.short.toInt())
        val clippedNeg = buf.short.toInt()
        assertTrue("expected -32768 or -32767, got $clippedNeg", clippedNeg in -32_768..-32_767)
    }

    @Test
    fun `encodeWav and decodeWav round-trip within 1 over 16384`() {
        val x = FloatArray(100) { i -> sin(2.0 * PI * i / 100.0).toFloat() }
        x[0] = 0f
        x[1] = 0.5f
        x[2] = -0.5f
        x[3] = 1f
        x[4] = -1f

        val decoded = WavCodec.decodeWav(WavCodec.encodeWav(x, 16_000))

        assertEquals(16_000, decoded.sampleRate)
        assertEquals(x.size, decoded.samples.size)
        val tolerance = 1f / 16_384f
        for (i in x.indices) {
            assertTrue(
                "sample[$i]: expected ${x[i]} +/- $tolerance, got ${decoded.samples[i]}",
                abs(decoded.samples[i] - x[i]) <= tolerance,
            )
        }
    }
}
