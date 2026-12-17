package com.bydmate.app.data.autoservice

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.helper.canonicalComponent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/** How a `tcpip:5555` request over TLS ended before the classic port is polled. */
sealed class TcpipAttempt {
    /** The TLS session came up and the request went out; [answer] is null when adbd closed first (EOF). */
    data class Sent(val answer: String?) : TcpipAttempt()

    /** Nothing answered the ADB handshake on that port. */
    data object Unreachable : TcpipAttempt()

    /** adbd answered but refused our key during the TLS handshake. */
    data object AuthRejected : TcpipAttempt()
}

/**
 * Every platform call [AdbRestoreManager] makes, behind one interface so the manager's
 * decision logic is testable on the JVM (mDNS, TLS sockets and secure settings are not).
 */
interface AdbRestoreSystem {
    /** Is WRITE_SECURE_SETTINGS granted to us? */
    fun hasWriteSecureSettings(): Boolean

    /** Runs `pm grant … WRITE_SECURE_SETTINGS` for ourselves over the classic port; true on success. */
    suspend fun selfGrantWriteSecureSettings(): Boolean

    /** Identity of the currently connected Wi-Fi network (BSSID, else SSID), null when there is none. */
    fun wifiNetwork(): String?

    fun readAdbWifiEnabled(): Int

    /** Writes `adb_wifi_enabled`; false when the write itself was rejected. */
    fun writeAdbWifiEnabled(value: Int): Boolean

    /**
     * The TLS port adbd itself publishes in `service.adb.tls.port`, null when the property is
     * absent or not a number. Cheap, and lets us skip an mDNS discovery that costs up to 45 s.
     */
    fun tlsPortFromProperty(): Int?

    /** Finds the local `_adb-tls-connect._tcp` port, null on timeout. */
    suspend fun discoverTlsPort(timeoutMs: Long): Int?

    /** Runs `tcpip:5555` over TLS on [port]; returns the daemon's answer, null on failure. */
    suspend fun restartTcpip(port: Int): String?

    /** True when the classic port 5555 completes the ADB handshake. */
    suspend fun classicConnect(): Boolean

    suspend fun ensureHelperRunning(): Boolean

    /**
     * Is our accessibility service actually bound by the framework? The Secure setting alone can
     * list it while it is not running (it desyncs on some firmwares). False when unreadable.
     */
    fun isAccessibilityServiceBound(): Boolean

    /** Lists our accessibility service via the daemon (started first if needed); true on success. */
    suspend fun enableAccessibilityService(): Boolean

    // The members below were added after fakes that cannot change; each default keeps such a fake
    // on the path it had before them (no extra call, no extra write).

    /**
     * Lists our accessibility service in Settings.Secure from the app process itself (with
     * WRITE_SECURE_SETTINGS), so it needs neither ADB nor the daemon; true when the setting reads
     * back with it. Blocks for a short pause between its writes.
     */
    fun enableAccessibilityServiceInProcess(): Boolean = true

    /** Polls [isAccessibilityServiceBound] for up to [timeoutMs]; the binding follows an enable asynchronously. */
    suspend fun awaitAccessibilityServiceBound(timeoutMs: Long): Boolean = isAccessibilityServiceBound()

    /** Settings.Global `adb_enabled`. */
    fun readAdbEnabled(): Int = 1

    /** Writes `adb_enabled`; false when the write itself was rejected. */
    fun writeAdbEnabled(value: Int): Boolean = false

    /** Settings.Global `adb_allowed_connection_time` in ms (0 = keys never expire), -1 when unset or unreadable. */
    fun readAdbAllowedConnectionTime(): Long = 0L

    /** Writes `adb_allowed_connection_time`; false when the write itself was rejected. */
    fun writeAdbAllowedConnectionTime(valueMs: Long): Boolean = false

    /** [restartTcpip] that also says why nothing was sent: the port is silent or adbd refused our key. */
    suspend fun restartTcpipDetailed(port: Int): TcpipAttempt = TcpipAttempt.Sent(restartTcpip(port))

    /** A system property, null when absent or unreadable. */
    fun readBydAdbProp(key: String): String? = null

    /** Sets a system property; false when refused (a normal app usually is). */
    fun writeBydAdbProp(key: String, value: String): Boolean = false

    suspend fun sleep(ms: Long)

    fun nowMs(): Long

    /** Monotonic clock in ms for elapsed budgets/timeouts (immune to NTP/GPS wall-clock jumps). */
    fun monotonicMs(): Long = nowMs()

