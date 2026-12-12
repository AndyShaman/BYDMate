package com.bydmate.app.data.docs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InAppDocsParserTest {

    // -------------------------------------------------------------------------
    // DocLanguage.forAppLanguage
    // -------------------------------------------------------------------------

    @Test
    fun `DocLanguage forAppLanguage maps ru be null blank to RU and others to EN`() {
        assertEquals(DocLanguage.RU, DocLanguage.forAppLanguage("ru"))
        assertEquals(DocLanguage.RU, DocLanguage.forAppLanguage("be"))
        assertEquals(DocLanguage.RU, DocLanguage.forAppLanguage(null))
        assertEquals(DocLanguage.RU, DocLanguage.forAppLanguage(""))
        assertEquals(DocLanguage.RU, DocLanguage.forAppLanguage("ru-RU"))

        assertEquals(DocLanguage.EN, DocLanguage.forAppLanguage("en"))
        assertEquals(DocLanguage.EN, DocLanguage.forAppLanguage("es"))
        assertEquals(DocLanguage.EN, DocLanguage.forAppLanguage("pl"))
        assertEquals(DocLanguage.EN, DocLanguage.forAppLanguage("pt"))
        assertEquals(DocLanguage.EN, DocLanguage.forAppLanguage("zh"))
        assertEquals(DocLanguage.EN, DocLanguage.forAppLanguage("en_US"))
    }

    // -------------------------------------------------------------------------
    // parseChangelog & searchChangelog
    // -------------------------------------------------------------------------

    @Test
    fun `parseChangelog parses releases and all ChangelogGroupKind variants`() {
        val json = JSONObject().apply {
            put("lang", "ru")
            put(
                "releases",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("version", "4.7.1")
                            put("date", "2026-12-04")
                            put(
                                "groups",
                                JSONArray().apply {
                                    put(groupJson("added", "Новое", listOf("Кнопка проверки доступа датчиков колёс")))
                                    put(groupJson("changed", "Изменено", listOf("Обновлён порядок донатов")))
                                    put(groupJson("fixed", "Исправления", listOf("Исправлен расчёт для гибридов")))
                                    put(groupJson("other", "Прочее", listOf("Внутренняя очистка")))
                                },
                            )
                        },
                    )
                },
            )
        }.toString()

        val doc = InAppDocsParser.parseChangelog(json)
        assertEquals(DocLanguage.RU, doc.lang)
        assertEquals(1, doc.releases.size)

        val release = doc.releases[0]
        assertEquals("4.7.1", release.version)
        assertEquals("2026-12-04", release.date)
        assertEquals(4, release.groups.size)
        assertEquals(ChangelogGroupKind.ADDED, release.groups[0].kind)
        assertEquals("Новое", release.groups[0].title)
        assertEquals(listOf("Кнопка проверки доступа датчиков колёс"), release.groups[0].items)
        assertEquals(ChangelogGroupKind.CHANGED, release.groups[1].kind)
        assertEquals(ChangelogGroupKind.FIXED, release.groups[2].kind)
        assertEquals(ChangelogGroupKind.OTHER, release.groups[3].kind)
    }

    @Test
    fun `searchChangelog handles blank query and case-insensitive multi-word filtering`() {
        val doc = ChangelogDoc(
            lang = DocLanguage.EN,
            releases = listOf(
                ChangelogRelease(
                    version = "4.7.1",
                    date = "2026-12-04",
                    groups = listOf(
                        ChangelogGroup(
                            kind = ChangelogGroupKind.ADDED,
                            title = "Added",
                            items = listOf(
                                "TPMS write access check button",
                                "Wiper service position action",
                            ),
                        ),
                    ),
                ),
                ChangelogRelease(
                    version = "4.7.0",
                    date = "2026-12-03",
                    groups = listOf(
                        ChangelogGroup(
                            kind = ChangelogGroupKind.ADDED,
                            title = "Added",
                            items = listOf(
                                "Spanish UI and offline voice assistant",
                                "HUD maneuver arrows via Yandex Navigator",
                            ),
                        ),
                    ),
                ),
            ),
        )

        assertEquals(2, InAppDocsParser.searchChangelog(doc, "").size)
        assertEquals(2, InAppDocsParser.searchChangelog(doc, "   ").size)

        val tpmsHits = InAppDocsParser.searchChangelog(doc, "tpms BUTTON")
        assertEquals(1, tpmsHits.size)
        assertEquals("4.7.1", tpmsHits[0].version)

        val hudHits = InAppDocsParser.searchChangelog(doc, "hud YANDEX")
        assertEquals(1, hudHits.size)
        assertEquals("4.7.0", hudHits[0].version)

        val noneHits = InAppDocsParser.searchChangelog(doc, "nonexistent feature xyz")
        assertTrue(noneHits.isEmpty())
    }

    // -------------------------------------------------------------------------
    // parseGuide
    // -------------------------------------------------------------------------

    @Test
    fun `parseGuide parses quickChips sections destinationId subAnchors and all 6 GuideBlock types`() {
        val doc = InAppDocsParser.parseGuide(buildFullGuideJson())
        assertEquals(DocLanguage.EN, doc.lang)
        assertEquals("BYDMate Guide", doc.title)
        assertEquals("Real consumption and automation", doc.subtitle)
        assertEquals(listOf(GuideQuickChip("Automation", "automation")), doc.quickChips)
        assertEquals(2, doc.sections.size)

        val auto = doc.sections[0]
        assertEquals("automation", auto.id)
        assertEquals("Automation", auto.title)
        assertEquals("automation", auto.destinationId)
        assertEquals(listOf("trigger-setup"), auto.subAnchors)
        assertEquals(7, auto.blocks.size)

        assertEquals(GuideBlock.Heading(level = 3, id = "trigger-setup", text = "Trigger Setup"), auto.blocks[0])
        assertEquals(GuideBlock.Paragraph(text = "Rules run locally on DiLink."), auto.blocks[1])
        assertEquals(
            GuideBlock.BulletList(ordered = false, items = listOf("Speed guard", "SOC threshold")),
            auto.blocks[2],
        )
        assertEquals(
            GuideBlock.BulletList(ordered = true, items = listOf("Pick trigger", "Pick action")),
            auto.blocks[3],
        )
        assertEquals(
            GuideBlock.Table(headers = listOf("Param", "Value"), rows = listOf(listOf("SOC", "80%"))),
            auto.blocks[4],
        )
        assertEquals(
            GuideBlock.CodeBlock(language = "bash", code = "adb shell pm list packages"),
            auto.blocks[5],
        )
        assertEquals(GuideBlock.Callout(text = "Never run unknown shell commands."), auto.blocks[6])

        assertNull(doc.sections[1].destinationId)
    }

    private fun buildFullGuideJson(): String = JSONObject().apply {
        put("lang", "en")
        put("title", "BYDMate Guide")
        put("subtitle", "Real consumption and automation")
        put("quickChips", JSONArray().put(JSONObject().put("label", "Automation").put("anchor", "automation")))
        put("sections", JSONArray().put(buildAutomationSectionJson()).put(buildSafetySectionJson()))
    }.toString()

    private fun buildAutomationSectionJson(): JSONObject = JSONObject().apply {
        put("id", "automation")
        put("title", "Automation")
        put("destinationId", "automation")
        put("subAnchors", JSONArray(listOf("trigger-setup")))
        put("searchText", "Automation trigger setup rules SOC 80% adb shell")
        put("blocks", buildSampleBlocksJson())
    }

    private fun buildSampleBlocksJson(): JSONArray = JSONArray().apply {
        put(JSONObject().put("type", "heading").put("level", 3).put("id", "trigger-setup").put("text", "Trigger Setup"))
        put(JSONObject().put("type", "paragraph").put("text", "Rules run locally on DiLink."))
        put(JSONObject().put("type", "list").put("ordered", false).put("items", JSONArray(listOf("Speed guard", "SOC threshold"))))
        put(JSONObject().put("type", "list").put("ordered", true).put("items", JSONArray(listOf("Pick trigger", "Pick action"))))
        put(JSONObject().put("type", "table").put("headers", JSONArray(listOf("Param", "Value"))).put("rows", JSONArray().put(JSONArray(listOf("SOC", "80%")))))
        put(JSONObject().put("type", "code").put("language", "bash").put("code", "adb shell pm list packages"))
        put(JSONObject().put("type", "callout").put("text", "Never run unknown shell commands."))
    }

    private fun buildSafetySectionJson(): JSONObject = JSONObject().apply {
        put("id", "safety")
        put("title", "Safety")
        put("destinationId", JSONObject.NULL)
        put("subAnchors", JSONArray())
        put("searchText", "Safety limits")
        put("blocks", JSONArray())
    }

    // -------------------------------------------------------------------------
    // findSectionByAnchor & searchGuide
    // -------------------------------------------------------------------------

    @Test
    fun `findSectionByAnchor resolves top-level id and nested subAnchors and returns null for unknown`() {
        val doc = sampleGuideDoc()

        val byTopId = InAppDocsParser.findSectionByAnchor(doc, "hud")
        assertNotNull(byTopId)
        assertEquals("hud", byTopId!!.id)

        val bySubAnchor = InAppDocsParser.findSectionByAnchor(doc, "hud-calibration")
        assertNotNull(bySubAnchor)
        assertEquals("hud", bySubAnchor!!.id)

        assertNull(InAppDocsParser.findSectionByAnchor(doc, "does-not-exist"))
    }

    @Test
    fun `searchGuide ranks title match above body match supports multi-token queries respects limit and provides snippet`() {
        val doc = GuideDoc(
            lang = DocLanguage.EN,
            title = "BYDMate Guide",
            subtitle = "Docs",
            quickChips = emptyList(),
            sections = listOf(
                GuideSection(
                    id = "cluster",
                    title = "Instrument Cluster",
                    destinationId = null,
                    blocks = listOf(GuideBlock.Paragraph("Shows route guidance alongside HUD telemetry.")),
                    subAnchors = emptyList(),
                    searchText = "Instrument Cluster Shows route guidance alongside HUD telemetry.",
                ),
                GuideSection(
                    id = "hud",
                    title = "HUD Telemetry",
                    destinationId = null,
                    blocks = listOf(GuideBlock.Paragraph("Displays speed and navigation yaw arrows.")),
                    subAnchors = emptyList(),
                    searchText = "HUD Telemetry Displays speed and navigation yaw arrows.",
                ),
                GuideSection(
                    id = "tpms",
                    title = "Tire Sensors",
                    destinationId = null,
                    blocks = listOf(GuideBlock.Paragraph("Shows HUD warning when pressure drops.")),
                    subAnchors = emptyList(),
                    searchText = "Tire Sensors Shows HUD warning when pressure drops.",
                ),
                GuideSection(
                    id = "diag",
                    title = "Diagnostics",
                    destinationId = null,
                    blocks = listOf(GuideBlock.Paragraph("Reads HUD DTC codes over UDS.")),
                    subAnchors = emptyList(),
                    searchText = "Diagnostics Reads HUD DTC codes over UDS.",
                ),
            ),
        )

        val ranked = InAppDocsParser.searchGuide(doc, "hud telemetry", limit = 8)
        assertTrue(ranked.isNotEmpty())
        assertEquals("hud", ranked.first().sectionId)
        assertTrue(ranked.first().score >= (ranked.getOrNull(1)?.score ?: 0))
        assertTrue(ranked.first().snippet.isNotBlank())

        val limited = InAppDocsParser.searchGuide(doc, "HUD", limit = 2)
        assertEquals(2, limited.size)
        assertEquals("hud", limited.first().sectionId)

        assertTrue(InAppDocsParser.searchGuide(doc, "   ", limit = 5).isEmpty())
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun groupJson(kind: String, title: String, items: List<String>): JSONObject =
        JSONObject().apply {
            put("kind", kind)
            put("title", title)
            put("items", JSONArray(items))
        }

    private fun sampleGuideDoc(): GuideDoc =
        GuideDoc(
            lang = DocLanguage.EN,
            title = "BYDMate Guide",
            subtitle = "Help",
            quickChips = listOf(GuideQuickChip("HUD", "hud")),
            sections = listOf(
                GuideSection(
                    id = "hud",
                    title = "HUD",
                    destinationId = "settings",
                    blocks = listOf(
                        GuideBlock.Heading(3, "hud-calibration", "HUD Calibration"),
                        GuideBlock.Paragraph("Turn on HUD projection in settings."),
                    ),
                    subAnchors = listOf("hud-calibration"),
                    searchText = "HUD Calibration Turn on HUD projection in settings.",
                ),
            ),
        )
}
