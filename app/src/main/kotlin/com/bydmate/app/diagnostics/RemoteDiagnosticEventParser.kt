package com.bydmate.app.diagnostics

import com.bydmate.app.diagnostics.RemoteDiagnosticEventParser.exact
import com.bydmate.app.diagnostics.RemoteDiagnosticEventParser.integer
import org.json.JSONArray
import org.json.JSONObject

private val actionOutcomes = setOf("success", "failure", "cancelled")

/** Strict mirror of receiver protocol v1; optional values may be absent, never null. */
object RemoteDiagnosticEventParser {
    private val states = setOf("preparing", "listening", "processing", "running_command", "waiting_assistant", "speaking", "done", "refused", "failed", "stopped")
    private val reasons = setOf("none", "cancelled", "timeout", "not_ready", "permission", "unavailable", "transport", "http", "protocol", "storage", "rejected", "unknown")
    private val backends = setOf("local_asr", "local_tts", "openrouter", "openclaw")
    private val exceptions = setOf("none", "IOException", "SocketTimeoutException", "SSLException", "IllegalStateException", "CancellationException", "Other")
    private val enums = mapOf("state" to states, "stage" to states, "reason" to reasons, "backend" to backends,
        "exceptionClass" to exceptions, "operation" to setOf("load", "recognize", "synthesize", "chat", "prewarm"),
        "outcome" to actionOutcomes, "phase" to setOf("connect", "request", "response", "decode"))
    private val templates = mapOf(
        "voice.lifecycle" to (setOf("state", "durationMs") to setOf("reason", "requestId")),
        "voice.failure" to (setOf("stage", "reason", "exceptionClass") to setOf("durationMs", "requestId")),
        "connection.request" to (setOf("backend", "operation", "durationMs", "outcome") to setOf("httpStatus")),
        "connection.failure" to (setOf("backend", "phase", "reason", "exceptionClass", "retryable") to setOf("httpStatus")))

    fun parse(line: String): RemoteDiagnosticEvent? = runCatching {
        require(line.toByteArray().size <= 2048)
        val value = strictDiagnosticObject(line)
        checkEvent(value)
        RemoteDiagnosticEvent(value.toString(), if (value.has("occurrenceId")) value.getString("occurrenceId") else null)
    }.getOrNull()

    fun validBatch(bytes: ByteArray): Boolean = runCatching {
        require(bytes.size <= MAX_BATCH_BYTES)
        val text = bytes.toString(Charsets.UTF_8)
        require(text.toByteArray().contentEquals(bytes))
        val batch = strictDiagnosticObject(text)
        exact(batch, setOf("schemaVersion", "batchId", "createdAtMs", "app", "environment", "logcat", "events", "counters"))
        integer(batch.get("schemaVersion"), 1, 1)
        require(uuid.matches(batch.getString("batchId")))
        integer(batch.get("createdAtMs"))
        checkApp(batch.getJSONObject("app"))
        checkEnvironment(batch.getJSONObject("environment"))
        val logs = batch.getJSONObject("logcat")
        exact(logs, setOf("entries", "droppedUnrecognisedLines", "truncatedLogEvents"))
        checkEvents(logs.getJSONArray("entries"))
        integer(logs.get("droppedUnrecognisedLines")); integer(logs.get("truncatedLogEvents"))
        checkEvents(batch.getJSONArray("events"))
        val counters = batch.getJSONObject("counters")
        exact(counters, setOf("captureDropped", "queueDropped", "storageFailures"))
        counters.keys().forEach { integer(counters.get(it)) }
    }.isSuccess

    private fun checkApp(app: JSONObject) {
        exact(app, setOf("version", "versionCode", "buildType", "installIdHash"))
        require(Regex("[0-9.\\-]{1,32}").matches(app.getString("version")))
        integer(app.get("versionCode"), 1)
        require(app.get("buildType") in setOf("debug", "release"))
        require(Regex("[0-9a-f]{64}").matches(app.getString("installIdHash")))
    }

