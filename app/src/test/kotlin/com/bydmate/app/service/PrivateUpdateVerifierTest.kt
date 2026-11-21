package com.bydmate.app.service

import com.bydmate.app.service.PrivateUpdateTestData.key
import com.bydmate.app.service.PrivateUpdateTestData.payload
import com.bydmate.app.service.PrivateUpdateTestData.signedEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class PrivateUpdateVerifierTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private val signer = "ab".repeat(32)
    private val otherSigner = "cd".repeat(32)
    private val installedApp = packageIdentity(601)
    private val expectedArchive = packageIdentity(602)

    @Test
    fun verifiesLengthDigestPackageVersionAndSignerAndReturnsTheStagedApk() {
        val verifier = verifier()
        val manifest = available(verifier)
        val file = apkFile()
        val verified = verifier.verifyApk(file, manifest)
        assertEquals(file.canonicalFile, verified.file)
        assertEquals(setOf(signer), verified.signerSha256)
        assertEquals(602, verified.manifest.versionCode)
    }

    @Test
    fun reportsInstalledCurrentUpToDateAndRejectsLowerVersion() {
        val verifier = verifier(installed = { expectedArchive })
        assertSame(PrivateUpdateVerifier.Check.UpToDate, check(verifier))
        rejects { check(verifier, payload().replace(APK_SHA256, "0".repeat(64))) }
        rejects { check(verifier, payload(version = "601")) }
    }

    @Test
    fun persistsHighestVerifiedVersionAndDigestAcrossVerifierInstances() {
        available(verifier())
        rejects { check(verifier(), payload(version = "601")) }
        rejects { check(verifier(), payload().replace(APK_SHA256, "0".repeat(64))) }
        val refresh = payload(expires = (TEST_NOW_MS + 7200000).toString(), notes = "Refreshed")
        assertEquals("Refreshed", available(verifier(), refresh).releaseNotes)
        available(verifier(), payload(version = "603"))
        rejects { check(verifier()) }
        assertEquals("603 $APK_SHA256\n", stateFile().readText())
    }

    @Test
    fun incompatibleOrInvalidManifestCannotAdvanceRollbackState() {
        val verifier = verifier()
        rejects { check(verifier, payload(version = "999", minSdk = "30")) }
        rejects { check(verifier, payload(version = "999", expires = TEST_NOW_MS.toString())) }
        rejects { check(verifier(supportedAbis = setOf("x86_64")), payload(version = "999")) }
        assertEquals(602, available(verifier).versionCode)
    }

    @Test
    fun corruptedStateFailsClosed() {
        stateFile().writeText("602 incomplete")
        rejects { check(verifier()) }
        assertEquals("602 incomplete", stateFile().readText())
    }

    @Test
    fun racingVerifiersCannotMoveTheRecordedStateBackward() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            val start = CountDownLatch(1)
            val high = executor.submit<PrivateUpdateVerifier.Check> {
                start.await()
                check(verifier(), payload(version = "603"))
            }
            val low = executor.submit {
                start.await()
                try {
                    check(verifier())
                } catch (_: PrivateUpdateVerificationException) {
                    // The lower release may have lost the race.
                }
            }
            start.countDown()
            high.get()
            low.get()
            assertEquals("603 $APK_SHA256\n", stateFile().readText())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun rejectsTruncatedOversizedOrAlteredBytesBeforeArchiveInspection() {
        val verifier = verifier(archive = { error("Unverified APK reached archive inspection") })
        val manifest = available(verifier)
        for (bad in listOf("", APK_FIXTURE.dropLast(1), "${APK_FIXTURE}x", "x" + APK_FIXTURE.drop(1))) {
            rejects { verifier.verifyApk(apkFile(bad), manifest) }
        }
    }

    @Test
    fun rejectsMissingDirectoryAndSymbolicLinkApkPaths() {
        val verifier = verifier()
        val manifest = available(verifier)
        val target = apkFile()
        val link = File(appPrivateDirectory(), "link.apk")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        for (file in listOf(File(temporaryFolder.root, "missing.apk"), temporaryFolder.root, link)) {
            rejects { verifier.verifyApk(file, manifest) }
        }
    }

    @Test
    fun rejectsFilesOutsideAppPrivateStorage() {
        val verifier = verifier()
        val manifest = available(verifier)
        val shared = temporaryFolder.newFile("shared.apk").apply { writeText(APK_FIXTURE) }
        val redirectedParent = File(appPrivateDirectory(), "shared-directory")
        Files.createSymbolicLink(redirectedParent.toPath(), temporaryFolder.root.toPath())
        try {
            rejects { verifier.verifyApk(shared, manifest) }
            rejects { verifier.verifyApk(File(redirectedParent, shared.name), manifest) }
        } finally {
            Files.delete(redirectedParent.toPath())
        }
    }

    @Test
    fun rejectsUnparseableArchiveAndWrongPackageVersionOrSdk() {
        val file = apkFile()
        for (archive in listOf(
            null,
            expectedArchive.copy(packageName = "com.bydmate.other"),
            expectedArchive.copy(versionCode = Int.MAX_VALUE.toLong() + 603),
            expectedArchive.copy(versionCode = 603),
            expectedArchive.copy(versionName = "6.3"),
            expectedArchive.copy(minSdk = 30),
            expectedArchive.copy(hasSplits = true),
        )) {
            val verifier = verifier(archive = { archive })
            rejects { verifier.verifyApk(file, available(verifier)) }
        }
    }

    @Test
    fun requiresTheExactNonEmptyCurrentSignerSet() {
        val file = apkFile()
        for ((local, remote) in listOf(
            setOf(signer) to setOf(otherSigner),
            setOf(signer) to setOf(signer, otherSigner),
            setOf(signer, otherSigner) to setOf(signer),
            emptySet<String>() to emptySet(),
            setOf(signer) to emptySet(),
            setOf("malformed") to setOf("malformed"),
        )) {
            val verifier = verifier(
                installed = { installedApp.copy(signerSha256 = local) },
                archive = { expectedArchive.copy(signerSha256 = remote) },
            )
            rejects { verifier.verifyApk(file, available(verifier)) }
        }
        val verifier = verifier(
            installed = { installedApp.copy(signerSha256 = linkedSetOf(signer, otherSigner)) },
            archive = { expectedArchive.copy(signerSha256 = linkedSetOf(otherSigner, signer)) },
        )
        assertEquals(setOf(signer, otherSigner), verifier.verifyApk(file, available(verifier)).signerSha256)
    }

    @Test
    fun rechecksExpiryInstalledVersionAndHighestReleaseBeforeReturningApk() {
        var now = TEST_NOW_MS
        var installed = installedApp
        val verifier = verifier(installed = { installed }, nowMs = { now })
        val manifest = available(verifier)
        val file = apkFile()

        now = manifest.expiresAtMs
        rejects { verifier.verifyApk(file, manifest) }
        now = TEST_NOW_MS
        installed = expectedArchive
        rejects { verifier.verifyApk(file, manifest) }
        installed = installedApp
        available(verifier, payload(version = "603"))
        rejects { verifier.verifyApk(file, manifest) }
    }

    @Test
    fun aManifestMustHaveBeenAcceptedByThisInstallBeforeApkVerification() {
        val manifest = PrivateUpdateTestData.verifier(key).verify(signedEnvelope().inputStream())
        val verifier = verifier()
        rejects { verifier.verifyApk(apkFile(), manifest) }
    }

    @Test
    fun aManifestVerifiedByAnotherPinCannotAuthorizeTheSameDigest() {
        val verifier = verifier()
        available(verifier)
        val otherKey = testKey("secp256r1")
        val alternate = PrivateUpdateTestData.verifier(otherKey).verify(
            signedEnvelope(payload().toByteArray(), otherKey).inputStream(),
        )
        rejects { verifier.verifyApk(apkFile(), alternate) }
    }

    @Test
    fun supportsCancellationAndRetryOfIdenticalBytes() {
        val verifier = verifier()
        val manifest = available(verifier)
        val file = apkFile()
        assertThrows(CancellationException::class.java) {
            verifier.verifyApk(file, manifest) { throw CancellationException() }
        }
        assertTrue(file.isFile)
        assertEquals(file.canonicalFile, verifier.verifyApk(file, available(verifier)).file)
    }

    private fun appPrivateDirectory() = File(temporaryFolder.root, "private").apply { mkdirs() }

    private fun stateFile() = File(appPrivateDirectory(), "highest-release")

    private fun verifier(
        installed: () -> PrivateUpdateVerifier.PackageIdentity = { installedApp },
        archive: (File) -> PrivateUpdateVerifier.PackageIdentity? = { expectedArchive },
        supportedAbis: Set<String> = setOf("arm64-v8a"),
        nowMs: () -> Long = { TEST_NOW_MS },
    ) = PrivateUpdateVerifier(
        manifestVerifier = PrivateUpdateManifest.Verifier(key.public.encoded, nowMs),
        storage = PrivateUpdateVerifier.Storage(appPrivateDirectory(), stateFile()),
        device = PrivateUpdateVerifier.Device(29, supportedAbis),
        readInstalledPackage = installed,
        readArchive = archive,
        nowMs = nowMs,
    )

    private fun packageIdentity(versionCode: Long) = PrivateUpdateVerifier.PackageIdentity(
        packageName = "com.bydmate.app",
        versionCode = versionCode,
        versionName = if (versionCode == 602L) "6.2" else "6.1",
        minSdk = 29,
        signerSha256 = setOf(signer),
        hasSplits = false,
    )

    private fun apkFile(bytes: String = APK_FIXTURE) = File(appPrivateDirectory(), "staged.apk").apply { writeText(bytes) }

    private fun available(verifier: PrivateUpdateVerifier, json: String = payload()): PrivateUpdateManifest =
        (check(verifier, json) as PrivateUpdateVerifier.Check.Available).manifest

    private fun check(verifier: PrivateUpdateVerifier, json: String = payload()) =
        verifier.checkManifest(signedEnvelope(json).inputStream())

    private fun rejects(action: () -> Unit) {
        assertThrows(PrivateUpdateVerificationException::class.java, action)
    }
}
