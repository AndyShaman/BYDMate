package com.bydmate.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DumpDiagnosticsTest {

    @Test
    fun `LogRecorder startArgs includes notification listeners and ThemeMode tags`() {
        val args = LogRecorder.startArgs(1_700_000_000_000L).toList()

        assertTrue(args.contains("NotificationManagerService:W"))
        assertTrue(args.contains("ManagedServices:W"))
        assertTrue(args.contains("ThemeMode:*"))
    }

    @Test
    fun `shouldCollectA11yDump returns false when connected and framework bound`() {
        val component = "com.bydmate.app/com.bydmate.app.cluster.SteeringWheelKeyService"

        assertFalse(
            DumpDiagnostics.shouldCollectA11yDump(
                connected = true,
                frameworkBound = true,
                secureSetting = component,
                ourComponent = component,
            ),
        )
    }

    @Test
    fun `shouldCollectA11yDump returns false when disabled everywhere`() {
        val component = "com.bydmate.app/com.bydmate.app.cluster.SteeringWheelKeyService"

        assertFalse(
            DumpDiagnostics.shouldCollectA11yDump(
                connected = false,
                frameworkBound = false,
                secureSetting = null,
                ourComponent = component,
            ),
        )
        assertFalse(
            DumpDiagnostics.shouldCollectA11yDump(
                connected = false,
                frameworkBound = false,
                secureSetting = "com.other.app/.OtherService:com.another/.Svc",
                ourComponent = component,
            ),
        )
    }

    @Test
    fun `shouldCollectA11yDump returns true on connected vs frameworkBound desync`() {
        val component = "com.bydmate.app/com.bydmate.app.cluster.SteeringWheelKeyService"

        assertTrue(
            DumpDiagnostics.shouldCollectA11yDump(
                connected = false,
                frameworkBound = true,
                secureSetting = null,
                ourComponent = component,
            ),
        )
        assertTrue(
            DumpDiagnostics.shouldCollectA11yDump(
                connected = true,
                frameworkBound = false,
                secureSetting = null,
                ourComponent = component,
            ),
        )
    }

    @Test
    fun `shouldCollectA11yDump matches full and short component names in secure setting`() {
        val fullComponent = "com.bydmate.app/com.bydmate.app.cluster.SteeringWheelKeyService"
        val shortComponent = "com.bydmate.app/.cluster.SteeringWheelKeyService"

        assertTrue(
            DumpDiagnostics.shouldCollectA11yDump(
                connected = false,
                frameworkBound = false,
                secureSetting = "com.other/.Svc:$fullComponent",
                ourComponent = fullComponent,
            ),
        )
        assertTrue(
            DumpDiagnostics.shouldCollectA11yDump(
                connected = false,
                frameworkBound = false,
                secureSetting = "$shortComponent:com.other/.Svc",
                ourComponent = fullComponent,
            ),
        )
        assertTrue(
            DumpDiagnostics.shouldCollectA11yDump(
                connected = false,
                frameworkBound = false,
                secureSetting = fullComponent,
                ourComponent = shortComponent,
            ),
        )
    }

    @Test
    fun `filterInputDevices keeps key and steering devices and drops touch, gsensor, and zero-key blocks`() {
        val raw = """
            I: Bus=0018 Vendor=04f3 Product=2a1c Version=0100
            N: Name="elan_ts"
            P: Phys=i2c-0
            S: Sysfs=/devices/platform/i2c-0/input/input0
            H: Handlers=event0
            B: PROP=2
            B: EV=b
            B: ABS=661800001000003

            I: Bus=0018 Vendor=0001 Product=0001 Version=0100
            N: Name="gsensor_lis3dh"
            S: Sysfs=/devices/platform/gsensor/input/input1
            H: Handlers=event1
            B: EV=9
            B: ABS=7

            I: Bus=0019 Vendor=0001 Product=0001 Version=0100
            N: Name="gpio-keys"
            P: Phys=gpio-keys/input0
            S: Sysfs=/devices/platform/gpio-keys/input/input2
            H: Handlers=kbd event2
            B: EV=3
            B: KEY=1c0000 0 0

            I: Bus=0000 Vendor=0000 Product=0000 Version=0000
            N: Name="byd_steering_wheel"
            S: Sysfs=/devices/virtual/input/input3
            H: Handlers=event3
            B: EV=3
            B: KEY=0 0 0

            I: Bus=0000 Vendor=0000 Product=0000 Version=0000
            N: Name="msm8953-snd-card Headset Jack"
            S: Sysfs=/devices/platform/sound/input/input4
            H: Handlers=event4
            B: EV=21
            B: KEY=0 0 0
            B: SW=40
        """.trimIndent()

        val result = DumpDiagnostics.filterInputDevices(raw)

        assertEquals(2, result.size)
        assertTrue(result[0], result[0].contains("name=\"gpio-keys\""))
        assertTrue(result[0], result[0].contains("bus=0019"))
        assertTrue(result[0], result[0].contains("handlers=kbd event2"))
        assertTrue(result[0], result[0].contains("key=1c0000 0 0"))
        assertTrue(result[1], result[1].contains("name=\"byd_steering_wheel\""))
        assertTrue(result.all { it.length <= 220 })
    }

    @Test
    fun `filterInputDevices caps at maxDevices and appends overflow count`() {
        val raw = (1..5).joinToString("\n\n") { idx ->
            """
                I: Bus=0019 Vendor=0001 Product=000$idx Version=0100
                N: Name="gpio-key-$idx"
                H: Handlers=kbd event$idx
                B: KEY=100 0
            """.trimIndent()
        }

        val result = DumpDiagnostics.filterInputDevices(raw, maxDevices = 3)

        assertEquals(4, result.size)
        assertTrue(result[0].contains("name=\"gpio-key-1\""))
        assertTrue(result[2].contains("name=\"gpio-key-3\""))
        assertEquals("... (+2 more)", result[3])
    }

    @Test
    fun `filterInputDevices defaults to 12 devices and returns empty for blank input`() {
        assertEquals(12, DumpDiagnostics.DEFAULT_MAX_INPUT_DEVICES)
        assertEquals(emptyList<String>(), DumpDiagnostics.filterInputDevices("   \n\t  "))

        val raw = (1..14).joinToString("\n\n") { idx ->
            """
                I: Bus=0019 Vendor=0001 Product=0001 Version=0100
                N: Name="steering-btn-$idx"
                H: Handlers=event$idx
                B: KEY=1 0
            """.trimIndent()
        }

        val result = DumpDiagnostics.filterInputDevices(raw)

        assertEquals(13, result.size)
        assertEquals("... (+2 more)", result.last())
    }

    @Test
    fun `filterInputDevices caps single line length to 220 chars`() {
        val longKey = "f".repeat(300)
        val raw = """
            I: Bus=0003 Vendor=1234 Product=5678 Version=0111
            N: Name="very-long-hid-consumer-remote-control-device-name-${"x".repeat(80)}"
            H: Handlers=kbd event0 event1 event2 event3
            B: KEY=$longKey
        """.trimIndent()

        val result = DumpDiagnostics.filterInputDevices(raw)

        assertEquals(1, result.size)
        assertTrue("line length was ${result[0].length}", result[0].length <= 220)
    }

    @Test
    fun `parsePidofOutput parses sorted distinct positive pids`() {
        assertEquals(
            listOf(1234, 4321),
            DumpDiagnostics.parsePidofOutput("4321 1234 4321"),
        )
        assertEquals(
            listOf(42, 99),
            DumpDiagnostics.parsePidofOutput("  99  0 -5 abc 42 \n 99  "),
        )
        assertEquals(emptyList<Int>(), DumpDiagnostics.parsePidofOutput("  \n "))
    }

    @Test
    fun `formatProcessMemoryLine formats single, multi-pid, and null memory values`() {
        assertEquals(
            "process: pid=1234 running_pids=1234 multi_pid=false pss_mb=150 ram_avail_mb=4096/12288 low_mem=false",
            DumpDiagnostics.formatProcessMemoryLine(
                myPid = 1234,
                runningPids = listOf(1234),
                totalPssKb = 153600,
                availMemMb = 4096L,
                totalMemMb = 12288L,
                lowMemory = false,
            ),
        )

        val pids = DumpDiagnostics.parsePidofOutput("4321 1234 4321")
        assertEquals(
            "process: pid=4321 running_pids=1234,4321 multi_pid=true pss_mb=200 ram_avail_mb=1024/12288 low_mem=true",
            DumpDiagnostics.formatProcessMemoryLine(
                myPid = 4321,
                runningPids = pids,
                totalPssKb = 204800,
                availMemMb = 1024L,
                totalMemMb = 12288L,
                lowMemory = true,
            ),
        )

        assertEquals(
            "process: pid=100 running_pids=100 multi_pid=false pss_mb=? ram_avail_mb=?/? low_mem=?",
            DumpDiagnostics.formatProcessMemoryLine(
                myPid = 100,
                runningPids = emptyList(),
                totalPssKb = null,
                availMemMb = null,
                totalMemMb = null,
                lowMemory = null,
            ),
        )
    }

    @Test
    fun `filterA11yDumpsys keeps key accessibility lines and SteeringWheelKeyService block`() {
        val a11yDump = """
            ACCESSIBILITY MANAGER (dumpsys accessibility)
              User state[0]:
                Is touch exploration enabled: false
                Enabled services:{com.bydmate.app/.cluster.SteeringWheelKeyService}
                Bound services:{Service[label=BYDMate, feedbackType[FEEDBACK_GENERIC]]}
                Crashed services:{}
                Other unrelated line
        """.trimIndent()

        val servicesDump = """
            ACTIVITY MANAGER SERVICES (dumpsys activity services)
              User 0 active services:
              * ServiceRecord{abc123 u0 com.bydmate.app/.service.TrackingService}
                app=ProcessRecord{111 1234:com.bydmate.app/u0a100}
              * ServiceRecord{def456 u0 com.bydmate.app/.cluster.SteeringWheelKeyService}
                intent={act=android.accessibilityservice.AccessibilityService cmp=com.bydmate.app/.cluster.SteeringWheelKeyService}
                packageName=com.bydmate.app
                createTime=-10m0s0ms startingBgTimeout=--
        """.trimIndent()

        val lines = DumpDiagnostics.filterA11yDumpsys(a11yDump, servicesDump)

        assertTrue(lines.any { it == "a11y: User state[0]:" })
        assertTrue(lines.any { it.startsWith("a11y: Enabled services:{") })
        assertTrue(lines.any { it.startsWith("a11y: Bound services:{") })
        assertFalse(lines.any { it.contains("Other unrelated line") })
        assertFalse(lines.any { it.contains("TrackingService") })
        assertTrue(lines.any { it.startsWith("am: * ServiceRecord{def456") && it.contains("SteeringWheelKeyService") })
        assertTrue(lines.any { it == "am: packageName=com.bydmate.app" })
    }

    @Test
    fun `filterA11yDumpsys handles missing SteeringWheelKeyService and enforces line limits`() {
        val longByDmateLine = "   bydmate " + "z".repeat(300)
        val a11yDump = (1..20).joinToString("\n") { idx ->
            if (idx == 1) longByDmateLine else "  User state[$idx]: bydmate entry"
        }
        val servicesDump = """
            ACTIVITY MANAGER SERVICES (dumpsys activity services)
              (nothing)
        """.trimIndent()

        val lines = DumpDiagnostics.filterA11yDumpsys(a11yDump, servicesDump)
        val a11yLines = lines.filter { it.startsWith("a11y: ") }
        val amLines = lines.filter { it.startsWith("am: ") }

        assertEquals(16, a11yLines.size)
        assertTrue(a11yLines[0].removePrefix("a11y: ").length <= 260)
        assertEquals(listOf("am: (no ServiceRecord for SteeringWheelKeyService)"), amLines)
    }

    @Test
    fun `filterA11yDumpsys caps SteeringWheelKeyService block at 30 lines`() {
        val servicesDump = buildString {
            appendLine("* ServiceRecord{def456 u0 com.bydmate.app/.cluster.SteeringWheelKeyService}")
            for (i in 1..40) {
                appendLine("    detail_line_$i")
            }
        }

        val lines = DumpDiagnostics.filterA11yDumpsys("", servicesDump)
        val amLines = lines.filter { it.startsWith("am: ") }

        assertEquals(30, amLines.size)
        assertTrue(amLines.first().contains("SteeringWheelKeyService"))
        assertEquals("am: detail_line_29", amLines.last())
    }
}
