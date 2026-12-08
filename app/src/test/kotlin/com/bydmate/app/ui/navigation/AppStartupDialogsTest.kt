package com.bydmate.app.ui.navigation

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Startup wiring contract; dialogs themselves remain available in Settings. */
class AppStartupDialogsTest {
    private val source = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .map { File(it, "app/src/main/kotlin/com/bydmate/app/ui/navigation/AppNavigation.kt") }
        .first { it.isFile }.readText()

    @Test fun startupDoesNotSolicitDonations() {
        assertFalse("Startup must not schedule or show donation prompts", source.contains("Donation", ignoreCase = true))
        assertFalse("Support dialog must be opened only from Settings", source.contains("DonateDialog"))
    }

    @Test fun privateDiscoveryReconcilesOnEveryForegroundWithoutOpeningAnInstaller() {
        val privateHost = source.substringAfter("private fun PrivateUpdateHost(", "")
        assertTrue("The private updater is hosted at app startup", privateHost.isNotEmpty())
        assertTrue(privateHost.contains("repeatOnLifecycle(Lifecycle.State.RESUMED)"))
        assertTrue(privateHost.contains("flow.reconcile()"))
        assertTrue(privateHost.contains("flow.runAutomaticChecks("))
    }

    @Test fun updateDialogRemainsAvailable() {
        assertTrue(source.contains("updateChecker.checkForUpdate("))
        assertTrue(source.contains("UpdateDialog("))
    }

    @Test fun postUpdateAutostartRunsForEveryUpdateRoute() {
        // The car installs from the private channel: the effect must not live in one route's host.
        val navigation = source.substringAfter("fun AppNavigation(").substringBefore("private fun UpstreamUpdateDialogs(")
        assertTrue(navigation.contains("PostUpdateAutostartEffect(enabled = startDestination != \"welcome\")"))
        val upstream = source.substringAfter("private fun UpstreamUpdateDialogs(").substringBefore("private fun PrivateUpdateHost(")
        assertFalse(upstream.contains("PostUpdateAutostart"))
    }

    @Test fun newVersionOpensAutostartScreenFromLaunchedEffectNotDialog() {
        assertFalse(source.contains("PostInstallReminderDialog"))
        val effect = source.substringAfter("LaunchedEffect(currentAppVersion, enabled)", "")
        assertTrue("Post-update autostart runs in a LaunchedEffect", effect.isNotEmpty())
        assertTrue(effect.contains("PostUpdateAutostart.decide("))
        assertTrue(effect.contains("AutostartScreen.open("))
        assertTrue(effect.contains("setLastSeenVersion("))
    }
}
