package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Parity and edge-case tests for the compiled AST VoiceDictionary loader, matcher, and NluParser cache. */
class VoiceDictionaryAstParityTest {

    @Test fun detects_direct_and_mutual_cycles_in_rules_and_slots() {
        val selfRule = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("rule a: <a>\n<a> окно => 主驾打开100")
        }
        assertTrue(selfRule.message, "refers to itself" in selfRule.message.orEmpty())

        val mutualRule = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("rule a: <b>\nrule b: <a>\n<a> окно => 主驾打开100")
        }
        assertTrue(mutualRule.message, "refers to itself" in mutualRule.message.orEmpty())

        val selfSlot = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("list a: {a} => X\n{a} окно => {a}")
        }
        assertTrue(selfSlot.message, "refers to itself" in selfSlot.message.orEmpty())

        val crossCycle = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("rule a: {b}\nlist b: <a> => X\n<a> окно => {b}")
        }
        assertTrue(crossCycle.message, "refers to itself" in crossCycle.message.orEmpty())
    }

    @Test fun rejects_duplicate_slot_in_one_phrase_but_allows_same_slot_in_disjoint_alternatives() {
        val dupDirect = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("list w: а => A\n{w} {w} => {w}")
        }
        assertTrue(dupDirect.message, "used twice" in dupDirect.message.orEmpty())

        val dupOptional = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("list w: а => A\n[{w}] {w} => {w}")
        }
        assertTrue(dupOptional.message, "used twice" in dupOptional.message.orEmpty())

        val validDisjoint = VoiceDictionary.parse(
            """
            list w: а => A ; б => B
            ({w} раз | {w} пара) => {w}
            """.trimIndent(),
        )
        assertEquals(ParseResult.Command("A"), validDisjoint.match(listOf("а", "раз")))
        assertEquals(ParseResult.Command("B"), validDisjoint.match(listOf("б", "пара")))
    }

    @Test fun rejects_empty_phrase_and_unfilled_command_slots() {
        val emptyPhrase = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("[открой] [окно] => 主驾打开100")
        }
        assertTrue(emptyPhrase.message, "no words" in emptyPhrase.message.orEmpty())

        val missingOptionalSlot = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("list w: а => A\n[{w}] окно => {w}X")
        }
        assertTrue(missingOptionalSlot.message, "{w} has no value" in missingOptionalSlot.message.orEmpty())

        val missingBranchSlot = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("list w: а => A\n({w} окно | люк) => {w}X")
        }
        assertTrue(missingBranchSlot.message, "{w} has no value" in missingBranchSlot.message.orEmpty())
    }

    @Test fun validates_multi_valued_slots_in_commands_vol_and_navigate() {
        val twoMultiSameTerm = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse(
                """
                list a: один => X,Y
                list b: два => 1,2
                {a} {b} => {a}_{b}
                """.trimIndent(),
            )
        }
        assertTrue(twoMultiSameTerm.message, "multi-valued" in twoMultiSameTerm.message.orEmpty())

        val multiInVol = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("list v: звук => 10,20\n{v} => VOL {v}")
        }
        assertTrue(multiInVol.message, "multi-valued" in multiInVol.message.orEmpty())

        val multiInNav = assertThrows(IllegalArgumentException::class.java) {
            VoiceDictionary.parse("list d: туда => home,work\n{d} => NAVIGATE {d}")
        }
        assertTrue(multiInNav.message, "multi-valued" in multiInNav.message.orEmpty())

        // Same multi-valued slot referenced twice in one term fans out pairwise; separate terms each allow one.
        val valid = VoiceDictionary.parse(
            """
            list a: альфа => X,Y
            list b: бета => 1,2
            {a} => {a}_{a}
            {a} {b} => {a}A + {b}B
            """.trimIndent(),
        )
        assertEquals(ParseResult.Command(listOf("X_X", "Y_Y")), valid.match(listOf("альфа")))
        assertEquals(ParseResult.Command(listOf("XA", "YA", "1B", "2B")), valid.match(listOf("альфа", "бета")))
    }

    @Test fun handles_number_normalization_leading_zeros_four_digit_literals_and_num_start_templates() {
        val d = VoiceDictionary.parse(
            """
            range temp: 1..30
            {temp} градусов => T{temp}
            код 1000 => K1000
            уровень 50 => L50
            """.trimIndent(),
        )
        // Leading zeros normalize via VoiceNormalizer.number("05") -> 5 -> "5"
        assertEquals(ParseResult.Command("T5"), d.match(listOf("05", "градусов")))
        assertEquals(ParseResult.Command("T30"), d.match(listOf("30", "градусов")))
        assertNull(d.match(listOf("31", "градусов")))
        // 4-digit token stays literal (VoiceNormalizer.number("1000") == null)
        assertEquals(ParseResult.Command("K1000"), d.match(listOf("код", "1000")))
        assertNull(d.match(listOf("1000", "градусов")))
        // Literal numeric token in template matches numerically
        assertEquals(ParseResult.Command("L50"), d.match(listOf("уровень", "50")))
        assertEquals(ParseResult.Command("L50"), d.match(listOf("уровень", "050")))
        assertNull(d.match(listOf("уровень", "51")))
    }

    @Test fun handles_same_result_duplicates_conflicting_templates_and_solo_compound_filtering() {
        val d = VoiceDictionary.parse(
            """
            открой люк => 天窗打开100
            открой [весь] люк => 天窗打开100
            solo закрой дверь => CMD_SOLO
            закрой дверь => CMD_NON_SOLO
            """.trimIndent(),
        )
        // Multiple templates yielding identical ParseResult resolve cleanly.
        assertEquals(ParseResult.Command("天窗打开100"), d.match(listOf("открой", "люк")))
        // Outside compound, solo and non-solo conflict -> null; inside compound, solo is excluded -> CMD_NON_SOLO.
        assertNull(d.match(listOf("закрой", "дверь"), inCompound = false))
        assertEquals(ParseResult.Command("CMD_NON_SOLO"), d.match(listOf("закрой", "дверь"), inCompound = true))
        assertEquals(1, d.conflicts().size)
    }

    @Test fun handles_nested_slots_nullable_prefixes_and_range_overlap_conflicts() {
        val nested = VoiceDictionary.parse(
            """
            list side: левое => L ; правое => R
            list obj: [мое] {side} окно => W
            [быстро] [почти] открой {obj} => {obj}_{side}
            """.trimIndent(),
        )
        assertEquals(ParseResult.Command("W_L"), nested.match(listOf("открой", "левое", "окно")))
        assertEquals(ParseResult.Command("W_R"), nested.match(listOf("быстро", "почти", "открой", "мое", "правое", "окно")))

        val overlapping = VoiceDictionary.parse(
            """
            range a: 10..20
            range b: 20..30
            шаг {a} => A{a}
            шаг {b} => B{b}
            """.trimIndent(),
        )
        assertEquals(1, overlapping.conflicts().size)
        assertTrue(overlapping.conflicts().single().contains("\"шаг 20\""))
        assertNull(overlapping.match(listOf("шаг", "20")))
        assertEquals(ParseResult.Command("A15"), overlapping.match(listOf("шаг", "15")))
        assertEquals(ParseResult.Command("B25"), overlapping.match(listOf("шаг", "25")))

        val disjoint = VoiceDictionary.parse(
            """
            range a: 10..20
            range b: 21..30
            шаг {a} => A{a}
            шаг {b} => B{b}
            """.trimIndent(),
        )
        assertTrue(disjoint.conflicts().isEmpty())
    }

    @Test fun nluParser_switches_languages_cleanly_and_is_thread_safe() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = List(40) { i ->
                Callable {
                    when (i % 3) {
                        0 -> assertEquals(ParseResult.Command("天窗打开0"), NluParser.parse("закрой люк", VoiceLanguage.RU))
                        1 -> assertEquals(ParseResult.Command("天窗打开0"), NluParser.parse("close the sunroof", VoiceLanguage.EN))
                        else -> assertEquals(ParseResult.Command("天窗打开0"), NluParser.parse("cierra el techo", VoiceLanguage.ES))
                    }
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        // Switching languages sequentially retains only the most recent active pack.
        NluParser.parse("закрой люк", VoiceLanguage.RU)
        assertEquals(VoiceLanguage.RU, NluParser.activeLanguageForTest())
        NluParser.parse("close the sunroof", VoiceLanguage.EN)
        assertEquals(VoiceLanguage.EN, NluParser.activeLanguageForTest())
        NluParser.parse("cierra el techo", VoiceLanguage.ES)
        assertEquals(VoiceLanguage.ES, NluParser.activeLanguageForTest())
    }
}
