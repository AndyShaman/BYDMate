package com.bydmate.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

@Entity(tableName = "automation_rules")
data class RuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val enabled: Boolean = true,
    @ColumnInfo(name = "trigger_logic") val triggerLogic: String = "AND",
    val triggers: String,   // JSON: [TriggerDef]
    val actions: String,    // JSON: [ActionDef]
    @ColumnInfo(name = "cooldown_seconds") val cooldownSeconds: Int = 60,
    @ColumnInfo(name = "require_park") val requirePark: Boolean = false,
    @ColumnInfo(name = "confirm_before_execute") val confirmBeforeExecute: Boolean = false,
    @ColumnInfo(name = "fire_once_per_trip", defaultValue = "0") val fireOncePerTrip: Boolean = false,
    @ColumnInfo(name = "play_sound", defaultValue = "0") val playSound: Boolean = false,
    @ColumnInfo(name = "last_triggered_at") val lastTriggeredAt: Long? = null,
    @ColumnInfo(name = "trigger_count") val triggerCount: Int = 0,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "constraint_logic", defaultValue = "AND") val constraintLogic: String = "AND",
    @ColumnInfo(name = "constraints", defaultValue = "[]") val constraints: String = "[]", // JSON: [TriggerDef]
)

data class TriggerDef(
    val param: String,
    val chineseName: String,
    val operator: String,
    val value: String,
    val displayName: String,
    val kind: String = "param",            // "param" | "place_enter" | "place_exit"
    val placeId: Long? = null,             // only when kind is a place_* kind
    val placeName: String? = null,         // cached for display
    val press: String? = null,             // "double" for steering_key double press; null = single
    val holdSeconds: Int = 0,              // "param" only: how long it must stay true; 0 = fires at once
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("param", param)
        put("chineseName", chineseName)
        put("operator", operator)
        put("value", value)
        put("displayName", displayName)
        put("kind", kind)
        if (placeId != null) put("placeId", placeId)
        if (placeName != null) put("placeName", placeName)
        if (press != null) put("press", press)
        if (holdSeconds > 0) put("holdSeconds", holdSeconds)
    }

    companion object {
        const val PRESS_DOUBLE = "double"

        fun fromJson(json: JSONObject) = TriggerDef(
            param = json.getString("param"),
            chineseName = json.getString("chineseName"),
            operator = json.getString("operator"),
            value = json.getString("value"),
            displayName = json.getString("displayName"),
            kind = json.optString("kind", "param"),
            placeId = if (json.has("placeId") && !json.isNull("placeId")) json.getLong("placeId") else null,
            placeName = if (json.has("placeName") && !json.isNull("placeName")) json.getString("placeName") else null,
            press = if (json.has("press") && !json.isNull("press")) json.getString("press").ifBlank { null } else null,
            holdSeconds = json.optInt("holdSeconds", 0).coerceAtLeast(0),
        )

        fun listFromJson(jsonStr: String): List<TriggerDef> = parseListOrNull(jsonStr).orEmpty()

        /** Null when [jsonStr] cannot be read, for callers that must not take that for an empty list. */
        fun parseListOrNull(jsonStr: String): List<TriggerDef>? = try {
            val arr = JSONArray(jsonStr)
            (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }
        } catch (e: Exception) {
            Log.e("TriggerDef", "Failed to parse: ${e.message}")
            null
        }

        fun listToJson(list: List<TriggerDef>): String {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }
    }
}

data class ActionDef(
    val command: String,
    val displayName: String,
    val kind: String = "param",    // "param" | "notification" (legacy aliases "notification_silent"/"notification_sound" still dispatch) | "app_launch" | "app_close" | "call" | "navigate" | "url" | "yandex_music" | "youtube" | "go_home" | "go_back" | "delay" | "wait_condition" | "media_volume" | "media_key" | "sentry" | "screen" | "speak" | "agent_query"
    val payload: String? = null    // JSON string with kind-specific params (null for kind="param")
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("command", command)
        put("displayName", displayName)
        put("kind", kind)
        if (payload != null) put("payload", payload)
    }

    companion object {
        fun fromJson(json: JSONObject) = ActionDef(
            command = json.getString("command"),
            displayName = json.getString("displayName"),
            kind = json.optString("kind", "param"),
            payload = if (json.has("payload") && !json.isNull("payload")) json.getString("payload") else null
        )

        fun listFromJson(jsonStr: String): List<ActionDef> = try {
            val arr = JSONArray(jsonStr)
            (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }
        } catch (e: Exception) {
            Log.e("ActionDef", "Failed to parse: ${e.message}")
            emptyList()
        }

        fun listToJson(list: List<ActionDef>): String {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }
    }
}
