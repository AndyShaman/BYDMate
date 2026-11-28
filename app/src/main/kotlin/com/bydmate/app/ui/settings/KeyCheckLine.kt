package com.bydmate.app.ui.settings

import com.bydmate.app.agent.CheckStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Presentation model for the last LLM connection check line in settings. */
sealed interface KeyCheckLine {
    data class Today(val time: String) : KeyCheckLine
    data class OnDate(val date: String) : KeyCheckLine
    data object Failed : KeyCheckLine
    data object Unchecked : KeyCheckLine

    companion object {
        private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

        fun of(
            status: CheckStatus,
            nowMs: Long = System.currentTimeMillis(),
            zone: ZoneId = ZoneId.systemDefault(),
            locale: Locale = Locale.getDefault(),
        ): KeyCheckLine = when (status) {
            CheckStatus.Unchecked -> Unchecked
            is CheckStatus.Failed -> Failed
            is CheckStatus.Ok -> {
                val at = Instant.ofEpochMilli(status.atMs).atZone(zone)
                val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
                if (at.toLocalDate() == today) {
                    Today(at.format(TIME_FORMAT))
                } else {
                    OnDate(at.format(DateTimeFormatter.ofPattern("d MMM", locale)))
                }
            }
        }
    }
}
