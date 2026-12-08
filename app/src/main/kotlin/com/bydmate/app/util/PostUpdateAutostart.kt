package com.bydmate.app.util

/** Decides what to do on app start about the DiLink "Disable background Apps" screen. */
object PostUpdateAutostart {
    enum class Action {
        /** First launch of a new version: open the screen. */
        OPEN,

        /** Fresh install: the welcome flow covers autostart, only record the version. */
        RECORD_ONLY,

        /** Same version as last time: nothing to do. */
        NONE,
    }

    fun decide(lastSeen: String?, current: String): Action = when {
        lastSeen.isNullOrEmpty() -> Action.RECORD_ONLY
        lastSeen == current -> Action.NONE
        else -> Action.OPEN
    }
}
