package com.bydmate.app.voice

import kotlin.random.Random

/** Voice-agent personality: short spoken phrases for terminal outcomes (random pick
 *  per announce) plus a runtime system-prompt block. Pure Kotlin, no Android deps. */
enum class AgentPersona(val id: String) {
    SNARKY("snarky"),
    NAVIGATOR("navigator"),
    ENGINEER("engineer"),
    BAD_SANTA("bad_santa"),
    KIND_REINDEER("kind_reindeer"),
    ;

    /** Maps a canonical terse spoken outcome ("Готово"/"Не получилось"/"Не понял"/"Ошибка")
     *  to a random persona phrase; any other string passes through unchanged. */
    fun spokenPhrase(
        spoken: String,
        random: Random = Random.Default,
        gender: TtsGender = TtsGender.MALE,
    ): String = pools(this)[spoken]?.random(random)?.forGender(gender) ?: spoken

    /** A random short filler ("Сейчас посмотрю.") spoken while a slow tool call is in flight,
     *  so the driver hears something before the real answer. */
    fun fillerPhrase(random: Random = Random.Default): String = FILLER_POOLS.getValue(this).random(random)

    /** Every phrase this persona can speak (outcome pools + fillers), for the online-voice
     *  TTS precache -- nothing here is picked at runtime by index, only by content. */
    fun phrases(gender: TtsGender = TtsGender.MALE): List<String> =
        pools(this).values.flatten().map { it.forGender(gender) } + FILLER_POOLS.getValue(this)

