package com.bydmate.app.data.repository

import com.bydmate.app.data.backup.AutoBackupPeriod
import com.bydmate.app.data.backup.BackupPart
import com.bydmate.app.data.backup.TgBackupConfig
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.telegram.ReportField
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.trips.TripAutoResetMode
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.data.trips.HybridTripReset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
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
        /** Step 7B must restore these keys with TABLES for each counter. */
        fun tripResetKeys(n: Int): List<String> = TripResetKey.entries.map { it.key(n) }

        const val KEY_BATTERY_CAPACITY = "battery_capacity_kwh"
        const val KEY_HOME_TARIFF = "home_tariff"
        const val KEY_DC_TARIFF = "dc_tariff"
        const val KEY_UNITS = "units" // "km" or "miles"
        const val KEY_CURRENCY = "currency" // "BYN", "RUB", "USD", "EUR", "CNY"
        /** The car's charging connector the voice agent filters stations by (ChargeConnector.key). */
        const val KEY_CHARGE_CONNECTOR = "charge_connector"
        const val KEY_TRIP_COST_TARIFF = "trip_cost_tariff" // "home", "dc", or numeric
        const val KEY_CONSUMPTION_GOOD = "consumption_good_threshold"
        const val KEY_CONSUMPTION_BAD = "consumption_bad_threshold"
        /** "auto" (historical/live blend, default) or "manual" (user temperature table). */
        const val KEY_RANGE_CALC_METHOD = "range_calc_method"
        const val KEY_MANUAL_RANGE_TABLE = "manual_range_table_json"
        const val KEY_LAST_KNOWN_SOC = "last_known_soc"
        const val KEY_LAST_SOC_TIMESTAMP = "last_soc_timestamp"
        const val KEY_LAST_ENERGYDATA_IMPORT_TS = "last_energydata_import_ts"
        const val KEY_SETUP_COMPLETED = "setup_completed"
        const val KEY_DEDUP_CLEANUP_DONE = "dedup_cleanup_done"
        const val KEY_IDLE_DRAIN_CLEANUP_DONE = "idle_drain_cleanup_done"
        const val KEY_CONSUMPTION_RECALC_DONE = "consumption_recalc_done"
        const val KEY_IDLE_DRAIN_V2_CLEANUP = "idle_drain_v2_cleanup"
        /** One-time repair of trips holding an impossible energydata kWh value. */
        const val KEY_ENERGY_KWH_SANITY_DONE = "energydata_kwh_sanity_v1_done"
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
        const val KEY_ZAI_API_KEY = "zai_api_key"
        const val KEY_CUSTOM_NAME = "custom_llm_name"
        const val KEY_CUSTOM_BASE_URL = "custom_llm_base_url"
        const val KEY_CUSTOM_API_KEY = "custom_llm_api_key"
        const val KEY_CUSTOM_MODEL = "custom_llm_model"
        /** Optional JSON object merged into every chat-completions body of the custom connection
         *  (e.g. {"thinking": false} to switch off reasoning). Blank = nothing extra. */
        const val KEY_CUSTOM_EXTRA_JSON = "custom_llm_extra_json"
        /** "openrouter" | "zai" | "custom"; blank = openrouter (pre-wave-J default). */
        const val KEY_AGENT_PRIMARY_CONN = "agent_primary_conn"
        /** Same values; blank = no fallback. */
        const val KEY_AGENT_FALLBACK_CONN = "agent_fallback_conn"
        const val KEY_ALICE_ENDPOINT = "alice_endpoint"
        const val KEY_ALICE_API_KEY = "alice_api_key"
        const val KEY_ALICE_ENABLED = "alice_enabled"
        /** Send live DiPars data to A Better Route Planner (Iternio Telemetry API). GPS is sent only when KEY_ABRP_SEND_LOCATION is enabled. */
        const val KEY_ABRP_ENABLED = "abrp_telemetry_enabled"
        /** Iternio application API key ([abetterrouteplanner.com/resources/api](https://abetterrouteplanner.com/resources/api)). */
        const val KEY_ABRP_API_KEY = "abrp_api_key"
        /** Token for live car data from ABRP. */
        const val KEY_ABRP_USER_TOKEN = "abrp_user_token"
        /** Optional car model code from the ABRP catalog. */
        const val KEY_ABRP_CAR_MODEL = "abrp_car_model"
        /**
         * Send GPS coordinates and heading in ABRP telemetry (opt-in, disabled by default).
         * Narrow use case: track the car in ABRP from a phone when ABRP is not running on the head
         * unit. When it is running, it reads GPS itself and the marker jumps between two sources.
         */
        const val KEY_ABRP_SEND_LOCATION = "abrp_send_location"
        /** Post the same telemetry JSON to a custom URL. Works independently of ABRP. */
        const val KEY_WEBHOOK_ENABLED = "webhook_enabled"
        /** Webhook URL (http/https). Empty disables the webhook even when KEY_WEBHOOK_ENABLED="true". */
        const val KEY_WEBHOOK_URL = "webhook_url"
        /** Optional secret, sent as `Authorization: Bearer`. */
        const val KEY_WEBHOOK_SECRET = "webhook_secret"
        /** Send GPS coordinates and heading to the webhook (opt-in, disabled by default). */
        const val KEY_WEBHOOK_SEND_LOCATION = "webhook_send_location"
        // Automatic backup (#237). Period = AutoBackupPeriod.key; last_ts = 0 until the first export.
        const val KEY_AUTO_BACKUP_PERIOD = "auto_backup_period"
        const val KEY_AUTO_BACKUP_LAST_TS = "auto_backup_last_ts"
        /** Short Russian text for the Settings status line («wysłany w Telegram», …). */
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
        const val KEY_AUTOSERVICE_ENABLED = "autoservice_enabled"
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
        // ChargingStateStore baseline. Kept separate from KEY_LAST_KNOWN_SOC
        // (which TrackingService overwrites on every DiPars poll) so the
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
        /** "true" once a card has actually been dragged — hides the reorder hint. */
        const val KEY_TECH_ORDER_HINT_SEEN = "tech_card_order_hint_seen"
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
        // legacy, unused since field-fix wave (agent uses KEY_OPENROUTER_MODEL)
        const val KEY_AGENT_MODEL = "agent_model"

        const val DEFAULT_BATTERY_CAPACITY = "72.9"
        const val DEFAULT_HOME_TARIFF = "0.20"
        const val DEFAULT_DC_TARIFF = "0.73"
        const val DEFAULT_UNITS = "km"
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
            Currency("USD", "$"),
            Currency("EUR", "€"),
            Currency("PLN", "zł"),
            Currency("CNY", "¥"),
            Currency("UZS", "UZS"),
            Currency("KGS", "сом"),
        )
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

    suspend fun getString(key: String, default: String): String =
        settingsDao.get(key) ?: default

    fun observeString(key: String): Flow<String?> = settingsDao.observe(key)

    suspend fun setString(key: String, value: String) =
        settingsDao.set(SettingEntity(key, value))

    /** Writes all key/value pairs in one Room transaction (all or nothing). */
    suspend fun setStrings(values: Map<String, String>) =
        settingsDao.setAll(values.map { (k, v) -> SettingEntity(k, v) })

    suspend fun getBatteryCapacity(): Double =
        getString(KEY_BATTERY_CAPACITY, DEFAULT_BATTERY_CAPACITY).parseNumericSetting() ?: 72.9

    suspend fun getHomeTariff(): Double =
        getString(KEY_HOME_TARIFF, DEFAULT_HOME_TARIFF).parseNumericSetting() ?: 0.20

    suspend fun getDcTariff(): Double =
        getString(KEY_DC_TARIFF, DEFAULT_DC_TARIFF).parseNumericSetting() ?: 0.73

    suspend fun getCurrency(): Currency {
        val code = getString(KEY_CURRENCY, DEFAULT_CURRENCY)
        return CURRENCIES.find { it.code == code } ?: CURRENCIES.first()
    }

    suspend fun getCurrencySymbol(): String = getCurrency().symbol

    suspend fun getTripCostTariff(): Double {
        val raw = getString(KEY_TRIP_COST_TARIFF, "home")
        return when (raw) {
            "home" -> getHomeTariff()
            "dc" -> getDcTariff()
            else -> raw.parseNumericSetting() ?: getHomeTariff()
        }
    }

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

    suspend fun getConsumptionGoodThreshold(): Double =
        getString(KEY_CONSUMPTION_GOOD, DEFAULT_CONSUMPTION_GOOD).parseNumericSetting() ?: 20.0

    suspend fun getConsumptionBadThreshold(): Double =
        getString(KEY_CONSUMPTION_BAD, DEFAULT_CONSUMPTION_BAD).parseNumericSetting() ?: 30.0

    /** Live (good, bad) pair for UI coloring. Emits on every Settings edit. */
    fun observeConsumptionThresholds(): Flow<Pair<Double, Double>> = combine(
        observeString(KEY_CONSUMPTION_GOOD).map {
            it?.parseNumericSetting() ?: DEFAULT_CONSUMPTION_GOOD.toDouble()
        },
        observeString(KEY_CONSUMPTION_BAD).map {
            it?.parseNumericSetting() ?: DEFAULT_CONSUMPTION_BAD.toDouble()
        },
    ) { good, bad -> good to bad }

    suspend fun getRangeCalcMethod(): String =
        getString(KEY_RANGE_CALC_METHOD, DEFAULT_RANGE_CALC_METHOD)

    suspend fun setRangeCalcMethod(value: String) =
        setString(KEY_RANGE_CALC_METHOD, value)

    fun observeRangeCalcMethod(): Flow<String> =
        observeString(KEY_RANGE_CALC_METHOD).map { it ?: DEFAULT_RANGE_CALC_METHOD }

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

    suspend fun saveLastKnownSoc(soc: Int) {
        setString(KEY_LAST_KNOWN_SOC, soc.toString())
        setString(KEY_LAST_SOC_TIMESTAMP, System.currentTimeMillis().toString())
    }

    suspend fun getLastKnownSoc(): Int? =
        getString(KEY_LAST_KNOWN_SOC, "").toIntOrNull()

    suspend fun getLastSocTimestamp(): Long =
        getString(KEY_LAST_SOC_TIMESTAMP, "0").toLongOrNull() ?: 0L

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

    fun observeDataSource(): Flow<String?> = observeString(KEY_DATA_SOURCE)

    suspend fun getChargingBaselineSoc(): Int? =
        getString(KEY_CHARGING_BASELINE_SOC, "").toIntOrNull()

    suspend fun setChargingBaselineSoc(soc: Int) =
        setString(KEY_CHARGING_BASELINE_SOC, soc.toString())

    suspend fun getChargePending(): Boolean =
        getString(KEY_CHARGE_PENDING, "") == "true"

    suspend fun setChargePending(pending: Boolean) =
        setString(KEY_CHARGE_PENDING, pending.toString())

    suspend fun getLastMileageKm(): Float? =
        getString(KEY_LAST_MILEAGE_KM, "").toFloatOrNull()

    suspend fun setLastMileageKm(km: Float?) =
        setString(KEY_LAST_MILEAGE_KM, km?.toString() ?: "")

    suspend fun getLastCapacityKwh(): Float? =
        getString(KEY_LAST_CAPACITY_KWH, "").toFloatOrNull()

    suspend fun setLastCapacityKwh(kwh: Float?) =
        setString(KEY_LAST_CAPACITY_KWH, kwh?.toString() ?: "")

    suspend fun getLastStateTs(): Long =
        getString(KEY_LAST_STATE_TS, "0").toLongOrNull() ?: 0L

    suspend fun setLastStateTs(ts: Long) =
        setString(KEY_LAST_STATE_TS, ts.toString())

    private enum class TripResetKey(val suffix: String) {
        RESET_TS("reset_ts"), DISTANCE("corr_km"), ELECTRICITY("corr_kwh"), DURATION("corr_ms"),
        EXCLUDE("corr_excl"), CUT("usage_cut_v1"), CHARGE_ID("last_charge_id"), CHARGE_END("last_charge_end_ts"),
        USAGE_RESET_TS("usage_reset_ts"), WHOLE_DRIVE("usage_whole_drive_id");

        fun key(counter: Int): String {
            require(counter in 1..2)
            return "trip${counter}_$suffix"
        }
    }

    /** History-owned settings for one counter. Each anchor is read and written as a unit. */
    suspend fun getTripResetState(n: Int): TripResetState {
        val keys = tripResetKeys(n)
        val values = settingsDao.getMany(keys).associate { it.key to it.value }
        fun value(key: TripResetKey) = values[key.key(n)]
        return TripResetState(
            resetTs = value(TripResetKey.RESET_TS)?.toLongOrNull() ?: 0L,
            corrKm = value(TripResetKey.DISTANCE)?.toDoubleOrNull() ?: 0.0,
            corrKwh = value(TripResetKey.ELECTRICITY)?.toDoubleOrNull() ?: 0.0,
            corrMs = value(TripResetKey.DURATION)?.toLongOrNull() ?: 0L,
            excludeStraddling = value(TripResetKey.EXCLUDE) == "1",
            hybridCut = HybridTripReset.decode(value(TripResetKey.CUT)),
            lastChargeId = value(TripResetKey.CHARGE_ID)?.takeIf { it.isNotBlank() },
            lastChargeEndMs = value(TripResetKey.CHARGE_END)?.toLongOrNull(),
            usageResetTs = value(TripResetKey.USAGE_RESET_TS)?.toLongOrNull(),
            usageWholeDriveId = value(TripResetKey.WHOLE_DRIVE)?.takeIf { it.isNotBlank() },
        )
    }

    suspend fun setTripResetState(n: Int, state: TripResetState) = setTripResetStates(mapOf(n to state))

    internal suspend fun setTripResetStates(states: Map<Int, TripResetState>) = setStrings(states.flatMap { (n, state) ->
        listOf(
            TripResetKey.RESET_TS.key(n) to state.resetTs.toString(),
            TripResetKey.DISTANCE.key(n) to state.corrKm.toString(),
            TripResetKey.ELECTRICITY.key(n) to state.corrKwh.toString(),
            TripResetKey.DURATION.key(n) to state.corrMs.toString(),
            TripResetKey.EXCLUDE.key(n) to if (state.excludeStraddling) "1" else "0",
            TripResetKey.CUT.key(n) to state.hybridCut?.encode().orEmpty(),
            TripResetKey.CHARGE_ID.key(n) to state.lastChargeId.orEmpty(),
            TripResetKey.CHARGE_END.key(n) to state.lastChargeEndMs?.toString().orEmpty(),
            TripResetKey.USAGE_RESET_TS.key(n) to state.usageResetTs?.toString().orEmpty(),
            TripResetKey.WHOLE_DRIVE.key(n) to state.usageWholeDriveId.orEmpty(),
        )
    }.toMap())

    /** Trip 1/2 auto-reset after charging (#235); unknown or absent value = OFF. */
    suspend fun getTripAutoResetMode(n: Int): TripAutoResetMode =
        TripAutoResetMode.fromKey(settingsDao.get("trip${n}_auto_reset"))

    suspend fun setTripAutoResetMode(n: Int, mode: TripAutoResetMode) =
        setString("trip${n}_auto_reset", mode.key)

    fun observeTripAutoResetMode(n: Int): Flow<TripAutoResetMode> =
        observeString("trip${n}_auto_reset").map { TripAutoResetMode.fromKey(it) }

    /** Charge connector; unknown or absent value = GB/T. */
    suspend fun getChargeConnector(): ChargeConnector =
        ChargeConnector.fromKey(settingsDao.get(KEY_CHARGE_CONNECTOR))

    suspend fun setChargeConnector(connector: ChargeConnector) =
        setString(KEY_CHARGE_CONNECTOR, connector.key)

    // --- Automatic backup (#237) ---

    suspend fun getAutoBackupPeriod(): AutoBackupPeriod =
        AutoBackupPeriod.fromKey(settingsDao.get(KEY_AUTO_BACKUP_PERIOD))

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
        BackupPart.parseCsv(settingsDao.get(KEY_AUTO_BACKUP_PARTS))

    suspend fun setAutoBackupParts(parts: Set<BackupPart>) =
        setString(KEY_AUTO_BACKUP_PARTS, BackupPart.toCsv(parts))

    fun observeAutoBackupParts(): Flow<Set<BackupPart>> =
        observeString(KEY_AUTO_BACKUP_PARTS).map { BackupPart.parseCsv(it) }

    suspend fun getManualBackupParts(): Set<BackupPart> =
        BackupPart.parseCsv(settingsDao.get(KEY_MANUAL_BACKUP_PARTS))

    suspend fun setManualBackupParts(parts: Set<BackupPart>) =
        setString(KEY_MANUAL_BACKUP_PARTS, BackupPart.toCsv(parts))

    suspend fun getTgBackupToken(): String =
        getString(KEY_TG_BACKUP_TOKEN, "")

    suspend fun getTgBackupChatId(): Long? =
        getString(KEY_TG_BACKUP_CHAT_ID, "").toLongOrNull()

    suspend fun getTgBackupBotName(): String =
        getString(KEY_TG_BACKUP_BOT_NAME, "")

    /** Token, chat and names read in one query, so a run never pairs a new token with an old chat. */
    suspend fun getTgBackupConfig(): TgBackupConfig {
        val keys = listOf(KEY_TG_BACKUP_TOKEN, KEY_TG_BACKUP_CHAT_ID, KEY_TG_BACKUP_BOT_NAME, KEY_TG_BACKUP_CHAT_NAME)
        val values = settingsDao.getMany(keys).associate { it.key to it.value.orEmpty() }
        return TgBackupConfig(
            token = values[KEY_TG_BACKUP_TOKEN].orEmpty(),
            chatId = values[KEY_TG_BACKUP_CHAT_ID]?.toLongOrNull(),
            botName = values[KEY_TG_BACKUP_BOT_NAME].orEmpty(),
            chatName = values[KEY_TG_BACKUP_CHAT_NAME].orEmpty(),
        )
    }

    /** A checked bot in one transaction, so a half-checked token never pairs with an old chat. */
    suspend fun saveTgBackup(token: String, botName: String, chatId: Long?, chatName: String) = setStrings(mapOf(
        KEY_TG_BACKUP_TOKEN to token,
        KEY_TG_BACKUP_BOT_NAME to botName,
        KEY_TG_BACKUP_CHAT_ID to (chatId?.toString() ?: ""),
        KEY_TG_BACKUP_CHAT_NAME to chatName,
    ))

    /** «Wyłącz»: forgets the bot in one transaction. */
    suspend fun clearTgBackup() = saveTgBackup("", "", null, "")

    suspend fun isTgReportOffEnabled(): Boolean = getString(KEY_TG_REPORT_OFF_ENABLED, "false") == "true"

    suspend fun setTgReportOffEnabled(enabled: Boolean) = setString(KEY_TG_REPORT_OFF_ENABLED, enabled.toString())

    fun observeTgReportOffEnabled(): Flow<Boolean> = observeString(KEY_TG_REPORT_OFF_ENABLED).map { it == "true" }

    suspend fun getTgReportOffFields(): Set<ReportField> = ReportField.parseCsv(settingsDao.get(KEY_TG_REPORT_OFF_FIELDS))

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
        settingsDao.get(KEY_TG_REPORT_OFF_FIELDS)?.let { setTgReportOffFields(ReportField.parseCsv(it) + ReportField.ODOMETER) }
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
