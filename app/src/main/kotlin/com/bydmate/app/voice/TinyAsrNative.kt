package com.bydmate.app.voice

/**
 * Direct JNI bindings for `libtinyasr_jni.so` (dkaraush/tinyasr + jni/tinyasr_jni.c).
 * Isolated in its own object so unit tests never load the native library on the host JVM.
 */
internal object TinyAsrNative {
    init {
        System.loadLibrary("tinyasr_jni")
    }

    @JvmStatic
    external fun nativeVersion(): Int

    @JvmStatic
    external fun nativeLoadFile(asrPath: String, vadPath: String, errOut: Array<String?>): Long

    @JvmStatic
    external fun nativeFree(handle: Long)

    @JvmStatic
    external fun nativeTranscribeFile(
        handle: Long,
        lang: String,
        pcm: FloatArray,
        beam: Int,
        errOut: Array<String?>,
    ): ByteArray?
}
