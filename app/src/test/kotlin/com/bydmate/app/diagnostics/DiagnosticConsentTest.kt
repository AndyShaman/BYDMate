package com.bydmate.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DiagnosticConsentTest {
    private fun event(json: String) = requireNotNull(RemoteDiagnosticEventParser.parse(json)) { json }

    @Test fun legacyConsentAdmitsTailscaleRequestAndVpnState() {
        val request = event("""{"type":"tailscale.request","atMs":1,"origin":"start","outcome":"skipped","skipReason":"unpaired"}""")
        val state = event("""{"type":"vpn.state","atMs":2,"state":"up","change":"changed","previousStateMs":7000}""")
        for (candidate in listOf(request, state)) {
            val admitted = DiagnosticConsent.LEGACY.admit(candidate)
            assertNotNull(candidate.json().getString("type"), admitted)
            assertEquals(candidate.json().toString(), admitted!!.json().toString())
            assertEquals(candidate, DiagnosticConsent.EXPANDED.admit(candidate))
        }
    }

    @Test fun legacyConsentStillRejectsOtherExpandedTypes() {
        val action = event("""{"type":"app.lifecycle","atMs":1,"stage":"process_start","outcome":"success","category":"application"}""")
        assertNull(DiagnosticConsent.LEGACY.admit(action))
    }
}
