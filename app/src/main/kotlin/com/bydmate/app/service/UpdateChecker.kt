package com.bydmate.app.service

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.FileProvider
import com.bydmate.app.BuildConfig
import com.bydmate.app.R
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.domain.tracker.TripState
import com.bydmate.app.domain.tracker.TripTracker
import com.bydmate.app.util.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private class UpdateCheckException(message: String) : IOException(message)

@Singleton
class UpdateChecker @Inject constructor(
    private val httpClient: OkHttpClient,
    private val appStrings: AppStrings,
    private val tripTracker: TripTracker? = null,
) {
    internal val route = updateRoute(BuildConfig.UPDATE_CHANNEL, BuildConfig.UPDATE_PUBLIC_KEY)
    private var flow: PrivateUpdateFlow? = null
    private val _autoCheckChanged = MutableStateFlow(0)
    internal val autoCheckChanged = _autoCheckChanged.asStateFlow()

    internal fun setAutomaticChecks(context: Context, enabled: Boolean) {
        setAutoCheckEnabled(context, enabled)
        _autoCheckChanged.value++
    }

    @Synchronized
    internal fun privateFlow(context: Context): PrivateUpdateFlow? {
        if (route != UpdateRoute.Private) return null
        flow?.let { return it }
        val app = context.applicationContext
        val verifier = PrivateUpdateVerifier.forAndroid(app, checkNotNull(decodeUpdatePin(BuildConfig.UPDATE_PUBLIC_KEY)))
        return PrivateUpdateFlow(
            verifier = verifier,
            directory = File(app.filesDir, "private-updates"),
            io = Dispatchers.IO,
            transport = PrivateUpdateHttpTransport(httpClient),
            motion = {
                updateMotion(
                    activeTrip = tripTracker?.state?.value == TripState.DRIVING,
                    connected = TrackingService.isRunning.value && TrackingService.vehicleDataConnected.value,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    sample = TrackingService.lastSample,
                )
            },
            installer = PrivateUpdateInstallActions(
                canInstall = { app.packageManager.canRequestPackageInstalls() },
                launchPermissionSettings = {
                    app.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", app.packageName, null))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                },
                launch = { apk, mayLaunch ->
                    val intent = privateInstallerIntent(app, apk)
                    if (!mayLaunch()) {
                        false
                    } else {
                        app.startActivity(intent)
                        true
                    }
                },
            ),
        ).also { flow = it }
    }

    companion object {
        private const val GITHUB_API = "https://api.github.com/repos/AndyShaman/BYDMate/releases/latest"
        private const val PREFS_NAME = "update_prefs"
        private const val KEY_LAST_CHECK = "last_check"
        private const val KEY_AUTO_CHECK = "auto_check_enabled"
        private const val KEY_PRIVATE_AUTO_CHECK = "private_auto_check_enabled"
        private const val KEY_LAST_SEEN_VERSION = "last_seen_version"
        private const val CHECK_INTERVAL_MS = 10 * 60 * 1000L // 10 minutes (protects only against repeated launches within one session)

        fun isAutoCheckEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(autoCheckKey(), BuildConfig.UPDATE_CHANNEL == "upstream")

        fun setAutoCheckEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(autoCheckKey(), enabled).apply()
        }

        private fun autoCheckKey() =
            if (BuildConfig.UPDATE_CHANNEL == "upstream") KEY_AUTO_CHECK else KEY_PRIVATE_AUTO_CHECK

        fun getLastSeenVersion(context: Context): String? =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_SEEN_VERSION, null)

        fun setLastSeenVersion(context: Context, version: String) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_LAST_SEEN_VERSION, version).apply()
        }
    }

    data class UpdateInfo(
        val version: String,
        val downloadUrl: String,
        val releaseNotes: String
    )

    suspend fun checkForUpdate(context: Context, forceCheck: Boolean = false): UpdateInfo? = withContext(Dispatchers.IO) {
        if (route != UpdateRoute.Upstream) return@withContext null
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastCheck = prefs.getLong(KEY_LAST_CHECK, 0)
        val now = System.currentTimeMillis()

        if (!forceCheck && now - lastCheck < CHECK_INTERVAL_MS) return@withContext null

        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()

        val request = Request.Builder()
            .url(GITHUB_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "BYDMate-UpdateCheck")
            .build()
        val body = httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("GitHub API: HTTP ${response.code}")
            }
            response.body?.string() ?: throw UpdateCheckException("Pusta odpowiedź z GitHub")
        }

        val json = JSONObject(body)
        val tagName = json.optString("tag_name", "").removePrefix("v")
        val currentVersion = getAppVersion(context)

        if (tagName.isEmpty()) throw UpdateCheckException("Brak tag_name w odpowiedzi GitHub")
        if (!isNewer(tagName, currentVersion)) {
            return@withContext null // genuinely up to date
        }

        val assets = json.optJSONArray("assets")
            ?: throw UpdateCheckException("Brak assets w wydaniu $tagName")
        var apkUrl: String? = null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val name = asset.optString("name", "")
            if (name.endsWith(".apk")) {
                apkUrl = asset.optString("browser_download_url")
                break
            }
        }

        if (apkUrl == null) throw UpdateCheckException("Brak APK w wydaniu $tagName")

        UpdateInfo(
            version = tagName,
            downloadUrl = apkUrl,
            releaseNotes = json.optString("body", "")
        )
    }

    /**
     * Download APK and report progress via [onProgress] callback.
     * Calls [onProgress] with status strings like "Pobieranie: 45%".
     * When done, triggers the install dialog.
     */
    suspend fun downloadAndInstall(
        context: Context,
        update: UpdateInfo,
        onProgress: (String) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        check(route == UpdateRoute.Upstream) { "Upstream updates are disabled for this build" }
        val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

        // Delete old file if exists
        val destFile = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "BYDMate-${update.version}.apk"
        )
        if (destFile.exists()) destFile.delete()

        val request = DownloadManager.Request(Uri.parse(update.downloadUrl))
            .setTitle("BYDMate ${update.version}")
            .setDescription(appStrings.get(R.string.update_download_notification_description))
            .setDestinationInExternalPublicDir(
                Environment.DIRECTORY_DOWNLOADS,
                "BYDMate-${update.version}.apk"
            )
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)

        val downloadId = downloadManager.enqueue(request)
        onProgress(appStrings.get(R.string.update_downloading_start))

        // Poll download progress
        var finished = false
        while (!finished) {
            val query = DownloadManager.Query().setFilterById(downloadId)
            // .use{} closes the cursor on every path — the old code only closed it inside the
            // moveToFirst() block, leaking one cursor per poll when the row was momentarily absent.
            val rowPresent = downloadManager.query(query)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val status = cursor.getInt(
                    cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                )
                when (status) {
                    DownloadManager.STATUS_RUNNING -> {
                        val total = cursor.getLong(
                            cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                        )
                        val downloaded = cursor.getLong(
                            cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                        )
                        if (total > 0) {
                            val pct = (downloaded * 100 / total).toInt()
                            onProgress(appStrings.get(R.string.update_downloading_progress, pct))
                        }
                    }
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        finished = true
                        onProgress(appStrings.get(R.string.update_downloading_done))
                    }
                    DownloadManager.STATUS_FAILED -> {
                        finished = true
                        val reason = cursor.getInt(
                            cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
                        )
                        throw Exception(appStrings.get(R.string.update_download_error, reason))
                    }
                    DownloadManager.STATUS_PAUSED -> {
                        onProgress(appStrings.get(R.string.update_downloading_paused))
                    }
                }
                true
            } ?: false
            // Download row vanished (query null or cleared by the user): stop instead of spinning
            // forever every 500 ms with no row that could ever flip `finished`.
            if (!rowPresent) {
                throw Exception(appStrings.get(R.string.update_download_error, -1))
            }
            if (!finished) {
                kotlinx.coroutines.delay(500)
            }
        }

        // Trigger install
        withContext(Dispatchers.Main) {
            installApk(context, update.version)
        }
    }

    private fun installApk(context: Context, version: String) {
        val file = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "BYDMate-$version.apk"
        )
        if (file.exists()) installFile(context, file)
    }

    private fun installFile(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    private fun getAppVersion(context: Context): String {
        return try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
        } catch (e: Exception) {
            "0.0.0"
        }
    }

    private fun isNewer(remote: String, local: String): Boolean {
        val r = remote.split(".").mapNotNull { it.toIntOrNull() }
        val l = local.split(".").mapNotNull { it.toIntOrNull() }
        for (i in 0 until maxOf(r.size, l.size)) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv > lv) return true
            if (rv < lv) return false
        }
        return false
    }
}

