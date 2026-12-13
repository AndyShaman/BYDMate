package com.bydmate.app.agent

import android.content.Context
import android.provider.Settings as AndroidSettings
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.autoservice.Pm25Reader
import com.bydmate.app.data.carstatus.CarStatusReader
import com.bydmate.app.data.docs.ChangelogGroupKind
import com.bydmate.app.data.docs.ChangelogRelease
import com.bydmate.app.data.docs.DocLanguage
import com.bydmate.app.data.docs.InAppDocsParser
import com.bydmate.app.data.docs.InAppDocsRepository
import com.bydmate.app.data.dtc.DtcKind
import com.bydmate.app.data.dtc.DtcParser
import com.bydmate.app.data.dtc.DtcScanRepository
import com.bydmate.app.data.headunit.HeadUnitMonitorRepository
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.tpms.TpmsRepository
import com.bydmate.app.data.tpms.TyreBattery
import com.bydmate.app.data.tpms.TyreWheelStatuses
import com.bydmate.app.data.trips.TripCounterMath
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.domain.battery.BatteryCalibration
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.service.BootReceiver
import com.bydmate.app.service.TrackingService
import com.bydmate.app.ui.tech.TyrePressureUnit
import com.bydmate.app.ui.widget.WidgetPreferences
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

private const val MINUTE_MS = 60_000L
private const val MAX_DTC_CODES = 10
private const val MAX_TOP_PROCESSES = 3
private const val MAX_HELP_HITS = 3
private const val MIB_PER_GIB = 1024.0
private const val MAX_CHANGELOG_RELEASES = 3
private const val MAX_AVAILABLE_VERSIONS = 5
private const val MAX_CHANGELOG_VERSION_CHARS = 48
private const val MAX_CHANGELOG_DATE_CHARS = 24
private const val CHANGELOG_SINGLE_BUDGET = 1_550
private const val CHANGELOG_MULTI_BUDGET = 2_350
private val WHEEL_LABELS = listOf("FL", "FR", "RL", "RR")
private val FRONT_TRUNK_LABELS = mapOf(1 to "open", 2 to "closed")
private val CAR_HEALTH_SECTIONS = setOf("all", "maintenance", "dtc", "tpms", "battery", "motors", "air")

internal data class CarHealthContext(
    val snapshot: DiParsData?,
    val carStatusReader: CarStatusReader?,
    val dtcScanRepository: DtcScanRepository?,
    val tpmsRepository: TpmsRepository?,
    val pm25Reader: Pm25Reader?,
    val chargeDao: ChargeDao,
    val frontMotorPresent: Boolean = true,
    val rearMotorPresent: Boolean = true,
    val nowMs: Long,
)

internal data class TripQueryContext(
    val tripDao: TripDao,
    val tripCounterResets: TripCounterResets?,
    val settingsRepository: SettingsRepository,
    val sessionStartedAt: Long?,
    val nowMs: Long,
)

internal data class AppStatusContext(
    val context: Context,
    val adbVerdictMonitor: AdbVerdictMonitor?,
    val helperClient: HelperClient?,
    val headUnitMonitor: HeadUnitMonitorRepository?,
)

