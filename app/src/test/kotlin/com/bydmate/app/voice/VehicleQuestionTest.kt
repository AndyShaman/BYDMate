package com.bydmate.app.voice

import com.bydmate.app.data.remote.diParsData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleQuestionTest {

    @Test fun `russian plural forms`() {
        val forms = listOf(0, 1, 2, 4, 5, 11, 12, 14, 21, 22, 25, 101, 111, 112, 121)
            .associateWith { VehicleQuestion.plural(it, "градус", "градуса", "градусов") }
        assertEquals(
            mapOf(
                0 to "градусов", 1 to "градус", 2 to "градуса", 4 to "градуса", 5 to "градусов",
                11 to "градусов", 12 to "градусов", 14 to "градусов", 21 to "градус", 22 to "градуса",
                25 to "градусов", 101 to "градус", 111 to "градусов", 112 to "градусов", 121 to "градус",
            ),
            forms,
        )
    }

    @Test fun `outside temperature, below zero said with минус`() {
        fun say(t: Int) = VehicleQuestion.OUTSIDE_TEMP.answer(diParsData(exteriorTemp = t), null)
        assertEquals("Снаружи 19 градусов.", say(19))
        assertEquals("Снаружи 21 градус.", say(21))
        assertEquals("Снаружи 0 градусов.", say(0))
        assertEquals("Снаружи минус 5 градусов.", say(-5))
        assertEquals("Снаружи минус 1 градус.", say(-1))
        assertEquals("Снаружи минус 22 градуса.", say(-22))
    }

    @Test fun `cabin temperature`() {
        assertEquals("В салоне 22 градуса.", VehicleQuestion.CABIN_TEMP.answer(diParsData(insideTemp = 22), null))
        assertEquals("В салоне 11 градусов.", VehicleQuestion.CABIN_TEMP.answer(diParsData(insideTemp = 11), null))
    }

    @Test fun `battery charge in percent`() {
        fun say(soc: Int) = VehicleQuestion.SOC.answer(diParsData(soc = soc), null)
        assertEquals("Заряд 65 процентов.", say(65))
        assertEquals("Заряд 1 процент.", say(1))
        assertEquals("Заряд 23 процента.", say(23))
        assertEquals("Заряд 100 процентов.", say(100))
    }

    @Test fun `range in kilometres from the range the dashboard shows`() {
        fun say(km: Double) = VehicleQuestion.RANGE.answer(diParsData(soc = 65), km)
        assertEquals("Запас хода 214 километров.", say(214.4))
        assertEquals("Запас хода 221 километр.", say(220.6))
        assertEquals("Запас хода 32 километра.", say(32.0))
    }

    @Test fun `climate set temperature`() {
        assertEquals("Климат на 19 градусов.", VehicleQuestion.AC_TEMP.answer(diParsData(acTemp = 19), null))
        assertEquals("Климат на 21 градус.", VehicleQuestion.AC_TEMP.answer(diParsData(acTemp = 21), null))
    }

    @Test fun `an unknown value has no answer, never a zero`() {
        val empty = diParsData()
        VehicleQuestion.entries.forEach { q ->
            assertNull("$q without a snapshot", q.answer(null, null))
            assertNull("$q with nothing read", q.answer(empty, null))
        }
        // A cold-start 0 is not a charge or a climate setpoint.
        assertNull(VehicleQuestion.SOC.answer(diParsData(soc = 0), null))
        assertNull(VehicleQuestion.AC_TEMP.answer(diParsData(acTemp = 0), null))
    }

    @Test fun `ASK in the dictionary runs the question`() {
        val d = VoiceDictionary.parse("solo какой заряд => ASK soc")
        assertEquals(ParseResult.Ask(VehicleQuestion.SOC), d.match(VoiceDictionary.words("какой заряд")))
    }

    @Test fun `an unknown question in the dictionary is a loader error`() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("solo какой бензин => ASK fuel")
        }
        assertTrue(e.message, "fuel" in e.message.orEmpty())
    }

    @Test fun `every question is asked by some phrase of the dictionary`() {
        val asked = VoiceDictionary.load().phrases().mapNotNull { (it.second as? ParseResult.Ask)?.question }.toSet()
        assertEquals(VehicleQuestion.entries.toSet(), asked)
    }

    @Test fun `english answers match exact singular, plural, minus, and null rules`() {
        assertEquals("It is 5 degrees outside.", VehicleQuestion.OUTSIDE_TEMP.answer(diParsData(exteriorTemp = 5), null, VoiceLanguage.EN))
        assertEquals("It is minus 3 degrees outside.", VehicleQuestion.OUTSIDE_TEMP.answer(diParsData(exteriorTemp = -3), null, VoiceLanguage.EN))
        assertEquals("It is 1 degree outside.", VehicleQuestion.OUTSIDE_TEMP.answer(diParsData(exteriorTemp = 1), null, VoiceLanguage.EN))
        assertEquals("It is 22 degrees in the cabin.", VehicleQuestion.CABIN_TEMP.answer(diParsData(insideTemp = 22), null, VoiceLanguage.EN))
        assertEquals("The battery is at 72 percent.", VehicleQuestion.SOC.answer(diParsData(soc = 72), null, VoiceLanguage.EN))
        assertEquals("The battery is at 1 percent.", VehicleQuestion.SOC.answer(diParsData(soc = 1), null, VoiceLanguage.EN))
        assertEquals("The range is 310 kilometers.", VehicleQuestion.RANGE.answer(diParsData(soc = 65), 310.4, VoiceLanguage.EN))
        assertEquals("The range is 1 kilometer.", VehicleQuestion.RANGE.answer(diParsData(soc = 65), 1.0, VoiceLanguage.EN))
        assertEquals("The climate is set to 22 degrees.", VehicleQuestion.AC_TEMP.answer(diParsData(acTemp = 22), null, VoiceLanguage.EN))

        val empty = diParsData()
        VehicleQuestion.entries.forEach { q ->
            assertNull("$q without a snapshot (EN)", q.answer(null, null, VoiceLanguage.EN))
            assertNull("$q with nothing read (EN)", q.answer(empty, null, VoiceLanguage.EN))
        }
        assertNull(VehicleQuestion.SOC.answer(diParsData(soc = 0), null, VoiceLanguage.EN))
        assertNull(VehicleQuestion.SOC.answer(diParsData(soc = 101), null, VoiceLanguage.EN))
        assertNull(VehicleQuestion.AC_TEMP.answer(diParsData(acTemp = 0), null, VoiceLanguage.EN))
        assertNull(VehicleQuestion.RANGE.answer(diParsData(soc = 65), null, VoiceLanguage.EN))
    }

    @Test fun `spanish answers match exact singular, plural, minus, and null rules`() {
        assertEquals("La temperatura exterior es de 5 grados.", VehicleQuestion.OUTSIDE_TEMP.answer(diParsData(exteriorTemp = 5), null, VoiceLanguage.ES))
        assertEquals("La temperatura exterior es de menos 3 grados.", VehicleQuestion.OUTSIDE_TEMP.answer(diParsData(exteriorTemp = -3), null, VoiceLanguage.ES))
        assertEquals("La temperatura exterior es de 1 grado.", VehicleQuestion.OUTSIDE_TEMP.answer(diParsData(exteriorTemp = 1), null, VoiceLanguage.ES))
        assertEquals("La temperatura interior es de 22 grados.", VehicleQuestion.CABIN_TEMP.answer(diParsData(insideTemp = 22), null, VoiceLanguage.ES))
        assertEquals("La batería está al 72 por ciento.", VehicleQuestion.SOC.answer(diParsData(soc = 72), null, VoiceLanguage.ES))
        assertEquals("La batería está al 1 por ciento.", VehicleQuestion.SOC.answer(diParsData(soc = 1), null, VoiceLanguage.ES))
        assertEquals("La autonomía es de 310 kilómetros.", VehicleQuestion.RANGE.answer(diParsData(soc = 65), 310.4, VoiceLanguage.ES))
        assertEquals("La autonomía es de 1 kilómetro.", VehicleQuestion.RANGE.answer(diParsData(soc = 65), 1.0, VoiceLanguage.ES))
        assertEquals("El clima está en 22 grados.", VehicleQuestion.AC_TEMP.answer(diParsData(acTemp = 22), null, VoiceLanguage.ES))

        val empty = diParsData()
        VehicleQuestion.entries.forEach { q ->
            assertNull("$q without a snapshot (ES)", q.answer(null, null, VoiceLanguage.ES))
            assertNull("$q with nothing read (ES)", q.answer(empty, null, VoiceLanguage.ES))
        }
        assertNull(VehicleQuestion.SOC.answer(diParsData(soc = 0), null, VoiceLanguage.ES))
        assertNull(VehicleQuestion.SOC.answer(diParsData(soc = 101), null, VoiceLanguage.ES))
        assertNull(VehicleQuestion.AC_TEMP.answer(diParsData(acTemp = 0), null, VoiceLanguage.ES))
        assertNull(VehicleQuestion.RANGE.answer(diParsData(soc = 65), null, VoiceLanguage.ES))
    }

    @Test fun `explicit RU language keeps default russian answers unchanged`() {
        val readings = listOf(
            null to null,
            diParsData() to null,
            diParsData(exteriorTemp = 5, insideTemp = 22, soc = 72, acTemp = 22) to 310.4,
            diParsData(exteriorTemp = -3, insideTemp = 1, soc = 1, acTemp = 21) to 1.0,
        )
        for ((d, r) in readings) {
            for (q in VehicleQuestion.entries) {
                assertEquals("$q ($d, $r)", q.answer(d, r), q.answer(d, r, VoiceLanguage.RU))
            }
        }
    }
}
