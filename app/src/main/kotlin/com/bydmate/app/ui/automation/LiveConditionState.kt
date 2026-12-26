package com.bydmate.app.ui.automation

import android.content.Context
import android.location.Location
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.AutomationParamEval
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.data.automation.RuleConstraints
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.automation.SunTimeCalculator
import com.bydmate.app.data.automation.TriggerNumber
import com.bydmate.app.data.automation.isWithinSchedule
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.util.appLocalizedContext
import java.text.NumberFormat
import java.util.Calendar
import kotlin.math.floor

/** Live evaluation outcome for an editor condition or constraint (#551). */
internal enum class LiveMatch { YES, NO, NO_DATA }

/** [actualText] is the formatted live reading when meaningful (numeric value, enum label, online/offline). */
internal data class LiveConditionEval(
    val match: LiveMatch,
    val actualText: String? = null,
)

/** Snapshot of current vehicle, location, network, Bluetooth and wall-clock state for editor badges. */
internal data class EditorLiveSnapshot(
    val data: DiParsData? = null,
    val rangeKm: Double? = null,
    val location: Location? = null,
    val places: List<PlaceEntity> = emptyList(),
    val online: Boolean = false,
    val probePending: Boolean = false,
    val connectedBt: Set<String>? = null,
    val driveModeValue: ((Int?, Int?) -> Int?)? = null,
    val nowMinute: Int = -1,
    val nowDow: Int = -1,
)

/** True when [kind] represents a live state that can display a condition badge in the editor. */
internal fun supportsLiveBadge(kind: String): Boolean = kind in RuleConstraints.ALLOWED_CONSTRAINT_KINDS

/** Evaluates [trigger] against [snapshot] to render its live badge inside the rule editor. */
internal fun evaluateLiveCondition(
    trigger: TriggerDef,
    snapshot: EditorLiveSnapshot,
    context: Context,
): LiveConditionEval {
    val lc = context.appLocalizedContext()
    return when (trigger.kind) {
        "param" -> LiveConditionEvaluator.param(trigger, snapshot, lc)
        AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED -> LiveConditionEvaluator.internet(trigger, snapshot, lc)
        AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
        AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED -> LiveConditionEvaluator.bluetooth(trigger, snapshot)
        "place_enter", "place_exit" -> LiveConditionEvaluator.place(trigger, snapshot)
        "time_of_day" -> LiveConditionEvaluator.timeOfDay(trigger, snapshot, lc)
        "time_range" -> LiveConditionEvaluator.schedule(trigger, snapshot)
        else -> LiveConditionEval(LiveMatch.NO_DATA)
    }
}

/** Current local minute of day (0..1439) and ISO day of week (1=Mon..7=Sun). */
internal fun currentMinuteAndDow(): Pair<Int, Int> {
    val cal = Calendar.getInstance()
    val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
    val dow = if (cal.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY) 7 else cal.get(Calendar.DAY_OF_WEEK) - 1
    return minute to dow
}

private object LiveConditionEvaluator {

    fun param(trigger: TriggerDef, snapshot: EditorLiveSnapshot, lc: Context): LiveConditionEval {
        val actual = if (trigger.param == "RangeKm") {
            snapshot.rangeKm
        } else {
            snapshot.data?.let { AutomationParamEval.read(it, trigger.param, snapshot.rangeKm, snapshot.driveModeValue) }
        } ?: return LiveConditionEval(LiveMatch.NO_DATA)
        val expected = TriggerNumber.parse(trigger.value) ?: return LiveConditionEval(LiveMatch.NO_DATA)
        val actualText = formatParamActual(trigger.param, actual, lc)
        val matched = AutomationParamEval.compare(actual, trigger.operator, expected)
        return LiveConditionEval(if (matched) LiveMatch.YES else LiveMatch.NO, actualText)
    }

    private fun formatParamActual(param: String, actual: Double, lc: Context): String {
        val option = TRIGGER_PARAMS.firstOrNull { it.param == param }
        if (option?.enumValues != null) {
            val key = if (actual == floor(actual) && !actual.isInfinite()) {
                actual.toLong().toString()
            } else {
                actual.toString()
            }
            return option.localizedEnumLabel(key, lc)
        }
        val num = if (actual == floor(actual) && !actual.isInfinite()) {
            actual.toLong().toString()
        } else {
            NumberFormat.getNumberInstance(lc.resources.configuration.locales[0])
                .apply { maximumFractionDigits = 2 }
                .format(actual)
        }
        val unit = option?.unitRes?.let { lc.getString(it) }.orEmpty()
        return when {
            unit.isEmpty() || unit.startsWith("(") -> num
            unit.startsWith("%") -> num + unit
            else -> "$num\u00A0$unit"
        }
    }

