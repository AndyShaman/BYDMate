package com.bydmate.app.voice.online

import android.util.Log
import com.bydmate.app.R
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage

/**
 * One selectable voice of an online TTS backend ([OnlineVoiceCatalog.GEMINI] or [OnlineVoiceCatalog.SEED]).
 * [labelRes] is null when [id] itself is the display name (Gemini star names).
 */
data class OnlineVoice(
    val id: String,
    val gender: TtsGender,
    val labelRes: Int?,
    val languages: Set<String> = setOf("ru"),
) {
    fun speaks(language: VoiceLanguage): Boolean = language.code in languages
}

/**
 * Catalog of user-selectable online TTS voices for Gemini and ByteDance Seed-TTS 3.0.
 * Defaults stand first in every per-gender list so the picker opens with the default on top.
 */
object OnlineVoiceCatalog {
    private const val TAG = "OnlineVoiceCatalog"
    private const val MINIMAX = "minimax"

    const val GEMINI = "gemini"
    const val SEED = "seed"
    const val SEED_MODEL = "bytedance-seed/seed-tts-3-0"

    private val ALL_LANGUAGES: Set<String> = VoiceLanguage.entries.map { it.code }.toSet()
    private val RU_ONLY: Set<String> = setOf("ru")
    private val SEED_MULTILINGUAL: Set<String> = setOf("ru", "en", "es", "pl", "ro", "uk", "ar", "de", "tr")

    /** Online sources that expose a per-gender voice list in Settings. */
    val SELECTABLE_SOURCES: List<String> = listOf(GEMINI, SEED)

    private val GEMINI_MALE: List<OnlineVoice> = listOf(
        "Charon",
        "Achird",
        "Algenib",
        "Algieba",
        "Alnilam",
        "Enceladus",
        "Fenrir",
        "Iapetus",
        "Orus",
        "Puck",
        "Rasalgethi",
        "Sadachbia",
        "Sadaltager",
        "Schedar",
        "Umbriel",
        "Zubenelgenubi",
    ).map { OnlineVoice(id = it, gender = TtsGender.MALE, labelRes = null, languages = ALL_LANGUAGES) }

    private val GEMINI_FEMALE: List<OnlineVoice> = listOf(
        "Kore",
        "Achernar",
        "Aoede",
        "Autonoe",
        "Callirrhoe",
        "Despina",
        "Erinome",
        "Gacrux",
        "Laomedeia",
        "Leda",
        "Pulcherrima",
        "Sulafat",
        "Vindemiatrix",
        "Zephyr",
    ).map { OnlineVoice(id = it, gender = TtsGender.FEMALE, labelRes = null, languages = ALL_LANGUAGES) }

    private val SEED_MALE: List<OnlineVoice> = listOf(
        seedVoice("pavel", TtsGender.MALE, R.string.tts_seed_voice_pavel, SEED_MULTILINGUAL),
        seedVoice("vlad", TtsGender.MALE, R.string.tts_seed_voice_vlad),
        seedVoice("m11", TtsGender.MALE, R.string.tts_seed_voice_m11),
        seedVoice("vadim", TtsGender.MALE, R.string.tts_seed_voice_vadim),
        seedVoice("newstamer", TtsGender.MALE, R.string.tts_seed_voice_newstamer),
        seedVoice("cstamer", TtsGender.MALE, R.string.tts_seed_voice_cstamer),
        seedVoice("audiobooktamerl", TtsGender.MALE, R.string.tts_seed_voice_audiobooktamerl),
        seedVoice("ben", TtsGender.MALE, R.string.tts_seed_voice_ben),
        seedVoice("audiobookmale602", TtsGender.MALE, R.string.tts_seed_voice_audiobookmale602),
    )

    private val SEED_FEMALE: List<OnlineVoice> = listOf(
        seedVoice("audiobookolen", TtsGender.FEMALE, R.string.tts_seed_voice_audiobookolen, SEED_MULTILINGUAL),
        seedVoice("irinae", TtsGender.FEMALE, R.string.tts_seed_voice_irinae),
        seedVoice("csirina", TtsGender.FEMALE, R.string.tts_seed_voice_csirina),
        seedVoice("liveolena", TtsGender.FEMALE, R.string.tts_seed_voice_liveolena),
        seedVoice("af07", TtsGender.FEMALE, R.string.tts_seed_voice_af07),
        seedVoice("emoserafima", TtsGender.FEMALE, R.string.tts_seed_voice_emoserafima),
        seedVoice("cs902", TtsGender.FEMALE, R.string.tts_seed_voice_cs902),
        seedVoice("natasha", TtsGender.FEMALE, R.string.tts_seed_voice_natasha),
    )

