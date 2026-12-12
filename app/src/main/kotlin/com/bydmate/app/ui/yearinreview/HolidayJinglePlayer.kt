package com.bydmate.app.ui.yearinreview

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Lightweight zero-asset synthesizer that plays a short Jingle Bells chime (~2.6 s) via Android
 * [AudioTrack] when the user unlocks the holiday assistant personas. Respects system media volume
 * and fails silently on devices without audio output.
 */
object HolidayJinglePlayer {

    internal const val SAMPLE_RATE_HZ = 22_050
    private const val PEAK_AMPLITUDE = 0.42
    private const val ATTACK_SEC = 0.012
    private const val TAIL_SEC = 0.22
    private const val E5 = 659.25
    private const val G5 = 783.99
    private const val C5 = 523.25
    private const val D5 = 587.33

    private data class BellNote(val freqHz: Double, val startSec: Double, val durationSec: Double)

    // Classic Jingle Bells opening motif: E-E-E | E-E-E | E-G-C-D-E (~2.65 s total)
    private val JINGLE_BELLS_NOTES = listOf(
        BellNote(E5, 0.00, 0.16),
        BellNote(E5, 0.18, 0.16),
        BellNote(E5, 0.36, 0.34),
        BellNote(E5, 0.76, 0.16),
        BellNote(E5, 0.94, 0.16),
        BellNote(E5, 1.12, 0.34),
        BellNote(E5, 1.52, 0.17),
        BellNote(G5, 1.71, 0.17),
        BellNote(C5, 1.90, 0.24),
        BellNote(D5, 2.16, 0.14),
        BellNote(E5, 2.32, 0.46),
    )

    /** Handle returned by [playJingleBells] so callers can cancel playback cleanly on dismiss. */
    class PlaybackHandle internal constructor(
        private val stopped: AtomicBoolean,
        private val onStop: () -> Unit,
    ) {
        fun stop() {
            if (stopped.compareAndSet(false, true)) {
                runCatching(onStop)
            }
        }
    }

    /** Synthesizes the 16-bit mono PCM Jingle Bells bell melody purely on CPU (0 KB audio assets). */
    internal fun synthesizeJingleBellsPcm(): ShortArray {
        val totalSec = JINGLE_BELLS_NOTES.maxOf { it.startSec + it.durationSec + TAIL_SEC }
        val totalSamples = (totalSec * SAMPLE_RATE_HZ).roundToInt()
        val mix = DoubleArray(totalSamples)

        for (note in JINGLE_BELLS_NOTES) {
            val startIdx = (note.startSec * SAMPLE_RATE_HZ).roundToInt().coerceAtLeast(0)
            val noteSamples = ((note.durationSec + TAIL_SEC) * SAMPLE_RATE_HZ).roundToInt()
            val decayRate = 4.2 / (note.durationSec + TAIL_SEC)
            for (i in 0 until noteSamples) {
                val idx = startIdx + i
                if (idx >= totalSamples) break
                val t = i.toDouble() / SAMPLE_RATE_HZ
                val env = if (t < ATTACK_SEC) t / ATTACK_SEC else exp(-decayRate * (t - ATTACK_SEC))
                val phase = 2.0 * PI * note.freqHz * t
                val bell = sin(phase) + 0.32 * sin(2.0 * phase) + 0.10 * sin(3.0 * phase)
                mix[idx] += bell * env * (PEAK_AMPLITUDE / 1.42)
            }
        }

        return ShortArray(totalSamples) { idx ->
            val clamped = mix[idx].coerceIn(-0.98, 0.98)
            (clamped * Short.MAX_VALUE).roundToInt().toShort()
        }
    }

    /** Plays the Jingle Bells chime asynchronously on a daemon thread; safe to call from UI/Compose. */
    fun playJingleBells(): PlaybackHandle {
        val stopped = AtomicBoolean(false)
        val playLock = Any()
        val activeTrack = AtomicReference<AudioTrack?>(null)
        val thread = Thread(
            {
                runCatching {
                    val pcm = synthesizeJingleBellsPcm()
                    if (stopped.get()) return@runCatching
                    val track = buildStaticAudioTrack(pcm.size * 2)
                    try {
                        val started = synchronized(playLock) {
                            if (stopped.get()) {
                                false
                            } else {
                                activeTrack.set(track)
                                track.write(pcm, 0, pcm.size)
                                track.play()
                                true
                            }
                        }
                        if (!started) return@runCatching
                        val durationMs = (pcm.size * 1000L) / SAMPLE_RATE_HZ + 120L
                        var waited = 0L
                        while (!stopped.get() && waited < durationMs) {
                            Thread.sleep(60L)
                            waited += 60L
                        }
                    } finally {
                        synchronized(playLock) {
                            activeTrack.set(null)
                            runCatching { track.stop() }
                            runCatching { track.release() }
                        }
                    }
                }
            },
            "HolidayJinglePlayer",
        ).apply {
            isDaemon = true
            start()
        }
        return PlaybackHandle(stopped) {
            synchronized(playLock) {
                runCatching { activeTrack.get()?.stop() }
            }
            thread.interrupt()
        }
    }

    private fun buildStaticAudioTrack(bufferBytes: Int): AudioTrack {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        return AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
    }
}