    fun internet(trigger: TriggerDef, snapshot: EditorLiveSnapshot, lc: Context): LiveConditionEval {
        if (!snapshot.online && snapshot.probePending) return LiveConditionEval(LiveMatch.NO_DATA)
        val wantOnline = (trigger.value != "0") xor (trigger.operator == "!=")
        val actualText = lc.getString(
            if (snapshot.online) R.string.auto_ui_internet_yes else R.string.auto_ui_internet_no,
        )
        val matched = snapshot.online == wantOnline
        return LiveConditionEval(if (matched) LiveMatch.YES else LiveMatch.NO, actualText)
    }

    fun bluetooth(trigger: TriggerDef, snapshot: EditorLiveSnapshot): LiveConditionEval {
        val connected = snapshot.connectedBt ?: return LiveConditionEval(LiveMatch.NO_DATA)
        val target = trigger.value.trim()
        if (target.isEmpty()) return LiveConditionEval(LiveMatch.NO_DATA)
        val present = connected.any { it.equals(target, ignoreCase = true) }
        val matched = if (trigger.kind == AutomationEngine.TRIGGER_KIND_BT_CONNECTED) present else !present
        return LiveConditionEval(if (matched) LiveMatch.YES else LiveMatch.NO)
    }

    fun place(trigger: TriggerDef, snapshot: EditorLiveSnapshot): LiveConditionEval {
        val loc = snapshot.location ?: return LiveConditionEval(LiveMatch.NO_DATA)
        val placeId = trigger.placeId ?: return LiveConditionEval(LiveMatch.NO_DATA)
        val place = snapshot.places.firstOrNull { it.id == placeId } ?: return LiveConditionEval(LiveMatch.NO_DATA)
        val inside = PlaceGeometry.isInside(loc.latitude, loc.longitude, place.lat, place.lon, place.radiusM)
        val matched = if (trigger.kind == "place_enter") inside else !inside
        return LiveConditionEval(if (matched) LiveMatch.YES else LiveMatch.NO)
    }

    fun timeOfDay(trigger: TriggerDef, snapshot: EditorLiveSnapshot, lc: Context): LiveConditionEval {
        val loc = snapshot.location ?: return LiveConditionEval(LiveMatch.NO_DATA)
        val phase = SunTimeCalculator.currentPhase(loc)
        val matched = phase.name == trigger.value.uppercase()
        val actualText = TIME_OF_DAY_NAMES.firstOrNull { it.first == phase.name }?.second?.let { lc.getString(it) }
        return LiveConditionEval(if (matched) LiveMatch.YES else LiveMatch.NO, actualText)
    }

    fun schedule(trigger: TriggerDef, snapshot: EditorLiveSnapshot): LiveConditionEval {
        val spec = ScheduleSpec.fromJson(trigger.value) ?: return LiveConditionEval(LiveMatch.NO_DATA)
        val (minute, dow) = if (snapshot.nowMinute >= 0 && snapshot.nowDow >= 0) {
            snapshot.nowMinute to snapshot.nowDow
        } else {
            currentMinuteAndDow()
        }
        val matched = isWithinSchedule(spec, minute, dow)
        return LiveConditionEval(if (matched) LiveMatch.YES else LiveMatch.NO)
    }
}

/** Compact pill displaying the live evaluation result of a condition or constraint. */
@Composable
internal fun LiveConditionBadge(eval: LiveConditionEval, modifier: Modifier = Modifier) {
    val colors = BydTheme.colors
    val bg = when (eval.match) {
        LiveMatch.YES -> colors.accentGreenBg
        LiveMatch.NO -> colors.cardSurfaceElevated
        LiveMatch.NO_DATA -> colors.socYellowBg
    }
    val fg = when (eval.match) {
        LiveMatch.YES -> colors.accentGreen
        LiveMatch.NO -> colors.textSecondary
        LiveMatch.NO_DATA -> colors.socYellow
    }
    val actual = eval.actualText?.takeIf { it.isNotBlank() }
    val label = when (eval.match) {
        LiveMatch.YES -> if (actual != null) {
            stringResource(R.string.auto_ui_live_yes_val, actual)
        } else {
            stringResource(R.string.auto_ui_live_yes)
        }
        LiveMatch.NO -> if (actual != null) {
            stringResource(R.string.auto_ui_live_no_val, actual)
        } else {
            stringResource(R.string.auto_ui_live_no)
        }
        LiveMatch.NO_DATA -> stringResource(R.string.auto_ui_live_no_data)
    }
    val useMonospace = actual?.any { it.isDigit() } == true

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(99.dp))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(fg),
        )
        Text(
            text = label,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = if (useMonospace) FontFamily.Monospace else null,
            color = fg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
