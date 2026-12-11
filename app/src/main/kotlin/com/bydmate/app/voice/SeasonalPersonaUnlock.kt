package com.bydmate.app.voice

import android.content.Context

/**
 * Manages the holiday surprise unlock for temporary seasonal assistant personas
 * ([AgentPersona.BAD_SANTA], [AgentPersona.KIND_REINDEER]). Both stay hidden in Settings until
 * the user shares or saves their 2026 Year-in-Review card at least once.
 */
object SeasonalPersonaUnlock {

    private const val VOICE_PREFS = "voice"
    private const val KEY_AGENT_PERSONA = "agent_persona"
    const val KEY_SEASONAL_PERSONAS_UNLOCKED = "seasonal_personas_unlocked_2026"
    const val KEY_SEASONAL_CELEBRATION_SHOWN = "seasonal_celebration_shown_2026"

    private val BASE_PERSONAS = listOf(
        AgentPersona.SNARKY,
        AgentPersona.NAVIGATOR,
        AgentPersona.ENGINEER,
    )

    val SEASONAL_PERSONAS: List<AgentPersona> = listOf(
        AgentPersona.BAD_SANTA,
        AgentPersona.KIND_REINDEER,
    )

    private val unlockLock = Any()

    /** True once the user has unlocked the holiday personas by sharing/saving Year-in-Review 2026. */
    fun isUnlocked(context: Context): Boolean =
        context.getSharedPreferences(VOICE_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SEASONAL_PERSONAS_UNLOCKED, false)

    /**
     * Marks the holiday personas as unlocked and returns `true` ONLY the very first time a share
     * triggers the reveal so the celebration overlay + jingle play strictly once per installation
     * (even if a preset previously restored a seasonal persona silently).
     */
    fun unlockIfFirstTime(context: Context): Boolean = synchronized(unlockLock) {
        val prefs = context.getSharedPreferences(VOICE_PREFS, Context.MODE_PRIVATE)
        val alreadyCelebrated = prefs.getBoolean(KEY_SEASONAL_CELEBRATION_SHOWN, false)
        prefs.edit()
            .putBoolean(KEY_SEASONAL_PERSONAS_UNLOCKED, true)
            .putBoolean(KEY_SEASONAL_CELEBRATION_SHOWN, true)
            .apply()
        !alreadyCelebrated
    }

    /** Unlocks visibility in Settings without consuming the one-time celebration popup. */
    fun markUnlockedOnly(context: Context) = synchronized(unlockLock) {
        context.getSharedPreferences(VOICE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SEASONAL_PERSONAS_UNLOCKED, true)
            .apply()
    }

    /** Activates [persona] immediately in SharedPreferences("voice") and marks seasonal roles unlocked if needed. */
    fun setActivePersona(context: Context, persona: AgentPersona) {
        val prefs = context.getSharedPreferences(VOICE_PREFS, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putString(KEY_AGENT_PERSONA, persona.id)
            if (persona in SEASONAL_PERSONAS) {
                putBoolean(KEY_SEASONAL_PERSONAS_UNLOCKED, true)
            }
        }.apply()
    }

    /**
     * Personas shown in Settings -> Assistant. Seasonal roles stay hidden before unlock unless
     * one of them is already active (e.g. after restoring a setup preset).
     */
    fun visiblePersonas(unlocked: Boolean, currentPersonaId: String): List<AgentPersona> {
        val showSeasonal = unlocked || SEASONAL_PERSONAS.any { it.id == currentPersonaId }
        return if (showSeasonal) BASE_PERSONAS + SEASONAL_PERSONAS else BASE_PERSONAS
    }
}
