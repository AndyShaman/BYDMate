package com.bydmate.app.data.docs

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Loads and caches bundled build-time JSON documentation assets (changelog + user guide)
 * strictly on [Dispatchers.IO].
 */
@Singleton
class InAppDocsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val changelogCache = ConcurrentHashMap<DocLanguage, ChangelogDoc>()
    private val guideCache = ConcurrentHashMap<DocLanguage, GuideDoc>()

    suspend fun loadChangelog(lang: DocLanguage): ChangelogDoc {
        changelogCache[lang]?.let { return it }
        return withContext(Dispatchers.IO) {
            changelogCache[lang]?.let { return@withContext it }
            try {
                val raw = readAssetText("docs/changelog_${lang.code}.json")
                val parsed = InAppDocsParser.parseChangelog(raw)
                changelogCache[lang] = parsed
                parsed
            } catch (_: IOException) {
                ChangelogDoc.empty(lang)
            } catch (_: JSONException) {
                ChangelogDoc.empty(lang)
            }
        }
    }

    suspend fun loadGuide(lang: DocLanguage): GuideDoc {
        guideCache[lang]?.let { return it }
        return withContext(Dispatchers.IO) {
            guideCache[lang]?.let { return@withContext it }
            try {
                val raw = readAssetText("docs/guide_${lang.code}.json")
                val parsed = InAppDocsParser.parseGuide(raw)
                guideCache[lang] = parsed
                parsed
            } catch (_: IOException) {
                GuideDoc.empty(lang)
            } catch (_: JSONException) {
                GuideDoc.empty(lang)
            }
        }
    }

    suspend fun searchHelp(
        query: String,
        lang: DocLanguage,
        limit: Int = 8,
    ): List<GuideSearchHit> {
        val guide = loadGuide(lang)
        return InAppDocsParser.searchGuide(guide, query, limit)
    }

    private fun readAssetText(assetPath: String): String =
        context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
}
