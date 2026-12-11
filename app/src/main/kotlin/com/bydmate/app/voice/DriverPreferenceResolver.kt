package com.bydmate.app.voice

import com.bydmate.app.agent.DriverMemory
import java.util.Locale

/**
 * Applies saved driver comfort preferences ([DriverMemory.Slot.CLIMATE_PREF] and
 * [DriverMemory.Slot.SEAT_PREF]) to generic offline NLU commands before dispatch.
 */
object DriverPreferenceResolver {

    private const val CMD_AUTO_AC = "自动空调"
    private const val CMD_DRIVER_SEAT_HEAT_1 = "主驾座椅加热1档"
    private const val MIN_AC_TEMP = 16
    private const val MAX_AC_TEMP = 33
    private const val MAX_SEAT_LEVEL = 5

    private val NUMBER_REGEX = Regex("""\d+""")
    private val SEAT_HEAT_REGEX = Regex("""(?:подогрев\w*|обогрев\w*|нагрев\w*|heat\w*)[^\d]{0,12}(\d)""")
    private val VENT_KEYWORD_REGEX = Regex("""вентил\w*|обдув\w*|vent\w*|cool\w*""")
    private val EXPLICIT_LEVEL_DIGIT_REGEX = Regex(
        """(?<!\d)[1-5](?!\d)(?!\s*(?:min\p{L}*|мин\p{L}*|sec\p{L}*|сек\p{L}*|hours?|hrs?|час\p{L}*|[smhч])(?![\p{L}\d]))""",
    )
    private val EXPLICIT_LEVEL_WORD_REGEX = Regex(
        """(?<![\p{L}\d])(?:перв\p{L}*|единиц\p{L}*|единичк\p{L}*|однёрк\p{L}*|однерк\p{L}*|""" +
            """один|одну|одна|одно|минимум|минимальн\p{L}*|перш\p{L}*|одиниц\p{L}*|""" +
            """first|one|minimum|m[ií]nim[oa]?|uno|primer\p{L}*|eins|erst\p{L}*|pierwsz\p{L}*|jeden|jedynk\p{L}*|""" +
            """prim\p{L}*|unu|bir|birinci|бір|бірінші|واحد|الأول|أول|اول)(?![\p{L}\d])""",
    )

    fun applyToOfflineCommand(
        command: String,
        memory: DriverMemory,
        transcript: String = "",
    ): String = when (command) {
        CMD_AUTO_AC -> applyClimatePref(command, memory.slot(DriverMemory.Slot.CLIMATE_PREF))
        CMD_DRIVER_SEAT_HEAT_1 -> if (hasExplicitSeatLevel(transcript)) {
            command
        } else {
            applySeatPref(command, memory.slot(DriverMemory.Slot.SEAT_PREF))
        }
        else -> command
    }

    private fun hasExplicitSeatLevel(transcript: String): Boolean {
        if (transcript.isBlank()) return false
        val lower = transcript.lowercase(Locale.ROOT)
        return EXPLICIT_LEVEL_DIGIT_REGEX.containsMatchIn(lower) ||
            EXPLICIT_LEVEL_WORD_REGEX.containsMatchIn(lower)
    }

    private fun applyClimatePref(command: String, pref: String?): String {
        if (pref.isNullOrBlank()) return command
        val temp = NUMBER_REGEX.findAll(pref)
            .mapNotNull { it.value.toIntOrNull() }
            .firstOrNull { it in MIN_AC_TEMP..MAX_AC_TEMP }
            ?: return command
        return "$command+设置温度$temp"
    }

    private fun applySeatPref(command: String, pref: String?): String {
        if (pref.isNullOrBlank()) return command
        val level = extractSeatHeatLevel(pref) ?: return command
        return "主驾座椅加热${level}档"
    }

    private fun extractSeatHeatLevel(pref: String): Int? {
        val lower = pref.lowercase()
        val heatMatch = SEAT_HEAT_REGEX.find(lower)
        if (heatMatch != null) {
            return heatMatch.groupValues[1].toIntOrNull()?.takeIf { it in 1..MAX_SEAT_LEVEL }
        }
        if (VENT_KEYWORD_REGEX.containsMatchIn(lower)) return null
        return NUMBER_REGEX.findAll(lower)
            .mapNotNull { it.value.toIntOrNull() }
            .firstOrNull { it in 1..MAX_SEAT_LEVEL }
    }
}
