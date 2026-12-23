package com.bydmate.app.agent

import com.bydmate.app.data.automation.RuleConstraints
import com.bydmate.app.data.automation.WaitConditionAction
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.charging.ChargerWhere
import org.json.JSONArray
import org.json.JSONObject

internal val VEHICLE_DEVICES = listOf(
    "window", "sunroof", "sunshade", "climate", "seat", "steering", "light",
    "trunk", "locks", "drive_mode", "fridge", "spoiler", "wiper", "hud", "battery_preheat",
)

internal val AUTOMATION_TRIGGER_KINDS = listOf(
    "param", "place_enter", "place_exit", "time_of_day", "time_range",
    "service_start", "network_available", "voice", "button_press",
    "bt_connected", "bt_disconnected",
)

internal val AUTOMATION_ACTION_KINDS = listOf(
    "param", "delay", "media_volume", "notification", "call", "navigate", "url",
    "yandex_music", "sentry", "hotspot", "screen", "app_launch", "app_close", "media_key",
    "cluster_projection", "speak", "agent_query", "split_screen", "split_screen_close",
    "split_screen_toggle", "youtube", "go_home", "go_back", WaitConditionAction.KIND,
)

internal val AUTOMATION_CONSTRAINT_KINDS = RuleConstraints.ALLOWED_CONSTRAINT_KINDS.toList()

/**
 * Static tool schemas for the voice agent. Byte-identical across turns and rule edits so
 * LLM prompt caching stays warm; total serialized size stays compact (<= 15 KB).
 */
internal fun agentToolSchemas(includeAutomationTools: Boolean): JSONArray = JSONArray().apply {
    addVehicleAndStatsSchemas()
    addControlSchemas()
    addMediaAndAppSchemas()
    addNavigationSchemas()
    addInfoSchemas()
    addAutomationSchemas(includeAutomationTools)
    addPlaceAndMemorySchemas(includeAutomationTools)
}

private fun JSONArray.addVehicleAndStatsSchemas() {
    val range = JSONObject()
        .put("period", prop("string", "day/week/month", listOf("day", "week", "month")))
        .put("from", prop("string", "ГГГГ-ММ-ДД"))
        .put("to", prop("string", "ГГГГ-ММ-ДД"))
    val tripProps = JSONObject()
        .put("mode", prop("string", "summary/recent/counters/tariffs", listOf("summary", "recent", "counters", "tariffs")))
        .put("limit", prop("integer", "1..5"))
        .put("period", prop("string", "day/week/month", listOf("day", "week", "month")))
        .put("from", prop("string", "ГГГГ-ММ-ДД"))
        .put("to", prop("string", "ГГГГ-ММ-ДД"))
    put(tool("get_vehicle_state", "Состояние авто: SOC, зарядка (кВт/V/I), запас, климат, окна, двери, багажники, шины, свет, GPS, Место. age_s>60 — устарели.", JSONObject(), emptyList()))
    put(tool(
        "get_car_health",
        "Диагностика (только чтение): ТО, ошибки приборки, сохранённый DTC-скан, TPMS, изоляция/калибровка батареи, t° моторов, PM2.5.",
        JSONObject().put("section", prop("string", enum = listOf("all", "maintenance", "dtc", "tpms", "battery", "motors", "air"))),
        emptyList(),
    ))
    put(tool("query_trips", "Поездки: итог за период (summary), последние (recent), TRIP 1/2 (counters), тарифы (tariffs).", tripProps, emptyList()))
    put(tool("query_charges", "Статистика зарядок (AC/DC) за период или даты from/to.", range, emptyList()))
    put(tool(
        "add_charge",
        "Записать зарядку: soc_start+soc_end или kwh. Прочитай итог.",
        JSONObject()
            .put("type", prop("string", "AC (умолч.) / DC", listOf("AC", "DC")))
            .put("soc_start", prop("integer"))
            .put("soc_end", prop("integer"))
            .put("kwh", prop("number"))
            .put("tariff", prop("number"))
            .put("date", prop("string", "ГГГГ-ММ-ДД")),
        emptyList(),
    ))
    put(tool(
        "get_stats_summary",
        "Динамика расхода и поездок (текущий период к прошлому) + выводы локальных инсайтов.",
        JSONObject().put("period", prop("string", "week=7д, month=30д", listOf("week", "month"))),
        emptyList(),
    ))
}

