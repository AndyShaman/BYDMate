package com.bydmate.app.data.nativestack

import android.content.Context
import android.os.Build
import android.util.Log
import com.bydmate.app.BuildConfig
import com.bydmate.app.data.autoservice.AutoserviceClient
import com.bydmate.app.data.push.PushStateTrace
import com.bydmate.app.data.vehicle.BatchReadItem
import com.bydmate.app.data.vehicle.DumpFidsResult
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.helper.HelperBinderProtocol
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads the firmware's own fid catalog once per process and installs the resolved
 * READ addresses into [FidAddresses].
 *
 * The catalog comes from the helper daemon (TX_DUMP_FIDS). Because that depends on the
 * daemon being up, the parsed catalog is also cached in `filesDir`, keyed by
 * [Build.FINGERPRINT]: after the first successful dump every later process start resolves
 * from the file without waiting for the daemon. Until a catalog is in hand every reader
 * keeps using the compiled constants, so a failure here costs nothing.
 */
@Singleton
class FidCatalogManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val helperClient: HelperClient,
    private val autoservice: AutoserviceClient,
) {

    private val lock = Mutex()

    /** True once a catalog has been resolved and installed; a failed attempt leaves it false. */
    @Volatile
    private var resolved = false

    /** Resolution attempts spent so far (diagnostic dump, retry budget). */
    @Volatile
    private var attempts = 0

    /**
     * True while a further attempt is worth making: an attempt was already spent, nothing is
     * installed, and the budget is not exhausted.
     *
     * The retries come from the service's retry timer (every [RETRY_INTERVAL_MS], independent of
     * the poll flow) and from the daemon binder arrival. They used to come from the poll tick,
     * which was wrong: the tick only advances when autoservice `isAvailable()` passes, and it
     * cannot pass on a car whose probe fids are exactly the ones the catalog would move (Song
     * Plus, build 456) — the retry could never fire there.
     *
     * The daemon can also be perfectly healthy while autoservice itself answers nothing yet
     * (cold start, #194 firmwares): the watchdog then never respawns anything, so the respawn
     * path — the only other re-trigger — never fires. The budget bounds the retries; a respawn
     * still gets its own attempt regardless, exactly as before.
     */
    val resolvePending: Boolean
        get() = !resolved && attempts in 1 until MAX_RESOLVE_ATTEMPTS

    /** True while a retry timer still has work: nothing installed and the attempt budget not spent.
     *  Unlike [resolvePending] this is also true before the startup attempt ran, so the timer can
     *  start at service creation and simply wait. */
    val resolveOpen: Boolean
        get() = !resolved && attempts < MAX_RESOLVE_ATTEMPTS

    /** Resolution state for the `--- fid resolve ---` dump section. */
    val resolveStatus: String
        get() = "resolve: attempts=$attempts/$MAX_RESOLVE_ATTEMPTS " + when {
            resolved -> "installed"
            resolvePending -> "pending"
            attempts == 0 -> "not attempted"
            else -> "gave up"
        }

    /** Catalog in force, for the diagnostic dump. Null until one has been read. */
    @Volatile
    var catalog: FidCatalog? = null
        private set

    /** Invoked after [FidAddresses.install] updates an address at runtime (e.g. late tyre fallback). */
    @Volatile
    var onAddressesUpdated: (() -> Unit)? = null

    private val lastCorruptReprobeMs = ConcurrentHashMap<String, Long>()

    private val corruptReprobeCount = ConcurrentHashMap<String, Int>()

    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Per-wheel rate-limited re-probe triggered when a primary Tyre (dev 1016) reading falls
     * outside its physical envelope after boot (e.g. Di150VCP high-byte corruption appearing
     * mid-drive). Surgically probes only [field]'s [FidEntry.preferredSymbol] fallback
     * (`Instrument`, dev 1007, 100..600 kPa) and installs the updated table without disturbing
     * other fields.
     */
    @Suppress("TooGenericExceptionCaught") // re-probe failure must never disrupt live polling
    suspend fun onPrimaryTyreOutOfRange(field: String, rawValue: Int) {
        if (field !in TYRE_FIELDS) return
        if (!canCorruptReprobe(field, nowMs())) return
        var switched = false
        lock.withLock {
            val lockedNow = nowMs()
            if (!canCorruptReprobe(field, lockedNow)) return
            val currentCatalog = catalog ?: return
            val entry = FidMap.byField[field] ?: return
            if (!FidResolver.hasEligiblePreferredFallback(entry, currentCatalog)) return
            lastCorruptReprobeMs[field] = lockedNow
            val attemptCount = (corruptReprobeCount[field] ?: 0) + 1
            corruptReprobeCount[field] = attemptCount
            Log.w(
                TAG,
                "fid resolve: primary tyre $field out of range (raw=$rawValue) on dev=$TYRE_DEV, " +
                    "re-probing preferred fallback ($attemptCount/$MAX_CORRUPT_REPROBES)",
            )
            val updated = try {
                FidResolver.resolveSingleFallback(FidAddresses.table, entry, currentCatalog, probe)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "fid resolve: corrupt tyre re-probe failed (${e.message})")
                return
            }
            if (updated != null) {
                FidAddresses.install(updated)
                switched = true
                Log.i(TAG, "fid resolve: switched $field off dev=$TYRE_DEV (${updated.summary()})")
            }
        }
        if (switched) onAddressesUpdated?.invoke()
    }

    private fun canCorruptReprobe(field: String, now: Long): Boolean {
        if (!resolved || catalog == null) return false
        if (FidAddresses.device(field) != TYRE_DEV) return false
        if ((corruptReprobeCount[field] ?: 0) >= MAX_CORRUPT_REPROBES) return false
        val last = lastCorruptReprobeMs[field]
        return last == null || now - last >= CORRUPT_REPROBE_COOLDOWN_MS
    }

    /**
     * Loads the catalog, resolves the addresses and installs them. Safe to call from
     * several places: the work happens once, but a call that could not reach the daemon
     * leaves the door open for a later one (the watchdog respawns the daemon mid-session).
     */
    suspend fun ensureResolved() {
        if (resolved) return
        lock.withLock {
            if (resolved) return
            attempts++
            if (attempts > 1) {
                val budget = if (attempts <= MAX_RESOLVE_ATTEMPTS) "$attempts/$MAX_RESOLVE_ATTEMPTS"
                    else "$attempts (beyond the retry budget)"
                Log.i(TAG, "fid resolve: retry $budget")
            }
            try {
                resolveOnce()
            } catch (e: Exception) {
                Log.w(TAG, "fid catalog: resolution failed (${e.message}), staying on constants")
            }
            if (!resolved && attempts == MAX_RESOLVE_ATTEMPTS) {
                Log.w(TAG, "fid resolve: gave up after $MAX_RESOLVE_ATTEMPTS attempts, " +
                    "staying on constants until the daemon is respawned")
            }
        }
    }

    private suspend fun resolveOnce() {
        val startedAtMs = System.currentTimeMillis()
        val fingerprint = Build.FINGERPRINT ?: ""
        var source = "file"
        var catalog = readCached(fingerprint)
        if (catalog == null) {
            source = "daemon"
            catalog = when (val dump = helperClient.dumpFids()) {
                is DumpFidsResult.Success -> FidCatalog.parse(dump.dump, wantedSymbols())
                DumpFidsResult.BinderAbsent -> {
                    Log.i(TAG, "fid catalog: daemon unreachable, staying on constants")
                    return
                }
                is DumpFidsResult.ReadError -> {
                    Log.w(TAG, "fid catalog: dump failed (${dump.detail}), staying on constants")
                    return
                }
            }
            if (catalog.symbols.isEmpty()) {
                Log.w(TAG, "fid catalog: dump carried no symbols, staying on constants")
                return
            }
            if (catalog.flatLayout) Log.i(TAG, "fid catalog: flat layout, ${catalog.symbols.size} aliases mapped")
            writeCache(fingerprint, catalog)
        }
        this.catalog = catalog
        Log.i(
            TAG,
            "fid catalog: symbols=${catalog.totalSymbols} devices=${catalog.devices.size} " +
                "source=$source fingerprint=$fingerprint took=${System.currentTimeMillis() - startedAtMs}ms"
        )

        // A dead read transport says nothing about the candidates. Give the car a few
        // seconds to answer before giving up on this attempt.
        var outcome = FidResolver.resolve(FidMap.all, catalog, probe, "$source $fingerprint")
        var attempt = 1
        while ((outcome.probeTransportDead || outcome.preferredTransportSilent) && attempt < PROBE_ATTEMPTS) {
            Log.i(TAG, "fid resolve: probe transport silent, retry $attempt in ${PROBE_RETRY_DELAY_MS}ms")
            delay(PROBE_RETRY_DELAY_MS)
            attempt++
            outcome = FidResolver.resolve(FidMap.all, catalog, probe, "$source $fingerprint")
        }
        if (outcome.probeTransportDead) {
            // Every probe read failed, so the answer says nothing about the candidates.
            // Installing now would freeze this car on constants for the session; the catalog
            // stays in hand (the dump still shows it) and the next attempt re-probes.
            Log.w(
                TAG,
                "fid resolve: probe transport silent after $PROBE_ATTEMPTS attempts, " +
                    "staying on constants until the next attempt"
            )
            return
        }
        FidAddresses.install(outcome.table)
        resolved = true
        Log.i(TAG, "fid resolve: ${outcome.table.summary()}")
        resolveSecondary("hybrid", FidMap.hybrid, catalog, "$source $fingerprint", onlyWhereConstantFails = true, FidAddresses::installHybrid)
        resolveSecondary("theme", FidMap.theme, catalog, "$source $fingerprint", onlyWhereConstantFails = false, FidAddresses::installTheme)
    }

    /**
     * Auxiliary tables resolved alongside the main table (DM-i hybrid #394, Day/Night theme).
     * Anything going wrong here keeps the compiled constants and never touches the main install.
     */
    @Suppress("TooGenericExceptionCaught", "LongParameterList") // an auxiliary failure must not fail the main resolution
    private suspend fun resolveSecondary(
        label: String,
        entries: List<FidEntry>,
        catalog: FidCatalog,
        source: String,
        onlyWhereConstantFails: Boolean,
        install: (ResolvedFidTable) -> Unit,
    ) {
        try {
            val outcome = FidResolver.resolve(entries, catalog, probe, source, onlyWhereConstantFails = onlyWhereConstantFails)
            if (outcome.probeTransportDead) {
                Log.w(TAG, "fid resolve $label: probe transport silent, staying on constants")
                return
            }
            install(outcome.table)
            Log.i(TAG, "fid resolve $label: ${outcome.table.summary()}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "fid resolve $label: failed (${e.message}), staying on constants")
        }
    }

    /**
     * Probe transport: one daemon batch for everything, falling back to single ADB reads.
     *
     * The fallback cannot tell a tx=7 sentinel from a failed read (the float read filters
     * sentinels itself), which only ever means one more candidate keeps its constant.
     */
    private val probe = FidProbe { requests ->
        if (requests.size <= HelperBinderProtocol.MAX_BATCH_ITEMS) {
            val batch = helperClient.readBatch(requests.map { BatchReadItem(it.transact, it.device, it.fid) })
            if (batch != null && batch.size == requests.size) {
                return@FidProbe batch.map { (status, word) -> if (status == 0) word else null }
            }
        }
        requests.map { request ->
            when (request.transact) {
                5 -> autoservice.getIntRaw(request.device, request.fid)
                7 -> autoservice.getFloat(request.device, request.fid)
                    ?.let { java.lang.Float.floatToRawIntBits(it) }
                else -> null
            }
        }
    }

    /** Parsed catalog for this firmware, or null when there is no usable cache. */
    private fun readCached(fingerprint: String): FidCatalog? {
        val file = cacheFile()
        if (!file.exists()) return null
        return try {
            val text = file.readText()
            val header = text.lineSequence().firstOrNull().orEmpty()
            if (!FidCatalogCache.isCurrent(header, fingerprint, BuildConfig.VERSION_CODE)) {
                if (FidCatalogCache.matchesFirmware(header, fingerprint)) {
                    Log.i(TAG, "fid catalog: cache is from an older build/schema, re-reading from the daemon")
                } else {
                    Log.i(TAG, "fid catalog: cache is stale (other firmware), re-reading from the daemon")
                    file.delete()
                }
                return null
            }
            val parsed = FidCatalog.parse(text)
            val total = FidCatalogCache.totalSymbols(header) ?: parsed.symbols.size
            if (parsed.symbols.isEmpty()) null else parsed.copy(totalSymbols = total)
        } catch (e: Exception) {
            Log.w(TAG, "fid catalog: cache unreadable (${e.message})")
            null
        }
    }

    /**
     * Persists the symbols this app can use ([wantedSymbols]) and the whole device table. Keeping only those turns a ~700 KB dump into a few
     * KB; the original symbol count travels in the header so the log stays honest about what
     * the firmware reported.
     */
    private fun writeCache(fingerprint: String, catalog: FidCatalog) {
        try {
            val wanted = wantedSymbols()
            val body = buildString {
                append(FidCatalogCache.header(fingerprint, BuildConfig.VERSION_CODE, catalog.totalSymbols))
                append('\n')
                catalog.devices.toSortedMap().forEach { (name, id) ->
                    append("BYDAutoConstants.BYDAUTO_DEVICE_").append(name).append('=').append(id).append('\n')
                }
                wanted.forEach { symbol ->
                    catalog.symbols[symbol]?.let { append(symbol).append('=').append(it).append('\n') }
                }
            }
            cacheFile().writeText(body)
        } catch (e: Exception) {
            Log.w(TAG, "fid catalog: cache write failed (${e.message})")
        }
    }

    private fun cacheFile(): File = File(context.filesDir, CACHE_FILE)

    internal companion object {
        const val TAG = "FidCatalog"

        /**
         * Every symbol this app looks up by name: READ entries with the hybrid set (including the
         * preferred source of an entry), the WRITE symbols the dump prints, the ADAS states the push
         * channel confirms, the cluster music card's write fids, the rear seat heat symbols and the
         * battery current probe's candidates. A flat-only dump is mapped onto exactly these.
         */
        fun wantedSymbols(): Set<String> = (
            (FidMap.all + FidMap.hybrid + FidMap.theme).flatMap { listOfNotNull(it.symbol, it.preferredSymbol) } +
                WriteFidSymbols.byFid.values +
                PushStateTrace.ADAS_STATES.map { it.symbol } + com.bydmate.app.media.ClusterMusicFids.SYMBOLS +
                com.bydmate.app.data.vehicle.RearSeatHeat.SYMBOLS +
                com.bydmate.app.data.vehicle.FrontSeatHeatState.SYMBOLS +
                BatteryCurrentProbe.SYMBOLS +
                com.bydmate.app.ui.settings.HybridProbeDiagnostics.COOLANT_SYMBOLS
        ).toSortedSet()

        /** Read-only load of the cached catalog for the current firmware (any build/schema), or null. */
        internal fun readCachedCatalog(context: Context): FidCatalog? {
            val file = File(context.filesDir, CACHE_FILE)
            if (!file.exists()) return null
            val fingerprint = Build.FINGERPRINT ?: ""
            return try {
                val text = file.readText()
                val header = text.lineSequence().firstOrNull().orEmpty()
                if (!FidCatalogCache.matchesFirmware(header, fingerprint)) return null
                val parsed = FidCatalog.parse(text)
                val total = FidCatalogCache.totalSymbols(header) ?: parsed.symbols.size
                if (parsed.symbols.isEmpty()) null else parsed.copy(totalSymbols = total)
            } catch (_: Exception) {
                null
            }
        }
        const val CACHE_FILE = "fid-catalog.txt"
        const val PROBE_ATTEMPTS = 3
        const val PROBE_RETRY_DELAY_MS = 10_000L

        /** Attempts the service's retry timer may spend on an unfinished resolution, counting
         *  the startup one. Five attempts spaced by [RETRY_INTERVAL_MS] cover the minutes a cold
         *  autoservice needs, without probing the car for the rest of the session. The timer is
         *  deliberately not the poll tick: the tick only advances once `isAvailable()` passes,
         *  which a car whose probe fids the catalog would move can never do (Song Plus, 456). */
        const val MAX_RESOLVE_ATTEMPTS = 5

        /** Spacing of the service's retry timer between unfinished resolution attempts. */
        const val RETRY_INTERVAL_MS = 30_000L

        /** BYD Tyre module device id (dev=1016); Di150VCP corrupts its high byte mid-drive. */
        const val TYRE_DEV = 1016
        val TYRE_FIELDS: Set<String> = setOf("tirePressFL", "tirePressFR", "tirePressRL", "tirePressRR")
        private const val CORRUPT_REPROBE_COOLDOWN_MS = 30_000L
        private const val MAX_CORRUPT_REPROBES = 3
    }
}

