package com.bydmate.app.data.vehicle

import com.bydmate.app.data.nativestack.FidCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

@Suppress("LargeClass") // allowlist invariants and regression tests across all write families
class WriteAllowlistTest {

    private val bannedDevs = setOf(1004, 1006, 1007, 1009, 1011, 1012, 1013, 1014, 1016, 1023, 1032)

    // ── Test 1: banned dev entries are dropped; safe entries survive ──────────
    @Test fun `no production entry targets a banned dev namespace`() {
        val fixture = """
            {
              "safe_action": { "featureId": 1125122104, "deviceType": 1001, "value": 1 },
              "banned_action": { "featureId": 999999999, "deviceType": 1014, "value": 1 }
            }
        """.trimIndent()
        val allowlist = WriteAllowlist.loadProduction { fixture }

        assertNotNull("safe_action must survive", allowlist.find("safe_action"))
        assertNull("banned_action must be dropped", allowlist.find("banned_action"))

        for (entry in allowlist.allEntries()) {
            if (entry.dev in bannedDevs &&
                (entry.dev to entry.writeFid) !in WriteAllowlist.BANNED_DEV_FID_EXCEPTIONS) {
                fail("WriteAllowlist contains banned dev=${entry.dev} for action=${entry.actionName}")
            }
        }
    }

    // ── Test 2: all 5 required categories present in LIVE_VALIDATED ──────────
    @Test fun `at least 5 validated categories cover climate windows sunroof sunshade locks`() {
        // Load with empty competitor JSON — only LIVE_VALIDATED contributes
        val allowlist = WriteAllowlist.loadProduction { "{}" }
        val validatedCategories = allowlist.allEntries()
            .filter { it.validated }
            .map { it.category }
            .toSet()
        val required = setOf("climate", "windows", "sunroof", "sunshade", "locks")
        val missing = required - validatedCategories
        assertTrue("Missing validated categories: $missing", missing.isEmpty())
    }

    // ── Test 3: production has at least 100 entries ───────────────────────────
    @Test fun `production has at least 100 entries`() {
        // Read the real competitor JSON from the project research directory.
        // .research/ is gitignored, so the fixture only exists on the dev Mac —
        // on CI the test is skipped via assumeTrue instead of failing.
        val projectRoot = generateSequence(File(".").canonicalFile) { it.parentFile }
            .firstOrNull { File(it, ".research/competitor-v2/pushFidConfig.json").exists() }
        assumeTrue(
            ".research/competitor-v2/pushFidConfig.json not found — skipping (CI environment)",
            projectRoot != null,
        )
        val src = File(projectRoot!!, ".research/competitor-v2/pushFidConfig.json")
        val raw = src.readText()
        // Extract defaults.actions slice (same logic as extract-competitor-actions.py)
        val fullJson = org.json.JSONObject(raw)
        val actionsJson = fullJson.getJSONObject("defaults").getJSONObject("actions").toString()
        val allowlist = WriteAllowlist.loadProduction { actionsJson }
        assertTrue(
            "Expected ≥ 100 entries, got ${allowlist.size}",
            allowlist.size >= 100
        )
    }

    // ── Test 4: live-validated entry wins on name collision ───────────────────
    @Test fun `validated entries override competitor entries on name collision`() {
        // doors_lock exists in LIVE_VALIDATED (dev=1001, fid=1276141590)
        // Competitor fixture has doors_lock with a different dev/fid — live wins
        val fixture = """
            {
              "doors_lock": { "featureId": 1234, "deviceType": 9999, "value": 99 }
            }
        """.trimIndent()
        val allowlist = WriteAllowlist.loadProduction { fixture }
        val entry = allowlist.find("doors_lock")
        assertNotNull(entry)
        assertEquals(
            "live-leopard3-2026-05-28 must win on collision",
            "live-leopard3-2026-05-28",
            entry!!.source,
        )
        assertEquals("live fid must be preserved", 1276141590, entry.writeFid)
    }

    // ── Legacy: EMPTY has no entries ─────────────────────────────────────────
    @Test fun `EMPTY has no entries`() {
        assertEquals(0, WriteAllowlist.EMPTY.size)
        assertNull(WriteAllowlist.EMPTY.find("anything"))
    }

    // ── Dim 6, Test 1: malformed entry missing deviceType is skipped ──────────
    @Test fun `loadProduction skips entries missing deviceType`() {
        val fixture = """
            {
              "no_dev_action": { "featureId": 12345, "value": 1 },
              "valid_action": { "featureId": 1125122104, "deviceType": 1001, "value": 1 }
            }
        """.trimIndent()
        val allowlist = WriteAllowlist.loadProduction { fixture }
        assertNull("entry missing deviceType must be skipped", allowlist.find("no_dev_action"))
        assertNotNull("valid entry must survive", allowlist.find("valid_action"))
    }

