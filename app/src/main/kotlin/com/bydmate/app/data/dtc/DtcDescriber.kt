package com.bydmate.app.data.dtc

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Reader

/**
 * Descriptions of the found codes: caches only the tiny `manuals.tsv` and `models.tsv` metadata
 * plus a bounded LRU map of resolved descriptions, and streams `rows.tsv` / `texts.tsv` on
 * [dispatcher] filtered to cache-missed codes so the full 123k-row table is never retained in heap.
 * A missing or broken table means no descriptions (logged once), never a crash.
 */
class DtcDescriber(
    private val open: (String) -> Reader,
    private val autoType: suspend () -> Int?,
    private val energy: () -> DtcEnergy,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private data class CacheKey(
        val model: Int?,
        val energy: DtcEnergy,
        val blockClass: String?,
        val code7: String,
    )

    private class CachedDesc(val value: DtcDescription?)

    private val lock = Mutex()
    @Volatile private var metadata: DtcMetadata? = null
    @Volatile private var tablesUnavailable = false

    // Small bounded LRU cache of resolved lookups (a few KB, never the 7-20 MB raw TSV tables).
    private val cacheLock = Any()
    private val resultCache = object : LinkedHashMap<CacheKey, CachedDesc>(CACHE_INIT_CAP, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CachedDesc>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    internal fun cacheSizeForTest(): Int = synchronized(cacheLock) { resultCache.size }

    /** Every found code that has a description; the rest are absent from the map. */
    suspend fun describe(found: List<DtcFound>): Map<DtcFound, DtcDescription> {
        if (found.isEmpty()) return emptyMap()
        val meta = loadMetadata() ?: return emptyMap()
        val model = autoType()
        val kind = energy()
        return withContext(dispatcher) {
            val queries = found.map { f ->
                val code7 = f.row.code.replace("-", "")
                val cls = DtcBlockClass.of(f.block)
                f to CacheKey(model, kind, cls, code7)
            }
            val hits = HashMap<CacheKey, DtcDescription?>(queries.size)
            val missedKeys = LinkedHashSet<CacheKey>()
            val missedCodes = HashSet<String>()
            synchronized(cacheLock) {
                for ((_, key) in queries) {
                    val cached = resultCache[key]
                    if (cached != null) {
                        hits[key] = cached.value
                    } else {
                        missedKeys.add(key)
                        missedCodes.add(key.code7)
                    }
                }
            }
            if (missedCodes.isNotEmpty()) {
                resolveAndCache(meta, missedKeys, missedCodes, hits)
            }
            val out = LinkedHashMap<DtcFound, DtcDescription>(found.size)
            for ((f, key) in queries) {
                val desc = hits[key]
                Log.i(
                    TAG,
                    "desc addr=0x${f.addr.toString(16).uppercase()} code=${key.code7} " +
                        "class=${key.blockClass ?: "?"} autotype=${model ?: "?"} energy=$kind " +
                        "level=${desc?.level ?: "NONE"} manual=${desc?.manual ?: "-"}",
                )
                if (desc != null) out[f] = desc
            }
            out
        }
    }

    @Suppress("TooGenericExceptionCaught") // a broken asset is no descriptions, never a crash
    private suspend fun loadMetadata(): DtcMetadata? {
        if (tablesUnavailable) return null
        metadata?.let { return it }
        return lock.withLock {
            if (tablesUnavailable) return@withLock null
            metadata?.let { return@withLock it }
            withContext(dispatcher) {
                try {
                    val loaded = open("manuals.tsv").use { manuals ->
                        open("models.tsv").use { models ->
                            DtcTablesLoader.parseMetadata(manuals, models)
                        }
                    }
                    metadata = loaded
                    loaded
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "tables unavailable ${e.javaClass.simpleName}: ${e.message} (no descriptions)")
                    tablesUnavailable = true
                    null
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // a broken asset is no descriptions, never a crash
    private fun resolveAndCache(
        meta: DtcMetadata,
        missedKeys: Set<CacheKey>,
        missedCodes: Set<String>,
        out: MutableMap<CacheKey, DtcDescription?>,
    ) {
        val started = System.currentTimeMillis()
        val partial = try {
            open("rows.tsv").use { rows ->
                DtcTablesLoader.parseFiltered(meta, rows, { open("texts.tsv") }, missedCodes)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "tables unavailable ${e.javaClass.simpleName}: ${e.message} (no descriptions)")
            tablesUnavailable = true
            return
        }
        val resolver = DtcDescriptions(partial)
        Log.i(
            TAG,
            "filtered lookup wanted=${missedCodes.size} matched_codes=${partial.rowsByCode.size} " +
                "rows=${partial.rowCount} ms=${System.currentTimeMillis() - started}",
        )
        synchronized(cacheLock) {
            for (key in missedKeys) {
                val resolved = resolver.lookup(key.model, key.energy, key.blockClass, key.code7)
                out[key] = resolved
                resultCache[key] = CachedDesc(resolved)
            }
        }
    }

    companion object {
        private const val TAG = "DtcDesc"
        private const val CACHE_INIT_CAP = 64
        private const val MAX_CACHE_ENTRIES = 256
    }
}
