package com.bydmate.app.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterCoverPolicyTest {

    private val validSha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    private fun pngOfSize(size: Int): ByteArray {
        val bytes = ByteArray(size)
        pngMagic.copyInto(bytes)
        return bytes
    }

    @Test fun `hostMediaRoot accepts valid cell and single-OS combinations`() {
        assertEquals("/data/cells/cell2-rw/data/media", ClusterCoverPolicy.hostMediaRoot("cell2", "0"))
        assertEquals("/data/cells/cell0-rw/data/media", ClusterCoverPolicy.hostMediaRoot("cell0", "0"))
        assertEquals("/data/media", ClusterCoverPolicy.hostMediaRoot("", "1"))
        assertEquals("/data/media", ClusterCoverPolicy.hostMediaRoot(null, "1"))
    }

    @Test fun `hostMediaRoot rejects empty, conflicting, or unsafe inputs`() {
        assertNull(ClusterCoverPolicy.hostMediaRoot("", "0"))
        assertNull(ClusterCoverPolicy.hostMediaRoot("cell2", ""))
        assertNull(ClusterCoverPolicy.hostMediaRoot("cell2", "1"))
        assertNull(ClusterCoverPolicy.hostMediaRoot("cell2/../cell3", "0"))
        assertNull(ClusterCoverPolicy.hostMediaRoot("cell2;rm", "0"))
        assertNull(ClusterCoverPolicy.hostMediaRoot(null, null))
        assertNull(ClusterCoverPolicy.hostMediaRoot("cell", "0"))
    }

    @Test fun `resolvePaths builds container and host paths for valid inputs`() {
        val paths0 = ClusterCoverPolicy.resolvePaths("/data/cells/cell2-rw/data/media", 0, validSha)
        assertNotNull(paths0)
        requireNotNull(paths0)
        assertEquals("/storage/emulated/0/Download/.bydmate-artwork", paths0.localDir)
        assertEquals("/storage/emulated/0/Download/.bydmate-artwork/$validSha.png", paths0.localFile)
        assertEquals("/data/cells/cell2-rw/data/media/0/Download/.bydmate-artwork/$validSha.png", paths0.hostFile)

        val paths10 = ClusterCoverPolicy.resolvePaths("/data/media", 10, validSha)
        assertNotNull(paths10)
        requireNotNull(paths10)
        assertEquals("/storage/emulated/10/Download/.bydmate-artwork", paths10.localDir)
        assertEquals("/storage/emulated/10/Download/.bydmate-artwork/$validSha.png", paths10.localFile)
        assertEquals("/data/media/10/Download/.bydmate-artwork/$validSha.png", paths10.hostFile)
    }

    @Test fun `resolvePaths rejects invalid userId or sha256`() {
        val root = "/data/cells/cell2-rw/data/media"
        assertNull(ClusterCoverPolicy.resolvePaths(root, -1, validSha))
        assertNull(ClusterCoverPolicy.resolvePaths(root, 0, "g".repeat(64)))
        assertNull(ClusterCoverPolicy.resolvePaths(root, 0, validSha.uppercase()))
        assertNull(ClusterCoverPolicy.resolvePaths(root, 0, "a".repeat(63)))
        assertNull(ClusterCoverPolicy.resolvePaths(root, 0, "a".repeat(65)))
        assertNull(ClusterCoverPolicy.resolvePaths(root, 0, ".." + "a".repeat(62)))
        assertNull(ClusterCoverPolicy.resolvePaths(root, 0, "a".repeat(30) + ".." + "a".repeat(32)))
    }

    @Test fun `isValidPng checks PNG magic and size bounds`() {
        assertTrue(ClusterCoverPolicy.isValidPng(pngOfSize(33)))
        assertTrue(ClusterCoverPolicy.isValidPng(pngOfSize(HelperBinderProtocol.MAX_COVER_PNG_BYTES)))

        assertFalse(ClusterCoverPolicy.isValidPng(ByteArray(0)))
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + ByteArray(64)
        assertFalse(ClusterCoverPolicy.isValidPng(jpeg))
        assertFalse(ClusterCoverPolicy.isValidPng(pngOfSize(32)))
        assertFalse(ClusterCoverPolicy.isValidPng(pngOfSize(HelperBinderProtocol.MAX_COVER_PNG_BYTES + 1)))
    }

    @Test fun `sha256Hex produces lowercase 64-char hex digest`() {
        assertEquals(validSha, ClusterCoverPolicy.sha256Hex("abc".toByteArray(Charsets.UTF_8)))
    }

    @Test fun `staleCovers returns only unkept 64-hex png files`() {
        val kept = "${"a".repeat(64)}.png"
        val stale1 = "${"b".repeat(64)}.png"
        val stale2 = "${"0".repeat(64)}.png"
        val entries = listOf(
            kept,
            stale1,
            stale2,
            ".nomedia",
            "notes.txt",
            "pending-1.tmp",
            "${"A".repeat(64)}.png",
            "${"c".repeat(63)}.png",
            "subfolder",
        )
        assertEquals(listOf(stale1, stale2), ClusterCoverPolicy.staleCovers(entries, setOf(kept)))
    }
}
