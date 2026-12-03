package com.bydmate.app.voice

import com.bydmate.app.agent.AgentOrchestrator

/**
 * Localized overlay banners and built-in refusal/error messages for the voice assistant,
 * covering every [VoiceLanguage]. Pure Kotlin, zero Android dependencies.
 */
@Suppress("TooManyFunctions") // one small formatter per overlay banner and built-in reason
object VoiceOverlayText {

    fun done(language: VoiceLanguage, transcript: String): String {
        val s = strings(language)
        val label = s.doneLabel ?: language.done
        return "${s.heard}: ${s.quote(transcript)}. $label"
    }

    fun running(language: VoiceLanguage, transcript: String): String {
        val s = strings(language)
        return "${s.heard}: ${s.quote(transcript)}. ${s.running}"
    }

    fun refused(language: VoiceLanguage, transcript: String, reason: String): String {
        val s = strings(language)
        val label = s.failedLabel ?: language.failed
        return "${s.heard}: ${s.quote(transcript)}. $label: $reason"
    }

    fun error(language: VoiceLanguage, reason: String): String {
        val label = strings(language).failedLabel ?: language.failed
        return "$label: $reason"
    }

    fun notUnderstood(language: VoiceLanguage, transcript: String): String {
        val s = strings(language)
        return "${language.notUnderstood}: ${s.quote(transcript)}"
    }

    fun notUnderstoodBlank(language: VoiceLanguage): String = language.notUnderstood

    fun internalError(language: VoiceLanguage): String = strings(language).internalError

    fun tempUnknown(language: VoiceLanguage): String = strings(language).tempUnknown

    fun noNavigator(language: VoiceLanguage): String = strings(language).noNavigator

    fun routeFailed(language: VoiceLanguage): String = strings(language).routeFailed

    fun addressNotFound(language: VoiceLanguage, name: String): String =
        strings(language).addressNotFound(name)

    fun agentNotConfigured(language: VoiceLanguage): String = strings(language).agentNotConfigured

    fun localizeKnownError(language: VoiceLanguage, raw: String): String =
        if (raw == AgentOrchestrator.NOT_CONFIGURED_TEXT) agentNotConfigured(language) else raw

    private fun strings(language: VoiceLanguage): Strings = when (language) {
        VoiceLanguage.RU -> RU
        VoiceLanguage.EN -> EN
        VoiceLanguage.ES -> ES
        VoiceLanguage.PL -> PL
        VoiceLanguage.RO -> RO
        VoiceLanguage.UK -> UK
        VoiceLanguage.KK -> KK
        VoiceLanguage.UZ -> UZ
        VoiceLanguage.AR -> AR
        VoiceLanguage.DE -> DE
        VoiceLanguage.TR -> TR
    }

    @Suppress("LongParameterList")
    private data class Strings(
        val heard: String,
        val running: String,
        val openQuote: String = "«",
        val closeQuote: String = "»",
        val doneLabel: String? = null,
        val failedLabel: String? = null,
        val internalError: String,
        val tempUnknown: String,
        val noNavigator: String,
        val routeFailed: String,
        val addressNotFound: (String) -> String,
        val agentNotConfigured: String,
    ) {
        fun quote(text: String): String = "$openQuote$text$closeQuote"
    }

    private val RU = Strings(
        heard = "Услышал",
        running = "Выполняю",
        doneLabel = "Выполнено",
        failedLabel = "Отказ",
        internalError = "внутренняя ошибка",
        tempUnknown = "Не знаю текущую температуру",
        noNavigator = "Навигатор не установлен",
        routeFailed = "Не получилось построить маршрут",
        addressNotFound = { name ->
            "Адрес «$name» не найден. Добавь Место «$name» в BYDMate или сохрани точку «$name» в навигаторе"
        },
        agentNotConfigured = AgentOrchestrator.NOT_CONFIGURED_TEXT,
    )

    private val EN = Strings(
        heard = "Heard",
        running = "Running",
        openQuote = "\"",
        closeQuote = "\"",
        internalError = "internal error",
        tempUnknown = "Current temperature is unknown",
        noNavigator = "No navigator installed",
        routeFailed = "Could not build a route",
        addressNotFound = { name ->
            "Address \"$name\" not found. Add Place \"$name\" in BYDMate or save \"$name\" in your navigator"
        },
        agentNotConfigured = "Assistant is not configured: enter a key in Settings → Assistant → Connection",
    )

    private val ES = Strings(
        heard = "Escuché",
        running = "Ejecutando",
        internalError = "error interno",
        tempUnknown = "No sé la temperatura actual",
        noNavigator = "No hay navegador instalado",
        routeFailed = "No se pudo calcular la ruta",
        addressNotFound = { name ->
            "Dirección «$name» no encontrada. Añade el Lugar «$name» en BYDMate o guarda «$name» en el navegador"
        },
        agentNotConfigured = "El asistente no está configurado: introduce la clave en Ajustes → Asistente → Conexión",
    )