    // ── Dim 6, Test 2: malformed entry missing featureId is skipped ───────────
    @Test fun `loadProduction skips entries missing featureId`() {
        val fixture = """
            {
              "no_fid_action": { "deviceType": 1001, "value": 1 },
              "valid_action2": { "featureId": 1125122107, "deviceType": 1001, "value": 2 }
            }
        """.trimIndent()
        val allowlist = WriteAllowlist.loadProduction { fixture }
        assertNull("entry missing featureId must be skipped", allowlist.find("no_fid_action"))
        assertNotNull("valid entry must survive", allowlist.find("valid_action2"))
    }

    // ── Dim 6, Test 3: all-banned competitor JSON yields only LIVE_VALIDATED ──
    @Test fun `loadProduction returns LIVE only when all competitor entries are banned`() {
        // All entries target banned devs — none should survive from competitor
        val fixture = """
            {
              "banned1": { "featureId": 1, "deviceType": 1014, "value": 1 },
              "banned2": { "featureId": 2, "deviceType": 1012, "value": 1 },
              "banned3": { "featureId": 3, "deviceType": 1004, "value": 1 }
            }
        """.trimIndent()
        val allowlist = WriteAllowlist.loadProduction { fixture }
        assertEquals(
            "only LIVE_VALIDATED + CANDIDATE_UNVALIDATED entries should be present",
            WriteAllowlist.LIVE_VALIDATED.size + WriteAllowlist.CANDIDATE_UNVALIDATED.size,
            allowlist.entries.size,
        )
        assertNull(allowlist.find("banned1"))
        assertNull(allowlist.find("banned2"))
        assertNull(allowlist.find("banned3"))
    }

    // ── Dim 6, Test 4: intra-competitor duplicate actionName → exactly one entry
    @Test fun `loadProduction handles intra-competitor duplicate actionName`() {
        val fixture = """
            {
              "dup_action": { "featureId": 1125122104, "deviceType": 1001, "value": 1 },
              "Dup_Action": { "featureId": 1125122107, "deviceType": 1001, "value": 2 }
            }
        """.trimIndent()
        val allowlist = WriteAllowlist.loadProduction { fixture }
        // Both lowercase to "dup_action" — exactly one entry survives; no crash
        val found = allowlist.find("dup_action")
        assertNotNull("one of the two entries must survive", found)
        // Total entries = LIVE_VALIDATED + CANDIDATE_UNVALIDATED + 1 competitor (duplicate collapsed)
        val baseSize = WriteAllowlist.LIVE_VALIDATED.size + WriteAllowlist.CANDIDATE_UNVALIDATED.size
        assertEquals(
            "duplicate competitor names collapse to one entry",
            baseSize + 1,
            allowlist.entries.size,
        )
    }

    // ── Dim 6, Test 5: unknown-prefix action is tagged as category=other ──────
    @Test fun `loadProduction tags unknown-prefix actions as category=other`() {
        val fixture = """
            {
              "xyz_unknown_action": { "featureId": 1125122104, "deviceType": 1001, "value": 1 }
            }
        """.trimIndent()
        val allowlist = WriteAllowlist.loadProduction { fixture }
        val entry = allowlist.find("xyz_unknown_action")
        assertNotNull(entry)
        assertEquals("other", entry!!.category)
    }

