package com.bydmate.app.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SupportSummaryBuilderTest {

    private fun sampleInput(
        deviceLabel: String = "BYD DiLink 5.0 (qti)",
        vehicleModelLabel: String? = "Leopard 3",
        adbStatusLabel: String = "daemon_ok",
        serviceStatuses: Map<String, Boolean> = mapOf(
            "tracking" to true,
            "voice" to false,
            "hud" to true,
        ),
    ) = SupportSummaryInput(
        appVersion = "4.5.0",
        androidRelease = "12",
        sdkInt = 32,
        deviceLabel = deviceLabel,
        vehicleModelLabel = vehicleModelLabel,
        vehicleKindLabel = "EV",
        themeModeKey = "dark",
        widgetModeKey = "compact",
        adbStatusLabel = adbStatusLabel,
        serviceStatuses = serviceStatuses,
        activeRulesCount = 4,
        language = "ru",
        fontScale = 1.15f,
    )

    @Test
    fun `build produces structured multi-line summary with key fields and no PII`() {
        val summary = SupportSummaryBuilder.build(sampleInput())

        assertTrue("Expected multi-line output", summary.lines().size >= 5)
        for (expected in listOf("4.5.0", "12", "32", "Leopard 3", "EV", "dark", "compact", "daemon_ok", "4", "ru")) {
            assertTrue("Missing '$expected' in summary:\n$summary", summary.contains(expected))
        }
        for (service in listOf("tracking", "voice", "hud")) {
            assertTrue("Missing service '$service' in summary:\n$summary", summary.contains(service))
        }
        assertFalse("Normal summary must pass PII check", SupportSummaryBuilder.containsPotentialPii(summary))

        val toggled = SupportSummaryBuilder.build(
            sampleInput(serviceStatuses = mapOf("tracking" to false, "voice" to true, "hud" to false)),
        )
        assertNotEquals(summary, toggled)
    }

    @Test
    fun `build handles null vehicleModelLabel cleanly without PII`() {
        val summary = SupportSummaryBuilder.build(sampleInput(vehicleModelLabel = null))

        assertTrue(summary.isNotBlank())
        assertTrue(summary.contains("EV"))
        assertFalse(SupportSummaryBuilder.containsPotentialPii(summary))
    }

    @Test
    fun `containsPotentialPii detects VIN, GPS coords, tokens, URLs, emails, and private terms`() {
        val leakySamples = listOf(
            "VIN: LGXCE4CB4S0123456",
            "pos=53.9045, 27.5615",
            "key=sk-or-v1-abc123456789",
            "Authorization: Bearer abcdef1234567890",
            "bot123456:ABCdefGHIjklMNOpqrsTUV",
            "endpoint=https://example.com/hook",
            "endpoint=http://192.168.1.50:8080/test",
            "contact=user@example.com",
            "host=bydmate-bridge.local",
            "host=myhome.duckdns.org",
            "alice integration enabled",
        )

        for (sample in leakySamples) {
            assertTrue("Expected PII detection for: $sample", SupportSummaryBuilder.containsPotentialPii(sample))
        }
    }

    @Test
    fun `containsPotentialPii returns false for clean technical summary lines`() {
        val clean = """
            BYDMate 4.5.0
            Android 12 (SDK 32)
            Vehicle: Leopard 3 (EV)
            Theme: dark | Widget: compact
            ADB: daemon_ok | Rules: 4
        """.trimIndent()

        assertFalse(SupportSummaryBuilder.containsPotentialPii(clean))
    }

    @Test
    fun `build sanitizes accidental PII passed inside free-text fields`() {
        val dirty = sampleInput(
            deviceLabel = "DiLink https://evil.example/leak user@example.com",
            adbStatusLabel = "ok sk-or-v1-abc123456789 LGXCE4CB4S0123456 53.9045, 27.5615",
        )

        val summary = SupportSummaryBuilder.build(dirty)
        assertFalse("URL leaked in summary", summary.contains("https://evil.example"))
        assertFalse("Token leaked in summary", summary.contains("sk-or-v1-abc123456789"))
        assertFalse("Email leaked in summary", summary.contains("user@example.com"))
        assertFalse("VIN leaked in summary", summary.contains("LGXCE4CB4S0123456"))
        assertFalse("Coords leaked in summary", summary.contains("53.9045"))
        assertFalse("Sanitized summary must pass PII check", SupportSummaryBuilder.containsPotentialPii(summary))
    }
}
