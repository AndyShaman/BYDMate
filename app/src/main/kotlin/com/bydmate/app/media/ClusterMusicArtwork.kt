package com.bydmate.app.media

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadata
import android.net.Uri
import android.util.Log
import com.bydmate.app.helper.HelperBinderProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream

private const val COVER_TAG = "ClusterMusicArtwork"
private const val TARGET_COVER_PX = 172
private const val FALLBACK_COVER_PX = 128
private const val CONTENT_URI_TIMEOUT_MS = 800L
private const val FINGERPRINT_GRID = 4

private val BITMAP_KEYS = listOf(
    MediaMetadata.METADATA_KEY_ALBUM_ART,
    MediaMetadata.METADATA_KEY_ART,
    MediaMetadata.METADATA_KEY_DISPLAY_ICON,
)

private val URI_KEYS = listOf(
    MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
    MediaMetadata.METADATA_KEY_ART_URI,
    MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
)

/** Local-only cover source extracted from one MediaMetadata snapshot (never retained across polls). */
internal sealed class CoverSource {
    class FromBitmap(val bitmap: Bitmap, val fingerprint: Long?) : CoverSource()
    class FromContentUri(val uri: String) : CoverSource()
}

/** Stable key for a shown track; never logged. */
internal fun coverTrackKey(packageName: String, title: String, artist: String, mediaId: String?): String =
    "$packageName\u0000$title\u0000$artist\u0000${mediaId.orEmpty()}"

/** Picks the best local cover source from [md]: Bitmap keys first, then local content:// URIs. */
internal fun inspectCoverSource(md: MediaMetadata?): CoverSource? {
    if (md == null) return null
    for (key in BITMAP_KEYS) {
        val bmp = runCatching { md.getBitmap(key) }.getOrNull() ?: continue
        if (bmp.width > 0 && bmp.height > 0 && !bmp.isRecycled) {
            return CoverSource.FromBitmap(bmp, bitmapFingerprint(bmp))
        }
    }
    for (key in URI_KEYS) {
        val raw = runCatching { md.getString(key) }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
        if (isAllowedContentUri(raw)) return CoverSource.FromContentUri(raw)
    }
    return null
}

private fun isAllowedContentUri(raw: String): Boolean {
    val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
    if (uri.scheme != "content") return false
    val authority = uri.authority ?: return false
    return authority.isNotEmpty() && '@' !in authority && authority.none { it.isWhitespace() }
}

private fun bitmapFingerprint(bitmap: Bitmap): Long? {
    if (bitmap.config == Bitmap.Config.HARDWARE) return null
    val w = bitmap.width
    val h = bitmap.height
    if (w <= 0 || h <= 0) return null
    return runCatching {
        var acc = (w.toLong() shl 32) xor h.toLong()
        acc = acc * 31L + (bitmap.config?.ordinal?.toLong() ?: -1L)
        for (row in 0 until FINGERPRINT_GRID) {
            val y = ((row * 2 + 1) * h) / (FINGERPRINT_GRID * 2)
            for (col in 0 until FINGERPRINT_GRID) {
                val x = ((col * 2 + 1) * w) / (FINGERPRINT_GRID * 2)
                acc = acc * 31L + bitmap.getPixel(x, y).toLong()
            }
        }
        acc
    }.getOrNull()
}

private fun computeInSampleSize(width: Int, height: Int, target: Int): Int {
    var sample = 1
    while (width / (sample * 2) >= target && height / (sample * 2) >= target) {
        sample *= 2
    }
    return sample
}

/**
 * Decodes a stream that can be opened again in two passes: bounds first (that pass returns no
 * bitmap, it only fills the sizes), then a decode sampled down toward [target].
 */
internal fun decodeSampled(
    open: () -> InputStream?,
    target: Int,
    decode: (InputStream, BitmapFactory.Options) -> Bitmap? = { s, o -> BitmapFactory.decodeStream(s, null, o) },
): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    val first = open() ?: return null
    first.use { decode(it, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val opts = BitmapFactory.Options().apply {
        inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, target)
    }
    return open()?.use { decode(it, opts) }
}