private fun JSONArray.addControlSchemas() {
    put(tool(
        "vehicle_control",
        "Управление авто. Окна: open/half/vent (без %). " +
            "window(all/front/rear/driver/passenger/rear_left/rear_right, open/close/half/vent); " +
            "sunroof/sunshade(open/close/half/vent/stop/comfort); " +
            "climate(on/off/set_temp 16..33/fan 1..7, target: mirror/defrost_front/recirc/wind_*/auto/flow); " +
            "seat(driver/passenger heat/vent 0..5; rear_left/rear_right heat 0..2); steering(heat 0..5/off); " +
            "light(ambient/drl/interior/hazard/rear_logo, on/off); trunk(rear/front, open/close); locks(lock/unlock); " +
            "drive_mode(eco/normal/sport/snow/sand/mud/mountain/rock/smart); fridge(cool -6..6/heat 35..50/off); " +
            "spoiler(up/down/auto); wiper(up/park); hud/battery_preheat(on/off).",
        JSONObject()
            .put("device", prop("string", enum = VEHICLE_DEVICES))
            .put("target", prop("string", "Зона/элемент"))
            .put("action", prop("string", "Действие или режим"))
            .put("value", prop("integer", "Числовое значение")),
        listOf("device", "action"),
    ))
    put(tool(
        "headunit_control",
        "ГУ: home, back, sentry (охрана), hotspot (Wi-Fi), screen (экран), cluster_projection (приборка), set_theme (тема auto/dark/light).",
        JSONObject()
            .put("action", prop("string", enum = listOf("home", "back", "sentry", "hotspot", "screen", "cluster_projection", "set_theme")))
            .put("on", prop("boolean", "вкл/выкл"))
            .put("theme", prop("string", enum = listOf("auto", "dark", "light"))),
        listOf("action"),
    ))
    put(tool("media_volume", "Громкость: число, +N/-N, mute, unmute.", JSONObject().put("op", prop("string")), listOf("op")))
    put(tool(
        "media_control",
        "Медиаплеер: play, pause, next, previous, now_playing (что сейчас играет).",
        JSONObject().put("action", prop("string", enum = listOf("play", "pause", "next", "previous", "now_playing"))),
        listOf("action"),
    ))
}

private fun JSONArray.addMediaAndAppSchemas() {
    put(tool(
        "play_music",
        "Яндекс Музыка: без query — Моя волна; с query — трек/артист.",
        JSONObject()
            .put("query", prop("string"))
            .put("mode", prop("string", enum = listOf("play", "search"))),
        emptyList(),
    ))
    put(tool(
        "youtube",
        "YouTube: включить или найти видео.",
        JSONObject()
            .put("query", prop("string"))
            .put("mode", prop("string", enum = listOf("play", "search"))),
        listOf("query"),
    ))
    put(tool("launch_app", "Запустить приложение по названию (навигатор, карты, музыка, камера, браузер, ютуб, настройки, файлы, АБРП, телефон).", JSONObject().put("name", prop("string")), listOf("name")))
    put(tool(
        "split_screen",
        "Сплит 1/3+2/3: start (narrow_app+wide_app или пусто=посл. пара), mirror, swap, change(side+app), exit.",
        JSONObject()
            .put("action", prop("string", enum = listOf("start", "mirror", "swap", "change", "exit")))
            .put("narrow_app", prop("string"))
            .put("wide_app", prop("string"))
            .put("side", prop("string", enum = listOf("left", "right")))
            .put("app", prop("string")),
        listOf("action"),
    ))
    put(tool("end_conversation", "Закрыть помощника ТОЛЬКО по прямой просьбе («выключись», «хватит»). Ответь коротким прощанием.", JSONObject(), emptyList()))
}

