package com.bydmate.app.ui.settings

import com.bydmate.app.agent.CheckStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class KeyCheckLineTest {

    private val zone: ZoneId = ZoneId.of("Europe/Minsk")
    private val ru = Locale("ru")
    private val nowMs: Long = ZonedDateTime.of(2026, 11, 28, 15, 30, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun `Ok earlier today maps to Today with HH mm`() {
        val atMs = ZonedDateTime.of(2026, 11, 28, 10, 12, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(
            KeyCheckLine.Today("10:12"),
            KeyCheckLine.of(CheckStatus.Ok(atMs), nowMs, zone, ru),
        )
    }

    @Test
    fun `Ok yesterday maps to OnDate with non-blank localized date`() {
        val atMs = ZonedDateTime.of(2026, 11, 27, 10, 12, 0, 0, zone).toInstant().toEpochMilli()
        val line = KeyCheckLine.of(CheckStatus.Ok(atMs), nowMs, zone, ru)
        assertTrue("Expected OnDate, got $line", line is KeyCheckLine.OnDate)
        val date = (line as KeyCheckLine.OnDate).date
        assertTrue("Expected non-blank date", date.isNotBlank())
        assertNotEquals(KeyCheckLine.Today("10:12"), line)
    }

    @Test
    fun `Failed maps to Failed`() {
        val atMs = ZonedDateTime.of(2026, 11, 28, 10, 12, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(
            KeyCheckLine.Failed,
            KeyCheckLine.of(CheckStatus.Failed(atMs), nowMs, zone, ru),
        )
    }

    @Test
    fun `Unchecked maps to Unchecked`() {
        assertEquals(
            KeyCheckLine.Unchecked,
            KeyCheckLine.of(CheckStatus.Unchecked, nowMs, zone, ru),
        )
    }
}
