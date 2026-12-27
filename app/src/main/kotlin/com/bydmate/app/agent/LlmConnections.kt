package com.bydmate.app.agent

import com.bydmate.app.data.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/** One OpenAI-compatible LLM connection resolved from Settings. */
data class LlmConnection(
    val id: String,
    val label: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    /** Raw JSON object merged into every request body; only the custom slot fills it (#167). */
    val extraJson: String = "",
    /** User-typed extra HTTP headers ("Name: value" per line); only the custom slot fills it. */
    val extraHeaders: String = "",
)

/**
 * Resolves the three connection slots (OpenRouter / Google / custom) from the settings
 * table. A connection is "configured" when every field it needs is non-blank; Google
 * defaults to [DEFAULT_GOOGLE_MODEL] when its model is blank so only the key is required.
 */
@Singleton
class LlmConnectionResolver @Inject constructor(
    private val settingsRepository: SettingsRepository,
) {
    /** Returns the connection if fully configured, else null. */
    suspend fun get(id: String): LlmConnection? = when (id) {
        ID_OPENROUTER -> {
            val key = str(SettingsRepository.KEY_OPENROUTER_API_KEY)
            val model = str(SettingsRepository.KEY_OPENROUTER_MODEL)
            if (key.isBlank() || model.isBlank()) null
            else LlmConnection(ID_OPENROUTER, "OpenRouter", OPENROUTER_BASE_URL, key, model)
        }
        ID_GOOGLE -> {
            val key = str(SettingsRepository.KEY_GOOGLE_API_KEY)
            if (key.isBlank()) null
            else LlmConnection(
                ID_GOOGLE,
                "Google",
                GOOGLE_BASE_URL,
                key,
                str(SettingsRepository.KEY_GOOGLE_MODEL).ifBlank { DEFAULT_GOOGLE_MODEL },
            )
        }
        ID_CUSTOM -> {
            val url = str(SettingsRepository.KEY_CUSTOM_BASE_URL).trim().trimEnd('/')
            val key = str(SettingsRepository.KEY_CUSTOM_API_KEY)
            val model = str(SettingsRepository.KEY_CUSTOM_MODEL)
            if (url.isBlank() || key.isBlank() || model.isBlank()) null
            else LlmConnection(
                ID_CUSTOM,
                str(SettingsRepository.KEY_CUSTOM_NAME).ifBlank { DEFAULT_CUSTOM_LABEL },
                url, key, model,
                str(SettingsRepository.KEY_CUSTOM_EXTRA_JSON),
                str(SettingsRepository.KEY_CUSTOM_EXTRA_HEADERS),
            )
        }
        else -> null
    }

    suspend fun configured(): List<LlmConnection> =
        listOf(ID_OPENROUTER, ID_GOOGLE, ID_CUSTOM).mapNotNull { get(it) }

    /**
     * The chosen primary slot, or — when it is unset or not fully configured — the first
     * configured slot. Users who fill in only the custom connection rarely open the
     * primary selector (#172), so the agent must not report "not configured" while a
     * usable connection exists.
     */
    suspend fun primary(): LlmConnection? = get(primaryId()) ?: configured().firstOrNull()

    /** Fallback connection, or null when unset, unconfigured, or same as primary. */
    suspend fun fallback(): LlmConnection? {
        val id = str(SettingsRepository.KEY_AGENT_FALLBACK_CONN)
        if (id.isBlank() || id == primary()?.id) return null
        return get(id)
    }

    private suspend fun primaryId(): String =
        str(SettingsRepository.KEY_AGENT_PRIMARY_CONN).ifBlank { ID_OPENROUTER }

    private suspend fun str(key: String): String = settingsRepository.getString(key, "")

    companion object {
        const val ID_OPENROUTER = "openrouter"
        const val ID_GOOGLE = "google"
        const val ID_CUSTOM = "custom"
        const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"
        const val GOOGLE_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai"
        /** Default for new users only: the Lite tier, cheapest and fastest of the current line,
         *  which is what the voice path is tuned for. */
        const val DEFAULT_OPENROUTER_MODEL = "google/gemini-3.5-flash-lite"
        const val DEFAULT_GOOGLE_MODEL = "gemini-3.5-flash-lite"
        // Selector label when the user left the custom connection unnamed (agent UI is Russian-first).
        internal const val DEFAULT_CUSTOM_LABEL = "Своё"
    }
}
