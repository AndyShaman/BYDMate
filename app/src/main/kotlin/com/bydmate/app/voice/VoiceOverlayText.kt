package com.bydmate.app.voice

import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.LlmAgentBackend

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

    fun homeWorkPlaceName(language: VoiceLanguage, shortcut: String): String? = when (shortcut) {
        "home" -> strings(language).homePlace
        "work" -> strings(language).workPlace
        else -> null
    }

    fun agentNotConfigured(language: VoiceLanguage): String = strings(language).agentNotConfigured

    fun filler(language: VoiceLanguage, toolName: String): String {
        val s = strings(language)
        return when (toolName) {
            "web_search", "find_chargers", "where_am_i" -> s.fillerSearch
            else -> s.fillerCheck
        }
    }

    fun forgotAllDone(language: VoiceLanguage): String = agent(language).forgotAllDone

    fun confirmTitle(language: VoiceLanguage): String = agent(language).confirmTitle

    fun dangerousActionSummary(language: VoiceLanguage, key: String): String? =
        agent(language).dangerousActions[key]

    fun actionConfirmedStatus(language: VoiceLanguage): String = agent(language).confirmedStatus

    fun actionDeniedError(language: VoiceLanguage): String = agent(language).deniedError

    fun actionFailedFallback(language: VoiceLanguage): String = agent(language).failedFallback

    fun screenOffSpeedUnknown(language: VoiceLanguage): String = agent(language).screenOffSpeedUnknown

    fun screenOffMovingBlocked(language: VoiceLanguage): String = agent(language).screenOffMovingBlocked

    private val KNOWN_ERRORS: Map<String, (Strings) -> String> = mapOf(
        AgentOrchestrator.NOT_CONFIGURED_TEXT to { it.agentNotConfigured },
        AgentOrchestrator.NO_CONNECTION_TEXT to { it.noConnection },
        AgentOrchestrator.EMPTY_REPLY_TEXT to { it.emptyReply },
        AgentOrchestrator.LOOP_TEXT to { it.loopDetected },
        AgentOrchestrator.TOO_MANY_TOOL_ROUNDS_TEXT to { it.tooManyToolRounds },
        LlmAgentBackend.ERR_BAD_KEY to { it.badKey },
        LlmAgentBackend.ERR_RATE_LIMIT to { it.rateLimit },
        LlmAgentBackend.ERR_SERVER_UNAVAILABLE to { it.serverUnavailable },
        LlmAgentBackend.ERR_NO_FUNDS to { it.noFunds },
        LlmAgentBackend.ERR_MODEL_NOT_FOUND to { it.modelNotFound },
        LlmAgentBackend.ERR_BAD_REQUEST to { it.badRequest },
        LlmAgentBackend.ERR_INTERRUPTED to { it.interrupted },
    )

    fun localizeKnownError(language: VoiceLanguage, raw: String): String =
        KNOWN_ERRORS[raw]?.invoke(strings(language)) ?: raw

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
        val homePlace: String,
        val workPlace: String,
        val agentNotConfigured: String,
        val noConnection: String,
        val emptyReply: String,
        val loopDetected: String,
        val tooManyToolRounds: String,
        val badKey: String,
        val rateLimit: String,
        val serverUnavailable: String,
        val noFunds: String,
        val modelNotFound: String,
        val badRequest: String,
        val interrupted: String,
        val fillerSearch: String,
        val fillerCheck: String,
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
        homePlace = "Дом",
        workPlace = "Работа",
        agentNotConfigured = AgentOrchestrator.NOT_CONFIGURED_TEXT,
        noConnection = AgentOrchestrator.NO_CONNECTION_TEXT,
        emptyReply = AgentOrchestrator.EMPTY_REPLY_TEXT,
        loopDetected = AgentOrchestrator.LOOP_TEXT,
        tooManyToolRounds = AgentOrchestrator.TOO_MANY_TOOL_ROUNDS_TEXT,
        badKey = LlmAgentBackend.ERR_BAD_KEY,
        rateLimit = LlmAgentBackend.ERR_RATE_LIMIT,
        serverUnavailable = LlmAgentBackend.ERR_SERVER_UNAVAILABLE,
        noFunds = LlmAgentBackend.ERR_NO_FUNDS,
        modelNotFound = LlmAgentBackend.ERR_MODEL_NOT_FOUND,
        badRequest = LlmAgentBackend.ERR_BAD_REQUEST,
        interrupted = LlmAgentBackend.ERR_INTERRUPTED,
        fillerSearch = "Сейчас посмотрю.",
        fillerCheck = "Секунду, проверяю.",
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
        homePlace = "Home",
        workPlace = "Work",
        agentNotConfigured = "Assistant is not configured: enter a key in Settings → Assistant → Connection",
        noConnection = "No server connection, try a simple command",
        emptyReply = "Empty model reply",
        loopDetected = "The model got stuck in a loop, try rephrasing",
        tooManyToolRounds = "Too many tool steps",
        badKey = "Invalid connection key, check Settings",
        rateLimit = "Request limit reached, try again later",
        serverUnavailable = "Model server is unavailable, try again later",
        noFunds = "Provider account is out of credit: top up your balance or key limit",
        modelNotFound = "Provider did not find the model or it does not support tools, pick another in Settings",
        badRequest = "Provider rejected the request: check the model name in Settings or pick another",
        interrupted = "Reply was interrupted, try again",
        fillerSearch = "Let me look that up.",
        fillerCheck = "One moment, checking.",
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
        homePlace = "Casa",
        workPlace = "Trabajo",
        agentNotConfigured = "El asistente no está configurado: introduce la clave en Ajustes → Asistente → Conexión",
        noConnection = "Sin conexión con el servidor, di un comando sencillo",
        emptyReply = "Respuesta vacía del modelo",
        loopDetected = "El modelo entró en bucle, intenta reformular",
        tooManyToolRounds = "Cadena de herramientas demasiado larga",
        badKey = "La clave de conexión no es válida, revisa los ajustes",
        rateLimit = "Límite de solicitudes alcanzado, inténtalo más tarde",
        serverUnavailable = "El servidor del modelo no está disponible, inténtalo más tarde",
        noFunds = "El proveedor del modelo no tiene saldo: recarga la cuenta o el límite de la clave",
        modelNotFound = "El proveedor no encontró el modelo o no admite herramientas, elige otro en ajustes",
        badRequest = "El proveedor rechazó la solicitud: revisa el nombre del modelo en ajustes o elige otro",
        interrupted = "La respuesta se interrumpió, inténtalo de nuevo",
        fillerSearch = "Un momento, lo busco.",
        fillerCheck = "Un segundo, compruebo.",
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
        homePlace = "Dom",
        workPlace = "Praca",
        agentNotConfigured = "Asystent nie jest skonfigurowany: wprowadź klucz w Ustawienia → Asystent → Połączenie",
        noConnection = "Brak połączenia z serwerem, powiedz prostą komendę",
        emptyReply = "Pusta odpowiedź modelu",
        loopDetected = "Model zapętlił się, spróbuj powiedzieć inaczej",
        tooManyToolRounds = "Zbyt długi łańcuch narzędzi",
        badKey = "Nieprawidłowy klucz połączenia, sprawdź ustawienia",
        rateLimit = "Wyczerpano limit zapytań, spróbuj później",
        serverUnavailable = "Serwer modelu jest niedostępny, spróbuj później",
        noFunds = "Brak środków u dostawcy modelu: doładuj saldo lub limit klucza",
        modelNotFound = "Dostawca nie znalazł modelu lub nie obsługuje on narzędzi, wybierz inny w ustawieniach",
        badRequest = "Dostawca odrzucił żądanie: sprawdź nazwę modelu w ustawieniach lub wybierz inny",
        interrupted = "Odpowiedź została przerwana, spróbuj jeszcze raz",
        fillerSearch = "Chwileczkę, sprawdzam.",
        fillerCheck = "Sekundę, już patrzę.",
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
        homePlace = "Acasă",
        workPlace = "Serviciu",
        agentNotConfigured = "Asistentul nu este configurat: introdu cheia în Setări → Asistent → Conexiune",
        noConnection = "Fără conexiune la server, spune o comandă simplă",
        emptyReply = "Răspuns gol de la model",
        loopDetected = "Modelul a intrat în buclă, încearcă să reformulezi",
        tooManyToolRounds = "Lanț de instrumente prea lung",
        badKey = "Cheia de conectare nu este validă, verifică setările",
        rateLimit = "Limita de cereri a fost atinsă, încearcă mai târziu",
        serverUnavailable = "Serverul modelului nu este disponibil, încearcă mai târziu",
        noFunds = "Furnizorul modelului nu mai are fonduri: alimentează soldul sau limita cheii",
        modelNotFound = "Furnizorul nu a găsit modelul sau acesta nu suportă instrumente, alege altul în setări",
        badRequest = "Furnizorul a respins cererea: verifică numele modelului în setări sau alege altul",
        interrupted = "Răspunsul s-a întrerupt, încearcă din nou",
        fillerSearch = "Un moment, caut acum.",
        fillerCheck = "O secundă, verific.",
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
        homePlace = "Дім",
        workPlace = "Робота",
        agentNotConfigured = "Помічник не налаштований: введіть ключ у Налаштування → Помічник → Підключення",
        noConnection = "Немає зв'язку з сервером, скажи просту команду",
        emptyReply = "Порожня відповідь моделі",
        loopDetected = "Модель зациклилась, спробуй переформулювати",
        tooManyToolRounds = "Занадто довгий ланцюжок інструментів",
        badKey = "Ключ підключення не підходить, перевір налаштування",
        rateLimit = "Ліміт запитів вичерпано, спробуй пізніше",
        serverUnavailable = "Сервер моделі недоступний, спробуй пізніше",
        noFunds = "У провайдера моделі закінчилися кошти: поповни баланс або ліміт ключа",
        modelNotFound = "Провайдер не знайшов модель або вона не працює з інструментами, вибери іншу в налаштуваннях",
        badRequest = "Провайдер відхилив запит: перевір назву моделі в налаштуваннях або вибери іншу",
        interrupted = "Відповідь обірвалася, спробуй ще раз",
        fillerSearch = "Зараз подивлюсь.",
        fillerCheck = "Секунду, перевіряю.",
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
        homePlace = "Үй",
        workPlace = "Жұмыс",
        agentNotConfigured = "Көмекші бапталмаған: кілтті Баптаулар → Көмекші → Қосылу бөлімінде енгізіңіз",
        noConnection = "Сервермен байланыс жоқ, қарапайым пәрмен айтыңыз",
        emptyReply = "Модель жауабы бос",
        loopDetected = "Модель қайталанып қалды, басқаша айтып көріңіз",
        tooManyToolRounds = "Құралдар тізбегі тым ұзын",
        badKey = "Қосылу кілті жарамайды, баптауларды тексеріңіз",
        rateLimit = "Сұраулар шегі таусылды, кейінірек қайталап көріңіз",
        serverUnavailable = "Модель сервері қолжетімсіз, кейінірек қайталап көріңіз",
        noFunds = "Модель провайдерінде қаражат таусылды: теңгерімді немесе кілт шегін толтырыңыз",
        modelNotFound = "Провайдер модельді таппады немесе ол құралдармен жұмыс істемейді, баптауларда басқасын таңдаңыз",
        badRequest = "Провайдер сұрауды қабылдамады: баптаулардағы модель атауын тексеріңіз немесе басқасын таңдаңыз",
        interrupted = "Жауап үзіліп қалды, тағы бір рет көріңіз",
        fillerSearch = "Қазір қараймын.",
        fillerCheck = "Бір секунд, тексеремін.",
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
        homePlace = "Uy",
        workPlace = "Ish",
        agentNotConfigured = "Yordamchi sozlanmagan: kalitni Sozlamalar → Yordamchi → Ulanish boʻlimida kiriting",
        noConnection = "Server bilan aloqa yoʻq, oddiy buyruq ayting",
        emptyReply = "Modeldan boʻsh javob",
        loopDetected = "Model takrorlanib qoldi, boshqacha ayting",
        tooManyToolRounds = "Asboblar zanjiri juda uzun",
        badKey = "Ulanish kaliti notoʻgʻri, sozlamalarni tekshiring",
        rateLimit = "Soʻrovlar limiti tugadi, keyinroq urinib koʻring",
        serverUnavailable = "Model serveri mavjud emas, keyinroq urinib koʻring",
        noFunds = "Model provayderida mablagʻ tugadi: balansni yoki kalit limitini toʻldiring",
        modelNotFound = "Provayder modelni topmadi yoki u asboblarni qoʻllab-quvvatlamaydi, sozlamalarda boshqasini tanlang",
        badRequest = "Provayder soʻrovni rad etdi: sozlamalarda model nomini tekshiring yoki boshqasini tanlang",
        interrupted = "Javob uzilib qoldi, yana urinib koʻring",
        fillerSearch = "Hozir qarab chiqaman.",
        fillerCheck = "Bir soniya, tekshiraman.",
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
        homePlace = "البيت",
        workPlace = "العمل",
        agentNotConfigured = "المساعد غير مُعد: أدخل المفتاح في الإعدادات ← المساعد ← الاتصال",
        noConnection = "لا يوجد اتصال بالخادم، قل أمراً بسيطاً",
        emptyReply = "رد فارغ من النموذج",
        loopDetected = "دخل النموذج في حلقة متكررة، حاول إعادة الصياغة",
        tooManyToolRounds = "سلسلة الأدوات طويلة جداً",
        badKey = "مفتاح الاتصال غير صالح، تحقق من الإعدادات",
        rateLimit = "تم استنفاد حد الطلبات، حاول لاحقاً",
        serverUnavailable = "خادم النموذج غير متاح، حاول لاحقاً",
        noFunds = "نفد الرصيد لدى مزود النموذج: اشحن الرصيد أو عدّل حد المفتاح",
        modelNotFound = "لم يعثر المزود على النموذج أو أنه لا يدعم الأدوات، اختر نموذجاً آخر من الإعدادات",
        badRequest = "رفض المزود الطلب: تحقق من اسم النموذج في الإعدادات أو اختر نموذجاً آخر",
        interrupted = "انقطع الرد، حاول مرة أخرى",
        fillerSearch = "لحظة واحدة، أبحث الآن.",
        fillerCheck = "ثانية، أتحقق الآن.",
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
        homePlace = "Zuhause",
        workPlace = "Arbeit",
        agentNotConfigured = "Assistent nicht eingerichtet: Schlüssel unter Einstellungen → Assistent → Verbindung eingeben",
        noConnection = "Keine Serververbindung, sag einen einfachen Befehl",
        emptyReply = "Leere Antwort vom Modell",
        loopDetected = "Das Modell hängt in einer Schleife, bitte anders formulieren",
        tooManyToolRounds = "Zu viele Werkzeugschritte",
        badKey = "Verbindungsschlüssel ungültig, prüfe die Einstellungen",
        rateLimit = "Anfragelimit erreicht, versuch es später nochmal",
        serverUnavailable = "Modellserver nicht erreichbar, versuch es später nochmal",
        noFunds = "Guthaben beim Modellanbieter aufgebraucht: lade das Konto oder das Schlüssellimit auf",
        modelNotFound = "Anbieter findet das Modell nicht oder es unterstützt keine Werkzeuge, wähle ein anderes in den Einstellungen",
        badRequest = "Anbieter hat die Anfrage abgelehnt: prüfe den Modellnamen in den Einstellungen oder wähle ein anderes",
        interrupted = "Antwort wurde unterbrochen, versuch es nochmal",
        fillerSearch = "Einen Moment, ich schaue nach.",
        fillerCheck = "Sekunde, ich prüfe das.",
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
        homePlace = "Ev",
        workPlace = "İş",
        agentNotConfigured = "Asistan yapılandırılmadı: anahtarı Ayarlar → Asistan → Bağlantı bölümüne girin",
        noConnection = "Sunucu bağlantısı yok, basit bir komut söyleyin",
        emptyReply = "Modelden boş yanıt",
        loopDetected = "Model döngüye girdi, farklı ifade etmeyi deneyin",
        tooManyToolRounds = "Araç zinciri çok uzun",
        badKey = "Bağlantı anahtarı geçersiz, ayarları kontrol edin",
        rateLimit = "İstek limiti doldu, daha sonra tekrar deneyin",
        serverUnavailable = "Model sunucusu kullanılamıyor, daha sonra tekrar deneyin",
        noFunds = "Model sağlayıcısında bakiye bitti: bakiyeyi veya anahtar limitini yenileyin",
        modelNotFound = "Sağlayıcı modeli bulamadı veya araçları desteklemiyor, ayarlardan başka bir model seçin",
        badRequest = "Sağlayıcı isteği reddetti: ayarlardan model adını kontrol edin veya başka bir model seçin",
        interrupted = "Yanıt kesildi, tekrar deneyin",
        fillerSearch = "Bir saniye, bakıyorum.",
        fillerCheck = "Hemen kontrol ediyorum.",
    )

    @Suppress("LongParameterList")
    private data class AgentPack(
        val forgotAllDone: String,
        val confirmTitle: String,
        val confirmedStatus: String,
        val deniedError: String,
        val failedFallback: String,
        val screenOffSpeedUnknown: String,
        val screenOffMovingBlocked: String,
        val dangerousActions: Map<String, String>,
    )

    private fun agent(language: VoiceLanguage): AgentPack = AGENT_TEXT.getValue(language)

    private val AGENT_TEXT: Map<VoiceLanguage, AgentPack> = mapOf(
        VoiceLanguage.RU to AgentPack(
            forgotAllDone = "Хорошо, я всё забыл.", confirmTitle = "Голосовой агент",
            confirmedStatus = "ожидает подтверждения на экране",
            deniedError = "нужно подтверждение на экране, но нет разрешения на оверлей",
            failedFallback = "не выполнено",
            screenOffSpeedUnknown = "скорость неизвестна, экран не выключаю",
            screenOffMovingBlocked = "нельзя выключить экран в движении",
            dangerousActions = mapOf(
                "front_trunk_open" to "Открыть передний багажник", "rear_trunk_open" to "Открыть багажник",
                "doors_unlock" to "Разблокировать двери", "sentry_off" to "Выключить охрану", "call" to "Позвонить",
                "toggle_locks" to "Переключить замки дверей", "toggle_trunk" to "Переключить багажник",
                "toggle_front_trunk" to "Переключить передний багажник", "toggle_sentry" to "Переключить режим охраны",
            ),
        ),
        VoiceLanguage.EN to AgentPack(
            forgotAllDone = "Done, I've cleared everything I remembered.", confirmTitle = "Voice assistant",
            confirmedStatus = "awaiting confirmation on screen",
            deniedError = "screen confirmation is required, but overlay permission is not granted",
            failedFallback = "action failed",
            screenOffSpeedUnknown = "speed is unknown, cannot turn off the screen",
            screenOffMovingBlocked = "cannot turn off the screen while moving",
            dangerousActions = mapOf(
                "front_trunk_open" to "Open front trunk", "rear_trunk_open" to "Open rear trunk",
                "doors_unlock" to "Unlock doors", "sentry_off" to "Turn off sentry mode", "call" to "Place a call",
                "toggle_locks" to "Toggle door locks", "toggle_trunk" to "Toggle rear trunk",
                "toggle_front_trunk" to "Toggle front trunk", "toggle_sentry" to "Toggle sentry mode",
            ),
        ),
        VoiceLanguage.ES to AgentPack(
            forgotAllDone = "Listo, borré todo lo que recordaba.", confirmTitle = "Asistente de voz",
            confirmedStatus = "esperando confirmación en pantalla",
            deniedError = "se requiere confirmación en pantalla, pero falta el permiso de superposición",
            failedFallback = "no se pudo completar",
            screenOffSpeedUnknown = "velocidad desconocida, no puedo apagar la pantalla",
            screenOffMovingBlocked = "no se puede apagar la pantalla en movimiento",
            dangerousActions = mapOf(
                "front_trunk_open" to "Abrir el maletero delantero", "rear_trunk_open" to "Abrir el maletero",
                "doors_unlock" to "Desbloquear las puertas", "sentry_off" to "Desactivar el modo centinela",
                "call" to "Realizar una llamada", "toggle_locks" to "Alternar bloqueos de puertas",
                "toggle_trunk" to "Alternar maletero", "toggle_front_trunk" to "Alternar maletero delantero",
                "toggle_sentry" to "Alternar modo centinela",
            ),
        ),
        VoiceLanguage.PL to AgentPack(
            forgotAllDone = "Gotowe, usunąłem wszystko, co pamiętałem.", confirmTitle = "Asystent głosowy",
            confirmedStatus = "oczekuje na potwierdzenie na ekranie",
            deniedError = "wymagane jest potwierdzenie na ekranie, ale brak uprawnienia nakładki",
            failedFallback = "nie udało się wykonać",
            screenOffSpeedUnknown = "prędkość nieznana, nie wyłączam ekranu",
            screenOffMovingBlocked = "nie można wyłączyć ekranu podczas jazdy",
            dangerousActions = mapOf(
                "front_trunk_open" to "Otwórz przedni bagażnik", "rear_trunk_open" to "Otwórz bagażnik",
                "doors_unlock" to "Odblokuj drzwi", "sentry_off" to "Wyłącz tryb wartownika",
                "call" to "Wykonaj połączenie", "toggle_locks" to "Przełącz zamki drzwi",
                "toggle_trunk" to "Przełącz bagażnik", "toggle_front_trunk" to "Przełącz przedni bagażnik",
                "toggle_sentry" to "Przełącz tryb wartownika",
            ),
        ),
        VoiceLanguage.RO to AgentPack(
            forgotAllDone = "Gata, am șters tot ce reținusem.", confirmTitle = "Asistent vocal",
            confirmedStatus = "așteaptă confirmarea pe ecran",
            deniedError = "este necesară confirmarea pe ecran, dar lipsește permisiunea de suprapunere",
            failedFallback = "acțiunea a eșuat",
            screenOffSpeedUnknown = "viteza este necunoscută, nu opresc ecranul",
            screenOffMovingBlocked = "nu se poate opri ecranul în mers",
            dangerousActions = mapOf(
                "front_trunk_open" to "Deschide portbagajul față", "rear_trunk_open" to "Deschide portbagajul",
                "doors_unlock" to "Deblochează ușile", "sentry_off" to "Oprește modul santinelă",
                "call" to "Inițiază apel", "toggle_locks" to "Comută încuietorile ușilor",
                "toggle_trunk" to "Comută portbagajul", "toggle_front_trunk" to "Comută portbagajul față",
                "toggle_sentry" to "Comută modul santinelă",
            ),
        ),
        VoiceLanguage.UK to AgentPack(
            forgotAllDone = "Добре, я все забув.", confirmTitle = "Голосовий помічник",
            confirmedStatus = "очікує підтвердження на екрані",
            deniedError = "потрібне підтвердження на екрані, але немає дозволу на оверлей",
            failedFallback = "не виконано",
            screenOffSpeedUnknown = "швидкість невідома, екран не вимикаю",
            screenOffMovingBlocked = "не можна вимикати екран під час руху",
            dangerousActions = mapOf(
                "front_trunk_open" to "Відкрити передній багажник", "rear_trunk_open" to "Відкрити багажник",
                "doors_unlock" to "Розблокувати двері", "sentry_off" to "Вимкнути охорону", "call" to "Подзвонити",
                "toggle_locks" to "Перемкнути замки дверей", "toggle_trunk" to "Перемкнути багажник",
                "toggle_front_trunk" to "Перемкнути передній багажник", "toggle_sentry" to "Перемкнути режим охорони",
            ),
        ),
        VoiceLanguage.KK to AgentPack(
            forgotAllDone = "Жақсы, есімдегінің бәрін өшірдім.", confirmTitle = "Дауыстық көмекші",
            confirmedStatus = "экранда растауды күтуде",
            deniedError = "экранда растау қажет, бірақ үстіңгі қабат рұқсаты жоқ",
            failedFallback = "орындалмады",
            screenOffSpeedUnknown = "жылдамдық белгісіз, экранды өшірмеймін",
            screenOffMovingBlocked = "қозғалыс кезінде экранды өшіруге болмайды",
            dangerousActions = mapOf(
                "front_trunk_open" to "Алдыңғы жүксалғышты ашу", "rear_trunk_open" to "Жүксалғышты ашу",
                "doors_unlock" to "Есіктерді ашу", "sentry_off" to "Күзет режимін өшіру", "call" to "Қоңырау шалу",
                "toggle_locks" to "Есік құлыптарын ауыстыру", "toggle_trunk" to "Жүксалғышты ауыстыру",
                "toggle_front_trunk" to "Алдыңғы жүксалғышты ауыстыру", "toggle_sentry" to "Күзет режимін ауыстыру",
            ),
        ),
        VoiceLanguage.UZ to AgentPack(
            forgotAllDone = "Tayyor, eslab qolgan hamma narsani oʻchirdim.", confirmTitle = "Ovozli yordamchi",
            confirmedStatus = "ekranda tasdiqlash kutilmoqda",
            deniedError = "ekranda tasdiqlash kerak, lekin ustki oyna ruxsati berilmagan",
            failedFallback = "bajarilmadi",
            screenOffSpeedUnknown = "tezlik nomaʼlum, ekranni oʻchirmayman",
            screenOffMovingBlocked = "harakat paytida ekranni oʻchirib boʻlmaydi",
            dangerousActions = mapOf(
                "front_trunk_open" to "Old yukxonani ochish", "rear_trunk_open" to "Yukxonani ochish",
                "doors_unlock" to "Eshiklarni qulfdan chiqarish", "sentry_off" to "Qoʻriqlash rejimini oʻchirish",
                "call" to "Qoʻngʻiroq qilish", "toggle_locks" to "Eshik qulflarini almashtirish",
                "toggle_trunk" to "Yukxonani almashtirish", "toggle_front_trunk" to "Old yukxonani almashtirish",
                "toggle_sentry" to "Qoʻriqlash rejimini almashtirish",
            ),
        ),
        VoiceLanguage.AR to AgentPack(
            forgotAllDone = "تم، مسحت كل ما كنت أتذكره.", confirmTitle = "المساعد الصوتي",
            confirmedStatus = "بانتظار التأكيد على الشاشة",
            deniedError = "يلزم التأكيد على الشاشة، لكن إذن العرض فوق التطبيقات غير ممنوح",
            failedFallback = "تعذر التنفيذ",
            screenOffSpeedUnknown = "السرعة غير معروفة، لن أطفئ الشاشة",
            screenOffMovingBlocked = "لا يمكن إطفاء الشاشة أثناء القيادة",
            dangerousActions = mapOf(
                "front_trunk_open" to "فتح الصندوق الأمامي", "rear_trunk_open" to "فتح الصندوق الخلفي",
                "doors_unlock" to "فتح أقفال الأبواب", "sentry_off" to "إيقاف وضع الحراسة", "call" to "إجراء مكالمة",
                "toggle_locks" to "تبديل أقفال الأبواب", "toggle_trunk" to "تبديل الصندوق الخلفي",
                "toggle_front_trunk" to "تبديل الصندوق الأمامي", "toggle_sentry" to "تبديل وضع الحراسة",
            ),
        ),
        VoiceLanguage.DE to AgentPack(
            forgotAllDone = "Erledigt, ich habe alles vergessen.", confirmTitle = "Sprachassistent",
            confirmedStatus = "wartet auf Bestätigung am Bildschirm",
            deniedError = "Bestätigung am Bildschirm erforderlich, aber Overlay-Berechtigung fehlt",
            failedFallback = "nicht ausgeführt",
            screenOffSpeedUnknown = "Geschwindigkeit unbekannt, Bildschirm bleibt an",
            screenOffMovingBlocked = "Bildschirm kann während der Fahrt nicht ausgeschaltet werden",
            dangerousActions = mapOf(
                "front_trunk_open" to "Vorderen Kofferraum öffnen", "rear_trunk_open" to "Kofferraum öffnen",
                "doors_unlock" to "Türen entriegeln", "sentry_off" to "Wächtermodus ausschalten",
                "call" to "Anruf starten", "toggle_locks" to "Türverriegelung umschalten",
                "toggle_trunk" to "Kofferraum umschalten", "toggle_front_trunk" to "Vorderen Kofferraum umschalten",
                "toggle_sentry" to "Wächtermodus umschalten",
            ),
        ),
        VoiceLanguage.TR to AgentPack(
            forgotAllDone = "Tamam, hatırladığım her şeyi sildim.", confirmTitle = "Sesli asistan",
            confirmedStatus = "ekranda onay bekleniyor",
            deniedError = "ekranda onay gerekiyor ancak üst pencere izni verilmemiş",
            failedFallback = "gerçekleştirilemedi",
            screenOffSpeedUnknown = "hız bilinmiyor, ekranı kapatmıyorum",
            screenOffMovingBlocked = "hareket halindeyken ekran kapatılamaz",
            dangerousActions = mapOf(
                "front_trunk_open" to "Ön bagajı aç", "rear_trunk_open" to "Bagajı aç",
                "doors_unlock" to "Kapı kilitlerini aç", "sentry_off" to "Nöbetçi modunu kapat",
                "call" to "Arama yap", "toggle_locks" to "Kapı kilitlerini değiştir",
                "toggle_trunk" to "Bagajı değiştir", "toggle_front_trunk" to "Ön bagajı değiştir",
                "toggle_sentry" to "Nöbetçi modunu değiştir",
            ),
        ),
    )
}