internal suspend fun appendVehicleStateV5Extras(
    o: JSONObject,
    d: DiParsData,
    hybrid: Boolean,
    settingsRepository: SettingsRepository,
) {
    val chargingPowerKw = d.batteryPowerW
        ?.takeIf { d.chargingStatus == 2 && it < 0.0 }
        ?.let { Math.round((-it) / 100.0) / 10.0 }
    val frontTrunk = FRONT_TRUNK_LABELS[d.frontTrunk]
    o.putOpt("charging_status", d.chargingStatus)
        .putOpt("charging_power_kw", chargingPowerKw)
        .putOpt("hv_voltage", d.hvVoltage)
        .putOpt("hv_current", d.hvCurrent?.let { Math.round(it * 10.0) / 10.0 })
        .putOpt("battery_remain_kwh", d.batteryRemainKwh?.let { Math.round(it * 10.0) / 10.0 })
        .putOpt("front_trunk", frontTrunk)
    if (hybrid) o.putOpt("fuel_total_l", d.fuelTotalL?.let { Math.round(it * 10.0) / 10.0 })

    val tyres = listOf(
        "tire_fl" to d.tirePressFL,
        "tire_fr" to d.tirePressFR,
        "tire_rl" to d.tirePressRL,
        "tire_rr" to d.tirePressRR,
    ).filter { it.second != null }
    if (tyres.isNotEmpty()) {
        val unit = runCatching { settingsRepository.getTyrePressureUnit() }
            .rethrowCancellation().getOrNull() ?: TyrePressureUnit.Unit.BAR
        o.put("tire_pressure_unit", unit.name.lowercase(Locale.ROOT))
        tyres.forEach { (key, kpa) ->
            o.put(key, Math.round(TyrePressureUnit.convert(kpa!! / 100.0, unit) * 100.0) / 100.0)
        }
    }
}

/**
 * Strictly read-only car health snapshot. Never starts a DTC scan/erase, never opens TPMS write/probe,
 * and reads on-demand PM2.5 only when [section] is "all" or "air".
 */
internal suspend fun buildCarHealthJson(args: JSONObject, ctx: CarHealthContext): String {
    val section = args.optString("section").trim().lowercase(Locale.ROOT).ifEmpty { "all" }
    if (section !in CAR_HEALTH_SECTIONS) {
        return JSONObject().put("error", "неизвестный раздел диагностики: $section").toString()
    }
    val wanted = if (section == "all") CAR_HEALTH_SECTIONS else setOf(section)
    val out = JSONObject()
    if ("maintenance" in wanted) {
        val status = ctx.carStatusReader?.let { r -> runCatching { r.read() }.rethrowCancellation().getOrNull() }
        val node = JSONObject().put("available", status != null)
        if (status != null) {
            node.putOpt("days_left", status.daysLeft)
                .putOpt("km_left", status.kmLeft)
                .putOpt("cluster_warnings_count", status.faults)
        }
        out.put("maintenance", node)
    }
    if ("dtc" in wanted) out.put("dtc", CarHealthSectionBuilders.buildDtcSection(ctx.dtcScanRepository, ctx.nowMs))
    if ("tpms" in wanted) out.put("tpms", CarHealthSectionBuilders.buildTpmsSection(ctx.tpmsRepository))
    if ("battery" in wanted || "motors" in wanted) CarHealthSectionBuilders.buildBatteryAndMotorsSections(section, out, ctx)
    if ("air" in wanted) {
        val pm = ctx.pm25Reader?.let { r -> runCatching { r.read() }.rethrowCancellation().getOrNull() }
        val node = JSONObject().put("available", pm != null)
        if (pm != null) {
            node.putOpt("inside", pm.inside)
                .putOpt("outside", pm.outside)
                .putOpt("level_in", pm.levelIn)
                .putOpt("level_out", pm.levelOut)
        }
        out.put("air", node)
    }
    return out.toString()
}

private object CarHealthSectionBuilders {

    fun buildDtcSection(dtcScanRepository: DtcScanRepository?, nowMs: Long): JSONObject {
        val scan = runCatching { dtcScanRepository?.last?.value }.rethrowCancellation().getOrNull()
            ?: return JSONObject().put("available", false)
        val summary = DtcParser.summarize(scan.results)
        val activeCodes = summary.found.filter { it.row.kind == DtcKind.NOW }.map { it.row.code }.distinct().take(MAX_DTC_CODES)
        val oldCodes = summary.found.filter { it.row.kind != DtcKind.NOW }.map { it.row.code }.distinct().take(MAX_DTC_CODES)
        return JSONObject()
            .put("available", true)
            .put("scanned_at_ms", scan.at)
            .put("age_min", ((nowMs - scan.at) / MINUTE_MS).coerceAtLeast(0L))
            .put("blocks_answered", summary.answered)
            .put("blocks_total", scan.total)
            .put("active_count", summary.now)
            .put("old_count", summary.old)
            .put("pending_count", summary.pending)
            .putOpt("active_codes", activeCodes.takeIf { it.isNotEmpty() }?.let(::JSONArray))
            .putOpt("old_codes", oldCodes.takeIf { it.isNotEmpty() }?.let(::JSONArray))
    }