private fun JSONArray.addNavigationSchemas() {
    val appProp = prop("string", "maps = Я.Карты", listOf("navigator", "maps"))
    put(tool(
        "navigate_to",
        "Маршрут (в т.ч. Дом/Работа). enough=false или charge_note — предупреди и предложи find_chargers. Без маршрута — show_on_map.",
        JSONObject()
            .put("destination", prop("string"))
            .put("lat", prop("number"))
            .put("lon", prop("number"))
            .put("go", prop("boolean", "true=поехали"))
            .put("app", appProp),
        emptyList(),
    ))
    put(tool(
        "show_on_map",
        "Карта без маршрута: mode=search (query) или mode=point (destination или lat/lon).",
        JSONObject()
            .put("mode", prop("string", enum = listOf("search", "point")))
            .put("query", prop("string"))
            .put("destination", prop("string"))
            .put("lat", prop("number"))
            .put("lon", prop("number"))
            .put("app", appProp),
        listOf("mode"),
    ))
    put(tool(
        "find_chargers",
        "Зарядки (РБ: BETA с живыми статусами, иначе OSM). where=ahead («по пути») или around; выбор — navigate_to(lat,lon).",
        JSONObject()
            .put("city", prop("string"))
            .put("radius_km", prop("integer", "1..100"))
            .put("connector", prop("string", enum = ChargeConnector.entries.map { it.label }))
            .put("where", prop("string", enum = ChargerWhere.entries.map { it.code })),
        emptyList(),
    ))
    put(tool("range_to_destination", "Хватит ли заряда до точки (примерно ×1.25). reserve_km<20% — предложи зарядку.", JSONObject().put("destination", prop("string")), listOf("destination")))
}

private fun JSONArray.addInfoSchemas() {
    put(tool("get_route_info", "Ведение Навигатора: манёвр, остаток, ETA, лимит скорости, SOC, energy_estimate.", JSONObject(), emptyList()))
    put(tool("get_weather", "Погода сейчас и 3 дня. Без city — по GPS.", JSONObject().put("city", prop("string")), emptyList()))
    put(tool(
        "where_am_i",
        "Где авто: ближайшие нас. пункты (OSM) до центра. Известны центры: насколько близко, а не в каком месте она. На \"где я\"; не ищи координаты через web_search.",
        JSONObject(), emptyList(),
    ))
    put(tool("web_search", "Поиск в интернете вне других инструментов.", JSONObject().put("query", prop("string")), listOf("query")))
    put(tool(
        "get_app_status",
        "Статус служб BYDMate и (include_hu_load=true) нагрузка ГУ (CPU/RAM/t°/топ-3). Только чтение.",
        JSONObject().put("include_hu_load", prop("boolean")),
        emptyList(),
    ))
    put(tool(
        "search_app_help",
        "Офлайн-поиск по справке и (include_changelog=true) списку изменений BYDMate.",
        JSONObject()
            .put("query", prop("string"))
            .put("include_changelog", prop("boolean")),
        listOf("query"),
    ))
    put(tool(
        "get_app_changelog",
        "Что нового в версиях BYDMate (офлайн). Без параметров — текущая/последняя версия.",
        JSONObject()
            .put("version", prop("string"))
            .put("count", prop("integer")),
        emptyList(),
    ))
}

