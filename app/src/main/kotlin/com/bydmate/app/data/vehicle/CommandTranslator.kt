package com.bydmate.app.data.vehicle

/** A parsed seat comfort command. level: 0 = off, 1..5 = heat/vent stage. */
data class SeatCommand(val group: SeatGroup, val level: Int)

/**
 * Maps the app's internal Chinese command vocabulary to (action_name, value) for
 * VehicleApi.dispatch. These strings are the command tokens used by automations and
 * Smart Home; they are NOT a live D+ HTTP path (the old D+ command bus no longer exists,
 * writes now go through the native autoservice channel via VehicleApi).
 *
 * Source: AutomationViewModel.ACTION_COMMANDS (49 entries) + Smart Home VPS catalog
 * (same vocabulary). Some callers historically prefixed "迪加"; that prefix is stripped
 * here if present.
 *
 * Crowd validation strategy: actions not present here OR not in WriteAllowlist will
 * fail-soft at dispatch(). User files issue → we add the mapping in a follow-up.
 *
 * Window aggregates (车窗全开/关闭/半开/通风, 前排/后排车窗全开/关闭/半开/通风) fan out per door —
 * see the [composite] map — because the competitor "aggregate" fids all target the
 * driver short-form fid (1125122104). Full open / full close use the per-door
 * open/close fids; half, vent and explicit percentages use the per-door % fids.
 *
 * Interior/cabin light (打开/关闭车内灯), ambient light (氛围灯打开/关闭), DRL
 * (打开/关闭日行灯) and mirror heat = rear-window defrost (后视镜加热/关闭后视镜加热)
 * route to LIVE_VALIDATED entries on dev=1023/1004/1000 — the channel D+ used via
 * BYDAutoSettingDevice. dev=1023/1004 are carved out per-fid in WriteAllowlist.
 * All four groups validated on Leopard 3 2026-05-29 (write+readback snap).
 *
 * Drive modes (ECO模式 = the old D+ string, 普通模式, 运动模式, 雪地模式 …) write the
 * dev=1023 SETTING_PRESELECTED_DRIVING_MODE_SET carve-out, not the banned dev=1006 energy
 * fid (accepted and ignored on Leopard 3). VehicleApiImpl routes them through
 * DriveModeChannel (support flag, flotation refusal, target readback); the >15 km/h gate
 * for terrain modes lives in ActionDispatcher. The starter rule «Эко при низком заряде»
 * ships again with ECO模式 (#253).
 *
 * Values for competitor-sourced entries verified against competitor-actions.json
 * (app/src/main/assets/competitor-actions.json). See value comments below.
 */
@Suppress("TooManyFunctions") // one parser per command family
object CommandTranslator {
    data class Resolved(val actionName: String, val value: Int)