    /** Current `Settings.Global.BOOT_COUNT`, or [AdbRestorePreferences.UNKNOWN_BOOT_COUNT] when unavailable. */
    fun bootCount(): Int = AdbRestorePreferences.UNKNOWN_BOOT_COUNT

    /** Android API level of the head unit. */
    fun sdkInt(): Int
}

/** Production wiring of [AdbRestoreSystem] against the head unit. */
@Singleton
class AndroidAdbRestoreSystem @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keyStore: AdbKeyStore,
    private val adbOnDeviceClient: AdbOnDeviceClient,
    private val helperBootstrap: HelperBootstrap,
    private val helperClient: HelperClient,
) : AdbRestoreSystem {

    override fun hasWriteSecureSettings(): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    override suspend fun selfGrantWriteSecureSettings(): Boolean = runCatching {
        if (adbOnDeviceClient.connect().isFailure) return@runCatching false
        adbOnDeviceClient.grantWriteSecureSettings(context.packageName)
    }.onFailure { Log.w(TAG, "selfGrantWriteSecureSettings failed: ${it.message}") }.getOrDefault(false)

    override fun wifiNetwork(): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val hasWifi = cm.allNetworks.any { network ->
            cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        if (!hasWifi) return null
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return UNKNOWN_NETWORK
        @Suppress("DEPRECATION")
        val info = runCatching { wm.connectionInfo }.getOrNull() ?: return UNKNOWN_NETWORK
        @Suppress("DEPRECATION")
        if (info.networkId == -1 && info.bssid == null) return null
        @Suppress("DEPRECATION")
        return info.bssid ?: info.ssid ?: UNKNOWN_NETWORK
    }

    override fun readAdbWifiEnabled(): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) }
            .getOrDefault(0)

    override fun writeAdbWifiEnabled(value: Int): Boolean =
        runCatching { Settings.Global.putInt(context.contentResolver, ADB_WIFI_ENABLED, value) }
            .onFailure { Log.w(TAG, "write adb_wifi_enabled=$value failed: ${it.message}") }
            .getOrDefault(false)

    /**
     * `service.adb.tls.port` is readable from an app uid on AOSP, but nothing guarantees it on a
     * BYD build — a missing class, a denied read or a stale value all end the same way here, with
     * null, and the caller falls back to mDNS.
     */
    override fun tlsPortFromProperty(): Int? = runCatching {
        val getter = Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java)
        (getter.invoke(null, ADB_TLS_PORT_PROP) as? String)?.trim()?.toIntOrNull()
    }.onFailure { Log.d(TAG, "read $ADB_TLS_PORT_PROP failed: ${it.message}") }.getOrNull()

    override suspend fun discoverTlsPort(timeoutMs: Long): Int? =
        withTimeoutOrNull(timeoutMs) { discoverTlsPortInternal() }

    /**
     * Resolves the first `_adb-tls-connect._tcp` advertisement that belongs to THIS device.
     * Another car or phone on the same network can advertise the same service; connecting to
     * it would be both useless and wrong, so a resolved service whose address is not one of
     * our own interfaces is ignored.
     *
     * Every exit path stops the discovery exactly once ([stopped]): a restore that finds a port
     * but fails later is retried, and a discovery left registered would keep firing resolves and
     * pile up one more registration per retry until NsdManager runs out. Resolves are also run
     * one at a time — NsdManager rejects overlapping ones with FAILURE_ALREADY_ACTIVE.
     */
    private suspend fun discoverTlsPortInternal(): Int? = suspendCancellableCoroutine { cont ->
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) {
            cont.resume(null)
            return@suspendCancellableCoroutine
        }
        val stopped = AtomicBoolean(false)
        val resolving = AtomicBoolean(false)
        lateinit var discoveryListener: NsdManager.DiscoveryListener
        fun stopDiscovery() {
            if (stopped.compareAndSet(false, true)) {
                runCatching { nsd.stopServiceDiscovery(discoveryListener) }
                    .onFailure { Log.d(TAG, "mDNS stop failed: ${it.message}") }
            }
        }

        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.d(TAG, "mDNS resolve failed: $errorCode")
                resolving.set(false)
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                if (!isLocalAddress(serviceInfo.host)) {
                    Log.d(TAG, "mDNS: ignoring foreign host ${serviceInfo.host}")
                    // Not ours — let the next advertisement be resolved instead.
                    resolving.set(false)
                    return
                }
                stopDiscovery()
                cont.resumeIfActive(serviceInfo.port)
            }
        }
        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS discovery start failed: $errorCode")
                // Discovery never started, so there is nothing to stop — but mark it done so a
                // later cancellation does not stop a registration that does not exist.
                stopped.set(true)
                cont.resumeIfActive(null)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!resolving.compareAndSet(false, true)) return
                @Suppress("DEPRECATION")
                runCatching { nsd.resolveService(serviceInfo, resolveListener) }
                    .onFailure {
                        Log.d(TAG, "mDNS resolve rejected: ${it.message}")
                        resolving.set(false)
                    }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
        }
        // Covers both the caller's cancellation and the 45 s timeout above.
        cont.invokeOnCancellation { stopDiscovery() }
        runCatching {
            nsd.discoverServices(TLS_CONNECT_SERVICE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        }.onFailure {
            Log.w(TAG, "mDNS discovery not available: ${it.message}")
            // The call itself threw, so nothing got registered — there is nothing to stop.
            stopped.set(true)
            cont.resumeIfActive(null)
        }
    }

    private fun CancellableContinuation<Int?>.resumeIfActive(value: Int?) {
        if (isActive) resume(value)
    }

    private fun isLocalAddress(host: InetAddress?): Boolean {
        if (host == null) return false
        if (host.isLoopbackAddress) return true
        return runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence().any { iface ->
                iface.inetAddresses.asSequence().any { it.hostAddress == host.hostAddress }
            }
        }.getOrDefault(false)
    }

    override suspend fun restartTcpip(port: Int): String? =
        (restartTcpipDetailed(port) as? TcpipAttempt.Sent)?.answer

    override suspend fun restartTcpipDetailed(port: Int): TcpipAttempt = withContext(Dispatchers.IO) {
        val client = AdbProtocolClient(
            keyPair = keyStore.loadOrGenerate(),
            port = port,
            certificateProvider = { keyStore.loadOrGenerateCertificate() },
        )
        try {
            if (!client.connect()) {
                val failure = client.lastConnectFailure
                Log.w(TAG, "TLS connect to port $port refused: $failure")
                return@withContext if (failure == AdbConnectFailure.AUTH_REJECTED) {
                    TcpipAttempt.AuthRejected
                } else {
                    TcpipAttempt.Unreachable
                }
            }
            Log.i(TAG, "TLS connected on port $port")
            val answer = client.openService("tcpip:$CLASSIC_PORT")
            Log.i(TAG, "tcpip answer=${answer?.take(120)} (port $port)")
            TcpipAttempt.Sent(answer)
        } catch (e: Exception) {
            // Connected already: adbd restarting into TCP mode can cut the reply, so this is the
            // same "sent, answer lost" case as an EOF and the classic port gets polled.
            Log.w(TAG, "tcpip over TLS failed: ${e.message}")
            TcpipAttempt.Sent(null)
        } finally {
            runCatching { client.disconnect() }
        }
    }

    override suspend fun classicConnect(): Boolean = adbOnDeviceClient.connect().isSuccess

    override suspend fun ensureHelperRunning(): Boolean = helperBootstrap.ensureRunning()

    private val a11yLock = Any()

    @Volatile
    private var lastA11yWriteElapsedMs: Long = -1L

    internal var elapsedRealtimeMs: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrDefault(-1L)
    }

    internal var isServiceConnected: () -> Boolean = { SteeringWheelKeyService.isConnected }

    override fun isAccessibilityServiceBound(): Boolean {
        if (isServiceConnected()) return true
        return runCatching {
            val ours = ComponentName.unflattenFromString(HelperBinderProtocol.ACCESSIBILITY_SERVICE_COMPONENT)
                ?: return@runCatching false
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { ComponentName.unflattenFromString(it.id ?: "") == ours }
        }.getOrDefault(false)
    }

    // HelperClient only resolves an existing binder, so the daemon is bootstrapped first.
    override suspend fun enableAccessibilityService(): Boolean =
        helperBootstrap.ensureRunning() && helperClient.enableAccessibilityService()

    /**
     * In-process twin of the daemon's enable (A11yDaemon.enableAccessibilityService): when our
     * component is already listed, write the list without it, pause so the framework drops the
     * stale binding, re-read the shared list, and write it back with our component. When it is
     * not listed (e.g. cold boot), append directly without the removal-pause window. Because
     * Settings.Secure.getString returns null both when unset and on failure, any null read only
     * proceeds as empty when AccessibilityManager confirms zero active services; otherwise nothing
     * is written.
     */
    /** The pause between the removal and the re-add; a test changes the list inside it. */
    internal var rebindPause: () -> Unit = { Thread.sleep(A11Y_REBIND_PAUSE_MS) }

    /**
     * Reads `enabled_accessibility_services`, treating an unset (`null`) value as `""` only when
     * [AccessibilityManager] confirms zero active services. Fails closed (`null`) if the manager
     * is unavailable, throws, or reports any active service.
     */
    private fun readEnabledA11yServicesSafe(): String? {
        Settings.Secure.getString(context.contentResolver, ENABLED_A11Y_SERVICES)?.let { return it }
        val confirmedEmpty = runCatching {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return@runCatching false
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)?.isEmpty() == true
        }.getOrDefault(false)
        return if (confirmedEmpty) "" else null
    }

    override fun enableAccessibilityServiceInProcess(): Boolean = synchronized(a11yLock) {
        if (isAccessibilityServiceBound()) {
            Log.i(TAG, "a11y in-process: already bound, skipping rewrite")
            return@synchronized true
        }
        enableAccessibilityServiceInProcessLocked()
    }

    private fun enableAccessibilityServiceInProcessLocked(): Boolean = runCatching {
        val cr = context.contentResolver
        val component = HelperBinderProtocol.ACCESSIBILITY_SERVICE_COMPONENT
        val target = canonicalComponent(component)
        val current = readEnabledA11yServicesSafe() ?: run {
            Log.w(TAG, "a11y in-process: list unreadable or active services present, nothing written")
            return@runCatching false
        }
        val entries = current.split(':').filter { it.isNotEmpty() }
        val alreadyListed = entries.any { canonicalComponent(it) == target }
        val others = entries.filter { canonicalComponent(it) != target }
        if (alreadyListed && isFreshInProcessWrite()) {
            val enabledOk = Settings.Secure.getInt(cr, ACCESSIBILITY_ENABLED, 0) == 1 ||
                Settings.Secure.putInt(cr, ACCESSIBILITY_ENABLED, 1)
            Log.i(TAG, "a11y in-process: freshly listed, waiting for bind instead of remove-readd (on=$enabledOk)")
            return@runCatching enabledOk
        }
        val now = if (alreadyListed) {
            if (isAccessibilityServiceBound()) {
                Log.i(TAG, "a11y in-process: bound during settings read, skipping remove-readd")
                return@runCatching true
            }
            removeAndRefreshOthers(cr, target, others) ?: return@runCatching false
        } else {
            others
        }
        writeAndVerifyA11yComponent(cr, now, component, target)
    }.onFailure { Log.w(TAG, "a11y in-process enable failed: ${it.message}") }.getOrDefault(false)

    private fun removeAndRefreshOthers(
        cr: android.content.ContentResolver,
        target: String,
        others: List<String>,
    ): List<String>? {
        if (!Settings.Secure.putString(cr, ENABLED_A11Y_SERVICES, others.joinToString(":"))) {
            return null
        }
        rebindPause()
        // Read again: another app or the owner may have changed the shared list during the
        // pause, and a null second read must fail closed rather than restore a stale snapshot.
        val refreshed = readEnabledA11yServicesSafe() ?: run {
            Log.w(TAG, "a11y in-process: list unreadable or active services present after pause, nothing written")
            return null
        }
        return refreshed.split(':').filter { it.isNotEmpty() && canonicalComponent(it) != target }
    }

    private fun writeAndVerifyA11yComponent(
        cr: android.content.ContentResolver,
        others: List<String>,
        component: String,
        target: String,
    ): Boolean {
        if (!Settings.Secure.putString(cr, ENABLED_A11Y_SERVICES, (others + component).joinToString(":"))) {
            return false
        }
        if (!Settings.Secure.putInt(cr, ACCESSIBILITY_ENABLED, 1)) return false
        val after = Settings.Secure.getString(cr, ENABLED_A11Y_SERVICES).orEmpty().split(':')
        val listed = after.any { it.isNotEmpty() && canonicalComponent(it) == target }
        val on = Settings.Secure.getInt(cr, ACCESSIBILITY_ENABLED, 0) == 1
        if (listed && on) {
            val elapsed = elapsedRealtimeMs()
            if (elapsed >= 0L) lastA11yWriteElapsedMs = elapsed
        }
        Log.i(TAG, "a11y in-process: others=${others.size} listed=$listed accessibility_enabled=$on")
        return listed && on
    }

    private fun isFreshInProcessWrite(): Boolean {
        val writtenAt = lastA11yWriteElapsedMs
        val nowElapsed = elapsedRealtimeMs()
        return writtenAt >= 0L && nowElapsed >= 0L && (nowElapsed - writtenAt) in 0L until FRESH_A11Y_WRITE_GRACE_MS
    }

    override suspend fun awaitAccessibilityServiceBound(timeoutMs: Long): Boolean {
        val deadline = monotonicMs() + timeoutMs
        while (true) {
            if (isAccessibilityServiceBound()) return true
            if (monotonicMs() >= deadline) return false
            delay(A11Y_BIND_POLL_MS)
        }
    }

    override fun readAdbEnabled(): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, ADB_ENABLED, 0) }.getOrDefault(0)

    override fun writeAdbEnabled(value: Int): Boolean =
        runCatching { Settings.Global.putInt(context.contentResolver, ADB_ENABLED, value) }
            .onFailure { Log.w(TAG, "write adb_enabled=$value failed: ${it.message}") }
            .getOrDefault(false)

    override fun readAdbAllowedConnectionTime(): Long =
        runCatching { Settings.Global.getLong(context.contentResolver, ADB_ALLOWED_CONNECTION_TIME, -1L) }
            .getOrDefault(-1L)

    override fun writeAdbAllowedConnectionTime(valueMs: Long): Boolean =
        runCatching { Settings.Global.putLong(context.contentResolver, ADB_ALLOWED_CONNECTION_TIME, valueMs) }
            .onFailure { Log.w(TAG, "write adb_allowed_connection_time=$valueMs failed: ${it.message}") }
            .getOrDefault(false)

    // Same reflection as tlsPortFromProperty; SystemProperties.get returns "" for an absent key.
    override fun readBydAdbProp(key: String): String? = runCatching {
        val getter = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        (getter.invoke(null, key) as? String)?.takeIf { it.isNotEmpty() }
    }.onFailure { Log.d(TAG, "read $key failed: ${it.message}") }.getOrNull()

    // SystemProperties.set throws when SELinux or the property service refuses the caller.
    override fun writeBydAdbProp(key: String, value: String): Boolean = runCatching {
        Class.forName("android.os.SystemProperties")
            .getMethod("set", String::class.java, String::class.java)
            .invoke(null, key, value)
        true
    }.onFailure { Log.i(TAG, "set $key=$value refused: ${(it.cause ?: it).message}") }.getOrDefault(false)

    override suspend fun sleep(ms: Long) = delay(ms)

    override fun nowMs(): Long = System.currentTimeMillis()

    override fun monotonicMs(): Long {
        val elapsed = elapsedRealtimeMs()
        return if (elapsed >= 0L) elapsed else System.nanoTime() / 1_000_000L
    }

    override fun bootCount(): Int = runCatching {
        Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.BOOT_COUNT,
            AdbRestorePreferences.UNKNOWN_BOOT_COUNT,
        )
    }.getOrDefault(AdbRestorePreferences.UNKNOWN_BOOT_COUNT)

    override fun sdkInt(): Int = Build.VERSION.SDK_INT

    companion object {
        const val CLASSIC_PORT = 5555
        private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
        private const val ADB_ENABLED = "adb_enabled"
        // Android revokes an ADB key unused for this long (default 7 days); 0 means never.
        private const val ADB_ALLOWED_CONNECTION_TIME = "adb_allowed_connection_time"
        private const val ENABLED_A11Y_SERVICES = "enabled_accessibility_services"
        private const val ACCESSIBILITY_ENABLED = "accessibility_enabled"
        // Same pause as the daemon's enable (OpenBYD uses 0.2 s).
        private const val A11Y_REBIND_PAUSE_MS = 200L
        // Must outlive A11Y_BIND_TIMEOUT_MS (6 s) plus early retry waves (2/5/10 s) so a slow
        // cold-boot accessibility bind is never interrupted mid-flight by cooldown retries.
        private const val FRESH_A11Y_WRITE_GRACE_MS = 30_000L
        private const val A11Y_BIND_POLL_MS = 200L
        private const val TLS_CONNECT_SERVICE = "_adb-tls-connect._tcp"
        private const val ADB_TLS_PORT_PROP = "service.adb.tls.port"
        // Wi-Fi is up but its identity is hidden (no location permission / masked BSSID) —
        // the cooldown then applies to "some network" instead of a specific one.
        private const val UNKNOWN_NETWORK = "wifi"
        private const val TAG = "AdbRestore"
    }
}