    // ── Lights / mirror / DRL live-validated on Leopard 3 2026-05-29 ──────────
    @Test fun `light mirror and drl actions are live-validated`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        val names = listOf(
            "interior_light_on", "interior_light_off",
            "ambient_light_on", "ambient_light_off",
            "drl_on", "drl_off",
            "defrost_rear_on", "defrost_rear_off",
        )
        for (name in names) {
            val e = al.find(name)
            assertNotNull("$name must be present", e)
            assertTrue("$name must be validated", e!!.validated)
        }
    }

    @Test fun `ambient light off writes raw 1 not 0`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        val e = al.find("ambient_light_off")
        assertNotNull(e)
        assertEquals(1, e!!.valueMin)
        assertEquals(1, e.valueMax)
    }

    @Test fun `drl is carved out of banned dev 1004`() {
        assertTrue(
            "drl write fid must be carved out of the dev 1004 ban",
            (1004 to 1125122118) in WriteAllowlist.BANNED_DEV_FID_EXCEPTIONS,
        )
        val al = WriteAllowlist.loadProduction { "{}" }
        val on = al.find("drl_on")
        assertNotNull(on)
        assertEquals(1004, on!!.dev)
        assertEquals(1, on.valueMin)
        assertEquals(2, al.find("drl_off")!!.valueMin)
    }

    @Test fun `rear logo light is carved out of banned dev 1004, its read fids stay banned (383)`() {
        assertTrue(
            "rear logo write fid must be carved out of the dev 1004 ban",
            (1004 to 1324621876) in WriteAllowlist.BANNED_DEV_FID_EXCEPTIONS,
        )
        for (readFid in listOf(880803910, 880803908, 880803888)) {
            assertTrue("read fid $readFid must stay banned", WriteAllowlist.isBanned(1004, readFid))
        }
        val al = WriteAllowlist.loadProduction { "{}" }
        for ((name, v) in listOf("rear_logo_light_on" to 1, "rear_logo_light_off" to 2)) {
            val e = al.find(name)
            assertNotNull(name, e)
            assertEquals(1004, e!!.dev)
            assertEquals(1324621876, e.writeFid)
            assertEquals(v, e.valueMin)
            assertEquals(v, e.valueMax)
            assertEquals("lights", e.category)
            assertTrue("$name is live-validated on Leopard 3 2026-11-06", e.validated)
            assertNull(e.readbackFid)
        }
    }

    @Test fun `hazard is carved out of banned dev 1004`() {
        assertTrue(
            "hazard write fid must be carved out of the dev 1004 ban",
            (1004 to 871366669) in WriteAllowlist.BANNED_DEV_FID_EXCEPTIONS,
        )
        val al = WriteAllowlist.loadProduction { "{}" }
        val on = al.find("hazard_on")
        assertNotNull(on)
        assertEquals(1004, on!!.dev)
        assertEquals(871366669, on.writeFid)
        assertEquals(1, on.valueMin)
        assertEquals(1, on.valueMax)
        // read channel 950009900 carries a different mask — readback would false-mismatch
        assertNull(on.readbackFid)
        val off = al.find("hazard_off")!!
        assertEquals(0, off.valueMin)
        assertEquals(0, off.valueMax)
        assertNull(off.readbackFid)
    }

    // ── Seat heat/vent re-wired to validated dev=1000 switch+level 2026-06-29 ──
    @Test fun `seat heat and vent switch plus level entries are validated on dev 1000`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        val names = listOf(
            "driver_seat_heat_switch", "driver_seat_heat_level",
            "passenger_seat_heat_switch", "passenger_seat_heat_level",
            "driver_seat_vent_switch", "driver_seat_vent_level",
            "passenger_seat_vent_switch", "passenger_seat_vent_level",
        )
        for (name in names) {
            val e = al.find(name)
            assertNotNull("$name must be present", e)
            assertTrue("$name must be validated", e!!.validated)
            assertEquals("$name must be on dev 1000", 1000, e.dev)
        }
        val sw = al.find("driver_seat_heat_switch")!!
        // switch range 0..2: 1=on, 2=off (0 unused — silent no-op). Off code corrected 2026-07-01.
        assertEquals(0, sw.valueMin); assertEquals(2, sw.valueMax)
        val lvl = al.find("driver_seat_heat_level")!!
        assertEquals(1, lvl.valueMin); assertEquals(5, lvl.valueMax)
    }

    /** The readback verifier compares against a 1=on/2=off enum, so only fids that carry that
     *  enum may be listed. The passenger pair in the catalog (711983128/711983132) are LEVELS
     *  and would contradict every level-2..5 command on a healthy Leopard 3. */
    @Test fun `seat status fids are the driver enum pair only`() {
        assertEquals(
            mapOf(SeatGroup.DRIVER_VENT to 702545928, SeatGroup.DRIVER_HEAT to 702545932),
            WriteAllowlist.SEAT_STATUS_FIDS,
        )
        assertEquals(1000, WriteAllowlist.SEAT_STATUS_DEV)
    }

    // ── Fridge carved out of banned dev 1023, validated 2026-06-29 ────────────
    @Test fun `fridge fids are carved out of banned dev 1023`() {
        assertTrue(
            "fridge mode fid must be carved out of dev 1023 ban",
            (1023 to 850427920) in WriteAllowlist.BANNED_DEV_FID_EXCEPTIONS,
        )
        assertTrue(
            "fridge temp fid must be carved out of dev 1023 ban",
            (1023 to 850427928) in WriteAllowlist.BANNED_DEV_FID_EXCEPTIONS,
        )
        val al = WriteAllowlist.loadProduction { "{}" }
        val mode = al.find("fridge_mode")
        assertNotNull(mode); assertEquals(1023, mode!!.dev); assertTrue(mode.validated)
        assertEquals(1, mode.valueMin); assertEquals(3, mode.valueMax)
        val cool = al.find("fridge_temp_cool")
        assertNotNull(cool); assertEquals(13, cool!!.valueMin); assertEquals(25, cool.valueMax)
        val heat = al.find("fridge_temp_heat")
        assertNotNull(heat); assertEquals(35, heat!!.valueMin); assertEquals(50, heat.valueMax)
    }

    // ── Steering wheel heat: dev 1023 carve-out for the write fid only, unvalidated ──
    @Test fun `steering heat write fid is the only new dev 1023 carve-out`() {
        assertTrue((1023 to 944767029) in WriteAllowlist.BANNED_DEV_FID_EXCEPTIONS)
        assertTrue(WriteAllowlist.isBanned(1023, WriteAllowlist.STEERING_HEAT_STATE_FID))
        assertTrue(WriteAllowlist.isBanned(1023, 1116733496))
        assertFalse(WriteAllowlist.isBanned(1023, 944767029))
    }

    @Test fun `steering heat entries are dev 1023 unvalidated and override the competitor`() {
        val fixture = """
            {
              "steering_heat_on": { "featureId": 944767029, "deviceType": 1000, "value": 2 },
              "steering_heat_off": { "featureId": 944767029, "deviceType": 1000, "value": 1 },
              "wheel_heat_on": { "featureId": 944767029, "deviceType": 1000, "value": 2 },
              "wheel_heat_off": { "featureId": 944767029, "deviceType": 1000, "value": 1 }
            }
        """.trimIndent()
        val al = WriteAllowlist.loadProduction { fixture }
        for ((name, value) in listOf("steering_heat_on" to 2, "steering_heat_off" to 1)) {
            val e = al.find(name) ?: error("missing $name")
            assertEquals("$name dev", 1023, e.dev)
            assertEquals(944767029, e.writeFid)
            assertNull("$name must not read back inline", e.readbackFid)
            assertEquals(value, e.valueMin); assertEquals(value, e.valueMax)
            assertEquals("climate", e.category)
            assertFalse("$name must be unvalidated", e.validated)
        }
        // The competitor's dev=1000 pair stays as the fallback channel.
        assertEquals(1000, al.find("wheel_heat_on")!!.dev)
        assertEquals(1000, al.find("wheel_heat_off")!!.dev)
    }

    // ── HUD master switch (#292): dev 1023 carve-out for the write fid, values 1 and 2 only ──
    @Test fun `hud switch write fid is carved out, its status and config fids stay banned`() {
        assertFalse(WriteAllowlist.isBanned(1023, 1276174371))
        assertTrue(WriteAllowlist.isBanned(1023, WriteAllowlist.HUD_SWITCH_STATUS_FID))
        assertTrue(WriteAllowlist.isBanned(1023, WriteAllowlist.HUD_CONFIG_FID))
    }

    @Test fun `hud entries are dev 1023 unvalidated 1 on and 2 off`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        for ((name, value) in listOf("hud_on" to 1, "hud_off" to 2)) {
            val e = al.find(name) ?: error("missing $name")
            assertEquals(1023, e.dev)
            assertEquals(1276174371, e.writeFid)
            assertNull("$name is read back by its channel, not inline", e.readbackFid)
            assertEquals(value, e.valueMin); assertEquals(value, e.valueMax)
            assertFalse("$name must be unvalidated", e.validated)
        }
    }

    @Test fun `no other hud switch value opens up, whatever the source`() {
        val fixture = """
            {
              "hud_any": { "featureId": 1276174371, "deviceType": 1023 },
              "hud_three": { "featureId": 1276174371, "deviceType": 1023, "value": 3 },
              "hud_on_competitor": { "featureId": 1276174371, "deviceType": 1023, "value": 1 }
            }
        """.trimIndent()
        val al = WriteAllowlist.loadProduction { fixture }
        assertNull(al.find("hud_any"))
        assertNull(al.find("hud_three"))
        assertNotNull(al.find("hud_on_competitor"))
        val values = al.allEntries().filter { it.dev == 1023 && it.writeFid == 1276174371 }.map { it.valueMin }.toSet()
        assertEquals(setOf(1, 2), values)
    }

    // ── Spoiler up/down: dev 1023 carve-out for the command fid, values 1 and 2 only ──
    @Test fun `spoiler command fid is carved out, its status config and position fids stay banned`() {
        assertFalse(WriteAllowlist.isBanned(WriteAllowlist.SPOILER_DEV, WriteAllowlist.SPOILER_CMD_FID))
        for (fid in listOf(
            WriteAllowlist.SPOILER_STATUS_FID, WriteAllowlist.SPOILER_CONFIG_FID,
            WriteAllowlist.SPOILER_POSITION_FID, 1276182580,
        )) assertTrue("fid=$fid", WriteAllowlist.isBanned(1023, fid))
    }

    @Test fun `spoiler entries are dev 1023 unvalidated 1 up and 2 down`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        for ((name, value) in listOf("spoiler_up" to 1, "spoiler_down" to 2)) {
            val e = al.find(name) ?: error("missing $name")
            assertEquals(1023, e.dev)
            assertEquals(1276182582, e.writeFid)
            assertEquals(value, e.valueMin); assertEquals(value, e.valueMax)
            assertFalse("$name must be unvalidated", e.validated)
        }
    }

    @Test fun `no other spoiler value opens up, whatever the source`() {
        val fixture = """
            {
              "spoiler_any": { "featureId": 1276182582, "deviceType": 1023 },
              "spoiler_zero": { "featureId": 1276182582, "deviceType": 1023, "value": 0 },
              "spoiler_three": { "featureId": 1276182582, "deviceType": 1023, "value": 3 },
              "spoiler_range": { "featureId": 1276182582, "deviceType": 1023, "valueMin": 1, "valueMax": 2 }
            }
        """.trimIndent()
        val al = WriteAllowlist.loadProduction { fixture }
        for (name in listOf("spoiler_any", "spoiler_zero", "spoiler_three", "spoiler_range")) assertNull(name, al.find(name))
        val values = al.allEntries().filter { it.dev == 1023 && it.writeFid == 1276182582 }.map { it.valueMin }.toSet()
        assertEquals(setOf(1, 2), values)
    }

    // ── Battery warm-up (#311): dev 1009 carve-out for the write fid, values 1 and 2 only ──
    @Test fun `battery preheat write fid is the only dev 1009 carve-out, its read fids stay banned`() {
        assertFalse(WriteAllowlist.isBanned(1009, 1324617774))
        assertEquals(
            setOf(1324617774),
            WriteAllowlist.BANNED_DEV_FID_EXCEPTIONS.filter { it.first == 1009 }.map { it.second }.toSet(),
        )
        for (fid in listOf(
            WriteAllowlist.BATTERY_PREHEAT_STATUS_FID, WriteAllowlist.BATTERY_PREHEAT_PERMIT_FID,
            WriteAllowlist.BATTERY_PREHEAT_CONFIG_FID, WriteAllowlist.CHARGE_GUN_STATE_FID,
        )) assertTrue("fid=$fid", WriteAllowlist.isBanned(1009, fid))
    }

    @Test fun `battery preheat entries are dev 1009 unvalidated 1 on and 2 off`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        for ((name, value) in listOf("battery_preheat_on" to 1, "battery_preheat_off" to 2)) {
            val e = al.find(name) ?: error("missing $name")
            assertEquals(1009, e.dev)
            assertEquals(1324617774, e.writeFid)
            assertNull("$name is read back by its channel, not inline", e.readbackFid)
            assertEquals(value, e.valueMin); assertEquals(value, e.valueMax)
            assertFalse("$name must be unvalidated", e.validated)
        }
    }

    @Test fun `no other battery preheat value opens up, whatever the source`() {
        val fixture = """
            {
              "preheat_any": { "featureId": 1324617774, "deviceType": 1009 },
              "preheat_three": { "featureId": 1324617774, "deviceType": 1009, "value": 3 },
              "charge_other": { "featureId": 1276145714, "deviceType": 1009, "value": 1 }
            }
        """.trimIndent()
        val al = WriteAllowlist.loadProduction { fixture }
        assertNull(al.find("preheat_any"))
        assertNull(al.find("preheat_three"))
        assertNull("the rest of dev 1009 stays banned", al.find("charge_other"))
        val values = al.allEntries().filter { it.dev == 1009 }.map { it.writeFid to it.valueMin }.toSet()
        assertEquals(setOf(1324617774 to 1, 1324617774 to 2), values)
    }

    // ── Task 4: competitor dev=1001 fallback seat entries in CANDIDATE_UNVALIDATED ──
    @Test fun `seat fallback entries are dev 1001 range 1 to 6 unvalidated`() {
        val al = WriteAllowlist(
            (WriteAllowlist.LIVE_VALIDATED + WriteAllowlist.CANDIDATE_UNVALIDATED)
                .associateBy { it.actionName.lowercase() }
        )
        for (name in listOf(
            "driver_seat_heat_fallback", "driver_seat_vent_fallback",
            "passenger_seat_heat_fallback", "passenger_seat_vent_fallback",
        )) {
            val e = al.find(name) ?: error("missing $name")
            assertEquals(1001, e.dev)
            assertEquals(1, e.valueMin)
            assertEquals(6, e.valueMax)
            assertEquals("seats", e.category)
            assertFalse(e.validated)
        }
        // Guard T4: pin exact writeFid values so a heat↔vent fid swap is caught
        assertEquals(1125122068, al.find("driver_seat_heat_fallback")!!.writeFid)
        assertEquals(1125122064, al.find("driver_seat_vent_fallback")!!.writeFid)
        assertEquals(1125122076, al.find("passenger_seat_heat_fallback")!!.writeFid)
        assertEquals(1125122072, al.find("passenger_seat_vent_fallback")!!.writeFid)
    }

    // ── #79: window CTRL channel (the only window family DiLink 3.0 exposes) ──
    @Test fun `window ctrl entries cover all four doors with range 1 to 5`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        val expected = mapOf(
            "window_driver_ctrl" to 1125122104,
            "window_passenger_ctrl" to 1125122107,
            "window_rear_left_ctrl" to 1125122112,
            "window_rear_right_ctrl" to 1125122115,
        )
        for ((name, fid) in expected) {
            val e = al.find(name) ?: error("missing $name")
            assertEquals("$name dev", 1001, e.dev)
            assertEquals("$name fid", fid, e.writeFid)
            assertEquals("$name valueMin", 1, e.valueMin)
            assertEquals("$name valueMax", 5, e.valueMax)
            assertEquals("$name category", "windows", e.category)
        }
        // The whole family is unvalidated: the front fids were live-confirmed on Leopard 3
        // only for values 1/2, which is narrower than the declared 1..5 range, and the rear
        // fids are no-ops there. A DiLink 3.0 field report has to cover the range.
        for (name in expected.keys) {
            assertFalse("$name must not claim live validation", al.find(name)!!.validated)
        }
    }

    // ── #64: rear open/close, the twins of the live-validated front short-form ──
    @Test fun `window open and close entries cover all four doors`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        val fids = mapOf(
            "window_driver" to 1125122104,
            "window_passenger" to 1125122107,
            "window_rear_left" to 1125122112,
            "window_rear_right" to 1125122115,
        )
        for ((door, fid) in fids) {
            val open = al.find("${door}_open") ?: error("missing ${door}_open")
            val close = al.find("${door}_close") ?: error("missing ${door}_close")
            assertEquals("${door}_open dev", 1001, open.dev)
            assertEquals("${door}_open fid", fid, open.writeFid)
            assertEquals("${door}_open valueMin", 1, open.valueMin)
            assertEquals("${door}_open valueMax", 1, open.valueMax)
            assertEquals("${door}_open category", "windows", open.category)
            assertEquals("${door}_close dev", 1001, close.dev)
            assertEquals("${door}_close fid", fid, close.writeFid)
            assertEquals("${door}_close valueMin", 2, close.valueMin)
            assertEquals("${door}_close valueMax", 2, close.valueMax)
            assertEquals("${door}_close category", "windows", close.category)
        }
        // All four doors are live-confirmed on Leopard 3 (rear pair on-car 2026-09-10).
        for (name in listOf(
            "window_rear_left_open", "window_rear_left_close",
            "window_rear_right_open", "window_rear_right_close",
        )) {
            assertTrue("$name is live-validated", al.find(name)!!.validated)
        }
    }

    // ── Drive mode: dev 1023 carve-out for one fid and nine single values ─────
    @Test fun `drive mode write fid is the only drive mode carve-out on dev 1023`() {
        assertFalse(WriteAllowlist.isBanned(1023, 1276260400))
        // The readback, flag and dev=1006 fids stay banned.
        assertTrue(WriteAllowlist.isBanned(1023, WriteAllowlist.DRIVE_MODE_TARGET_FID))
        assertTrue(WriteAllowlist.isBanned(1023, 1219518496))
        assertTrue(WriteAllowlist.isBanned(1006, 734003229))
        assertTrue(WriteAllowlist.isBanned(1006, 555745294))
        val dev1023 = WriteAllowlist.BANNED_DEV_FID_EXCEPTIONS.filter { it.first == 1023 }.map { it.second }.toSet()
        assertEquals(setOf(1330643002, 1069547536, 850427920, 850427928, 944767029, 1276256274, 1276260400, 1276174371, 1276182582, 1276182596, 1330642972), dev1023)
    }

    @Test fun `drive mode entries are single allowed values, rock unvalidated`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        val entries = al.allEntries().filter { it.dev == 1023 && it.writeFid == 1276260400 }
        assertEquals(setOf(1, 2, 3, 4, 5, 6, 7, 8, 21), entries.map { it.valueMin }.toSet())
        for (e in entries) {
            assertEquals(e.actionName, e.valueMin, e.valueMax)
            assertEquals(e.actionName, "drive_mode", e.category)
            assertEquals(e.actionName, e.actionName != "drive_mode_rock", e.validated)
        }
        assertEquals("live-leopard3-2026-09-27", al.find("drive_mode_eco")!!.source)
    }

    @Test fun `no other drive mode value opens up, whatever the source`() {
        // Competitor JSON cannot add 19 CUSTOM, 23 TRACTION, 255 EXIT or a value-less range.
        val fixture = """
            {
              "drive_custom":   { "featureId": 1276260400, "deviceType": 1023, "value": 19 },
              "drive_traction": { "featureId": 1276260400, "deviceType": 1023, "value": 23 },
              "drive_exit":     { "featureId": 1276260400, "deviceType": 1023, "value": 255 },
              "drive_any":      { "featureId": 1276260400, "deviceType": 1023 },
              "drive_eco_dup":  { "featureId": 1276260400, "deviceType": 1023, "value": 2 }
            }
        """.trimIndent()
        val al = WriteAllowlist.loadProduction { fixture }
        assertNull(al.find("drive_custom"))
        assertNull(al.find("drive_traction"))
        assertNull(al.find("drive_exit"))
        assertNull(al.find("drive_any"))
        assertNotNull(al.find("drive_eco_dup"))
        val allowed = setOf(1, 2, 3, 4, 5, 6, 7, 8, 21)
        for (e in al.allEntries().filter { it.dev == 1023 && it.writeFid == 1276260400 }) {
            assertTrue(e.actionName, e.valueMin == e.valueMax && e.valueMin in allowed)
        }
        // A ranged entry is refused too, even when its bounds are allowed values.
        assertFalse(WriteAllowlist.valuesAllowed(
            WriteEntry("x", 1023, 1276260400, null, 1, 3, "drive_mode", false, "test")))
    }

    // ── Dim 6, Test 6: LIVE_VALIDATED has no duplicate actionName ────────────
    @Test fun `LIVE_VALIDATED has no duplicate actionName case-insensitive`() {
        val liveKeys = WriteAllowlist.LIVE_VALIDATED.map { it.actionName.lowercase() }
        assertEquals(
            "LIVE_VALIDATED must have no duplicate actionName (case-insensitive)",
            liveKeys.distinct().size,
            liveKeys.size,
        )
    }

    // ── Guard 1: loadProduction folds CANDIDATE_UNVALIDATED fallback entries in ─
    // Exercises the runtime code path (loadProduction, not a direct LIVE+CANDIDATE map).
    // If the CANDIDATE_UNVALIDATED fold-in block is ever removed from loadProduction,
    // this test catches it before the Song Plus fallback silently dies at runtime.
    @Test fun `loadProduction includes seat fallback entries`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        for (name in listOf(
            "driver_seat_heat_fallback", "driver_seat_vent_fallback",
            "passenger_seat_heat_fallback", "passenger_seat_vent_fallback",
        )) {
            val e = al.find(name)
            assertNotNull("$name must be present after loadProduction fold-in", e)
            assertEquals("$name must be dev 1001", 1001, e!!.dev)
            assertEquals("$name valueMin must be 1", 1, e.valueMin)
            assertEquals("$name valueMax must be 6", 6, e.valueMax)
            assertFalse("$name must be unvalidated", e.validated)
        }
        assertEquals(1125122068, al.find("driver_seat_heat_fallback")!!.writeFid)
        assertEquals(1125122064, al.find("driver_seat_vent_fallback")!!.writeFid)
        assertEquals(1125122076, al.find("passenger_seat_heat_fallback")!!.writeFid)
        assertEquals(1125122072, al.find("passenger_seat_vent_fallback")!!.writeFid)
    }

    // ── Window target reset: 255 exists only as the release of a percent write ──
    private val percentActions = listOf(
        "window_driver_pos", "window_passenger_pos", "window_rear_left_pos", "window_rear_right_pos",
    )

    private fun productionWithAsset(): WriteAllowlist {
        val root = generateSequence(File(".").canonicalFile) { it.parentFile }
            .first { File(it, "app/src/main/assets/competitor-actions.json").exists() }
        return WriteAllowlist.loadProduction { File(root, "app/src/main/assets/competitor-actions.json").readText() }
    }

    @Test fun `each window percent entry has a reset of 255 on its own fid`() {
        val al = productionWithAsset()
        for (name in percentActions) {
            val entry = al.find(name)!!
            val reset = WriteAllowlist.percentResetFor(entry)
            assertNotNull("$name must have a reset", reset)
            assertEquals(entry.dev, reset!!.dev)
            assertEquals(entry.writeFid, reset.writeFid)
            assertEquals(255, reset.valueMin)
            assertEquals(255, reset.valueMax)
        }
    }

    @Test fun `no other entry has a reset`() {
        val al = productionWithAsset()
        for (entry in al.allEntries().filter { it.actionName.lowercase() !in percentActions }) {
            assertNull("${entry.actionName} must have no reset", WriteAllowlist.percentResetFor(entry))
        }
    }

    @Test fun `255 is not writable on a window percent fid through any allowlist entry`() {
        val al = productionWithAsset()
        val percentFids = percentActions.map { al.find(it)!!.dev to al.find(it)!!.writeFid }.toSet()
        for (entry in al.allEntries().filter { (it.dev to it.writeFid) in percentFids }) {
            assertFalse("${entry.actionName} accepts 255", 255 in entry.valueMin..entry.valueMax)
        }
        for (name in percentActions) assertNull(al.find("${name}_reset"))
    }

    @Test fun `no translator command resolves to 255 on a window`() {
        assertTrue(CommandTranslator.allResolved().none { it.actionName.startsWith("window") && it.value == 255 })
    }

    // ── #362: sunshade half/stop = values 3/4 on fid 1125122060, like the sunroof pair on ...056 ──
    @Test fun `sunshade half and stop are dev 1001 fid 1125122060 values 3 and 4 unvalidated`() {
        val al = WriteAllowlist(
            (WriteAllowlist.LIVE_VALIDATED + WriteAllowlist.CANDIDATE_UNVALIDATED)
                .associateBy { it.actionName.lowercase() }
        )
        for ((name, v) in listOf("sunshade_half" to 3, "sunshade_stop" to 4)) {
            val e = al.find(name) ?: error("missing $name")
            assertEquals(1001, e.dev)
            assertEquals(1125122060, e.writeFid)
            assertEquals(v, e.valueMin)
            assertEquals(v, e.valueMax)
            assertEquals("sunshade", e.category)
            assertFalse("$name must not claim live validation", e.validated)
            assertTrue(WriteAllowlist.valuesAllowed(e))
        }
        // The open/close pair stays live-validated.
        assertTrue(al.find("sunshade_open")!!.validated)
        assertTrue(al.find("sunshade_close")!!.validated)
    }

    @Test fun `loadProduction includes the sunshade half and stop entries`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        for (name in listOf("sunshade_half", "sunshade_stop")) {
            assertNotNull("$name missing from production", al.find(name))
        }
    }

    // ── Rear seat heat (#327): dev=1001 candidates, no dev=1023 write ─────────
    @Test fun `rear seat heat entries are unvalidated dev 1001 candidates`() {
        val allowlist = WriteAllowlist.loadProduction { "{}" }
        for ((name, fid) in listOf("rear_left_seat_heat" to 1125122091, "rear_right_seat_heat" to 1125122099)) {
            val e = allowlist.find(name)
            assertNotNull(name, e)
            assertEquals(name, 1001, e!!.dev)
            assertEquals(name, fid, e.writeFid)
            assertEquals(name, 1, e.valueMin)
            assertEquals(name, 3, e.valueMax)
            assertEquals(name, "seats", e.category)
            assertFalse(name, e.validated)
        }
    }

    @Test fun `nothing writes the rear seat fids on dev 1023`() {
        val allowlist = WriteAllowlist.loadProduction { "{}" }
        val fids = setOf(1125122091, 1125122099, 1214251019, 1214251027)
        assertTrue(allowlist.allEntries().none { it.dev == 1023 && it.writeFid in fids })
        assertTrue(WriteAllowlist.isBanned(1023, 1125122091))
    }

    // ── #531: Tang DM DiLink 3.0 doors_unlock / doors_lock fid=383 only via catalog ──
    @Test fun `issue 531 - resolveEntry uses fid 383 only with matching catalog confirmation`() {
        val allowlist = WriteAllowlist.loadProduction { "{}" }
        val parse = { name: String ->
            FidCatalog.parse(javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().readText())
        }
        val tang = parse("fid-catalog-tang-dm-531.txt")
        for (action in listOf("doors_unlock", "doors_lock")) {
            val resolved = WriteAllowlist.resolveEntry(allowlist.find(action)!!, tang)
            assertEquals(1001, resolved.dev); assertEquals(383, resolved.writeFid)
        }
        val unapproved = FidCatalog(mapOf("Bodywork.BODYWORK_FOUR_DOOR_SET" to 999), mapOf("BODYWORK" to 1001))
        for (catalog in listOf(null, parse("fid-catalog-leopard3.txt"), unapproved)) {
            assertEquals(1276141590, WriteAllowlist.resolveEntry(allowlist.find("doors_unlock")!!, catalog).writeFid)
            assertEquals(1276141590, WriteAllowlist.resolveEntry(allowlist.find("doors_lock")!!, catalog).writeFid)
        }
        val sunroof = allowlist.find("sunroof_open")!!
        assertEquals(sunroof, WriteAllowlist.resolveEntry(sunroof, tang))
    }

    @Test fun `loadProduction parses lazily exactly once under concurrent access with identical banned filtering`() {
        val readCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val fixture = """
            {
              "safe_lazy_action": { "featureId": 1125122104, "deviceType": 1001, "value": 1 },
              "banned_lazy_action": { "featureId": 999999999, "deviceType": 1014, "value": 1 }
            }
        """.trimIndent()
        val allowlist = WriteAllowlist.loadProduction {
            readCalls.incrementAndGet()
            fixture
        }
        assertEquals("assetReader must not run before first lookup", 0, readCalls.get())

        val threads = 16
        val startGate = java.util.concurrent.CountDownLatch(1)
        val doneGate = java.util.concurrent.CountDownLatch(threads)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        repeat(threads) { idx ->
            Thread {
                try {
                    startGate.await()
                    if (idx % 2 == 0) {
                        assertNotNull(allowlist.find("safe_lazy_action"))
                        assertNull(allowlist.find("banned_lazy_action"))
                    } else {
                        val entries = allowlist.allEntries()
                        assertTrue(entries.any { it.actionName == "safe_lazy_action" })
                        assertTrue(entries.none { it.actionName == "banned_lazy_action" })
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    doneGate.countDown()
                }
            }.start()
        }
        startGate.countDown()
        assertTrue(doneGate.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("concurrent lazy init errors: $errors", errors.isEmpty())
        assertEquals("assetReader must be invoked exactly once across all threads", 1, readCalls.get())
    }
}
