package com.bydmate.app.service

import android.content.Context
import android.content.SharedPreferences

import com.bydmate.app.service.PrivateUpdateTestData.key
import com.bydmate.app.service.PrivateUpdateTestData.payload
import com.bydmate.app.service.PrivateUpdateTestData.signedEnvelope
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.remote.DiParsData
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PrivateUpdateFlowTest {
    @get:Rule val folder = TemporaryFolder()
    private val signer = "ab".repeat(32)
    private val archive = PrivateUpdateVerifier.PackageIdentity(
        PrivateUpdateManifest.PACKAGE_NAME, 602, "6.2", 29, setOf(signer), false,
    )
    private var installed = archive.copy(versionCode = 601, versionName = "6.1")
    private var motion = UpdateMotion.Unknown
    private var allowed = false
    private val urls = mutableListOf<String>()
    private val opened = mutableListOf<File>()
    private var permissionRequests = 0
    private var unavailable = false
    private var beforeArchiveRead: () -> Unit = {}
    private var afterWrite: suspend () -> Unit = {}
    private val envelope by lazy { signedEnvelope(payload(notes = "Release details")) }
    private val directory by lazy { folder.newFolder("private") }

    @Test fun privateRoutingFailsClosed() {
        assertEquals(UpdateRoute.Upstream, updateRoute("upstream", ""))
        assertEquals(UpdateRoute.Disabled, updateRoute("upstream", "invalid"))
        assertEquals(UpdateRoute.Disabled, updateRoute("bydmate-mini", ""))
        assertEquals(UpdateRoute.Disabled, updateRoute("some-other-channel", ""))
        val pin = java.util.Base64.getEncoder().encodeToString(key.public.encoded)
        assertEquals(UpdateRoute.Private, updateRoute(PrivateUpdateManifest.CHANNEL, pin))
        assertEquals(UpdateRoute.Disabled, updateRoute("upstream", pin))
        assertEquals(UpdateRoute.Disabled, updateRoute(PrivateUpdateManifest.CHANNEL, "aW52YWxpZA=="))
    }

    @Test fun simultaneousAutomaticAndManualCheckShareTheInFlightResult() = runTest {
        scheduler = testScheduler
        val gate = CompletableDeferred<Unit>()
        afterWrite = { gate.await() }
        val flow = flow()
        val check = async { flow.check(manual = false) }
        runCurrent()
        flow.check(manual = true)
        assertTrue(flow.visible.value)
        assertEquals(listOf(PrivateUpdateManifest.MANIFEST_URL), urls)
        gate.complete(Unit)
        check.await()
        val offer = flow.state.value as PrivateUpdateState.Available
        assertEquals("6.2", offer.manifest.versionName)
        assertEquals(APK_FIXTURE.length.toLong(), offer.manifest.apkBytes)
        assertEquals("Release details", offer.manifest.releaseNotes)
        assertEquals(1, urls.size)
        assertTrue(opened.isEmpty())
    }

    @Test fun automaticDiscoveryDoesNotPromptAndUnreachableCheckCanRetry() = runTest {
        scheduler = testScheduler
        val flow = flow()
        unavailable = true
        flow.check(manual = false)
        assertFalse(flow.visible.value)
        assertEquals(PrivateUpdateState.Unreachable, flow.state.value)
        unavailable = false
        flow.check(manual = true)
        assertTrue(flow.visible.value)
        assertTrue(flow.state.value is PrivateUpdateState.Available)
    }

    @Test fun manualCheckRefreshesAnAlreadyOfferedManifest() = runTest {
        scheduler = testScheduler
        val flow = flow()
        flow.check(manual = false)
        assertTrue(flow.state.value is PrivateUpdateState.Available)
        unavailable = true
        assertTrue(flow.check(manual = true))
        assertEquals(PrivateUpdateState.Unreachable, flow.state.value)
        assertEquals(2, urls.size)
    }

    @Test fun cancelRemovesPartialAndAllowsRetryWithoutInstallerHandoff() = runTest {
        scheduler = testScheduler
        val flow = flow()
        flow.check(manual = true)
        val gate = CompletableDeferred<Unit>()
        afterWrite = { gate.await() }
        val download = async { flow.download() }
        runCurrent()
        assertTrue(flow.state.value is PrivateUpdateState.Downloading)
        assertTrue(File(directory, "download.part.apk").exists())
        download.cancelAndJoin()
        assertFalse(File(directory, "download.part.apk").exists())
        assertTrue(flow.state.value is PrivateUpdateState.Available)
        afterWrite = {}
        flow.download()
        assertTrue(flow.state.value is PrivateUpdateState.Ready)
        assertTrue(opened.isEmpty())
        assertEquals(PrivateUpdateManifest.ORIGIN + "/apk/$APK_SHA256.apk", urls.last())
    }

    @Test fun permissionReturnWhileMovingCannotStartInstaller() = runTest {
        scheduler = testScheduler
        val flow = flow()
        flow.check(manual = true)
        flow.download()
        flow.install()
        assertEquals(PrivateUpdateState.ConfirmParked, flow.state.value)
        assertEquals(0, permissionRequests)
        flow.install(confirmedParked = true)
        assertEquals(PrivateUpdateState.PermissionRequired, flow.state.value)
        flow.openPermissionSettings()
        assertEquals(1, permissionRequests)
        motion = UpdateMotion.Driving
        allowed = true
        flow.reconcile()
        flow.install(confirmedParked = true)
        assertTrue(opened.isEmpty())
        motion = UpdateMotion.Unknown
        flow.install()
        assertEquals(PrivateUpdateState.ConfirmParked, flow.state.value)
    }

    @Test fun onlyActualInstalledVersionAndSignerConfirmInstallerSuccessAcrossRestart() = runTest {
        scheduler = testScheduler
        allowed = true
        val flow = flow()
        flow.check(manual = true)
        flow.download()
        flow.install()
        flow.install(confirmedParked = true)
        assertEquals(PrivateUpdateState.WaitingForInstaller, flow.state.value)
        assertEquals(File(directory, "verified/$APK_SHA256.apk").canonicalFile, opened.single())
        val restarted = flow()
        restarted.reconcile()
        assertTrue((restarted.state.value as PrivateUpdateState.Ready).installNotCompleted)
        assertEquals(1, opened.size)
        installed = archive
        val updated = flow()
        updated.reconcile()
        assertEquals(PrivateUpdateState.Installed("6.2"), updated.state.value)
        assertFalse(File(directory, "pending").exists())
        assertFalse(opened.single().exists())
    }

    @Test fun matchingVersionWithWrongInstalledSignerFailsVerification() = runTest {
        scheduler = testScheduler
        allowed = true
        val flow = flow()
        flow.check(manual = true)
        flow.download()
        flow.install()
        flow.install(confirmedParked = true)
        installed = archive.copy(signerSha256 = setOf("cd".repeat(32)))
        val restarted = flow()
        restarted.reconcile()
        assertEquals(PrivateUpdateState.VerificationFailed, restarted.state.value)
        assertFalse(opened.single().exists())
    }

    @Test fun movementDuringFinalApkVerificationBlocksTheInstaller() = runTest {
        scheduler = testScheduler
        allowed = true
        val flow = flow()
        flow.check(manual = true)
        flow.download()
        flow.install()
        beforeArchiveRead = { motion = UpdateMotion.Driving }
        flow.install(confirmedParked = true)
        assertTrue(opened.isEmpty())
        assertTrue(flow.state.value is PrivateUpdateState.Ready)
        assertFalse(File(directory, "pending").exists())
        val restarted = flow()
        restarted.reconcile()
        assertFalse((restarted.state.value as PrivateUpdateState.Ready).installNotCompleted)
    }

    @Test fun automaticDiscoveryNeverDownloadsWithoutUserAction() = runTest {
        scheduler = testScheduler
        val flow = flow()
        flow.check(manual = false)
        flow.download()
        assertEquals(listOf(PrivateUpdateManifest.MANIFEST_URL), urls)
        flow.check(manual = true)
        motion = UpdateMotion.Driving
        flow.download()
        assertEquals(List(2) { PrivateUpdateManifest.MANIFEST_URL }, urls)
        assertTrue(opened.isEmpty())
    }

    @Test fun interruptedProcessDiscardsPartialButRecoversVerifiedFile() = runTest {
        scheduler = testScheduler
        val flow = flow()
        flow.check(manual = true)
        flow.download()
        val partial = File(directory, "download.part.apk").apply { writeText("interrupted") }
        val restarted = flow()
        restarted.reconcile()
        assertFalse(partial.exists())
        assertEquals("6.2", (restarted.state.value as PrivateUpdateState.Ready).manifest.versionName)
        assertTrue(opened.isEmpty())
    }

    @Test fun onlyFreshMotionOrAnActiveTripBlocksParkingConfirmation() {
        fun sample(speed: Int, gear: Int) = TimedSnapshot(
            mockk<DiParsData> {
                every { this@mockk.speed } returns speed
                every { this@mockk.gear } returns gear
            },
            measuredAtElapsedMs = 1_000,
        )
        assertEquals(UpdateMotion.Driving, updateMotion(true, false, 9_000, null))
        assertEquals(UpdateMotion.Driving, updateMotion(false, true, 5_000, sample(1, 1)))
        assertEquals(UpdateMotion.Driving, updateMotion(false, true, 5_000, sample(0, 4)))
        assertEquals(UpdateMotion.Unknown, updateMotion(false, true, 5_000, sample(0, 1)))
        assertEquals(UpdateMotion.Unknown, updateMotion(false, true, 9_000, sample(1, 4)))
        assertEquals(UpdateMotion.Unknown, updateMotion(false, false, 5_000, sample(1, 4)))
    }

    @Test fun transportRejectsRedirectsAndOversizedManifestWithoutFollowingRedirect() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/another"))
            server.enqueue(MockResponse().setBody("x".repeat(PrivateUpdateManifest.MAX_ENVELOPE_BYTES + 1)))
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                assertEquals(PrivateUpdateManifest.MANIFEST_URL, chain.request().url.toString())
                chain.proceed(chain.request().newBuilder().url(server.url("/manifest.json")).build())
            }.build()
            val transport = PrivateUpdateHttpTransport(client)
            repeat(2) {
                try {
                    transport.manifest()
                    fail("Expected an invalid HTTP response")
                } catch (_: PrivateUpdateVerificationException) {
                    assertEquals(it + 1, server.requestCount)
                }
            }
        }
    }

    @Test fun automaticChecksRetryTwiceThenBackOffAcrossForegrounds() = runTest {
        scheduler = testScheduler
        val prefs = mockk<SharedPreferences>()
        val editor = mockk<SharedPreferences.Editor>()
        var nextCheck = 0L
        var failedAttempts = 0
        every { prefs.getBoolean(any(), any()) } returns true
        every { prefs.getLong("next_check", 0) } answers { nextCheck }
        every { prefs.getInt("failed_attempts", 0) } answers { failedAttempts }
        every { prefs.edit() } returns editor
        every { editor.putLong("next_check", any()) } answers { nextCheck = secondArg(); editor }
        every { editor.putInt("failed_attempts", any()) } answers { failedAttempts = secondArg(); editor }
        every { editor.apply() } returns Unit
        val context = mockk<Context> {
            every { getSharedPreferences(any(), Context.MODE_PRIVATE) } returns prefs
        }
        unavailable = true
        val flow = flow()
        val now = { TEST_NOW_MS + testScheduler.currentTime }
        flow.runAutomaticChecks(context, now)
        assertEquals(3, urls.size)
        assertEquals(150_000L, testScheduler.currentTime)
        assertEquals(now() + 6 * 60 * 60 * 1_000L, nextCheck)
        flow.runAutomaticChecks(context, now)
        assertEquals(3, urls.size)
        assertFalse(flow.visible.value)
    }

    private fun flow() = PrivateUpdateFlow(
        verifier = PrivateUpdateVerifier(
            PrivateUpdateTestData.verifier(key),
            PrivateUpdateVerifier.Storage(directory, File(directory, "highest")),
            PrivateUpdateVerifier.Device(29, setOf("arm64-v8a")),
            { installed }, { beforeArchiveRead(); archive }, { TEST_NOW_MS },
        ),
        directory = directory,
        io = StandardTestDispatcher(scheduler),
        transport = object : PrivateUpdateTransport {
            override suspend fun manifest(): ByteArray {
                urls += PrivateUpdateManifest.MANIFEST_URL
                if (unavailable) throw IOException("unreachable")
                afterWrite()
                return envelope
            }

            override suspend fun download(manifest: PrivateUpdateManifest, file: File, progress: (Int) -> Unit) {
                urls += manifest.apkUrl
                file.writeText(APK_FIXTURE)
                progress(80)
                afterWrite()
            }
        },
        motion = { motion },
        installer = PrivateUpdateInstallActions(
            canInstall = { allowed },
            launchPermissionSettings = { permissionRequests++ },
            launch = { apk, stillSafe -> stillSafe().also { if (it) opened += apk.file } },
        ),
    )

    private lateinit var scheduler: TestCoroutineScheduler
}
