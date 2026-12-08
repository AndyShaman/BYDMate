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

    /** [freshInstall]: the package was never updated. A missing [lastSeen] alone does not mean a
     *  fresh install, because private-channel builds never recorded a version before 6.5. */
    fun decide(lastSeen: String?, current: String, freshInstall: Boolean): Action = when {
        lastSeen == current -> Action.NONE
        freshInstall -> Action.RECORD_ONLY
        else -> Action.OPEN
    }
}
