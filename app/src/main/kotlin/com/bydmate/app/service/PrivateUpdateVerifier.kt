package com.bydmate.app.service

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

class PrivateUpdateVerifier internal constructor(
    private val manifestVerifier: PrivateUpdateManifest.Verifier,
    private val storage: Storage,
    private val device: Device,
    private val readInstalledPackage: () -> PackageIdentity,
    private val readArchive: (File) -> PackageIdentity?,
    private val nowMs: () -> Long,
) {
    private val state = HighestVerifiedRelease(storage.stateFile)

    internal data class Storage(val appDirectory: File, val stateFile: File)

    internal data class Device(val sdk: Int, val supportedAbis: Set<String>)

    sealed interface Check {
        data object UpToDate : Check
        class Available internal constructor(val manifest: PrivateUpdateManifest) : Check
    }

    data class PackageIdentity(
        val packageName: String,
        val versionCode: Long,
        val versionName: String?,
        val minSdk: Int,
        val signerSha256: Set<String>,
        val hasSplits: Boolean,
    )

    class VerifiedApk internal constructor(
        val file: File,
        val manifest: PrivateUpdateManifest,
        val signerSha256: Set<String>,
    )

    /** The caller owns the stream and must disable redirects on both HTTP requests. */
    fun checkManifest(envelope: InputStream): Check {
        val manifest = manifestVerifier.verify(envelope)
        requireCompatibleDevice(manifest)
        return synchronized(stateLock) {
            manifest.requireUnexpired(nowMs())
            val installed = installedPackage()
            val previous = state.read()
            val release = releaseOf(manifest)
            requireNoRollback(release, installed, previous)
            if (previous?.versionCode != release.versionCode) state.write(release)
            if (release.versionCode.toLong() == installed.versionCode) Check.UpToDate else Check.Available(manifest)
        }
    }

    /** Re-read the installed build for installer completion checks. The signer set contains current APK signers. */
    fun installedPackage(): PackageIdentity {
        val installed = readInstalledPackage()
        verifyUpdate(installed.packageName == PrivateUpdateManifest.PACKAGE_NAME && installed.versionCode > 0) {
            "Could not establish the installed update package and version"
        }
        return installed
    }

    /**
     * Verify before exposing the APK to Android. The caller owns an app-private file with an
     * exclusive write lifecycle and must keep it immutable through installer handoff.
     * Call again before reusing a staged file. Cancellation and unverified file cleanup belong to the caller.
     */
    fun verifyApk(
        file: File,
        manifest: PrivateUpdateManifest,
        checkCancelled: () -> Unit = {},
    ): VerifiedApk {
        checkCancelled()
        manifestVerifier.requireVerifiedByPin(manifest)
        requireCompatibleDevice(manifest)
        requireInstallCandidate(manifest)
        val stagedFile = requirePrivateApk(file)
        verifyApkBytes(stagedFile, manifest, checkCancelled)
        checkCancelled()
        val archive = readArchive(stagedFile) ?: throw PrivateUpdateVerificationException("Could not read the update APK")
        verifyUpdate(
            archive.packageName == manifest.packageName && archive.versionCode == manifest.versionCode.toLong() &&
                archive.versionName == manifest.versionName && archive.minSdk == manifest.minSdk && !archive.hasSplits,
        ) { "Update APK metadata does not match the signed release" }
        val installed = requireInstallCandidate(manifest)
        verifyUpdate(
            archive.signerSha256.isNotEmpty() && archive.signerSha256.all(PrivateUpdateManifest.SHA256::matches) &&
                archive.signerSha256 == installed.signerSha256,
        ) { "Update APK signers do not match the installed signers" }
        checkCancelled()
        return VerifiedApk(stagedFile, manifest, archive.signerSha256.toSet())
    }

    private fun requirePrivateApk(file: File): File {
        verifyUpdate(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Update APK file is unavailable" }
        val (staged, directory) = try {
            file.canonicalFile to storage.appDirectory.canonicalFile
        } catch (e: IOException) {
            throw PrivateUpdateVerificationException("Could not resolve the staged update APK", e)
        }
        verifyUpdate(staged.toPath().startsWith(directory.toPath())) { "Update APK is outside app-private storage" }
        return staged
    }

    private fun requireCompatibleDevice(manifest: PrivateUpdateManifest) {
        verifyUpdate(device.sdk >= manifest.minSdk && manifest.abis.any(device.supportedAbis::contains)) {
            "Update APK is incompatible with this device"
        }
    }

    private fun requireInstallCandidate(manifest: PrivateUpdateManifest): PackageIdentity = synchronized(stateLock) {
        manifest.requireUnexpired(nowMs())
        val installed = installedPackage()
        val release = releaseOf(manifest)
        verifyUpdate(release.versionCode.toLong() > installed.versionCode && state.read() == release) {
            "Update APK is not the latest verified install candidate"
        }
        installed
    }

    companion object {
        // This app runs in one process. Serialize reads and writes across checker instances.
        private val stateLock = Any()

        /** Uses app-local, non-backed-up rollback state and Android's archive signing metadata. */
        @Suppress("DEPRECATION") // The int flag overloads support API 29.
        fun forAndroid(
            context: Context,
            pinnedSpki: ByteArray,
            nowMs: () -> Long = System::currentTimeMillis,
        ): PrivateUpdateVerifier {
            val app = context.applicationContext
            val pm = app.packageManager
            // Android 10 uses GET_SIGNATURES to trigger archive signature verification.
            // Read the current signers only from SigningInfo, which both flags together populate.
            val archiveFlags = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
            return PrivateUpdateVerifier(
                manifestVerifier = PrivateUpdateManifest.Verifier(pinnedSpki, nowMs),
                storage = Storage(app.dataDir, File(app.noBackupFilesDir, "private-update-highest-release")),
                device = Device(Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.toSet()),
                readInstalledPackage = {
                    try {
                        pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES).toPackageIdentity()
                    } catch (e: PackageManager.NameNotFoundException) {
                        throw PrivateUpdateVerificationException("Could not read the installed package", e)
                    }
                },
                readArchive = { file -> pm.getPackageArchiveInfo(file.absolutePath, archiveFlags)?.toPackageIdentity() },
                nowMs = nowMs,
            )
        }
    }
}

