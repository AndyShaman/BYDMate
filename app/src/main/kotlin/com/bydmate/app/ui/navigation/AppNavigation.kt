package com.bydmate.app.ui.navigation

import com.bydmate.app.diagnostics.beginAppAction
import com.bydmate.app.diagnostics.AppDiagnosticAction
import com.bydmate.app.diagnostics.DiagnosticLogCapture
import com.bydmate.app.diagnostics.DiagnosticOutcome
import com.bydmate.app.diagnostics.record
import androidx.navigation.NavOptionsBuilder
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import com.bydmate.app.R
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.service.PrivateUpdateState
import com.bydmate.app.service.UpdateChecker
import com.bydmate.app.service.UpdateMotion
import com.bydmate.app.service.UpdateRoute
import com.bydmate.app.service.runAutomaticChecks
import com.bydmate.app.ui.charges.ChargesScreen
import com.bydmate.app.ui.automation.AutomationScreen
import com.bydmate.app.ui.dashboard.DashboardScreen
import com.bydmate.app.ui.settings.PrivateUpdateDialog
import com.bydmate.app.ui.settings.SettingsScreen
import com.bydmate.app.ui.settings.UpdateDialog
import com.bydmate.app.ui.settings.UpdateState
import com.bydmate.app.ui.theme.*
import com.bydmate.app.ui.trips.TripsScreen
import com.bydmate.app.ui.widget.onWidgetPetrolDetailOpened
import com.bydmate.app.ui.widget.widgetPetrolDetailRequested
import com.bydmate.app.ui.welcome.WelcomeScreen

// M3 NavigationBar only sets a default minimum of 80 dp, so an explicit height lowers it; each
// item centres its 32 dp indicator and label in that height, keeping at least 4 dp above and below.
private val NavBarHeight = 64.dp

// Indicator (24 dp icon + 2 x 4 dp), 4 dp to the label, 2 x 4 dp minimum item padding.
private val NavBarItemChrome = 40.dp

enum class Screen(val route: String, val labelRes: Int, val icon: ImageVector) {
    Dashboard("dashboard", R.string.nav_tab_dashboard, Icons.Outlined.Home),
    Trips("trips", R.string.nav_tab_trips, Icons.Outlined.DirectionsCar),
    Charges("charges", R.string.nav_tab_charges, Icons.Outlined.BatteryChargingFull),
    Automation("automation", R.string.nav_tab_automation, Icons.Outlined.Bolt),
    Settings("settings", R.string.nav_tab_settings, Icons.Outlined.Settings)
}

