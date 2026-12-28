package com.bydmate.app.voice

import org.json.JSONArray
import kotlin.math.abs

/**
 * Pure-Kotlin seam over [TinyAsrNative] so [TinyAsrRecognizerHandle] can be unit-tested on the JVM
 * without loading `libtinyasr_jni.so`.
 */
internal interface TinyAsrBackend {
    fun loadFile(asrPath: String, vadPath: String): Long
    fun transcribeFile(handle: Long, lang: String, pcm: FloatArray, beam: Int): String
    fun free(handle: Long)
}

internal object NativeTinyAsrBackend : TinyAsrBackend {
    override fun loadFile(asrPath: String, vadPath: String): Long {
        val err = arrayOfNulls<String>(1)
        val handle = TinyAsrNative.nativeLoadFile(asrPath, vadPath, err)
        check(handle != 0L) { err[0] ?: "tinyasr_load_file failed" }
        return handle
    }

    override fun transcribeFile(handle: Long, lang: String, pcm: FloatArray, beam: Int): String {
        val err = arrayOfNulls<String>(1)
        val bytes = TinyAsrNative.nativeTranscribeFile(handle, lang, pcm, beam, err)
            ?: error(err[0] ?: "tinyasr_file transcribe failed")
        return bytes.decodeToString()
    }

    override fun free(handle: Long) {
        TinyAsrNative.nativeFree(handle)
    }
}

/**
 * [RecognizerHandle] backed by `libtinyasr_jni.so` (dkaraush/tinyasr) in full-context `file` mode
 * (`beam = 4`). Reuses [GigaAmAsrEngine]'s car-tuned sherpa-onnx VAD, noise endpointer, pre-roll,
 * and load guard while decoding each utterance locally on device.
 */
internal class TinyAsrRecognizerHandle(
    asrPath: String,
    vadPath: String,
    private val lang: String,
    private val beam: Int = DEFAULT_BEAM,
    private val backend: TinyAsrBackend = NativeTinyAsrBackend,
) : RecognizerHandle {

    constructor(
        modelManager: GigaAmModelManager,
        backend: TinyAsrBackend = NativeTinyAsrBackend,
    ) : this(
        asrPath = modelManager.tinyAsrModelPath(),
        vadPath = modelManager.tinyAsrVadPath(),
        lang = requireNotNull(modelManager.spec.tinyAsrLang) {
            "missing tinyAsrLang for ${modelManager.spec.id}"
        },
        backend = backend,
    )

    private val lock = Any()
    private var handle: Long = backend.loadFile(asrPath, vadPath)

    override fun decode(samples: FloatArray): String {
        if (samples.size < MIN_SAMPLES) return ""
        val rawJson = synchronized(lock) {
            val h = handle
            if (h == 0L) return ""
            val prepared = prepareAudioForTinyAsr(samples)
            backend.transcribeFile(h, lang, prepared, beam)
        }
        val text = parseTinyAsrWordsJson(rawJson)
        return normalizeTinyAsrText(text, lang)
    }

    override fun close() {
        val toFree = synchronized(lock) {
            val h = handle
            handle = 0L
            h
        }
        if (toFree != 0L) {
            backend.free(toFree)
        }
    }

    companion object {
        internal const val DEFAULT_BEAM = 4

        // Minimum 25 ms at 16 kHz, matching sherpa-onnx's minimum fbank window.
        internal const val MIN_SAMPLES = 400

        // 0.25 s silence padding on both sides so TinyASR's internal Silero VAD v5/v6 sees clean edges.
        internal const val PAD_SAMPLES = 4000

        // Gentle peak normalization for quiet far-field car mic captures without lifting silence.
        internal const val QUIET_FLOOR_PEAK = 0.002f
        internal const val NORMALIZE_BELOW_PEAK = 0.35f
        internal const val TARGET_PEAK = 0.7f
        internal const val MAX_GAIN = 16.0f
    }
}

/**
 * Prepares a 16 kHz mono float segment for TinyASR's internal Silero VAD v5/v6 + encoder:
 * - sanitizes non-finite values to 0;
 * - applies bounded peak gain to quiet far-field speech (`0.002 <= peak < 0.35`, capped at 16x);
 * - pads 0.25 s of silence on both ends so short utterances are never clipped by internal VAD.
 */
internal fun prepareAudioForTinyAsr(samples: FloatArray): FloatArray {
    var peak = 0f
    for (s in samples) {
        if (!s.isFinite()) continue
        val a = abs(s)
        if (a > peak) peak = a
    }
    val gain = if (peak >= TinyAsrRecognizerHandle.QUIET_FLOOR_PEAK &&
        peak < TinyAsrRecognizerHandle.NORMALIZE_BELOW_PEAK
    ) {
        (TinyAsrRecognizerHandle.TARGET_PEAK / peak).coerceAtMost(TinyAsrRecognizerHandle.MAX_GAIN)
    } else {
        1.0f
    }
    val pad = TinyAsrRecognizerHandle.PAD_SAMPLES
    val out = FloatArray(pad + samples.size + pad)
    for (i in samples.indices) {
        val raw = samples[i]
        out[pad + i] = if (raw.isFinite()) (raw * gain).coerceIn(-1.0f, 1.0f) else 0f
    }
    return out
}

/** Joins `[{"text":"...","join":bool}, ...]` emitted by `tinyasr_file_next` into a transcript. */
internal fun parseTinyAsrWordsJson(json: String): String {
    val trimmed = json.trim()
    if (trimmed.isEmpty() || trimmed == "[]") return ""
    val arr = JSONArray(trimmed)
    val sb = StringBuilder()
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i)
        val text = obj?.optString("text", "").orEmpty()
        if (text.isNotEmpty()) {
            val join = obj?.optBoolean("join", false) == true
            if (sb.isNotEmpty() && !join) sb.append(' ')
            sb.append(text)
        }
    }
    return sb.toString().trim()
}

/**
 * Maps TinyASR's proposed-reform Uzbek Latin letters (`ş, ç, ö, ğ`) to official Uzbek Latin
 * (`sh, ch, oʻ, gʻ`) using Unicode modifier letter turned comma (U+02BB). Other languages pass through.
 */
internal fun normalizeTinyAsrText(text: String, lang: String): String {
    if (text.isEmpty()) return text
    if (!lang.equals("uz-Latn", ignoreCase = true) && !lang.equals("uz", ignoreCase = true)) {
        return text
    }
    val sb = StringBuilder(text.length + 8)
    for (ch in text) {
        when (ch) {
            'ş' -> sb.append("sh")
            'Ş' -> sb.append("Sh")
            'ç' -> sb.append("ch")
            'Ç' -> sb.append("Ch")
            'ö' -> sb.append("o\u02BB")
            'Ö' -> sb.append("O\u02BB")
            'ğ' -> sb.append("g\u02BB")
            'Ğ' -> sb.append("G\u02BB")
            else -> sb.append(ch)
        }
    }
    return sb.toString()
}
