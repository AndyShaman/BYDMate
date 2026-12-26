package com.bydmate.app.data.automation

import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.TriggerDef
import org.json.JSONException
import org.json.JSONObject

/** The «Ждать условие» action (#551): the rule stops at this step until a state holds or the time runs out. */
object WaitConditionAction {
    const val KIND = "wait_condition"
    const val MIN_TIMEOUT_SECONDS = 5
    const val MAX_TIMEOUT_SECONDS = 300
    const val DEFAULT_TIMEOUT_SECONDS = 30

    /** Time ran out: the rest of the rule is not run. */
    const val ON_TIMEOUT_STOP = "stop"

    /** Time ran out: the rule goes on as if the condition held. */
    const val ON_TIMEOUT_CONTINUE = "continue"
}

/** Actions that let time pass: after one, «Только на парковке» is checked again before the next step. */
internal val PAUSE_KINDS = setOf("delay", WaitConditionAction.KIND)

/** Payload of a [WaitConditionAction]: a state from [RuleConstraints.ALLOWED_CONSTRAINT_KINDS] and how long to wait for it. */
data class WaitConditionSpec(
    val condition: TriggerDef,
    val timeoutSeconds: Int = WaitConditionAction.DEFAULT_TIMEOUT_SECONDS,
    val onTimeout: String = WaitConditionAction.ON_TIMEOUT_STOP,
) {
    fun toJson(): String = JSONObject().apply {
        put("condition", condition.toJson())
        put("timeoutSeconds", timeoutSeconds)
        put("onTimeout", onTimeout)
    }.toString()

    private fun isRunnable(): Boolean =
        timeoutSeconds in WaitConditionAction.MIN_TIMEOUT_SECONDS..WaitConditionAction.MAX_TIMEOUT_SECONDS &&
            onTimeout in ON_TIMEOUT_VALUES &&
            condition.kind in RuleConstraints.ALLOWED_CONSTRAINT_KINDS &&
            !RuleConstraints.isExactSchedule(condition)

    companion object {
        private val ON_TIMEOUT_VALUES = setOf(WaitConditionAction.ON_TIMEOUT_STOP, WaitConditionAction.ON_TIMEOUT_CONTINUE)

        /** Null for anything the engine must not run: unreadable, out of range, an event or an exact minute. */
        fun fromJson(payload: String?): WaitConditionSpec? = parseRaw(payload)?.takeIf { it.isRunnable() }

        /**
         * The payload as written, its values unchecked: an import tells a condition of a newer version
         * from a broken file by it, the editor shows a timeout that is still being typed.
         */
        internal fun parseRaw(payload: String?): WaitConditionSpec? = try {
            val json = JSONObject(payload.orEmpty())
            val timeout = strictJsonInt(json, "timeoutSeconds") ?: return null
            val onTimeout = json.opt("onTimeout") as? String ?: return null
            WaitConditionSpec(
                condition = TriggerDef.fromJson(json.getJSONObject("condition")),
                timeoutSeconds = timeout,
                onTimeout = onTimeout,
            )
        } catch (_: JSONException) {
            null
        }
    }
}

/** The whole number at [key]; null for a fraction, a string or anything else `getInt` would quietly convert. */
internal fun strictJsonInt(json: JSONObject, key: String): Int? = when (val raw = json.opt(key)) {
    is Int -> raw
    is Long -> raw.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
    else -> null
}

/** The condition a «Ждать условие» action waits for; null for every other kind and for an unreadable payload. */
internal fun ActionDef.waitCondition(): TriggerDef? =
    if (kind == WaitConditionAction.KIND) WaitConditionSpec.fromJson(payload)?.condition else null

/** This action with its [waitCondition] replaced; an action without one stays as it is. */
internal fun ActionDef.mapWaitCondition(transform: (TriggerDef) -> TriggerDef): ActionDef {
    if (kind != WaitConditionAction.KIND) return this
    val spec = WaitConditionSpec.fromJson(payload) ?: return this
    return copy(payload = spec.copy(condition = transform(spec.condition)).toJson())
}
