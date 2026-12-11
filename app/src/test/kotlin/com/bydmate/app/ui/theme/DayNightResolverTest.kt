package com.bydmate.app.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Test

class DayNightResolverTest {

    @Test
    fun `ThemeMode keys and fromKey fallback behave as specified`() {
        assertEquals(listOf(ThemeMode.AUTO, ThemeMode.DARK, ThemeMode.LIGHT), ThemeMode.entries)
        assertEquals("auto", ThemeMode.AUTO.key)
        assertEquals("dark", ThemeMode.DARK.key)
        assertEquals("light", ThemeMode.LIGHT.key)

        assertEquals(ThemeMode.AUTO, ThemeMode.fromKey("auto"))
        assertEquals(ThemeMode.DARK, ThemeMode.fromKey("dark"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromKey("light"))
        assertEquals(ThemeMode.AUTO, ThemeMode.fromKey(null))
        assertEquals(ThemeMode.AUTO, ThemeMode.fromKey(""))
        assertEquals(ThemeMode.AUTO, ThemeMode.fromKey("   "))
        assertEquals(ThemeMode.AUTO, ThemeMode.fromKey("sepia"))
    }

    @Test
    fun `manual DARK overrides all day signals`() {
        val signals = DayNightSignals(
            carScreenMode = 1,
            carDayOrNight = true,
            autoserviceDayNight = 2,
            lightSide = 0,
            lightLow = 0,
            androidNightMode = false,
            isUiPlatformized = false
        )

        val decision = DayNightResolver.resolve(ThemeMode.DARK, signals)

        assertEquals(DayNightDecision(isDark = true, source = DayNightSource.MANUAL_DARK), decision)
    }

    @Test
    fun `manual LIGHT overrides all night signals`() {
        val signals = DayNightSignals(
            carScreenMode = 2,
            carDayOrNight = false,
            autoserviceDayNight = 1,
            lightSide = 1,
            lightLow = 1,
            androidNightMode = true,
            isUiPlatformized = false
        )

        val decision = DayNightResolver.resolve(ThemeMode.LIGHT, signals)

        assertEquals(DayNightDecision(isDark = false, source = DayNightSource.MANUAL_LIGHT), decision)
    }

    @Test
    fun `AUTO carScreenMode 1 forces day even with headlights and android night`() {
        val signals = DayNightSignals(
            carScreenMode = 1,
            carDayOrNight = false,
            autoserviceDayNight = 1,
            lightSide = 1,
            lightLow = 1,
            androidNightMode = true
        )

        val decision = DayNightResolver.resolve(ThemeMode.AUTO, signals)

        assertEquals(DayNightDecision(isDark = false, source = DayNightSource.CAR_SETTINGS_FIXED), decision)
    }

    @Test
    fun `AUTO carScreenMode 2 forces night even with autoservice day and android day`() {
        val signals = DayNightSignals(
            carScreenMode = 2,
            carDayOrNight = true,
            autoserviceDayNight = 2,
            lightSide = 0,
            lightLow = 0,
            androidNightMode = false
        )

        val decision = DayNightResolver.resolve(ThemeMode.AUTO, signals)

        assertEquals(DayNightDecision(isDark = true, source = DayNightSource.CAR_SETTINGS_FIXED), decision)
    }

    @Test
    fun `AUTO carScreenMode 0 uses carDayOrNight true as day and false as night`() {
        val daySignals = DayNightSignals(
            carScreenMode = 0,
            carDayOrNight = true,
            autoserviceDayNight = 1,
            lightSide = 1,
            androidNightMode = true
        )
        val nightSignals = DayNightSignals(
            carScreenMode = 0,
            carDayOrNight = false,
            autoserviceDayNight = 2,
            lightSide = 0,
            androidNightMode = false
        )

        assertEquals(
            DayNightDecision(isDark = false, source = DayNightSource.CAR_SETTINGS_AUTO),
            DayNightResolver.resolve(ThemeMode.AUTO, daySignals)
        )
        assertEquals(
            DayNightDecision(isDark = true, source = DayNightSource.CAR_SETTINGS_AUTO),
            DayNightResolver.resolve(ThemeMode.AUTO, nightSignals)
        )
    }

    @Test
    fun `AUTO carScreenMode 0 with null carDayOrNight falls through to autoservice fid`() {
        val dayDecision = DayNightResolver.resolve(
            ThemeMode.AUTO,
            DayNightSignals(
                carScreenMode = 0,
                carDayOrNight = null,
                autoserviceDayNight = 2,
                lightSide = 1,
                androidNightMode = true
            )
        )
        val nightDecision = DayNightResolver.resolve(
            ThemeMode.AUTO,
            DayNightSignals(
                carScreenMode = 0,
                carDayOrNight = null,
                autoserviceDayNight = 1,
                lightSide = 0,
                androidNightMode = false
            )
        )

        assertEquals(DayNightDecision(isDark = false, source = DayNightSource.AUTOSERVICE_FID), dayDecision)
        assertEquals(DayNightDecision(isDark = true, source = DayNightSource.AUTOSERVICE_FID), nightDecision)
    }

    @Test
    fun `AUTO invalid or sentinel autoserviceDayNight falls through to headlights`() {
        val zeroFallsThrough = DayNightResolver.resolve(
            ThemeMode.AUTO,
            DayNightSignals(
                autoserviceDayNight = 0,
                lightSide = 0,
                lightLow = 0
            )
        )
        val sentinelFallsThrough = DayNightResolver.resolve(
            ThemeMode.AUTO,
            DayNightSignals(
                autoserviceDayNight = 255,
                lightSide = 1,
                lightLow = 0
            )
        )

        assertEquals(DayNightDecision(isDark = false, source = DayNightSource.HEADLIGHTS_FALLBACK), zeroFallsThrough)
        assertEquals(DayNightDecision(isDark = true, source = DayNightSource.HEADLIGHTS_FALLBACK), sentinelFallsThrough)
    }

    @Test
    fun `AUTO headlights fallback resolves valid bits and ignores sentinels`() {
        assertEquals(
            DayNightDecision(isDark = true, source = DayNightSource.HEADLIGHTS_FALLBACK),
            DayNightResolver.resolve(ThemeMode.AUTO, DayNightSignals(lightSide = 1, lightLow = 0, androidNightMode = false))
        )
        assertEquals(
            DayNightDecision(isDark = true, source = DayNightSource.HEADLIGHTS_FALLBACK),
            DayNightResolver.resolve(ThemeMode.AUTO, DayNightSignals(lightSide = 0, lightLow = 1, androidNightMode = false))
        )
        assertEquals(
            DayNightDecision(isDark = false, source = DayNightSource.HEADLIGHTS_FALLBACK),
            DayNightResolver.resolve(ThemeMode.AUTO, DayNightSignals(lightSide = 0, lightLow = 0, androidNightMode = true))
        )
        assertEquals(
            DayNightDecision(isDark = false, source = DayNightSource.HEADLIGHTS_FALLBACK),
            DayNightResolver.resolve(ThemeMode.AUTO, DayNightSignals(lightSide = 0, lightLow = null, androidNightMode = true))
        )
        // Sentinel 255 / -1 must fall through instead of being treated as headlights off.
        assertEquals(
            DayNightDecision(isDark = false, source = DayNightSource.ANDROID_UI_MODE),
            DayNightResolver.resolve(
                ThemeMode.AUTO,
                DayNightSignals(lightSide = 255, lightLow = null, androidNightMode = false, isUiPlatformized = false)
            )
        )
        assertEquals(
            DayNightDecision(isDark = true, source = DayNightSource.SAFE_DARK_FALLBACK),
            DayNightResolver.resolve(
                ThemeMode.AUTO,
                DayNightSignals(lightSide = -1, lightLow = 255)
            )
        )
    }

    @Test
    fun `AUTO UI7 platformized flag ignores androidNightMode in both directions`() {
        // UI7 reports UI_MODE_NIGHT_YES unconditionally; must not trust it.
        assertEquals(
            DayNightDecision(isDark = true, source = DayNightSource.SAFE_DARK_FALLBACK),
            DayNightResolver.resolve(
                ThemeMode.AUTO,
                DayNightSignals(androidNightMode = true, isUiPlatformized = true)
            )
        )
        assertEquals(
            DayNightDecision(isDark = true, source = DayNightSource.SAFE_DARK_FALLBACK),
            DayNightResolver.resolve(
                ThemeMode.AUTO,
                DayNightSignals(androidNightMode = false, isUiPlatformized = true)
            )
        )
        // Higher-priority vehicle signals remain active even when UI7 is platformized.
        assertEquals(
            DayNightDecision(isDark = false, source = DayNightSource.HEADLIGHTS_FALLBACK),
            DayNightResolver.resolve(
                ThemeMode.AUTO,
                DayNightSignals(lightSide = 0, androidNightMode = true, isUiPlatformized = true)
            )
        )
    }

    @Test
    fun `AUTO non-UI7 trusts androidNightMode when vehicle signals are absent`() {
        assertEquals(
            DayNightDecision(isDark = false, source = DayNightSource.ANDROID_UI_MODE),
            DayNightResolver.resolve(
                ThemeMode.AUTO,
                DayNightSignals(androidNightMode = false, isUiPlatformized = false)
            )
        )
        assertEquals(
            DayNightDecision(isDark = true, source = DayNightSource.ANDROID_UI_MODE),
            DayNightResolver.resolve(
                ThemeMode.AUTO,
                DayNightSignals(androidNightMode = true, isUiPlatformized = false)
            )
        )
    }

    @Test
    fun `AUTO safe fallback defaults to dark when all signals are absent`() {
        assertEquals(
            DayNightDecision(isDark = true, source = DayNightSource.SAFE_DARK_FALLBACK),
            DayNightResolver.resolve(ThemeMode.AUTO, DayNightSignals())
        )
    }
}
