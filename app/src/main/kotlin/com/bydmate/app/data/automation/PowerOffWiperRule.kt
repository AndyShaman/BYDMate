package com.bydmate.app.data.automation

import javax.inject.Inject
import javax.inject.Singleton

/**
 * The «Машина выключается» condition. The app is gone at the power-off (quickboot force-stops it),
 * so a rule with it never fires in the app: the helper daemon, which outlives the power-off,
 * raises the wipers itself (helper/offreport/OffWiper). The engine only says, while the car is on,
 * whether an enabled rule wants that now ([wanted]: its other conditions hold); the power-off loop
 * (PowerOffArmer) keeps the daemon armed or disarmed to match. The one action it can carry is the
 * wiper raise: nothing else can run without the app.
 */
@Singleton
class PowerOffWiperRule @Inject constructor() {

    /** Written by the engine on every evaluate, read by the power-off loop. */
    @Volatile var wanted: Boolean = false

    companion object {
        const val KIND = "power_off"

        /** «Дворники: сервисное положение» as rules store it (CommandTranslator: wiper_service_up). */
        const val ACTION = "雨刮维修模式"
    }
}
