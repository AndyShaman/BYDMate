@file:Suppress("MatchingDeclarationName") // RailItem and railItemFor belong together; the file is named for the rail routes.

package com.bydmate.app.ui.navigation

/** The four destinations of the left navigation rail. Home keeps the route string "dashboard". */
enum class RailItem(val route: String) { HOME("dashboard"), STATS("stats"), AUTOMATE("automation"), SETTINGS("settings") }

/** Which rail item is highlighted for [route]; null hides the highlight (welcome, unknown). */
fun railItemFor(route: String?): RailItem? = when (route) {
    "dashboard", "tech_panel" -> RailItem.HOME
    "stats", "trips", "charges", "trip_temperature" -> RailItem.STATS
    "automation" -> RailItem.AUTOMATE
    "settings", "tariff_periods", "agent_chat", "voice_journal", "voice_user_phrases" -> RailItem.SETTINGS
    else -> null
}
