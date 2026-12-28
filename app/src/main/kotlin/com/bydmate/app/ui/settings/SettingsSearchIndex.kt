package com.bydmate.app.ui.settings

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudSync
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.ui.graphics.vector.ImageVector
import com.bydmate.app.R
import java.util.Locale

/** Top-level Settings sections: 7 visible sections plus hidden [SMART_HOME] (7-tap unlock). */
enum class SettingsSection(@StringRes val labelRes: Int, val icon: ImageVector) {
    STATUS(R.string.settings_section_status_title, Icons.Outlined.MonitorHeart),
    APPEARANCE(R.string.settings_section_appearance_title, Icons.Outlined.Palette),
    CAR_TARIFFS(R.string.settings_section_car_tariffs_title, Icons.Outlined.DirectionsCar),
    ASSISTANT(R.string.settings_section_assistant_title, Icons.Outlined.Mic),
    SCREENS_WIDGET(R.string.settings_section_screens_widget_title, Icons.Outlined.Widgets),
    DATA_SERVICES(R.string.settings_section_data_services_title, Icons.Outlined.CloudSync),
    HELP_ABOUT(R.string.settings_section_help_about_title, Icons.Outlined.Info),
    SMART_HOME(R.string.settings_smart_home_section_title, Icons.Outlined.Home),
}

/** Target location inside Settings, optionally deep-linking into a subpage. */
data class SettingsDestination(
    val section: SettingsSection,
    val subpage: String? = null,
)

/** One searchable setting entry mapped to its [SettingsDestination]. */
data class SettingsSearchEntry(
    val id: String,
    val destination: SettingsDestination,
    val titleRu: String,
    val titleEn: String,
    val keywords: List<String>,
    @StringRes val titleRes: Int? = null,
    val hybridOnly: Boolean = false,
)

/**
 * Static in-memory search index across all 7 visible Settings sections and their subpages.
 * Deliberately excludes [SettingsSection.SMART_HOME].
 */
object SettingsSearchIndex {

    const val SUBPAGE_WIDGET = "widget"
    const val SUBPAGE_CLUSTER = "cluster"
    const val SUBPAGE_HUD = "hud"
    const val SUBPAGE_BLIND_SPOT = "blind_spot"
    const val SUBPAGE_SPLIT = "split"
    const val SUBPAGE_TELEGRAM = "telegram"
    const val SUBPAGE_ABRP = "abrp"
    const val SUBPAGE_WEBHOOK = "webhook"
    const val SUBPAGE_BACKUP = "backup"
    const val SUBPAGE_CHANGELOG = "changelog"
    const val SUBPAGE_GUIDE = "guide"
    const val SUBPAGE_YEAR_IN_REVIEW = "year_in_review_2026"

    private const val SCORE_EXACT_TITLE = 100
    private const val SCORE_PREFIX_TITLE = 80
    private const val SCORE_CONTAINS_TITLE = 60
    private const val SCORE_EXACT_KEYWORD = 50
    private const val SCORE_PREFIX_KEYWORD = 40
    private const val SCORE_CONTAINS_KEYWORD = 25
    private const val SCORE_MULTI_TOKEN = 15