    private val PL = Strings(
        heard = "Usłyszano",
        running = "Wykonuję",
        openQuote = "„",
        closeQuote = "”",
        internalError = "błąd wewnętrzny",
        tempUnknown = "Nie znam bieżącej temperatury",
        noNavigator = "Nawigacja nie jest zainstalowana",
        routeFailed = "Nie udało się wyznaczyć trasy",
        addressNotFound = { name ->
            "Nie znaleziono adresu „$name”. Dodaj Miejsce „$name” w BYDMate lub zapisz punkt „$name” w nawigacji"
        },
        agentNotConfigured = "Asystent nie jest skonfigurowany: wprowadź klucz w Ustawienia → Asystent → Połączenie",
    )

    private val RO = Strings(
        heard = "Am auzit",
        running = "Execut",
        openQuote = "„",
        closeQuote = "”",
        internalError = "eroare internă",
        tempUnknown = "Nu cunosc temperatura curentă",
        noNavigator = "Nu există aplicație de navigație instalată",
        routeFailed = "Nu s-a putut calcula traseul",
        addressNotFound = { name ->
            "Adresa „$name” nu a fost găsită. Adaugă Locul „$name” în BYDMate sau salvează punctul „$name” în navigație"
        },
        agentNotConfigured = "Asistentul nu este configurat: introdu cheia în Setări → Asistent → Conexiune",
    )

    private val UK = Strings(
        heard = "Почув",
        running = "Виконую",
        internalError = "внутрішня помилка",
        tempUnknown = "Не знаю поточну температуру",
        noNavigator = "Навігатор не встановлено",
        routeFailed = "Не вдалося побудувати маршрут",
        addressNotFound = { name ->
            "Адресу «$name» не знайдено. Додай Місце «$name» у BYDMate або збережи точку «$name» у навігаторі"
        },
        agentNotConfigured = "Помічник не налаштований: введіть ключ у Налаштування → Помічник → Підключення",
    )

    private val KK = Strings(
        heard = "Естідім",
        running = "Орындалуда",
        internalError = "ішкі қате",
        tempUnknown = "Ағымдағы температура белгісіз",
        noNavigator = "Навигатор орнатылмаған",
        routeFailed = "Бағыт құру мүмкін болмады",
        addressNotFound = { name ->
            "«$name» мекенжайы табылмады. BYDMate-ке «$name» орнын қосыңыз немесе навигаторда «$name» нүктесін сақтаңыз"
        },
        agentNotConfigured = "Көмекші бапталмаған: кілтті Баптаулар → Көмекші → Қосылу бөлімінде енгізіңіз",
    )

    private val UZ = Strings(
        heard = "Eshitdim",
        running = "Bajarilmoqda",
        openQuote = "\"",
        closeQuote = "\"",
        internalError = "ichki xato",
        tempUnknown = "Joriy harorat nomaʼlum",
        noNavigator = "Navigator oʻrnatilmagan",
        routeFailed = "Yoʻnalish tuzib boʻlmadi",
        addressNotFound = { name ->
            "\"$name\" manzili topilmadi. BYDMate ilovasida \"$name\" joyini qoʻshing yoki navigatorda \"$name\" nuqtasini saqlang"
        },
        agentNotConfigured = "Yordamchi sozlanmagan: kalitni Sozlamalar → Yordamchi → Ulanish boʻlimida kiriting",
    )

    private val AR = Strings(
        heard = "سمعت",
        running = "جارٍ التنفيذ",
        internalError = "خطأ داخلي",
        tempUnknown = "درجة الحرارة الحالية غير معروفة",
        noNavigator = "لم يتم تثبيت تطبيق ملاحة",
        routeFailed = "تعذر إنشاء المسار",
        addressNotFound = { name ->
            "لم يتم العثور على العنوان «$name». أضف المكان «$name» في BYDMate أو احفظ النقطة «$name» في تطبيق الملاحة"
        },
        agentNotConfigured = "المساعد غير مُعد: أدخل المفتاح في الإعدادات ← المساعد ← الاتصال",
    )

    private val DE = Strings(
        heard = "Gehört",
        running = "Wird ausgeführt",
        openQuote = "„",
        closeQuote = "“",
        internalError = "interner Fehler",
        tempUnknown = "Aktuelle Temperatur unbekannt",
        noNavigator = "Kein Navigationsprogramm installiert",
        routeFailed = "Route konnte nicht erstellt werden",
        addressNotFound = { name ->
            "Adresse „$name“ nicht gefunden. Füge den Ort „$name“ in BYDMate hinzu oder speichere „$name“ in der Navigation"
        },
        agentNotConfigured = "Assistent nicht eingerichtet: Schlüssel unter Einstellungen → Assistent → Verbindung eingeben",
    )

    private val TR = Strings(
        heard = "Duyuldu",
        running = "Yapılıyor",
        openQuote = "\"",
        closeQuote = "\"",
        internalError = "dahili hata",
        tempUnknown = "Mevcut sıcaklık bilinmiyor",
        noNavigator = "Navigasyon uygulaması yüklü değil",
        routeFailed = "Rota oluşturulamadı",
        addressNotFound = { name ->
            "\"$name\" adresi bulunamadı. BYDMate'te \"$name\" yerini ekleyin veya navigasyonda \"$name\" noktasını kaydedin"
        },
        agentNotConfigured = "Asistan yapılandırılmadı: anahtarı Ayarlar → Asistan → Bağlantı bölümüne girin",
    )
}
