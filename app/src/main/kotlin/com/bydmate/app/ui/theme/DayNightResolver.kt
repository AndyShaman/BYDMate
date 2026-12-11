package com.bydmate.app.ui.theme

/**
 * User-selected theme preference stored in [com.bydmate.app.data.local.LocalePreferences].
 */
enum class ThemeMode(val key: String) {
    AUTO("auto"),
    DARK("dark"),
    LIGHT("light"),
    ;

    companion object {
        fun fromKey(key: String?): ThemeMode = when (key?.trim()) {
            DARK.key -> DARK
            LIGHT.key -> LIGHT
            else -> AUTO
        }
    }
}

/**
 * Live vehicle and system inputs consulted by [DayNightResolver] in [ThemeMode.AUTO].
 */
data class DayNightSignals(
    val carScreenMode: Int? = null,
    val carDayOrNight: Boolean? = null,
    val autoserviceDayNight: Int? = null,
    val lightSide: Int? = null,
    val lightLow: Int? = null,
    val androidNightMode: Boolean? = null,
    val isUiPlatformized: Boolean = false,
)

/**
 * Which tier of the Day/Night cascade determined the active theme.
 */
enum class DayNightSource {
    MANUAL_DARK,
    MANUAL_LIGHT,
    CAR_SETTINGS_FIXED,
    CAR_SETTINGS_AUTO,
    AUTOSERVICE_FID,
    HEADLIGHTS_FALLBACK,
    ANDROID_UI_MODE,
    SAFE_DARK_FALLBACK,
}

data class DayNightDecision(
    val isDark: Boolean,
    val source: DayNightSource,
)

/**
 * Pure priority cascade deciding Day vs Night for DiLink head units:
 * 1. Manual user override (`DARK` / `LIGHT`)
 * 2. BYD `CarSettings.Global` (`sys_screen_mode`: 1=Day, 2=Night, 0=Auto -> `sys_day_or_night`)
 * 3. `autoservice` `Light.LIGHT_DAY_NIGHT_MODE_STATUS` (2=Day, 1=Night)
 * 4. Headlights fallback (`lightSide` / `lightLow`, valid bits 0 or 1 only)
 * 5. Android `UI_MODE_NIGHT_MASK` (ignored on UI7 where `ro.build.ui_platformized == 1`)
 * 6. Safe dark fallback (never blinds the driver at night when all signals are missing)
 */
object DayNightResolver {

    private const val CAR_SCREEN_MODE_AUTO = 0
    private const val CAR_SCREEN_MODE_DAY = 1
    private const val CAR_SCREEN_MODE_NIGHT = 2
    private const val AUTOSERVICE_NIGHT = 1
    private const val AUTOSERVICE_DAY = 2

    fun resolve(mode: ThemeMode, signals: DayNightSignals): DayNightDecision = when (mode) {
        ThemeMode.DARK -> DayNightDecision(isDark = true, source = DayNightSource.MANUAL_DARK)
        ThemeMode.LIGHT -> DayNightDecision(isDark = false, source = DayNightSource.MANUAL_LIGHT)
        ThemeMode.AUTO -> resolveAuto(signals)
    }

    private fun resolveAuto(signals: DayNightSignals): DayNightDecision {
        resolveCarSettings(signals)?.let { return it }
        resolveAutoservice(signals.autoserviceDayNight)?.let { return it }
        resolveHeadlights(signals.lightSide, signals.lightLow)?.let { return it }
        if (!signals.isUiPlatformized && signals.androidNightMode != null) {
            return DayNightDecision(isDark = signals.androidNightMode, source = DayNightSource.ANDROID_UI_MODE)
        }
        return DayNightDecision(isDark = true, source = DayNightSource.SAFE_DARK_FALLBACK)
    }

    private fun resolveCarSettings(signals: DayNightSignals): DayNightDecision? = when (signals.carScreenMode) {
        CAR_SCREEN_MODE_DAY -> DayNightDecision(isDark = false, source = DayNightSource.CAR_SETTINGS_FIXED)
        CAR_SCREEN_MODE_NIGHT -> DayNightDecision(isDark = true, source = DayNightSource.CAR_SETTINGS_FIXED)
        CAR_SCREEN_MODE_AUTO -> signals.carDayOrNight?.let { isDay ->
            DayNightDecision(isDark = !isDay, source = DayNightSource.CAR_SETTINGS_AUTO)
        }
        else -> null
    }

    private fun resolveAutoservice(value: Int?): DayNightDecision? = when (value) {
        AUTOSERVICE_DAY -> DayNightDecision(isDark = false, source = DayNightSource.AUTOSERVICE_FID)
        AUTOSERVICE_NIGHT -> DayNightDecision(isDark = true, source = DayNightSource.AUTOSERVICE_FID)
        else -> null
    }

    private fun resolveHeadlights(lightSide: Int?, lightLow: Int?): DayNightDecision? {
        val side = lightSide?.takeIf { it == 0 || it == 1 }
        val low = lightLow?.takeIf { it == 0 || it == 1 }
        return when {
            side == 1 || low == 1 -> DayNightDecision(isDark = true, source = DayNightSource.HEADLIGHTS_FALLBACK)
            side == 0 || low == 0 -> DayNightDecision(isDark = false, source = DayNightSource.HEADLIGHTS_FALLBACK)
            else -> null
        }
    }
}

/**
 * Debounces automatic Day/Night transitions (e.g., short underpasses or shade flicker)
 * while letting cold start and manual switches commit immediately.
 */
class DayNightHysteresis(
    val delayMs: Long = DEFAULT_DELAY_MS,
    initialDark: Boolean? = null,
) {
    sealed class Step {
        data class Stable(val isDark: Boolean) : Step()
        data class Switched(val isDark: Boolean) : Step()
        data class Pending(val currentDark: Boolean, val targetDark: Boolean, val remainingMs: Long) : Step()
    }

    private var committedDark: Boolean? = initialDark
    private var pendingTarget: Boolean? = null
    private var pendingSinceMs: Long = 0L

    val isDark: Boolean
        @Synchronized get() = committedDark ?: true

    @Synchronized
    fun evaluate(desiredDark: Boolean, immediate: Boolean, nowMs: Long): Step {
        val current = committedDark
        if (current == null) {
            committedDark = desiredDark
            pendingTarget = null
            return Step.Switched(isDark = desiredDark)
        }
        if (immediate) {
            pendingTarget = null
            if (desiredDark == current) return Step.Stable(isDark = current)
            committedDark = desiredDark
            return Step.Switched(isDark = desiredDark)
        }
        if (desiredDark == current) {
            pendingTarget = null
            return Step.Stable(isDark = current)
        }
        if (delayMs <= 0L) {
            committedDark = desiredDark
            pendingTarget = null
            return Step.Switched(isDark = desiredDark)
        }
        if (pendingTarget != desiredDark) {
            pendingTarget = desiredDark
            pendingSinceMs = nowMs
            return Step.Pending(currentDark = current, targetDark = desiredDark, remainingMs = delayMs)
        }
        val elapsed = (nowMs - pendingSinceMs).coerceAtLeast(0L)
        if (elapsed >= delayMs) {
            committedDark = desiredDark
            pendingTarget = null
            return Step.Switched(isDark = desiredDark)
        }
        return Step.Pending(currentDark = current, targetDark = desiredDark, remainingMs = delayMs - elapsed)
    }

    companion object {
        const val DEFAULT_DELAY_MS = 1_800L
    }
}
