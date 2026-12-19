package com.bydmate.app.ui.widget

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// LeftTapMode is in the same package (com.bydmate.app.ui.widget) — no import needed.

class WidgetPreferencesTest {

    private lateinit var store: MutableMap<String, Any?>
    private lateinit var prefs: WidgetPreferences

    @Before
    fun setUp() {
        store = mutableMapOf()
        prefs = WidgetPreferences(fakeSharedPrefs(store))
    }

    @Test
    fun `savePosition stores both coordinates`() {
        prefs.savePosition(100, 250)
        assertEquals(100, prefs.getX())
        assertEquals(250, prefs.getY())
    }

    @Test
    fun `savePosition overwrites previous values`() {
        prefs.savePosition(10, 20)
        prefs.savePosition(300, 400)
        assertEquals(300, prefs.getX())
        assertEquals(400, prefs.getY())
    }

    @Test
    fun `resetPosition clears to zero`() {
        prefs.savePosition(100, 200)
        prefs.resetPosition()
        assertEquals(0, prefs.getX())
        assertEquals(0, prefs.getY())
    }

    @Test fun `setAlpha clamps to 0 3 minimum`() {
        prefs.setAlpha(0.1f)
        assertEquals(0.3f, prefs.getAlpha(), 0.001f)
    }

    @Test fun `setAlpha clamps to 1 0 maximum`() {
        prefs.setAlpha(1.5f)
        assertEquals(1.0f, prefs.getAlpha(), 0.001f)
    }

    @Test fun `setAlpha stores mid-range value as-is`() {
        prefs.setAlpha(0.65f)
        assertEquals(0.65f, prefs.getAlpha(), 0.001f)
    }

    @Test fun `setLeftTapApp stores both package and label`() {
        prefs.setLeftTapApp("com.spotify.music", "Spotify")
        assertEquals("com.spotify.music", prefs.getLeftTapAppPackage())
        assertEquals("Spotify", prefs.getLeftTapAppLabel())
    }

    @Test fun `migration copies legacy true to new key and removes legacy`() {
        store[WidgetPreferences.LEGACY_KEY_LEFT_TAP_NAVIGATOR] = true
        val migrated = WidgetPreferences(fakeSharedPrefs(store))
        assertTrue(migrated.isLeftTapZoningEnabled())
        assertFalse(store.containsKey(WidgetPreferences.LEGACY_KEY_LEFT_TAP_NAVIGATOR))
    }

    @Test fun `migration copies legacy false to new key and removes legacy`() {
        store[WidgetPreferences.LEGACY_KEY_LEFT_TAP_NAVIGATOR] = false
        val migrated = WidgetPreferences(fakeSharedPrefs(store))
        assertFalse(migrated.isLeftTapZoningEnabled())
        assertFalse(store.containsKey(WidgetPreferences.LEGACY_KEY_LEFT_TAP_NAVIGATOR))
    }

    @Test fun `migration is no-op when legacy key absent`() {
        assertFalse(store.containsKey(WidgetPreferences.LEGACY_KEY_LEFT_TAP_NAVIGATOR))
        val fresh = WidgetPreferences(fakeSharedPrefs(store))
        assertFalse(fresh.isLeftTapZoningEnabled())
        assertFalse(store.containsKey(WidgetPreferences.LEGACY_KEY_LEFT_TAP_NAVIGATOR))
    }

    @Test fun `migration does not overwrite new key when both are present`() {
        store[WidgetPreferences.KEY_LEFT_TAP_ZONING] = true
        store[WidgetPreferences.LEGACY_KEY_LEFT_TAP_NAVIGATOR] = false
        val migrated = WidgetPreferences(fakeSharedPrefs(store))
        assertTrue(migrated.isLeftTapZoningEnabled())
        assertFalse(store.containsKey(WidgetPreferences.LEGACY_KEY_LEFT_TAP_NAVIGATOR))
    }

    // --- LeftTapMode tests ---

    @Test fun `getLeftTapMode returns APP when stored value is unrecognised`() {
        // Simulate a future enum value written by a newer install, then downgraded.
        store[WidgetPreferences.KEY_LEFT_TAP_MODE] = "UNKNOWN_FUTURE_VALUE"
        val fresh = WidgetPreferences(fakeSharedPrefs(store))
        assertEquals(LeftTapMode.APP, fresh.getLeftTapMode())
    }

    // --- hide-in-apps tests ---

    @Test fun `setHideInApps empty clears the selection`() {
        prefs.setHideInApps(setOf("com.android.chrome"))
        prefs.setHideInApps(emptySet())
        assertTrue(prefs.getHideInApps().isEmpty())
    }

    @Test fun `setHideInApps copies so later caller mutation does not leak in`() {
        val picked = mutableSetOf("com.android.chrome")
        prefs.setHideInApps(picked)
        picked.add("ru.yandex.yandexnavi")
        assertEquals(setOf("com.android.chrome"), prefs.getHideInApps())
    }

