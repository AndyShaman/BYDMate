package com.bydmate.docs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class InAppDocsGeneratorTest {

    // -------------------------------------------------------------------------
    // githubSlug
    // -------------------------------------------------------------------------

    @Test
    fun `githubSlug preserves double-dashes and Unicode Cyrillic or Latin`() {
        assertEquals("abrp--live-телеметрия", InAppDocsGenerator.githubSlug("ABRP — Live телеметрия"))
        assertEquals("data--network", InAppDocsGenerator.githubSlug("Data & Network"))
        assertEquals("экран-машина", InAppDocsGenerator.githubSlug("Экран «Машина»"))
        assertEquals("диагностика-ошибки-в-блоках", InAppDocsGenerator.githubSlug("Диагностика: ошибки в блоках"))
        assertEquals("the-car-screen", InAppDocsGenerator.githubSlug("The \"Car\" Screen"))
        assertEquals("abrp-live-telemetry", InAppDocsGenerator.githubSlug("ABRP: Live Telemetry"))
    }

    // -------------------------------------------------------------------------
    // PRIVATE_TERM_REGEX & findPrivateTermViolations
    // -------------------------------------------------------------------------

    @Test
    fun `PRIVATE_TERM_REGEX matches core private markers`() {
        val regex = InAppDocsGenerator.PRIVATE_TERM_REGEX
        assertTrue(regex.containsMatchIn("bydmate-alice"))
        assertTrue(regex.containsMatchIn("bydmate.duckdns.org"))
        assertTrue(regex.containsMatchIn("bydmate-bridge"))
        assertTrue(regex.containsMatchIn("Умный дом"))
        assertTrue(regex.containsMatchIn("Smart Home"))
    }

    @Test
    fun `findPrivateTermViolations catches all forbidden terms and includes fileLabel`() {
        val forbiddenTerms = listOf(
            "Умный дом",
            "канал Алисы",
            "bydmate-alice",
            "duckdns",
            "bydmate-bridge",
            "Smart Home",
        )
        for (term in forbiddenTerms) {
            val violations = InAppDocsGenerator.findPrivateTermViolations(
                text = "## [4.7.1] - 2026-12-04\n- Added $term integration\n",
                fileLabel = "CHANGELOG.md",
                minMajorVersion = 4,
            )
            assertTrue("Expected violation for term '$term'", violations.isNotEmpty())
            assertTrue(
                "Expected fileLabel in violation message for '$term'",
                violations.any { it.contains("CHANGELOG.md") },
            )
        }
    }

    @Test
    fun `findPrivateTermViolations allows legitimate Yandex Navigator Alice mentions`() {
        val violations = InAppDocsGenerator.findPrivateTermViolations(
            text = """
                ## [4.7.1] - 2026-12-04
                ### Новое
                - Подсказки Яндекс Навигатор (Алиса) на лобовом стекле.
                - Hints from Yandex Navigator (Alice) on the HUD.
            """.trimIndent(),
            fileLabel = "README.md",
            minMajorVersion = null,
        )
        assertTrue("Expected no violations, got: $violations", violations.isEmpty())
    }

    // -------------------------------------------------------------------------
    // generateChangelogJson
    // -------------------------------------------------------------------------

    @Test
    fun `generateChangelogJson skips empty Unreleased and drops compare footer lines`() {
        val markdown = """
            # Changelog

            ## [Unreleased]

            ## [4.7.1] - 2026-12-04

            ### Новое
            - Проверка доступа датчиков колёс.

            ### Изменено
            - Обновлена ссылка доната.

            ### Исправления
            - Исправлен совет на Главной для гибридов.

            [Unreleased]: https://github.com/AndyShaman/BYDMate/compare/v4.7.1...HEAD
            [4.7.1]: https://github.com/AndyShaman/BYDMate/compare/v4.7.0...v4.7.1
        """.trimIndent()

        val json = InAppDocsGenerator.generateChangelogJson(
            markdown = markdown,
            lang = "ru",
            sourceName = "CHANGELOG.md",
        )
        val root = TestJsonParser.parseObject(json)
        assertEquals("ru", root["lang"])

        @Suppress("UNCHECKED_CAST")
        val releases = root["releases"] as List<Map<String, Any?>>
        assertEquals(1, releases.size)
        assertEquals("4.7.1", releases[0]["version"])
        assertEquals("2026-12-04", releases[0]["date"])

        @Suppress("UNCHECKED_CAST")
        val groups = releases[0]["groups"] as List<Map<String, Any?>>
        assertEquals(listOf("added", "changed", "fixed"), groups.map { it["kind"] })
        assertEquals(listOf("Проверка доступа датчиков колёс."), groups[0]["items"])
        assertEquals(listOf("Обновлена ссылка доната."), groups[1]["items"])
        assertEquals(listOf("Исправлен совет на Главной для гибридов."), groups[2]["items"])

        assertFalse(json.contains("Unreleased"))
        assertFalse(json.contains("compare/v4.7.0...v4.7.1"))
    }

    @Test
    fun `generateChangelogJson includes Unreleased when it has bullet items and maps English groups`() {
        val markdown = """
            # Changelog

            ## [Unreleased]

            ### Added
            - In-app What's New screen.

            ### Changed
            - Updated donation link order.

            ### Fixed
            - Fixed cold-start badge flicker.

            ## [4.7.1] - 2026-12-04

            ### Fixed
            - Fixed hybrid advice card.
        """.trimIndent()

        val json = InAppDocsGenerator.generateChangelogJson(
            markdown = markdown,
            lang = "en",
            sourceName = "CHANGELOG.en.md",
        )
        val root = TestJsonParser.parseObject(json)
        assertEquals("en", root["lang"])

        @Suppress("UNCHECKED_CAST")
        val releases = root["releases"] as List<Map<String, Any?>>
        assertEquals(2, releases.size)
        assertEquals("Unreleased", releases[0]["version"])

        @Suppress("UNCHECKED_CAST")
        val groups = releases[0]["groups"] as List<Map<String, Any?>>
        assertEquals(listOf("added", "changed", "fixed"), groups.map { it["kind"] })
        assertEquals(listOf("In-app What's New screen."), groups[0]["items"])
    }

    @Test
    fun `generateChangelogJson throws on private terms in v4+ or Unreleased when failOnPrivateTerms is true`() {
        val forbiddenTerms = listOf(
            "Умный дом",
            "канал Алисы",
            "bydmate-alice",
            "duckdns",
            "bydmate-bridge",
            "Smart Home",
        )

        for (term in forbiddenTerms) {
            val mdV4 = """
                ## [4.7.1] - 2026-12-04
                ### Новое
                - Добавлен $term для отладки.
            """.trimIndent()
            assertThrows(
                "Expected IllegalStateException for term '$term' in v4.7.1",
                IllegalStateException::class.java,
            ) {
                InAppDocsGenerator.generateChangelogJson(
                    markdown = mdV4,
                    lang = "ru",
                    sourceName = "CHANGELOG.md",
                    failOnPrivateTerms = true,
                    strictMinMajorVersion = 4,
                )
            }

            val mdUnreleased = """
                ## [Unreleased]
                ### Added
                - Added $term hook.
            """.trimIndent()
            assertThrows(
                "Expected IllegalStateException for term '$term' in Unreleased",
                IllegalStateException::class.java,
            ) {
                InAppDocsGenerator.generateChangelogJson(
                    markdown = mdUnreleased,
                    lang = "en",
                    sourceName = "CHANGELOG.en.md",
                    failOnPrivateTerms = true,
                    strictMinMajorVersion = 4,
                )
            }
        }
    }

    @Test
    fun `generateChangelogJson allows legitimate Yandex Navigator Alice in changelog`() {
        val markdown = """
            ## [4.7.1] - 2026-12-04
            ### Новое
            - Подсказки Яндекс Навигатор (Алиса) на HUD.
            - Support for Yandex Navigator (Alice) maneuvers.
        """.trimIndent()

        val json = InAppDocsGenerator.generateChangelogJson(
            markdown = markdown,
            lang = "ru",
            sourceName = "CHANGELOG.md",
            failOnPrivateTerms = true,
            strictMinMajorVersion = 4,
        )
        assertTrue(json.contains("Яндекс Навигатор (Алиса)"))
        assertTrue(json.contains("Yandex Navigator (Alice)"))
    }

    @Test
    fun `generateChangelogJson with strictMinMajorVersion 4 strips historical pre-4 private line without throwing`() {
        val markdown = """
            ## [4.0.0] - 2026-11-01
            ### Новое
            - Полная локальная аналитика.

            ## [3.9.0] - 2026-10-01
            ### Новое
            - Скрытый мост Умный дом для тестов.
            - Обычное улучшение расхода.
        """.trimIndent()

        val json = InAppDocsGenerator.generateChangelogJson(
            markdown = markdown,
            lang = "ru",
            sourceName = "CHANGELOG.md",
            failOnPrivateTerms = true,
            strictMinMajorVersion = 4,
        )
        assertFalse("Pre-4.0 private line must be stripped from output JSON", json.contains("Умный дом"))
        assertTrue("Non-private pre-4.0 line should remain", json.contains("Обычное улучшение расхода."))
    }

    // -------------------------------------------------------------------------
    // generateGuideJson
    // -------------------------------------------------------------------------

    @Test
    fun `generateGuideJson strips HTML chrome badges language switcher and Screenshots section`() {
        val markdown = """
            <div align="center">

            <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="120" alt="BYDMate icon">

            # BYDMate

            ### Trip Logger & Energy Analytics

            [![Android](https://img.shields.io/badge/Android-10%2B-3DDC84)](https://developer.android.com)

            [English](README.en.md) | [中文](README.zh.md) | **Русский**

            **Реальный расход и автоматизация.**

            [Обзор](#обзор) | [Скриншоты](#скриншоты)

            </div>

            ---

            ## Обзор

            Основной текст раздела с [ссылкой на скриншоты](#скриншоты).

            ## Скриншоты

            ![Главный экран](docs/screenshots/home.png)
        """.trimIndent()

        val json = InAppDocsGenerator.generateGuideJson(
            markdown = markdown,
            lang = "ru",
            sourceName = "README.md",
        )
        val parsed = TestJsonParser.parseObject(json)
        assertEquals("ru", parsed["lang"])

        assertFalse(json.contains("<div align=\"center\">"))
        assertFalse(json.contains("img.shields.io"))
        assertFalse(json.contains("<img"))
        assertFalse(json.contains("README.en.md"))
        assertFalse(json.contains("docs/screenshots/home.png"))

        @Suppress("UNCHECKED_CAST")
        val sections = parsed["sections"] as List<Map<String, Any?>>
        assertEquals(1, sections.size)
        assertEquals("обзор", sections[0]["id"])
    }

    @Test
    fun `generateGuideJson parses all block types accurately`() {
        val markdown = """
            # BYDMate

            **Subtitle line here.**

            [Automations](#автоматизация)

            ---

            ## Автоматизация

            Вводный абзац про правила.

            ### Настройка триггера

            - Первый пункт
            - Второй пункт

            1. Шаг один
            2. Шаг два

            | Поле | Значение |
            | --- | --- |
            | SOC | 80% |

            ```kotlin
            val threshold = 80
            ```

            > Важное предупреждение для водителя.
        """.trimIndent()

        val json = InAppDocsGenerator.generateGuideJson(
            markdown = markdown,
            lang = "ru",
            sourceName = "README.md",
        )
        val parsed = TestJsonParser.parseObject(json)
        val strings = TestJsonParser.collectAllStrings(parsed)

        assertTrue(strings.contains("настройка-триггера"))
        assertTrue(strings.contains("Настройка триггера"))
        assertTrue(strings.contains("Вводный абзац про правила."))
        assertTrue(strings.contains("Первый пункт"))
        assertTrue(strings.contains("Второй пункт"))
        assertTrue(strings.contains("Шаг один"))
        assertTrue(strings.contains("Шаг два"))
        assertTrue(strings.contains("Поле"))
        assertTrue(strings.contains("Значение"))
        assertTrue(strings.contains("SOC"))
        assertTrue(strings.contains("80%"))
        assertTrue(strings.contains("kotlin"))
        assertTrue(strings.contains("val threshold = 80"))
        assertTrue(strings.any { it.contains("Важное предупреждение для водителя.") && !it.startsWith(">") })
    }

    @Test
    fun `generateGuideJson validates internal anchors and skips Screenshots anchor check`() {
        val validMarkdown = """
            # BYDMate

            [Safety](#safety) | [Screenshots](#screenshots) | [HUD](#hud-details)

            ## Safety

            See [HUD](#hud-details) and [Screenshots](#screenshots).

            ## Screenshots

            ![Screen](screen.png)

            ## HUD Details

            ### HUD Details

            HUD guidance works with Yandex Navigator (Alice).
        """.trimIndent()

        val json = InAppDocsGenerator.generateGuideJson(
            markdown = validMarkdown,
            lang = "en",
            sourceName = "README.en.md",
            validateAnchors = true,
        )
        assertTrue(json.contains("Yandex Navigator (Alice)"))

        val brokenMarkdown = """
            # BYDMate

            ## Safety

            Broken link: [Broken](#does-not-exist).
        """.trimIndent()

        assertThrows(IllegalStateException::class.java) {
            InAppDocsGenerator.generateGuideJson(
                markdown = brokenMarkdown,
                lang = "en",
                sourceName = "README.en.md",
                validateAnchors = true,
            )
        }
    }

    @Test
    fun `generateGuideJson rejects private terms and allows Yandex Navigator Alice`() {
        val privateTerms = listOf("bydmate-bridge", "duckdns", "Smart Home", "Умный дом")
        for (term in privateTerms) {
            val md = """
                # BYDMate
                ## Overview
                Supports $term bridge.
            """.trimIndent()

            assertThrows(
                "Expected IllegalStateException for guide private term '$term'",
                IllegalStateException::class.java,
            ) {
                InAppDocsGenerator.generateGuideJson(
                    markdown = md,
                    lang = "en",
                    sourceName = "README.en.md",
                    failOnPrivateTerms = true,
                )
            }
        }

        val allowedMd = """
            # BYDMate
            ## HUD
            Работает с Яндекс Навигатор (Алиса) и Yandex Navigator (Alice).
        """.trimIndent()

        val json = InAppDocsGenerator.generateGuideJson(
            markdown = allowedMd,
            lang = "ru",
            sourceName = "README.md",
            failOnPrivateTerms = true,
        )
        assertTrue(json.contains("Яндекс Навигатор (Алиса)"))
        assertTrue(json.contains("Yandex Navigator (Alice)"))
    }

    @Test
    fun `R1-25 assertNoPrivateTermsInJson rejects private terms anywhere in generated release JSON`() {
        val privateTerms = listOf(
            "bydmate-bridge",
            "duckdns",
            "Умный дом",
            "Smart Home",
            "канал Алисы",
            "Alice channel",
        )
        for (term in privateTerms) {
            val changelogJsonWithMetadataLeak = InAppDocsGenerator.generateChangelogJson(
                markdown = """
                    ## [3.9.0] - 2026-10-01 ($term)
                    ### Новое
                    - Обычная запись без секрета.
                """.trimIndent(),
                lang = "ru",
                sourceName = "CHANGELOG.md",
                failOnPrivateTerms = false,
            )
            assertThrows(
                "Expected IllegalStateException for private term '$term' in changelog JSON",
                IllegalStateException::class.java,
            ) {
                InAppDocsGenerator.assertNoPrivateTermsInJson(changelogJsonWithMetadataLeak, "changelog_ru.json")
            }

            val guideJsonWithTitleLeak = InAppDocsGenerator.generateGuideJson(
                markdown = """
                    # BYDMate ($term)
                    ## Overview
                    Clean body paragraph.
                """.trimIndent(),
                lang = "en",
                sourceName = "README.en.md",
                failOnPrivateTerms = false,
                validateAnchors = false,
            )
            assertThrows(
                "Expected IllegalStateException for private term '$term' in guide JSON",
                IllegalStateException::class.java,
            ) {
                InAppDocsGenerator.assertNoPrivateTermsInJson(guideJsonWithTitleLeak, "guide_en.json")
            }
        }

        val cleanJson = InAppDocsGenerator.generateGuideJson(
            markdown = """
                # BYDMate
                ## HUD
                Подсказки Яндекс Навигатор (Алиса) и Yandex Navigator (Alice).
            """.trimIndent(),
            lang = "ru",
            sourceName = "README.md",
            failOnPrivateTerms = true,
        )
        InAppDocsGenerator.assertNoPrivateTermsInJson(cleanJson, "guide_ru.json")
    }

    // -------------------------------------------------------------------------
    // Minimal dependency-free JSON parser for test assertions
    // -------------------------------------------------------------------------

    private class TestJsonParser private constructor(private val input: String) {
        private var pos = 0

        companion object {
            @Suppress("UNCHECKED_CAST")
            fun parseObject(json: String): Map<String, Any?> {
                val parser = TestJsonParser(json)
                val value = parser.parseValue()
                parser.skipWhitespace()
                require(parser.pos == json.length) { "Trailing JSON content at ${parser.pos}" }
                return value as Map<String, Any?>
            }

            fun collectAllStrings(node: Any?): List<String> {
                val out = mutableListOf<String>()
                fun visit(v: Any?) {
                    when (v) {
                        is String -> out.add(v)
                        is Map<*, *> -> v.values.forEach(::visit)
                        is List<*> -> v.forEach(::visit)
                    }
                }
                visit(node)
                return out
            }
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            check(pos < input.length) { "Unexpected end of JSON" }
            return when (val ch = input[pos]) {
                '{' -> parseObjectValue()
                '[' -> parseArrayValue()
                '"' -> parseStringValue()
                't', 'f' -> parseBooleanValue()
                'n' -> parseNullValue()
                '-', in '0'..'9' -> parseNumberValue()
                else -> error("Unexpected JSON char '$ch' at $pos")
            }
        }

        private fun parseObjectValue(): Map<String, Any?> {
            pos++ // '{'
            val map = linkedMapOf<String, Any?>()
            skipWhitespace()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseStringValue()
                skipWhitespace()
                require(pos < input.length && input[pos] == ':') { "Expected ':' at $pos" }
                pos++
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                require(pos < input.length) { "Unterminated JSON object" }
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> error("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArrayValue(): List<Any?> {
            pos++ // '['
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                require(pos < input.length) { "Unterminated JSON array" }
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> error("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseStringValue(): String {
            require(input[pos] == '"') { "Expected '\"' at $pos" }
            pos++
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < input.length) { "Unterminated escape" }
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = input.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> error("Invalid escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            error("Unterminated JSON string")
        }

        private fun parseBooleanValue(): Boolean =
            if (input.startsWith("true", pos)) {
                pos += 4
                true
            } else if (input.startsWith("false", pos)) {
                pos += 5
                false
            } else {
                error("Invalid boolean at $pos")
            }

        private fun parseNullValue(): Any? {
            require(input.startsWith("null", pos)) { "Invalid null at $pos" }
            pos += 4
            return null
        }

        private fun parseNumberValue(): Number {
            val start = pos
            if (input[pos] == '-') pos++
            while (pos < input.length && input[pos].isDigit()) pos++
            var isFloat = false
            if (pos < input.length && input[pos] == '.') {
                isFloat = true
                pos++
                while (pos < input.length && input[pos].isDigit()) pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                while (pos < input.length && input[pos].isDigit()) pos++
            }
            val raw = input.substring(start, pos)
            return if (isFloat) raw.toDouble() else raw.toLong()
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) {
                pos++
            }
        }
    }
}