@Suppress("DEPRECATION") // Use the system's user-confirmed content-URI install flow on API 29.
private fun privateInstallerIntent(context: Context, apk: PrivateUpdateVerifier.VerifiedApk): Intent {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk.file)
    val intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
        .setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val installer = context.packageManager.queryIntentActivities(
        intent, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY,
    ).firstOrNull()?.activityInfo ?: throw ActivityNotFoundException("No system package installer")
    return intent.setComponent(ComponentName(installer.packageName, installer.name))
}

internal enum class UpdateRoute { Upstream, Private, Disabled }

internal fun updateRoute(channel: String, publicKey: String): UpdateRoute = when {
    channel == "upstream" && publicKey.isEmpty() -> UpdateRoute.Upstream
    channel == PrivateUpdateManifest.CHANNEL && decodeUpdatePin(publicKey) != null -> UpdateRoute.Private
    else -> UpdateRoute.Disabled
}

private fun decodeUpdatePin(publicKey: String): ByteArray? {
    if (publicKey.length !in 1..256) return null
    return try {
        val decoded = Base64.getDecoder().decode(publicKey)
        PrivateUpdateManifest.Verifier(decoded)
        decoded
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: PrivateUpdateVerificationException) {
        null
    }
}

internal enum class UpdateMotion { Driving, Unknown }

