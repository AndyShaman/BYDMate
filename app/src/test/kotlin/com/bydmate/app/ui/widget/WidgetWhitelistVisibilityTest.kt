package com.bydmate.app.ui.widget

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class WidgetWhitelistVisibilityTest {

    private lateinit var rawPrefs: SharedPreferences
    private lateinit var prefs: WidgetPreferences

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        rawPrefs = context.getSharedPreferences(WidgetPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        rawPrefs.edit().clear().commit()
        prefs = WidgetPreferences(rawPrefs)
    }

    // --- Constants & Enum ---

    @Test fun `preference key constants and visibility mode keys match contract`() {
        assertEquals("widget_visibility_mode", WidgetPreferences.KEY_VISIBILITY_MODE)
        assertEquals("widget_show_in_apps", WidgetPreferences.KEY_SHOW_IN_APPS)
        assertEquals("widget_whitelist_home", WidgetPreferences.KEY_WHITELIST_HOME)

        assertEquals("all", WidgetVisibilityMode.ALL.key)
        assertEquals("blacklist", WidgetVisibilityMode.BLACKLIST.key)
        assertEquals("whitelist", WidgetVisibilityMode.WHITELIST.key)

        assertEquals(WidgetVisibilityMode.ALL, WidgetVisibilityMode.fromKey("all"))
        assertEquals(WidgetVisibilityMode.BLACKLIST, WidgetVisibilityMode.fromKey("blacklist"))
        assertEquals(WidgetVisibilityMode.WHITELIST, WidgetVisibilityMode.fromKey("whitelist"))
        assertNull(WidgetVisibilityMode.fromKey("unknown"))
        assertNull(WidgetVisibilityMode.fromKey(null))
    }

    // --- Lazy Migration & WidgetPreferences Round-Trips ---

    @Test fun `clean prefs default to ALL mode with whitelistHome true and empty showInApps`() {
        assertEquals(WidgetVisibilityMode.ALL, prefs.getVisibilityMode())
        assertTrue(prefs.isWhitelistHome())
        assertTrue(prefs.getShowInApps().isEmpty())
    }

    @Test fun `lazy migration maps legacy home_only true to WHITELIST and preserves whitelistHome true`() {
        rawPrefs.edit().putBoolean(WidgetPreferences.KEY_HOME_ONLY, true).commit()

        val migrated = WidgetPreferences(rawPrefs)
        assertEquals(WidgetVisibilityMode.WHITELIST, migrated.getVisibilityMode())
        assertTrue(migrated.isWhitelistHome())
    }

    @Test fun `lazy migration maps legacy hide_in_apps without home_only to BLACKLIST`() {
        rawPrefs.edit()
            .putBoolean(WidgetPreferences.KEY_HOME_ONLY, false)
            .putStringSet(WidgetPreferences.KEY_HIDE_IN_APPS, setOf("com.a"))
            .commit()

        val migrated = WidgetPreferences(rawPrefs)
        assertEquals(WidgetVisibilityMode.BLACKLIST, migrated.getVisibilityMode())
    }

    @Test fun `lazy migration prioritizes legacy home_only true over non-empty hide_in_apps`() {
        rawPrefs.edit()
            .putBoolean(WidgetPreferences.KEY_HOME_ONLY, true)
            .putStringSet(WidgetPreferences.KEY_HIDE_IN_APPS, setOf("com.a"))
            .commit()

        val migrated = WidgetPreferences(rawPrefs)
        assertEquals(WidgetVisibilityMode.WHITELIST, migrated.getVisibilityMode())
    }

    @Test fun `explicit visibility mode overrides legacy flags without erasing saved lists`() {
        rawPrefs.edit()
            .putBoolean(WidgetPreferences.KEY_HOME_ONLY, true)
            .putStringSet(WidgetPreferences.KEY_HIDE_IN_APPS, setOf("com.a"))
            .putStringSet(WidgetPreferences.KEY_SHOW_IN_APPS, setOf("com.b"))
            .putString(WidgetPreferences.KEY_VISIBILITY_MODE, WidgetVisibilityMode.ALL.key)
            .commit()

        val migrated = WidgetPreferences(rawPrefs)
        assertEquals(WidgetVisibilityMode.ALL, migrated.getVisibilityMode())
        assertEquals(setOf("com.a"), migrated.getHideInApps())
        assertEquals(setOf("com.b"), migrated.getShowInApps())
    }

    @Test fun `invalid stored visibility mode string falls back to ALL`() {
        rawPrefs.edit()
            .putBoolean(WidgetPreferences.KEY_HOME_ONLY, true)
            .putString(WidgetPreferences.KEY_VISIBILITY_MODE, "future_unknown_mode")
            .commit()

        val fresh = WidgetPreferences(rawPrefs)
        assertEquals(WidgetVisibilityMode.ALL, fresh.getVisibilityMode())
    }

    @Test fun `switching BLACKLIST and WHITELIST preserves hideInApps and showInApps independently`() {
        prefs.setHideInApps(setOf("com.hide"))
        prefs.setShowInApps(setOf("com.show"))

        prefs.setVisibilityMode(WidgetVisibilityMode.BLACKLIST)
        assertEquals(WidgetVisibilityMode.BLACKLIST, prefs.getVisibilityMode())
        assertEquals(setOf("com.hide"), prefs.getHideInApps())
        assertEquals(setOf("com.show"), prefs.getShowInApps())

        prefs.setVisibilityMode(WidgetVisibilityMode.WHITELIST)
        assertEquals(WidgetVisibilityMode.WHITELIST, prefs.getVisibilityMode())
        assertEquals(setOf("com.hide"), prefs.getHideInApps())
        assertEquals(setOf("com.show"), prefs.getShowInApps())

        prefs.setVisibilityMode(WidgetVisibilityMode.ALL)
        assertEquals(WidgetVisibilityMode.ALL, prefs.getVisibilityMode())
        assertEquals(setOf("com.hide"), prefs.getHideInApps())
        assertEquals(setOf("com.show"), prefs.getShowInApps())
    }

    @Test fun `setShowInApps and getShowInApps copy sets defensively`() {
        val picked = mutableSetOf("com.android.chrome")
        prefs.setShowInApps(picked)
        picked.add("ru.yandex.yandexnavi")
        assertEquals(setOf("com.android.chrome"), prefs.getShowInApps())

        val read = prefs.getShowInApps()
        runCatching { (read as? MutableSet<String>)?.add("com.mutated") }
        assertEquals(setOf("com.android.chrome"), prefs.getShowInApps())

        prefs.setShowInApps(emptySet())
        assertTrue(prefs.getShowInApps().isEmpty())
    }

    @Test fun `whitelistHome round-trip persists false and true`() {
        prefs.setWhitelistHome(false)
        assertFalse(prefs.isWhitelistHome())

        prefs.setWhitelistHome(true)
        assertTrue(prefs.isWhitelistHome())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `preference flows emit initial values and updates`() = runTest {
        val modes = mutableListOf<WidgetVisibilityMode>()
        val modeJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            prefs.visibilityModeFlow().take(2).toList(modes)
        }
        prefs.setVisibilityMode(WidgetVisibilityMode.WHITELIST)
        ShadowLooper.idleMainLooper()
        modeJob.join()
        assertEquals(listOf(WidgetVisibilityMode.ALL, WidgetVisibilityMode.WHITELIST), modes)

        val apps = mutableListOf<Set<String>>()
        val appsJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            prefs.showInAppsFlow().take(2).toList(apps)
        }
        prefs.setShowInApps(setOf("ru.yandex.yandexnavi"))
        ShadowLooper.idleMainLooper()
        appsJob.join()
        assertEquals(listOf(emptySet(), setOf("ru.yandex.yandexnavi")), apps)

        val homeFlags = mutableListOf<Boolean>()
        val homeJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            prefs.whitelistHomeFlow().take(2).toList(homeFlags)
        }
        prefs.setWhitelistHome(false)
        ShadowLooper.idleMainLooper()
        homeJob.join()
        assertEquals(listOf(true, false), homeFlags)
        assertEquals(false, prefs.whitelistHomeFlow().first())
    }

    // --- WidgetController.hideReason ---

    @Test fun `previewMode true keeps camera and car settings hidden while overriding youtube, blacklist, and whitelist`() {
        assertEquals(
            "camera",
            WidgetController.hideReason(
                cameraActive = true,
                youtubeForeground = false,
                hideOnYoutube = false,
                foregroundPkg = null,
                hideInApps = emptySet(),
                visibilityMode = WidgetVisibilityMode.ALL,
                previewMode = true,
            ),
        )
        assertEquals(
            "car_settings",
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = false,
                hideOnYoutube = false,
                foregroundPkg = "com.byd.carsettings",
                hideInApps = emptySet(),
                visibilityMode = WidgetVisibilityMode.ALL,
                previewMode = true,
            ),
        )
        assertNull(
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = true,
                hideOnYoutube = true,
                foregroundPkg = "com.google.android.youtube",
                hideInApps = setOf("com.google.android.youtube"),
                visibilityMode = WidgetVisibilityMode.BLACKLIST,
                previewMode = true,
            ),
        )
        assertNull(
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = false,
                hideOnYoutube = false,
                foregroundPkg = "com.other",
                hideInApps = emptySet(),
                homePackages = LAUNCHER,
                visibilityMode = WidgetVisibilityMode.WHITELIST,
                showInApps = emptySet(),
                whitelistHome = false,
                previewMode = true,
            ),
        )
    }

    @Test fun `visibilityMode null preserves legacy hideInApps and homeOnly behavior`() {
        assertEquals(
            "app:com.blocked",
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = false,
                hideOnYoutube = false,
                foregroundPkg = "com.blocked",
                hideInApps = setOf("com.blocked"),
                visibilityMode = null,
            ),
        )
        assertEquals(
            "not_home:com.other",
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = false,
                hideOnYoutube = false,
                foregroundPkg = "com.other",
                hideInApps = emptySet(),
                homeOnly = true,
                homePackages = LAUNCHER,
                visibilityMode = null,
            ),
        )
    }

    @Test fun `ALL mode ignores hideInApps and whitelist but hides for camera, car settings, and youtube`() {
        assertEquals(
            "camera",
            WidgetController.hideReason(
                cameraActive = true,
                youtubeForeground = false,
                hideOnYoutube = false,
                foregroundPkg = "ru.yandex.yandexnavi",
                hideInApps = emptySet(),
                visibilityMode = WidgetVisibilityMode.ALL,
            ),
        )
        assertEquals(
            "car_settings",
            modeReason(WidgetVisibilityMode.ALL, foregroundPkg = "com.byd.carsettings"),
        )
        assertEquals(
            "youtube",
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = true,
                hideOnYoutube = true,
                foregroundPkg = "com.google.android.youtube",
                hideInApps = emptySet(),
                visibilityMode = WidgetVisibilityMode.ALL,
            ),
        )
        assertNull(
            modeReason(
                mode = WidgetVisibilityMode.ALL,
                foregroundPkg = "com.android.chrome",
                hideInApps = setOf("com.android.chrome"),
            ),
        )
    }

    @Test fun `BLACKLIST mode hides listed apps and ignores showInApps`() {
        assertEquals(
            "camera",
            WidgetController.hideReason(
                cameraActive = true,
                youtubeForeground = false,
                hideOnYoutube = false,
                foregroundPkg = "com.android.chrome",
                hideInApps = emptySet(),
                visibilityMode = WidgetVisibilityMode.BLACKLIST,
            ),
        )
        assertEquals(
            "car_settings",
            modeReason(WidgetVisibilityMode.BLACKLIST, foregroundPkg = "com.byd.carsettings"),
        )
        assertEquals(
            "youtube",
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = true,
                hideOnYoutube = true,
                foregroundPkg = "com.google.android.youtube",
                hideInApps = emptySet(),
                visibilityMode = WidgetVisibilityMode.BLACKLIST,
            ),
        )
        assertEquals(
            "app:com.android.chrome",
            modeReason(
                mode = WidgetVisibilityMode.BLACKLIST,
                foregroundPkg = "com.android.chrome",
                hideInApps = setOf("com.android.chrome"),
                showInApps = setOf("com.android.chrome"),
            ),
        )
        assertNull(
            modeReason(
                mode = WidgetVisibilityMode.BLACKLIST,
                foregroundPkg = "com.other",
                hideInApps = setOf("com.android.chrome"),
                showInApps = setOf("ru.yandex.yandexnavi"),
            ),
        )
    }

    @Test fun `WHITELIST mode shows whitelisted apps and hides others with not_in_whitelist reason`() {
        assertNull(whitelistReason(foregroundPkg = null, showInApps = setOf("ru.yandex.yandexnavi")))
        assertNull(whitelistReason(foregroundPkg = "ru.yandex.yandexnavi", showInApps = setOf("ru.yandex.yandexnavi")))
        assertEquals(
            "not_in_whitelist:com.other",
            whitelistReason(foregroundPkg = "com.other", showInApps = setOf("ru.yandex.yandexnavi")),
        )
        assertNull(
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = false,
                hideOnYoutube = false,
                foregroundPkg = "ru.yandex.yandexnavi",
                hideInApps = setOf("ru.yandex.yandexnavi"),
                homePackages = LAUNCHER,
                visibilityMode = WidgetVisibilityMode.WHITELIST,
                showInApps = setOf("ru.yandex.yandexnavi"),
                whitelistHome = false,
            ),
        )
    }

    @Test fun `WHITELIST mode respects whitelistHome toggle for launcher packages`() {
        assertNull(
            whitelistReason(
                foregroundPkg = "com.byd.launcher",
                showInApps = emptySet(),
                whitelistHome = true,
            ),
        )
        assertEquals(
            "not_in_whitelist:com.byd.launcher",
            whitelistReason(
                foregroundPkg = "com.byd.launcher",
                showInApps = emptySet(),
                whitelistHome = false,
            ),
        )
        assertNull(
            whitelistReason(
                foregroundPkg = "com.byd.launcher",
                showInApps = setOf("com.byd.launcher"),
                whitelistHome = false,
            ),
        )
    }

    @Test fun `WHITELIST mode hides for camera, car settings, and youtube even when in showInApps`() {
        assertEquals(
            "camera",
            WidgetController.hideReason(
                cameraActive = true,
                youtubeForeground = false,
                hideOnYoutube = false,
                foregroundPkg = "ru.yandex.yandexnavi",
                hideInApps = emptySet(),
                homePackages = LAUNCHER,
                visibilityMode = WidgetVisibilityMode.WHITELIST,
                showInApps = setOf("ru.yandex.yandexnavi"),
                whitelistHome = true,
            ),
        )
        assertEquals(
            "car_settings",
            whitelistReason(
                foregroundPkg = "com.byd.carsettings",
                showInApps = setOf("com.byd.carsettings"),
            ),
        )
        assertEquals(
            "youtube",
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = true,
                hideOnYoutube = true,
                foregroundPkg = "com.google.android.youtube",
                hideInApps = emptySet(),
                homePackages = LAUNCHER,
                visibilityMode = WidgetVisibilityMode.WHITELIST,
                showInApps = setOf("com.google.android.youtube"),
                whitelistHome = true,
            ),
        )
        assertNull(
            WidgetController.hideReason(
                cameraActive = false,
                youtubeForeground = true,
                hideOnYoutube = false,
                foregroundPkg = "com.google.android.youtube",
                hideInApps = emptySet(),
                homePackages = LAUNCHER,
                visibilityMode = WidgetVisibilityMode.WHITELIST,
                showInApps = setOf("com.google.android.youtube"),
                whitelistHome = true,
            ),
        )
    }

    @Test fun `WHITELIST mode fails open on empty launcher and empty list, filters when showInApps non-empty`() {
        assertNull(
            whitelistReason(
                foregroundPkg = "com.other",
                showInApps = emptySet(),
                whitelistHome = true,
                homePackages = emptySet(),
            ),
        )
        assertNull(
            whitelistReason(
                foregroundPkg = "ru.yandex.yandexnavi",
                showInApps = setOf("ru.yandex.yandexnavi"),
                whitelistHome = true,
                homePackages = emptySet(),
            ),
        )
        assertEquals(
            "not_in_whitelist:com.other",
            whitelistReason(
                foregroundPkg = "com.other",
                showInApps = setOf("ru.yandex.yandexnavi"),
                whitelistHome = true,
                homePackages = emptySet(),
            ),
        )
    }

    private fun modeReason(
        mode: WidgetVisibilityMode?,
        foregroundPkg: String?,
        hideInApps: Set<String> = emptySet(),
        showInApps: Set<String> = emptySet(),
    ): String? = WidgetController.hideReason(
        cameraActive = false,
        youtubeForeground = false,
        hideOnYoutube = false,
        foregroundPkg = foregroundPkg,
        hideInApps = hideInApps,
        homeOnly = false,
        homePackages = LAUNCHER,
        visibilityMode = mode,
        showInApps = showInApps,
        whitelistHome = false,
        previewMode = false,
    )

    private fun whitelistReason(
        foregroundPkg: String?,
        showInApps: Set<String> = emptySet(),
        whitelistHome: Boolean = true,
        homePackages: Set<String> = LAUNCHER,
    ): String? = WidgetController.hideReason(
        cameraActive = false,
        youtubeForeground = false,
        hideOnYoutube = false,
        foregroundPkg = foregroundPkg,
        hideInApps = emptySet(),
        homeOnly = false,
        homePackages = homePackages,
        visibilityMode = WidgetVisibilityMode.WHITELIST,
        showInApps = showInApps,
        whitelistHome = whitelistHome,
        previewMode = false,
    )

    private companion object {
        val LAUNCHER = setOf("com.byd.launcher")
    }
}
