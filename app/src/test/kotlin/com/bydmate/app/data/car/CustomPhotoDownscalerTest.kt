package com.bydmate.app.data.car

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class CustomPhotoDownscalerTest {

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("custom-photo-downscaler-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun syntheticPngBytes(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `computeInSampleSize scales powers of two and handles invalid dimensions`() {
        assertEquals(1, CustomPhotoDownscaler.computeInSampleSize(800, 600, maxDim = 1024))
        assertEquals(2, CustomPhotoDownscaler.computeInSampleSize(2048, 1536, maxDim = 1024))
        assertEquals(4, CustomPhotoDownscaler.computeInSampleSize(4096, 3072, maxDim = 1024))
        assertEquals(1, CustomPhotoDownscaler.computeInSampleSize(0, 600, maxDim = 1024))
        assertEquals(1, CustomPhotoDownscaler.computeInSampleSize(800, -10, maxDim = 1024))
        assertEquals(1, CustomPhotoDownscaler.computeInSampleSize(800, 600, maxDim = 0))
    }

    @Test
    fun `computeTargetDimensions preserves aspect ratio without upscaling`() {
        assertEquals(1024 to 512, CustomPhotoDownscaler.computeTargetDimensions(4000, 2000))
        assertEquals(512 to 1024, CustomPhotoDownscaler.computeTargetDimensions(2000, 4000))
        assertEquals(600 to 400, CustomPhotoDownscaler.computeTargetDimensions(600, 400))
        assertEquals(1 to 1, CustomPhotoDownscaler.computeTargetDimensions(0, 0))
        assertEquals(1 to 1, CustomPhotoDownscaler.computeTargetDimensions(-100, 500))
        assertEquals(1 to 1, CustomPhotoDownscaler.computeTargetDimensions(500, -100))
    }

    @Test
    fun `importToFile downscales large bitmap to webp file keeping aspect ratio`() {
        withTempDir { dir ->
            val input = syntheticPngBytes(2400, 1200)
            val result = CustomPhotoDownscaler.importToFile(input, dir)

            assertTrue(result.isSuccess)
            val file = result.getOrThrow()
            assertEquals(CustomPhotoDownscaler.customPhotoFile(dir), file)
            assertEquals(CustomPhotoDownscaler.CUSTOM_BG_FILENAME, file.name)
            assertTrue(file.exists())
            assertTrue(file.length() > 0L)

            val decoded = BitmapFactory.decodeFile(file.absolutePath)
            assertNotNull(decoded)
            val nonNullBitmap = requireNotNull(decoded)
            try {
                assertTrue(nonNullBitmap.width <= CustomPhotoDownscaler.MAX_DIMENSION_PX)
                assertTrue(nonNullBitmap.height <= CustomPhotoDownscaler.MAX_DIMENSION_PX)
                assertTrue(nonNullBitmap.width > nonNullBitmap.height)
            } finally {
                nonNullBitmap.recycle()
            }
        }
    }

    @Test
    fun `importToFile fails safely on empty or corrupt bytes without touching existing file`() {
        withTempDir { dir ->
            val existing = CustomPhotoDownscaler.customPhotoFile(dir)
            val sentinel = "existing-custom-bg".toByteArray()
            existing.writeBytes(sentinel)

            val invalidInputs = listOf(
                ByteArray(0),
                "not-a-valid-image-payload".toByteArray(),
            )
            for (badBytes in invalidInputs) {
                val result = CustomPhotoDownscaler.importToFile(badBytes, dir)
                assertTrue(result.isFailure)
                assertTrue(existing.exists())
                assertArrayEquals(sentinel, existing.readBytes())
                val leftoverTmp = dir.listFiles().orEmpty().any { it.name.endsWith(".tmp") }
                assertFalse("leftover .tmp file found", leftoverTmp)
            }
        }
    }

    @Test
    fun `clearCustomPhoto deletes existing file and returns false when absent`() {
        withTempDir { dir ->
            assertFalse(CustomPhotoDownscaler.clearCustomPhoto(dir))

            val target = CustomPhotoDownscaler.customPhotoFile(dir)
            target.writeBytes(byteArrayOf(1, 2, 3))
            assertTrue(target.exists())

            assertTrue(CustomPhotoDownscaler.clearCustomPhoto(dir))
            assertFalse(target.exists())
            assertFalse(CustomPhotoDownscaler.clearCustomPhoto(dir))
        }
    }
}