private fun encodeSquarePng(source: Bitmap): ByteArray? {
    if (source.width <= 0 || source.height <= 0 || source.isRecycled) return null
    val copied = if (source.config == Bitmap.Config.HARDWARE) {
        runCatching { source.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return null
    } else {
        null
    }
    val working = copied ?: source
    return try {
        val primary = scaleAndCompress(working, TARGET_COVER_PX)
        if (primary != null && primary.size <= HelperBinderProtocol.MAX_COVER_PNG_BYTES) {
            primary
        } else {
            scaleAndCompress(working, FALLBACK_COVER_PX)
                ?.takeIf { it.size <= HelperBinderProtocol.MAX_COVER_PNG_BYTES }
        }
    } finally {
        copied?.recycle()
    }
}

private fun scaleAndCompress(working: Bitmap, targetSize: Int): ByteArray? {
    val minSide = minOf(working.width, working.height)
    if (minSide <= 0) return null
    val left = (working.width - minSide) / 2
    val top = (working.height - minSide) / 2
    val srcRect = Rect(left, top, left + minSide, top + minSide)
    val dstRect = Rect(0, 0, targetSize, targetSize)
    val out = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
    return try {
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(working, srcRect, dstRect, paint)
        val baos = ByteArrayOutputStream()
        if (out.compress(Bitmap.CompressFormat.PNG, 100, baos)) baos.toByteArray() else null
    } finally {
        out.recycle()
    }
}

/**
 * Extracts and encodes local album cover art into a 172x172 PNG (<= 256 KB) for the cluster card (#425).
 * Caches only the encoded PNG and a lightweight source fingerprint — never retains the source Bitmap.
 */
internal class ClusterMusicArtwork(private val context: Context) {
    private var cachedTrackKey: String? = null
    private var cachedBitmapFingerprint: Long? = null
    private var cachedUri: String? = null
    private var cachedPng: ByteArray? = null

    /** Returns the cached PNG if [trackKey] and [source] match the last encoded cover, else null. */
    fun cachedFor(trackKey: String, source: CoverSource): ByteArray? {
        val png = cachedPng ?: return null
        if (trackKey != cachedTrackKey) return null
        return when (source) {
            is CoverSource.FromBitmap ->
                if (source.fingerprint != null && source.fingerprint == cachedBitmapFingerprint) png else null
            is CoverSource.FromContentUri ->
                if (source.uri == cachedUri) png else null
        }
    }

    /** Records the encoded PNG for [trackKey] + [source] without retaining any Bitmap reference. */
    fun remember(trackKey: String, source: CoverSource, png: ByteArray?) {
        if (png == null) {
            clearCache()
            return
        }
        cachedTrackKey = trackKey
        cachedPng = png
        when (source) {
            is CoverSource.FromBitmap -> {
                cachedBitmapFingerprint = source.fingerprint
                cachedUri = null
            }
            is CoverSource.FromContentUri -> {
                cachedBitmapFingerprint = null
                cachedUri = source.uri
            }
        }
    }

    fun clearCache() {
        cachedTrackKey = null
        cachedBitmapFingerprint = null
        cachedUri = null
        cachedPng = null
    }

    /** Encodes [source] on Dispatchers.IO (with a timeout for content:// reads). */
    suspend fun encode(packageName: String, source: CoverSource): ByteArray? = when (source) {
        is CoverSource.FromBitmap -> withContext(Dispatchers.IO) {
            runCatching { encodeSquarePng(source.bitmap) }
                .onFailure {
                    if (it is CancellationException) throw it
                    Log.w(COVER_TAG, "cover bitmap encode failed pkg=$packageName: ${it.javaClass.simpleName}")
                }
                .getOrNull()
        }
        is CoverSource.FromContentUri -> withTimeoutOrNull(CONTENT_URI_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val decoded = decodeContentUri(source.uri, packageName) ?: return@runCatching null
                    try {
                        encodeSquarePng(decoded)
                    } finally {
                        decoded.recycle()
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    Log.w(COVER_TAG, "cover content read failed pkg=$packageName: ${it.javaClass.simpleName}")
                }.getOrNull()
            }
        }
    }

    private fun decodeContentUri(rawUri: String, sessionPackage: String): Bitmap? {
        val uri = Uri.parse(rawUri)
        val authority = uri.authority ?: return null
        if (!isProviderAllowed(authority, sessionPackage)) return null

        return decodeSampled(open = { context.contentResolver.openInputStream(uri) }, target = TARGET_COVER_PX)
    }

    @Suppress("DEPRECATION")
    private fun isProviderAllowed(authority: String, sessionPackage: String): Boolean {
        val pm = context.packageManager
        val provider = pm.resolveContentProvider(authority, 0) ?: return false
        if (provider.packageName == sessionPackage) return true
        val providerUid = provider.applicationInfo?.uid
        val sessionUid = runCatching { pm.getPackageUid(sessionPackage, 0) }.getOrNull()
        if (providerUid != null && sessionUid != null && providerUid == sessionUid) return true
        val isSystem = provider.applicationInfo != null &&
            (provider.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        return isSystem && provider.authority == "media"
    }
}

/**
 * Runs one cover read at a time beside the text card's poll (#425). A blocking content provider
 * read cannot be cancelled, so the poll hands the read here and never waits for it; a new track
 * cancels the read still running for the previous one.
 */
internal class CoverEncodeSlot(
    private val scope: CoroutineScope,
    private val onError: (Throwable) -> Unit = {},
) {
    private var job: Job? = null
    private var key: String? = null

    @Synchronized
    fun submit(trackKey: String, block: suspend () -> Unit) {
        if (job?.isActive == true && key == trackKey) return
        job?.cancel()
        key = trackKey
        job = scope.launch {
            runCatching { block() }.onFailure {
                if (it is CancellationException) throw it
                onError(it)
            }
        }
    }

    @Synchronized
    fun cancel() {
        job?.cancel()
        job = null
        key = null
    }
}
