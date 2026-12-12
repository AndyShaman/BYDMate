package com.bydmate.app.emulator

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * The emulation mode switch and the one guard that keeps the emulator off a real car.
 *
 * The toggle lives in its own SharedPreferences file ("emulator"), not in SettingsRepository:
 * the emulator must be readable at graph-build time (AppModule binds AutoserviceClient once,
 * before any coroutine can read a DataStore) and from BYDMateApp.onCreate, and it has exactly
 * one boolean — a second storage backend for that would be ceremony.
 *
 * Engaging is doubly gated ([shouldEngage]):
 *  1. the user turned the toggle on, and
 *  2. the device has no BYD vendor framework.
 * The second check is what makes the emulator safe to ship inside the regular APK: on a DiLink
 * head unit `android.hardware.bydauto.BYDAutoManager` exists, so even a toggle left on from a
 * tablet install can never hijack the real daemon/car path.
 */
object EmulatorPrefs {

    const val PREFS_NAME = "emulator"
    const val KEY_ENABLED = "enabled"

    private const val TAG = "Emulator"
    private const val VENDOR_FRAMEWORK_CLASS = "android.hardware.bydauto.BYDAutoManager"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, value).apply()
        Log.i(TAG, "emulation enabled=$value (applies after an app restart)")
    }

    /** True when the BYD vendor framework is present — i.e. this is a real head unit. */
    fun hasVendorFramework(): Boolean = runCatching {
        Class.forName(VENDOR_FRAMEWORK_CLASS)
    }.isSuccess

    /**
     * The full engage gate, evaluated once per process (graph build + app onCreate): the user
     * asked for emulation AND the device is not a car. See the class doc for why both halves
     * exist.
     */
    fun shouldEngage(context: Context): Boolean =
        enabled(context) && !hasVendorFramework()

    // --- the model's persisted state -------------------------------------

    private const val KEY_MODEL_STATE = "model_state_json"

    /**
     * The last "save" the panel asked for: the model's full snapshot as one flat JSON of
     * field-name → number. Restored by AppModule at model construction, so the emulated car —
     * the applied model preset, SOC, lights, whatever the controller set — survives the app
     * being killed and relaunched.
     */
    fun saveModelState(context: Context, snapshot: Map<String, Double>) {
        val json = JSONObject()
        for ((field, value) in snapshot) json.put(field, value)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODEL_STATE, json.toString()).apply()
    }

    /** Null when nothing has ever been saved (or the JSON is unusable). */
    fun loadModelState(context: Context): Map<String, Double>? = runCatching {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MODEL_STATE, null) ?: return null
        val json = JSONObject(raw)
        val out = mutableMapOf<String, Double>()
        for (key in json.keys()) out[key] = json.getDouble(key)
        out.toMap()
    }.getOrNull()
}
