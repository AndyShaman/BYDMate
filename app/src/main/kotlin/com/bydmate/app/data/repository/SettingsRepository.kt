package com.bydmate.app.data.repository

import com.bydmate.app.data.backup.AutoBackupPeriod
import com.bydmate.app.data.backup.BackupPart
import com.bydmate.app.data.backup.TgBackupConfig
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.telegram.ReportField
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.trips.TripAutoResetMode
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.domain.calculator.FuelTankMath
import com.bydmate.app.ui.tech.TyrePressureUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

// Russian numeric keyboards emit "71,8" — bare toDoubleOrNull() returns null
// on the comma and we fall back to the default. That made ABRP / Charges /
// SoH read the default 72.9 instead of the user's setting (issue #19).
internal fun String.parseNumericSetting(): Double? =
    replace(',', '.').trim().toDoubleOrNull()

@Singleton
open class SettingsRepository @Inject constructor(
    private val settingsDao: SettingsDao,
    private val localePreferences: LocalePreferences,
) {
    companion object {
        const val KEY_BATTERY_CAPACITY = "battery_capacity_kwh"
        const val KEY_FUEL_TANK_LITERS = "fuel_tank_liters"
        const val KEY_HOME_TARIFF = "home_tariff"
        const val KEY_DC_TARIFF = "dc_tariff"
        const val KEY_UNITS = "units" // "km" or "miles"
        const val KEY_PRESSURE_UNIT = "pressure_unit" // "bar" or "psi"
        const val KEY_CURRENCY = "currency" // "BYN", "RUB", ..., or CUSTOM_CURRENCY_CODE
        /** User-typed currency symbol when KEY_CURRENCY == CUSTOM_CURRENCY_CODE. */
        const val KEY_CURRENCY_CUSTOM = "currency_custom"
        const val CUSTOM_CURRENCY_CODE = "CUSTOM"
        const val CUSTOM_CURRENCY_MAX_CHARS = 8
        /** The car's charging connector the voice agent filters stations by (ChargeConnector.key). */
        const val KEY_CHARGE_CONNECTOR = "charge_connector"
        const val KEY_TRIP_COST_TARIFF = "trip_cost_tariff" // "home", "dc", or numeric
        const val KEY_CONSUMPTION_GOOD = "consumption_good_threshold"
        const val KEY_CONSUMPTION_BAD = "consumption_bad_threshold"
        /** "auto" (historical/live blend, default) or "manual" (user temperature table). */
        const val KEY_RANGE_CALC_METHOD = "range_calc_method"
        const val KEY_MANUAL_RANGE_TABLE = "manual_range_table_json"
        const val KEY_LAST_ENERGYDATA_IMPORT_TS = "last_energydata_import_ts"
        const val KEY_SETUP_COMPLETED = "setup_completed"
        const val KEY_DEDUP_CLEANUP_DONE = "dedup_cleanup_done"
        const val KEY_ENERGY_IDS_RECYCLED = "energy_ids_recycled"
        const val KEY_IDLE_DRAIN_CLEANUP_DONE = "idle_drain_cleanup_done"
        const val KEY_CONSUMPTION_RECALC_DONE = "consumption_recalc_done"
        const val KEY_IDLE_DRAIN_V2_CLEANUP = "idle_drain_v2_cleanup"
        /** One-time repair of trips holding an impossible energydata kWh value. */
        const val KEY_ENERGY_KWH_SANITY_DONE = "energydata_kwh_sanity_v1_done"
        /** The same repair for trips TripRecorder stored before it had the ceiling (#428). */
        const val KEY_NATIVE_KWH_SANITY_DONE = "native_kwh_sanity_v1_done"
        /** DriveMode trigger value "0" (old "NORMAL") rewritten to the real NORMAL code "3". */
        const val KEY_DRIVEMODE_RULE_MIGRATION = "drivemode_rule_migration_v2"
        /** Trunk trigger value "0" (old "closed") rewritten to the real closed code "2". */
        const val KEY_TRUNK_RULE_MIGRATION = "trunk_rule_migration_v1"
        /** PowerState conditions rewritten to the BYDMate start or gear D, rules needing the car off removed. */
        const val KEY_POWERSTATE_RULE_MIGRATION = "powerstate_rule_migration_v1"
        const val KEY_OPENROUTER_API_KEY = "openrouter_api_key"
        const val KEY_OPENROUTER_MODEL = "openrouter_model"
        /** Exa (api.exa.ai) BYOK for the web_search tool. Blank = openrouter:web_search server tool
         *  (billed from OpenRouter credits); non-blank = Exa. */
        const val KEY_EXA_API_KEY = "exa_api_key"
        // Wave J: multi-provider LLM connections for the voice agent
        /** Legacy key kept only so old backups restore it and LlmConnectionMigration can move it. */
        const val KEY_ZAI_API_KEY = "zai_api_key"
        const val KEY_GOOGLE_API_KEY = "google_api_key"
        const val KEY_GOOGLE_MODEL = "google_model"
        const val KEY_CUSTOM_NAME = "custom_llm_name"
        const val KEY_CUSTOM_BASE_URL = "custom_llm_base_url"
        const val KEY_CUSTOM_API_KEY = "custom_llm_api_key"
        const val KEY_CUSTOM_MODEL = "custom_llm_model"
        /** Optional JSON object merged into every chat-completions body of the custom connection
         *  (e.g. {"thinking": false} to switch off reasoning). Blank = nothing extra. */
        const val KEY_CUSTOM_EXTRA_JSON = "custom_llm_extra_json"
        /** "openrouter" | "google" | "custom"; blank = openrouter (pre-wave-J default). */
        const val KEY_AGENT_PRIMARY_CONN = "agent_primary_conn"
        /** Same values; blank = no fallback. */
        const val KEY_AGENT_FALLBACK_CONN = "agent_fallback_conn"
        /** Per-connection connectivity-check results JSON (device state, excluded from backups). */
        const val KEY_LLM_CONNECTION_CHECKS = "llm_connection_checks"
        const val KEY_ALICE_ENDPOINT = "alice_endpoint"
        const val KEY_ALICE_API_KEY = "alice_api_key"
        const val KEY_ALICE_ENABLED = "alice_enabled"
        /** Передавать живые данные DiPars в A Better Route Planner (Iternio Telemetry API). GPS передаётся только если включён KEY_ABRP_SEND_LOCATION. */
        const val KEY_ABRP_ENABLED = "abrp_telemetry_enabled"
        /** API-ключ приложения Iternio ([abetterrouteplanner.com/resources/api](https://abetterrouteplanner.com/resources/api)). */
        const val KEY_ABRP_API_KEY = "abrp_api_key"
        /** Токен живых данных автомобиля из ABRP. */
        const val KEY_ABRP_USER_TOKEN = "abrp_user_token"
        /** Необязательный код модели автомобиля из библиотеки ABRP. */
        const val KEY_ABRP_CAR_MODEL = "abrp_car_model"
        /**
         * Отправлять GPS-координаты и курс в телеметрию ABRP (opt-in, по умолчанию выкл).
         * Узкий случай: следить за машиной в ABRP с телефона, когда ABRP на головном устройстве
         * не запущен. Если он запущен, он сам читает GPS, и с двумя источниками метка прыгает.
         */
        const val KEY_ABRP_SEND_LOCATION = "abrp_send_location"
        /** Слать тот же JSON телеметрии POST-запросом на свой URL. Работает независимо от ABRP. */
        const val KEY_WEBHOOK_ENABLED = "webhook_enabled"
        /** URL вебхука (http/https). Пустой = вебхук выключен, даже если KEY_WEBHOOK_ENABLED="true". */
        const val KEY_WEBHOOK_URL = "webhook_url"
        /** Необязательный секрет; уходит заголовком `Authorization: Bearer`. */
        const val KEY_WEBHOOK_SECRET = "webhook_secret"
        /** Отправлять GPS-координаты и курс на вебхук (opt-in, по умолчанию выкл). */
        const val KEY_WEBHOOK_SEND_LOCATION = "webhook_send_location"
        /**
         * После обрыва досылать точки, которые не дошли (по умолчанию вкл).
         * Выкл: очередь очищается, новые недошедшие точки не копятся, уходит только свежая.
         */
        const val KEY_WEBHOOK_SEND_ARCHIVE = "webhook_send_archive"
        // Automatic backup (#237). Period = AutoBackupPeriod.key; last_ts = 0 until the first export.
        const val KEY_AUTO_BACKUP_PERIOD = "auto_backup_period"
        const val KEY_AUTO_BACKUP_LAST_TS = "auto_backup_last_ts"
        /** Short Russian text for the Settings status line («отправлен в Telegram», …). */
        const val KEY_AUTO_BACKUP_LAST_RESULT = "auto_backup_last_result"
        /** Absolute path of an exported backup not yet delivered to Telegram; empty = none. */
        const val KEY_AUTO_BACKUP_PENDING_UPLOAD = "auto_backup_pending_upload"
        /** Parts (#238) the automatic and the manual save export: BackupPart ids, comma separated. */
        const val KEY_AUTO_BACKUP_PARTS = "auto_backup_parts"
        const val KEY_MANUAL_BACKUP_PARTS = "manual_backup_parts"
        /** Telegram bot the backups go to: token (secret), private chat id, bot username. */
        const val KEY_TG_BACKUP_TOKEN = "tg_backup_token"
        const val KEY_TG_BACKUP_CHAT_ID = "tg_backup_chat_id"
        const val KEY_TG_BACKUP_BOT_NAME = "tg_backup_bot_name"
        const val KEY_TG_BACKUP_CHAT_NAME = "tg_backup_chat_name"
        /** Power-off Telegram report (3.19): "true" = on, and its ReportField ids, comma separated. */
        const val KEY_TG_REPORT_OFF_ENABLED = "tg_report_off_enabled"
        const val KEY_TG_REPORT_OFF_FIELDS = "tg_report_off_fields"
        /** One-shot flag: the odometer was added to a power-off choice saved before it existed. */
        const val KEY_TG_REPORT_ODOMETER_ADDED = "tg_report_odometer_added"
        /** Telegram reports waiting for the network: a JSON array, see TelegramReporter. */
        const val KEY_TG_REPORT_OUTBOX = "tg_report_outbox"
        /** "true" = a finished log recording goes to the bot by itself (#324). */
        const val KEY_TG_LOG_AUTO_SEND = "tg_log_auto_send"
        const val KEY_DATA_SOURCE = "data_source"
        const val KEY_MAP_TILE_SOURCE = "map_tile_source"
        /** "true" hides the native BYD voice assistant (pm disable-user); default "false". */
        const val KEY_DISABLE_NATIVE_ASSISTANT = "disable_native_assistant"
        /** Confirmed car type (VehicleKindMonitor): "EV" or "HYBRID"; absent until confirmed. */
        const val KEY_VEHICLE_KIND = "vehicle_kind"
        /** The raw words that confirmed it: "hev=…;ev=…;fuel=…". */
        const val KEY_VEHICLE_KIND_EVIDENCE = "vehicle_kind_evidence"
        /** Epoch ms of the confirmation. */
        const val KEY_VEHICLE_KIND_CONFIRMED_AT = "vehicle_kind_confirmed_at"
        const val KEY_LAST_MILEAGE_KM = "last_mileage_km"
        const val KEY_LAST_CAPACITY_KWH = "last_capacity_kwh"
        const val KEY_LAST_STATE_TS = "last_state_ts"
        // ChargingStateStore baseline. Kept separate from the old live-SOC key
        // "last_known_soc" (once overwritten on every DiPars poll) so the
        // cascade detector's pre-charging baseline survives polling and
        // runCatchUp can compute a real SOC delta on cold start.
        const val KEY_CHARGING_BASELINE_SOC = "charging_baseline_soc"
        // Set when runCatchUp saw the gun connected (a charge session is in
        // progress around the stored baseline); cleared once the session is
        // reconstructed or dismissed. Lets a later catch-up create the row
        // even if the odometer moved before the first successful run.
        const val KEY_CHARGE_PENDING = "charge_pending"
        // Persistent ring buffer of recent runCatchUp decisions (CatchUpJournal).
        // Included in the diagnostic dump — logcat rotates out the startup
        // window within minutes on DiLink, so field reports need this.
        const val KEY_CATCHUP_JOURNAL = "catchup_journal"
        /** Comma-separated TechCard ids in the order the driver dragged them into. */
        const val KEY_TECH_CARD_ORDER = "tech_card_order"
        /** Last positive BMS lifetime energy counter (kWh): the cycle count when the car reads none. */
        const val KEY_BMS_LIFETIME_KWH_LAST = "bms_lifetime_kwh_last"
        /** "true" once a card has actually been dragged — hides the reorder hint. */
        const val KEY_TECH_ORDER_HINT_SEEN = "tech_card_order_hint_seen"
        /** The owner's winter and summer tyre-sensor sets, TyreSetsCodec JSON; in the backup with the settings. */
        const val KEY_TYRE_SETS = "tyre_sets"
        /** Comma-separated automation rule ids in the order the driver dragged them into (#249). */
        const val KEY_AUTOMATION_RULE_ORDER = "automation_rule_order"
        const val KEY_MIGRATION_V2_4_17 = "migration_v2_4_17_done"
        const val KEY_INSIGHT_CACHE_V2_MIGRATION_DONE = "insight_cache_v2_migration_done"
        // One-shot migration flag: v2.8.1 — clear stale "DIPLUS" data_source value
        // left from pre-native-stack versions. The DataSource.DIPLUS enum was removed
        // in the native-stack migration; getDataSource() now always returns ENERGYDATA.
        const val KEY_MIGRATION_V281_DATA_SOURCE = "migration_v281_data_source_done"

        // Voice feature keys (also mirrored into SharedPreferences("voice") for SteeringWheelKeyService)
        const val KEY_VOICE_ENABLED = "voice_enabled"
        /** "" = follow app language; "RU" or "EN" to override */
        const val KEY_VOICE_KEYCODE = "voice_keycode"
        /** Other keycodes one press of the voice button sends, comma-separated; "" when none. */
        const val KEY_VOICE_COMPANIONS = "voice_keycode_companions"
        /** Offline TTS for agent replies; also mirrored into SharedPreferences("voice") for VoiceGate. */
        const val KEY_TTS_ENABLED = "tts_enabled"
        // Wave N: online TTS backends (provider selection is wired in a later task)
        const val KEY_MINIMAX_TTS_PROVIDER = "minimax_tts_provider" // "official" | "fal" | "replicate", default "official"
        const val KEY_MINIMAX_TTS_KEY = "minimax_tts_key"

        const val KEY_AGENT_ENABLED = "agent_enabled"

        const val DEFAULT_BATTERY_CAPACITY = "72.9"
        const val DEFAULT_HOME_TARIFF = "0.20"
        const val DEFAULT_DC_TARIFF = "0.73"
        const val DEFAULT_UNITS = "km"
        const val DEFAULT_PRESSURE_UNIT = "bar"
        const val DEFAULT_CURRENCY = "BYN"
        const val DEFAULT_CONSUMPTION_GOOD = "20"
        const val DEFAULT_CONSUMPTION_BAD = "30"
        const val DEFAULT_MAP_TILE_SOURCE = "osm" // "osm" or "amap"
        const val RANGE_CALC_AUTO = "auto"
        const val RANGE_CALC_MANUAL = "manual"
        const val DEFAULT_RANGE_CALC_METHOD = RANGE_CALC_AUTO

        /** Consumption defaults ported from the nordpool1hprices companion app's BYD Atto 3
         *  reference table (kWh/km converted to kWh/100km to match this app's existing
         *  consumption unit). The range-at-100%-SOC column is left empty on purpose: the
         *  Atto 3 figures imply a ~57 kWh pack and would silently override the user's own
         *  battery capacity setting on every other vehicle. */
        fun defaultManualRangeTable(): List<ManualRangePoint> = listOf(
            ManualRangePoint(20, 16.3),
            ManualRangePoint(10, 18.5),
            ManualRangePoint(0, 20.6),
            ManualRangePoint(-10, 25.0),
            ManualRangePoint(-20, 27.2),
        )

        val CURRENCIES = listOf(
            Currency("BYN", "BYN"),
            Currency("RUB", "₽"),
            Currency("UAH", "₴"),
            Currency("KZT", "₸"),
            Currency("AMD", "֏"),
            Currency("AZN", "₼"),
            Currency("GEL", "₾"),
            Currency("USD", "$"),
            Currency("EUR", "€"),
            Currency("PLN", "zł"),
            Currency("CNY", "¥"),
            Currency("UZS", "UZS"),
            Currency("KGS", "сом"),
            Currency("MDL", "MDL"),
            Currency("RON", "lei"),
            Currency("BRL", "R$"),
            Currency("IDR", "Rp"),
        )
        fun resolveCurrency(code: String, customSymbol: String = ""): Currency {
            if (code == CUSTOM_CURRENCY_CODE) {
                val custom = customSymbol.trim().take(CUSTOM_CURRENCY_MAX_CHARS)
                if (custom.isNotEmpty()) return Currency(CUSTOM_CURRENCY_CODE, custom)
            }
            return CURRENCIES.find { it.code == code } ?: CURRENCIES.first()
        }
    }

    data class Currency(val code: String, val symbol: String)

    enum class DataSource { ENERGYDATA }

    /**
     * One row of the user-editable manual range table: consumption (and optionally the
     * vehicle's own 100%-SOC range) at a reference temperature. [ManualRangeCalculator]
     * interpolates between rows for the vehicle's current average battery temperature.
     */
    data class ManualRangePoint(
        val temperatureC: Int,
        val consumptionKwhPer100Km: Double,
        val rangeKmAt100Soc: Double? = null,
    )

    private class CachedEntry(val value: String?)

    private val cache = ConcurrentHashMap<String, CachedEntry>()
    private val keyFlows = ConcurrentHashMap<String, MutableStateFlow<CachedEntry?>>()
    private val writeMutex = Mutex()
    private val tgBackupKeys = listOf(
        KEY_TG_BACKUP_TOKEN, KEY_TG_BACKUP_CHAT_ID, KEY_TG_BACKUP_BOT_NAME, KEY_TG_BACKUP_CHAT_NAME,
    )
    @Volatile private var tgBackupConfigCache: TgBackupConfig? = null
    // Monotonic counter bumped whenever a privacy/destination webhook setting is revoked or
    // changed, so off -> on toggles between 30 s parked ticks still clear buffered GPS points.
    private val webhookResetEpoch = java.util.concurrent.atomic.AtomicLong(0L)

    val currentWebhookResetEpoch: Long get() = webhookResetEpoch.get()

    private suspend fun getRaw(key: String): String? {
        cache[key]?.let { return it.value }
        com.bydmate.app.diagnostics.PerfMetrics.recordSqlRead()
        val loaded = settingsDao.get(key)
        val entry = CachedEntry(loaded)
        val existing = cache.putIfAbsent(key, entry)
        val effective = existing ?: entry
        keyFlows[key]?.compareAndSet(null, effective)
        return effective.value
    }

    /** Non-suspending cache peek: returns null if [key] has not been loaded/written yet. */
    fun peekCachedString(key: String): String? = cache[key]?.value

    /** True when [key] is present in the in-memory cache (even if its stored value is null). */
    fun isKeyCached(key: String): Boolean = cache.containsKey(key)

    suspend fun getString(key: String, default: String): String =
        getRaw(key) ?: default

    fun observeString(key: String): Flow<String?> {
        val state = keyFlows.computeIfAbsent(key) { MutableStateFlow(cache[key]) }
        return state
            .onStart {
                if (state.value == null) {
                    val loaded = getRaw(key)
                    state.compareAndSet(null, CachedEntry(loaded))
                }
            }
            .filterNotNull()
            .map { it.value }
            .distinctUntilChanged()
    }

    suspend fun setString(key: String, value: String) = writeMutex.withLock {
        // NonCancellable keeps Room commit and in-memory cache/flow publication atomic even if the
        // caller's scope (e.g. viewModelScope on screen exit) is cancelled mid-write.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val prevValue = if (key == KEY_WEBHOOK_URL) cache[key]?.value ?: settingsDao.get(key) else null
            com.bydmate.app.diagnostics.PerfMetrics.recordSqlWrite()
            settingsDao.set(SettingEntity(key, value))
            val entry = CachedEntry(value)
            cache[key] = entry
            if (key in tgBackupKeys) tgBackupConfigCache = null
            keyFlows[key]?.value = entry
            // Publish the bumped epoch AFTER cache update so any reader observing the new epoch is
            // guaranteed (via AtomicLong happens-before) to read the updated setting value too.
            if (shouldResetWebhookOutbox(key, prevValue, value)) {
                webhookResetEpoch.incrementAndGet()
            }
        }
    }

    /** Writes all key/value pairs in one Room transaction (all or nothing). */
    suspend fun setStrings(values: Map<String, String>) {
        if (values.isEmpty()) return
        writeMutex.withLock {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                val prevUrl = if (KEY_WEBHOOK_URL in values) {
                    cache[KEY_WEBHOOK_URL]?.value ?: settingsDao.get(KEY_WEBHOOK_URL)
                } else null
                com.bydmate.app.diagnostics.PerfMetrics.recordSqlWrite()
                settingsDao.setAll(values.map { (k, v) -> SettingEntity(k, v) })
                var shouldBumpEpoch = false
                for ((k, v) in values) {
                    val entry = CachedEntry(v)
                    cache[k] = entry
                    keyFlows[k]?.value = entry
                    val prev = if (k == KEY_WEBHOOK_URL) prevUrl else null
                    if (shouldResetWebhookOutbox(k, prev, v)) shouldBumpEpoch = true
                }
                if (values.keys.any { it in tgBackupKeys }) tgBackupConfigCache = null
                if (shouldBumpEpoch) webhookResetEpoch.incrementAndGet()
            }
        }
    }

    suspend fun getBatteryCapacity(): Double =
        getString(KEY_BATTERY_CAPACITY, DEFAULT_BATTERY_CAPACITY).parseNumericSetting() ?: 72.9

    /** User-configured hybrid fuel tank volume in liters, or null when unset or invalid. */
    suspend fun getFuelTankLiters(): Double? =
        FuelTankMath.parseTankLiters(getString(KEY_FUEL_TANK_LITERS, ""))

    /** Reactive stream of the user-configured hybrid fuel tank volume in liters (null when unset/invalid). */
    fun observeFuelTankLiters(): Flow<Double?> =
        observeString(KEY_FUEL_TANK_LITERS).map { FuelTankMath.parseTankLiters(it) }

    /**
     * Reactive hybrid fuel tank volume that subscribes to storage only while [kindFlow] is
     * [VehicleKind.HYBRID], avoiding unnecessary SQLite reads on EV/UNKNOWN and emitting null
     * on error or whenever the vehicle kind leaves HYBRID.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeFuelTankLitersFor(kindFlow: Flow<VehicleKind>): Flow<Double?> =
        kindFlow
            .map { it == VehicleKind.HYBRID }
            .distinctUntilChanged()
            .flatMapLatest { isHybrid ->
                if (isHybrid) observeFuelTankLiters().catch { emit(null) } else flowOf(null)
            }

    suspend fun getHomeTariff(): Double =
        getString(KEY_HOME_TARIFF, DEFAULT_HOME_TARIFF).parseNumericSetting() ?: 0.20

    suspend fun getDcTariff(): Double =
        getString(KEY_DC_TARIFF, DEFAULT_DC_TARIFF).parseNumericSetting() ?: 0.73

    suspend fun getCurrency(): Currency {
        val code = getString(KEY_CURRENCY, DEFAULT_CURRENCY)
        val custom = if (code == CUSTOM_CURRENCY_CODE) getString(KEY_CURRENCY_CUSTOM, "") else ""
        return resolveCurrency(code, custom)
    }

    /** Saves a user-defined currency symbol (trimmed, capped at [CUSTOM_CURRENCY_MAX_CHARS]); blank returns false and changes nothing. */
    suspend fun setCustomCurrency(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        setStrings(mapOf(
            KEY_CURRENCY to CUSTOM_CURRENCY_CODE,
            KEY_CURRENCY_CUSTOM to trimmed.take(CUSTOM_CURRENCY_MAX_CHARS),
        ))
        return true
    }

    suspend fun getCurrencySymbol(): String = getCurrency().symbol

    suspend fun getTyrePressureUnit(): TyrePressureUnit.Unit =
        TyrePressureUnit.fromSetting(getString(KEY_PRESSURE_UNIT, DEFAULT_PRESSURE_UNIT))

    suspend fun getTripCostTariffKey(): String =
        getString(KEY_TRIP_COST_TARIFF, "home")

    /**
     * Mirrors the period in force today into the three flat tariff keys. Nothing reads a
     * period directly except [com.bydmate.app.domain.cost.CostCalculator]; the Welcome
     * Wizard and every pre-period reader keep working off these keys.
     */
    suspend fun mirrorCurrentTariffPeriod(homeRate: Double, dcRate: Double, tripRule: String) =
        setStrings(mapOf(
            KEY_HOME_TARIFF to homeRate.toString(),
            KEY_DC_TARIFF to dcRate.toString(),
            KEY_TRIP_COST_TARIFF to tripRule,
        ))

    /** Live (good, bad) pair for UI coloring. Emits on every Settings edit. */
    fun observeConsumptionThresholds(): Flow<Pair<Double, Double>> = combine(
        observeString(KEY_CONSUMPTION_GOOD).map {
            it?.parseNumericSetting() ?: DEFAULT_CONSUMPTION_GOOD.toDouble()
        },
        observeString(KEY_CONSUMPTION_BAD).map {
            it?.parseNumericSetting() ?: DEFAULT_CONSUMPTION_BAD.toDouble()
        },
    ) { good, bad -> good to bad }

    suspend fun getCustomConsumptionGoodThreshold(): Double? =
        getRaw(KEY_CONSUMPTION_GOOD)?.parseNumericSetting()

    suspend fun getCustomConsumptionBadThreshold(): Double? =
        getRaw(KEY_CONSUMPTION_BAD)?.parseNumericSetting()

    suspend fun getRangeCalcMethod(): String =
        getString(KEY_RANGE_CALC_METHOD, DEFAULT_RANGE_CALC_METHOD)

    suspend fun setRangeCalcMethod(value: String) =
        setString(KEY_RANGE_CALC_METHOD, value)

    private fun manualRangePointToJson(p: ManualRangePoint): JSONObject = JSONObject().apply {
        put("temperatureC", p.temperatureC)
        put("consumptionKwhPer100Km", p.consumptionKwhPer100Km)
        put("rangeKmAt100Soc", p.rangeKmAt100Soc ?: JSONObject.NULL)
    }

    private fun manualRangePointFromJson(o: JSONObject): ManualRangePoint = ManualRangePoint(
        temperatureC = o.getInt("temperatureC"),
        consumptionKwhPer100Km = o.getDouble("consumptionKwhPer100Km"),
        rangeKmAt100Soc = if (o.isNull("rangeKmAt100Soc")) null else o.getDouble("rangeKmAt100Soc"),
    )

    suspend fun getManualRangeTable(): List<ManualRangePoint> {
        val raw = getString(KEY_MANUAL_RANGE_TABLE, "")
        if (raw.isBlank()) return defaultManualRangeTable()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i -> manualRangePointFromJson(arr.getJSONObject(i)) }
                .ifEmpty { defaultManualRangeTable() }
        } catch (_: Exception) {
            defaultManualRangeTable()
        }
    }

    suspend fun setManualRangeTable(points: List<ManualRangePoint>) {
        val arr = JSONArray()
        points.sortedByDescending { it.temperatureC }.forEach { arr.put(manualRangePointToJson(it)) }
        setString(KEY_MANUAL_RANGE_TABLE, arr.toString())
    }

    suspend fun resetManualRangeTable() = setManualRangeTable(defaultManualRangeTable())

    suspend fun getLastEnergyImportTs(): Long =
        getString(KEY_LAST_ENERGYDATA_IMPORT_TS, "0").toLongOrNull() ?: 0L

    suspend fun setLastEnergyImportTs(ts: Long) =
        setString(KEY_LAST_ENERGYDATA_IMPORT_TS, ts.toString())

    suspend fun isSetupCompleted(): Boolean =
        getString(KEY_SETUP_COMPLETED, "false") == "true"

    suspend fun setSetupCompleted() {
        setString(KEY_SETUP_COMPLETED, "true")
        localePreferences.markSetupCompletedMirror()  // sync mirror
    }

    suspend fun isDedupCleanupDone(): Boolean =
        getString(KEY_DEDUP_CLEANUP_DONE, "false") == "true"

    suspend fun setDedupCleanupDone() =
        setString(KEY_DEDUP_CLEANUP_DONE, "true")

    suspend fun isEnergyIdsRecycled(): Boolean =
        getString(KEY_ENERGY_IDS_RECYCLED, "false") == "true"

    suspend fun setEnergyIdsRecycled() =
        setString(KEY_ENERGY_IDS_RECYCLED, "true")

    suspend fun isIdleDrainCleanupDone(): Boolean =
        getString(KEY_IDLE_DRAIN_CLEANUP_DONE, "false") == "true"

    suspend fun setIdleDrainCleanupDone() =
        setString(KEY_IDLE_DRAIN_CLEANUP_DONE, "true")

    suspend fun isConsumptionRecalcDone(): Boolean =
        getString(KEY_CONSUMPTION_RECALC_DONE, "false") == "true"

    suspend fun setConsumptionRecalcDone() =
        setString(KEY_CONSUMPTION_RECALC_DONE, "true")

    suspend fun isEnergyKwhSanityDone(): Boolean =
        getString(KEY_ENERGY_KWH_SANITY_DONE, "false") == "true"

    suspend fun setEnergyKwhSanityDone() =
        setString(KEY_ENERGY_KWH_SANITY_DONE, "true")

    suspend fun isNativeKwhSanityDone(): Boolean =
        getString(KEY_NATIVE_KWH_SANITY_DONE, "false") == "true"

    suspend fun setNativeKwhSanityDone() =
        setString(KEY_NATIVE_KWH_SANITY_DONE, "true")

    suspend fun getMapTileSource(): String =
        getString(KEY_MAP_TILE_SOURCE, DEFAULT_MAP_TILE_SOURCE)

    suspend fun setMapTileSource(source: String) =
        setString(KEY_MAP_TILE_SOURCE, source)

    suspend fun isIdleDrainV2CleanupDone(): Boolean =
        getString(KEY_IDLE_DRAIN_V2_CLEANUP, "false") == "true"

    suspend fun setIdleDrainV2CleanupDone() =
        setString(KEY_IDLE_DRAIN_V2_CLEANUP, "true")

    suspend fun isDriveModeRuleMigrationDone(): Boolean =
        getString(KEY_DRIVEMODE_RULE_MIGRATION, "false") == "true"

    suspend fun setDriveModeRuleMigrationDone() =
        setString(KEY_DRIVEMODE_RULE_MIGRATION, "true")

    suspend fun isTrunkRuleMigrationDone(): Boolean =
        getString(KEY_TRUNK_RULE_MIGRATION, "false") == "true"

    suspend fun setTrunkRuleMigrationDone() =
        setString(KEY_TRUNK_RULE_MIGRATION, "true")

    suspend fun isPowerStateRuleMigrationDone(): Boolean =
        getString(KEY_POWERSTATE_RULE_MIGRATION, "false") == "true"

    suspend fun setPowerStateRuleMigrationDone() =
        setString(KEY_POWERSTATE_RULE_MIGRATION, "true")

    suspend fun getDataSource(): DataSource = DataSource.ENERGYDATA

    suspend fun getChargingBaselineSoc(): Int? =
        getString(KEY_CHARGING_BASELINE_SOC, "").toIntOrNull()

    suspend fun getChargePending(): Boolean =
        getString(KEY_CHARGE_PENDING, "") == "true"

    suspend fun setChargePending(pending: Boolean) =
        setString(KEY_CHARGE_PENDING, pending.toString())

    suspend fun getLastMileageKm(): Float? =
        getString(KEY_LAST_MILEAGE_KM, "").toFloatOrNull()

    suspend fun getLastCapacityKwh(): Float? =
        getString(KEY_LAST_CAPACITY_KWH, "").toFloatOrNull()

    suspend fun getBmsLifetimeKwhLast(): Float? =
        getString(KEY_BMS_LIFETIME_KWH_LAST, "").toFloatOrNull()?.takeIf { it > 0f }

    suspend fun setBmsLifetimeKwhLast(kwh: Float) {
        if (kwh > 0f) setString(KEY_BMS_LIFETIME_KWH_LAST, kwh.toString())
    }

    suspend fun getLastStateTs(): Long =
        getString(KEY_LAST_STATE_TS, "0").toLongOrNull() ?: 0L

    /** Trip 1/2 dashboard counter anchors (n = 1 or 2). Generic settings rows, no migration. */
    suspend fun getTripResetState(n: Int): TripResetState = TripResetState(
        resetTs = getString("trip${n}_reset_ts", "0").toLongOrNull() ?: 0L,
        corrKm = getString("trip${n}_corr_km", "0").toDoubleOrNull() ?: 0.0,
        corrKwh = getString("trip${n}_corr_kwh", "0").toDoubleOrNull() ?: 0.0,
        corrMs = getString("trip${n}_corr_ms", "0").toLongOrNull() ?: 0L,
        excludeStraddling = getString("trip${n}_corr_excl", "0") == "1",
        unrecordedLandedKwh = getString("trip${n}_corr_unrec_kwh", "0").toDoubleOrNull() ?: 0.0,
    )

    /** All 6 keys written in a single Room transaction so a process kill cannot
     *  leave a partial anchor (e.g. resetTs updated but corrMs stale). */
    suspend fun setTripResetState(n: Int, state: TripResetState) = setStrings(mapOf(
        "trip${n}_reset_ts" to state.resetTs.toString(),
        "trip${n}_corr_km" to state.corrKm.toString(),
        "trip${n}_corr_kwh" to state.corrKwh.toString(),
        "trip${n}_corr_ms" to state.corrMs.toString(),
        "trip${n}_corr_excl" to if (state.excludeStraddling) "1" else "0",
        "trip${n}_corr_unrec_kwh" to state.unrecordedLandedKwh.toString(),
    ))

    /** Trip 1/2 auto-reset after charging (#235); unknown or absent value = OFF. */
    suspend fun getTripAutoResetMode(n: Int): TripAutoResetMode =
        TripAutoResetMode.fromKey(getRaw("trip${n}_auto_reset"))

    suspend fun setTripAutoResetMode(n: Int, mode: TripAutoResetMode) =
        setString("trip${n}_auto_reset", mode.key)

    fun observeTripAutoResetMode(n: Int): Flow<TripAutoResetMode> =
        observeString("trip${n}_auto_reset").map { TripAutoResetMode.fromKey(it) }

    /** «Разъём для зарядки»; unknown or absent value = GB/T. */
    suspend fun getChargeConnector(): ChargeConnector =
        ChargeConnector.fromKey(getRaw(KEY_CHARGE_CONNECTOR))

    suspend fun setChargeConnector(connector: ChargeConnector) =
        setString(KEY_CHARGE_CONNECTOR, connector.key)

    // --- Automatic backup (#237) ---

    suspend fun getAutoBackupPeriod(): AutoBackupPeriod =
        AutoBackupPeriod.fromKey(getRaw(KEY_AUTO_BACKUP_PERIOD))

    suspend fun setAutoBackupPeriod(period: AutoBackupPeriod) =
        setString(KEY_AUTO_BACKUP_PERIOD, period.key)

    fun observeAutoBackupPeriod(): Flow<AutoBackupPeriod> =
        observeString(KEY_AUTO_BACKUP_PERIOD).map { AutoBackupPeriod.fromKey(it) }

    suspend fun getAutoBackupLastTs(): Long =
        getString(KEY_AUTO_BACKUP_LAST_TS, "0").toLongOrNull() ?: 0L

    suspend fun setAutoBackupLastTs(ts: Long) =
        setString(KEY_AUTO_BACKUP_LAST_TS, ts.toString())

    fun observeAutoBackupLastTs(): Flow<Long> =
        observeString(KEY_AUTO_BACKUP_LAST_TS).map { it?.toLongOrNull() ?: 0L }

    suspend fun getAutoBackupLastResult(): String =
        getString(KEY_AUTO_BACKUP_LAST_RESULT, "")

    suspend fun setAutoBackupLastResult(result: String) =
        setString(KEY_AUTO_BACKUP_LAST_RESULT, result)

    fun observeAutoBackupLastResult(): Flow<String> =
        observeString(KEY_AUTO_BACKUP_LAST_RESULT).map { it.orEmpty() }

    suspend fun getAutoBackupPendingUpload(): String =
        getString(KEY_AUTO_BACKUP_PENDING_UPLOAD, "")

    suspend fun setAutoBackupPendingUpload(path: String) =
        setString(KEY_AUTO_BACKUP_PENDING_UPLOAD, path)

    suspend fun getAutoBackupParts(): Set<BackupPart> =
        BackupPart.parseCsv(getRaw(KEY_AUTO_BACKUP_PARTS))

    suspend fun setAutoBackupParts(parts: Set<BackupPart>) =
        setString(KEY_AUTO_BACKUP_PARTS, BackupPart.toCsv(parts))

    fun observeAutoBackupParts(): Flow<Set<BackupPart>> =
        observeString(KEY_AUTO_BACKUP_PARTS).map { BackupPart.parseCsv(it) }

    suspend fun getManualBackupParts(): Set<BackupPart> =
        BackupPart.parseCsv(getRaw(KEY_MANUAL_BACKUP_PARTS))

    suspend fun setManualBackupParts(parts: Set<BackupPart>) =
        setString(KEY_MANUAL_BACKUP_PARTS, BackupPart.toCsv(parts))

    suspend fun getTgBackupToken(): String =
        getString(KEY_TG_BACKUP_TOKEN, "")

    suspend fun getTgBackupChatId(): Long? =
        getString(KEY_TG_BACKUP_CHAT_ID, "").toLongOrNull()

    suspend fun getTgBackupBotName(): String =
        getString(KEY_TG_BACKUP_BOT_NAME, "")

    /** Token, chat and names read in one query, cached atomically under [writeMutex]. */
    suspend fun getTgBackupConfig(): TgBackupConfig {
        tgBackupConfigCache?.let { return it }
        return writeMutex.withLock {
            tgBackupConfigCache?.let { return@withLock it }
            com.bydmate.app.diagnostics.PerfMetrics.recordSqlRead()
            val values = settingsDao.getMany(tgBackupKeys).associate { it.key to it.value.orEmpty() }
            TgBackupConfig(
                token = values[KEY_TG_BACKUP_TOKEN].orEmpty(),
                chatId = values[KEY_TG_BACKUP_CHAT_ID]?.toLongOrNull(),
                botName = values[KEY_TG_BACKUP_BOT_NAME].orEmpty(),
                chatName = values[KEY_TG_BACKUP_CHAT_NAME].orEmpty(),
            ).also { tgBackupConfigCache = it }
        }
    }

    /** A checked bot in one transaction, so a half-checked token never pairs with an old chat. */
    suspend fun saveTgBackup(token: String, botName: String, chatId: Long?, chatName: String) = setStrings(mapOf(
        KEY_TG_BACKUP_TOKEN to token,
        KEY_TG_BACKUP_BOT_NAME to botName,
        KEY_TG_BACKUP_CHAT_ID to (chatId?.toString() ?: ""),
        KEY_TG_BACKUP_CHAT_NAME to chatName,
    ))

    /** «Отключить»: forgets the bot in one transaction. */
    suspend fun clearTgBackup() = saveTgBackup("", "", null, "")

    suspend fun isTgReportOffEnabled(): Boolean = getString(KEY_TG_REPORT_OFF_ENABLED, "false") == "true"

    suspend fun setTgReportOffEnabled(enabled: Boolean) = setString(KEY_TG_REPORT_OFF_ENABLED, enabled.toString())

    fun observeTgReportOffEnabled(): Flow<Boolean> = observeString(KEY_TG_REPORT_OFF_ENABLED).map { it == "true" }

    suspend fun getTgReportOffFields(): Set<ReportField> = ReportField.parseCsv(getRaw(KEY_TG_REPORT_OFF_FIELDS))

    suspend fun setTgReportOffFields(fields: Set<ReportField>) =
        setString(KEY_TG_REPORT_OFF_FIELDS, ReportField.toCsv(fields))

    fun observeTgReportOffFields(): Flow<Set<ReportField>> =
        observeString(KEY_TG_REPORT_OFF_FIELDS).map { ReportField.parseCsv(it) }

    /**
     * One-shot (3.19.1): a power-off choice saved before the odometer existed gets it once; an
     * install with no saved choice already has it through [ReportField.DEFAULT]. Rules keep theirs.
     */
    suspend fun addTgReportOdometerOnce() {
        if (getString(KEY_TG_REPORT_ODOMETER_ADDED, "false") == "true") return
        getRaw(KEY_TG_REPORT_OFF_FIELDS)?.let { setTgReportOffFields(ReportField.parseCsv(it) + ReportField.ODOMETER) }
        setString(KEY_TG_REPORT_ODOMETER_ADDED, "true")
    }

    suspend fun getTgReportOutbox(): String = getString(KEY_TG_REPORT_OUTBOX, "")

    suspend fun setTgReportOutbox(json: String) = setString(KEY_TG_REPORT_OUTBOX, json)

    suspend fun isTgLogAutoSendEnabled(): Boolean = getString(KEY_TG_LOG_AUTO_SEND, "false") == "true"

    suspend fun setTgLogAutoSendEnabled(enabled: Boolean) = setString(KEY_TG_LOG_AUTO_SEND, enabled.toString())

    fun observeTgLogAutoSendEnabled(): Flow<Boolean> = observeString(KEY_TG_LOG_AUTO_SEND).map { it == "true" }

    suspend fun getTechCardOrder(): String =
        getString(KEY_TECH_CARD_ORDER, "")

    suspend fun setTechCardOrder(ids: String) =
        setString(KEY_TECH_CARD_ORDER, ids)

    suspend fun getTyreSets(): String =
        getString(KEY_TYRE_SETS, "")

    suspend fun setTyreSets(json: String) =
        setString(KEY_TYRE_SETS, json)

    suspend fun isTechOrderHintSeen(): Boolean =
        getString(KEY_TECH_ORDER_HINT_SEEN, "false") == "true"

    suspend fun setTechOrderHintSeen() =
        setString(KEY_TECH_ORDER_HINT_SEEN, "true")

    suspend fun getAutomationRuleOrder(): String =
        getString(KEY_AUTOMATION_RULE_ORDER, "")

    suspend fun setAutomationRuleOrder(ids: String) =
        setString(KEY_AUTOMATION_RULE_ORDER, ids)

    suspend fun isMigrationV2_4_17Done(): Boolean =
        getString(KEY_MIGRATION_V2_4_17, "false") == "true"

    suspend fun setMigrationV2_4_17Done() =
        setString(KEY_MIGRATION_V2_4_17, "true")

    suspend fun isInsightCacheV2MigrationDone(): Boolean =
        getString(KEY_INSIGHT_CACHE_V2_MIGRATION_DONE, "false") == "true"

    suspend fun setInsightCacheV2MigrationDone() =
        setString(KEY_INSIGHT_CACHE_V2_MIGRATION_DONE, "true")

    // --- Voice settings ---

    suspend fun isVoiceEnabled(): Boolean =
        getString(KEY_VOICE_ENABLED, "false") == "true"

    suspend fun setVoiceEnabled(enabled: Boolean) =
        setString(KEY_VOICE_ENABLED, enabled.toString())

    suspend fun getVoiceKeycode(): Int =
        getString(KEY_VOICE_KEYCODE, "").toIntOrNull() ?: 0

    suspend fun setVoiceKeycode(keycode: Int) =
        setString(KEY_VOICE_KEYCODE, keycode.toString())

    suspend fun isTtsEnabled(): Boolean =
        getString(KEY_TTS_ENABLED, "false") == "true"

    suspend fun setTtsEnabled(enabled: Boolean) =
        setString(KEY_TTS_ENABLED, enabled.toString())

    suspend fun isAgentEnabled(): Boolean = getString(KEY_AGENT_ENABLED, "false") == "true"
    suspend fun setAgentEnabled(enabled: Boolean) = setString(KEY_AGENT_ENABLED, enabled.toString())

    /**
     * One-shot: if KEY_DATA_SOURCE is still "DIPLUS" (persisted by a pre-native-stack
     * version), overwrite it to "ENERGYDATA". The DIPLUS enum value was removed in
     * the native-stack migration; leaving the stale string in storage is harmless but
     * confusing for future readers.
     */
    suspend fun migrateDataSourceIfNeeded() {
        if (getString(KEY_MIGRATION_V281_DATA_SOURCE, "false") == "true") return
        val stored = getString(KEY_DATA_SOURCE, "")
        if (stored == "DIPLUS") {
            setString(KEY_DATA_SOURCE, "ENERGYDATA")
        }
        setString(KEY_MIGRATION_V281_DATA_SOURCE, "true")
    }
}

private fun shouldResetWebhookOutbox(key: String, prevValue: String?, newValue: String): Boolean = when (key) {
    SettingsRepository.KEY_WEBHOOK_ENABLED,
    SettingsRepository.KEY_WEBHOOK_SEND_ARCHIVE,
    SettingsRepository.KEY_WEBHOOK_SEND_LOCATION -> newValue != "true"
    SettingsRepository.KEY_WEBHOOK_URL -> prevValue != null && prevValue.trim() != newValue.trim()
    else -> false
}