private fun JSONArray.addAutomationSchemas(includeAutomationTools: Boolean) {
    if (includeAutomationTools) {
        put(tool("run_automation", "Запустить автоматизацию по имени.", JSONObject().put("name", prop("string", "Имя правила")), listOf("name")))
    }
    put(tool("list_automations", "Список автоматизаций с триггерами, действиями и последним запуском.", JSONObject(), emptyList()))
    if (!includeAutomationTools) return
    put(tool(
        "set_automation_enabled",
        "Включить/выключить автоматизацию по имени.",
        JSONObject().put("name", prop("string")).put("enabled", prop("boolean")),
        listOf("name", "enabled"),
    ))
    put(tool("get_automation_builder_guide", "Справочник param/operator/enum/actions/command_id для create_automation.", JSONObject(), emptyList()))
    put(tool(
        "create_automation",
        "Создать правило. Поля и команды — get_automation_builder_guide.",
        JSONObject()
            .put("name", prop("string"))
            .put("trigger", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("kind", prop("string", enum = AUTOMATION_TRIGGER_KINDS))
                    .put("param", prop("string"))
                    .put("operator", prop("string"))
                    .put("value", JSONObject().put("anyOf", JSONArray(listOf(
                        prop("string"),
                        prop("string", enum = listOf("dawn", "day", "dusk", "night")),
                    ))))
                    .put("place_name", prop("string"))
                    .put("phrase", prop("string"))
                    .put("button", prop("integer"))
                    .put("device_name", prop("string"))
                    .put("hold_seconds", prop("integer"))
                    .put("weekdays", JSONObject().put("type", "array").put("items", prop("integer"))))
                .put("required", JSONArray(listOf("kind"))))
            .put("constraints", JSONObject()
                .put("type", "array")
                .put("items", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject().put("kind", prop("string")))
                    .put("required", JSONArray(listOf("kind")))))
            .put("constraint_logic", prop("string", enum = listOf("AND", "OR")))
            .put("actions", JSONObject()
                .put("type", "array")
                .put("items", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject().put("kind", prop("string")))
                    .put("required", JSONArray(listOf("kind")))))
            .put("cooldown_seconds", prop("integer"))
            .put("play_sound", prop("boolean")),
        listOf("name", "trigger", "actions"),
    ))
}

private fun JSONArray.addPlaceAndMemorySchemas(includeAutomationTools: Boolean) {
    put(tool("list_places", "Список Мест (имя, координаты, радиус).", JSONObject(), emptyList()))
    put(tool(
        "create_place",
        "Сохранить Место (без lat/lon — текущий GPS).",
        JSONObject()
            .put("name", prop("string", "до 40 симв."))
            .put("lat", prop("number"))
            .put("lon", prop("number"))
            .put("radius_m", prop("integer", "20..500")),
        listOf("name"),
    ))
    if (!includeAutomationTools) return
    val slotEnum = DriverMemory.Slot.entries.map { it.key }
    put(tool(
        "remember_fact",
        "Запомнить факт о водителе (slot для имени/привычек, replace_id для правки).",
        JSONObject()
            .put("fact", prop("string"))
            .put("slot", prop("string", enum = slotEnum))
            .put("replace_id", prop("string", "ID, напр. f1")),
        listOf("fact"),
    ))
    put(tool(
        "forget_fact",
        "Забыть факт о водителе (id, slot, fact или all=true).",
        JSONObject()
            .put("id", prop("string"))
            .put("slot", prop("string", enum = slotEnum))
            .put("fact", prop("string"))
            .put("all", prop("boolean")),
        emptyList(),
    ))
}

private fun prop(type: String, desc: String? = null, enum: List<String>? = null): JSONObject = JSONObject().apply {
    put("type", type)
    if (enum != null) put("enum", JSONArray(enum))
    if (desc != null) put("description", desc)
}

private fun tool(
    name: String,
    description: String,
    properties: JSONObject,
    required: List<String>,
): JSONObject = JSONObject().apply {
    put("type", "function")
    put("function", JSONObject().apply {
        put("name", name)
        put("description", description)
        put("parameters", JSONObject().apply {
            put("type", "object")
            put("properties", properties)
            put("required", JSONArray(required))
        })
    })
}
