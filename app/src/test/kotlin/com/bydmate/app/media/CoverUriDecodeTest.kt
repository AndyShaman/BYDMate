package com.bydmate.app.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

// A content:// cover is read twice: the bounds pass returns no bitmap by design (it only fills
// the sizes), the second pass decodes with a sample size. The cover must come from the second.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CoverUriDecodeTest {

    private fun fakeDecode(width: Int, height: Int, samples: MutableList<Int>) =
        { _: java.io.InputStream, o: BitmapFactory.Options ->
            if (o.inJustDecodeBounds) {
                o.outWidth = width
                o.outHeight = height
                null
            } else {
                samples += o.inSampleSize
                Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }
        }

    @Test fun `a readable 460 px cover decodes on the second pass with sample size 2`() {
        val samples = mutableListOf<Int>()

        val bmp = decodeSampled(
            open = { ByteArrayInputStream(ByteArray(8)) },
            target = 172,
            decode = fakeDecode(460, 460, samples),
        )

        assertNotNull(bmp)
        assertEquals(listOf(2), samples)
    }

    @Test fun `an unreadable stream or a picture without size gives no cover`() {
        val samples = mutableListOf<Int>()

        assertNull(decodeSampled(open = { null }, target = 172, decode = fakeDecode(460, 460, samples)))
        assertNull(decodeSampled(open = { ByteArrayInputStream(ByteArray(8)) }, target = 172, decode = fakeDecode(0, 0, samples)))
        assertEquals(emptyList<Int>(), samples)
    }
}
