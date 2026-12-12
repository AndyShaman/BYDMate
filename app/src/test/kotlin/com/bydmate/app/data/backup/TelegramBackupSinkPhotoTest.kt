package com.bydmate.app.data.backup

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class TelegramBackupSinkPhotoTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var sink: TelegramBackupSink

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        sink = TelegramBackupSink(OkHttpClient(), server.url("/").toString().trimEnd('/'))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun failureOf(result: Result<*>): TelegramSinkException =
        result.exceptionOrNull() as TelegramSinkException

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        if (haystack.size < needle.size) return false
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    @Test
    fun `sendPhoto posts multipart png with chat id, caption, and exact bytes`() = runTest {
        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{}}"""))
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x7F, 0xFF.toByte(), 0x42,
        )
        val file = tmp.newFile("bydmate_2026_summary.png").apply { writeBytes(pngBytes) }

        val result = sink.sendPhoto("123:abc", 42L, file, "Итоги 2026")
        assertTrue(result.isSuccess)

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/bot123:abc/sendPhoto", request.path)
        assertTrue(request.getHeader("Content-Type")!!.startsWith("multipart/form-data"))

        val rawBody = request.body.readByteArray()
        val bodyText = rawBody.toString(Charsets.UTF_8)
        assertTrue(bodyText, bodyText.contains("name=\"chat_id\"\r\nContent-Length: 2\r\n\r\n42"))
        assertTrue(bodyText, bodyText.contains("name=\"caption\""))
        assertTrue(bodyText, bodyText.contains("Итоги 2026"))
        assertTrue(bodyText, bodyText.contains("name=\"photo\"; filename=\"bydmate_2026_summary.png\""))
        assertTrue(bodyText, bodyText.contains("Content-Type: image/png"))
        assertTrue("Multipart payload must contain exact PNG bytes", containsSubarray(rawBody, pngBytes))
    }

    @Test
    fun `sendPhoto maps 401 and 413 responses and rejects files above 10 MB locally`() = runTest {
        val smallPng = tmp.newFile("small.png").apply {
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        }

        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"ok":false,"error_code":401,"description":"Unauthorized"}"""),
        )
        val err401 = failureOf(sink.sendPhoto("bad", 42L, smallPng, "c"))
        assertEquals(TelegramError.BAD_TOKEN, err401.error)
        assertEquals(401, err401.httpCode)

        server.enqueue(
            MockResponse().setResponseCode(413)
                .setBody("""{"ok":false,"error_code":413,"description":"Request Entity Too Large"}"""),
        )
        val err413 = failureOf(sink.sendPhoto("123:abc", 42L, smallPng, "c"))
        assertEquals(TelegramError.TOO_LARGE, err413.error)
        assertEquals(413, err413.httpCode)

        val oversized = tmp.newFile("oversized.png").apply {
            RandomAccessFile(this, "rw").use { raf ->
                raf.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
                raf.setLength(10L * 1024 * 1024 + 1L)
            }
        }
        val requestsBefore = server.requestCount
        val errLocal = failureOf(sink.sendPhoto("123:abc", 42L, oversized, "c"))
        assertEquals(TelegramError.TOO_LARGE, errLocal.error)
        assertEquals(requestsBefore, server.requestCount)
    }
}