    private fun checkEnvironment(env: JSONObject) {
        exact(env, setOf("apiLevel", "manufacturer", "model", "capabilities"))
        integer(env.get("apiLevel"), 29, 100)
        require(env.get("manufacturer") in setOf("byd", "google", "other"))
        require(env.get("model") in setOf("head_unit", "emulator", "other"))
        val caps = env.getJSONObject("capabilities")
        exact(caps, setOf("microphone", "overlay", "notificationListener"))
        caps.keys().forEach { require(caps.get(it) is Boolean) }
    }

    private fun checkEvents(events: JSONArray) {
        for (i in 0 until events.length()) checkEvent(events.getJSONObject(i))
    }

    private fun checkEvent(value: JSONObject) {
        val type = value.get("type") as String
        integer(value.get("atMs"))
        if (!ExpandedDiagnosticEvents.check(type, value)) checkLegacyEvent(type, value)
    }

    private fun checkLegacyEvent(type: String, value: JSONObject) {
        val template = requireNotNull(templates[type])
        exact(value, template.first + setOf("type", "atMs"), template.second)
        enums.forEach { (key, values) -> if (value.has(key)) require(value.get(key) in values) }
        if (value.has("durationMs")) integer(value.get("durationMs"), 0, if (type.startsWith("voice.")) 300_000 else 120_000)
        if (value.has("httpStatus")) integer(value.get("httpStatus"), 100, 599)
        if (value.has("retryable")) require(value.get("retryable") is Boolean)
        if (value.has("requestId")) checkUuid(value, "requestId")
    }

    internal fun exact(value: JSONObject, required: Set<String>, optional: Set<String> = emptySet()) {
        val keys = value.keys().asSequence().toSet()
        require(keys.containsAll(required) && (keys - required - optional).isEmpty())
    }

    internal fun integer(value: Any, min: Long = 0, max: Long = MAX_SAFE_INTEGER) {
        require(value is Number)
        val decimal = value.toString().toBigDecimal()
        require(decimal.stripTrailingZeros().scale() <= 0 && decimal >= min.toBigDecimal() && decimal <= max.toBigDecimal())
    }

    internal val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
}

internal object ExpandedDiagnosticEvents {
    private val voiceRoutes = mapOf(
        "local" to actionOutcomes,
        "assistant" to actionOutcomes + "handed_off",
        "refused" to setOf("refused"),
        "unrecognized" to setOf("no_match", "cancelled", "failure"),
    )
    private val voiceActions = setOf("heating", "climate", "vehicle_control", "vehicle_query", "volume", "media",
        "navigation", "call", "automation", "alias", "compound", "other")
    private val refusalReasons = setOf("command_negated", "command_quoted", "command_ambiguous", "command_partial",
        "command_unsupported", "command_nav_incomplete", "command_call_incomplete", "speed_unknown", "park_required",
        "ac_temp_unknown", "value_unknown", "alias_blocked", "confirm_declined", "confirm_timed_out", "confirm_unavailable",
        "contacts_permission", "contacts_unreadable", "contact_not_found", "ai_disabled", "echo", "rule_not_found", "other")
    private val tripTargets = setOf("trip_1", "trip_2")
    private val dispatchTargets = setOf("param", "notification", "notification_silent", "notification_sound", "app_launch",
        "app_close", "call", "navigate", "url", "yandex_music", "youtube", "go_home", "delay", "media_volume",
        "media_key", "sentry", "hotspot", "screen", "cluster_projection", "toggle", "speak", "agent_query",
        "split_screen", "split_screen_close", "split_screen_toggle", "telegram_report", "other")
    private val actionTargets = mapOf(
        "navigate" to setOf("welcome", "dashboard", "stats", "trips", "charges", "automation", "settings", "trip_temperature",
            "tech_panel", "tariff_periods", "agent_chat", "voice_journal", "voice_user_phrases", "other"),
        "settings_change" to setOf("appearance", "units", "currency", "range", "tariff", "vehicle", "voice", "assistant",
            "integrations", "notifications", "map", "tracking", "updates", "backup", "other"),
        "dispatch" to dispatchTargets,
        "tracking_start" to setOf("tracking_service"),
        "tracking_stop" to setOf("tracking_service"),
        "trip_reset_manual" to tripTargets,
        "trip_reset_automatic" to tripTargets,
        "backup" to setOf("configuration"),
        "restore" to setOf("configuration"),
    )
    internal fun appActionTarget(action: String, target: String): String =
        target.takeIf { it in actionTargets.getValue(action) } ?: "other"

