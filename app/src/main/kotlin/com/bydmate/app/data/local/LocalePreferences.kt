package com.bydmate.app.data.local

import android.content.Context
import android.content.SharedPreferences
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.DashboardBgMode
import com.bydmate.app.data.dtc.CarAutoType
import com.bydmate.app.ui.theme.ThemeMode

@Suppress("TooManyFunctions") // cohesive SharedPreferences facade for bydmate_locale keys
class LocalePreferences(context: Context) {

    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun getLanguage(): String? = prefs.getString(KEY_LANG, null)

    fun setLanguage(lang: String) {
        // commit = true: synchronous write so bootstrap never races with a read.
        prefs.edit().putString(KEY_LANG, lang).commit()
    }

    fun getFontScale(): Float = readFontScale(prefs)

    fun setFontScale(scale: Float) {
        // commit = true: same synchronous write as the language.
        prefs.edit().putFloat(KEY_FONT_SCALE, scale).commit()
    }

    fun getThemeMode(): ThemeMode = readThemeMode(prefs)

    fun setThemeMode(mode: ThemeMode) {
        // commit = true: synchronous write so theme state stays consistent across cold start and overlays.
        prefs.edit().putString(KEY_THEME_MODE, mode.key).commit()
    }

    fun isSetupCompletedMirror(): Boolean = prefs.contains(KEY_SETUP_MIRROR)

    fun markSetupCompletedMirror() {
        // commit = true: synchronous write so SettingsRepository.setSetupCompleted()
        // guarantees the mirror is visible before the call returns.
        prefs.edit().putBoolean(KEY_SETUP_MIRROR, true).commit()
    }

    fun getDashboardBgMode(): DashboardBgMode = readDashboardBgMode(prefs)

    fun setDashboardBgMode(mode: DashboardBgMode) {
        prefs.edit().putString(KEY_DASHBOARD_BG_MODE, mode.key).commit()
    }

    fun getDashboardBgPreset(): CarPresetId? = readDashboardBgPreset(prefs)

    fun setDashboardBgPreset(preset: CarPresetId?) {
        val editor = prefs.edit()
        if (preset == null) {
            editor.remove(KEY_DASHBOARD_BG_PRESET).commit()
        } else {
            editor.putString(KEY_DASHBOARD_BG_PRESET, preset.key).commit()
        }
    }

    fun getLastDetectedAutoType(): Int? = readLastDetectedAutoType(prefs)

    fun setLastDetectedAutoType(autoType: Int?) {
        val editor = prefs.edit()
        if (autoType == null) {
            editor.remove(KEY_LAST_DETECTED_AUTOTYPE).commit()
            return
        }
        val valid = CarAutoType.parse(autoType) ?: return
        editor.putInt(KEY_LAST_DETECTED_AUTOTYPE, valid).commit()
    }

    fun getLastSeenChangelogVersion(): String? = readLastSeenChangelogVersion(prefs)

    fun setLastSeenChangelogVersion(version: String) {
        prefs.edit().putString(KEY_LAST_SEEN_CHANGELOG_VERSION, version).commit()
    }

    companion object {
        const val FILE = "bydmate_locale"
        const val KEY_LANG = "app_language"
        const val KEY_SETUP_MIRROR = "setup_completed_mirror"
        const val KEY_FONT_SCALE = "font_scale"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_DASHBOARD_BG_MODE = "dashboard_bg_mode"
        const val KEY_DASHBOARD_BG_PRESET = "dashboard_bg_preset"
        const val KEY_LAST_DETECTED_AUTOTYPE = "last_detected_autotype"
        const val KEY_LAST_SEEN_CHANGELOG_VERSION = "last_seen_changelog_version"
        const val DEFAULT_FONT_SCALE = 1.0f
        val FONT_SCALES = listOf(1.0f, 1.15f, 1.3f)

        /** A value of another type (ClassCastException) or outside the allowed steps falls back to 1.0. */
        fun readFontScale(prefs: SharedPreferences): Float {
            val stored = try {
                prefs.getFloat(KEY_FONT_SCALE, DEFAULT_FONT_SCALE)
            } catch (_: ClassCastException) {
                DEFAULT_FONT_SCALE
            }
            return if (stored in FONT_SCALES) stored else DEFAULT_FONT_SCALE
        }

        /** Wrong value type or unknown key falls back to [ThemeMode.AUTO]. */
        fun readThemeMode(prefs: SharedPreferences): ThemeMode {
            val stored = try {
                prefs.getString(KEY_THEME_MODE, null)
            } catch (_: ClassCastException) {
                null
            }
            return ThemeMode.fromKey(stored)
        }

        /** Wrong value type or unknown key falls back to [DashboardBgMode.AUTO]. */
        fun readDashboardBgMode(prefs: SharedPreferences): DashboardBgMode {
            val stored = try {
                prefs.getString(KEY_DASHBOARD_BG_MODE, null)
            } catch (_: ClassCastException) {
                null
            }
            return DashboardBgMode.fromKey(stored)
        }

        /** Wrong value type or unknown key returns null. */
        fun readDashboardBgPreset(prefs: SharedPreferences): CarPresetId? {
            val stored = try {
                prefs.getString(KEY_DASHBOARD_BG_PRESET, null)
            } catch (_: ClassCastException) {
                null
            }
            return CarPresetId.fromKey(stored)
        }

        /** Wrong value type, missing key, or invalid/sentinel AutoType returns null. */
        fun readLastDetectedAutoType(prefs: SharedPreferences): Int? {
            if (!prefs.contains(KEY_LAST_DETECTED_AUTOTYPE)) return null
            val stored = try {
                prefs.getInt(KEY_LAST_DETECTED_AUTOTYPE, 0)
            } catch (_: ClassCastException) {
                return null
            }
            return CarAutoType.parse(stored)
        }

        /** Wrong value type (ClassCastException), missing, or blank value returns null. */
        fun readLastSeenChangelogVersion(prefs: SharedPreferences): String? {
            val stored = try {
                prefs.getString(KEY_LAST_SEEN_CHANGELOG_VERSION, null)
            } catch (_: ClassCastException) {
                null
            }
            return stored?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
}