    @Test fun `getHideInApps does not hand out the stored instance`() {
        prefs.setHideInApps(setOf("com.android.chrome"))
        assertFalse(prefs.getHideInApps() === store[WidgetPreferences.KEY_HIDE_IN_APPS])
    }

    @Test fun `setButtonIconId stores per button`() {
        prefs.setButtonIconId(1, "window")
        prefs.setButtonIconId(3, "trunk")
        assertEquals("window", prefs.buttonIconId(1))
        assertNull(prefs.buttonIconId(2))
        assertEquals("trunk", prefs.buttonIconId(3))
    }

    @Test fun `setButtonIconId null clears the stored icon`() {
        prefs.setButtonIconId(2, "ac")
        prefs.setButtonIconId(2, null)
        assertNull(prefs.buttonIconId(2))
        assertFalse(store.containsKey(WidgetPreferences.buttonIconKey(2)))
    }

    @Test fun `setButtonIconId overwrites the previous choice`() {
        prefs.setButtonIconId(4, "lock")
        prefs.setButtonIconId(4, "unlock")
        assertEquals("unlock", prefs.buttonIconId(4))
    }

    // --- Minimal fake of SharedPreferences used by WidgetPreferences ---

    // ── split launch panel: tap switch with restore ─────────────────────────────

    @Test fun `split tap on sets zoning and split mode`() {
        prefs.setSplitTapOn(true)
        assertTrue(prefs.isLeftTapZoningEnabled())
        assertEquals(LeftTapMode.SPLIT, prefs.getLeftTapMode())
        assertTrue(prefs.isSplitTapOn())
    }
    @Test fun `split tap off turns zoning back off when it was off`() {
        prefs.setSplitTapOn(true)
        prefs.setSplitTapOn(false)
        assertFalse(prefs.isLeftTapZoningEnabled())
        assertEquals(LeftTapMode.APP, prefs.getLeftTapMode())
    }
    @Test fun `split tap off restores the app tap it replaced`() {
        prefs.setLeftTapZoningEnabled(true)
        prefs.setLeftTapApp("ru.yandex.music", "Музыка")
        prefs.setSplitTapOn(true)
        prefs.setSplitTapOn(false)
        assertTrue(prefs.isLeftTapZoningEnabled())
        assertEquals(LeftTapMode.APP, prefs.getLeftTapMode())
        assertEquals("ru.yandex.music", prefs.getLeftTapAppPackage())
    }
    @Test fun `turning split tap on twice keeps the first remembered state`() {
        prefs.setLeftTapZoningEnabled(true)
        prefs.setSplitTapOn(true)
        prefs.setSplitTapOn(true)
        prefs.setSplitTapOn(false)
        assertTrue(prefs.isLeftTapZoningEnabled())
        assertEquals(LeftTapMode.APP, prefs.getLeftTapMode())
    }
    @Test fun `split tap off after the widget section changed the tap leaves it alone`() {
        prefs.setSplitTapOn(true)
        prefs.setLeftTapMode(LeftTapMode.APP)
        prefs.setSplitTapOn(false)
        assertTrue(prefs.isLeftTapZoningEnabled())
        assertEquals(LeftTapMode.APP, prefs.getLeftTapMode())
    }
    @Test fun `remembered state is forgotten after the restore`() {
        prefs.setSplitTapOn(true)
        prefs.setSplitTapOn(false)
        assertFalse(store.containsKey(WidgetPreferences.KEY_SPLIT_TAP_PREV_ZONING))
        assertFalse(store.containsKey(WidgetPreferences.KEY_SPLIT_TAP_PREV_MODE))
    }
    @Test fun `left tap opens an app only with zoning on in app mode`() {
        assertFalse(prefs.leftTapOpensApp())
        prefs.setLeftTapZoningEnabled(true)
        assertTrue(prefs.leftTapOpensApp())
        prefs.setLeftTapMode(LeftTapMode.SPLIT)
        assertFalse(prefs.leftTapOpensApp())
    }

    // Decision 10: the snapshot is cleared by widget-section changes, never by the switch's own write.