    private val lifecycleCategories = mapOf(
        "process_start" to setOf("application"),
        "service_start" to setOf("tracking_service"),
        "service_stop" to setOf("tracking_service"),
        "dependency" to setOf("vehicle_api", "helper", "database", "settings", "usage_tracking", "permissions", "backup"),
    )
    private val samplingCategories = mapOf(
        "available" to setOf("fresh_rpm", "fresh_fuel", "fresh_soc", "fresh_hev"),
        "gap" to setOf("sampling_gap"),
        "rejected" to setOf("pre_run", "stale", "non_increasing", "gap", "wall_discontinuity", "expired", "time_rollback",
            "missing", "out_of_bounds", "counter_rollback", "counter_jump", "charging", "ignition_boundary",
            "engine_evidence", "window_limit"),
    )
    private val reconciliationCategories = mapOf(
        "rejected" to setOf("ambiguous_partition", "ambiguous_authoritative_overlap", "ambiguous_native_overlap",
            "missing_or_partial_metric", "conflicting_live_frames", "unproven_live_frame"),
        "success" to setOf("live_frame_admitted"),
        "failure" to setOf("read_failed"),
    )
    private val hybridLifecycleCategories = mapOf(
        "tracking" to setOf("run_start", "run_stop", "disconnect", "drive_open", "drive_resume", "drive_close",
            "source_changed", "drive_abandon", "passive_close", "flush", "cold_start_reconcile"),
        "reset" to setOf("cut_pinned", "cut_unavailable", "whole_session", "reset_failed"),
    )

    internal fun voiceActionCategory(category: String): String = category.takeIf(voiceActions::contains) ?: "other"

    internal fun dispatchTarget(kind: String): String = kind.takeIf(dispatchTargets::contains) ?: "other"

    fun check(type: String, value: JSONObject): Boolean {
        when (type) {
            "voice.command" -> checkVoiceCommand(value)
            "app.action" -> checkAppAction(value)
            "app.lifecycle" -> checkAppLifecycle(value)
            "hybrid.summary" -> checkHybridSummary(value)
            "tailscale.request" -> checkTailscaleRequest(value)
            "vpn.state" -> checkVpnState(value)
            else -> return false
        }
        return true
    }

    private val tailscaleOrigins = setOf("start", "wake", "network", "timer", "status")
    private val tailscaleOutcomes = setOf("sent", "receiver_missing", "send_failed", "error", "skipped")
    private val tailscaleSkipReasons = setOf("disabled", "invalid_endpoint", "unpaired", "awaiting_approval", "revoked", "identity_changed")

    private fun checkTailscaleRequest(value: JSONObject) {
        val skipped = value.get("outcome") == "skipped"
        exact(value, setOf("type", "atMs", "origin", "outcome") + if (skipped) setOf("skipReason") else emptySet())
        require(value.get("origin") in tailscaleOrigins)
        require(value.get("outcome") in tailscaleOutcomes)
        if (skipped) require(value.get("skipReason") in tailscaleSkipReasons)
    }

    private fun checkVpnState(value: JSONObject) {
        exact(value, setOf("type", "atMs", "state", "change", "previousStateMs"))
        require(value.get("state") in setOf("up", "down"))
        require(value.get("change") in setOf("initial", "changed"))
        integer(value.get("previousStateMs"))
        if (value.get("change") == "initial") require(value.getLong("previousStateMs") == 0L)
    }

    private fun checkVoiceCommand(value: JSONObject) {
        val route = value.get("route") as String
        val required = setOf("type", "atMs", "occurrenceId", "requestId", "route", "outcome", "durationMs")
        when (route) {
            "local" -> {
                exact(value, required + "action")
                require(value.get("action") in voiceActions)
            }
            "refused" -> {
                exact(value, required + "refusalReason")
                require(value.get("refusalReason") in refusalReasons)
            }
            else -> exact(value, required)
        }
        require(value.get("outcome") in voiceRoutes.getValue(route))
        checkUuid(value, "occurrenceId")
        checkUuid(value, "requestId")
        integer(value.get("durationMs"), 0, 300_000)
    }

