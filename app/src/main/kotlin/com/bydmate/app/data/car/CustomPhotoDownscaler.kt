package com.bydmate.app.data.car

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.os.Build
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Decodes, orients (EXIF), downscales, and atomically writes user-imported dashboard background
 * photos to WebP.
 */
@Suppress("TooManyFunctions") // cohesive photo import pipeline: validation, EXIF, decode, staging, atomic commit
object CustomPhotoDownscaler {

    const val MAX_DIMENSION_PX = 1024
    const val CUSTOM_BG_FILENAME = "dashboard_custom_bg.webp"
    const val MAX_INPUT_BYTES = 25 * 1024 * 1024

    private const val WEBP_QUALITY = 82
    private const val MAGIC_HEADER_BYTES = 16
    private const val WEBP_SUBTYPE_OFFSET = 8
    private const val ISO_BMFF_FTYP_OFFSET = 4
    private const val ISO_BMFF_MIN_BYTES = 12

    private val SWAPS_AXES_ORIENTATIONS = setOf(
        ExifInterface.ORIENTATION_TRANSPOSE,
        ExifInterface.ORIENTATION_ROTATE_90,
        ExifInterface.ORIENTATION_TRANSVERSE,
        ExifInterface.ORIENTATION_ROTATE_270,
    )
    private val SAME_AXES_ORIENTATIONS = setOf(
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
        ExifInterface.ORIENTATION_ROTATE_180,
        ExifInterface.ORIENTATION_FLIP_VERTICAL,
    )

