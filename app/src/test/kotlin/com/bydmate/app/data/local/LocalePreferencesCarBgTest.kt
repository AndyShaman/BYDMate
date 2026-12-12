package com.bydmate.app.data.local

import android.content.Context
import android.content.SharedPreferences
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.DashboardBgMode
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalePreferencesCarBgTest {

    private fun mockSetup(initial: Map<String, Any?>): Pair<Context, SharedPreferences> {
        val store = initial.toMutableMap()
        val editor = mockk<SharedPreferences.Editor>()
        every { editor.putString(any(), any()) } answers {
            store[firstArg<String>()] = secondArg<String?>(); editor
        }
        every { editor.putInt(any(), any()) } answers {
            store[firstArg<String>()] = secondArg<Int>(); editor
        }
        every { editor.putBoolean(any(), any()) } answers {
            store[firstArg<String>()] = secondArg<Boolean>(); editor
        }
        every { editor.putFloat(any(), any()) } answers {
            store[firstArg<String>()] = secondArg<Float>(); editor
        }
        every { editor.remove(any()) } answers {
            store.remove(firstArg<String>()); editor
        }
        every { editor.clear() } answers {
            store.clear(); editor
        }
        every { editor.apply() } just Runs
        every { editor.commit() } returns true

        val prefs = mockk<SharedPreferences>()
        // Mirrors the platform: a value of another type under the key throws ClassCastException.
        every { prefs.getString(any(), any()) } answers {
            store[firstArg<String>()] as String? ?: secondArg<String?>()
        }
        every { prefs.getInt(any(), any()) } answers {
            store[firstArg<String>()] as Int? ?: secondArg<Int>()
        }
        every { prefs.contains(any()) } answers { store.containsKey(firstArg<String>()) }
        every { prefs.edit() } returns editor

        val ctx = mockk<Context>()
        every { ctx.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE) } returns prefs
        return ctx to prefs
    }

    @Test
    fun `constants match expected additive keys in bydmate_locale`() {
        assertEquals("bydmate_locale", LocalePreferences.FILE)
        assertEquals("dashboard_bg_mode", LocalePreferences.KEY_DASHBOARD_BG_MODE)
        assertEquals("dashboard_bg_preset", LocalePreferences.KEY_DASHBOARD_BG_PRESET)
        assertEquals("last_detected_autotype", LocalePreferences.KEY_LAST_DETECTED_AUTOTYPE)
    }

    @Test
    fun `defaults when dashboard background keys are absent`() {
        val (ctx, prefs) = mockSetup(emptyMap())
        val lp = LocalePreferences(ctx)

        assertEquals(DashboardBgMode.AUTO, LocalePreferences.readDashboardBgMode(prefs))
        assertEquals(DashboardBgMode.AUTO, lp.getDashboardBgMode())

        assertNull(LocalePreferences.readDashboardBgPreset(prefs))
        assertNull(lp.getDashboardBgPreset())

        assertNull(LocalePreferences.readLastDetectedAutoType(prefs))
        assertNull(lp.getLastDetectedAutoType())
    }

    @Test
    fun `round-trips mode preset including null clear and detected autoType`() {
        val (ctx, prefs) = mockSetup(emptyMap())
        val lp = LocalePreferences(ctx)

        for (mode in listOf(
            DashboardBgMode.PRESET,
            DashboardBgMode.CUSTOM_PHOTO,
            DashboardBgMode.NONE,
            DashboardBgMode.AUTO,
        )) {
            lp.setDashboardBgMode(mode)
            assertEquals(mode, lp.getDashboardBgMode())
            assertEquals(mode, LocalePreferences.readDashboardBgMode(prefs))
            assertEquals(mode.key, prefs.getString(LocalePreferences.KEY_DASHBOARD_BG_MODE, null))
        }

        for (preset in listOf(CarPresetId.LEOPARD_3, CarPresetId.SEAL, CarPresetId.DENZA_Z9GT)) {
            lp.setDashboardBgPreset(preset)
            assertEquals(preset, lp.getDashboardBgPreset())
            assertEquals(preset, LocalePreferences.readDashboardBgPreset(prefs))
            assertEquals(preset.key, prefs.getString(LocalePreferences.KEY_DASHBOARD_BG_PRESET, null))
        }
        lp.setDashboardBgPreset(null)
        assertNull(lp.getDashboardBgPreset())
        assertNull(LocalePreferences.readDashboardBgPreset(prefs))

        lp.setLastDetectedAutoType(260)
        assertEquals(260, lp.getLastDetectedAutoType())
        assertEquals(260, LocalePreferences.readLastDetectedAutoType(prefs))
        assertEquals(260, prefs.getInt(LocalePreferences.KEY_LAST_DETECTED_AUTOTYPE, -1))
    }

    @Test
    fun `invalid and sentinel stored values fall back to safe defaults`() {
        val (ctx, prefs) = mockSetup(
            mapOf(
                LocalePreferences.KEY_DASHBOARD_BG_MODE to "invalid_mode",
                LocalePreferences.KEY_DASHBOARD_BG_PRESET to "unknown_preset",
            ),
        )
        val lp = LocalePreferences(ctx)

        assertEquals(DashboardBgMode.AUTO, LocalePreferences.readDashboardBgMode(prefs))
        assertEquals(DashboardBgMode.AUTO, lp.getDashboardBgMode())
        assertNull(LocalePreferences.readDashboardBgPreset(prefs))
        assertNull(lp.getDashboardBgPreset())

        for (sentinel in listOf(0, 255, 65535, -5)) {
            prefs.edit().putInt(LocalePreferences.KEY_LAST_DETECTED_AUTOTYPE, sentinel).commit()
            assertNull("sentinel $sentinel", LocalePreferences.readLastDetectedAutoType(prefs))
            assertNull("sentinel $sentinel", lp.getLastDetectedAutoType())
        }
    }

    @Test
    fun `wrong stored value types throw ClassCastException internally and fall back safely`() {
        val (ctx, prefs) = mockSetup(emptyMap())
        prefs.edit()
            .putInt(LocalePreferences.KEY_DASHBOARD_BG_MODE, 1)
            .putBoolean(LocalePreferences.KEY_DASHBOARD_BG_PRESET, true)
            .putString(LocalePreferences.KEY_LAST_DETECTED_AUTOTYPE, "260")
            .commit()

        val lp = LocalePreferences(ctx)
        assertEquals(DashboardBgMode.AUTO, LocalePreferences.readDashboardBgMode(prefs))
        assertEquals(DashboardBgMode.AUTO, lp.getDashboardBgMode())
        assertNull(LocalePreferences.readDashboardBgPreset(prefs))
        assertNull(lp.getDashboardBgPreset())
        assertNull(LocalePreferences.readLastDetectedAutoType(prefs))
        assertNull(lp.getLastDetectedAutoType())
    }
}