    private val table: Map<String, Resolved> = mapOf(
        // ── Windows (full open / full close) ── dedicated open/close fids ─────
        // "Open" and "close" are their own commands on the car, not the positions
        // 100% and 0%: the percent family is accepted (status=1) but moves nothing on
        // DiLink 3.0 (Yuan Plus / Song PRO, issue #64), while the open/close fids are
        // the family both generations share. Any OTHER aperture (vent, half, an
        // explicit percentage) still goes out on the percent path below.
        "主驾打开100" to Resolved("window_driver_open",      1),
        "主驾打开0"   to Resolved("window_driver_close",     2),
        "副驾打开100" to Resolved("window_passenger_open",   1),
        "副驾打开0"   to Resolved("window_passenger_close",  2),
        "后左打开100" to Resolved("window_rear_left_open",   1),
        "后左打开0"   to Resolved("window_rear_left_close",  2),
        "后右打开100" to Resolved("window_rear_right_open",  1),
        "后右打开0"   to Resolved("window_rear_right_close", 2),

        // ── Windows (vent, individual) ── crack one window to VENT_PCT via the
        // validated % path. The all-window vent (车窗通风) is a composite fan-out
        // below (the competitor windows_vent fid 1125122104 val=5 only moved the
        // driver window on real hardware). >80 km/h gate still applies (string-based). ─
        "主驾通风" to Resolved("window_driver_pos",     VENT_PCT),
        "副驾通风" to Resolved("window_passenger_pos",  VENT_PCT),
        "后左通风" to Resolved("window_rear_left_pos",  VENT_PCT),
        "后右通风" to Resolved("window_rear_right_pos", VENT_PCT),

        // ── Windows (half, individual) ── the 50 % detent on the same validated %
        // path as vent. Only 全开/关闭 use the dedicated open/close fids above. ───
        "主驾半开" to Resolved("window_driver_pos",     HALF_PCT),
        "副驾半开" to Resolved("window_passenger_pos",  HALF_PCT),
        "后左半开" to Resolved("window_rear_left_pos",  HALF_PCT),
        "后右半开" to Resolved("window_rear_right_pos", HALF_PCT),

        // ── Climate ── LIVE_VALIDATED (ac_on/ac_off/ac_cycle_*/ac_auto_*) ──────
        // ac_power fid 501219364: 0=off, 1=on (LIVE 2026-07-03, both directions
        // physically confirmed in-car). 设置温度<N> resolves dynamically over
        // 16..33 in resolve(), so there are no per-temperature entries here (the
        // old 18/20/22/25-only table missed every other value).
        "自动空调"    to Resolved("ac_on",         1),  // LIVE 2026-07-03: ac_power fid, 1=on
        "关闭空调"    to Resolved("ac_off",        0),  // LIVE 2026-07-03: ac_power fid, 0=off
        "内循环"      to Resolved("ac_cycle_inner", 1),  // LIVE val=1
        "外循环"      to Resolved("ac_cycle_outer", 0),  // LIVE val=0 (fresh-air; inner=1 on same fid)
        // ac auto mode (acCtrlMode fid 501219352): INVERTED — 0=enable auto, 1=disable.
        "空调自动"    to Resolved("ac_auto_on",    0),  // LIVE 2026-07-07: acCtrlMode, 0=auto
        "空调手动"    to Resolved("ac_auto_off",   1),  // LIVE 2026-07-07: acCtrlMode, 1=manual

        // ── Climate ── competitor-actions.json ────────────────────────────────
        "打开空调通风" to Resolved("ac_flow_only_on",   1),  // competitor val=1
        "吹前挡"      to Resolved("defrost_front_on",  1),  // competitor val=1
        "关闭吹前挡"  to Resolved("defrost_front_off", 0),  // competitor val=0

        // ── Climate ── blow direction (ac_wind_mode, dev=1000) ────────────────
        // Labels taken verbatim from D+ (空调出风模式 enum, indices 1..5); 除霜 is
        // deliberately distinct from 吹前挡 above, which drives a different fid.
        "吹面"     to Resolved("ac_wind_mode", 1),
        "吹面吹脚" to Resolved("ac_wind_mode", 2),
        "吹脚"     to Resolved("ac_wind_mode", 3),
        "吹脚除霜" to Resolved("ac_wind_mode", 4),
        "除霜"     to Resolved("ac_wind_mode", 5),

        // ── Locks ── LIVE_VALIDATED ───────────────────────────────────────────
        "车门上锁"  to Resolved("doors_lock",   2),
        "车门解锁"  to Resolved("doors_unlock", 1),

        // ── Trunk ── competitor-actions.json (dev=1001) ──────────────────────
        "开后备箱"  to Resolved("open_trunk",  1),  // competitor val=1
        "关后备箱"  to Resolved("close_trunk", 3),  // competitor val=3

        // ── Front trunk (frunk) ── LIVE_VALIDATED (dev=1001, open speed-0 gated) ─
        "前备箱打开" to Resolved("front_trunk_open",  1),
        "前备箱关闭" to Resolved("front_trunk_close", 3),

        // ── Fridge mode ── LIVE_VALIDATED (dev=1023 carve-out) ───────────────
        "冰箱制冷" to Resolved("fridge_mode", 1),
        "冰箱制热" to Resolved("fridge_mode", 2),
        "冰箱关闭" to Resolved("fridge_mode", 3),

        // ── Sunroof ── LIVE_VALIDATED ─────────────────────────────────────────
        "天窗打开100" to Resolved("sunroof_open",  1),  // full open
        "天窗打开50"  to Resolved("sunroof_tilt",  3),  // half-open slide — LIVE val=3 (not a tilt, 2026-07-30; tilt is 天窗通风 = 5)
        "天窗打开0"   to Resolved("sunroof_close", 2),

        // ── Sunroof extra positions ── allowlist sunroof_stop/updip/comfort vals 4/5/6
        // (live-validated 2026-05-28). 天窗通风 (tilt-up vent) and 天窗舒适打开 (comfort)
        // open the aperture and are caught by ActionDispatcher.isSunroofOpenCommand
        // (通风 / bare 打开); 天窗停止 (stop) is deliberately NOT speed-gated.
        "天窗停止"     to Resolved("sunroof_stop",    4),
        "天窗通风"     to Resolved("sunroof_updip",   5),
        "天窗舒适打开" to Resolved("sunroof_comfort", 6),

        // ── Sunshade ── LIVE_VALIDATED ────────────────────────────────────────
        "遮阳帘打开" to Resolved("sunshade_open",  1),
        "遮阳帘关闭" to Resolved("sunshade_close", 2),
        // Half-open / stop: same fid, values 3/4 from the BYD SDK, not live-validated (#362).
        "遮阳帘打开50" to Resolved("sunshade_half", 3),
        "遮阳帘停止"   to Resolved("sunshade_stop", 4),

        // ── Interior / ambient light ── LIVE_VALIDATED (dev=1023 carve-out) ──────
        "打开车内灯" to Resolved("interior_light_on",  2),
        "关闭车内灯" to Resolved("interior_light_off", 1),
        "氛围灯打开" to Resolved("ambient_light_on",   5),
        "氛围灯关闭" to Resolved("ambient_light_off",  1),  // raw +1 shift: 1 = off (lvl0)

        // ── DRL (ДХО) ── LIVE_VALIDATED (dev=1004 carve-out) ──────────────────
        "打开日行灯" to Resolved("drl_on",  1),
        "关闭日行灯" to Resolved("drl_off", 2),

        // ── Hazard lights ── LIVE_VALIDATED (dev=1004 carve-out) ──────────────
        "双闪打开" to Resolved("hazard_on",  1),
        "双闪关闭" to Resolved("hazard_off", 0),

        // ── Rear logo light ── LIVE_VALIDATED (dev=1004 carve-out, #383) ──────
        "后车标灯打开" to Resolved("rear_logo_light_on",  1),
        "后车标灯关闭" to Resolved("rear_logo_light_off", 2),

        // ── Mirror heat = rear-window defrost ── LIVE_VALIDATED (dev=1000) ────
        "后视镜加热"   to Resolved("defrost_rear_on",  1),
        "关闭后视镜加热" to Resolved("defrost_rear_off", 0),

        // ── Steering wheel heat ── CANDIDATE (dev=1023 carve-out, 2=on / 1=off) ──
        // VehicleApiImpl routes both through SteeringHeatChannel (state readback +
        // dev=1000 fallback) instead of a bare write.
        "方向盘加热"   to Resolved("steering_heat_on",  2),
        "关闭方向盘加热" to Resolved("steering_heat_off", 1),
        // Steering wheel heat levels (#408) - routed through SteeringHeatChannel.setLevel.
        "方向盘加热1档" to Resolved("steering_heat_level_1", 1),
        "方向盘加热2档" to Resolved("steering_heat_level_2", 2),
        "方向盘加热3档" to Resolved("steering_heat_level_3", 3),
        "方向盘加热4档" to Resolved("steering_heat_level_4", 4),
        "方向盘加热5档" to Resolved("steering_heat_level_5", 5),

        // ── HUD master switch (#292) ── CANDIDATE (dev=1023 carve-out, 1=on / 2=off) ──
        // VehicleApiImpl routes both through HudSwitchChannel (HUD presence check + status readback).
        "打开抬头显示" to Resolved("hud_on",  1),
        "关闭抬头显示" to Resolved("hud_off", 2),

        // ── Spoiler up/down (#383) ── CANDIDATE (dev=1023 carve-out, 1=up / 2=down) ──
        // VehicleApiImpl routes both through SpoilerChannel (spoiler presence check + status readback).
        "打开尾翼" to Resolved("spoiler_up",   1),
        "关闭尾翼" to Resolved("spoiler_down", 2),
        "尾翼自动模式" to Resolved("spoiler_auto_on", 1),

        // ── Front wiper service position ── CANDIDATE (dev=1023 carve-out, 1=service / 2=park) ──
        // VehicleApiImpl routes both through WiperServiceChannel (support check, P+0 km/h gate for raise, state readback).
        "雨刮维修模式" to Resolved("wiper_service_up", 1),
        "退出雨刮维修模式" to Resolved("wiper_service_park", 2),

        // ── Battery warm-up (#311) ── CANDIDATE (dev=1009 carve-out, 1=on / 2=off) ──
        // VehicleApiImpl routes both through BatteryPreheatChannel (the stock toggle's checks +
        // status readback).
        "打开电池预热" to Resolved("battery_preheat_on",  1),
        "关闭电池预热" to Resolved("battery_preheat_off", 2),

        // ── Drive mode ── dev=1023 carve-out, value = SETTING_PRESELECTED_DRIVING_MODE_SET ──
        // Names follow BYD's voice assistant (切换<name>成功); ECO模式 is the D+ string older
        // installs still carry in their rules.
        "ECO模式"  to Resolved("drive_mode_eco",      2),
        "普通模式" to Resolved("drive_mode_normal",   1),
        "运动模式" to Resolved("drive_mode_sport",    3),
        "雪地模式" to Resolved("drive_mode_snow",     4),
        "沙地模式" to Resolved("drive_mode_sand",     5),
        "泥地模式" to Resolved("drive_mode_mud",      6),
        "山地模式" to Resolved("drive_mode_mountain", 7),
        "岩石模式" to Resolved("drive_mode_rock",     8),
        "智能模式" to Resolved("drive_mode_smart",    21),
    )