    fun buildTpmsSection(tpmsRepository: TpmsRepository?): JSONObject {
        val state = runCatching { tpmsRepository?.state?.value }.rethrowCancellation().getOrNull()
        val lastRead = state?.lastRead ?: return JSONObject().put("available", false)
        val statuses = TyreWheelStatuses.of(TpmsRepository.slots(lastRead), lastRead.dtcBefore)
        val lowBattery = mutableListOf<String>()
        val noSignal = mutableListOf<String>()
        val wheels = JSONObject()
        statuses.forEachIndexed { idx, w ->
            val label = WHEEL_LABELS.getOrElse(idx) { "W$idx" }
            if (w.battery == TyreBattery.LOW) lowBattery += label
            if (w.heard == false) noSignal += label
            wheels.put(
                label,
                JSONObject()
                    .putOpt("heard", w.heard)
                    .put("battery", w.battery.name.lowercase(Locale.ROOT)),
            )
        }
        return JSONObject()
            .put("available", true)
            .putOpt("read_at_ms", state.lastReadAt)
            .put("low_battery_wheels", JSONArray(lowBattery))
            .put("no_signal_wheels", JSONArray(noSignal))
            .put("wheels", wheels)
    }

    suspend fun buildBatteryAndMotorsSections(
        section: String,
        out: JSONObject,
        ctx: CarHealthContext,
    ) {
        val d = ctx.snapshot
        if (section == "all" || section == "battery") {
            val charges = runCatching { ctx.chargeDao.getCompletedSince(0L) }
                .rethrowCancellation().getOrDefault(emptyList())
            val marks = BatteryCalibration.marks(charges)
            val deltaMv = if (d?.minCellVoltage != null && d.maxCellVoltage != null) {
                ((d.maxCellVoltage - d.minCellVoltage) * 1000).roundToInt()
            } else null
            out.put(
                "battery",
                JSONObject()
                    .putOpt("insulation_kohm", d?.insulationKohm)
                    .putOpt("cell_voltage_delta_mv", deltaMv)
                    .putOpt("days_since_full_charge", marks.lastFullChargeTs?.let { BatteryCalibration.daysSince(it, ctx.nowMs) })
                    .putOpt("full_charge_level", BatteryCalibration.sinceFullChargeLevel(marks.lastFullChargeTs, ctx.nowMs)?.name?.lowercase(Locale.ROOT))
                    .putOpt("days_since_calibration", marks.lastCalibrationTs?.let { BatteryCalibration.daysSince(it, ctx.nowMs) })
                    .putOpt("calibration_level", BatteryCalibration.calibrationLevel(marks.lastCalibrationTs, ctx.nowMs)?.name?.lowercase(Locale.ROOT)),
            )
        }
        if (section == "all" || section == "motors") {
            val motors = JSONObject()
            if (ctx.frontMotorPresent) {
                motors.putOpt("front_motor_temp_c", d?.motorTempFront)
                    .putOpt("front_inverter_temp_c", d?.inverterTempFront)
            }
            if (ctx.rearMotorPresent) {
                motors.putOpt("rear_motor_temp_c", d?.motorTempRear)
                    .putOpt("rear_inverter_temp_c", d?.inverterTempRear)
            }
            out.put("motors", motors)
        }
    }
}

