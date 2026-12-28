package com.bydmate.app.data.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.util.AppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BackupRestoreLimitsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val strings = AppStrings(context)

    private fun destFile(name: String = "restored.db") = File(tmp.root, name)

    /**
     * Builds raw ZIP bytes that allow duplicate entry names.
     * ZipOutputStream refuses to write duplicates (since JDK 8), but ZipInputStream
     * can read them — exactly the attack surface readBackupEntries must guard against.
     * Uses the STORED (no compression) method to keep the writer simple.
     */
    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val localHeaders = ByteArrayOutputStream()
        val centralDir = ByteArrayOutputStream()
        val crc32 = java.util.zip.CRC32()
        var localOffset = 0
        var count = 0

        for ((name, bytes) in entries) {
            val nameB = name.toByteArray(Charsets.UTF_8)
            crc32.reset()
            crc32.update(bytes)
            val crc = crc32.value.toInt()
            val size = bytes.size

            // Local file header (30 bytes fixed + name)
            localHeaders.le4(0x04034b50)  // signature
            localHeaders.le2(20)           // version needed
            localHeaders.le2(0)            // flags
            localHeaders.le2(0)            // STORED
            localHeaders.le2(0)            // last mod time
            localHeaders.le2(0)            // last mod date
            localHeaders.le4(crc)          // CRC-32
            localHeaders.le4(size)         // compressed size
            localHeaders.le4(size)         // uncompressed size
            localHeaders.le2(nameB.size)   // name length
            localHeaders.le2(0)            // extra length
            localHeaders.write(nameB)
            localHeaders.write(bytes)

            // Central directory entry (46 bytes fixed + name)
            centralDir.le4(0x02014b50)    // signature
            centralDir.le2(20)             // version made by
            centralDir.le2(20)             // version needed
            centralDir.le2(0)              // flags
            centralDir.le2(0)              // STORED
            centralDir.le2(0)              // last mod time
            centralDir.le2(0)              // last mod date
            centralDir.le4(crc)            // CRC-32
            centralDir.le4(size)           // compressed size
            centralDir.le4(size)           // uncompressed size
            centralDir.le2(nameB.size)     // name length
            centralDir.le2(0)              // extra length
            centralDir.le2(0)              // comment length
            centralDir.le2(0)              // disk start
            centralDir.le2(0)              // internal attrs
            centralDir.le4(0)              // external attrs
            centralDir.le4(localOffset)    // local header offset
            centralDir.write(nameB)

            localOffset += 30 + nameB.size + size
            count++
        }

        val cdBytes = centralDir.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(localHeaders.toByteArray())
        out.write(cdBytes)
        // End of central directory record
        out.le4(0x06054b50)     // signature
        out.le2(0)               // disk number
        out.le2(0)               // start disk
        out.le2(count)           // entries on disk
        out.le2(count)           // total entries
        out.le4(cdBytes.size)    // central dir size
        out.le4(localOffset)     // central dir offset
        out.le2(0)               // comment length
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.le2(v: Int) { write(v and 0xff); write((v ushr 8) and 0xff) }
    private fun ByteArrayOutputStream.le4(v: Int) {
        write(v and 0xff); write((v ushr 8) and 0xff)
        write((v ushr 16) and 0xff); write((v ushr 24) and 0xff)
    }

    private fun validEntries() = arrayOf(
        "bydmate.db" to ByteArray(100) { 7 },
        "prefs.json" to "{}".toByteArray(),
        "manifest.json" to """{"dbSchemaVersion":18}""".toByteArray(),
    )

    @Test
    fun `reads valid backup`() {
        val dest = destFile()
        val entries = BackupManager.readBackupEntries(ByteArrayInputStream(zipOf(*validEntries())), dest, strings)
        assertEquals(100L, entries.dbSizeBytes)
        assertEquals(100L, dest.length())
        assertEquals("{}", entries.prefsJson)
        assertEquals("""{"dbSchemaVersion":18}""", entries.manifestJson)
    }

    @Test
    fun `oversized entry fails fast`() {
        val dest = destFile()
        val zip = zipOf(
            "bydmate.db" to ByteArray(10_000),
            "prefs.json" to "{}".toByteArray(),
            "manifest.json" to "{}".toByteArray(),
        )
        assertThrows(IllegalStateException::class.java) {
            BackupManager.readBackupEntries(
                ByteArrayInputStream(zip),
                dest,
                strings,
                BackupReadOptions(maxEntryBytes = 1_000),
            )
        }
        assertFalse(dest.exists())
    }

    @Test
    fun `oversized partial database entry fails fast`() {
        val dest = destFile()
        val zip = zipOf(
            "bydmate.part.db" to ByteArray(10_000),
            "prefs.json" to "{}".toByteArray(),
            "manifest.json" to "{}".toByteArray(),
        )
        assertThrows(IllegalStateException::class.java) {
            BackupManager.readBackupEntries(
                ByteArrayInputStream(zip),
                dest,
                strings,
                BackupReadOptions(maxEntryBytes = 1_000),
            )
        }
        assertFalse(dest.exists())
    }

    @Test
    fun `oversized prefs entry fails fast and cleans up streamed db`() {
        val dest = destFile()
        val zip = zipOf(
            "bydmate.db" to ByteArray(100) { 7 },
            "prefs.json" to ByteArray(2_000) { 'a'.code.toByte() },
            "manifest.json" to "{}".toByteArray(),
        )
        assertThrows(IllegalStateException::class.java) {
            BackupManager.readBackupEntries(
                ByteArrayInputStream(zip),
                dest,
                strings,
                BackupReadOptions(maxPrefsBytes = 512),
            )
        }
        assertFalse(dest.exists())
    }

    @Test
    fun `partial database entry is read and marked partial`() {
        val dest = destFile()
        val zip = zipOf(
            "bydmate.part.db" to ByteArray(100),
            "prefs.json" to "{}".toByteArray(),
            "manifest.json" to """{"dbSchemaVersion":20,"parts":["tables"]}""".toByteArray(),
        )
        val entries = BackupManager.readBackupEntries(ByteArrayInputStream(zip), dest, strings)
        assertEquals(100L, entries.dbSizeBytes)
        assertEquals(100L, dest.length())
        assertTrue(entries.partial)
    }

    @Test
    fun `full and partial database entries together fail`() {
        val dest = destFile()
        val zip = zipOf("bydmate.part.db" to ByteArray(10), *validEntries())
        assertThrows(IllegalStateException::class.java) {
            BackupManager.readBackupEntries(ByteArrayInputStream(zip), dest, strings)
        }
        assertFalse(dest.exists())
    }

    @Test
    fun `total size cap fails`() {
        val dest = destFile()
        assertThrows(IllegalStateException::class.java) {
            BackupManager.readBackupEntries(
                ByteArrayInputStream(zipOf(*validEntries())),
                dest,
                strings,
                BackupReadOptions(maxTotalBytes = 50),
            )
        }
        assertFalse(dest.exists())
    }

    @Test
    fun `duplicate expected entry fails`() {
        val dest = destFile()
        val zip = zipOf("bydmate.db" to ByteArray(10), *validEntries())
        assertThrows(IllegalStateException::class.java) {
            BackupManager.readBackupEntries(ByteArrayInputStream(zip), dest, strings)
        }
        assertFalse(dest.exists())
    }

    @Test
    fun `missing entry fails`() {
        val dest = destFile()
        val zip = zipOf("bydmate.db" to ByteArray(10))
        assertThrows(IllegalStateException::class.java) {
            BackupManager.readBackupEntries(ByteArrayInputStream(zip), dest, strings)
        }
        assertFalse(dest.exists())
    }

    @Test
    fun `unknown entries are skipped without reading into memory`() {
        // evil.bin is larger than maxEntryBytes but must be skipped, not loaded.
        val dest = destFile()
        val zip = zipOf("evil.bin" to ByteArray(10_000), *validEntries())
        val entries = BackupManager.readBackupEntries(
            ByteArrayInputStream(zip),
            dest,
            strings,
            BackupReadOptions(maxEntryBytes = 1_000),
        )
        assertEquals(100L, entries.dbSizeBytes)
        assertEquals(100L, dest.length())
    }

    @Test
    fun `unknown entry exceeding maxTotalBytes fails fast instead of unbounded inflate`() {
        val dest = destFile()
        val zipBefore = zipOf("bomb.bin" to ByteArray(20_000), *validEntries())
        assertThrows(IllegalStateException::class.java) {
            BackupManager.readBackupEntries(
                ByteArrayInputStream(zipBefore),
                dest,
                strings,
                BackupReadOptions(maxEntryBytes = 5_000, maxTotalBytes = 10_000),
            )
        }
        assertFalse(dest.exists())

        // Trailing unknown entry AFTER valid entries: no later copyEntryBounded runs,
        // so skipEntryBounded itself must enforce maxTotalBytes.
        val dest2 = destFile("trailing.db")
        val zipAfter = zipOf(*validEntries(), "bomb.bin" to ByteArray(20_000))
        assertThrows(IllegalStateException::class.java) {
            BackupManager.readBackupEntries(
                ByteArrayInputStream(zipAfter),
                dest2,
                strings,
                BackupReadOptions(maxEntryBytes = 5_000, maxTotalBytes = 10_000),
            )
        }
        assertFalse(dest2.exists())
    }

    @Test
    fun `too many entries fails`() {
        val dest = destFile()
        val junk = Array(20) { i -> "junk$i" to ByteArray(1) }
        val zip = zipOf(*junk, *validEntries())
        assertThrows(IllegalStateException::class.java) {
            BackupManager.readBackupEntries(ByteArrayInputStream(zip), dest, strings)
        }
        assertFalse(dest.exists())
    }
}