    /** Fridge temperature presets fan out to [fridge_mode, fridge_temp_*]. Cooling raw
     *  = °C + 19; heating raw = °C. Mode is set alongside so each action is self-contained. */
    private fun fridgeCool(celsius: Int): List<Resolved> =
        listOf(Resolved("fridge_mode", 1), Resolved("fridge_temp_cool", celsius + 19))
    private fun fridgeHeat(celsius: Int): List<Resolved> =
        listOf(Resolved("fridge_mode", 2), Resolved("fridge_temp_heat", celsius))

    /**
     * Composite commands fan out to several validated per-door % writes. All four
     * window fids (driver/passenger/rear-left/rear-right *_pos) are LIVE_VALIDATED.
     */
    private fun windowsPct(pct: Int, vararg doors: String): List<Resolved> =
        doors.map { Resolved("window_${it}_pos", pct) }
    private fun allWindows(pct: Int): List<Resolved> =
        windowsPct(pct, "driver", "passenger", "rear_left", "rear_right")

    /** Full open / full close of a door set — the dedicated open/close fids, not 100%/0%. */
    private fun windowsOpen(vararg doors: String): List<Resolved> =
        doors.map { Resolved("window_${it}_open", 1) }
    private fun windowsClose(vararg doors: String): List<Resolved> =
        doors.map { Resolved("window_${it}_close", 2) }

