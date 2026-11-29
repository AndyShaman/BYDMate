package com.bydmate.app.helper

import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.system.Os
import android.util.Log
import com.bydmate.app.util.readSystemProperty
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

/** Cluster auto_container service names: DiLink 5 snake_case, DiLink 3/4 CamelCase fallback. */
internal val AUTO_CONTAINER_SERVICES = listOf("auto_container", "AutoContainer")

private const val AUTO_CONTAINER_DESCRIPTOR = "android.os.IAutoContainer"
private const val AUTO_CONTAINER_TX_SEND_INFO = 2
private const val COVER_INFO_TYPE = 2000
private const val COVER_DEFAULT_ARG = "default"
private const val MODE_DIR_0755 = 0x1ED
private const val MODE_FILE_0644 = 0x1A4
private const val NOMEDIA_NAME = ".nomedia"
private const val LOG_TAG = "bydmate_helper"

private val defaultCoverWriter = ClusterCoverWriter()

/** Handles TX_SET_CLUSTER_COVER inside HelperDaemon.onTransact (#425). */
internal fun handleClusterCoverTransact(data: Parcel, reply: Parcel?): Boolean {
    val (outcome, detail) = runCatching {
        val op = data.readInt()
        val png = if (op == HelperBinderProtocol.COVER_OP_SET) data.createByteArray() else null
        defaultCoverWriter.handle(op, png)
    }.getOrElse { t ->
        Log.w(LOG_TAG, "TX_SET_CLUSTER_COVER failed: ${t.javaClass.simpleName}")
        HelperBinderProtocol.COVER_FAILED to 0
    }
    reply?.writeInt(outcome)
    reply?.writeInt(detail)
    return true
}

private fun isSymlink(file: File): Boolean =
    runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)

private fun currentUserId(): Int {
    val token = Binder.clearCallingIdentity()
    return try {
        runCatching {
            (Class.forName("android.app.ActivityManager")
                .getMethod("getCurrentUser")
                .invoke(null) as? Int)?.takeIf { it >= 0 }
        }.getOrNull() ?: 0
    } finally {
        Binder.restoreCallingIdentity(token)
    }
}

private fun pruneCovers(artworkDir: File, keep: Set<String>) {
    if (!artworkDir.isDirectory || isSymlink(artworkDir)) return
    val entries = artworkDir.list()?.toList().orEmpty()
    for (name in ClusterCoverPolicy.staleCovers(entries, keep)) {
        runCatching { File(artworkDir, name).delete() }
    }
}

private fun ensureArtworkDir(userId: Int, artworkDir: File): Boolean {
    val downloadDir = File(ClusterCoverPolicy.localDownloadDir(userId))
    if (!downloadDir.isDirectory || isSymlink(downloadDir)) return false
    if (artworkDir.exists()) {
        if (!artworkDir.isDirectory || isSymlink(artworkDir)) return false
    } else if (!artworkDir.mkdirs()) {
        return false
    }
    if (!artworkDir.isDirectory || isSymlink(artworkDir)) return false
    val nomedia = File(artworkDir, NOMEDIA_NAME)
    if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
    runCatching { Os.chmod(artworkDir.path, MODE_DIR_0755) }
    return true
}

/**
 * Stages [png] at [targetFile] atomically. Returns `true` if a new file was written,
 * `false` if an identical file already existed, or `null` on symlink / I/O failure.
 */
private fun stageCoverFile(userId: Int, artworkDir: File, targetFile: File, png: ByteArray, seq: Long): Boolean? {
    if (!ensureArtworkDir(userId, artworkDir) || isSymlink(targetFile)) return null
    val sameExisting = targetFile.isFile &&
        targetFile.length() == png.size.toLong() &&
        runCatching { targetFile.readBytes().contentEquals(png) }.getOrDefault(false)
    if (sameExisting) return false

    val tmp = File(artworkDir, "pending-${System.nanoTime()}-$seq.tmp")
    val written = runCatching {
        FileOutputStream(tmp).use { fos ->
            fos.write(png)
            fos.fd.sync()
        }
        runCatching { Os.chmod(tmp.path, MODE_FILE_0644) }
        if (targetFile.exists() && !isSymlink(targetFile)) targetFile.delete()
        if (!tmp.renameTo(targetFile)) error("rename failed")
        runCatching { Os.chmod(targetFile.path, MODE_FILE_0644) }
        true
    }.getOrDefault(false)
    if (!written) {
        runCatching { tmp.delete() }
        return null
    }
    return true
}