    private fun checkAppAction(value: JSONObject) {
        exact(value, setOf("type", "atMs", "occurrenceId", "action", "target", "outcome"))
        checkUuid(value, "occurrenceId")
        require(value.get("target") in actionTargets.getValue(value.get("action") as String))
        require(value.get("outcome") in actionOutcomes + setOf("started", "skipped", "refused"))
    }

    private fun checkAppLifecycle(value: JSONObject) {
        exact(value, setOf("type", "atMs", "stage", "outcome", "category"))
        val stage = value.get("stage") as String
        require(value.get("category") in lifecycleCategories.getValue(stage))
        val outcomes = if (stage == "dependency") setOf("failure", "unavailable") else actionOutcomes
        require(value.get("outcome") in outcomes)
    }

    private fun checkHybridSummary(value: JSONObject) {
        val stage = value.get("stage") as String
        val required = setOf("type", "atMs", "stage", "outcome", "category")
        val outcomes = when (stage) {
            "sampling" -> samplingCategories
            "reconciliation" -> reconciliationCategories
            else -> null
        }
        if (outcomes != null) {
            exact(value, required + "count")
            require(value.get("category") in outcomes.getValue(value.get("outcome") as String))
            integer(value.get("count"), 0, 65_535)
        } else {
            exact(value, required)
            require(value.get("category") in hybridLifecycleCategories.getValue(stage))
            require(value.get("outcome") in actionOutcomes + "skipped")
        }
    }
}

private fun checkUuid(value: JSONObject, key: String) {
    require(RemoteDiagnosticEventParser.uuid.matches(value.get(key) as String))
}

/** org.json accepts non-JSON syntax; check JSON grammar before handing it the document. */
internal fun strictDiagnosticObject(document: String): JSONObject {
    DiagnosticJsonSyntax(document).check()
    return JSONObject(document)
}

private class DiagnosticJsonSyntax(private val text: String) {
    private var position = 0
    fun check() { value(0); whitespace(); require(position == text.length) }
    private fun whitespace() { while (position < text.length && text[position] in " \t\r\n") position++ }
    private fun take(character: Char): Boolean {
        whitespace()
        return if (position < text.length && text[position] == character) { position++; true } else false
    }
    private fun value(depth: Int) {
        require(depth <= 16)
        whitespace(); require(position < text.length)
        when (text[position]) {
            '{' -> objectValue(depth + 1)
            '[' -> arrayValue(depth + 1)
            '"' -> stringValue()
            else -> {
                val token = PRIMITIVE.find(text, position)
                require(token != null && token.range.first == position)
                position = token.range.last + 1
            }
        }
    }
    private fun objectValue(depth: Int) {
        require(take('{'))
        if (take('}')) return
        val keys = mutableSetOf<String>()
        do {
            whitespace()
            val start = position
            stringValue()
            val key = org.json.JSONTokener(text.substring(start, position)).nextValue() as String
            require(keys.add(key))
            require(take(':')); value(depth)
        } while (take(','))
        require(take('}'))
    }
    private fun arrayValue(depth: Int) {
        require(take('['))
        if (take(']')) return
        do { value(depth) } while (take(','))
        require(take(']'))
    }
    private fun stringValue() {
        require(position < text.length && text[position++] == '"')
        while (position < text.length) {
            val character = text[position++]
            if (character == '"') return
            require(character.code >= 32)
            if (character == '\\') escape()
        }
        error("invalid_schema")
    }
    private fun escape() {
        require(position < text.length)
        val character = text[position++]
        require(character in "\"\\/bfnrtu")
        if (character == 'u') {
            require(position + 4 <= text.length && text.substring(position, position + 4).all { it in "0123456789abcdefABCDEF" })
            position += 4
        }
    }
    companion object {
        private val PRIMITIVE = Regex("""true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")
    }
}