private fun PackageInfo.toPackageIdentity() = PrivateUpdateVerifier.PackageIdentity(
    packageName = packageName,
    versionCode = longVersionCode,
    versionName = versionName,
    minSdk = applicationInfo?.minSdkVersion ?: 0,
    signerSha256 = signingInfo?.apkContentsSigners.orEmpty().map { signer ->
        MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()).toLowerHex()
    }.toSet(),
    hasSplits = !splitNames.isNullOrEmpty(),
)

private fun requireNoRollback(
    release: ReleaseIdentity,
    installed: PrivateUpdateVerifier.PackageIdentity,
    previous: ReleaseIdentity?,
) {
    verifyUpdate(release.versionCode.toLong() >= installed.versionCode) { "Update would downgrade the installed build" }
    if (previous != null) {
        verifyUpdate(release.versionCode >= previous.versionCode) { "Update would roll back the verified release" }
        verifyUpdate(release.versionCode != previous.versionCode || release.sha256 == previous.sha256) {
            "Update digest conflicts with a previously verified version"
        }
    }
}

private data class ReleaseIdentity(val versionCode: Int, val sha256: String)

private fun releaseOf(manifest: PrivateUpdateManifest) = ReleaseIdentity(manifest.versionCode, manifest.sha256)

private class HighestVerifiedRelease(private val file: File) {
    fun read(): ReleaseIdentity? {
        val record = try {
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { readBounded(it, MAX_RECORD_BYTES) }
        } catch (_: NoSuchFileException) {
            return null
        } catch (e: IOException) {
            throw PrivateUpdateVerificationException("Could not read update rollback state", e)
        }
        val fields = RECORD.matchEntire(record.toString(Charsets.US_ASCII))?.groupValues
        val version = fields?.get(1)?.toIntOrNull()
        if (fields == null || version == null) throw PrivateUpdateVerificationException("Invalid update rollback state")
        return ReleaseIdentity(version, fields[2])
    }

    fun write(release: ReleaseIdentity) {
        try {
            val staged = File.createTempFile("private-update-", ".tmp", file.absoluteFile.parentFile)
            try {
                staged.outputStream().use { output ->
                    output.write("${release.versionCode} ${release.sha256}\n".toByteArray(Charsets.US_ASCII))
                    output.fd.sync()
                }
                Files.move(staged.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                staged.delete()
            }
        } catch (e: IOException) {
            throw PrivateUpdateVerificationException("Could not save update rollback state", e)
        }
    }

    companion object {
        private const val MAX_RECORD_BYTES = 76 // 10 digits, space, 64 hex characters, newline.
        private val RECORD = Regex("([1-9][0-9]{0,9}) ([0-9a-f]{64})\n")
    }
}

private fun verifyApkBytes(file: File, manifest: PrivateUpdateManifest, checkCancelled: () -> Unit) {
    val digest = MessageDigest.getInstance("SHA-256")
    val actualBytes = try {
        Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            hashApk(input, digest, manifest.apkBytes, checkCancelled)
        }
    } catch (e: IOException) {
        throw PrivateUpdateVerificationException("Could not verify update APK bytes", e)
    }
    verifyUpdate(actualBytes == manifest.apkBytes && digest.digest().toLowerHex() == manifest.sha256) {
        "Update APK length or digest does not match the signed release"
    }
}

private fun hashApk(input: InputStream, digest: MessageDigest, limit: Long, checkCancelled: () -> Unit): Long {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (true) {
        checkCancelled()
        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - total + 1).toInt())
        if (count == -1) return total
        total += count
        verifyUpdate(total <= limit) { "Update APK exceeds its signed byte length" }
        digest.update(buffer, 0, count)
    }
}

private fun ByteArray.toLowerHex(): String = joinToString("") { "%02x".format(it) }