    private val composite: Map<String, List<Resolved>> = buildMap {
        // ── Windows ── fan out per door: open/close fids for 全开/关闭, % fids otherwise ─
        put("车窗全开", windowsOpen("driver", "passenger", "rear_left", "rear_right"))
        put("车窗关闭", windowsClose("driver", "passenger", "rear_left", "rear_right"))
        put("车窗半开", allWindows(HALF_PCT))
        put("车窗通风", allWindows(VENT_PCT))
        put("前排车窗全开", windowsOpen("driver", "passenger"))
        put("前排车窗关闭", windowsClose("driver", "passenger"))
        put("后排车窗全开", windowsOpen("rear_left", "rear_right"))
        put("后排车窗关闭", windowsClose("rear_left", "rear_right"))
        put("前排车窗半开", windowsPct(HALF_PCT, "driver", "passenger"))
        put("前排车窗通风", windowsPct(VENT_PCT, "driver", "passenger"))
        put("后排车窗半开", windowsPct(HALF_PCT, "rear_left", "rear_right"))
        put("后排车窗通风", windowsPct(VENT_PCT, "rear_left", "rear_right"))
        // ── Fridge temperature presets ── mode + setpoint (dev=1023) ──────────
        put("冰箱制冷-6度", fridgeCool(-6))
        put("冰箱制冷-3度", fridgeCool(-3))
        put("冰箱制冷0度", fridgeCool(0))
        put("冰箱制冷3度", fridgeCool(3))
        put("冰箱制冷6度", fridgeCool(6))
        put("冰箱制热35度", fridgeHeat(35))
        put("冰箱制热40度", fridgeHeat(40))
        put("冰箱制热45度", fridgeHeat(45))
        put("冰箱制热50度", fridgeHeat(50))
    }

