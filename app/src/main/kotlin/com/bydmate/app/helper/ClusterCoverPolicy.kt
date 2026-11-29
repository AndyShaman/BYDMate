package com.bydmate.app.helper

import java.security.MessageDigest

/** Container and host-OS paths for one staged cluster cover PNG. */
data class CoverPaths(
    val localDir: String,
    val localFile: String,
    val hostFile: String,
)

/**
 * Pure JVM policy for staging cluster music cover art inside the shell-uid daemon (#425):
 * host-root resolution from Fission properties, strict path construction, PNG validation,
 * SHA-256 hashing, and allowlisted stale-file selection. No Android dependencies.
 */
object ClusterCoverPolicy {

    const val ARTWORK_DIR_NAME = ".bydmate-artwork"
    private const val MIN_PNG_BYTES = 33

    private val CELL_REGEX = Regex("^cell[0-9]+$")
    private val NONZERO_CELL_REGEX = Regex("^cell[1-9][0-9]*$")
    private val SHA256_REGEX = Regex("^[a-f0-9]{64}$")
    private val COVER_FILE_REGEX = Regex("^[a-f0-9]{64}\\.png$")
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    /**
     * Resolves the host-OS media root for `/storage/emulated/<userId>` from `ro.boot.vm.name`
     * and `ro.build.system.fission_single_os`. Returns null on missing, conflicting, or unsafe
     * inputs — never guesses `cell2`.
     */
    fun hostMediaRoot(vmName: String?, singleOs: String?): String? = when (singleOs) {
        "0" -> if (vmName != null && CELL_REGEX.matches(vmName)) {
            "/data/cells/$vmName-rw/data/media"
        } else {
            null
        }
        "1" -> if (vmName.isNullOrEmpty() || !NONZERO_CELL_REGEX.matches(vmName)) {
            "/data/media"
        } else {
            null
        }
        else -> null
    }

    /** Builds container and host paths for one cover PNG; null on invalid userId or sha256. */
    fun resolvePaths(hostRoot: String, userId: Int, sha256Hex: String): CoverPaths? {
        if (userId < 0 || !SHA256_REGEX.matches(sha256Hex)) return null
        if (!hostRoot.startsWith("/") || hostRoot.contains("..")) return null
        val localDir = localArtworkDir(userId)
        val fileName = "$sha256Hex.png"
        return CoverPaths(
            localDir = localDir,
            localFile = "$localDir/$fileName",
            hostFile = "$hostRoot/$userId/Download/$ARTWORK_DIR_NAME/$fileName",
        )
    }

    internal fun localDownloadDir(userId: Int): String = "/storage/emulated/$userId/Download"

    internal fun localArtworkDir(userId: Int): String =
        "${localDownloadDir(userId)}/$ARTWORK_DIR_NAME"

    /** True iff [bytes] has a valid PNG magic header and fits within the protocol size bounds. */
    fun isValidPng(bytes: ByteArray): Boolean {
        if (bytes.size !in MIN_PNG_BYTES..HelperBinderProtocol.MAX_COVER_PNG_BYTES) return false
        for (i in PNG_MAGIC.indices) {
            if (bytes[i] != PNG_MAGIC[i]) return false
        }
        return true
    }

    /** Lowercase 64-character SHA-256 hex digest of [bytes]. */
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    /** Returns only `^[a-f0-9]{64}.png` entries not in [keep]; ignores foreign files and folders. */
    fun staleCovers(entries: Collection<String>, keep: Set<String>): List<String> =
        entries.filter { COVER_FILE_REGEX.matches(it) && it !in keep }
}
