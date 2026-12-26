package com.bydmate.app.ui.navigation

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.ui.Alignment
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
import androidx.compose.material.icons.outlined.Route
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.hilt.navigation.compose.hiltViewModel
import com.bydmate.app.R
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import com.bydmate.app.data.docs.ChangelogBadgePolicy
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.service.UpdateChecker
import com.bydmate.app.ui.charges.ChargesPeriod
import com.bydmate.app.ui.charges.ChargesScreen
import com.bydmate.app.ui.automation.AutomationScreen
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.dashboard.DashboardScreen
import com.bydmate.app.ui.docs.ChangelogScreen
import com.bydmate.app.ui.docs.DocsNavigationTarget
import com.bydmate.app.ui.docs.UserGuideScreen
import com.bydmate.app.ui.settings.DonateDialog
import com.bydmate.app.ui.settings.DonateEntry
import com.bydmate.app.ui.settings.DonationReminder
import com.bydmate.app.ui.settings.SettingsDestination
import com.bydmate.app.ui.settings.SettingsScreen
import com.bydmate.app.ui.settings.SettingsSearchIndex
import com.bydmate.app.ui.settings.SettingsSection
import com.bydmate.app.ui.settings.UpdateDialog
import com.bydmate.app.ui.settings.UpdateState
import com.bydmate.app.ui.setup.AssistantSetupScreen
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ScaledDialogContent
import com.bydmate.app.ui.trips.TripPeriod
import com.bydmate.app.ui.trips.TripsScreen
import com.bydmate.app.ui.welcome.WelcomeScreen
import com.bydmate.app.ui.yearinreview.YearInReviewScreen

// M3 NavigationBar only sets a default minimum of 80 dp, so an explicit height lowers it; each
// item centres its 32 dp indicator and label in that height, keeping at least 4 dp above and below.
private val NavBarHeight = 64.dp
private val NavRailWidth = 88.dp

// Indicator (24 dp icon + 2 x 4 dp), 4 dp to the label, 2 x 4 dp minimum item padding.
private val NavBarItemChrome = 40.dp
private const val ROUTE_ASSISTANT_SETUP = "assistant_setup"
private const val ROUTE_INAPP_CHANGELOG = "inapp_changelog"
private const val ROUTE_INAPP_GUIDE = "inapp_guide"
private const val ROUTE_YEAR_IN_REVIEW = "year_in_review_2026"

enum class Screen(val route: String, val labelRes: Int, val icon: ImageVector) {
    Dashboard("dashboard", R.string.nav_tab_dashboard, Icons.Outlined.Home),
    Tech("tech_panel", R.string.tech_title, Icons.Outlined.DirectionsCar),
    Trips("trips", R.string.nav_tab_trips, Icons.Outlined.Route),
    Charges("charges", R.string.nav_tab_charges, Icons.Outlined.BatteryChargingFull),
    Automation("automation", R.string.nav_tab_automation, Icons.Outlined.Bolt),
    Settings("settings", R.string.nav_tab_settings, Icons.Outlined.Settings)
}