    val entries: List<SettingsSearchEntry> = listOf(
        // STATUS
        SettingsSearchEntry(
            id = "status_services",
            destination = SettingsDestination(SettingsSection.STATUS),
            titleRu = "Светофор сервисов",
            titleEn = "Service status",
            keywords = listOf("статус", "сервис", "автозапуск", "онлайн", "status", "autostart", "services"),
        ),
        SettingsSearchEntry(
            id = "status_hu_monitor",
            destination = SettingsDestination(SettingsSection.STATUS),
            titleRu = "Монитор головного устройства",
            titleEn = "Head-unit monitor",
            keywords = listOf(
                "монитор",
                "процессор",
                "cpu",
                "ram",
                "озу",
                "память",
                "температура",
                "процессы",
                "monitor",
                "memory",
                "temperature",
            ),
        ),
        SettingsSearchEntry(
            id = "status_adb",
            destination = SettingsDestination(SettingsSection.STATUS),
            titleRu = "Помощник команд ADB и система",
            titleEn = "ADB command helper & system",
            keywords = listOf(
                "adb",
                "адб",
                "восстановление",
                "облако",
                "wi-fi",
                "часовой пояс",
                "крутилка",
                "кнопка громкости",
                "cloud",
                "timezone",
                "notification",
            ),
        ),
        SettingsSearchEntry(
            id = "status_logs_support",
            destination = SettingsDestination(SettingsSection.STATUS),
            titleRu = "Запись логов, QR и сводка для поддержки",
            titleEn = "Log recording, QR download & support summary",
            keywords = listOf(
                "лог",
                "логи",
                "запись",
                "сводка",
                "поддержка",
                "диагностика",
                "qr",
                "fid",
                "дамп",
                "log",
                "logs",
                "diagnostics",
                "support",
            ),
        ),

        // APPEARANCE
        SettingsSearchEntry(
            id = "appearance_theme",
            destination = SettingsDestination(SettingsSection.APPEARANCE),
            titleRu = "Тема оформления (Авто / Тёмная / Светлая)",
            titleEn = "Theme (Auto / Dark / Light)",
            keywords = listOf("тема", "день", "ночь", "тёмная", "светлая", "theme", "dark", "light", "auto"),
        ),
        SettingsSearchEntry(
            id = "appearance_car_visual",
            destination = SettingsDestination(SettingsSection.APPEARANCE),
            titleRu = "Автомобиль на Главной",
            titleEn = "Car on Dashboard",
            keywords = listOf(
                "автомобиль",
                "машина",
                "модель",
                "силуэт",
                "фон",
                "фото",
                "car",
                "model",
                "silhouette",
                "background",
                "photo",
            ),
        ),
        SettingsSearchEntry(
            id = "appearance_language_font",
            destination = SettingsDestination(SettingsSection.APPEARANCE),
            titleRu = "Язык и размер шрифта",
            titleEn = "Language & font size",
            keywords = listOf("язык", "шрифт", "размер", "текст", "language", "font", "scale"),
        ),
        SettingsSearchEntry(
            id = "appearance_units_currency",
            destination = SettingsDestination(SettingsSection.APPEARANCE),
            titleRu = "Единицы измерения, валюта и карта",
            titleEn = "Units, currency & map tiles",
            keywords = listOf(
                "единицы",
                "км",
                "мили",
                "бар",
                "psi",
                "давление",
                "валюта",
                "карта",
                "osm",
                "amap",
                "units",
                "currency",
                "pressure",
                "map",
            ),
        ),

        // CAR_TARIFFS
        SettingsSearchEntry(
            id = "car_battery_connector",
            destination = SettingsDestination(SettingsSection.CAR_TARIFFS),
            titleRu = "Батарея и разъём зарядки",
            titleEn = "Battery capacity & charging connector",
            keywords = listOf("батарея", "ёмкость", "разъём", "зарядка", "battery", "capacity", "connector", "gbt", "ccs"),
        ),
        SettingsSearchEntry(
            id = "car_fuel_tank",
            destination = SettingsDestination(SettingsSection.CAR_TARIFFS),
            titleRu = "Объём бака (литры)",
            titleEn = "Fuel tank capacity (L)",
            keywords = listOf("бак", "объём бака", "литры", "бензин", "топливо", "tank", "fuel", "liters"),
            hybridOnly = true,
        ),
        SettingsSearchEntry(
            id = "car_tariffs",
            destination = SettingsDestination(SettingsSection.CAR_TARIFFS),
            titleRu = "Тарифы и периоды",
            titleEn = "Tariffs & periods",
            keywords = listOf("тариф", "тарифы", "периоды", "цена", "топливо", "потери", "tariff", "tariffs", "price", "fuel"),
        ),
        SettingsSearchEntry(
            id = "car_consumption_range",
            destination = SettingsDestination(SettingsSection.CAR_TARIFFS),
            titleRu = "Пороги расхода и расчёт запаса хода",
            titleEn = "Consumption thresholds & range calculation",
            keywords = listOf("расход", "запас хода", "пробег", "таблица", "consumption", "range"),
        ),

        // ASSISTANT
        SettingsSearchEntry(
            id = "assistant_voice",
            destination = SettingsDestination(SettingsSection.ASSISTANT),
            titleRu = "Голосовой помощник",
            titleEn = "Voice assistant",
            keywords = listOf(
                "голос",
                "помощник",
                "ассистент",
                "микрофон",
                "озвучка",
                "распознавание",
                "openrouter",
                "google",
                "модель",
                "voice",
                "assistant",
                "tts",
                "asr",
            ),
        ),

        // SCREENS_WIDGET
        SettingsSearchEntry(
            id = "screens_widget",
            destination = SettingsDestination(SettingsSection.SCREENS_WIDGET, SUBPAGE_WIDGET),
            titleRu = "Плавающий виджет",
            titleEn = "Floating widget",
            keywords = listOf(
                "виджет",
                "белый список",
                "чёрный список",
                "скрывать",
                "прозрачность",
                "масштаб",
                "тема виджета",
                "рамка",
                "youtube",
                "тап",
                "widget",
                "whitelist",
                "blacklist",
                "overlay",
                "widget theme",
                "border",
            ),
        ),
        SettingsSearchEntry(
            id = "screens_widget_fuel_unit",
            destination = SettingsDestination(SettingsSection.SCREENS_WIDGET, SUBPAGE_WIDGET),
            titleRu = "Топливо на виджете (% / литры)",
            titleEn = "Fuel on widget (% / liters)",
            keywords = listOf("виджет", "топливо", "бак", "литры", "widget", "fuel", "tank", "liters"),
            hybridOnly = true,
        ),
        SettingsSearchEntry(
            id = "screens_cluster",
            destination = SettingsDestination(SettingsSection.SCREENS_WIDGET, SUBPAGE_CLUSTER),
            titleRu = "Приборка и музыка на приборке",
            titleEn = "Instrument cluster projection & music",
            keywords = listOf(
                "приборка",
                "приборная панель",
                "навигатор",
                "музыка",
                "звёздочка",
                "cluster",
                "mirror",
                "music",
            ),
        ),
        SettingsSearchEntry(
            id = "screens_hud",
            destination = SettingsDestination(SettingsSection.SCREENS_WIDGET, SUBPAGE_HUD),
            titleRu = "Проекция на стекло (HUD)",
            titleEn = "Head-up display (HUD)",
            keywords = listOf("hud", "проекция", "стекло", "знаки", "проверка hud", "projection", "glass", "speed sign"),
        ),
        SettingsSearchEntry(
            id = "screens_blind_spot",
            destination = SettingsDestination(SettingsSection.SCREENS_WIDGET, SUBPAGE_BLIND_SPOT),
            titleRu = "Камера слепых зон",
            titleEn = "Blind-spot camera",
            keywords = listOf("слепые", "слепые зоны", "мёртвые зоны", "камера", "поворотник", "blind", "blind spot", "camera"),
        ),
        SettingsSearchEntry(
            id = "screens_split",
            destination = SettingsDestination(SettingsSection.SCREENS_WIDGET, SUBPAGE_SPLIT),
            titleRu = "Разделение экрана (сплит)",
            titleEn = "Split screen",
            keywords = listOf("сплит", "разделение", "разделение экрана", "пара приложений", "split", "freeform"),
        ),

        // DATA_SERVICES
        SettingsSearchEntry(
            id = "data_telegram",
            destination = SettingsDestination(SettingsSection.DATA_SERVICES, SUBPAGE_TELEGRAM),
            titleRu = "Telegram-бот, отчёты и логи",
            titleEn = "Telegram bot, reports & logs",
            keywords = listOf("telegram", "телеграм", "бот", "отчёт", "токен", "qr", "bot", "report"),
        ),
        SettingsSearchEntry(
            id = "data_abrp",
            destination = SettingsDestination(SettingsSection.DATA_SERVICES, SUBPAGE_ABRP),
            titleRu = "Телеметрия ABRP",
            titleEn = "ABRP telemetry",
            keywords = listOf("abrp", "телеметрия", "iternio", "токен", "telemetry", "route planner"),
        ),
        SettingsSearchEntry(
            id = "data_webhook",
            destination = SettingsDestination(SettingsSection.DATA_SERVICES, SUBPAGE_WEBHOOK),
            titleRu = "Вебхук телеметрии",
            titleEn = "Telemetry webhook",
            keywords = listOf("вебхук", "webhook", "url", "http", "секрет", "endpoint", "архив", "очередь", "archive"),
        ),
        SettingsSearchEntry(
            id = "data_backup",
            destination = SettingsDestination(SettingsSection.DATA_SERVICES, SUBPAGE_BACKUP),
            titleRu = "Резервные копии и пресеты",
            titleEn = "Backups & setup presets",
            keywords = listOf(
                "бэкап",
                "копия",
                "резервная копия",
                "восстановить",
                "пресет",
                "автосохранение",
                "backup",
                "restore",
                "preset",
            ),
        ),

        // HELP_ABOUT
        SettingsSearchEntry(
            id = "help_changelog",
            destination = SettingsDestination(SettingsSection.HELP_ABOUT, SUBPAGE_CHANGELOG),
            titleRu = "Что нового",
            titleEn = "What's new",
            keywords = listOf(
                "что нового",
                "изменения",
                "версии",
                "история",
                "changelog",
                "release notes",
                "history",
                "обновление",
            ),
        ),
        SettingsSearchEntry(
            id = "help_guide",
            destination = SettingsDestination(SettingsSection.HELP_ABOUT, SUBPAGE_GUIDE),
            titleRu = "Инструкция",
            titleEn = "User guide",
            keywords = listOf(
                "инструкция",
                "справка",
                "руководство",
                "как настроить",
                "помощь",
                "guide",
                "readme",
                "manual",
                "help",
            ),
        ),
        SettingsSearchEntry(
            id = "help_year_in_review_2026",
            destination = SettingsDestination(SettingsSection.HELP_ABOUT, SUBPAGE_YEAR_IN_REVIEW),
            titleRu = "Итоги 2026",
            titleEn = "Year in Review 2026",
            titleRes = R.string.yir_settings_title,
            keywords = listOf(
                "итоги",
                "итоги 2026",
                "2026",
                "год",
                "карточка",
                "year in review",
                "wrapped",
                "summary",
                "card",
                "podsumowanie",
                "podsumowanie 2026",
                "вынікі",
                "resumen",
                "resumo",
                "年度总结",
            ),
        ),
        SettingsSearchEntry(
            id = "help_updates",
            destination = SettingsDestination(SettingsSection.HELP_ABOUT),
            titleRu = "Обновления и версия",
            titleEn = "Updates & version",
            keywords = listOf("обновление", "обновления", "версия", "update", "updates", "version", "github"),
        ),
        SettingsSearchEntry(
            id = "help_guides_about",
            destination = SettingsDestination(SettingsSection.HELP_ABOUT),
            titleRu = "Справка, поддержка и сброс диагностики",
            titleEn = "Help, guides, support & resets",
            keywords = listOf(
                "справка",
                "инструкция",
                "помощь",
                "поддержать",
                "донат",
                "о приложении",
                "сброс",
                "help",
                "guide",
                "about",
                "donate",
                "reset",
            ),
        ),
    )