/**
 * Header line of the persisted catalog: which firmware it was read from, which app build
 * trimmed it, and how many symbols the firmware actually reported.
 *
 * The app version is part of the key because the file keeps only the symbols the app can
 * use: a build that adds entries would otherwise read an older build's trimmed file and
 * silently resolve the new ones as "symbol absent" until the firmware changed. [SCHEMA]
 * covers the same change inside one app version (a test build or a patch that adds a wanted
 * symbol without bumping [com.bydmate.app.BuildConfig.VERSION_CODE]).
 */
internal object FidCatalogCache {

    /**
     * Bumped whenever [FidCatalogManager.wantedSymbols] gains a symbol. The file keeps only
     * those symbols, so a cache written before the addition does not contain the new lines
     * and must be re-read from the daemon once.
     */
    const val SCHEMA = 3

    private const val FINGERPRINT_KEY = "fingerprint="
    private const val APP_KEY = "app="
    private const val SCHEMA_KEY = "schema="
    private const val TOTAL_KEY = "symbols_total="

    fun header(fingerprint: String, appVersion: Int, totalSymbols: Int): String =
        "$FINGERPRINT_KEY$fingerprint $APP_KEY$appVersion $SCHEMA_KEY$SCHEMA $TOTAL_KEY$totalSymbols"

    fun matchesFirmware(header: String, fingerprint: String): Boolean =
        header.startsWith(FINGERPRINT_KEY) &&
            value(header, FINGERPRINT_KEY) == fingerprint

    fun isCurrent(header: String, fingerprint: String, appVersion: Int): Boolean =
        header.startsWith(FINGERPRINT_KEY) &&
            value(header, FINGERPRINT_KEY) == fingerprint &&
            value(header, APP_KEY) == appVersion.toString() &&
            value(header, SCHEMA_KEY) == SCHEMA.toString()

    fun totalSymbols(header: String): Int? = value(header, TOTAL_KEY)?.toIntOrNull()

    /** Value of [key] in the header, up to the next space. Null when the key is absent. */
    private fun value(header: String, key: String): String? {
        val at = header.indexOf(key)
        if (at < 0) return null
        return header.substring(at + key.length).substringBefore(' ').trim()
    }
}
