package com.bydmate.app.data.remote

import android.content.Context
import android.util.Log
import com.bydmate.app.BuildConfig
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.DailyBatterySnapshotDao
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.DailyBatteryRules
import com.bydmate.app.domain.battery.DailyV12Point
import com.bydmate.app.domain.battery.V12TrendAlert
import com.bydmate.app.service.TrackingService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** Label passed into insight templates: custom currencies print their symbol, standard ones their ISO code. */
internal fun insightCurrencyLabel(currency: SettingsRepository.Currency): String =
    if (currency.code == SettingsRepository.CUSTOM_CURRENCY_CODE) currency.symbol else currency.code

@Singleton
class InsightsManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val openRouterClient: OpenRouterClient,
    private val tripDao: TripDao,
    private val idleDrainDao: IdleDrainDao,
    private val chargeDao: ChargeDao,
    private val settingsRepository: SettingsRepository,
    private val localePreferences: LocalePreferences = LocalePreferences(context)
) {
    // Method injection keeps every existing constructor call intact. Null until Hilt injects it;
    // the car then counts as not a hybrid and every trip is rated.
    private var vehicleKindMonitor: VehicleKindMonitor? = null

    /** Called by Hilt after construction; call manually in unit tests of the hybrid trip filter. */
    @Inject
    internal fun injectVehicleKind(monitor: VehicleKindMonitor) {
        vehicleKindMonitor = monitor
    }

    // Same method injection: the daily 12 V minimums for the early warning. Null in unit tests
    // that build the manager by hand; the warning then stays off.
    private var dailyBatterySnapshotDao: DailyBatterySnapshotDao? = null

    @Inject
    internal fun injectDailyBatterySnapshots(dao: DailyBatterySnapshotDao) {
        dailyBatterySnapshotDao = dao
    }

    companion object {
        private const val TAG = "InsightsManager"
        private const val PREFS_NAME = "insights_cache"
        private const val KEY_MODELS_JSON = "models_json"
        private const val KEY_MODELS_DATE = "models_date"
        /** Daily rows read for the 12V trend; the rule looks at the newest five days. */
        private const val V12_TREND_ROWS = 30
        private const val KEY_V12_HISTORY = "v12_history"   // JSON array of {date:"yyyy-MM-dd", volts:Double}, max 7 entries
        /** App version that wrote the cached advice; not an "insight_" key, so the legacy cleanup keeps it. */
        internal const val KEY_CACHE_VERSION = "cache_version_code"
        private val LANGUAGE_CACHE_KEY = Regex("^insight_\\d{4}-\\d{2}-\\d{2}_[a-z]{2}_\\d+$")

        @JvmStatic
        fun cacheKey(date: String, lang: String, periodDays: Int = 7): String = "insight_${date}_${lang}_${periodDays}"
    }

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun getCachedInsight(periodDays: Int = 7): InsightData? {
        if (!cachedByThisVersion()) return null
        val json = prefs.getString(cacheKey(todayString(), currentLanguage(), periodDays), null) ?: return null
        return parseInsight(json)
    }

    /** Cached insight with local-only dynamics (e.g. night idle row) applied at read time. */
    suspend fun getDisplayInsight(periodDays: Int = 7): InsightData? {
        val cached = getCachedInsight(periodDays) ?: return null
        return enrichLocalInsight(cached, periodDays)
    }

    fun getCachedDate(periodDays: Int = 7): String? {
        val today = todayString()
        return if (cachedByThisVersion() && prefs.contains(cacheKey(today, currentLanguage(), periodDays))) today else null
    }

    private fun todayString(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    // Return the actually selected language so every locale (pt, zh, ...) gets its
    // own localized insight resources AND its own cache key. Collapsing everything
    // but "en" to "ru" made pt/zh reuse the Russian resources and cache entry.
    private fun currentLanguage(): String =
        localePreferences.getLanguage() ?: "ru"

    fun needsRefresh(periodDays: Int = 7): Boolean {
        return !cachedByThisVersion() || !prefs.contains(cacheKey(todayString(), currentLanguage(), periodDays))
    }

    /**
     * The advice is cached for the day, and a new version can judge the same trips differently
     * (#511: a -100 % change outlived the update until midnight), so only this version's cache counts.
     */
    private fun cachedByThisVersion(): Boolean = prefs.getInt(KEY_CACHE_VERSION, -1) == BuildConfig.VERSION_CODE

    fun migrateLegacyCache() {
        val keysToRemove = prefs.all.keys.filter { key ->
            key.startsWith("insight_") && !LANGUAGE_CACHE_KEY.matches(key)
        }
        if (keysToRemove.isEmpty()) return

        val editor = prefs.edit()
        keysToRemove.forEach { editor.remove(it) }
        editor.apply()
    }

    suspend fun refreshIfNeeded(periodDays: Int = 7): InsightData? {
        if (!needsRefresh(periodDays)) return getCachedInsight(periodDays)
        return refresh(periodDays)
    }

    /** Record today's 12V reading (if available). Keeps the last 7 unique dates. */
    private fun append12VSample() {
        val volts = TrackingService.lastData.value?.voltage12v ?: return
        val today = todayString()
        val raw = prefs.getString(KEY_V12_HISTORY, null)
        val arr = try { if (raw != null) org.json.JSONArray(raw) else org.json.JSONArray() } catch (_: Exception) { org.json.JSONArray() }

        // Skip if today already recorded
        for (i in 0 until arr.length()) {
            if (arr.getJSONObject(i).optString("date") == today) return
        }
        arr.put(org.json.JSONObject().apply {
            put("date", today)
            put("volts", volts)
        })
        // Trim to last 7 entries
        val trimmed = org.json.JSONArray()
        val start = (arr.length() - 7).coerceAtLeast(0)
        for (i in start until arr.length()) trimmed.put(arr.get(i))
        prefs.edit().putString(KEY_V12_HISTORY, trimmed.toString()).apply()
    }

    /** Generate (or serve from today's cache) the insight for a 7- or 30-day window. */
    suspend fun refresh(periodDays: Int = 7): InsightData? {
        append12VSample()
        return refreshLocal(periodDays)
    }

    private suspend fun refreshLocal(periodDays: Int): InsightData? {
        return try {
            val lang = currentLanguage()
            val bounds = periodBounds(periodDays)
            val allTrips = withContext(Dispatchers.IO) {
                tripDao.getInRangeSnapshot(bounds.prevStart, bounds.now)
            }
            val recentTrips = allTrips.filter { it.startTs >= bounds.periodStart }
            if (recentTrips.size < 5) {
                Log.d(TAG, "Not enough data for local insights")
                return null
            }
            val drains = withContext(Dispatchers.IO) { idleDrainDao.getSince(bounds.prevStart) }
            val window = InsightWindowSnapshot(
                periodDays = periodDays,
                periodStart = bounds.periodStart,
                hybrid = isHybrid(),
                recentTrips = recentTrips,
                prevTrips = allTrips.filter { it.startTs < bounds.periodStart },
                drainWindow = InsightsWindowBuilder.summarizeIdleDrains(drains, bounds.periodStart),
            )
            val res = localizedResources(lang)
            val stats = assembleStats(window)
            val dynamics = InsightsWindowBuilder.buildDynamics(res, window).toMutableList()
            InsightsWindowBuilder.insertNightDrainMetric(dynamics, res, window.drainWindow)
            val tone = determineTone(dynamics)
            val text = LocalInsightEngine.generate(stats, res, periodDays)
            val insight = InsightData(
                title = text.title,
                summary = text.summary,
                dynamics = dynamics,
                insights = text.insights,
                tone = tone,
            )
            cacheInsight(insight, lang, periodDays)
            Log.i(TAG, "Local insight refreshed: ${insight.title}")
            insight
        } catch (e: Exception) {
            Log.e(TAG, "refreshLocal failed: ${e.message}")
            getCachedInsight(periodDays)?.let { enrichLocalInsight(it, periodDays) }
        }
    }

    private fun cacheInsight(insight: InsightData, lang: String, periodDays: Int) {
        val dynamicsArr = org.json.JSONArray()
        for (m in insight.dynamics) {
            dynamicsArr.put(JSONObject().apply {
                put("label", m.label)
                put("current", m.current)
                if (m.previous != null) put("previous", m.previous)
                if (m.changePct != null) put("changePct", m.changePct)
                put("sentiment", m.sentiment)
                if (m.section != null) put("section", m.section)
                if (m.kind.isNotEmpty()) put("kind", m.kind)
            })
        }
        val obj = JSONObject().apply {
            put("title", insight.title)
            put("summary", insight.summary)
            put("tone", insight.tone)
            put("dynamics", dynamicsArr)
            put("insights", org.json.JSONArray(insight.insights))
        }
        val editor = prefs.edit()
        // The first write of this version drops what another version cached (other periods and languages too).
        if (!cachedByThisVersion()) prefs.all.keys.filter { it.startsWith("insight_") }.forEach { editor.remove(it) }
        editor.putInt(KEY_CACHE_VERSION, BuildConfig.VERSION_CODE)
            .putString(cacheKey(todayString(), lang, periodDays), obj.toString())
            .apply()
    }

    private fun localizedResources(lang: String): android.content.res.Resources {
        val config = android.content.res.Configuration(context.resources.configuration)
        config.setLocale(Locale(lang))
        return context.createConfigurationContext(config).resources
    }

    /** Deterministic dynamics for an arbitrary window (7 = week, 30 = month). Used by the
     *  voice agent's get_stats_summary tool, and internally by refreshLocal() for the
     *  dashboard's own period toggle. */
    suspend fun dynamicsFor(periodDays: Int): List<DynamicMetric> =
        buildDynamics(currentLanguage(), periodDays)

    private suspend fun buildDynamics(lang: String, periodDays: Int = 7): List<DynamicMetric> = withContext(Dispatchers.IO) {
        val bounds = periodBounds(periodDays)
        val allTrips = tripDao.getInRangeSnapshot(bounds.prevStart, bounds.now)
        val drains = idleDrainDao.getSince(bounds.prevStart)
        val window = InsightWindowSnapshot(
            periodDays = periodDays,
            periodStart = bounds.periodStart,
            hybrid = isHybrid(),
            recentTrips = allTrips.filter { it.startTs >= bounds.periodStart },
            prevTrips = allTrips.filter { it.startTs < bounds.periodStart },
            drainWindow = InsightsWindowBuilder.summarizeIdleDrains(drains, bounds.periodStart),
        )
        InsightsWindowBuilder.buildDynamics(localizedResources(lang), window)
    }

    private suspend fun enrichLocalInsight(insight: InsightData, periodDays: Int): InsightData {
        if (insight.dynamics.any { it.kind == "night_idle" }) {
            return insight
        }
        val metrics = insight.dynamics.toMutableList()
        val bounds = periodBounds(periodDays)
        val drains = withContext(Dispatchers.IO) { idleDrainDao.getSince(bounds.prevStart) }
        val drainWindow = InsightsWindowBuilder.summarizeIdleDrains(drains, bounds.periodStart)
        InsightsWindowBuilder.insertNightDrainMetric(metrics, localizedResources(currentLanguage()), drainWindow)
        return insight.copy(dynamics = metrics)
    }

    /** Start of the current window (now - periodDays) and of the previous one
     *  (now - 2 * periodDays), in calendar days. */
    private fun periodBounds(periodDays: Int): PeriodBounds {
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance()

        cal.timeInMillis = now
        cal.add(Calendar.DAY_OF_YEAR, -periodDays)
        val periodStart = cal.timeInMillis

        cal.timeInMillis = now
        cal.add(Calendar.DAY_OF_YEAR, -2 * periodDays)
        val prevStart = cal.timeInMillis
        return PeriodBounds(now = now, periodStart = periodStart, prevStart = prevStart)
    }

    // Deterministic tone based on consumption only (12V/cell-delta evaluated at display time)
    private fun determineTone(dynamics: List<DynamicMetric>): String {
        val consumption = dynamics.firstOrNull { it.kind == "consumption" }
        return com.bydmate.app.data.automation.InsightToneLogic.consumptionTone(consumption?.changePct)
    }

    suspend fun collectStats(periodDays: Int = 7): InsightStats? = withContext(Dispatchers.IO) {
        val bounds = periodBounds(periodDays)
        val allTrips = tripDao.getInRangeSnapshot(bounds.prevStart, bounds.now)
        val recentTrips = allTrips.filter { it.startTs >= bounds.periodStart }
        if (recentTrips.size < 5) return@withContext null
        val drains = idleDrainDao.getSince(bounds.periodStart)
        assembleStats(
            InsightWindowSnapshot(
                periodDays = periodDays,
                periodStart = bounds.periodStart,
                hybrid = isHybrid(),
                recentTrips = recentTrips,
                prevTrips = allTrips.filter { it.startTs < bounds.periodStart },
                drainWindow = InsightsWindowBuilder.summarizeIdleDrains(drains, bounds.periodStart),
            )
        )
    }

    private suspend fun assembleStats(window: InsightWindowSnapshot): InsightStats {
        val (v12Min, v12TrendDelta) = parseV12History(prefs.getString(KEY_V12_HISTORY, null))
        val liveInputs = InsightLiveInputs(
            currencyCode = insightCurrencyLabel(settingsRepository.getCurrency()),
            liveData = TrackingService.lastData.value,
            v12Min = v12Min,
            v12TrendDelta = v12TrendDelta,
            v12Alert = dailyV12Alert(),
            charging = InsightStatsAggregator.chargingWeek(chargeDao.getCompletedSince(window.periodStart)),
        )
        return InsightsWindowBuilder.buildStats(window, liveInputs)
    }

    /** The stored daily 12 V minimums, one point per local day (its lowest), into the trend rule. */
    private suspend fun dailyV12Alert(): V12TrendAlert? {
        val dao = dailyBatterySnapshotDao ?: return null
        val rows = runCatching { dao.getRecentWith12v(V12_TREND_ROWS) }
            .onFailure { Log.w(TAG, "daily 12V read failed: ${it.message}") }
            .getOrNull() ?: return null
        val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val points = rows.mapNotNull { row ->
            row.voltage12v?.let { DailyV12Point(dayFormat.format(Date(row.timestamp)), it) }
        }
        return DailyBatteryRules.detectV12LowTrend(points)
    }

    private fun isHybrid(): Boolean = vehicleKindMonitor?.kind?.value == VehicleKind.HYBRID

    private fun parseInsight(json: String): InsightData? {
        return try {
            val obj = JSONObject(json)

            // Parse dynamics (structured metrics with trends)
            val dynamicsList = mutableListOf<DynamicMetric>()
            val dynArr = obj.optJSONArray("dynamics")
            if (dynArr != null) {
                for (i in 0 until dynArr.length()) {
                    val d = dynArr.getJSONObject(i)
                    dynamicsList.add(DynamicMetric(
                        label = d.getString("label"),
                        current = d.getString("current"),
                        previous = d.optString("previous", null),
                        changePct = if (d.has("changePct")) d.getDouble("changePct") else null,
                        sentiment = d.optString("sentiment", "neutral"),
                        section = d.optString("section", null),
                        kind = d.optString("kind", "")
                    ))
                }
            }

            // Parse insights — array of strings (new) or single string (legacy)
            val insightsList = mutableListOf<String>()
            val insightsVal = obj.opt("insights")
            when (insightsVal) {
                is org.json.JSONArray -> {
                    for (i in 0 until insightsVal.length()) {
                        insightsList.add(insightsVal.getString(i))
                    }
                }
                is String -> {
                    if (insightsVal.isNotBlank()) {
                        insightsVal.split("\n\n").filter { it.isNotBlank() }.forEach {
                            insightsList.add(it.trim())
                        }
                    }
                }
            }

            // Legacy fallback: "details" field from old cache
            if (insightsList.isEmpty()) {
                val details = obj.optString("details", "")
                if (details.isNotBlank()) {
                    details.split("\n\n").filter { it.isNotBlank() }.forEach {
                        insightsList.add(it.trim())
                    }
                }
            }

            InsightData(
                title = obj.optString("title", ""),
                summary = obj.optString("summary", ""),
                dynamics = dynamicsList,
                insights = insightsList,
                tone = obj.optString("tone", "good")
            )
        } catch (e: Exception) {
            Log.w(TAG, "parseInsight failed: ${e.message}")
            null
        }
    }

    // Model list caching
    suspend fun getModels(apiKey: String): List<OpenRouterModel> {
        val cachedDate = prefs.getString(KEY_MODELS_DATE, null)
        val today = todayString()

        if (cachedDate == today) {
            val cached = prefs.getString(KEY_MODELS_JSON, null)
            if (cached != null) {
                return parseModelsCache(cached)
            }
        }

        val models = openRouterClient.fetchModels(apiKey)
        if (models.isNotEmpty()) {
            cacheModels(models)
        }
        return models
    }

    private fun cacheModels(models: List<OpenRouterModel>) {
        val arr = org.json.JSONArray()
        for (m in models) {
            arr.put(JSONObject().apply {
                put("id", m.id)
                put("name", m.name)
                put("pricing", m.pricingPrompt)
            })
        }
        prefs.edit()
            .putString(KEY_MODELS_JSON, arr.toString())
            .putString(KEY_MODELS_DATE, todayString())
            .apply()
    }

    private fun parseModelsCache(json: String): List<OpenRouterModel> {
        return try {
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                OpenRouterModel(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    pricingPrompt = obj.optDouble("pricing", 0.0)
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