    /** Returns up to [limit] matching entries from visible sections, excluding SMART_HOME and hybrid-only items on EVs. */
    fun search(query: String, limit: Int = 12, isHybrid: Boolean = false): List<SettingsSearchEntry> {
        val normalized = query.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty() || limit <= 0) return emptyList()
        val tokens = normalized.split(Regex("\\s+")).filter { it.isNotEmpty() }

        return entries
            .asSequence()
            .filter { it.destination.section != SettingsSection.SMART_HOME && (!it.hybridOnly || isHybrid) }
            .mapNotNull { entry ->
                val score = scoreEntry(entry, normalized, tokens)
                if (score > 0) entry to score else null
            }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
            .toList()
    }

    private fun scoreEntry(entry: SettingsSearchEntry, query: String, tokens: List<String>): Int {
        val titleScore = scoreTitle(
            titleRu = entry.titleRu.lowercase(Locale.ROOT),
            titleEn = entry.titleEn.lowercase(Locale.ROOT),
            query = query,
        )
        if (titleScore > 0) return titleScore

        val keywords = entry.keywords.map { it.lowercase(Locale.ROOT) }
        val keywordScore = scoreKeywords(keywords, query)
        if (keywordScore > 0) return keywordScore

        if (tokens.size > 1 && matchesAllTokens(entry, keywords, tokens)) {
            return SCORE_MULTI_TOKEN
        }
        return 0
    }

    private fun scoreTitle(titleRu: String, titleEn: String, query: String): Int = when {
        titleRu == query || titleEn == query -> SCORE_EXACT_TITLE
        titleRu.startsWith(query) || titleEn.startsWith(query) -> SCORE_PREFIX_TITLE
        titleRu.contains(query) || titleEn.contains(query) -> SCORE_CONTAINS_TITLE
        else -> 0
    }

    private fun scoreKeywords(keywords: List<String>, query: String): Int = when {
        keywords.any { it == query } -> SCORE_EXACT_KEYWORD
        keywords.any { it.startsWith(query) } -> SCORE_PREFIX_KEYWORD
        keywords.any { it.contains(query) } -> SCORE_CONTAINS_KEYWORD
        else -> 0
    }

    private fun matchesAllTokens(
        entry: SettingsSearchEntry,
        lowerKeywords: List<String>,
        tokens: List<String>,
    ): Boolean {
        val haystack = buildString {
            append(entry.titleRu.lowercase(Locale.ROOT)).append(' ')
            append(entry.titleEn.lowercase(Locale.ROOT))
            lowerKeywords.forEach { append(' ').append(it) }
        }
        return tokens.all { haystack.contains(it) }
    }
}
