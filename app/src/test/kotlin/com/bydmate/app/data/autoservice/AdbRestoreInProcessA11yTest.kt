package com.bydmate.app.data.autoservice

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.helper.HelperBinderProtocol
import io.mockk.mockk
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The app's own a11y enable (#440 fallback, and the one before the restore dialog) removes our
 * service, pauses so the framework drops it, and lists it again. Another app or the owner can
 * change the shared list inside that pause; the re-add must not write the old snapshot over it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AdbRestoreInProcessA11yTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val ours = HelperBinderProtocol.ACCESSIBILITY_SERVICE_COMPONENT

    private fun list(): List<String> =
        Settings.Secure.getString(ctx.contentResolver, KEY).orEmpty().split(':').filter { it.isNotEmpty() }

    private fun system() = AndroidAdbRestoreSystem(
        ctx, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
    )

    @Test
    fun `a service another app lists during the pause is kept`() {
        Settings.Secure.putString(ctx.contentResolver, KEY, "com.other/com.other.A:$ours")
        val sys = system()
        sys.rebindPause = {
            Settings.Secure.putString(ctx.contentResolver, KEY, (list() + "com.third/com.third.C").joinToString(":"))
        }

        assertTrue(sys.enableAccessibilityServiceInProcess())

        val after = list()
        assertTrue(after.toString(), "com.third/com.third.C" in after)
        assertTrue(after.toString(), "com.other/com.other.A" in after)
        assertTrue(after.toString(), ours in after)
    }

    @Test
    fun `a service another app drops during the pause stays dropped`() {
        Settings.Secure.putString(ctx.contentResolver, KEY, "com.other/com.other.A:$ours")
        val sys = system()
        sys.rebindPause = { Settings.Secure.putString(ctx.contentResolver, KEY, "") }

        assertTrue(sys.enableAccessibilityServiceInProcess())

        assertTrue(list().toString(), list() == listOf(ours))
    }

    private companion object {
        const val KEY = "enabled_accessibility_services"
    }
}
