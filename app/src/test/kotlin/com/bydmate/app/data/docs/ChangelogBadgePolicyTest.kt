package com.bydmate.app.data.docs

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.LocalePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ChangelogBadgePolicyTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clearLocalePrefs() {
        context.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    // -------------------------------------------------------------------------
    // compareVersions
    // -------------------------------------------------------------------------

    @Test
    fun `compareVersions orders semver and -test pre-release tags accurately`() {
        assertTrue(ChangelogBadgePolicy.compareVersions("5.0.0", "4.7.1") > 0)
        assertEquals(0, ChangelogBadgePolicy.compareVersions("4.7.1", "4.7.1"))
        assertTrue(ChangelogBadgePolicy.compareVersions("4.7.0", "4.7.1") < 0)
        assertTrue(ChangelogBadgePolicy.compareVersions("5.0.0", "5.0.0-test") > 0)
        assertTrue(ChangelogBadgePolicy.compareVersions("5.0.0-test", "4.7.1") > 0)
        assertTrue(ChangelogBadgePolicy.compareVersions("3.10.0", "3.9.0") > 0)
    }

    // -------------------------------------------------------------------------
    // shouldShowUpdateBadge
    // -------------------------------------------------------------------------

    @Test
    fun `shouldShowUpdateBadge covers clean install upgrade same downgrade and invalid versions`() {
        // Clean install -> quiet, no badge
        assertFalse(
            ChangelogBadgePolicy.shouldShowUpdateBadge(
                lastSeenVersion = null,
                currentVersion = "5.0.0",
                setupCompleted = false,
            ),
        )

        // Upgrade from pre-5.0 (setup completed, key never seen) -> show badge
        assertTrue(
            ChangelogBadgePolicy.shouldShowUpdateBadge(
                lastSeenVersion = null,
                currentVersion = "5.0.0",
                setupCompleted = true,
            ),
        )

        // Normal upgrade -> show badge
        assertTrue(
            ChangelogBadgePolicy.shouldShowUpdateBadge(
                lastSeenVersion = "4.7.1",
                currentVersion = "5.0.0",
                setupCompleted = true,
            ),
        )

        // Same version -> no badge
        assertFalse(
            ChangelogBadgePolicy.shouldShowUpdateBadge(
                lastSeenVersion = "5.0.0",
                currentVersion = "5.0.0",
                setupCompleted = true,
            ),
        )

        // Downgrade -> no badge
        assertFalse(
            ChangelogBadgePolicy.shouldShowUpdateBadge(
                lastSeenVersion = "5.1.0",
                currentVersion = "5.0.0",
                setupCompleted = true,
            ),
        )

        // Unknown / blank version -> no badge
        assertFalse(
            ChangelogBadgePolicy.shouldShowUpdateBadge(
                lastSeenVersion = "4.7.1",
                currentVersion = "?",
                setupCompleted = true,
            ),
        )
        assertFalse(
            ChangelogBadgePolicy.shouldShowUpdateBadge(
                lastSeenVersion = "4.7.1",
                currentVersion = "",
                setupCompleted = true,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // evaluateAndSeedIfCleanInstall with real LocalePreferences
    // -------------------------------------------------------------------------

    @Test
    fun `evaluateAndSeedIfCleanInstall seeds current version and stays quiet after setup completes`() {
        val localePrefs = LocalePreferences(context)
        val rawPrefs = context.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE)

        // Clean install (setupCompleted = false) seeds KEY_LAST_SEEN_CHANGELOG_VERSION and returns false
        assertFalse(
            ChangelogBadgePolicy.evaluateAndSeedIfCleanInstall(
                localePrefs = localePrefs,
                currentVersion = "5.0.0",
                setupCompleted = false,
            ),
        )
        assertEquals("5.0.0", localePrefs.getLastSeenChangelogVersion())
        assertEquals("5.0.0", rawPrefs.getString(LocalePreferences.KEY_LAST_SEEN_CHANGELOG_VERSION, null))

        // Once setup completes on the same version, badge remains false
        assertFalse(
            ChangelogBadgePolicy.evaluateAndSeedIfCleanInstall(
                localePrefs = localePrefs,
                currentVersion = "5.0.0",
                setupCompleted = true,
            ),
        )
    }

    @Test
    fun `evaluateAndSeedIfCleanInstall returns true for upgraded install until version is marked seen`() {
        val localePrefs = LocalePreferences(context)

        // Existing install with setupCompleted = true and no stored lastSeenVersion
        assertTrue(
            ChangelogBadgePolicy.evaluateAndSeedIfCleanInstall(
                localePrefs = localePrefs,
                currentVersion = "5.0.0",
                setupCompleted = true,
            ),
        )

        // User opens What's New -> marks 5.0.0 as seen
        localePrefs.setLastSeenChangelogVersion("5.0.0")
        assertEquals("5.0.0", localePrefs.getLastSeenChangelogVersion())

        // Subsequent checks stay quiet
        assertFalse(
            ChangelogBadgePolicy.evaluateAndSeedIfCleanInstall(
                localePrefs = localePrefs,
                currentVersion = "5.0.0",
                setupCompleted = true,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // LocalePreferences.readLastSeenChangelogVersion safety & key contract
    // -------------------------------------------------------------------------

    @Test
    fun `LocalePreferences key constant and readLastSeenChangelogVersion handle wrong stored type safely`() {
        assertEquals("last_seen_changelog_version", LocalePreferences.KEY_LAST_SEEN_CHANGELOG_VERSION)

        val prefs = context.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE)
        val localePrefs = LocalePreferences(context)

        assertNull(LocalePreferences.readLastSeenChangelogVersion(prefs))
        assertNull(localePrefs.getLastSeenChangelogVersion())

        // Simulate corrupted/wrong type (Int) stored under the key
        prefs.edit().putInt(LocalePreferences.KEY_LAST_SEEN_CHANGELOG_VERSION, 42).commit()

        assertNull(LocalePreferences.readLastSeenChangelogVersion(prefs))
        assertNull(localePrefs.getLastSeenChangelogVersion())

        // Valid string write/read round-trip
        localePrefs.setLastSeenChangelogVersion("5.0.0")
        assertEquals("5.0.0", LocalePreferences.readLastSeenChangelogVersion(prefs))
        assertEquals("5.0.0", localePrefs.getLastSeenChangelogVersion())
    }
}
