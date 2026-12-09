package com.bydmate.app.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RailRoutesTest {
    @Test fun `trips charges and trip temperature highlight Stats`() {
        assertEquals(RailItem.STATS, railItemFor("stats"))
        assertEquals(RailItem.STATS, railItemFor("trips"))
        assertEquals(RailItem.STATS, railItemFor("charges"))
        assertEquals(RailItem.STATS, railItemFor("trip_temperature"))
    }

    @Test fun `settings children highlight Settings`() {
        assertEquals(RailItem.SETTINGS, railItemFor("settings"))
        for (route in listOf("tariff_periods", "agent_chat", "voice_journal", "voice_user_phrases")) {
            assertEquals(route, RailItem.SETTINGS, railItemFor(route))
        }
        assertEquals(RailItem.AUTOMATE, railItemFor("automation"))
        assertEquals(RailItem.HOME, railItemFor("tech_panel"))
    }

    @Test fun `welcome has no rail item`() {
        assertNull(railItemFor("welcome"))
        assertNull(railItemFor(null))
    }

    @Test fun `home route is still dashboard`() {
        assertEquals("dashboard", RailItem.HOME.route)
        assertEquals(RailItem.HOME, railItemFor("dashboard"))
    }
}