@Composable
fun AppNavigation(
    settingsRepository: SettingsRepository,
    updateChecker: UpdateChecker,
    diagnosticCapture: DiagnosticLogCapture? = null,
) {
    val navController = rememberNavController()
    val navigationScope = rememberCoroutineScope()

    fun recordNavigation(target: String, navigate: () -> DiagnosticOutcome) {
        val occurrence = diagnosticCapture?.beginAppAction(AppDiagnosticAction.NAVIGATE, target)
        if (occurrence == null) navigate()
        else navigationScope.launch { occurrence.record(started = true, outcome = { it }, block = navigate) }
    }

    fun navigate(route: String, options: NavOptionsBuilder.() -> Unit = {}) =
        recordNavigation(route) {
            navController.navigate(route, options)
            DiagnosticOutcome.SUCCESS
        }

    fun navigateBack() = recordNavigation(navController.previousBackStackEntry?.destination?.route ?: "other") {
        if (navController.popBackStack()) DiagnosticOutcome.SUCCESS else DiagnosticOutcome.SKIPPED
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val openPetrolDetail by widgetPetrolDetailRequested.collectAsStateWithLifecycle()
    val dashboardRoute = Screen.Dashboard.route
    val currentRoute = currentDestination?.route
    LaunchedEffect(openPetrolDetail, currentRoute) {
        if (!openPetrolDetail) return@LaunchedEffect
        if (currentRoute != null && currentRoute != "welcome" && currentRoute != dashboardRoute) {
            navController.navigate(dashboardRoute) {
                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    var startDestination by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        startDestination = if (settingsRepository.isSetupCompleted()) "dashboard" else "welcome"
    }

    if (startDestination == null) return // Loading

    when (updateChecker.route) {
        UpdateRoute.Upstream -> UpstreamUpdateDialogs(updateChecker)
        UpdateRoute.Private -> PrivateUpdateHost(updateChecker, normalLaunch = startDestination != "welcome")
        UpdateRoute.Disabled -> Unit
    }

    // The assistant's alias suggestion: one app-wide Save / Dismiss confirmation, whichever screen is open.
    com.bydmate.app.ui.settings.AliasProposalHost()

    val isWelcome = currentDestination?.route == "welcome"
    // Grows past NavBarHeight only once a large text size makes the label too tall for it.
    // The bar pads itself by its bottom window inset inside this height, so the inset is added on top.
    val density = LocalDensity.current
    val navBarHeight = maxOf(
        NavBarHeight,
        with(density) { MaterialTheme.typography.labelMedium.lineHeight.toDp() } + NavBarItemChrome,
    ) + with(density) { NavigationBarDefaults.windowInsets.getBottom(density).toDp() }

    Scaffold(
        containerColor = NavyDark,
        bottomBar = {
            if (!isWelcome) {
                NavigationBar(
                    modifier = Modifier.height(navBarHeight),
                    containerColor = NavBarBackground
                ) {
                    Screen.entries.forEach { screen ->
                        NavigationBarItem(
                            icon = {
                                Icon(
                                    imageVector = screen.icon,
                                    contentDescription = stringResource(screen.labelRes)
                                )
                            },
                            label = {
                                Text(
                                    stringResource(screen.labelRes),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            selected = currentDestination?.hierarchy?.any { it.route == screen.route } == true,
                            onClick = {
                                Trace.event(TraceArea.USER, "tab", "to" to screen.route)
                                navigate(screen.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = AccentGreen,
                                selectedTextColor = AccentGreen,
                                unselectedIconColor = TextMuted,
                                unselectedTextColor = TextMuted,
                                indicatorColor = NavIndicator
                            )
                        )
                    }
                }
            }
        }
    ) { paddingValues ->
        NavHost(
            navController = navController,
            startDestination = startDestination!!,
            modifier = Modifier.padding(paddingValues)
        ) {
            composable("welcome") {
                WelcomeScreen(
                    onComplete = {
                        navigate("dashboard") {
                            popUpTo("welcome") { inclusive = true }
                        }
                    }
                )
            }
            composable(Screen.Dashboard.route) {
                // Same tab switch as the bottom bar's Settings item.
                val openSettingsTab = {
                    navController.navigate(Screen.Settings.route) {
                        popUpTo(navController.graph.findStartDestination().id) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                }
                DashboardScreen(
                    openPetrolDetail = openPetrolDetail,
                    onPetrolDetailOpened = ::onWidgetPetrolDetailOpened,
                    onOpenTechPanel = { navigate("tech_panel") },
                    onOpenTrips = {
                        navigate(Screen.Trips.route) {
                            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                    onOpenSettings = {
                        recordNavigation(Screen.Settings.route) {
                            openSettingsTab()
                            DiagnosticOutcome.SUCCESS
                        }
                    },
                    // Settings first: the periods screen takes its view model from that entry,
                    // and Back lands on Settings.
                    onOpenTariffPeriods = {
                        recordNavigation("tariff_periods") {
                            openSettingsTab()
                            // The restored Settings stack may already end on the periods screen.
                            navController.navigate("tariff_periods") { launchSingleTop = true }
                            DiagnosticOutcome.SUCCESS
                        }
                    },
                )
            }
            composable(Screen.Trips.route) {
                TripsScreen(onOpenTemperature = { navigate("trip_temperature") })
            }
            composable(Screen.Charges.route) {
                ChargesScreen(onNavigateSettings = { navigate(Screen.Settings.route) })
            }
            composable(Screen.Automation.route) { AutomationScreen() }
            composable(Screen.Settings.route) {
                SettingsScreen(
                    onNavigateToAgentChat = { navigate("agent_chat") },
                    onNavigateToVoiceJournal = { navigate("voice_journal") },
                    onNavigateToVoiceUserPhrases = { navigate("voice_user_phrases") },
                    onNavigateToTariffPeriods = { navigate("tariff_periods") },
                )
            }
            composable("trip_temperature") {
                com.bydmate.app.ui.trips.TripTemperatureScreen(onBack = { navigateBack() })
            }
            composable("tech_panel") {
                com.bydmate.app.ui.tech.TechPanelScreen(onBack = { navigateBack() })
            }
            composable("tariff_periods") { entry ->
                // The settings entry's own view model: the periods list, the recalc status and
                // the summary line under the «Otwórz» button all live in that one instance.
                val settingsEntry = remember(entry) { navController.getBackStackEntry(Screen.Settings.route) }
                com.bydmate.app.ui.settings.TariffPeriodsScreen(
                    onBack = { navigateBack() },
                    viewModel = hiltViewModel(settingsEntry),
                )
            }
            composable("agent_chat") {
                com.bydmate.app.ui.debug.AgentChatScreen(onBack = { navigateBack() })
            }
            composable("voice_journal") {
                com.bydmate.app.ui.debug.VoiceJournalScreen(onBack = { navigateBack() })
            }
            composable("voice_user_phrases") {
                com.bydmate.app.ui.settings.VoiceUserPhrasesScreen(onBack = { navigateBack() })
            }
        }
    }
}

@Composable
private fun PostInstallReminderDialog(version: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        ScaledDialogContent {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() }
                    ) { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = CardSurface),
                    modifier = Modifier
                        .fillMaxWidth(0.55f)
                        .clickable { /* absorb */ }
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(stringResource(R.string.nav_autostart_dialog_title, version), color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text(
                            stringResource(R.string.nav_autostart_dialog_body),
                            color = TextSecondary, fontSize = 14.sp
                        )
                        Button(
                            onClick = {
                                com.bydmate.app.util.AutostartScreen.open(context)
                                onDismiss()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = AccentGreen)
                        ) {
                            Text(stringResource(R.string.nav_autostart_dialog_button), color = Color.Black, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}


@Composable
private fun UpstreamUpdateDialogs(updateChecker: UpdateChecker) {
    // Check for updates automatically when the app starts.
    // UpdateChecker throttles requests itself (10 min between actual GitHub calls).
    val autoCheckContext = LocalContext.current
    val autoCheckScope = rememberCoroutineScope()
    var autoUpdateInfo by remember { mutableStateOf<UpdateChecker.UpdateInfo?>(null) }
    var autoUpdateState by remember { mutableStateOf<UpdateState?>(null) }
    var autoUpdateDownloadJob by remember { mutableStateOf<Job?>(null) }

    val currentAppVersion = remember {
        runCatching {
            autoCheckContext.packageManager.getPackageInfo(autoCheckContext.packageName, 0).versionName ?: "?"
        }.getOrDefault("?")
    }
    LaunchedEffect(Unit) {
        if (!UpdateChecker.isAutoCheckEnabled(autoCheckContext)) return@LaunchedEffect
        try {
            val info = updateChecker.checkForUpdate(autoCheckContext, forceCheck = false)
            if (info != null) {
                autoUpdateInfo = info
                autoUpdateState = UpdateState.Available(version = info.version, notes = info.releaseNotes)
            }
        } catch (_: Exception) {
            // Ignore silently — offline, rate limit, and similar cases.
        }
    }
    autoUpdateState?.let { dialogState ->
        UpdateDialog(
            currentVersion = currentAppVersion,
            state = dialogState,
            onCheck = {
                val info = autoUpdateInfo ?: return@UpdateDialog
                autoUpdateState = UpdateState.Downloading(info.version, autoCheckContext.getString(R.string.update_downloading_start))
                autoUpdateDownloadJob = autoCheckScope.launch {
                    try {
                        updateChecker.downloadAndInstall(autoCheckContext, info) { progress ->
                            // Ignore late progress after cancellation (Close pressed),
                            // otherwise a closed dialog returns in Downloading.
                            if (isActive) {
                                autoUpdateState = UpdateState.Downloading(info.version, progress)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e // cooperative cancellation from onDismiss, not an error
                    } catch (e: Exception) {
                        autoUpdateState = UpdateState.Error(e.message ?: "Download failed")
                    }
                }
            },
            onDismiss = {
                autoUpdateDownloadJob?.cancel()
                autoUpdateDownloadJob = null
                autoUpdateState = null
                autoUpdateInfo = null
            }
        )
    }

    // Post-install reminder: first launch of a new version reminds about Disable background Apps.
    var showPostInstallReminder by remember {
        mutableStateOf(UpdateChecker.getLastSeenVersion(autoCheckContext) != currentAppVersion)
    }
    if (showPostInstallReminder) {
        PostInstallReminderDialog(
            version = currentAppVersion,
            onDismiss = {
                UpdateChecker.setLastSeenVersion(autoCheckContext, currentAppVersion)
                showPostInstallReminder = false
            }
        )
    }
}

@Composable
private fun PrivateUpdateHost(updateChecker: UpdateChecker, normalLaunch: Boolean) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val flow = remember(updateChecker, context) { updateChecker.privateFlow(context) } ?: return
    val status by flow.state.collectAsStateWithLifecycle()
    val visible by flow.visible.collectAsStateWithLifecycle()
    val autoCheckChanged by updateChecker.autoCheckChanged.collectAsStateWithLifecycle()
    var actionJob by remember { mutableStateOf<Job?>(null) }
    var moving by remember { mutableStateOf(flow.currentMotion == UpdateMotion.Driving) }

    LaunchedEffect(flow, lifecycle, normalLaunch, autoCheckChanged) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            flow.reconcile()
            if (normalLaunch) flow.runAutomaticChecks(context)
        }
    }
    LaunchedEffect(flow, lifecycle, visible) {
        if (!visible) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                while (isActive) {
                    moving = flow.currentMotion == UpdateMotion.Driving
                    if (moving) flow.invalidateParkedConfirmation()
                    delay(500)
                }
            } finally {
                flow.invalidateParkedConfirmation()
            }
        }
    }
    if (visible && !moving && flow.currentMotion != UpdateMotion.Driving) {
        PrivateUpdateDialog(
            status = status,
            onAction = {
                if (actionJob?.isActive != true) {
                    fun foreground() = lifecycle.currentState == Lifecycle.State.RESUMED
                    actionJob = scope.launch {
                        when (status) {
                            is PrivateUpdateState.Available, PrivateUpdateState.TransferFailed -> flow.download()
                            is PrivateUpdateState.Ready, PrivateUpdateState.InstallerUnavailable ->
                                flow.install(foreground = ::foreground)
                            PrivateUpdateState.ConfirmParked ->
                                flow.install(confirmedParked = true, foreground = ::foreground)
                            PrivateUpdateState.PermissionRequired -> flow.openPermissionSettings(::foreground)
                            else -> flow.check(manual = true)
                        }
                    }
                }
            },
            onCancel = { actionJob?.cancel() },
            onDismiss = {
                actionJob?.cancel()
                flow.dismiss()
            },
        )
    }
}
