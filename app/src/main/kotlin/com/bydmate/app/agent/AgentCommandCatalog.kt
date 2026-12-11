package com.bydmate.app.agent

import java.util.Locale

/**
 * Readable command-id catalog for the vehicle_control agent tool. The LLM only
 * ever sees these ids and their Russian descriptions (in the tool schema and
 * in error messages); the internal Chinese protocol strings dispatched to
 * ActionDispatcher never reach the model or the user. Ids are hand-written and
 * stable (not generated from VoiceCatalog at runtime) so the tool contract
 * does not shift if VoiceCatalog changes; coverage against VoiceCatalog is
 * enforced by AgentCommandCatalogTest.
 */
object AgentCommandCatalog {
    data class Cmd(
        val id: String,
        val ru: String,
        val chinese: (Int?) -> String,
        val value: IntRange? = null,
    )

    val ALL: List<Cmd> = listOf(
        // Windows — composites
        Cmd("windows_open_all", "открыть все окна", { "车窗全开" }),
        Cmd("windows_close_all", "закрыть все окна", { "车窗关闭" }),
        Cmd("windows_vent_all", "все окна на проветривание", { "车窗通风" }),
        Cmd("windows_half_all", "все окна наполовину", { "车窗半开" }),
        Cmd("windows_open_front", "открыть передние окна", { "前排车窗全开" }),
        Cmd("windows_close_front", "закрыть передние окна", { "前排车窗关闭" }),
        Cmd("windows_open_rear", "открыть задние окна", { "后排车窗全开" }),
        Cmd("windows_close_rear", "закрыть задние окна", { "后排车窗关闭" }),
        Cmd("windows_half_front", "передние окна наполовину", { "前排车窗半开" }),
        Cmd("windows_vent_front", "передние окна на проветривание", { "前排车窗通风" }),
        Cmd("windows_half_rear", "задние окна наполовину", { "后排车窗半开" }),
        Cmd("windows_vent_rear", "задние окна на проветривание", { "后排车窗通风" }),
        // Windows — individual (open=100 / close=0)
        Cmd("window_driver_open", "открыть окно водителя", { "主驾打开100" }),
        Cmd("window_driver_close", "закрыть окно водителя", { "主驾打开0" }),
        Cmd("window_passenger_open", "открыть окно переднего пассажира", { "副驾打开100" }),
        Cmd("window_passenger_close", "закрыть окно переднего пассажира", { "副驾打开0" }),
        Cmd("window_rear_left_open", "открыть заднее левое окно", { "后左打开100" }),
        Cmd("window_rear_left_close", "закрыть заднее левое окно", { "后左打开0" }),
        Cmd("window_rear_right_open", "открыть заднее правое окно", { "后右打开100" }),
        Cmd("window_rear_right_close", "закрыть заднее правое окно", { "后右打开0" }),
        // Windows — individual vent (crack one window for fresh air)
        Cmd("window_driver_vent", "проветривание окна водителя", { "主驾通风" }),
        Cmd("window_passenger_vent", "проветривание окна переднего пассажира", { "副驾通风" }),
        Cmd("window_rear_left_vent", "проветривание заднего левого окна", { "后左通风" }),
        Cmd("window_rear_right_vent", "проветривание заднего правого окна", { "后右通风" }),
        // Windows — individual half (the 50 % detent)
        Cmd("window_driver_half", "окно водителя наполовину", { "主驾半开" }),
        Cmd("window_passenger_half", "окно переднего пассажира наполовину", { "副驾半开" }),
        Cmd("window_rear_left_half", "заднее левое окно наполовину", { "后左半开" }),
        Cmd("window_rear_right_half", "заднее правое окно наполовину", { "后右半开" }),
        // Climate
        Cmd("ac_on", "включить климат-контроль", { "自动空调" }),
        Cmd("ac_off", "выключить климат-контроль", { "关闭空调" }),
        Cmd("ac_flow_on", "включить вентиляцию климата (обдув без охлаждения)", { "打开空调通风" }),
        Cmd("ac_set_temp", "температура климата N°C", { n -> "设置温度$n" }, 16..33),
        Cmd("ac_fan_level", "скорость вентилятора N (1..7)", { n -> "风量$n" }, 1..7),
        Cmd("ac_wind_face", "обдув в лицо", { "吹面" }),
        Cmd("ac_wind_face_feet", "обдув в лицо и ноги", { "吹面吹脚" }),
        Cmd("ac_wind_feet", "обдув в ноги", { "吹脚" }),
        Cmd("ac_wind_feet_windshield", "обдув в ноги и на стекло", { "吹脚除霜" }),
        Cmd("ac_wind_windshield", "обдув на стекло", { "除霜" }),
        Cmd("ac_recirc_inner", "внутренняя рециркуляция воздуха", { "内循环" }),
        Cmd("ac_recirc_outer", "внешняя циркуляция воздуха", { "外循环" }),
        Cmd("defrost_front_on", "включить обдув лобового стекла", { "吹前挡" }),
        Cmd("defrost_front_off", "выключить обдув лобового стекла", { "关闭吹前挡" }),
        Cmd("ac_auto_on", "включить авторежим климата (автоматический режим)", { "空调自动" }),
        Cmd("ac_auto_off", "выключить авторежим климата (ручной режим)", { "空调手动" }),
        // Seats — heat
        Cmd("seat_heat_driver_1", "подогрев сиденья водителя 1 уровень", { "主驾座椅加热1档" }),
        Cmd("seat_heat_driver_2", "подогрев сиденья водителя 2 уровень", { "主驾座椅加热2档" }),
        Cmd("seat_heat_driver_3", "подогрев сиденья водителя 3 уровень", { "主驾座椅加热3档" }),
        Cmd("seat_heat_driver_4", "подогрев сиденья водителя 4 уровень", { "主驾座椅加热4档" }),
        Cmd("seat_heat_driver_5", "подогрев сиденья водителя 5 уровень (максимум)", { "主驾座椅加热5档" }),
        Cmd("seat_heat_driver_off", "выключить подогрев сиденья водителя", { "主驾座椅加热关闭" }),
        Cmd("seat_heat_passenger_1", "подогрев сиденья пассажира 1 уровень", { "副驾座椅加热1档" }),
        Cmd("seat_heat_passenger_2", "подогрев сиденья пассажира 2 уровень", { "副驾座椅加热2档" }),
        Cmd("seat_heat_passenger_3", "подогрев сиденья пассажира 3 уровень", { "副驾座椅加热3档" }),
        Cmd("seat_heat_passenger_4", "подогрев сиденья пассажира 4 уровень", { "副驾座椅加热4档" }),
        Cmd("seat_heat_passenger_5", "подогрев сиденья пассажира 5 уровень (максимум)", { "副驾座椅加热5档" }),
        Cmd("seat_heat_passenger_off", "выключить подогрев сиденья пассажира", { "副驾座椅加热关闭" }),
        // Seats — vent
        Cmd("seat_vent_driver_1", "вентиляция сиденья водителя 1 уровень", { "主驾座椅通风1档" }),
        Cmd("seat_vent_driver_2", "вентиляция сиденья водителя 2 уровень", { "主驾座椅通风2档" }),
        Cmd("seat_vent_driver_3", "вентиляция сиденья водителя 3 уровень", { "主驾座椅通风3档" }),
        Cmd("seat_vent_driver_4", "вентиляция сиденья водителя 4 уровень", { "主驾座椅通风4档" }),
        Cmd("seat_vent_driver_5", "вентиляция сиденья водителя 5 уровень (максимум)", { "主驾座椅通风5档" }),
        Cmd("seat_vent_driver_off", "выключить вентиляцию сиденья водителя", { "主驾座椅通风关闭" }),
        Cmd("seat_vent_passenger_1", "вентиляция сиденья пассажира 1 уровень", { "副驾座椅通风1档" }),
        Cmd("seat_vent_passenger_2", "вентиляция сиденья пассажира 2 уровень", { "副驾座椅通风2档" }),
        Cmd("seat_vent_passenger_3", "вентиляция сиденья пассажира 3 уровень", { "副驾座椅通风3档" }),
        Cmd("seat_vent_passenger_4", "вентиляция сиденья пассажира 4 уровень", { "副驾座椅通风4档" }),
        Cmd("seat_vent_passenger_5", "вентиляция сиденья пассажира 5 уровень (максимум)", { "副驾座椅通风5档" }),
        Cmd("seat_vent_passenger_off", "выключить вентиляцию сиденья пассажира", { "副驾座椅通风关闭" }),
        // Mirrors
        Cmd("mirror_heat_on", "включить обогрев зеркал и заднего стекла", { "后视镜加热" }),
        Cmd("mirror_heat_off", "выключить обогрев зеркал и заднего стекла", { "关闭后视镜加热" }),
        // Steering wheel
        Cmd("steering_heat_on", "включить подогрев руля", { "方向盘加热" }),
        Cmd("steering_heat_off", "выключить подогрев руля", { "关闭方向盘加热" }),
        Cmd("steering_heat_level_1", "подогрев руля 1 уровень", { "方向盘加热1档" }),
        Cmd("steering_heat_level_2", "подогрев руля 2 уровень", { "方向盘加热2档" }),
        Cmd("steering_heat_level_3", "подогрев руля 3 уровень", { "方向盘加热3档" }),
        Cmd("steering_heat_level_4", "подогрев руля 4 уровень", { "方向盘加热4档" }),
        Cmd("steering_heat_level_5", "подогрев руля 5 уровень (максимум)", { "方向盘加热5档" }),
        // Lights
        Cmd("light_ambient_on", "включить атмосферную подсветку салона (амбиент)", { "氛围灯打开" }),
        Cmd("light_ambient_off", "выключить атмосферную подсветку салона (амбиент)", { "氛围灯关闭" }),
        Cmd("light_drl_on", "включить дневные ходовые огни", { "打开日行灯" }),
        Cmd("light_drl_off", "выключить дневные ходовые огни", { "关闭日行灯" }),
        Cmd("hazard_on", "включить аварийку (аварийную сигнализацию)", { "双闪打开" }),
        Cmd("hazard_off", "выключить аварийку", { "双闪关闭" }),
        Cmd("rear_logo_light_on", "включить подсветку заднего логотипа", { "后车标灯打开" }),
        Cmd("rear_logo_light_off", "выключить подсветку заднего логотипа", { "后车标灯关闭" }),
        Cmd("light_interior_on", "включить плафон света в салоне", { "打开车内灯" }),
        Cmd("light_interior_off", "выключить плафон света в салоне", { "关闭车内灯" }),
        // HUD (projection on the windshield; the cluster projection is set_cluster_projection)
        Cmd("hud_on", "включить HUD (проекцию на лобовом стекле)", { "打开抬头显示" }),
        Cmd("hud_off", "выключить HUD (проекцию на лобовом стекле)", { "关闭抬头显示" }),
        // Battery warm-up (the car itself refuses it on a warm battery or with a charge gun connected)
        Cmd("battery_preheat_on", "включить подогрев тяговой батареи (перед быстрой зарядкой в холод)", { "打开电池预热" }),
        Cmd("battery_preheat_off", "выключить подогрев тяговой батареи", { "关闭电池预热" }),
        // Locks
        Cmd("doors_lock", "запереть двери", { "车门上锁" }),
        Cmd("doors_unlock", "отпереть двери", { "车门解锁" }),
        // Sunroof / sunshade
        Cmd("sunroof_open", "открыть люк", { "天窗打开100" }),
        Cmd("sunroof_half", "приоткрыть люк наполовину", { "天窗打开50" }),
        Cmd("sunroof_close", "закрыть люк", { "天窗打开0" }),
        Cmd("sunroof_stop", "остановить движение люка", { "天窗停止" }),
        Cmd("sunroof_updip", "приподнять люк для проветривания (наклон)", { "天窗通风" }),
        Cmd("sunroof_comfort", "открыть люк в комфортное положение (без сквозняка)", { "天窗舒适打开" }),
        Cmd("sunshade_open", "открыть шторку люка", { "遮阳帘打开" }),
        Cmd("sunshade_close", "закрыть шторку люка", { "遮阳帘关闭" }),
        Cmd("sunshade_half", "открыть шторку люка наполовину", { "遮阳帘打开50" }),
        Cmd("sunshade_stop", "остановить движение шторки люка", { "遮阳帘停止" }),
        // Trunk (rear tailgate)
        Cmd("trunk_open", "открыть задний багажник", { "开后备箱" }),
        Cmd("trunk_close", "закрыть задний багажник", { "关后备箱" }),
        // Front trunk (powered front storage; open is speed-0 gated by the dispatcher)
        Cmd("front_trunk_open", "открыть передний багажник (только на стоянке)", { "前备箱打开" }),
        Cmd("front_trunk_close", "закрыть передний багажник", { "前备箱关闭" }),
        // Spoiler (#383; cars with a powered spoiler only, the channel answers "not equipped"
        // elsewhere). Down and auto are refused while the car stands with the spoiler up.
        Cmd("spoiler_up", "поднять спойлер (после этого спойлер, скорее всего, в ручном режиме)", { "打开尾翼" }),
        Cmd("spoiler_down", "опустить спойлер (только на ходу; после этого спойлер, скорее всего, в ручном режиме)", { "关闭尾翼" }),
        Cmd(
            "spoiler_auto_on",
            "включить авторежим спойлера (только на ходу; отдельной команды «выключить авторежим» нет: " +
                "в ручной режим переводит spoiler_up или spoiler_down)",
            { "尾翼自动模式" },
        ),
        // Front wiper service position (raise only on P at 0 km/h; park at any time).
        Cmd("wiper_service_up", "поднять дворники в сервисное положение (только на P и на месте)", { "雨刮维修模式" }),
        Cmd("wiper_service_park", "вернуть дворники из сервисного положения", { "退出雨刮维修模式" }),
        // Fridge (center-console icebox)
        Cmd("fridge_cool", "холодильник: охлаждение до N градусов", { n -> "冰箱制冷${n}度" }, -6..6),
        Cmd("fridge_heat", "холодильник: подогрев до N градусов", { n -> "冰箱制热${n}度" }, 35..50),
        Cmd("fridge_off", "выключить холодильник", { "冰箱关闭" }),
        // Drive mode (the car checks it has the mode; all but eco/normal/sport only up to 15 km/h)
        Cmd("drive_mode_eco", "режим движения ЭКО", { "ECO模式" }),
        Cmd("drive_mode_normal", "режим движения Норма (обычный)", { "普通模式" }),
        Cmd("drive_mode_sport", "режим движения Спорт", { "运动模式" }),
        Cmd("drive_mode_snow", "режим движения Снег (до 15 км/ч)", { "雪地模式" }),
        Cmd("drive_mode_sand", "режим движения Песок (до 15 км/ч)", { "沙地模式" }),
        Cmd("drive_mode_mud", "режим движения Грязь (до 15 км/ч)", { "泥地模式" }),
        Cmd("drive_mode_mountain", "режим движения Горы (до 15 км/ч)", { "山地模式" }),
        Cmd("drive_mode_rock", "режим движения Камни (до 15 км/ч)", { "岩石模式" }),
        Cmd("drive_mode_smart", "умный режим движения (до 15 км/ч)", { "智能模式" }),
    )