    private val GEMINI_ALL: List<OnlineVoice> = GEMINI_MALE + GEMINI_FEMALE
    private val SEED_ALL: List<OnlineVoice> = SEED_MALE + SEED_FEMALE

    private fun seedVoice(
        shortId: String,
        gender: TtsGender,
        labelRes: Int,
        languages: Set<String> = RU_ONLY,
    ): OnlineVoice {
        val genderTag = if (gender == TtsGender.FEMALE) "female" else "male"
        return OnlineVoice(
            id = "multi_${genderTag}_${shortId}_v3_uranus_bigtts",
            gender = gender,
            labelRes = labelRes,
            languages = languages,
        )
    }

    /** All voices of [source] across both genders, or empty if [source] has no selectable catalog. */
    fun voices(source: String): List<OnlineVoice> = when (source) {
        GEMINI -> GEMINI_ALL
        SEED -> SEED_ALL
        else -> emptyList()
    }

    /** Voices of [source] for [gender] with the default first, or empty for unknown sources. */
    fun voices(source: String, gender: TtsGender): List<OnlineVoice> = when (source) {
        GEMINI -> if (gender == TtsGender.FEMALE) GEMINI_FEMALE else GEMINI_MALE
        SEED -> if (gender == TtsGender.FEMALE) SEED_FEMALE else SEED_MALE
        else -> emptyList()
    }

    /** Voices of [source] for [gender] that speak [language], in catalog order. */
    fun voices(source: String, gender: TtsGender, language: VoiceLanguage): List<OnlineVoice> =
        voices(source, gender).filter { it.speaks(language) }

    /** True when the online TTS [source] has at least one voice able to speak [language]. */
    fun supports(source: String, language: VoiceLanguage): Boolean = when (source) {
        GEMINI -> true
        SEED -> SEED_ALL.any { it.speaks(language) }
        MINIMAX -> language == VoiceLanguage.RU
        else -> false
    }

    /** Default voice for [source] and [gender]. */
    fun defaultVoice(source: String, gender: TtsGender): OnlineVoice =
        voices(source, gender).firstOrNull()
            ?: throw IllegalArgumentException("Unknown online voice source: $source")

    /** Finds a voice by [id] across either gender of [source], or null if not in the catalog. */
    fun findById(source: String, id: String): OnlineVoice? =
        voices(source).firstOrNull { it.id == id }

    /**
     * Resolves a stored preference [storedId] for [source] and [gender], falling back to
     * [defaultVoice] when unset, unknown, or belonging to the other gender.
     */
    fun resolve(source: String, gender: TtsGender, storedId: String?): OnlineVoice {
        val fallback = defaultVoice(source, gender)
        if (storedId.isNullOrBlank()) return fallback
        val match = voices(source, gender).firstOrNull { it.id == storedId }
        if (match != null) return match
        Log.d(TAG, "Stored voice '$storedId' not in $source/$gender catalog; using default '${fallback.id}'")
        return fallback
    }

    /**
     * Resolves [storedId] among voices of [source]/[gender] speaking [language]; falls back to the
     * first voice speaking [language], or null when [source] has no voice for [language].
     */
    fun resolve(source: String, gender: TtsGender, storedId: String?, language: VoiceLanguage): OnlineVoice? {
        val candidates = voices(source, gender, language)
        val fallback = candidates.firstOrNull() ?: return null
        if (storedId.isNullOrBlank()) return fallback
        val match = candidates.firstOrNull { it.id == storedId }
        if (match != null) return match
        Log.d(
            TAG,
            "Stored voice '$storedId' not in $source/$gender/${language.code} catalog; using default '${fallback.id}'",
        )
        return fallback
    }

    /** SharedPreferences("voice") key holding the chosen voice id for [source] and [gender]. */
    fun prefKey(source: String, gender: TtsGender): String =
        "tts_online_voice_${source}_${if (gender == TtsGender.FEMALE) "f" else "m"}"
}
