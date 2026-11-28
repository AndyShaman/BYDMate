package com.bydmate.app.agent

import android.util.Log
import com.bydmate.app.data.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One-time migration off the retired z.ai connection slot: moves a saved z.ai key into the
 * custom connection slot when custom is not already fully configured, redirects primary/fallback
 * selectors accordingly, and clears the legacy z.ai key. Safe to run on every startup (and after
 * restoring an older backup, which restarts the process).
 */
@Singleton
class LlmConnectionMigration @Inject constructor(
    private val settingsRepository: SettingsRepository,
) {
    suspend fun run() {
        val zaiKey = settingsRepository.getString(SettingsRepository.KEY_ZAI_API_KEY, "")
        val primary = settingsRepository.getString(SettingsRepository.KEY_AGENT_PRIMARY_CONN, "")
        val fallback = settingsRepository.getString(SettingsRepository.KEY_AGENT_FALLBACK_CONN, "")
        if (zaiKey.isBlank() && primary != LEGACY_ZAI_ID && fallback != LEGACY_ZAI_ID) return

        val migrateIntoCustom = zaiKey.isNotBlank() && !isCustomSlotConfigured()
        val updates = buildMap {
            if (migrateIntoCustom) {
                put(SettingsRepository.KEY_CUSTOM_NAME, ZAI_LABEL)
                put(SettingsRepository.KEY_CUSTOM_BASE_URL, ZAI_BASE_URL)
                put(SettingsRepository.KEY_CUSTOM_API_KEY, zaiKey)
                put(SettingsRepository.KEY_CUSTOM_MODEL, ZAI_MODEL)
                put(SettingsRepository.KEY_CUSTOM_EXTRA_JSON, ZAI_EXTRA_JSON)
            }
            val replacement = if (migrateIntoCustom) LlmConnectionResolver.ID_CUSTOM else ""
            if (primary == LEGACY_ZAI_ID) put(SettingsRepository.KEY_AGENT_PRIMARY_CONN, replacement)
            if (fallback == LEGACY_ZAI_ID) put(SettingsRepository.KEY_AGENT_FALLBACK_CONN, replacement)
            if (zaiKey.isNotEmpty()) put(SettingsRepository.KEY_ZAI_API_KEY, "")
        }
        settingsRepository.setStrings(updates)
        val summary = when {
            migrateIntoCustom -> "migrated legacy z.ai connection into custom slot"
            zaiKey.isNotBlank() -> "cleared legacy z.ai key and selectors (custom slot already configured)"
            else -> "cleared stale legacy z.ai selectors"
        }
        Log.i(TAG, summary)
    }

    private suspend fun isCustomSlotConfigured(): Boolean {
        val url = settingsRepository.getString(SettingsRepository.KEY_CUSTOM_BASE_URL, "")
        val key = settingsRepository.getString(SettingsRepository.KEY_CUSTOM_API_KEY, "")
        val model = settingsRepository.getString(SettingsRepository.KEY_CUSTOM_MODEL, "")
        return url.isNotBlank() && key.isNotBlank() && model.isNotBlank()
    }

    companion object {
        private const val TAG = "LlmConnectionMigration"
        private const val LEGACY_ZAI_ID = "zai"
        const val ZAI_LABEL = "z.ai"
        const val ZAI_BASE_URL = "https://api.z.ai/api/paas/v4"
        const val ZAI_MODEL = "glm-4.7-flash"
        const val ZAI_EXTRA_JSON = """{"thinking":{"type":"disabled"}}"""
    }
}