    private val byId = ALL.associateBy { it.id }

    /** Resolve a readable id (+ optional value) to the internal Chinese
     *  dispatch string, or null if the id is unknown, or the value is missing
     *  / out of range for a ranged command. */
    fun resolve(id: String, value: Int?): String? {
        val cmd = byId[id] ?: return null
        val range = cmd.value
        if (range != null) {
            val v = value ?: return null
            if (v !in range) return null
            return cmd.chinese(v)
        }
        return cmd.chinese(null)
    }

    /** Resolve structured vehicle_control parameters (device, target, action, value) to the
     *  internal Chinese command string, including rear seat heating, or null if invalid. */
    fun resolveStructured(
        device: String?,
        target: String?,
        action: String?,
        value: Int?,
    ): String? = StructuredVehicleCommandResolver.resolve(device, target, action, value)

    /** id — русское описание, one per line, for the vehicle_control tool description. */
    fun idsDoc(): String = ALL.joinToString("\n") { c ->
        if (c.value == null) "${c.id} — ${c.ru}"
        else "${c.id} — ${c.ru} (value=${c.value.first}..${c.value.last})"
    }
}

private object StructuredVehicleCommandResolver {

    private val DRIVE_MODES = setOf("eco", "normal", "sport", "snow", "sand", "mud", "mountain", "rock", "smart")
    private val WINDOW_GROUPS = setOf("all", "front", "rear")
    private val WINDOW_ACTIONS = setOf("open", "close", "half", "vent")
    private val WINDOW_TARGETS = mapOf(
        "all" to "all", "front" to "front", "rear" to "rear",
        "driver" to "driver", "front_left" to "driver", "fl" to "driver",
        "passenger" to "passenger", "front_right" to "passenger", "fr" to "passenger",
        "rear_left" to "rear_left", "rl" to "rear_left",
        "rear_right" to "rear_right", "rr" to "rear_right",
    )
    private val WIND_TARGETS = mapOf(
        "face" to "ac_wind_face", "wind_face" to "ac_wind_face",
        "face_feet" to "ac_wind_face_feet", "wind_face_feet" to "ac_wind_face_feet",
        "feet" to "ac_wind_feet", "wind_feet" to "ac_wind_feet",
        "feet_windshield" to "ac_wind_feet_windshield", "wind_feet_windshield" to "ac_wind_feet_windshield",
        "windshield" to "ac_wind_windshield", "wind_windshield" to "ac_wind_windshield",
    )
    private val CLIMATE_ACTIONS = mapOf(
        "on" to "ac_on", "off" to "ac_off",
        "flow" to "ac_flow_on", "flow_on" to "ac_flow_on",
        "auto" to "ac_auto_on", "auto_on" to "ac_auto_on",
        "manual" to "ac_auto_off", "auto_off" to "ac_auto_off",
        "recirc_inner" to "ac_recirc_inner", "inner" to "ac_recirc_inner",
        "recirc_outer" to "ac_recirc_outer", "outer" to "ac_recirc_outer",
        "defrost_front_on" to "defrost_front_on", "defrost_front_off" to "defrost_front_off",
    )
    private val CLIMATE_TOGGLE_TARGETS = mapOf(
        "mirror" to ("mirror_heat_on" to "mirror_heat_off"),
        "mirrors" to ("mirror_heat_on" to "mirror_heat_off"),
        "mirror_heat" to ("mirror_heat_on" to "mirror_heat_off"),
        "defrost_front" to ("defrost_front_on" to "defrost_front_off"),
        "defrost" to ("defrost_front_on" to "defrost_front_off"),
        "windshield" to ("defrost_front_on" to "defrost_front_off"),
        "auto" to ("ac_auto_on" to "ac_auto_off"),
        "flow" to ("ac_flow_on" to "ac_off"),
    )
    private val LIGHT_TARGETS = mapOf(
        "ambient" to ("light_ambient_on" to "light_ambient_off"),
        "drl" to ("light_drl_on" to "light_drl_off"),
        "interior" to ("light_interior_on" to "light_interior_off"),
        "hazard" to ("hazard_on" to "hazard_off"),
        "rear_logo" to ("rear_logo_light_on" to "rear_logo_light_off"),
    )
    private val TOGGLE_DEVICES = mapOf(
        "hud" to ("hud_on" to "hud_off"),
        "battery_preheat" to ("battery_preheat_on" to "battery_preheat_off"),
        "mirror" to ("mirror_heat_on" to "mirror_heat_off"),
        "mirrors" to ("mirror_heat_on" to "mirror_heat_off"),
    )
    private val SIMPLE_ACTIONS: Map<String, Map<String, String>> = mapOf(
        "sunroof" to mapOf(
            "open" to "sunroof_open", "close" to "sunroof_close", "half" to "sunroof_half",
            "stop" to "sunroof_stop", "vent" to "sunroof_updip", "updip" to "sunroof_updip",
            "tilt" to "sunroof_updip", "comfort" to "sunroof_comfort",
        ),
        "sunshade" to mapOf(
            "open" to "sunshade_open", "close" to "sunshade_close",
            "half" to "sunshade_half", "stop" to "sunshade_stop",
        ),
        "locks" to mapOf(
            "lock" to "doors_lock", "on" to "doors_lock", "close" to "doors_lock",
            "unlock" to "doors_unlock", "off" to "doors_unlock", "open" to "doors_unlock",
        ),
        "spoiler" to mapOf(
            "up" to "spoiler_up", "open" to "spoiler_up", "on" to "spoiler_up",
            "down" to "spoiler_down", "close" to "spoiler_down", "off" to "spoiler_down",
            "auto" to "spoiler_auto_on", "auto_on" to "spoiler_auto_on",
        ),
        "wiper" to mapOf(
            "up" to "wiper_service_up", "service" to "wiper_service_up",
            "service_up" to "wiper_service_up", "on" to "wiper_service_up",
            "park" to "wiper_service_park", "down" to "wiper_service_park",
            "service_park" to "wiper_service_park", "off" to "wiper_service_park",
        ),
    )
    private val DEVICE_ALIASES = mapOf(
        "windows" to "window", "lights" to "light", "lock" to "locks",
        "doors" to "locks", "wipers" to "wiper",
    )
    private val TRUNK_ACTIONS = mapOf(
        ("rear" to "open") to "trunk_open", ("rear" to "close") to "trunk_close",
        ("front" to "open") to "front_trunk_open", ("front" to "close") to "front_trunk_close",
    )
    private val REAR_SEAT_PREFIXES = mapOf("rear_left" to "后左座椅加热", "rear_right" to "后右座椅加热")