internal fun updateMotion(
    activeTrip: Boolean,
    connected: Boolean,
    nowElapsedMs: Long,
    sample: TimedSnapshot?,
): UpdateMotion {
    if (activeTrip) return UpdateMotion.Driving
    val fresh = sample?.takeIf { connected && nowElapsedMs - it.measuredAtElapsedMs in 0..5_000 }
    val data = fresh?.data
    if ((data?.speed ?: 0) > 0 || (data?.gear ?: 0) in 2..4) return UpdateMotion.Driving
    // No validated Park signal on all supported head units. A stationary sample is not proof of Park.
    return UpdateMotion.Unknown
}

internal sealed interface PrivateUpdateState {
    data object Idle : PrivateUpdateState
    data object Checking : PrivateUpdateState
    data object UpToDate : PrivateUpdateState
    data object Unreachable : PrivateUpdateState
    data object VerificationFailed : PrivateUpdateState
    data object TransferFailed : PrivateUpdateState
    data object ConfirmParked : PrivateUpdateState
    data object PermissionRequired : PrivateUpdateState
    data object PreparingInstaller : PrivateUpdateState
    data object WaitingForInstaller : PrivateUpdateState
    data object InstallerUnavailable : PrivateUpdateState
    data class Installed(val versionName: String) : PrivateUpdateState
    data class Available(val manifest: PrivateUpdateManifest) : PrivateUpdateState
    data class Downloading(val versionName: String, val percent: Int) : PrivateUpdateState
    data class Ready(val manifest: PrivateUpdateManifest, val installNotCompleted: Boolean = false) : PrivateUpdateState
}

internal interface PrivateUpdateTransport {
    suspend fun manifest(): ByteArray
    suspend fun download(manifest: PrivateUpdateManifest, file: File, progress: (Int) -> Unit)
}

internal class PrivateUpdateInstallActions(
    val canInstall: () -> Boolean,
    val launchPermissionSettings: () -> Unit,
    val launch: (PrivateUpdateVerifier.VerifiedApk, stillSafe: () -> Boolean) -> Boolean,
)

