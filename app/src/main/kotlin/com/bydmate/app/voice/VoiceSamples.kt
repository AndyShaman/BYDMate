package com.bydmate.app.voice

import android.content.res.AssetFileDescriptor
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Plays pre-recorded voice preview samples packaged in APK assets. */
interface VoiceSamples {
    /**
     * Starts playback of the recorded sample for [source], [voiceId], and [language].
     * Returns false when the asset path is unsupported or the asset cannot be opened.
     */
    fun play(source: String, voiceId: String, language: VoiceLanguage = VoiceLanguage.RU): Boolean

    /** Cancels any preview sample still queued or decoding; does not stop [TtsEngine] itself. */
    fun stop()

    companion object {
        private val SAMPLE_SOURCES = setOf(
            TtsRouter.OFFLINE,
            OnlineVoiceCatalog.GEMINI,
            OnlineVoiceCatalog.SEED,
        )

        /**
         * Asset path for [source]/[voiceId] in [language], or null when no packaged sample exists.
         * Russian keeps legacy top-level paths; non-Russian samples exist only for offline voices
         * that speak [language].
         */
        fun assetPath(
            source: String,
            voiceId: String,
            language: VoiceLanguage = VoiceLanguage.RU,
        ): String? {
            val invalidId = voiceId.isBlank() || '/' in voiceId || '\\' in voiceId || ".." in voiceId
            if (invalidId) return null
            if (language == VoiceLanguage.RU) {
                if (source !in SAMPLE_SOURCES) return null
                return "voice_samples/$source/$voiceId.ogg"
            }
            if (source != TtsRouter.OFFLINE) return null
            val voice = TtsVoiceCatalog.ALL.firstOrNull { it.id == voiceId } ?: return null
            if (!voice.speaks(language)) return null
            return "voice_samples/${language.code}/offline/$voiceId.ogg"
        }
    }
}

/**
 * Decodes Ogg Opus voice samples from APK assets via [MediaExtractor] + [MediaCodec] off the main
 * thread and plays the resulting mono float PCM through [TtsEngine.playPcm], so samples share the
 * assistant's audio route, volume, and barge-in without requiring a downloaded offline model.
 */
class AssetVoiceSamples(
    private val assets: AssetManager,
    private val ttsEngine: TtsEngine,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "voice-sample-player").apply { isDaemon = true }
    },
) : VoiceSamples {

    private val generation = AtomicLong(0L)

    override fun play(source: String, voiceId: String, language: VoiceLanguage): Boolean {
        val path = VoiceSamples.assetPath(source, voiceId, language)
        if (path == null) {
            Log.w(TAG, "no sample path: src=$source id=$voiceId lang=${language.code}")
            tracePlay(source, voiceId, ok = false)
            return false
        }
        val afd = openAsset(path, source, voiceId) ?: return false
        val myGen = generation.incrementAndGet()
        // Stop any playing speech/sample right away so a rapid next tap cuts off buffered audio
        // and unblocks any in-flight playPcm on small-buffer Android 10 head units.
        ttsEngine.stop()
        executor.execute { decodeAndPlay(afd, source, voiceId, myGen) }
        return true
    }

    override fun stop() {
        generation.incrementAndGet()
    }

    private fun openAsset(path: String, source: String, voiceId: String): AssetFileDescriptor? =
        try {
            assets.openFd(path)
        } catch (e: IOException) {
            Log.w(TAG, "missing sample asset $path: ${e.message}")
            tracePlay(source, voiceId, ok = false)
            null
        }

    private fun decodeAndPlay(afd: AssetFileDescriptor, source: String, voiceId: String, myGen: Long) {
        try {
            if (generation.get() != myGen) return
            val pcm = runCatching { OggOpusDecoder.decode(afd) { generation.get() != myGen } }
                .onFailure { e ->
                    Log.w(TAG, "sample decode failed: src=$source id=$voiceId cause=${e.message}")
                    tracePlay(source, voiceId, ok = false)
                }
                .getOrNull() ?: return
            if (generation.get() != myGen) return
            if (pcm.samples.isEmpty()) {
                Log.w(TAG, "sample decoded empty: src=$source id=$voiceId")
                tracePlay(source, voiceId, ok = false)
                return
            }
            Log.i(TAG, "sample decoded: src=$source id=$voiceId samples=${pcm.samples.size} rate=${pcm.sampleRate}")
            val played = ttsEngine.playPcm(pcm.samples, pcm.sampleRate)
            tracePlay(source, voiceId, ok = played)
        } finally {
            runCatching { afd.close() }
        }
    }

    private fun tracePlay(source: String, voiceId: String, ok: Boolean) {
        Trace.event(TraceArea.VOICE, "sample-play", "src" to source, "id" to voiceId, "ok" to ok)
    }

    companion object {
        private const val TAG = "VoiceSamples"
    }
}

private data class DecodedPcm(val samples: FloatArray, val sampleRate: Int)

private object OggOpusDecoder {
    private const val DEFAULT_OPUS_RATE = 48_000
    private const val CODEC_TIMEOUT_US = 10_000L
    private const val MAX_IDLE_LOOPS = 200

    private enum class FeedResult { QUEUED, EOS, BUSY }

    private data class OutputFormatInfo(
        val sampleRate: Int,
        val channelCount: Int,
        val pcmEncoding: Int,
    )

    fun decode(afd: AssetFileDescriptor, isCancelled: () -> Boolean): DecodedPcm {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            val trackIndex = findAudioTrack(extractor)
            val trackFormat = extractor.getTrackFormat(trackIndex)
            extractor.selectTrack(trackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IOException("audio track missing mime type")
            return decodeTrack(extractor, trackFormat, mime, isCancelled)
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
            if (mime != null && mime.startsWith("audio/")) return index
        }
        throw IOException("no audio track in sample asset")
    }