    private val RESOLVERS: Map<String, (String?, String?, Int?) -> String?> = mapOf(
        "window" to { t, a, _ -> resolveWindow(t, a) },
        "climate" to ::resolveClimate,
        "seat" to ::resolveSeat,
        "steering" to { _, a, v -> resolveSteering(a, v) },
        "light" to { t, a, _ -> LIGHT_TARGETS[t]?.let { (onId, offId) -> resolveToggle(onId, offId, a) } },
        "trunk" to { t, a, _ -> TRUNK_ACTIONS[(t ?: "rear") to a]?.let { AgentCommandCatalog.resolve(it, null) } },
        "drive_mode" to { t, a, _ -> (a ?: t)?.takeIf { it in DRIVE_MODES }?.let { AgentCommandCatalog.resolve("drive_mode_$it", null) } },
        "fridge" to { _, a, v -> resolveFridge(a, v) },
    )

    fun resolve(device: String?, target: String?, action: String?, value: Int?): String? {
        val rawDevice = device?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        val d = DEVICE_ALIASES[rawDevice] ?: rawDevice
        val t = target?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val a = action?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        SIMPLE_ACTIONS[d]?.let { table -> return table[a]?.let { AgentCommandCatalog.resolve(it, null) } }
        TOGGLE_DEVICES[d]?.let { (onId, offId) -> return resolveToggle(onId, offId, a) }
        return RESOLVERS[d]?.invoke(t, a, value)
    }