    @Test fun `the split switch own write keeps its snapshot`() {
        prefs.setLeftTapZoningEnabled(true)
        prefs.setSplitTapOn(true)
        assertTrue(store.containsKey(WidgetPreferences.KEY_SPLIT_TAP_PREV_ZONING))
        assertTrue(store.containsKey(WidgetPreferences.KEY_SPLIT_TAP_PREV_MODE))
    }
    @Test fun `a mode change in the widget section clears the snapshot`() {
        prefs.setLeftTapZoningEnabled(true)
        prefs.setSplitTapOn(true)
        prefs.setLeftTapMode(LeftTapMode.APP)
        assertFalse(store.containsKey(WidgetPreferences.KEY_SPLIT_TAP_PREV_ZONING))
        assertFalse(store.containsKey(WidgetPreferences.KEY_SPLIT_TAP_PREV_MODE))
    }
    @Test fun `a zoning change in the widget section clears the snapshot`() {
        prefs.setSplitTapOn(true)
        prefs.setLeftTapZoningEnabled(false)
        assertFalse(store.containsKey(WidgetPreferences.KEY_SPLIT_TAP_PREV_ZONING))
        assertFalse(store.containsKey(WidgetPreferences.KEY_SPLIT_TAP_PREV_MODE))
    }
    @Test fun `on then widget section back to split then off does not restore the stale snapshot`() {
        // Before the switch: zoning off, APP. The user then re-picks SPLIT in the widget section.
        prefs.setSplitTapOn(true)
        prefs.setLeftTapMode(LeftTapMode.APP)
        prefs.setLeftTapMode(LeftTapMode.SPLIT)
        prefs.setSplitTapOn(false)
        assertTrue(prefs.isLeftTapZoningEnabled())
        assertEquals(LeftTapMode.APP, prefs.getLeftTapMode())
    }
    @Test fun `off without a snapshot leaves zoning as is and sets app mode`() {
        prefs.setLeftTapZoningEnabled(true)
        prefs.setLeftTapMode(LeftTapMode.SPLIT)
        prefs.setSplitTapOn(false)
        assertTrue(prefs.isLeftTapZoningEnabled())
        assertEquals(LeftTapMode.APP, prefs.getLeftTapMode())
    }

    @Test fun `theme is classic until the user picks one`() {
        assertEquals(WidgetTheme.CLASSIC, prefs.getTheme())
    }

    @Test fun `setTheme round trips every theme`() {
        for (theme in WidgetTheme.entries) {
            prefs.setTheme(theme)
            assertEquals(theme, prefs.getTheme())
        }
    }

    @Test fun `an unknown stored theme falls back to classic`() {
        store[WidgetPreferences.KEY_THEME] = "from_a_newer_version"
        assertEquals(WidgetTheme.CLASSIC, prefs.getTheme())
    }

    @Test fun `each theme keeps its own opacity`() {
        prefs.setAlpha(0.8f)
        prefs.setTheme(WidgetTheme.CALM)
        assertEquals(WidgetTheme.CALM.defaultAlpha, prefs.getAlpha(), 0.001f)
        prefs.setAlpha(0.9f)
        prefs.setTheme(WidgetTheme.CLASSIC)
        assertEquals(0.8f, prefs.getAlpha(), 0.001f)
        prefs.setTheme(WidgetTheme.CALM)
        assertEquals(0.9f, prefs.getAlpha(), 0.001f)
    }

    @Test fun `opacity can be set for a theme that is not selected`() {
        prefs.setAlpha(0.9f, WidgetTheme.CALM)
        assertEquals(1f, prefs.getAlpha(), 0.001f)
        assertEquals(0.9f, prefs.getAlpha(WidgetTheme.CALM), 0.001f)
    }

    @Test fun `classic keeps the opacity key it always had`() {
        store[WidgetPreferences.KEY_ALPHA] = 0.5f
        assertEquals(0.5f, prefs.getAlpha(), 0.001f)
    }

    private fun fakeSharedPrefs(backing: MutableMap<String, Any?>): SharedPreferences {
        return object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = backing.toMutableMap()
            override fun getString(key: String, defValue: String?): String? = backing[key] as? String ?: defValue
            override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
                @Suppress("UNCHECKED_CAST") (backing[key] as? MutableSet<String>) ?: defValues
            override fun getInt(key: String, defValue: Int): Int = backing[key] as? Int ?: defValue
            override fun getLong(key: String, defValue: Long): Long = backing[key] as? Long ?: defValue
            override fun getFloat(key: String, defValue: Float): Float = backing[key] as? Float ?: defValue
            override fun getBoolean(key: String, defValue: Boolean): Boolean = backing[key] as? Boolean ?: defValue
            override fun contains(key: String): Boolean = backing.containsKey(key)
            override fun edit(): SharedPreferences.Editor = FakeEditor(backing)
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
    }

    private class FakeEditor(
        private val backing: MutableMap<String, Any?>,
    ) : SharedPreferences.Editor {
        private val pending = mutableMapOf<String, Any?>()
        private val removals = mutableSetOf<String>()
        private var clear = false
        override fun putString(key: String, value: String?): SharedPreferences.Editor { pending[key] = value; return this }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor { pending[key] = values; return this }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor { pending[key] = value; return this }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor { pending[key] = value; return this }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor { pending[key] = value; return this }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { pending[key] = value; return this }
        override fun remove(key: String): SharedPreferences.Editor { removals.add(key); return this }
        override fun clear(): SharedPreferences.Editor { clear = true; return this }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            if (clear) backing.clear()
            removals.forEach { backing.remove(it) }
            pending.forEach { (k, v) -> backing[k] = v }
            pending.clear(); removals.clear(); clear = false
        }
    }
}