internal class PrivateUpdateFlow(
    private val verifier: PrivateUpdateVerifier,
    directory: File,
    private val io: CoroutineDispatcher,
    private val transport: PrivateUpdateTransport,
    private val motion: () -> UpdateMotion,
    private val installer: PrivateUpdateInstallActions,
) {
    private val operations = Mutex()
    private val store = PrivateUpdateStorage(directory)
    private val _state = MutableStateFlow<PrivateUpdateState>(PrivateUpdateState.Idle)
    val state = _state.asStateFlow()
    private val _visible = MutableStateFlow(false)
    val visible = _visible.asStateFlow()
    private var candidate: PrivateRelease? = null
    private var staged: PrivateUpdateManifest? = null
    private var installerReturned = false

    suspend fun check(manual: Boolean): Boolean {
        if (manual) _visible.value = true
        if (!operations.tryLock()) return false
        try {
            val previous = state.value
            // Keep a download already verified for installation.
            if (staged != null || previous is PrivateUpdateState.Installed) return false

            _state.value = PrivateUpdateState.Checking
            try {
                val release = withContext(io) {
                    val envelope = transport.manifest()
                    verifier.verifyRelease(envelope)
                }
                candidate = release
                _state.value = release?.let { PrivateUpdateState.Available(it.manifest) }
                    ?: PrivateUpdateState.UpToDate
            } catch (e: CancellationException) {
                _state.value = previous
                throw e
            } catch (_: PrivateUpdateVerificationException) {
                candidate = null
                _state.value = PrivateUpdateState.VerificationFailed
            } catch (_: IOException) {
                if (!currentCoroutineContext().isActive) _state.value = previous
                currentCoroutineContext().ensureActive()
                candidate = null
                _state.value = PrivateUpdateState.Unreachable
            }
            return true
        } finally {
            operations.unlock()
        }
    }

    fun dismiss() {
        _visible.value = false
        invalidateParkedConfirmation()
        if (state.value is PrivateUpdateState.Installed) _state.value = PrivateUpdateState.UpToDate
    }

    fun invalidateParkedConfirmation() {
        if (state.value == PrivateUpdateState.ConfirmParked) _state.value = readyState
    }

    suspend fun download() = operations.exclusive {
        val release = candidate ?: return@exclusive
        if (!mayLaunch { true }) return@exclusive
        if (state.value !is PrivateUpdateState.Available && state.value != PrivateUpdateState.TransferFailed) {
            return@exclusive
        }

        val manifest = release.manifest
        _state.value = PrivateUpdateState.Downloading(manifest.versionName, 0)
        try {
            withContext(io) {
                val job = currentCoroutineContext()
                try {
                    verifyUpdate(verifier.verifyRelease(release.envelope) != null) { "The offered build is already installed" }
                    store.prepare()
                    transport.download(manifest, store.partial) { percent ->
                        _state.value = PrivateUpdateState.Downloading(manifest.versionName, percent)
                    }
                    verifier.verifyApk(store.partial, manifest, job::ensureActive)
                    job.ensureActive()
                    store.promote(release)
                } finally {
                    store.partial.delete()
                }
            }
            staged = manifest
            _state.value = readyState
        } catch (e: CancellationException) {
            _state.value = PrivateUpdateState.Available(manifest)
            throw e
        } catch (_: PrivateUpdateVerificationException) {
            candidate = null
            _state.value = PrivateUpdateState.VerificationFailed
        } catch (_: IOException) {
            if (!currentCoroutineContext().isActive) _state.value = PrivateUpdateState.Available(manifest)
            currentCoroutineContext().ensureActive()
            _state.value = PrivateUpdateState.TransferFailed
        }
    }

    /** A foreground transition may follow an installer dismissal, a permission change, or a process restart. */
    suspend fun reconcile() = operations.withLock {
        try {
            val restored = withContext(io) { store.restore(verifier) }
            when (restored) {
                is RestoredInstall.Installed -> {
                    staged = null
                    candidate = null
                    _state.value = PrivateUpdateState.Installed(restored.versionName)
                }
                is RestoredInstall.Staged -> {
                    staged = restored.manifest
                    installerReturned = restored.pending
                    if (state.value == PrivateUpdateState.PermissionRequired && !installer.canInstall()) return@withLock
                    _state.value = readyState
                }
                RestoredInstall.Empty -> Unit
            }
        } catch (_: PrivateUpdateVerificationException) {
            discardInvalid()
        } catch (_: IOException) {
            // Keep inaccessible files on disk for retry, but never offer them for installation.
            staged = null
            _state.value = PrivateUpdateState.VerificationFailed
        }
    }

    suspend fun install(confirmedParked: Boolean = false, foreground: () -> Boolean = { true }) = operations.exclusive {
        val manifest = staged ?: return@exclusive
        val current = state.value
        if (!mayLaunch(foreground)) return@exclusive
        when (current) {
            is PrivateUpdateState.Ready, PrivateUpdateState.ConfirmParked, PrivateUpdateState.InstallerUnavailable -> Unit
            else -> return@exclusive
        }
        if (!confirmedParked || current != PrivateUpdateState.ConfirmParked) {
            _state.value = PrivateUpdateState.ConfirmParked
            return@exclusive
        }
        if (!installer.canInstall()) {
            _state.value = PrivateUpdateState.PermissionRequired
            return@exclusive
        }

        prepareInstaller(manifest, foreground)
    }

    private suspend fun prepareInstaller(manifest: PrivateUpdateManifest, foreground: () -> Boolean) {
        _state.value = PrivateUpdateState.PreparingInstaller
        try {
            val verified = withContext(io) {
                val job = currentCoroutineContext()
                verifier.verifyApk(store.apk(manifest), manifest, job::ensureActive)
            }
            when {
                !installer.canInstall() -> _state.value = PrivateUpdateState.PermissionRequired
                !mayLaunch(foreground) -> _state.value = readyState
                installer.launch(verified) { mayLaunch(foreground) } -> {
                    withContext(NonCancellable + io) { store.savePending(verified) }
                    _state.value = PrivateUpdateState.WaitingForInstaller
                }
                else -> _state.value = readyState
            }
        } catch (e: CancellationException) {
            _state.value = readyState
            throw e
        } catch (_: PrivateUpdateVerificationException) {
            discardInvalid()
        } catch (_: IOException) {
            _state.value = PrivateUpdateState.InstallerUnavailable
        } catch (_: ActivityNotFoundException) {
            _state.value = PrivateUpdateState.InstallerUnavailable
        } catch (_: SecurityException) {
            _state.value = PrivateUpdateState.InstallerUnavailable
        }
    }

    suspend fun openPermissionSettings(foreground: () -> Boolean = { true }) = operations.exclusive {
        if (state.value != PrivateUpdateState.PermissionRequired || !mayLaunch(foreground)) return@exclusive
        if (installer.canInstall()) {
            _state.value = readyState
            return@exclusive
        }
        try {
            installer.launchPermissionSettings()
        } catch (_: ActivityNotFoundException) {
            _state.value = PrivateUpdateState.InstallerUnavailable
        } catch (_: SecurityException) {
            _state.value = PrivateUpdateState.InstallerUnavailable
        }
    }

    val currentMotion: UpdateMotion get() = motion()

    private fun mayLaunch(foreground: () -> Boolean) =
        _visible.value && foreground() && motion() != UpdateMotion.Driving

    private val readyState: PrivateUpdateState
        get() = staged?.let { PrivateUpdateState.Ready(it, installerReturned) } ?: state.value

    private suspend fun discardInvalid() {
        withContext(io) { store.clear() }
        candidate = null
        staged = null
        installerReturned = false
        _state.value = PrivateUpdateState.VerificationFailed
    }
}