    private fun resolveToggle(onId: String, offId: String, action: String?): String? = when (action) {
        "on" -> AgentCommandCatalog.resolve(onId, null)
        "off" -> AgentCommandCatalog.resolve(offId, null)
        else -> null
    }

    private fun resolveWindow(target: String?, action: String?): String? {
        val t = WINDOW_TARGETS[target ?: "all"] ?: return null
        val act = action?.takeIf { it in WINDOW_ACTIONS } ?: return null
        val cmdId = if (t in WINDOW_GROUPS) "windows_${act}_$t" else "window_${t}_$act"
        return AgentCommandCatalog.resolve(cmdId, null)
    }

    private fun resolveClimate(target: String?, action: String?, value: Int?): String? {
        if (target != null && target != "ac" && target != "climate") {
            return resolveClimateTarget(target, action, value)
        }
        CLIMATE_ACTIONS[action]?.let { return AgentCommandCatalog.resolve(it, null) }
        WIND_TARGETS[action]?.let { return AgentCommandCatalog.resolve(it, null) }
        return when (action) {
            "set_temp", "temp" -> AgentCommandCatalog.resolve("ac_set_temp", value)
            "fan", "fan_level" -> AgentCommandCatalog.resolve("ac_fan_level", value)
            else -> null
        }
    }

