package com.bydmate.app.data.docs

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class InAppDocsAssetsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `all 4 generated doc assets load and are non-empty`() = runTest {
        val repository = InAppDocsRepository(context)

        val changelogRu = repository.loadChangelog(DocLanguage.RU)
        val changelogEn = repository.loadChangelog(DocLanguage.EN)
        val guideRu = repository.loadGuide(DocLanguage.RU)
        val guideEn = repository.loadGuide(DocLanguage.EN)

        assertTrue("changelog_ru must not be empty", changelogRu.releases.isNotEmpty())
        assertTrue("changelog_en must not be empty", changelogEn.releases.isNotEmpty())
        assertTrue("guide_ru sections must not be empty", guideRu.sections.isNotEmpty())
        assertTrue("guide_ru quickChips must not be empty", guideRu.quickChips.isNotEmpty())
        assertTrue("guide_en sections must not be empty", guideEn.sections.isNotEmpty())
        assertTrue("guide_en quickChips must not be empty", guideEn.quickChips.isNotEmpty())
    }

    @Test
    fun `english changelog includes expected v4_x versions`() = runTest {
        val repository = InAppDocsRepository(context)
        val changelogEn = repository.loadChangelog(DocLanguage.EN)
        val versions = changelogEn.releases.map { it.version }.toSet()

        val expected = listOf("4.7.1", "4.7.0", "4.6.0", "4.5.1", "4.5.0", "4.0.0")
        for (version in expected) {
            assertTrue("Expected version $version in changelog_en.json", versions.contains(version))
        }
    }

    @Test
    fun `generated JSON assets contain zero private terms or shields_io badges`() {
        val assetPaths = listOf(
            "docs/changelog_ru.json",
            "docs/changelog_en.json",
            "docs/guide_ru.json",
            "docs/guide_en.json",
        )
        val forbiddenMarkers = listOf(
            "bydmate-alice",
            "duckdns",
            "bydmate-bridge",
            "bridge.ai-handler",
            "умный дом",
            "smart home",
            "канал алисы",
            "alice channel",
            "img.shields.io",
        )

        for (assetPath in assetPaths) {
            val rawLower = context.assets.open(assetPath).bufferedReader().use { it.readText() }.lowercase()
            for (marker in forbiddenMarkers) {
                assertFalse(
                    "Generated asset $assetPath must not contain '$marker'",
                    rawLower.contains(marker),
                )
            }
        }
    }

    @Test
    fun `guide assets exclude Screenshots section and resolve every quickChip anchor`() = runTest {
        val repository = InAppDocsRepository(context)

        for (lang in listOf(DocLanguage.RU, DocLanguage.EN)) {
            val guide = repository.loadGuide(lang)

            assertFalse(
                "guide_${lang.code} must not include Screenshots/Скриншоты section",
                guide.sections.any { section ->
                    section.title.contains("Скриншоты", ignoreCase = true) ||
                        section.title.contains("Screenshots", ignoreCase = true) ||
                        section.id.equals("скриншоты", ignoreCase = true) ||
                        section.id.equals("screenshots", ignoreCase = true)
                },
            )

            for (chip in guide.quickChips) {
                val resolved = InAppDocsParser.findSectionByAnchor(guide, chip.anchor)
                assertNotNull(
                    "QuickChip '${chip.label}' anchor '#${chip.anchor}' must resolve in guide_${lang.code}",
                    resolved,
                )
            }
        }
    }

    @Test
    fun `searchHelp returns relevant top hits for EN HUD and RU автоматизация`() = runTest {
        val repository = InAppDocsRepository(context)

        val enHits = repository.searchHelp("HUD", DocLanguage.EN, limit = 5)
        assertTrue("Expected non-empty search hits for 'HUD'", enHits.isNotEmpty())
        assertTrue(
            "Expected top hit to reference HUD, was '${enHits.first().sectionTitle}'",
            enHits.first().sectionTitle.contains("HUD", ignoreCase = true) ||
                enHits.first().snippet.contains("HUD", ignoreCase = true),
        )

        val ruHits = repository.searchHelp("автоматизация", DocLanguage.RU, limit = 5)
        assertTrue("Expected non-empty search hits for 'автоматизация'", ruHits.isNotEmpty())
        assertTrue(
            "Expected top hit to reference автоматизация, was '${ruHits.first().sectionTitle}'",
            ruHits.first().sectionTitle.contains("автоматизац", ignoreCase = true) ||
                ruHits.first().snippet.contains("автоматизац", ignoreCase = true),
        )
    }

    @Test
    fun `guide assets include updated Lava_top donation link`() = runTest {
        val repository = InAppDocsRepository(context)
        // Ensure both assets load cleanly as GuideDoc and verify the generated guide JSONs carry the URL.
        assertTrue(repository.loadGuide(DocLanguage.RU).sections.isNotEmpty())
        assertTrue(repository.loadGuide(DocLanguage.EN).sections.isNotEmpty())

        for (assetPath in listOf("docs/guide_ru.json", "docs/guide_en.json")) {
            val raw = context.assets.open(assetPath).bufferedReader().use { it.readText() }
            assertTrue(
                "Expected $assetPath to contain https://app.lava.top/ai-handler",
                raw.contains("https://app.lava.top/ai-handler"),
            )
        }
    }
}