private suspend fun Mutex.exclusive(action: suspend () -> Unit) {
    if (!tryLock()) return
    try {
        action()
    } finally {
        unlock()
    }
}


internal suspend fun PrivateUpdateFlow.runAutomaticChecks(context: Context, nowMs: () -> Long = System::currentTimeMillis) {
    val prefs = context.getSharedPreferences("private_update_checks", Context.MODE_PRIVATE)
    val interval = TimeUnit.HOURS.toMillis(6)
    val backoff = listOf(30_000L, 120_000L)
    while (UpdateChecker.isAutoCheckEnabled(context)) {
        val wait = prefs.getLong("next_check", 0) - nowMs()
        if (wait > backoff.last() && wait <= interval) return
        if (wait in 1..backoff.last()) delay(wait)
        if (!UpdateChecker.isAutoCheckEnabled(context)) return
        val attempts = prefs.getInt("failed_attempts", 0).coerceIn(0, backoff.size)
        // A pause can cancel the request. Keep a short cooldown even in that case.
        prefs.edit().putLong("next_check", nowMs() + backoff.first()).apply()
        if (!check(manual = false)) return
        val retry = state.value == PrivateUpdateState.Unreachable && attempts < backoff.size
        val next = if (retry) backoff[attempts] else interval
        prefs.edit()
            .putLong("next_check", nowMs() + next)
            .putInt("failed_attempts", if (retry) attempts + 1 else 0)
            .apply()
        if (!retry) return
    }
}