/**
 * Daemon-side writer for cluster music card cover art (#425).
 * Validates PNG bytes, stages them atomically under `/storage/emulated/<user>/Download/.bydmate-artwork/`
 * (checking for symlinks and writing `.nomedia`), and calls `auto_container` `sendInfo(2000, 0, path)`
 * directly over Binder under cleared calling identity (shell uid 2000).
 */
internal class ClusterCoverWriter {
    private val nonce = AtomicLong(0L)
    private var cachedBinder: IBinder? = null
    private var hostRootResolved = false
    private var cachedHostRoot: String? = null

    private var lastHostPath: String? = null
    private var lastSentHash: String? = null
    private var lastLocalFile: File? = null
    private var previousLocalFile: File? = null
    private var lastUserId: Int? = null

    @Synchronized
    fun handle(op: Int, png: ByteArray?): Pair<Int, Int> = when (op) {
        HelperBinderProtocol.COVER_OP_SET -> handleSet(png)
        HelperBinderProtocol.COVER_OP_REASSERT -> handleReassert()
        HelperBinderProtocol.COVER_OP_CLEAR -> handleClear()
        else -> HelperBinderProtocol.COVER_FAILED to 0
    }

    private fun handleSet(png: ByteArray?): Pair<Int, Int> {
        if (png == null || !ClusterCoverPolicy.isValidPng(png)) {
            return HelperBinderProtocol.COVER_FAILED to 0
        }
        val hostRoot = resolveHostRoot() ?: return HelperBinderProtocol.COVER_UNSUPPORTED to 0
        if (resolveAutoContainer() == null) return HelperBinderProtocol.COVER_UNSUPPORTED to 0

        val hash = ClusterCoverPolicy.sha256Hex(png)
        val userId = currentUserId()
        val paths = ClusterCoverPolicy.resolvePaths(hostRoot, userId, hash)
            ?: return HelperBinderProtocol.COVER_FAILED to 0

        val reuseHost = lastHostPath.takeIf {
            hash == lastSentHash && userId == lastUserId && lastLocalFile?.isFile == true
        }
        if (reuseHost != null) return sendInfo(reuseHost)

        val artworkDir = File(paths.localDir)
        val targetFile = File(paths.localFile)
        val wroteNew = stageCoverFile(userId, artworkDir, targetFile, png, nonce.incrementAndGet())
            ?: return HelperBinderProtocol.COVER_FAILED to 0

        val result = sendInfo(paths.hostFile)
        if (result.first == HelperBinderProtocol.COVER_OK) {
            recordSent(artworkDir, targetFile, paths.hostFile, hash, userId)
        } else if (wroteNew && targetFile != lastLocalFile) {
            runCatching { targetFile.delete() }
        }
        return result
    }

    private fun recordSent(artworkDir: File, targetFile: File, hostFile: String, hash: String, userId: Int) {
        if (lastLocalFile != null && lastLocalFile?.name != targetFile.name) {
            previousLocalFile = lastLocalFile
        }
        lastLocalFile = targetFile
        lastHostPath = hostFile
        lastSentHash = hash
        lastUserId = userId
        pruneCovers(artworkDir, setOfNotNull(lastLocalFile?.name, previousLocalFile?.name))
    }

    private fun handleReassert(): Pair<Int, Int> {
        val hostPath = lastHostPath
        val localFile = lastLocalFile
        if (hostPath == null || localFile == null || !localFile.isFile) {
            return HelperBinderProtocol.COVER_OK to 0
        }
        return sendInfo(hostPath)
    }

