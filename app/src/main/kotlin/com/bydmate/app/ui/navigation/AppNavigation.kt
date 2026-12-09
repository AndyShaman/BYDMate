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
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.bydmate.app.ui.stats.StatsScreen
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
    val selectedRailItem = railItemFor(currentRoute)

    Scaffold(containerColor = NavyDark) { paddingValues ->
      Row(modifier = Modifier.fillMaxSize().padding(paddingValues)) {
        if (!isWelcome) {
            AppRail(
                selected = selectedRailItem,
                onSelect = { item ->
                    Trace.event(TraceArea.USER, "tab", "to" to item.route)
                    navigate(item.route) {
                        popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
            )
        }
        NavHost(
            navController = navController,
            startDestination = startDestination!!,
            modifier = Modifier.weight(1f).fillMaxHeight()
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
                    onOpenStats = { navigate(RailItem.STATS.route) },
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
            composable(RailItem.STATS.route) { entry ->
                // Same instance as Home: Stats reads the live range state Home already collects.
                val home = remember(entry) { navController.getBackStackEntry(Screen.Dashboard.route) }
                StatsScreen(
                    onOpenDrives = { navigate(Screen.Trips.route) },
                    onOpenCharges = { navigate(Screen.Charges.route) },
                    dashboardViewModel = hiltViewModel(home),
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
}

// Mockup rail: 128 px wide, 32/8 px padding, 8 px gaps, 96 px tiles, 20 px radius, 32 px icon, 22 px label.
private val RailSelectedTile = Color(0xFF2A3531)

private fun RailItem.icon(): ImageVector = when (this) {
    RailItem.HOME -> Icons.Outlined.Home
    RailItem.STATS -> Icons.Outlined.BarChart
    RailItem.AUTOMATE -> Icons.Outlined.Bolt
    RailItem.SETTINGS -> Icons.Outlined.Settings
}

private fun RailItem.labelRes(): Int = when (this) {
    RailItem.HOME -> R.string.rail_home
    RailItem.STATS -> R.string.rail_stats
    RailItem.AUTOMATE -> R.string.rail_automate
    RailItem.SETTINGS -> R.string.rail_settings
}

@Composable
private fun AppRail(selected: RailItem?, onSelect: (RailItem) -> Unit) {
    val railLabel = stringResource(R.string.rail_label)
    NavigationRail(
        modifier = Modifier.width(mockPx(128)).fillMaxHeight().semantics { contentDescription = railLabel },
        containerColor = NavBarBackground,
        windowInsets = WindowInsets(0),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = mockPx(8), vertical = mockPx(32)),
            verticalArrangement = Arrangement.spacedBy(mockPx(8)),
        ) {
            RailItem.entries.forEach { item ->
                val isSelected = item == selected
                val label = stringResource(item.labelRes())
                NavigationRailItem(
                    selected = isSelected,
                    onClick = { onSelect(item) },
                    icon = { Icon(item.icon(), contentDescription = null, modifier = Modifier.size(mockPx(32))) },
                    label = {
                        Text(
                            label,
                            fontSize = mockSp(22),
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    alwaysShowLabel = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(mockPx(96))
                        .clip(RoundedCornerShape(mockPx(20)))
                        .background(if (isSelected) RailSelectedTile else Color.Transparent),
                    colors = NavigationRailItemDefaults.colors(
                        selectedIconColor = AccentGreen,
                        selectedTextColor = AccentGreen,
                        unselectedIconColor = TextSecondary,
                        unselectedTextColor = TextSecondary,
                        indicatorColor = Color.Transparent,
                    ),
                )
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