private fun PrivateUpdateVerifier.verifyRelease(envelope: ByteArray): PrivateRelease? =
    when (val check = checkManifest(envelope.inputStream())) {
        is PrivateUpdateVerifier.Check.Available -> PrivateRelease(check.manifest, envelope)
        PrivateUpdateVerifier.Check.UpToDate -> null
    }


private sealed interface RestoredInstall {
    data object Empty : RestoredInstall
    data class Staged(val manifest: PrivateUpdateManifest, val pending: Boolean) : RestoredInstall
    data class Installed(val versionName: String) : RestoredInstall
}

private data class PrivateRelease(val manifest: PrivateUpdateManifest, val envelope: ByteArray)

private data class PendingInstall(val versionCode: Long, val digest: String, val signers: Set<String>) {
    companion object {
        fun from(apk: PrivateUpdateVerifier.VerifiedApk) =
            PendingInstall(apk.manifest.versionCode.toLong(), apk.manifest.sha256, apk.signerSha256)
    }
}

private class PrivateUpdateStorage(private val directory: File) {
    private val verified = File(directory, "verified")
    private val envelope = File(directory, "release.json")
    private val pending = File(directory, "pending")
    val partial = File(directory, "download.part.apk")

    suspend fun restore(verifier: PrivateUpdateVerifier): RestoredInstall {
        removeInterruptedWrites()
        val pending = readPending()
        if (pending != null) {
            val installed = verifier.installedPackage()
            if (installed.versionCode == pending.versionCode && installed.signerSha256 == pending.signers) {
                clear()
                return RestoredInstall.Installed(installed.versionName ?: installed.versionCode.toString())
            }
        }

        val envelope = readFile(envelope, PrivateUpdateManifest.MAX_ENVELOPE_BYTES)
        if (envelope == null) {
            verifyUpdate(pending == null) { "Missing staged update metadata" }
            clear()
            return RestoredInstall.Empty
        }
        val release = verifier.verifyRelease(envelope)
            ?: throw PrivateUpdateVerificationException("Staged update does not advance the installed version")
        val job = currentCoroutineContext()
        val verified = verifier.verifyApk(apk(release.manifest), release.manifest, job::ensureActive)
        verifyUpdate(pending == null || pending == PendingInstall.from(verified)) { "Pending install metadata differs" }
        return RestoredInstall.Staged(release.manifest, pending != null)
    }

    fun apk(manifest: PrivateUpdateManifest) = File(verified, "${manifest.sha256}.apk")

    fun prepare() {
        if (!verified.mkdirs() && !verified.isDirectory) throw IOException("Could not create update storage")
    }

