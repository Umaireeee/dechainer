package io.github.warleysr.dechainer.activities

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.LockClock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.UsageWarningSettings
import io.github.warleysr.dechainer.screens.common.PendingChange
import io.github.warleysr.dechainer.screens.common.rememberCountdownTicker
import io.github.warleysr.dechainer.screens.setup.SetupDeviceOwnerPrivileges
import io.github.warleysr.dechainer.screens.tabs.*
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.ui.theme.DechainerBackdrop
import io.github.warleysr.dechainer.ui.theme.DechainerTheme
import io.github.warleysr.dechainer.ui.theme.LocalDechainerThemeStyle
import io.github.warleysr.dechainer.ui.theme.glassBarColor
import io.github.warleysr.dechainer.ui.theme.glassNavBarColor
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import io.github.warleysr.dechainer.viewmodels.LockViewModel
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val lockViewModel: LockViewModel by viewModels()
    private val authenticated get() = lockViewModel.authenticated

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (SecurityManager.consumeDebugAutoStartSession(this)) {
            authenticated.value = true
        }
        SecurityManager.consumeDebugRestoreUnknownSourcesRestriction(this)
        enableEdgeToEdge()
        setContent {
            DechainerTheme {
                val viewModel: DeviceOwnerViewModel = viewModel()
                DisposableEffect(viewModel) {
                    viewModel.addShizukuListener()
                    onDispose { viewModel.removeShizukuListener() }
                }
                val navViewModel: NavigationViewModel = viewModel()

                val currentScreen = navViewModel.selectedTab()
                val screenStates = rememberSaveableStateHolder()
                // Saved with the holder, so screens closed before a rotation or process death are still dropped.
                val seenScreens = rememberSaveable(saver = listSaver({ it.toList() }, { it.toMutableSet() })) {
                    mutableSetOf<String>()
                }
                val isRoot = currentScreen in NavigationViewModel.ROOT_SCREENS

                BackHandler(enabled = !isRoot) {
                    navViewModel.goBack()
                }

                val context = LocalContext.current
                LifecycleResumeEffect(Unit) {
                    LockPolicyEngine.refreshState(context)
                    onPauseOrDispose { }
                }
                LaunchedEffect(Unit) {
                    LockPolicyEngine.refreshState(context)
                }
                val sessionActive = SecurityManager.isSessionActive()
                val sessionTick = rememberCountdownTicker(sessionActive)
                val currentTime = remember(sessionActive, sessionTick) {
                    android.os.SystemClock.elapsedRealtime()
                }
                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) {}
                LaunchedEffect(authenticated.value) {
                    if (!authenticated.value) return@LaunchedEffect
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@LaunchedEffect

                    val warningPrefs = context.getSharedPreferences(UsageWarningSettings.PREFS_NAME, Context.MODE_PRIVATE)
                    val warningEnabled = warningPrefs.getBoolean(
                        UsageWarningSettings.KEY_ENABLED, UsageWarningSettings.DEFAULT_ENABLED
                    )
                    val advancedBlockingOn =
                        DechainerAccessibilityService.isEnabledInSettings(context) ||
                            DechainerAccessibilityService.isRunning
                    if (!warningEnabled && !advancedBlockingOn) return@LaunchedEffect

                    val granted = ContextCompat.checkSelfPermission(
                        context, Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }

                val themeStyle = LocalDechainerThemeStyle.current
                val barBorderColor = if (themeStyle.isLiquidGlass) {
                    if (themeStyle.isDark) Color.White.copy(alpha = 0.12f)
                    else Color(0xFF1E3A5F).copy(alpha = 0.10f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                }

                DechainerBackdrop {
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onBackground,
                    topBar = {
                        Column {
                            TopAppBar(
                                colors = TopAppBarDefaults.topAppBarColors(
                                    containerColor = glassBarColor(),
                                    scrolledContainerColor = glassBarColor()
                                ),
                                title = {
                                    Text(
                                        text = if (!authenticated.value) {
                                            stringResource(R.string.app_name)
                                        } else {
                                            resolveScreenTitle(currentScreen, navViewModel)
                                        },
                                        style = MaterialTheme.typography.titleLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                navigationIcon = {
                                    if (!isRoot && authenticated.value) {
                                        IconButton(onClick = { navViewModel.goBack() }) {
                                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, null)
                                        }
                                    }
                                },
                                actions = {
                                    if (SecurityManager.isSessionActive()) {
                                        val remaining = (SecurityManager.sessionEndTime - currentTime).coerceAtLeast(0L)
                                        val minutes = (remaining / 1000) / 60
                                        val seconds = (remaining / 1000) % 60

                                        Surface(
                                            shape = RoundedCornerShape(50),
                                            color = MaterialTheme.colorScheme.primaryContainer.copy(
                                                alpha = if (themeStyle.isLiquidGlass) 0.72f else 0.9f
                                            ),
                                            border = BorderStroke(
                                                1.dp,
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                                            ),
                                            modifier = Modifier.padding(end = 8.dp)
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.padding(start = 10.dp, end = 2.dp)
                                            ) {
                                                Icon(
                                                    Icons.Outlined.LockClock,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    modifier = Modifier
                                                        .padding(end = 4.dp)
                                                        .size(16.dp)
                                                )
                                                Text(
                                                    text = "%02d:%02d".format(minutes, seconds),
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                                )
                                                IconButton(
                                                    onClick = { SecurityManager.renewSession() },
                                                    modifier = Modifier.size(34.dp)
                                                ) {
                                                    Icon(
                                                        Icons.Outlined.Refresh,
                                                        contentDescription = stringResource(R.string.renew_session),
                                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                                IconButton(
                                                    onClick = { SecurityManager.endSession() },
                                                    modifier = Modifier.size(34.dp)
                                                ) {
                                                    Icon(
                                                        Icons.AutoMirrored.Outlined.Logout,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            )
                            HorizontalDivider(thickness = 1.dp, color = barBorderColor)
                        }
                    },
                    snackbarHost = {
                        SnackbarHost(PendingChange.snackbarHost) { data ->
                            Snackbar(
                                modifier = Modifier.padding(16.dp),
                                shape = RoundedCornerShape(14.dp),
                                action = {
                                    data.visuals.actionLabel?.let { actionLabel ->
                                        IconButton(onClick = { data.performAction() }) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Outlined.Undo,
                                                contentDescription = actionLabel,
                                                tint = SnackbarDefaults.actionColor
                                            )
                                        }
                                    }
                                }
                            ) {
                                Text(PendingChange.currentMessage.ifEmpty { data.visuals.message })
                            }
                        }
                    },
                    bottomBar = {
                        if (!authenticated.value) return@Scaffold

                        val tabs = listOf(
                            Pair(NavigationViewModel.ROOT_APPS, stringResource(R.string.tab_apps)),
                            Pair(NavigationViewModel.ROOT_SETTINGS, stringResource(R.string.tab_settings))
                        )

                        val selectedBaseTab = when (currentScreen) {
                            "apps", "app_restrictions" -> NavigationViewModel.ROOT_APPS
                            "config", "setup_device_owner", "activity_blocker",
                            "browser_restrictions", "impulse_lock", "suspension_logs",
                            "lock_policy", "private_dns", "advanced_blocking",
                            "system_restrictions", "device_owner_settings" -> NavigationViewModel.ROOT_SETTINGS
                            else -> NavigationViewModel.ROOT_APPS
                        }

                        Column {
                            HorizontalDivider(thickness = 1.dp, color = barBorderColor)
                            NavigationBar(
                                containerColor = glassNavBarColor(),
                                tonalElevation = 0.dp
                            ) {
                                tabs.forEach { pair ->
                                    val selected = selectedBaseTab == pair.first
                                    NavigationBarItem(
                                        selected = selected,
                                        onClick = { navViewModel.navigateTo(pair.first) },
                                        label = {
                                            Text(
                                                text = pair.second,
                                                style = MaterialTheme.typography.labelMedium
                                            )
                                        },
                                        icon = {
                                            Icon(
                                                when (pair.first) {
                                                    NavigationViewModel.ROOT_APPS ->
                                                        if (selected) Icons.Filled.Apps else Icons.Outlined.Apps
                                                    else ->
                                                        if (selected) Icons.Filled.Settings else Icons.Outlined.Settings
                                                },
                                                contentDescription = null
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                ) { innerPadding ->

                    if (!authenticated.value)
                        Box(
                            modifier = Modifier
                                .padding(innerPadding)
                                .consumeWindowInsets(innerPadding)
                        ) {
                            LockScreen(onAuthenticated = { authenticated.value = true })
                        }
                    else
                        Box(modifier = Modifier.padding(innerPadding)) {
                            // Each open screen keeps its state (e.g. scroll position) while another is on
                            // top, so going back returns to where it was; a closed screen starts fresh.
                            val openScreens = navViewModel.openScreens()
                            LaunchedEffect(openScreens) {
                                NavigationViewModel.closedScreens(seenScreens, openScreens).forEach {
                                    screenStates.removeState(it)
                                    seenScreens -= it
                                }
                                seenScreens += openScreens
                            }
                            screenStates.SaveableStateProvider(currentScreen) {
                                when (currentScreen) {
                                    "apps" -> AppsTab()
                                    "config" -> ConfigTab()
                                    "setup_device_owner" -> SetupDeviceOwnerPrivileges()
                                    "activity_blocker" -> ActivityBlockerScreen()
                                    "browser_restrictions" -> BrowserRestrictionsScreen()
                                    "impulse_lock" -> ImpulseLockScreen()
                                    "suspension_logs" -> SuspensionLogsScreen()
                                    "lock_policy" -> LockPolicyScreen()
                                    "private_dns" -> PrivateDnsScreen()
                                    "advanced_blocking" -> AdvancedBlockingScreen()
                                    "system_restrictions" -> SystemRestrictionsScreen()
                                    "device_owner_settings" -> DeviceOwnerAppearanceScreen()
                                    "app_restrictions" -> {
                                        navViewModel.selectedAppForRestrictions?.let { app ->
                                            AppRestrictionsScreen(
                                                app = app,
                                                viewModel = viewModel,
                                                onBack = { navViewModel.goBack() }
                                            )
                                        } ?: run {
                                            LaunchedEffect(Unit) { navViewModel.goBack() }
                                        }
                                    }
                                }
                            }
                        }
                }
                }
            }
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            SecurityManager.endSession()
        }
        super.onDestroy()
    }
}

@Composable
private fun resolveScreenTitle(currentScreen: String, navViewModel: NavigationViewModel): String =
    when (currentScreen) {
        "apps" -> stringResource(R.string.tab_apps)
        "config" -> stringResource(R.string.tab_settings)
        "setup_device_owner" -> stringResource(R.string.device_owner_state)
        "activity_blocker" -> stringResource(R.string.blocked_activities)
        "browser_restrictions" -> stringResource(R.string.browser_protection_title)
        "impulse_lock" -> stringResource(R.string.impulse_lock)
        "suspension_logs" -> stringResource(R.string.suspension_logs)
        "lock_policy" -> stringResource(R.string.lock_and_delay_title)
        "private_dns" -> stringResource(R.string.smart_private_dns)
        "advanced_blocking" -> stringResource(R.string.advanced_blocking_title)
        "system_restrictions" -> stringResource(R.string.system_restrictions_title)
        "device_owner_settings" -> stringResource(R.string.device_owner_appearance_title)
        "app_restrictions" -> navViewModel.selectedAppForRestrictions?.let {
            stringResource(R.string.manage_restrictions, it.name)
        } ?: stringResource(R.string.manage_app_restrictions)
        else -> stringResource(R.string.app_name)
    }
