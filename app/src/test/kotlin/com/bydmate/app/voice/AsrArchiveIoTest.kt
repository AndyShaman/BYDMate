package com.bydmate.app.voice

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

class AsrArchiveIoTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `downloadToFile inline SHA-256 matches full-file sha256 and rejects corrupt hash`(): Unit = runBlocking {
        val payload = Random(11).nextBytes(256 * 1024)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(payload.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()
        val dest = tmp.newFile("dl.bin")

        val inlineSha = AsrArchiveIo.downloadToFile(client, "https://example.test/model.bin", dest) {}

        assertEquals(AsrArchiveIo.sha256(dest), inlineSha)
        AsrArchiveIo.verifySha256Hash(inlineSha, inlineSha.uppercase(), "dl.bin")
        assertThrows(IllegalStateException::class.java) {
            AsrArchiveIo.verifySha256Hash(inlineSha, "0".repeat(64), "dl.bin")
        }
    }

    @Test
    fun `gunzipToFile inline SHA-256 matches full-file sha256 and detects corruption`(): Unit = runBlocking {
        val payload = Random(22).nextBytes(300 * 1024)
        val gzFile = tmp.newFile("model.tzf.gz")
        GZIPOutputStream(gzFile.outputStream()).use { it.write(payload) }
        val dest = tmp.newFile("model.tzf")

        val inlineSha = AsrArchiveIo.gunzipToFile(gzFile, dest)

        assertEquals(AsrArchiveIo.sha256(dest), inlineSha)
        AsrArchiveIo.verifySha256Hash(inlineSha, inlineSha, "model.tzf")
        assertThrows(IllegalStateException::class.java) {
            AsrArchiveIo.verifySha256Hash(inlineSha, "f".repeat(64), "model.tzf")
        }
    }

    @Test
    fun `untarFlatten inline SHA-256 map matches sha256 of every extracted file`(): Unit = runBlocking {
        val archive = tmp.newFile("model.tar.bz2")
        val modelBytes = Random(33).nextBytes(128 * 1024)
        val tokensBytes = "a 0\nb 1\n".toByteArray()
        BZip2CompressorOutputStream(archive.outputStream()).use { bz ->
            TarArchiveOutputStream(bz).use { tar ->
                for ((name, bytes) in listOf("top/model.int8.onnx" to modelBytes, "top/tokens.txt" to tokensBytes)) {
                    val entry = TarArchiveEntry(name).apply { size = bytes.size.toLong() }
                    tar.putArchiveEntry(entry)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
            }
        }
        val target = tmp.newFolder("unpacked")

        val hashes = AsrArchiveIo.untarFlatten(archive, target)

        assertEquals(AsrArchiveIo.sha256(File(target, "model.int8.onnx")), hashes["model.int8.onnx"])
        assertEquals(AsrArchiveIo.sha256(File(target, "tokens.txt")), hashes["tokens.txt"])
    }
}