@Composable
fun AppNavigation(
    settingsRepository: SettingsRepository,
    updateChecker: UpdateChecker
) {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination

    val autoCheckContext = LocalContext.current
    val localePrefs = remember(autoCheckContext) { LocalePreferences(autoCheckContext) }
    // Fast path: once setup was completed, render Dashboard on the very first frame using the
    // synchronous SharedPreferences mirror instead of waiting for a Room read.
    var startDestination by remember {
        mutableStateOf(if (localePrefs.isSetupCompletedMirror()) "dashboard" else null)
    }

    LaunchedEffect(Unit) {
        if (startDestination == null) {
            val completed = settingsRepository.isSetupCompleted()
            if (completed) localePrefs.markSetupCompletedMirror()
            startDestination = if (completed) "dashboard" else "welcome"
        }
    }

    if (startDestination == null) return // Loading

    // Автоматическая проверка обновлений при запуске приложения.
    // UpdateChecker сам throttle-ит запросы (10 мин между реальными походами в GitHub).
    val autoCheckScope = rememberCoroutineScope()
    var autoUpdateInfo by remember { mutableStateOf<UpdateChecker.UpdateInfo?>(null) }
    var autoUpdateState by remember { mutableStateOf<UpdateState?>(null) }
    var autoUpdateDownloadJob by remember { mutableStateOf<Job?>(null) }

    val packageInfo = remember {
        runCatching {
            autoCheckContext.packageManager.getPackageInfo(autoCheckContext.packageName, 0)
        }.getOrNull()
    }
    val currentAppVersion = packageInfo?.versionName ?: "?"
    val isUpgradeInstall = remember(packageInfo, autoCheckContext) {
        (packageInfo != null && packageInfo.lastUpdateTime > packageInfo.firstInstallTime) ||
            UpdateChecker.getLastSeenVersion(autoCheckContext) != null
    }
    var showUpdateBadge by remember { mutableStateOf(false) }
    LaunchedEffect(startDestination, currentAppVersion, isUpgradeInstall) {
        showUpdateBadge = ChangelogBadgePolicy.evaluateAndSeedIfCleanInstall(
            localePrefs = localePrefs,
            currentVersion = currentAppVersion,
            setupCompleted = startDestination == "dashboard",
            isUpgrade = isUpgradeInstall,
        )
    }
    val markChangelogSeen: () -> Unit = {
        localePrefs.setLastSeenChangelogVersion(currentAppVersion)
        showUpdateBadge = false
    }
    // Donation prompt: from the second entry of a new version onward (the first entry is taken
    // by the post-install reminder), at most once per version, never after opt-out. Shown
    // before the update dialog — support first, then offer the update once it is dismissed.
    var showDonation by remember { mutableStateOf(false) }
    LaunchedEffect(startDestination) {
        if (startDestination == "dashboard" &&
            UpdateChecker.getLastSeenVersion(autoCheckContext) == currentAppVersion &&
            DonationReminder.shouldShow(autoCheckContext, currentAppVersion)
        ) {
            DonationReminder.markSeen(autoCheckContext, currentAppVersion)
            showDonation = true
        }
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
            // тихо игнорируем — оффлайн, rate-limit и т.п.
        }
    }
    if (!showDonation) autoUpdateState?.let { dialogState ->
        UpdateDialog(
            currentVersion = currentAppVersion,
            state = dialogState,
            onCheck = {
                val info = autoUpdateInfo ?: return@UpdateDialog
                autoUpdateState = UpdateState.Downloading(info.version, autoCheckContext.getString(R.string.update_downloading_start))
                autoUpdateDownloadJob = autoCheckScope.launch {
                    try {
                        updateChecker.downloadAndInstall(autoCheckContext, info) { progress ->
                            // Игнорируем поздний прогресс после отмены (нажат Закрыть),
                            // иначе закрытый диалог «воскресает» в Downloading.
                            if (isActive) {
                                autoUpdateState = UpdateState.Downloading(info.version, progress)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e // кооперативная отмена из onDismiss, не ошибка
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

    // Post-install reminder: первый запуск новой версии → напомнить про Disable background Apps.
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

    if (showDonation) {
        DonateDialog(
            entry = DonateEntry.AUTO,
            onDismiss = { showDonation = false },
            onAlreadySupported = {
                DonationReminder.setOptedOut(autoCheckContext)
                showDonation = false
            },
        )
    }

    val hideBottomBar = currentDestination?.route == "welcome" ||
        currentDestination?.route == ROUTE_ASSISTANT_SETUP ||
        currentDestination?.route == ROUTE_INAPP_CHANGELOG ||
        currentDestination?.route == ROUTE_INAPP_GUIDE ||
        currentDestination?.route == ROUTE_YEAR_IN_REVIEW
    val useRail = useVerticalNavRail(LocalConfiguration.current.screenWidthDp)
    // Pop up to Dashboard rather than findStartDestination(): on first launch the graph starts on
    // "welcome" which is popped on finish, so findStartDestination() misses and piles up duplicates.
    val switchTab: (String) -> Unit = { route ->
        navController.navigate(route) {
            popUpTo(Screen.Dashboard.route) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }
    var pendingTripsPeriod by remember { mutableStateOf<TripPeriod?>(null) }
    var pendingTripDetail by remember { mutableStateOf<TripEntity?>(null) }
    var pendingChargesPeriod by remember { mutableStateOf<ChargesPeriod?>(null) }
    var pendingSettingsDestination by remember { mutableStateOf<SettingsDestination?>(null) }

    val colors = BydTheme.colors
    if (useRail) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.navyDark)
                .systemBarsPadding()
        ) {
            if (!hideBottomBar) {
                AppNavigationRail(
                    currentDestination = currentDestination,
                    showSettingsBadge = showUpdateBadge,
                    onSelect = { screen ->
                        Trace.event(TraceArea.USER, "tab", "to" to screen.route)
                        switchTab(screen.route)
                    },
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            ) {
                AppNavHost(
                    navController = navController,
                    startDestination = startDestination!!,
                    switchTab = switchTab,
                    pendingTripsPeriod = pendingTripsPeriod,
                    onSetPendingTripsPeriod = { pendingTripsPeriod = it },
                    pendingTripDetail = pendingTripDetail,
                    onSetPendingTripDetail = { pendingTripDetail = it },
                    pendingChargesPeriod = pendingChargesPeriod,
                    onSetPendingChargesPeriod = { pendingChargesPeriod = it },
                    pendingSettingsDestination = pendingSettingsDestination,
                    onSetPendingSettingsDestination = { pendingSettingsDestination = it },
                    showUpdateBadge = showUpdateBadge,
                    onMarkChangelogSeen = markChangelogSeen,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    } else {
        // Grows past NavBarHeight only once a large text size makes the label too tall for it.
        // The bar pads itself by its bottom window inset inside this height, so the inset is added on top.
        val density = LocalDensity.current
        val navBarHeight = maxOf(
            NavBarHeight,
            with(density) { MaterialTheme.typography.labelMedium.lineHeight.toDp() } + NavBarItemChrome,
        ) + with(density) { NavigationBarDefaults.windowInsets.getBottom(density).toDp() }

        Scaffold(
            containerColor = colors.navyDark,
            bottomBar = {
                if (!hideBottomBar) {
                    NavigationBar(
                        modifier = Modifier.height(navBarHeight),
                        containerColor = colors.navBarBackground
                    ) {
                        Screen.entries.forEach { screen ->
                            NavigationBarItem(
                                icon = {
                                    NavTabIconBox(
                                        icon = screen.icon,
                                        contentDescription = stringResource(screen.labelRes),
                                        showDot = showUpdateBadge && screen == Screen.Settings,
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
                                    switchTab(screen.route)
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = colors.accentGreen,
                                    selectedTextColor = colors.accentGreen,
                                    unselectedIconColor = colors.navInactive,
                                    unselectedTextColor = colors.navInactive,
                                    indicatorColor = colors.navIndicator
                                )
                            )
                        }
                    }
                }
            }
        ) { paddingValues ->
            AppNavHost(
                navController = navController,
                startDestination = startDestination!!,
                switchTab = switchTab,
                pendingTripsPeriod = pendingTripsPeriod,
                onSetPendingTripsPeriod = { pendingTripsPeriod = it },
                pendingTripDetail = pendingTripDetail,
                onSetPendingTripDetail = { pendingTripDetail = it },
                pendingChargesPeriod = pendingChargesPeriod,
                onSetPendingChargesPeriod = { pendingChargesPeriod = it },
                pendingSettingsDestination = pendingSettingsDestination,
                onSetPendingSettingsDestination = { pendingSettingsDestination = it },
                showUpdateBadge = showUpdateBadge,
                onMarkChangelogSeen = markChangelogSeen,
                modifier = Modifier.padding(paddingValues),
            )
        }
    }
}

@Composable
private fun AppNavigationRail(
    currentDestination: NavDestination?,
    showSettingsBadge: Boolean,
    onSelect: (Screen) -> Unit,
) {
    val colors = BydTheme.colors
    val polish = BydTheme.polish
    val renderRailItem: @Composable (Screen, Modifier) -> Unit = { screen, itemModifier ->
        val isSelected = currentDestination?.hierarchy?.any { it.route == screen.route } == true
        val contentColor = if (isSelected) colors.accentGreen else colors.navInactive
        val pillShape = RoundedCornerShape(16.dp)
        val indicatorModifier = if (isSelected) {
            Modifier
                .size(width = 52.dp, height = 32.dp)
                .clip(pillShape)
                .background(Brush.verticalGradient(listOf(polish.pillActiveTop, polish.pillActiveBottom)), pillShape)
                .border(1.dp, polish.pillActiveBorder, pillShape)
                .drawWithContent {
                    drawContent()
                    val insetX = 12.dp.toPx()
                    val strokePx = 1.dp.toPx()
                    if (size.width > insetX * 2f) {
                        drawLine(
                            color = polish.glassHighlight,
                            start = Offset(insetX, strokePx * 0.5f),
                            end = Offset(size.width - insetX, strokePx * 0.5f),
                            strokeWidth = strokePx,
                        )
                    }
                }
        } else {
            Modifier
                .size(width = 52.dp, height = 32.dp)
                .clip(pillShape)
        }
        Column(
            modifier = itemModifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .semantics { selected = isSelected }
                .clickable(role = Role.Tab, onClick = { onSelect(screen) }),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = indicatorModifier,
                contentAlignment = Alignment.Center,
            ) {
                NavTabIconBox(
                    icon = screen.icon,
                    contentDescription = null,
                    showDot = showSettingsBadge && screen == Screen.Settings,
                    tint = contentColor,
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(screen.labelRes),
                color = contentColor,
                fontSize = 11.sp,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    Row(
        modifier = Modifier
            .width(NavRailWidth)
            .fillMaxHeight()
            .background(colors.navBarBackground)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(vertical = 8.dp, horizontal = 4.dp),
        ) {
            if (maxHeight < 360.dp) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Screen.entries.forEach { screen ->
                        renderRailItem(screen, Modifier.heightIn(min = 56.dp))
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Screen.entries.forEach { screen ->
                        renderRailItem(screen, Modifier.weight(1f))
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(colors.cardBorder)
        )
    }
}

@Composable
private fun NavTabIconBox(
    icon: ImageVector,
    contentDescription: String?,
    showDot: Boolean,
    tint: Color? = null,
) {
    val colors = BydTheme.colors
    Box(
        modifier = Modifier.size(28.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (tint != null) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                modifier = Modifier.size(24.dp),
            )
        }
        if (showDot) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(colors.accentGreen),
            )
        }
    }
}

@Composable
private fun AppNavHost(
    navController: NavHostController,
    startDestination: String,
    switchTab: (String) -> Unit,
    pendingTripsPeriod: TripPeriod?,
    onSetPendingTripsPeriod: (TripPeriod?) -> Unit,
    pendingTripDetail: TripEntity?,
    onSetPendingTripDetail: (TripEntity?) -> Unit,
    pendingChargesPeriod: ChargesPeriod?,
    onSetPendingChargesPeriod: (ChargesPeriod?) -> Unit,
    pendingSettingsDestination: SettingsDestination?,
    onSetPendingSettingsDestination: (SettingsDestination?) -> Unit,
    showUpdateBadge: Boolean,
    onMarkChangelogSeen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    NavHost(
        navController = navController,
        startDestination = startDestination,
        modifier = modifier
    ) {
        composable("welcome") {
            WelcomeScreen(
                onComplete = { openAssistantSetup ->
                    navController.navigate(Screen.Dashboard.route) {
                        popUpTo("welcome") { inclusive = true }
                    }
                    if (openAssistantSetup) {
                        switchTab(Screen.Settings.route)
                        navController.navigate(ROUTE_ASSISTANT_SETUP) { launchSingleTop = true }
                    }
                },
                onRestoreFromBackup = {
                    onSetPendingSettingsDestination(
                        SettingsDestination(SettingsSection.DATA_SERVICES, SettingsSearchIndex.SUBPAGE_BACKUP),
                    )
                    navController.navigate(Screen.Settings.route) { launchSingleTop = true }
                },
            )
        }
        composable(Screen.Dashboard.route) {
            val openSettingsTab = { switchTab(Screen.Settings.route) }
            val openSettingsStatus = {
                onSetPendingSettingsDestination(SettingsDestination(SettingsSection.STATUS))
                switchTab(Screen.Settings.route)
            }
            val openTechTab = { switchTab(Screen.Tech.route) }
            DashboardScreen(
                onOpenTechPanel = openTechTab,
                onOpenSettings = openSettingsStatus,
                // Settings first: the periods screen takes its view model from that entry,
                // and Back lands on Settings.
                onOpenTariffPeriods = {
                    openSettingsTab()
                    // The restored Settings stack may already end on the periods screen.
                    navController.navigate("tariff_periods") { launchSingleTop = true }
                },
                onOpenTrips = { period ->
                    onSetPendingTripsPeriod(period.toTripPeriod())
                    switchTab(Screen.Trips.route)
                },
                onOpenTripDetail = { trip ->
                    onSetPendingTripDetail(trip)
                    switchTab(Screen.Trips.route)
                },
                onOpenCharges = { period ->
                    onSetPendingChargesPeriod(period.toChargesPeriod())
                    switchTab(Screen.Charges.route)
                },
                onOpenTemperature = {
                    switchTab(Screen.Trips.route)
                    navController.navigate("trip_temperature") { launchSingleTop = true }
                },
                onOpenYearInReview = {
                    navController.navigate(ROUTE_YEAR_IN_REVIEW) { launchSingleTop = true }
                },
            )
        }
        composable(Screen.Trips.route) {
            TripsScreen(
                onOpenTemperature = { navController.navigate("trip_temperature") },
                pendingPeriod = pendingTripsPeriod,
                onConsumePendingPeriod = { onSetPendingTripsPeriod(null) },
                pendingTrip = pendingTripDetail,
                onConsumePendingTrip = { onSetPendingTripDetail(null) },
            )
        }
        composable(Screen.Charges.route) {
            ChargesScreen(
                pendingPeriod = pendingChargesPeriod,
                onConsumePendingPeriod = { onSetPendingChargesPeriod(null) },
            )
        }
        composable(Screen.Automation.route) { AutomationScreen() }
        composable(Screen.Settings.route) {
            SettingsScreen(
                onNavigateToAgentChat = { navController.navigate("agent_chat") },
                onNavigateToVoiceJournal = { navController.navigate("voice_journal") },
                onNavigateToTariffPeriods = { navController.navigate("tariff_periods") },
                onOpenAssistantSetup = {
                    navController.navigate(ROUTE_ASSISTANT_SETUP) { launchSingleTop = true }
                },
                pendingDestination = pendingSettingsDestination,
                onConsumePendingDestination = { onSetPendingSettingsDestination(null) },
                showUpdateBadge = showUpdateBadge,
                onDismissUpdateBadge = onMarkChangelogSeen,
                onOpenChangelog = {
                    navController.navigate(ROUTE_INAPP_CHANGELOG) { launchSingleTop = true }
                },
                onOpenUserGuide = {
                    navController.navigate(ROUTE_INAPP_GUIDE) { launchSingleTop = true }
                },
                onOpenYearInReview = {
                    navController.navigate(ROUTE_YEAR_IN_REVIEW) { launchSingleTop = true }
                },
            )
        }
        composable(ROUTE_INAPP_CHANGELOG) {
            ChangelogScreen(
                onBack = { navController.popBackStack() },
                onMarkSeen = onMarkChangelogSeen,
            )
        }
        composable(ROUTE_INAPP_GUIDE) {
            var showGuideDonate by remember { mutableStateOf(false) }
            if (showGuideDonate) {
                DonateDialog(
                    entry = DonateEntry.SETTINGS,
                    onDismiss = { showGuideDonate = false },
                )
            }
            UserGuideScreen(
                onBack = { navController.popBackStack() },
                onNavigateTarget = { target ->
                    when (target) {
                        is DocsNavigationTarget.OpenTab -> {
                            navController.popBackStack()
                            switchTab(target.route)
                        }
                        is DocsNavigationTarget.OpenSettings -> {
                            navController.popBackStack()
                            onSetPendingSettingsDestination(target.destination)
                            switchTab(Screen.Settings.route)
                        }
                        DocsNavigationTarget.OpenTariffPeriods -> {
                            if (runCatching { navController.getBackStackEntry(Screen.Settings.route) }.isFailure) {
                                switchTab(Screen.Settings.route)
                            }
                            navController.navigate("tariff_periods") { launchSingleTop = true }
                        }
                        DocsNavigationTarget.OpenDonate -> {
                            showGuideDonate = true
                        }
                    }
                },
            )
        }
        composable(ROUTE_YEAR_IN_REVIEW) {
            YearInReviewScreen(onBack = { navController.popBackStack() })
        }
        composable(ROUTE_ASSISTANT_SETUP) { entry ->
            val settingsEntry = remember(entry) { navController.getBackStackEntry(Screen.Settings.route) }
            AssistantSetupScreen(
                settingsVm = hiltViewModel(settingsEntry),
                onClose = { navController.popBackStack() },
            )
        }
        composable("trip_temperature") {
            com.bydmate.app.ui.trips.TripTemperatureScreen(onBack = { navController.popBackStack() })
        }
        composable(Screen.Tech.route) {
            com.bydmate.app.ui.tech.TechPanelScreen()
        }
        composable("tariff_periods") { entry ->
            // The settings entry's own view model: the periods list, the recalc status and
            // the summary line under the «Открыть» button all live in that one instance.
            val settingsEntry = remember(entry) { navController.getBackStackEntry(Screen.Settings.route) }
            com.bydmate.app.ui.settings.TariffPeriodsScreen(
                onBack = { navController.popBackStack() },
                viewModel = hiltViewModel(settingsEntry),
            )
        }
        composable("agent_chat") {
            com.bydmate.app.ui.debug.AgentChatScreen(onBack = { navController.popBackStack() })
        }
        composable("voice_journal") {
            com.bydmate.app.ui.debug.VoiceJournalScreen(onBack = { navController.popBackStack() })
        }
    }
}

@Composable
private fun PostInstallReminderDialog(version: String, onDismiss: () -> Unit) {
    val colors = BydTheme.colors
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
                    colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
                    modifier = Modifier
                        .fillMaxWidth(0.55f)
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() }
                        ) { /* absorb */ }
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        BydModalHeader(
                            title = stringResource(R.string.nav_autostart_dialog_title, version),
                            onClose = onDismiss,
                        )
                        Text(
                            stringResource(R.string.nav_autostart_dialog_body),
                            color = colors.textSecondary,
                            fontSize = 14.sp,
                        )
                        Button(
                            onClick = {
                                com.bydmate.app.util.AutostartScreen.open(context)
                                onDismiss()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                            shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accentGreen,
                                contentColor = colors.onAccent,
                            ),
                        ) {
                            Text(
                                stringResource(R.string.nav_autostart_dialog_button),
                                color = colors.onAccent,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }
        }
    }
}