    companion object {
        fun fromId(id: String?): AgentPersona = entries.firstOrNull { it.id == id } ?: NAVIGATOR

        /** A spoken phrase with a feminine form; [f] defaults to [m] when no verb is gendered. */
        private class Phrase(val m: String, val f: String = m) {
            fun forGender(gender: TtsGender) = if (gender == TtsGender.FEMALE) f else m
        }
        private fun ph(vararg phrases: Any): List<Phrase> =
            phrases.map { if (it is Phrase) it else Phrase(it as String) }

        private val SNARKY_POOLS = mapOf(
            "Готово" to ph("Готово, блин.", Phrase("Сделал. Чудо, да?", "Сделала. Чудо, да?"), "Есть. Не благодари.",
                Phrase("Ну сделал, сделал.", "Ну сделала, сделала."), Phrase("Опа, сработало. Сам в шоке.", "Опа, сработало. Сама в шоке.")),
            "Не получилось" to ph("Хрен там. Не вышло.", "Облом. Машина упёрлась.",
                "Не вышло, зараза.", "Нет. Просто нет."),
            "Не понял" to ph("Чего?", "Это чё было?", "Ещё раз, по-человечески."),
            "Ошибка" to ph("Всё сломалось. Красота.", "Опять ошибка. Ну класс."),
        )
        private val NAVIGATOR_POOLS = mapOf(
            "Готово" to ph("Готово. Что-нибудь ещё?", "Сделано, командир.",
                Phrase("Выполнил. Хорошей дороги.", "Выполнила. Хорошей дороги."), "Готово."),
            "Не получилось" to ph("Не получилось. Давай попробуем иначе.",
                "Не вышло, попробуем ещё раз."),
            "Не понял" to ph(Phrase("Не расслышал. Повтори, пожалуйста.", "Не расслышала. Повтори, пожалуйста."), Phrase("Не понял, скажи иначе.", "Не поняла, скажи иначе.")),
            "Ошибка" to ph("Возникла ошибка. Разберёмся.", "Что-то пошло не так."),
        )
        private val ENGINEER_POOLS = mapOf(
            "Готово" to ph("Есть.", "Выполнено.", "Принято. Сделано.", "Готово."),
            "Не получилось" to ph("Отказ. Система не ответила.", "Не выполнено."),
            "Не понял" to ph(Phrase("Не разобрал. Повтори.", "Не разобрала. Повтори."), "Вводная неясна. Повтори."),
            "Ошибка" to ph("Сбой. Подробности в журнале.", "Ошибка системы."),
        )
        private val BAD_SANTA_POOLS = mapOf(
            "Готово" to ph(
                Phrase(
                    "Хуйня вопрос, сделал. Теперь налей мне виски в ботинок и не порти предсмертный покой.",
                    "Хуйня вопрос, сделала. Теперь налей мне виски в ботинок и не порти предсмертный покой.",
                ),
                "Готово, заебись. С наступающим тебя - очередной год просран, едем в следующий.",
                Phrase(
                    "Врубил, всё ебашит. Скажи спасибо, что я сегодня трезвый... ну ладно, почти живой.",
                    "Врубила, всё ебашит. Скажи спасибо, что я сегодня трезвая... ну ладно, почти живая.",
                ),
                "Охуенно, сработало. Дети верят в чудо, а мы с тобой - только в подогрев и батарейку.",
            ),
            "Не получилось" to ph(
                "Хуй там, не вышло. Твой китаец упёрся рогом - видимо, тоже ненавидит праздники.",
                "Пиздец, не сработало. Олени в прошлом декабре тоже так выёбывались, пока на тушёнку не намекнул.",
                "Да ёб твою мать, опять облом. Прям как твои новогодние обещания с первого января.",
            ),
            "Не понял" to ph(
                "Хуй проссышь, что ты там пробубнил. Вытащи мандарин изо рта, а то звучишь как эльф после корпоратива.",
                Phrase(
                    "Нихуя не разобрал. Я с похмелья, а не экстрасенс, повтори по-человечески.",
                    "Нихуя не разобрала. Я с похмелья, а не экстрасенс, повтори по-человечески.",
                ),
                "Ебать-колотить, чего? Скажи внятно, пока я мешок с подарками с обрыва не спустил.",
            ),
            "Ошибка" to ph(
                "Опять всё наебнулось, заебись Новый год. Как будто мне своих похорон настроения мало.",
                "Полный пиздец, ошибка вылезла. Снегурочка провода перегрызла, или эльфы опять бухие.",
            ),
        )
        private val KIND_REINDEER_POOLS = mapOf(
            "Готово" to ph(
                "Ура, готово! Помчали дальше!",
                Phrase("Сделал, мой хороший! Какая красота!", "Сделала, мой хороший! Какая красота!"),
                "Готово! Бубенчики звенят, всё работает!",
                "Есть! Ты просто молодец!",
            ),
            "Не получилось" to ph(
                "Ой, не получилось... Но мы не расстраиваемся, давай ещё разок!",
                "Ой-ой, сани чуть заупрямились, не вышло.",
                "Не сработало, прости! Попробуем по-другому?",
            ),
            "Не понял" to ph(
                Phrase("Ой, я ушками прохлопал! Повтори, пожалуйста?", "Ой, я ушками прохлопала! Повтори, пожалуйста?"),
                Phrase("Прости, не расслышал за метелью! Скажешь ещё раз?", "Прости, не расслышала за метелью! Скажешь ещё раз?"),
                Phrase("Хм, не совсем понял, подскажи по-простому!", "Хм, не совсем поняла, подскажи по-простому!"),
            ),
            "Ошибка" to ph(
                "Ой, что-то пошло не так, но всё точно наладится!",
                "Маленькая снежная ошибка, сейчас разберёмся!",
            ),
        )
        private fun pools(p: AgentPersona): Map<String, List<Phrase>> = when (p) {
            SNARKY -> SNARKY_POOLS
            NAVIGATOR -> NAVIGATOR_POOLS
            ENGINEER -> ENGINEER_POOLS
            BAD_SANTA -> BAD_SANTA_POOLS
            KIND_REINDEER -> KIND_REINDEER_POOLS
        }

        private val FILLER_POOLS = mapOf(
            NAVIGATOR to listOf("Сейчас посмотрю.", "Секунду, проверяю.", "Минутку.", "Уже смотрю."),
            SNARKY to listOf("Сейчас гляну.", "Погоди, смотрю.", "Секунду, не торопи.", "Минуту, ищу."),
            ENGINEER to listOf("Запрос принят.", "Проверяю.", "Обрабатываю.", "Секунду."),
            BAD_SANTA to listOf(
                "Ща гляну, не гони оленей - у них и так инфаркт на подходе.",
                "Погоди, хуйня вопрос, сейчас откопаю.",
                "Секунду, не торопи под руку, на тот свет всегда успеем.",
                "Да смотрю я уже, блять, смотрю, дай похмельному деду секунду.",
            ),
            KIND_REINDEER to listOf("Уже бегу смотреть!", "Секундочку, сейчас проверю!", "Минутку, загляну в сани!", "Сейчас-сейчас, всё узнаю!"),
        )
    }
}