    private val MAGIC_RIFF = byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte())
    private val MAGIC_WEBP = byteArrayOf('W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte())
    private val MAGIC_FTYP = byteArrayOf('f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())

    private val SUPPORTED_MAGIC_PREFIXES: List<ByteArray> = listOf(
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A), // PNG
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), // JPEG
        byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte()), // GIF
        byteArrayOf('B'.code.toByte(), 'M'.code.toByte()), // BMP
        byteArrayOf(0x49, 0x49, 0x2A, 0x00), // TIFF / DNG (little-endian)
        byteArrayOf(0x4D, 0x4D, 0x00, 0x2A), // TIFF / DNG (big-endian)
        byteArrayOf(0x00, 0x00, 0x01, 0x00), // ICO
    )

    /**
     * Computes the largest power-of-two `BitmapFactory.Options.inSampleSize` that keeps the
     * decoded largest side at or above [maxDim].
     */
    fun computeInSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        maxDim: Int = MAX_DIMENSION_PX,
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || maxDim <= 0) return 1
        val largest = maxOf(srcWidth, srcHeight)
        var sampleSize = 1
        while (largest / 2 / sampleSize >= maxDim && sampleSize <= Int.MAX_VALUE / 2) {
            sampleSize *= 2
        }
        return sampleSize
    }

    /**
     * Computes aspect-ratio-preserving target dimensions capped at [maxDim] without upscaling.
     */
    fun computeTargetDimensions(
        srcWidth: Int,
        srcHeight: Int,
        maxDim: Int = MAX_DIMENSION_PX,
    ): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0 || maxDim <= 0) return 1 to 1
        val largest = maxOf(srcWidth, srcHeight)
        if (largest <= maxDim) return srcWidth to srcHeight
        val scale = maxDim.toDouble() / largest.toDouble()
        val targetW = (srcWidth * scale).roundToInt().coerceIn(1, maxDim)
        val targetH = (srcHeight * scale).roundToInt().coerceIn(1, maxDim)
        return targetW to targetH
    }

    fun customPhotoFile(destDir: File): File = File(destDir, CUSTOM_BG_FILENAME)

    fun clearCustomPhoto(destDir: File): Boolean {
        val target = customPhotoFile(destDir)
        return target.exists() && target.delete()
    }

    /**
     * Decodes [input], applies EXIF orientation, downscales to at most [maxDim] px on the longest
     * side, and atomically writes [CUSTOM_BG_FILENAME] inside [destDir]. Leaves any existing file
     * untouched on failure.
     */
    fun importToFile(
        input: ByteArray,
        destDir: File,
        maxDim: Int = MAX_DIMENSION_PX,
    ): Result<File> {
        val tmpFile = importToTemp(input, destDir, maxDim).getOrElse { return Result.failure(it) }
        return commitTempToTarget(tmpFile, destDir)
    }

    /**
     * Decodes [input] into a unique temporary WebP file inside [destDir] without touching
     * [CUSTOM_BG_FILENAME]. The caller owns deleting or committing the returned file via
     * [commitTempToTarget].
     */
    fun importToTemp(
        input: ByteArray,
        destDir: File,
        maxDim: Int = MAX_DIMENSION_PX,
    ): Result<File> {
        val validationError = validateInput(input, maxDim)
        if (validationError != null) return Result.failure(validationError)

        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(input))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val decoded = decodeSampled(maxDim) { opts ->
            BitmapFactory.decodeByteArray(input, 0, input.size, opts)
        }.getOrElse { return Result.failure(it) }

        return processBitmapToTemp(decoded, orientation, destDir, maxDim)
    }

    /**
     * Validates, decodes with bounded sampling, applies EXIF orientation, downscales, and writes
     * [srcFile] to WebP without loading the full compressed file into RAM.
     *
     * When [writeTarget] is true, atomically replaces [CUSTOM_BG_FILENAME]; otherwise returns the
     * unique temporary WebP file inside [destDir].
     */
    fun importFromFile(
        srcFile: File,
        destDir: File,
        maxDim: Int = MAX_DIMENSION_PX,
        writeTarget: Boolean = true,
    ): Result<File> {
        val tmpResult = importFromFileToTemp(srcFile, destDir, maxDim)
        if (!writeTarget) return tmpResult
        val tmpFile = tmpResult.getOrElse { return Result.failure(it) }
        return commitTempToTarget(tmpFile, destDir)
    }

    /**
     * Validates, decodes, orients, and encodes [srcFile] into a unique temporary WebP file inside
     * [destDir] without modifying [CUSTOM_BG_FILENAME].
     */
    fun importFromFileToTemp(
        srcFile: File,
        destDir: File,
        maxDim: Int = MAX_DIMENSION_PX,
    ): Result<File> = catchPhotoErrors {
        val validationError = validateFileInput(srcFile, maxDim)
        if (validationError != null) return@catchPhotoErrors Result.failure(validationError)

        val orientation = runCatching {
            ExifInterface(srcFile.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val decoded = decodeSampled(maxDim) { opts ->
            BitmapFactory.decodeFile(srcFile.absolutePath, opts)
        }.getOrElse { return@catchPhotoErrors Result.failure(it) }

        processBitmapToTemp(decoded, orientation, destDir, maxDim)
    }

    /**
     * Atomically replaces [CUSTOM_BG_FILENAME] inside [destDir] with [tmpFile], preserving any
     * existing valid WebP on failure and always removing [tmpFile] in `finally`.
     */
    fun commitTempToTarget(tmpFile: File, destDir: File): Result<File> {
        val target = customPhotoFile(destDir)
        return try {
            catchPhotoErrors {
                if (!tmpFile.isFile || tmpFile.length() <= 0L) {
                    return@catchPhotoErrors Result.failure(IOException("Temporary WebP file is missing or empty"))
                }
                if (!destDir.exists() && !destDir.mkdirs()) {
                    return@catchPhotoErrors Result.failure(IOException("Failed to create destination directory"))
                }
                val replaced = tmpFile.renameTo(target) || replaceViaStagingFile(tmpFile, target, destDir)
                if (!replaced) {
                    Result.failure(IOException("Failed to atomically replace custom background"))
                } else {
                    Result.success(target)
                }
            }
        } finally {
            if (tmpFile.exists()) tmpFile.delete()
        }
    }

    private fun replaceViaStagingFile(tmpFile: File, target: File, destDir: File): Boolean {
        val stage = File(destDir, "$CUSTOM_BG_FILENAME.${UUID.randomUUID()}.tmp")
        return try {
            tmpFile.copyTo(stage, overwrite = true)
            stage.renameTo(target)
        } finally {
            if (stage.exists()) stage.delete()
        }
    }

    private fun validateInput(input: ByteArray, maxDim: Int): IllegalArgumentException? = when {
        input.isEmpty() -> IllegalArgumentException("Image payload is empty")
        input.size > MAX_INPUT_BYTES -> IllegalArgumentException("Image payload exceeds $MAX_INPUT_BYTES bytes")
        maxDim <= 0 -> IllegalArgumentException("maxDim must be positive")
        !hasSupportedImageSignature(input) -> IllegalArgumentException("Unsupported or corrupt image payload")
        else -> null
    }

    private fun validateFileInput(srcFile: File, maxDim: Int): IllegalArgumentException? {
        if (!srcFile.isFile) return IllegalArgumentException("Image file does not exist")
        val size = srcFile.length()
        if (size <= 0L) return IllegalArgumentException("Image payload is empty")
        if (size > MAX_INPUT_BYTES.toLong()) {
            return IllegalArgumentException("Image payload exceeds $MAX_INPUT_BYTES bytes")
        }
        if (maxDim <= 0) return IllegalArgumentException("maxDim must be positive")
        val header = readHeaderBytes(srcFile)
        if (!hasSupportedImageSignature(header)) {
            return IllegalArgumentException("Unsupported or corrupt image payload")
        }
        return null
    }

    private fun readHeaderBytes(srcFile: File): ByteArray {
        val buf = ByteArray(MAGIC_HEADER_BYTES)
        val read = FileInputStream(srcFile).use { input ->
            var offset = 0
            while (offset < buf.size) {
                val n = input.read(buf, offset, buf.size - offset)
                if (n <= 0) break
                offset += n
            }
            offset
        }
        return if (read == buf.size) buf else buf.copyOf(read)
    }

    private fun hasSupportedImageSignature(bytes: ByteArray): Boolean {
        fun matchesAt(offset: Int, sig: ByteArray): Boolean =
            bytes.size >= offset + sig.size && sig.indices.all { i -> bytes[offset + i] == sig[i] }
        return SUPPORTED_MAGIC_PREFIXES.any { matchesAt(0, it) } ||
            (matchesAt(0, MAGIC_RIFF) && matchesAt(WEBP_SUBTYPE_OFFSET, MAGIC_WEBP)) ||
            (bytes.size >= ISO_BMFF_MIN_BYTES && matchesAt(ISO_BMFF_FTYP_OFFSET, MAGIC_FTYP))
    }

    private fun decodeSampled(
        maxDim: Int,
        decode: (BitmapFactory.Options) -> Bitmap?,
    ): Result<Bitmap> = catchPhotoErrors {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decode(boundsOpts)
        val srcW = boundsOpts.outWidth
        val srcH = boundsOpts.outHeight
        if (srcW <= 0 || srcH <= 0) {
            Result.failure(IllegalArgumentException("Unable to decode image bounds"))
        } else {
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(srcW, srcH, maxDim)
            }
            val bitmap = decode(decodeOpts)
            if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) {
                bitmap?.recycle()
                Result.failure(IllegalArgumentException("Unable to decode image bitmap"))
            } else {
                Result.success(bitmap)
            }
        }
    }

    private fun processBitmapToTemp(
        decoded: Bitmap,
        orientation: Int,
        destDir: File,
        maxDim: Int,
    ): Result<File> {
        var scaled: Bitmap? = null
        var oriented: Bitmap? = null
        return try {
            catchPhotoErrors {
                val (targetW, targetH) = computeTargetDimensions(decoded.width, decoded.height, maxDim)
                val resized = if (decoded.width != targetW || decoded.height != targetH) {
                    Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also { scaled = it }
                } else {
                    decoded
                }
                val outputBitmap = applyExifOrientation(resized, orientation).also {
                    if (it !== resized) oriented = it
                }
                writeToUniqueTemp(outputBitmap, destDir)
            }
        } finally {
            recycleSafely(oriented)
            if (scaled !== decoded) recycleSafely(scaled)
            recycleSafely(decoded)
        }
    }

    private fun recycleSafely(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
    }

    private inline fun <T> catchPhotoErrors(block: () -> Result<T>): Result<T> = try {
        block()
    } catch (e: IOException) {
        Result.failure(e)
    } catch (e: IllegalArgumentException) {
        Result.failure(e)
    } catch (e: SecurityException) {
        Result.failure(e)
    } catch (e: OutOfMemoryError) {
        Result.failure(e)
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val swapsAxes = orientation in SWAPS_AXES_ORIENTATIONS
        if (!swapsAxes && orientation !in SAME_AXES_ORIENTATIONS) return bitmap

        val srcW = bitmap.width
        val srcH = bitmap.height
        val dstW = if (swapsAxes) srcH else srcW
        val dstH = if (swapsAxes) srcW else srcH
        val row = IntArray(srcW)
        val dst = IntArray(dstW * dstH)

        for (y in 0 until srcH) {
            bitmap.getPixels(row, 0, srcW, 0, y, srcW, 1)
            for (x in 0 until srcW) {
                dst[mapExifPixelIndex(orientation, x, y, srcW, srcH)] = row[x]
            }
        }
        val config = bitmap.config ?: Bitmap.Config.ARGB_8888
        return Bitmap.createBitmap(dst, dstW, dstH, config)
    }

    private fun mapExifPixelIndex(
        orientation: Int,
        x: Int,
        y: Int,
        srcW: Int,
        srcH: Int,
    ): Int = when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> y * srcW + (srcW - 1 - x)
        ExifInterface.ORIENTATION_ROTATE_180 -> (srcH - 1 - y) * srcW + (srcW - 1 - x)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> (srcH - 1 - y) * srcW + x
        ExifInterface.ORIENTATION_TRANSPOSE -> x * srcH + y
        ExifInterface.ORIENTATION_ROTATE_90 -> x * srcH + (srcH - 1 - y)
        ExifInterface.ORIENTATION_TRANSVERSE -> (srcW - 1 - x) * srcH + (srcH - 1 - y)
        ExifInterface.ORIENTATION_ROTATE_270 -> (srcW - 1 - x) * srcH + y
        else -> y * srcW + x
    }

    private fun writeToUniqueTemp(bitmap: Bitmap, destDir: File): Result<File> {
        if (!destDir.exists() && !destDir.mkdirs()) {
            return Result.failure(IOException("Failed to create destination directory"))
        }
        val tmp = File(destDir, "$CUSTOM_BG_FILENAME.${UUID.randomUUID()}.tmp")
        var succeeded = false
        return try {
            val compressed = FileOutputStream(tmp).use { out ->
                bitmap.compress(webpFormat(), WEBP_QUALITY, out)
            }
            if (!compressed || !tmp.isFile || tmp.length() <= 0L) {
                Result.failure(IOException("Failed to compress image to WebP"))
            } else {
                succeeded = true
                Result.success(tmp)
            }
        } catch (e: IOException) {
            Result.failure(e)
        } catch (e: SecurityException) {
            Result.failure(e)
        } catch (e: OutOfMemoryError) {
            Result.failure(e)
        } finally {
            if (!succeeded && tmp.exists()) tmp.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun webpFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
}