    private fun handleClear(): Pair<Int, Int> {
        val result = sendInfo(COVER_DEFAULT_ARG)
        val userId = lastUserId ?: currentUserId()
        val dir = lastLocalFile?.parentFile ?: File(ClusterCoverPolicy.localArtworkDir(userId))
        lastHostPath = null
        lastSentHash = null
        lastLocalFile = null
        previousLocalFile = null
        lastUserId = null
        val downloadDir = File(ClusterCoverPolicy.localDownloadDir(userId))
        if (!isSymlink(downloadDir) && dir.isDirectory && !isSymlink(dir)) {
            pruneCovers(dir, emptySet())
            val remaining = dir.list()?.toList().orEmpty()
            if (remaining.isEmpty() || (remaining.size == 1 && remaining[0] == NOMEDIA_NAME)) {
                runCatching { File(dir, NOMEDIA_NAME).delete() }
                runCatching { dir.delete() }
            }
        }
        return result
    }

    private fun sendInfo(path: String): Pair<Int, Int> {
        val token = Binder.clearCallingIdentity()
        return try {
            sendInfoLocked(path)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun sendInfoLocked(path: String): Pair<Int, Int> {
        repeat(2) { attempt ->
            val binder = resolveAutoContainer() ?: return HelperBinderProtocol.COVER_UNSUPPORTED to 0
            val result = runCatching { transactSendInfo(binder, path) }
            result.onSuccess { return it }
            when (val err = result.exceptionOrNull()) {
                is DeadObjectException -> {
                    cachedBinder = null
                    if (attempt == 1) return HelperBinderProtocol.COVER_FAILED to 0
                }
                is SecurityException -> {
                    Log.w(LOG_TAG, "cluster cover sendInfo refused: ${err.message}")
                    return HelperBinderProtocol.COVER_REFUSED to 0
                }
                else -> {
                    Log.w(LOG_TAG, "cluster cover sendInfo error: ${err?.javaClass?.simpleName}")
                    return HelperBinderProtocol.COVER_FAILED to 0
                }
            }
        }
        return HelperBinderProtocol.COVER_FAILED to 0
    }

    private fun transactSendInfo(binder: IBinder, path: String): Pair<Int, Int> {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            request.writeInterfaceToken(AUTO_CONTAINER_DESCRIPTOR)
            request.writeInt(COVER_INFO_TYPE)
            request.writeInt(0)
            request.writeString(path)
            val ok = binder.transact(AUTO_CONTAINER_TX_SEND_INFO, request, reply, 0)
            if (!ok) return HelperBinderProtocol.COVER_REFUSED to 0
            reply.readException()
            val result = reply.readInt()
            val outcome = if (result == 1) HelperBinderProtocol.COVER_OK else HelperBinderProtocol.COVER_REFUSED
            outcome to result
        } finally {
            request.recycle()
            reply.recycle()
        }
    }

    private fun resolveAutoContainer(): IBinder? {
        cachedBinder?.takeIf { it.isBinderAlive }?.let { return it }
        cachedBinder = null
        val checkService = runCatching {
            Class.forName("android.os.ServiceManager").getMethod("checkService", String::class.java)
        }.getOrNull() ?: return null
        for (name in AUTO_CONTAINER_SERVICES) {
            val binder = runCatching { checkService.invoke(null, name) as? IBinder }.getOrNull() ?: continue
            val descriptor = runCatching { binder.interfaceDescriptor }.getOrNull()
            if (descriptor == AUTO_CONTAINER_DESCRIPTOR) {
                cachedBinder = binder
                return binder
            }
        }
        return null
    }

    private fun resolveHostRoot(): String? {
        if (!hostRootResolved) {
            val vmName = readSystemProperty("ro.boot.vm.name")
            val singleOs = readSystemProperty("ro.build.system.fission_single_os")
            cachedHostRoot = ClusterCoverPolicy.hostMediaRoot(vmName, singleOs)
            hostRootResolved = true
        }
        return cachedHostRoot
    }
}