internal suspend fun buildRecentTripsJson(args: JSONObject, tripDao: TripDao): String {
    val limit = args.optInt("limit", 3).coerceIn(1, 5)
    val trips = runCatching { tripDao.getRecent(limit).first() }
        .rethrowCancellation().getOrDefault(emptyList())
    val arr = JSONArray()
    for (trip in trips) {
        val km = trip.distanceKm ?: 0.0
        val avg = if (km > 0.5 && trip.kwhConsumed != null) Math.round(trip.kwhConsumed / km * 1000.0) / 10.0 else null
        val fuel = trip.fuelLiters?.takeIf { it > 0.0 }?.let { Math.round(it * 10.0) / 10.0 }
        val fuelCost = if (fuel != null) trip.fuelCost?.takeIf { it > 0.0 }?.let { Math.round(it * 10.0) / 10.0 } else null
        arr.put(
            JSONObject()
                .put("start_ts", trip.startTs)
                .putOpt("distance_km", trip.distanceKm?.let { Math.round(it * 10.0) / 10.0 })
                .putOpt("energy_kwh", trip.kwhConsumed?.let { Math.round(it * 10.0) / 10.0 })
                .putOpt("avg_kwh_per_100km", avg)
                .putOpt("cost", trip.cost?.let { Math.round(it * 10.0) / 10.0 })
                .putOpt("fuel_liters", fuel)
                .putOpt("fuel_cost", fuelCost),
        )
    }
    return JSONObject().put("mode", "recent").put("trips", arr).toString()
}

internal suspend fun buildTripCountersJson(ctx: TripQueryContext): String {
    val resets = ctx.tripCounterResets ?: return """{"error":"счётчики поездок недоступны"}"""
    if (resets.state(1).value == null || resets.state(2).value == null) {
        runCatching { resets.load() }.rethrowCancellation()
    }
    val tariff = runCatching { ctx.settingsRepository.getHomeTariff() }.rethrowCancellation().getOrDefault(0.0)
    val sessionStart = ctx.sessionStartedAt ?: Long.MAX_VALUE
    val out = JSONObject().put("mode", "counters")
    for (n in 1..2) {
        val reset = resets.state(n).value
        val stats = reset?.let { r ->
            runCatching { ctx.tripDao.observeCounterStats(r.resetTs, sessionStart).first() }
                .rethrowCancellation().getOrNull()
        }
        if (reset != null && stats != null) {
            val ui = TripCounterMath.compute(
                stats = stats,
                reset = reset,
                liveKm = TrackingService.tripDistanceKm.value,
                liveKwh = TrackingService.tripKwhConsumed.value,
                sessionStartedAt = ctx.sessionStartedAt,
                liveWholeSession = TrackingService.liveWholeSession.value,
                nowMs = ctx.nowMs,
                tariff = tariff,
            )
            val avg = if (ui.consumptionKm > 0.5) Math.round(ui.consumptionKwh / ui.consumptionKm * 1000.0) / 10.0 else null
            out.put(
                "trip$n",
                JSONObject()
                    .put("distance_km", Math.round(ui.km * 10.0) / 10.0)
                    .put("energy_kwh", Math.round(ui.kwh * 10.0) / 10.0)
                    .putOpt("avg_kwh_per_100km", avg)
                    .put("cost", Math.round(ui.cost * 10.0) / 10.0)
                    .put("trips", ui.tripCount)
                    .put("driving_min", ui.drivingMs / MINUTE_MS)
                    .put("reset_ts", ui.resetTs)
                    .putOpt("avg_temp_c", ui.avgTempC?.let { Math.round(it * 10.0) / 10.0 }),
            )
        }
    }
    return out.toString()
}

internal suspend fun buildTariffsJson(
    tariffPeriodDao: TariffPeriodDao?,
    settingsRepository: SettingsRepository,
    nowMs: Long,
): String {
    val all = tariffPeriodDao?.let { dao ->
        runCatching { dao.getAllAsc() }.rethrowCancellation().getOrNull()
    }.orEmpty().sortedBy { it.startTs }
    val active = all.lastOrNull { it.startTs <= nowMs } ?: all.firstOrNull()
    val acRate = active?.homeRate ?: runCatching { settingsRepository.getHomeTariff() }.rethrowCancellation().getOrNull()
    val dcRate = active?.dcRate ?: runCatching { settingsRepository.getDcTariff() }.rethrowCancellation().getOrNull()
    val currency = runCatching { settingsRepository.getCurrency() }.rethrowCancellation().getOrNull()
    return JSONObject()
        .put("mode", "tariffs")
        .putOpt("ac_tariff", acRate)
        .putOpt("dc_tariff", dcRate)
        .putOpt("fuel_price", active?.fuelPricePerLiter)
        .putOpt("currency", currency?.let { it.symbol.ifBlank { it.code } })
        .putOpt("since_ts", active?.startTs)
        .toString()
}