    /**
     * Resolve a D+ command string. Strips leading "迪加" prefix if present.
     * Returns an empty list when the command is unknown — caller treats this as a
     * soft failure. A composite command returns several writes; the caller
     * dispatches each (fan-out).
     */
    fun resolve(commandString: String): List<Resolved> {
        val stripped = commandString.removePrefix("迪加")
        composite[stripped]?.let { return it }
        table[stripped]?.let { return listOf(it) }
        // Dynamic temperature: 设置温度<N> → ac_temp_main, clamped to the validated
        // 16..33 window (allowlist range-gates it anyway; clamping is friendlier).
        // 16 is Leopard 3's minimum; 33 is the Seagull maximum (2026-10-06).
        TEMP_REGEX.matchEntire(stripped)?.let { m ->
            val celsius = m.groupValues[1].toInt().coerceIn(TEMP_MIN, TEMP_MAX)
            return listOf(Resolved("ac_temp_main", celsius))
        }
        // Dynamic fridge setpoints: 冰箱制冷<N>度 / 冰箱制热<N>度 for ANY N — the agent
        // catalog exposes the full validated ranges (-6..6 cool / 35..50 heat) while the
        // composite presets above cover only the fixed UI steps. Clamped to the
        // allowlist-validated windows; fridgeCool applies the raw +19 shift.
        FRIDGE_COOL_REGEX.matchEntire(stripped)?.let { m ->
            val c = m.groupValues[1].toIntOrNull() ?: return emptyList()
            return fridgeCool(c.coerceIn(FRIDGE_COOL_MIN, FRIDGE_COOL_MAX))
        }
        // Dynamic fan speed: 风量<N> → ac_wind_level, clamped to 1..7 (#201).
        FAN_REGEX.matchEntire(stripped)?.let { m ->
            val level = m.groupValues[1].toInt().coerceIn(FAN_MIN, FAN_MAX)
            return listOf(Resolved("ac_wind_level", level))
        }
        FRIDGE_HEAT_REGEX.matchEntire(stripped)?.let { m ->
            val c = m.groupValues[1].toIntOrNull() ?: return emptyList()
            return fridgeHeat(c.coerceIn(FRIDGE_HEAT_MIN, FRIDGE_HEAT_MAX))
        }
        // Dynamic window position: <door>打开<N> → window_<door>_pos for the canonical 1..99 only
        // (the automation level row, step 10). 打开0 / 打开100 are the table's dedicated close /
        // open fids. No clamp: 打开150 or 打开0100 stay unknown, because the speed gate
        // (ActionDispatcher.isWindowOpenCommand) does not take them for an open either.
        WINDOW_POS_REGEX.matchEntire(stripped)?.let { m ->
            return windowsPct(m.groupValues[2].toInt(), WINDOW_DOORS.getValue(m.groupValues[1]))
        }
        return emptyList()
    }

    // Dynamic temperature command: 设置温度<N> (e.g. 设置温度24). Range-clamped in resolve().
    private val TEMP_REGEX = Regex("""设置温度(\d+)""")
    private const val TEMP_MIN = 16
    private const val TEMP_MAX = 33

    // Dynamic fan speed command: 风量<N> (e.g. 风量3). Range-clamped in resolve().
    private val FAN_REGEX = Regex("""风量(\d+)""")
    private const val FAN_MIN = 1
    private const val FAN_MAX = 7

