package com.bydmate.app.voice

import android.app.ActivityManager
import android.content.Context

/**
 * Decides whether voice ASR/TTS models (~153-226 MiB ONNX) should be pre-warmed at service start.
 * Pre-warming avoids first-word clipping on Android 10, so it stays enabled whenever enough RAM is
 * free, and defers to lazy on-press loading on memory-constrained head units.
 */
internal object VoicePrewarmPolicy {
    /** Minimum free RAM required to eagerly load ASR/TTS models in the background. */
    const val MIN_AVAIL_RAM_BYTES: Long = 300L * 1024L * 1024L

    fun shouldPrewarm(lowMemory: Boolean, availMemBytes: Long): Boolean =
        !lowMemory && availMemBytes >= MIN_AVAIL_RAM_BYTES

    fun canPrewarm(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return shouldPrewarm(info.lowMemory, info.availMem)
    }
}