/**
 * Strictly read-only app readiness traffic light and optional head-unit load snapshot.
 * Never starts services, repairs permissions, or kills processes.
 */
internal suspend fun buildAppStatusJson(args: JSONObject, ctx: AppStatusContext): String {
    val trackingRunning = runCatching { TrackingService.isRunning.value }.getOrDefault(false)
    val adbReady = when (ctx.adbVerdictMonitor?.verdict?.value) {
        AdbVerdict.OK -> true
        null -> runCatching { ctx.helperClient?.isAlive() == true }.rethrowCancellation().getOrDefault(false)
        else -> false
    }
    val autostart = runCatching {
        ctx.context.getSharedPreferences(BootReceiver.PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(BootReceiver.KEY_LAST_BOOT_TS, 0L) > 0L
    }.getOrDefault(false)
    val widgetReady = runCatching {
        WidgetPreferences(ctx.context).isEnabled() && AndroidSettings.canDrawOverlays(ctx.context)
    }.getOrDefault(false)
    val services = JSONObject()
        .put("tracking", trackingRunning)
        .put("vehicle_data", trackingRunning && runCatching { TrackingService.vehicleDataConnected.value }.getOrDefault(false))
        .put("adb", adbReady)
        .put("autostart", autostart)
        .put("widget", widgetReady)
        .put("a11y", runCatching { SteeringWheelKeyService.isConnected }.getOrDefault(false))
        .put("notifications", runCatching { MediaSessionListenerService.isConnected }.getOrDefault(false))
    val out = JSONObject().put("services", services)
    val includeHu = args.optBoolean("include_hu_load", false) ||
        args.optString("include_hu_load").trim().equals("true", ignoreCase = true)
    val snap = if (includeHu) {
        ctx.headUnitMonitor?.let { repo -> runCatching { repo.pollSnapshot(includeTopProcesses = true) }.rethrowCancellation().getOrNull() }
    } else null
    if (snap != null) {
        val topArr = snap.topProcesses.take(MAX_TOP_PROCESSES).takeIf { it.isNotEmpty() }?.let { list ->
            JSONArray(list.map { p ->
                JSONObject()
                    .put("name", p.displayLabel.ifBlank { p.name })
                    .put("cpu_percent", Math.round(p.cpuPercent * 10.0) / 10.0)
                    .put("ram_mb", p.rssMb)
            })
        }
        val hu = JSONObject()
            .put("source", snap.source.name.lowercase(Locale.ROOT))
            .putOpt("cpu_percent", snap.cpuPercent)
            .putOpt("cpu_temp_c", snap.cpuTempC?.let { Math.round(it * 10.0) / 10.0 })
            .put("mem_used_mb", snap.memUsedMb)
            .put("mem_total_mb", snap.memTotalMb)
            .put("mem_used_percent", snap.memUsedPercent)
            .put("thermal_status", snap.thermalStatus)
            .putOpt("top_processes", topArr)
        if (snap.storageTotalMb > 0L) {
            hu.put("storage_free_gb", Math.round((snap.storageFreeMb / MIB_PER_GIB) * 10.0) / 10.0)
                .put("storage_total_gb", Math.round((snap.storageTotalMb / MIB_PER_GIB) * 10.0) / 10.0)
                .put("storage_used_percent", snap.storageUsedPercent)
        }
        out.put("head_unit", hu)
    }
    return out.toString()
}

internal suspend fun buildHelpSearchJson(
    args: JSONObject,
    inAppDocs: InAppDocsRepository?,
    voiceLangCode: String,
): String {
    val query = args.optString("query").trim()
    if (query.isEmpty()) return """{"error":"не указан поисковый запрос"}"""
    val docs = inAppDocs ?: return """{"error":"справка недоступна"}"""
    val docLang = DocLanguage.forAppLanguage(voiceLangCode)
    val hits = runCatching { docs.searchHelp(query, docLang, limit = MAX_HELP_HITS) }
        .rethrowCancellation().getOrDefault(emptyList())
    val out = JSONObject()
        .put("lang", docLang.code)
        .put(
            "hits",
            JSONArray(hits.map { h ->
                JSONObject().put("section_id", h.sectionId).put("title", h.sectionTitle).put("snippet", h.snippet)
            }),
        )
    val includeChangelog = args.optBoolean("include_changelog", false) ||
        args.optString("include_changelog").trim().equals("true", ignoreCase = true)
    if (!includeChangelog) return out.toString()
    val doc = runCatching { docs.loadChangelog(docLang) }.rethrowCancellation().getOrNull()
    val matched = doc?.let { InAppDocsParser.searchChangelog(it, query).take(MAX_HELP_HITS) }.orEmpty()
    val clHits = JSONArray(matched.map { rel ->
        JSONObject()
            .put("version", rel.version)
            .put("date", rel.date)
            .put("items", JSONArray(rel.groups.flatMap { it.items }.take(MAX_HELP_HITS)))
    })
    return out.put("changelog_hits", clHits).toString()
}

/**
 * Compact offline changelog lookup for the voice agent. Supports default latest release,
 * explicit version lookup (with leading `v` stripping and unique prefix match), and bounded
 * `count` (1..3) with strict character budgets so LLM context stays lean.
 */
internal suspend fun buildAppChangelogJson(
    args: JSONObject,
    inAppDocs: InAppDocsRepository?,
    voiceLangCode: String,
    currentAppVersion: String,
): String {
    val unavailable = {
        JSONObject()
            .put("error", "список изменений недоступен")
            .put("current_version", currentAppVersion)
            .toString()
    }
    val docs = inAppDocs ?: return unavailable()
    val docLang = DocLanguage.forAppLanguage(voiceLangCode)
    val doc = runCatching { docs.loadChangelog(docLang) }
        .rethrowCancellation().getOrNull()
    if (doc == null || doc.releases.isEmpty()) return unavailable()

    val rawVersion = if (args.isNull("version")) "" else args.optString("version", "").trim()
    val isDefaultRequest = rawVersion.isEmpty() ||
        rawVersion.equals("latest", ignoreCase = true) ||
        rawVersion.equals("current", ignoreCase = true)

    val requestedCount = ChangelogJsonBuilder.parseCount(args)
    val selected = if (isDefaultRequest) {
        ChangelogJsonBuilder.selectDefaultReleases(doc.releases, rawVersion, currentAppVersion, requestedCount)
            .ifEmpty { return unavailable() }
    } else {
        when (val lookup = ChangelogJsonBuilder.findRelease(doc.releases, rawVersion)) {
            is ChangelogJsonBuilder.ReleaseLookup.Exact -> listOf(lookup.release)
            is ChangelogJsonBuilder.ReleaseLookup.Ambiguous -> {
                val matches = lookup.matches
                    .take(MAX_AVAILABLE_VERSIONS)
                    .map { ChangelogJsonBuilder.truncate(it.version, MAX_CHANGELOG_VERSION_CHARS) }
                return JSONObject()
                    .put("current_version", currentAppVersion)
                    .put("lang", docLang.code)
                    .put("ambiguous", true)
                    .put("matching_versions", JSONArray(matches))
                    .toString()
            }
            ChangelogJsonBuilder.ReleaseLookup.NotFound -> {
                val available = doc.releases.filterNot(ChangelogJsonBuilder::isUnreleased)
                    .ifEmpty { doc.releases }
                    .take(MAX_AVAILABLE_VERSIONS)
                    .map { ChangelogJsonBuilder.truncate(it.version, MAX_CHANGELOG_VERSION_CHARS) }
                return JSONObject()
                    .put("current_version", currentAppVersion)
                    .put("lang", docLang.code)
                    .put("not_found", true)
                    .put("available_versions", JSONArray(available))
                    .toString()
            }
        }
    }

    val budget = if (selected.size <= 1) CHANGELOG_SINGLE_BUDGET else CHANGELOG_MULTI_BUDGET
    return ChangelogJsonBuilder.renderWithinBudget(
        currentAppVersion = currentAppVersion,
        langCode = docLang.code,
        releases = selected,
        budgetChars = budget,
    )
}

private object ChangelogJsonBuilder {

    sealed interface ReleaseLookup {
        data class Exact(val release: ChangelogRelease) : ReleaseLookup
        data class Ambiguous(val matches: List<ChangelogRelease>) : ReleaseLookup
        data object NotFound : ReleaseLookup
    }

    private val SINGLE_TIERS = listOf(
        6 to 140,
        5 to 120,
        4 to 100,
        3 to 90,
        2 to 80,
        1 to 70,
        1 to 40,
    )

    private val MULTI_TIERS = listOf(
        4 to 120,
        3 to 100,
        2 to 90,
        2 to 70,
        1 to 70,
        1 to 40,
    )

    fun isUnreleased(release: ChangelogRelease): Boolean =
        release.version.trim().equals("Unreleased", ignoreCase = true)

    fun selectDefaultReleases(
        all: List<ChangelogRelease>,
        rawVersion: String,
        currentAppVersion: String,
        count: Int,
    ): List<ChangelogRelease> {
        val released = all.filterNot(::isUnreleased)
        if (released.isEmpty()) return emptyList()
        if (!rawVersion.equals("current", ignoreCase = true)) {
            return released.take(count)
        }
        val trimmed = currentAppVersion.trim()
        val normCurrent = if (trimmed.startsWith("v", ignoreCase = true)) trimmed.drop(1).trim() else trimmed
        if (normCurrent.isEmpty()) return released.take(count)
        val baseCurrent = normCurrent.substringBefore('-')
        val exactIdx = released.indexOfFirst { it.version.equals(normCurrent, ignoreCase = true) }
        val matchIdx = when {
            exactIdx >= 0 -> exactIdx
            baseCurrent != normCurrent -> released.indexOfFirst { it.version.equals(baseCurrent, ignoreCase = true) }
            else -> -1
        }
        return if (matchIdx >= 0) released.drop(matchIdx).take(count) else released.take(count)
    }

    fun parseCount(args: JSONObject): Int {
        if (!args.has("count") || args.isNull("count")) return 1
        val value: Double = when (val raw = args.opt("count")) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull() ?: return 1
            else -> return 1
        }
        if (!value.isFinite() || value % 1.0 != 0.0) return 1
        return when {
            value >= MAX_CHANGELOG_RELEASES.toDouble() -> MAX_CHANGELOG_RELEASES
            value <= 1.0 -> 1
            else -> value.toInt()
        }
    }

    fun findRelease(releases: List<ChangelogRelease>, rawVersion: String): ReleaseLookup {
        val normalized = if (rawVersion.startsWith("v", ignoreCase = true)) {
            rawVersion.drop(1).trim()
        } else {
            rawVersion.trim()
        }
        if (normalized.isEmpty()) return ReleaseLookup.NotFound
        releases.firstOrNull { it.version.equals(normalized, ignoreCase = true) }
            ?.let { return ReleaseLookup.Exact(it) }
        val prefixMatches = releases.filter { rel ->
            rel.version.startsWith("$normalized.", ignoreCase = true) ||
                rel.version.startsWith("$normalized-", ignoreCase = true)
        }
        return when (prefixMatches.size) {
            0 -> ReleaseLookup.NotFound
            1 -> ReleaseLookup.Exact(prefixMatches.single())
            else -> ReleaseLookup.Ambiguous(prefixMatches)
        }
    }

    fun renderWithinBudget(
        currentAppVersion: String,
        langCode: String,
        releases: List<ChangelogRelease>,
        budgetChars: Int,
    ): String {
        val tiers = if (budgetChars <= CHANGELOG_SINGLE_BUDGET) SINGLE_TIERS else MULTI_TIERS
        for ((maxItems, maxItemChars) in tiers) {
            val rendered = render(currentAppVersion, langCode, releases, maxItems, maxItemChars)
            if (rendered.length <= budgetChars) return rendered
        }
        return renderHeadersOnly(currentAppVersion, langCode, releases, budgetChars)
    }

    private fun render(
        currentAppVersion: String,
        langCode: String,
        releases: List<ChangelogRelease>,
        maxItemsPerGroup: Int,
        maxItemChars: Int,
    ): String {
        val arr = JSONArray()
        for (rel in releases) {
            val added = collectItems(rel, setOf(ChangelogGroupKind.ADDED), maxItemsPerGroup, maxItemChars)
            val fixed = collectItems(rel, setOf(ChangelogGroupKind.FIXED), maxItemsPerGroup, maxItemChars)
            val changed = collectItems(
                rel,
                setOf(ChangelogGroupKind.CHANGED, ChangelogGroupKind.OTHER),
                maxItemsPerGroup,
                maxItemChars,
            )
            val node = JSONObject()
                .put("version", rel.version)
                .put("date", rel.date)
            if (added.isNotEmpty()) node.put("added", JSONArray(added))
            if (fixed.isNotEmpty()) node.put("fixed", JSONArray(fixed))
            if (changed.isNotEmpty()) node.put("changed", JSONArray(changed))
            arr.put(node)
        }
        return JSONObject()
            .put("current_version", currentAppVersion)
            .put("lang", langCode)
            .put("releases", arr)
            .toString()
    }

    private fun renderHeadersOnly(
        currentAppVersion: String,
        langCode: String,
        releases: List<ChangelogRelease>,
        budgetChars: Int,
    ): String {
        val buildJson: (String, List<ChangelogRelease>, Int, Int) -> String = { appVer, list, maxVer, maxDate ->
            val arr = JSONArray(list.map { rel ->
                JSONObject()
                    .put("version", truncate(rel.version, maxVer))
                    .put("date", truncate(rel.date, maxDate))
            })
            JSONObject()
                .put("current_version", appVer)
                .put("lang", langCode)
                .put("releases", arr)
                .toString()
        }
        val full = buildJson(currentAppVersion, releases, Int.MAX_VALUE, Int.MAX_VALUE)
        if (full.length <= budgetChars) return full
        val safeAppVersion = truncate(currentAppVersion, MAX_CHANGELOG_VERSION_CHARS)
        for (limit in releases.size downTo 0) {
            val candidate = buildJson(
                safeAppVersion,
                releases.take(limit),
                MAX_CHANGELOG_VERSION_CHARS,
                MAX_CHANGELOG_DATE_CHARS,
            )
            if (candidate.length <= budgetChars) return candidate
        }
        return JSONObject()
            .put("current_version", truncate(safeAppVersion, 16))
            .put("lang", langCode)
            .put("releases", JSONArray())
            .toString()
    }

    private fun collectItems(
        release: ChangelogRelease,
        kinds: Set<ChangelogGroupKind>,
        maxItems: Int,
        maxItemChars: Int,
    ): List<String> = release.groups
        .asSequence()
        .filter { it.kind in kinds }
        .flatMap { it.items.asSequence() }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .take(maxItems)
        .map { item -> truncate(item, maxItemChars) }
        .toList()

    fun truncate(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var cut = (maxChars - 1).coerceAtLeast(0)
        if (cut > 0 && Character.isHighSurrogate(text[cut - 1])) {
            cut--
        }
        return text.substring(0, cut).trimEnd() + "…"
    }
}