    private fun resolveClimateTarget(target: String, action: String?, value: Int?): String? {
        CLIMATE_TOGGLE_TARGETS[target]?.let { (onId, offId) -> return resolveToggle(onId, offId, action) }
        return when (target) {
            "recirc", "recirculation" -> when (action) {
                "inner", "on" -> AgentCommandCatalog.resolve("ac_recirc_inner", null)
                "outer", "off" -> AgentCommandCatalog.resolve("ac_recirc_outer", null)
                else -> null
            }
            "wind", "airflow" -> WIND_TARGETS[action]?.let { AgentCommandCatalog.resolve(it, null) }
            "temp" -> AgentCommandCatalog.resolve("ac_set_temp", value)
            "fan" -> AgentCommandCatalog.resolve("ac_fan_level", value)
            else -> if (action in setOf(null, "on", "set")) WIND_TARGETS[target]?.let { AgentCommandCatalog.resolve(it, null) } else null
        }
    }

    private fun resolveSeat(target: String?, action: String?, value: Int?): String? {
        val seat = target ?: "driver"
        REAR_SEAT_PREFIXES[seat]?.let { prefix -> return resolveRearSeat(prefix, action, value) }
        if (seat != "driver" && seat != "passenger") return null
        val kind = when (action) {
            "heat" -> "heat"
            "vent", "cool" -> "vent"
            "heat_off" -> return AgentCommandCatalog.resolve("seat_heat_${seat}_off", null)
            "vent_off", "cool_off" -> return AgentCommandCatalog.resolve("seat_vent_${seat}_off", null)
            else -> return null
        }
        return when (val level = value ?: 1) {
            0 -> AgentCommandCatalog.resolve("seat_${kind}_${seat}_off", null)
            in 1..5 -> AgentCommandCatalog.resolve("seat_${kind}_${seat}_$level", null)
            else -> null
        }
    }

    private fun resolveRearSeat(prefix: String, action: String?, value: Int?): String? = when (action) {
        "off", "heat_off" -> "${prefix}关闭"
        "heat", "on" -> when (val level = value ?: 1) {
            0 -> "${prefix}关闭"
            in 1..3 -> "${prefix}${level}档"
            else -> null
        }
        else -> null
    }

    private fun resolveSteering(action: String?, value: Int?): String? = when (action) {
        "off", "heat_off" -> AgentCommandCatalog.resolve("steering_heat_off", null)
        "heat", "on" -> when (value) {
            null -> AgentCommandCatalog.resolve("steering_heat_on", null)
            0 -> AgentCommandCatalog.resolve("steering_heat_off", null)
            in 1..5 -> AgentCommandCatalog.resolve("steering_heat_level_$value", null)
            else -> null
        }
        else -> null
    }

    private fun resolveFridge(action: String?, value: Int?): String? = when (action) {
        "cool" -> AgentCommandCatalog.resolve("fridge_cool", value)
        "heat" -> AgentCommandCatalog.resolve("fridge_heat", value)
        "off" -> AgentCommandCatalog.resolve("fridge_off", null)
        else -> null
    }
}
