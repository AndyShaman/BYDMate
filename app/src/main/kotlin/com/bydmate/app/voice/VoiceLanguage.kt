package com.bydmate.app.voice

/**
 * Supported voice-assistant languages: display metadata, offline/Supertonic capability,
 * canned spoken outcomes, and sample phrases. Pure Kotlin, no Android deps.
 */
@Suppress("LongParameterList")
enum class VoiceLanguage(
    val code: String,
    val nativeName: String,
    val promptName: String,
    val offline: Boolean,
    val supertonicLang: String?,
    val done: String,
    val failed: String,
    val notUnderstood: String,
    val testPhrase: String,
    val previewPhrase: String,
) {
    RU(
        code = "ru",
        nativeName = "Русский",
        promptName = "Russian",
        offline = true,
        supertonicLang = "ru",
        done = "Готово",
        failed = "Не получилось",
        notUnderstood = "Не понял",
        testPhrase = "Какой заряд батареи?",
        previewPhrase = "Заряд батареи семьдесят два процента, запас хода около трёхсот десяти километров. Включаю подогрев руля.",
    ),
    EN(
        code = "en",
        nativeName = "English",
        promptName = "English",
        offline = true,
        supertonicLang = "en",
        done = "Done",
        failed = "That didn't work",
        notUnderstood = "Sorry, I didn't get that",
        testPhrase = "What is the battery charge?",
        previewPhrase = "Battery at seventy-two percent, range about three hundred ten kilometers. Turning on the steering wheel heater.",
    ),
    ES(
        code = "es",
        nativeName = "Español",
        promptName = "Spanish",
        offline = true,
        supertonicLang = "es",
        done = "Listo",
        failed = "No funcionó",
        notUnderstood = "No entendí",
        testPhrase = "¿Cuál es el nivel de batería?",
        previewPhrase = "La batería está al setenta y dos por ciento, autonomía de unos trescientos diez kilómetros. Encendiendo la calefacción del volante.",
    ),
    PL(
        code = "pl",
        nativeName = "Polski",
        promptName = "Polish",
        offline = false,
        supertonicLang = "pl",
        done = "Gotowe",
        failed = "Nie udało się",
        notUnderstood = "Nie rozumiem",
        testPhrase = "Jaki jest poziom naładowania baterii?",
        previewPhrase = "Bateria naładowana w siedemdziesięciu dwóch procentach, zasięg około trzystu dziesięciu kilometrów. Włączam podgrzewanie kierownicy.",
    ),
    RO(
        code = "ro",
        nativeName = "Română",
        promptName = "Romanian",
        offline = false,
        supertonicLang = "ro",
        done = "Gata",
        failed = "Nu a mers",
        notUnderstood = "Nu am înțeles",
        testPhrase = "Cât este nivelul bateriei?",
        previewPhrase = "Bateria este la 72 la sută, autonomie de aproximativ trei sute zece kilometri. Pornesc încălzirea volanului.",
    ),
    UK(
        code = "uk",
        nativeName = "Українська",
        promptName = "Ukrainian",
        offline = false,
        supertonicLang = "uk",
        done = "Готово",
        failed = "Не вдалося",
        notUnderstood = "Не розумію",
        testPhrase = "Який заряд батареї?",
        previewPhrase = "Заряд батареї сімдесят два відсотки, запас ходу близько трьохсот десяти кілометрів. Вмикаю підігрів керма.",
    ),
    KK(
        code = "kk",
        nativeName = "Қазақша",
        promptName = "Kazakh",
        offline = false,
        supertonicLang = null,
        done = "Дайын",
        failed = "Болмады",
        notUnderstood = "Түсінбедім",
        testPhrase = "Батарея заряды қанша?",
        previewPhrase = "Батарея заряды жетпіс екі пайыз, жүріс қоры шамамен үш жүз он шақырым. Рульді жылытуды қосамын.",
    ),
    UZ(
        code = "uz",
        nativeName = "Oʻzbekcha",
        promptName = "Uzbek",
        offline = false,
        supertonicLang = null,
        done = "Tayyor",
        failed = "Boʻlmadi",
        notUnderstood = "Tushunmadim",
        testPhrase = "Batareya quvvati qancha?",
        previewPhrase = "Batareya quvvati yetmish ikki foiz, yurish zaxirasi taxminan uch yuz oʻn kilometr. Rulni isitishni yoqyapman.",
    ),
    AR(
        code = "ar",
        nativeName = "العربية",
        promptName = "Arabic",
        offline = false,
        supertonicLang = "ar",
        done = "تم",
        failed = "لم ينجح ذلك",
        notUnderstood = "لم أفهم",
        testPhrase = "كم نسبة شحن البطارية؟",
        previewPhrase = "شحن البطارية اثنان وسبعون بالمئة، والمدى حوالي ثلاثمئة وعشرة كيلومترات. أشغّل تدفئة المقود.",
    ),
    DE(
        code = "de",
        nativeName = "Deutsch",
        promptName = "German",
        offline = false,
        supertonicLang = "de",
        done = "Erledigt",
        failed = "Das hat nicht geklappt",
        notUnderstood = "Das habe ich nicht verstanden",
        testPhrase = "Wie voll ist die Batterie?",
        previewPhrase = "Akku bei zweiundsiebzig Prozent, Reichweite etwa dreihundertzehn Kilometer. Ich schalte die Lenkradheizung ein.",
    ),
    TR(
        code = "tr",
        nativeName = "Türkçe",
        promptName = "Turkish",
        offline = false,
        supertonicLang = "tr",
        done = "Tamam",
        failed = "Olmadı",
        notUnderstood = "Anlamadım",
        testPhrase = "Batarya şarjı yüzde kaç?",
        previewPhrase = "Batarya yüzde yetmiş iki, menzil yaklaşık üç yüz on kilometre. Direksiyon ısıtmasını açıyorum.",
    );

    /** Maps a canonical Russian outcome key to this language's spoken phrase, or null for free text. */
    fun outcome(key: String): String? = when (key) {
        "Готово", "Выполняю" -> done
        "Не получилось", "Ошибка" -> failed
        "Не понял" -> notUnderstood
        else -> null
    }

    /** Phrases to precache for online TTS: persona pools for Russian, or this language's outcomes. */
    fun outcomePhrases(persona: AgentPersona, gender: TtsGender = TtsGender.MALE): List<String> =
        if (this == RU) persona.phrases(gender) else listOf(done, failed, notUnderstood)

    companion object {
        const val PREF_KEY = "voice_language"

        fun fromCode(code: String?): VoiceLanguage =
            entries.firstOrNull { it.code == code } ?: RU
    }
}