    fun promote(release: PrivateRelease) {
        writeAtomic(envelope, release.envelope)
        Files.move(partial.toPath(), apk(release.manifest).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    fun savePending(apk: PrivateUpdateVerifier.VerifiedApk) {
        val record = PendingInstall.from(apk)
        val text = "${record.versionCode} ${record.digest} ${record.signers.sorted().joinToString(",")}"
        writeAtomic(pending, text.toByteArray(Charsets.US_ASCII))
    }

    fun readPending(): PendingInstall? {
        val fields = readFile(pending, PrivateUpdateManifest.MAX_ENVELOPE_BYTES)
            ?.toString(Charsets.US_ASCII)?.split(' ') ?: return null
        verifyUpdate(fields.size == 3) { "Invalid pending install metadata" }
        val version = fields[0].toLongOrNull()
        val digest = fields[1]
        val signers = fields[2].split(',').toSet()
        verifyUpdate(version != null && version in 1..Int.MAX_VALUE.toLong() &&
            PrivateUpdateManifest.SHA256.matches(digest) && signers.all(PrivateUpdateManifest.SHA256::matches)
        ) { "Invalid pending install identity" }
        return PendingInstall(requireNotNull(version), digest, signers)
    }

    fun removeInterruptedWrites() {
        partial.delete()
        directory.listFiles()?.filter { it.extension == "tmp" }?.forEach { it.delete() }
    }

    fun clear() {
        envelope.delete()
        pending.delete()
        verified.listFiles()?.forEach { it.delete() }
    }

    private fun readFile(file: File, limit: Int): ByteArray? = try {
        Files.newInputStream(file.toPath()).use { readBounded(it, limit) }
    } catch (_: NoSuchFileException) {
        null
    }

    private fun writeAtomic(file: File, bytes: ByteArray) {
        val tmp = File.createTempFile(file.name, ".tmp", directory)
        try {
            FileOutputStream(tmp).use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }
}

internal class PrivateUpdateHttpTransport(client: OkHttpClient) : PrivateUpdateTransport {
    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    override suspend fun manifest(): ByteArray = request(PrivateUpdateManifest.MANIFEST_URL, 15) { body ->
        readBounded(body.byteStream(), PrivateUpdateManifest.MAX_ENVELOPE_BYTES)
    }

    override suspend fun download(
        manifest: PrivateUpdateManifest,
        file: File,
        progress: (Int) -> Unit,
    ) = request(manifest.apkUrl, 20 * 60L) { body ->
        val length = body.contentLength()
        verifyUpdate(length == -1L || length == manifest.apkBytes) { "Unexpected update download length" }
        val job = currentCoroutineContext()
        file.outputStream().use { output ->
            val input = body.byteStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var received = 0L
            var lastPercent = 0
            while (true) {
                job.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                received += read
                verifyUpdate(received <= manifest.apkBytes) { "Update download exceeded the signed byte count" }
                output.write(buffer, 0, read)
                val percent = (received * 100 / manifest.apkBytes).toInt()
                if (percent != lastPercent) {
                    progress(percent)
                    lastPercent = percent
                }
            }
            verifyUpdate(received == manifest.apkBytes) { "Update download was truncated" }
            output.fd.sync()
        }
    }

    private suspend fun <T> request(
        url: String,
        timeoutSeconds: Long,
        receive: suspend (ResponseBody) -> T,
    ): T = coroutineScope {
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").build()
        val call = client.newCall(request)
        call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
        // Cancelling the calling coroutine also closes a blocked connect or read.
        val cancelCall = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            call.execute().use { response ->
                verifyUpdate(response.code !in 300..399) { "Update server sent a redirect" }
                if (!response.isSuccessful) throw IOException("Update server returned HTTP ${response.code}")
                verifyUpdate(response.header("Content-Encoding").let { it == null || it == "identity" }) {
                    "Unexpected update transfer encoding"
                }
                receive(response.body ?: throw IOException("Update server returned an empty response"))
            }
        } finally {
            cancelCall.cancel()
        }
    }
}