    // Dynamic fridge commands: 冰箱制冷<N>度 (cool, C in -6..6) / 冰箱制热<N>度 (heat, 35..50).
    private val FRIDGE_COOL_REGEX = Regex("""冰箱制冷(-?\d+)度""")
    private val FRIDGE_HEAT_REGEX = Regex("""冰箱制热(\d+)度""")
    private const val FRIDGE_COOL_MIN = -6
    private const val FRIDGE_COOL_MAX = 6
    private const val FRIDGE_HEAT_MIN = 35
    private const val FRIDGE_HEAT_MAX = 50

    // Dynamic per-door window position: 主驾打开30 (door prefix + percent 1..99, no leading zero).
    private val WINDOW_POS_REGEX = Regex("""(主驾|副驾|后左|后右)打开([1-9]\d?)""")
    private val WINDOW_DOORS = mapOf("主驾" to "driver", "副驾" to "passenger", "后左" to "rear_left", "后右" to "rear_right")

    // Vent = crack windows to this aperture % (validated per-door % path). Small
    // opening for fresh air; tune from user feedback. Stays under the >80 km/h gate.
    private const val VENT_PCT = 10

    // Half = the 50 % detent, the only aperture between vent and full open that
    // voice and the agent expose (arbitrary percentages are not offered).
    private const val HALF_PCT = 50

    /** Action names produced only by dynamic resolution (absent from [table]). */
    private val DYNAMIC_ACTIONS = setOf("ac_temp_main", "ac_wind_level")

    /** Set of all action_names referenced by this translator. Used by invariant test. */
    fun allActions(): Set<String> =
        (table.values.map { it.actionName } +
            composite.values.flatten().map { it.actionName } +
            DYNAMIC_ACTIONS)
            .toMutableSet()

    /** All statically-resolved (action_name, value) pairs — every fixed [table] and
     *  [composite] entry. Excludes dynamic actions (e.g. ac_temp_main), which resolve()
     *  range-clamps at call time. Used by the allowlist-range invariant test so a
     *  translator value can never silently fall outside its allowlist valueMin..valueMax
     *  range (the bug where 外循环 stayed at 2 while the allowlist range was tightened to 0). */
    fun allResolved(): List<Resolved> =
        table.values + composite.values.flatten()

    private val SEAT_PREFIXES: Map<String, SeatGroup> = mapOf(
        "主驾座椅加热" to SeatGroup.DRIVER_HEAT,
        "副驾座椅加热" to SeatGroup.PASSENGER_HEAT,
        "主驾座椅通风" to SeatGroup.DRIVER_VENT,
        "副驾座椅通风" to SeatGroup.PASSENGER_VENT,
    )

    /** Parse a seat heat/vent command into (group, level), or null if not a seat command. */
    fun resolveSeat(commandString: String): SeatCommand? =
        parseSeatLevel(commandString, SEAT_PREFIXES, 5)?.let { (group, lvl) -> SeatCommand(group, lvl) }

    private val REAR_SEAT_HEAT_PREFIXES: Map<String, RearSeat> = mapOf(
        "后左座椅加热" to RearSeat.LEFT,
        "后右座椅加热" to RearSeat.RIGHT,
    )

    /** Parse a rear seat heat command (#327) into (seat, level), or null if not one. */
    fun resolveRearSeatHeat(commandString: String): RearSeatCommand? =
        parseSeatLevel(commandString, REAR_SEAT_HEAT_PREFIXES, RearSeatHeat.MAX_LEVEL)
            ?.let { (seat, lvl) -> RearSeatCommand(seat, lvl) }

    private val SEAT_LEVEL_REGEX = Regex("""(\d)档""")

    /** "<prefix>关闭" → level 0, "<prefix>N档" → N when in 1..[maxLevel]; an optional 迪加 before. */
    private fun <K> parseSeatLevel(commandString: String, prefixes: Map<String, K>, maxLevel: Int): Pair<K, Int>? {
        val s = commandString.removePrefix("迪加")
        for ((prefix, key) in prefixes) {
            if (!s.startsWith(prefix)) continue
            val tail = s.removePrefix(prefix)
            if (tail == "关闭") return key to 0
            val m = SEAT_LEVEL_REGEX.matchEntire(tail) ?: return null
            val lvl = m.groupValues[1].toInt()
            return if (lvl in 1..maxLevel) key to lvl else null
        }
        return null
    }
}