    private fun decodeTrack(
        extractor: MediaExtractor,
        trackFormat: MediaFormat,
        mime: String,
        isCancelled: () -> Boolean,
    ): DecodedPcm {
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(trackFormat, null, null, 0)
            codec.start()
            return runDecodeLoop(extractor, codec, readFormatInfo(trackFormat, initial = null), isCancelled)
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private fun runDecodeLoop(
        extractor: MediaExtractor,
        codec: MediaCodec,
        initialFormat: OutputFormatInfo,
        isCancelled: () -> Boolean,
    ): DecodedPcm {
        var formatInfo = initialFormat
        val pcm = FloatPcmBuffer()
        val bufferInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var idleLoops = 0

        while (!outputDone && !isCancelled()) {
            val feed = if (inputDone) FeedResult.BUSY else feedInput(extractor, codec)
            if (feed == FeedResult.EOS) inputDone = true
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
            when {
                outIndex >= 0 -> {
                    idleLoops = 0
                    drainOutputBuffer(codec, outIndex, bufferInfo, formatInfo, pcm)
                    outputDone = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    idleLoops = 0
                    formatInfo = readFormatInfo(codec.outputFormat, formatInfo)
                }
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    idleLoops = if (feed == FeedResult.QUEUED) 0 else idleLoops + 1
                    if (idleLoops >= MAX_IDLE_LOOPS) throw IOException("opus decoder stalled before EOS")
                }
            }
        }
        return DecodedPcm(pcm.toFloatArray(), formatInfo.sampleRate)
    }

    private fun feedInput(extractor: MediaExtractor, codec: MediaCodec): FeedResult {
        val inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
        if (inIndex < 0) return FeedResult.BUSY
        val inputBuffer = codec.getInputBuffer(inIndex) ?: return FeedResult.BUSY
        val sampleSize = extractor.readSampleData(inputBuffer, 0)
        return if (sampleSize < 0) {
            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            FeedResult.EOS
        } else {
            val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
            codec.queueInputBuffer(inIndex, 0, sampleSize, ptsUs, 0)
            extractor.advance()
            FeedResult.QUEUED
        }
    }

    private fun drainOutputBuffer(
        codec: MediaCodec,
        outIndex: Int,
        bufferInfo: MediaCodec.BufferInfo,
        formatInfo: OutputFormatInfo,
        pcm: FloatPcmBuffer,
    ) {
        try {
            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (bufferInfo.size > 0 && !isConfig) {
                val outBuffer = codec.getOutputBuffer(outIndex)
                if (outBuffer != null) {
                    outBuffer.position(bufferInfo.offset)
                    outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                    pcm.appendDecoded(outBuffer, formatInfo.pcmEncoding, formatInfo.channelCount)
                }
            }
        } finally {
            codec.releaseOutputBuffer(outIndex, false)
        }
    }

    private fun readFormatInfo(format: MediaFormat, initial: OutputFormatInfo?): OutputFormatInfo {
        val rate = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE)
            ?: initial?.sampleRate
            ?: DEFAULT_OPUS_RATE
        val channels = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT)
            ?: initial?.channelCount
            ?: 1
        val encoding = format.intOrNull(MediaFormat.KEY_PCM_ENCODING)
            ?: initial?.pcmEncoding
            ?: AudioFormat.ENCODING_PCM_16BIT
        return OutputFormatInfo(
            sampleRate = rate,
            channelCount = channels.coerceAtLeast(1),
            pcmEncoding = encoding,
        )
    }

    private fun MediaFormat.intOrNull(key: String): Int? =
        if (containsKey(key)) getInteger(key) else null
}

private class FloatPcmBuffer(initialCapacity: Int = INITIAL_PCM_CAPACITY) {
    private var data = FloatArray(initialCapacity)
    private var size = 0

    fun appendDecoded(buffer: ByteBuffer, pcmEncoding: Int, channels: Int) {
        val slice = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            appendFloatFrames(slice.asFloatBuffer(), channels)
        } else {
            appendPcm16Frames(slice.asShortBuffer(), channels)
        }
    }

    private fun appendPcm16Frames(shorts: ShortBuffer, channels: Int) {
        val frames = shorts.remaining() / channels
        ensureAdditional(frames)
        if (channels == 1) {
            repeat(frames) { add(shorts.get() / PCM16_SCALE) }
        } else {
            val inv = 1f / (PCM16_SCALE * channels)
            repeat(frames) {
                var sum = 0f
                repeat(channels) { sum += shorts.get() }
                add(sum * inv)
            }
        }
    }

    private fun appendFloatFrames(floats: FloatBuffer, channels: Int) {
        val frames = floats.remaining() / channels
        ensureAdditional(frames)
        if (channels == 1) {
            repeat(frames) { add(floats.get()) }
        } else {
            val inv = 1f / channels
            repeat(frames) {
                var sum = 0f
                repeat(channels) { sum += floats.get() }
                add(sum * inv)
            }
        }
    }

    private fun ensureAdditional(additional: Int) {
        val needed = size + additional
        if (needed <= data.size) return
        var next = data.size.coerceAtLeast(INITIAL_PCM_CAPACITY)
        while (next < needed) next *= 2
        data = data.copyOf(next)
    }

    private fun add(sample: Float) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = sample
    }

    fun toFloatArray(): FloatArray = if (size == data.size) data else data.copyOf(size)

    private companion object {
        private const val PCM16_SCALE = 32768f
        private const val INITIAL_PCM_CAPACITY = 65_536
    }
}
