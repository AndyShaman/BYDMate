package com.bydmate.app.data.local

import android.content.Context
import android.content.SharedPreferences
import com.bydmate.app.ui.theme.ThemeMode
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalePreferencesThemeTest {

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
        every { prefs.contains(any()) } answers { store.containsKey(firstArg<String>()) }
        every { prefs.edit() } returns editor

        val ctx = mockk<Context>()
        every { ctx.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE) } returns prefs
        return ctx to prefs
    }

    @Test
    fun `constants match expected file and key names`() {
        assertEquals("bydmate_locale", LocalePreferences.FILE)
        assertEquals("theme_mode", LocalePreferences.KEY_THEME_MODE)
    }

    @Test
    fun `defaults to AUTO when theme_mode key is absent`() {
        val (ctx, prefs) = mockSetup(emptyMap())
        assertEquals(ThemeMode.AUTO, LocalePreferences.readThemeMode(prefs))
        assertEquals(ThemeMode.AUTO, LocalePreferences(ctx).getThemeMode())
    }

    @Test
    fun `round-trips AUTO DARK and LIGHT under theme_mode in bydmate_locale`() {
        val (ctx, prefs) = mockSetup(emptyMap())
        val lp = LocalePreferences(ctx)

        for (mode in listOf(ThemeMode.DARK, ThemeMode.LIGHT, ThemeMode.AUTO)) {
            lp.setThemeMode(mode)
            assertEquals(mode, lp.getThemeMode())
            assertEquals(mode, LocalePreferences.readThemeMode(prefs))
            assertEquals(mode.key, prefs.getString(LocalePreferences.KEY_THEME_MODE, null))
        }
    }

    @Test
    fun `unknown string value falls back to AUTO`() {
        val (ctx, prefs) = mockSetup(mapOf("theme_mode" to "midnight"))
        assertEquals(ThemeMode.AUTO, LocalePreferences.readThemeMode(prefs))
        assertEquals(ThemeMode.AUTO, LocalePreferences(ctx).getThemeMode())
    }

    @Test
    fun `wrong value type throws ClassCastException internally and falls back to AUTO`() {
        val (ctx, prefs) = mockSetup(emptyMap())
        prefs.edit().putInt("theme_mode", 1).commit()

        assertEquals(ThemeMode.AUTO, LocalePreferences.readThemeMode(prefs))
        assertEquals(ThemeMode.AUTO, LocalePreferences(ctx).getThemeMode())
    }
}