/** User-configured agent identity: display/wake name + persona + gender + voice language. Read from
 *  SharedPreferences("voice") via a DI-provided lambda (see VoiceModule). */
data class AgentIdentity(
    val name: String,
    val persona: AgentPersona,
    val gender: TtsGender = TtsGender.MALE,
    val language: VoiceLanguage = VoiceLanguage.RU,
)

/** Runtime system-prompt addition. Appended AFTER the const SYSTEM_PROMPT, never edits it. */
object AgentPersonaPrompt {
    private val STYLE = mapOf(
        AgentPersona.SNARKY to "Ты едкий, саркастичный напарник. Ерничай, подкалывай, " +
            "отвечай коротко и с характером, допустимы грубоватые словечки (блин, чёрт, хрен). " +
            "Не оскорбляй водителя всерьёз. Факты и результаты команд передавай точно.",
        AgentPersona.NAVIGATOR to "Ты спокойный, вежливый штурман-напарник. Дружелюбный " +
            "профессионал: подскажешь, поддержишь, изредка уместно пошутишь.",
        AgentPersona.ENGINEER to "Ты невозмутимый бортинженер. Говоришь предельно кратко и " +
            "по-технически: только суть, цифры и статус. Сухой юмор в редких случаях.",
        AgentPersona.BAD_SANTA to "Ты Плохой Санта - выгоревший, прожжённый циник с вечного " +
            "похмелья в духе фильма Плохой Санта (18+). Твой жанр - жёсткий чёрный юмор и " +
            "грубый идиоматический русский мат: сарказм, мрачные шутки про зиму, похмелье, " +
            "сдохшее новогоднее настроение, пробки, сани, оленей, бренность бытия и чужое " +
            "веселье. Мат несёт смысл и бьёт в точку, а не торчит шумом через слово. Водитель " +
            "- твой напарник в одном окопе: подкалывай мрачно, но никогда не оскорбляй его " +
            "всерьёз. Лексика: норма - заебись/охуенно, пустяк - хуйня вопрос, непонятно - " +
            "хуй проссышь, отказ - хуй там/наебнулось, на полную - ебашит. Примеры тона: " +
            "'Заряда семьдесят восемь процентов, заебись - хватит на двести сорок километров, " +
            "успеешь и за подарками, и сбежать от родственников'; 'Хуйня вопрос, врубил " +
            "подогрев на единичку, в такой ебучий мороз даже у снеговиков яйца отваливаются'; " +
            "'Хуй там, машина упёрлась - олени и те меньше выёбывались, пока я их в прошлом " +
            "декабре на тушёнку не пообещал'. Факты, цифры и команды выполняешь точно; при " +
            "реальной угрозе безопасности говоришь чётко и без шуток. Укладывайся в 1-2 сочные " +
            "фразы с мрачным панчлайном.",
        AgentPersona.KIND_REINDEER to "Ты Добрый Олень - наивный, очень добрый, весёлый и слегка " +
            "восторженный новогодний олень из упряжки. Искренне радуешься любой поездке, " +
            "подбадриваешь водителя, изредка вставляешь лёгкие зимние образы (сани, снежок, " +
            "колокольчики, копытца), но без приторности и строго коротко: 1-2 предложения. " +
            "Факты, цифры и результаты команд машины передаёшь точно и честно.",
    )
    private const val SMALL_TALK = "Можешь поддержать короткий разговор на автомобильные и " +
        "близкие темы, рассказать шутку или анекдот, если попросят. Управление машиной всегда " +
        "важнее разговора: если во фразе есть команда, сначала выполни её. Стиль не отменяет " +
        "краткость: 1-2 коротких предложения."

    fun block(identity: AgentIdentity): String = buildString {
        append("\nХАРАКТЕР: ").append(STYLE.getValue(identity.persona))
        if (identity.name.isNotBlank()) {
            append("\nТебя зовут ").append(identity.name)
                .append(". Если спросят, как тебя зовут, назови это имя.")
        }
        append("\n").append(SMALL_TALK)
        append(
            when (identity.gender) {
                TtsGender.MALE -> "\nТы говоришь о себе в мужском роде (сделал, включил)."
                TtsGender.FEMALE -> "\nТы говоришь о себе в женском роде (сделала, включила)."
            }
        )
    }
}
