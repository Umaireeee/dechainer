package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.data.AutoQuarantineManager
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.SuspensionCoordinator
import io.github.warleysr.dechainer.data.SuspensionCoordinator.HoldReason
import io.github.warleysr.dechainer.screens.common.NoDeviceOwnerPrivileges
import io.github.warleysr.dechainer.screens.common.PendingUnlockInlineRow
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.countdownText
import io.github.warleysr.dechainer.screens.common.durationText
import io.github.warleysr.dechainer.screens.common.isLooserLimit
import io.github.warleysr.dechainer.screens.common.isLooserRestrictions
import io.github.warleysr.dechainer.screens.common.isLooserWindows
import io.github.warleysr.dechainer.screens.common.rememberCountdownTicker
import io.github.warleysr.dechainer.screens.common.rememberDrawableBitmap
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.models.AppGroup
import io.github.warleysr.dechainer.models.AppItem
import io.github.warleysr.dechainer.models.TimeLimit
import io.github.warleysr.dechainer.models.TimeWindow
import io.github.warleysr.dechainer.models.TimeWindows
import io.github.warleysr.dechainer.notifications.MediaSessionMonitorService
import io.github.warleysr.dechainer.utils.westernDigits
import io.github.warleysr.dechainer.viewmodels.AppsViewModel
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Timer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp

import android.content.RestrictionEntry
import android.os.Bundle
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.UpdateDisabled
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AppsTab(
    deviceOwnerViewModel: DeviceOwnerViewModel = viewModel(),
    appsViewModel: AppsViewModel = viewModel(),
    navViewModel: NavigationViewModel = viewModel()
) {
    if (!deviceOwnerViewModel.isDeviceOwner()) {
        NoDeviceOwnerPrivileges(navViewModel)
    } else {
        AppsScreen(appsViewModel, deviceOwnerViewModel, navViewModel)
    }
}

@Composable
fun AppsScreen(
    viewModel: AppsViewModel,
    deviceOwnerViewModel: DeviceOwnerViewModel,
    navViewModel: NavigationViewModel = viewModel()
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedApp by remember { mutableStateOf<AppItem?>(null) }
    var showTimeLimitDialog by remember { mutableStateOf<AppItem?>(null) }
    var showTimeWindowsDialog by remember { mutableStateOf<AppItem?>(null) }
    var showNoRestrictionsDialog by remember { mutableStateOf<AppItem?>(null) }
    var showGroupPickerDialog by remember { mutableStateOf<AppItem?>(null) }
    var showGroupsManagementDialog by remember { mutableStateOf(false) }
    var showCreateGroupDialog by remember { mutableStateOf(false) }
    var showEditGroupDialog by remember { mutableStateOf<AppGroup?>(null) }
    var showNotificationAccessDialog by remember { mutableStateOf(false) }
    var usageRefreshTick by remember { mutableIntStateOf(0) }
    var selectedGroupFilter by rememberSaveable { mutableStateOf<String?>(null) }
    val recoveryGate = rememberRecoveryGate()
    var showSystemApps by rememberSaveable { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    val pendingItems by LockPolicyEngine.pendingItems.collectAsState()

    // Suspension/hidden state can change while this screen is in the background (the accessibility
    // service or focus mode can suspend apps on their own), so re-read AppRepository on every
    // resume; if any writer invalidated the cache, this picks up the fresh DevicePolicy state.
    LifecycleResumeEffect(Unit) {
        deviceOwnerViewModel.refreshDeviceOwner()
        LockPolicyEngine.refreshState(context)
        usageRefreshTick++
        DechainerAccessibilityService.syncBackgroundMedia()
        viewModel.loadApps(forceRefresh = true)
        onPauseOrDispose { }
    }
    LaunchedEffect(Unit) {
        LockPolicyEngine.refreshState(context)
    }

    val restrictedGroupPackages = remember(viewModel.groups) {
        viewModel.groups.filter { it.timeLimit.isSet || it.timeWindows.isNotEmpty() }
            .flatMap { it.packageNames }
            .toSet()
    }

    val launchablePackages = remember(viewModel.apps) { AppRepository.getLaunchablePackages() }

    val filteredApps = remember(
        viewModel.apps, viewModel.groups, searchQuery, showSystemApps, selectedGroupFilter, launchablePackages
    ) {
        viewModel.apps.filter {
            (showSystemApps || it.packageName in launchablePackages || it.isHidden) &&
            (it.name.contains(searchQuery, ignoreCase = true) ||
            it.packageName.contains(searchQuery, ignoreCase = true)) &&
            (selectedGroupFilter == null ||
                viewModel.groups.firstOrNull { g -> g.id == selectedGroupFilter }?.packageNames?.contains(it.packageName) == true)
        }
        .sortedBy {
            !it.timeLimit.isSet && it.timeWindows.isEmpty() && it.packageName !in restrictedGroupPackages
        }
    }

    val visibleTargetKeys = remember(filteredApps, viewModel.groups) {
        buildSet {
            filteredApps.forEach { add(it.packageName) }
            viewModel.groups.forEach { add(it.id) }
        }
    }
    val countdownTick = rememberCountdownTicker(
        hasActiveTimers = pendingItems.any { it.targetKey in visibleTargetKeys }
    )
    var previousPendingIds by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(pendingItems) {
        val ids = pendingItems.map { it.id }
        if (!ids.containsAll(previousPendingIds)) {
            viewModel.loadGroups()
            viewModel.loadApps(forceRefresh = true)
        }
        previousPendingIds = ids
    }

    fun applyTrackBackgroundMedia(app: AppItem, enabled: Boolean) {
        recoveryGate.change(
            loosening = app.trackBackgroundMedia && !enabled,
            actionType = LockPolicyEngine.ACTION_SET_APP_TRACK_BG,
            targetKey = app.packageName,
            label = app.name,
            payload = LockPolicyEngine.payload(enabled, app.trackBackgroundMedia)
        ) {
            viewModel.setAppTrackBackgroundMedia(app.packageName, enabled)
        }
        if (enabled && !MediaSessionMonitorService.isEnabled(context)) {
            scope.launch {
                val granted = withContext(Dispatchers.IO) {
                    MediaSessionMonitorService.grantViaShizuku(context)
                }
                if (granted) {
                    DechainerAccessibilityService.syncBackgroundMedia()
                } else {
                    showNotificationAccessDialog = true
                }
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                    placeholder = { Text(stringResource(R.string.search_apps)) },
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    trailingIcon = if (searchQuery.isNotEmpty()) {
                        {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Default.Close, null)
                            }
                        }
                    } else null,
                    singleLine = true
                )
                Box {
                    FilledTonalIconButton(onClick = { showMenu = true }) {
                        Icon(Icons.Default.MoreVert, null)
                    }
                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.show_system_apps)) },
                            onClick = {
                                showSystemApps = !showSystemApps
                                showMenu = false
                            },
                            trailingIcon = {
                                Checkbox(checked = showSystemApps, onCheckedChange = null)
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.manage_groups)) },
                            leadingIcon = { Icon(Icons.Default.Group, null) },
                            onClick = {
                                showGroupsManagementDialog = true
                                showMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.suspension_logs)) },
                            leadingIcon = { Icon(Icons.Default.History, null) },
                            onClick = {
                                showMenu = false
                                navViewModel.navigateTo("suspension_logs")
                            }
                        )
                    }
                }
            }

            if (viewModel.groups.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item {
                        FilterChip(
                            selected = selectedGroupFilter == null,
                            onClick = { selectedGroupFilter = null },
                            label = { Text(stringResource(R.string.all_apps_filter)) }
                        )
                    }
                    items(viewModel.groups, key = { it.id }) { group ->
                        FilterChip(
                            selected = selectedGroupFilter == group.id,
                            onClick = {
                                selectedGroupFilter = if (selectedGroupFilter == group.id) null else group.id
                            },
                            label = { Text(group.name) }
                        )
                    }
                }
            }
        }

        if (viewModel.isLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filteredApps, key = { it.packageName }) { app ->
                    AppRow(
                        app,
                        viewModel,
                        usageRefreshTick,
                        countdownTick,
                        pendingItems,
                        viewModel.refreshTick
                    ) { selectedApp = app }
                }
            }
        }
    }

    selectedApp?.let { snapshot ->
        val app = viewModel.apps.find { it.packageName == snapshot.packageName } ?: snapshot
        AppActionDialog(
            app = app,
            onDismiss = { selectedApp = null },
            onToggleUninstall = {
                val newValue = !app.isUninstallBlocked
                recoveryGate.change(
                    loosening = app.isUninstallBlocked,
                    actionType = LockPolicyEngine.ACTION_SET_UNINSTALL_BLOCKED,
                    targetKey = app.packageName,
                    label = app.name,
                    payload = LockPolicyEngine.payload(newValue, app.isUninstallBlocked)
                ) { viewModel.setUninstallBlocked(app.packageName, newValue) }
                selectedApp = null
            },
            onToggleUpdateBlock = {
                val newValue = !app.isUpdateBlocked
                recoveryGate.change(
                    loosening = app.isUpdateBlocked,
                    actionType = LockPolicyEngine.ACTION_SET_UPDATE_BLOCKED,
                    targetKey = app.packageName,
                    label = app.name,
                    payload = LockPolicyEngine.payload(newValue, app.isUpdateBlocked)
                ) { viewModel.setUpdateBlocked(app.packageName, newValue) }
                selectedApp = null
            },
            onToggleHidden = {
                val newValue = !app.isHidden
                recoveryGate.change(
                    loosening = app.isHidden,
                    actionType = LockPolicyEngine.ACTION_SET_APP_HIDDEN,
                    targetKey = app.packageName,
                    label = app.name,
                    payload = LockPolicyEngine.payload(newValue, app.isHidden)
                ) { viewModel.setAppHidden(app.packageName, newValue) }
                selectedApp = null
            },
            onSuspend = {
                val newValue = !app.isSuspended
                val quarantined = io.github.warleysr.dechainer.data.AutoQuarantineManager.isQuarantined(context, app.packageName)
                recoveryGate.change(
                    loosening = app.isSuspended,
                    actionType = if (quarantined && !newValue) LockPolicyEngine.ACTION_UNQUARANTINE_APP else LockPolicyEngine.ACTION_SET_APP_SUSPENDED,
                    targetKey = app.packageName,
                    label = app.name,
                    payload = if (quarantined && !newValue) {
                        LockPolicyEngine.payload(true, false)
                    } else {
                        LockPolicyEngine.payload(newValue, app.isSuspended)
                    }
                ) {
                    if (quarantined && !newValue) {
                        io.github.warleysr.dechainer.data.AutoQuarantineManager
                            .approveAndUnsuspend(context, app.packageName)
                        viewModel.loadApps(forceRefresh = true)
                    } else {
                        viewModel.suspendApp(app.packageName, newValue)
                    }
                }
                selectedApp = null
            },
            onSetTimeLimit = {
                showTimeLimitDialog = app
            },
            onSetTimeWindows = {
                showTimeWindowsDialog = app
            },
            onSetGroup = {
                showGroupPickerDialog = app
            },
            currentGroupName = viewModel.groupFor(app.packageName)?.name,
            onManageRestrictions = {
                val available = deviceOwnerViewModel.getAvailableRestrictions(app.packageName)
                    .filter { !it.key.equals("URLBlocklist", ignoreCase = true) }
                if (available.isEmpty()) {
                    showNoRestrictionsDialog = app
                } else {
                    navViewModel.navigateToAppRestrictions(app)
                }
            }
        )
    }

    showTimeLimitDialog?.let { snapshot ->
        val app = viewModel.apps.find { it.packageName == snapshot.packageName } ?: snapshot
        TimeLimitDialog(
            app = app,
            onDismiss = { showTimeLimitDialog = null },
            onConfirm = { limit, reopeningSeconds, trackBackgroundMedia ->
                val applyObj = org.json.JSONObject()
                    .put("limit", LockPolicyEngine.encodeTimeLimit(limit))
                    .put("reopen", reopeningSeconds)
                val relockObj = org.json.JSONObject()
                    .put("limit", LockPolicyEngine.encodeTimeLimit(app.timeLimit))
                    .put("reopen", app.reopeningSeconds)
                recoveryGate.change(
                    loosening = isLooserLimit(app.timeLimit, limit) ||
                        reopeningSeconds < app.reopeningSeconds,
                    actionType = LockPolicyEngine.ACTION_SET_APP_LIMIT,
                    targetKey = app.packageName,
                    label = app.name,
                    payload = LockPolicyEngine.payload(applyObj, relockObj)
                ) {
                    viewModel.setAppTimeLimit(app.packageName, limit)
                    viewModel.setAppReopenTime(app.packageName, reopeningSeconds)
                }
                if (trackBackgroundMedia != app.trackBackgroundMedia) {
                    applyTrackBackgroundMedia(app, trackBackgroundMedia)
                }
                showTimeLimitDialog = null
            }
        )
    }

    showTimeWindowsDialog?.let { snapshot ->
        val app = viewModel.apps.find { it.packageName == snapshot.packageName } ?: snapshot
        TimeWindowsDialog(
            title = stringResource(R.string.time_windows_dialog_title, app.name),
            initialWindows = app.timeWindows,
            onDismiss = { showTimeWindowsDialog = null },
            onConfirm = { windows ->
                recoveryGate.change(
                    loosening = isLooserWindows(app.timeWindows, windows),
                    actionType = LockPolicyEngine.ACTION_SET_APP_WINDOWS,
                    targetKey = app.packageName,
                    label = app.name,
                    payload = LockPolicyEngine.payload(
                        LockPolicyEngine.encodeTimeWindows(windows),
                        LockPolicyEngine.encodeTimeWindows(app.timeWindows)
                    )
                ) {
                    viewModel.setAppTimeWindows(app.packageName, windows)
                }
                showTimeWindowsDialog = null
            }
        )
    }



    showNoRestrictionsDialog?.let { app ->
        AlertDialog(
            onDismissRequest = { showNoRestrictionsDialog = null },
            title = { Text(app.name) },
            text = { Text(stringResource(R.string.no_restrictions_available, app.name)) },
            confirmButton = {
                TextButton(onClick = { showNoRestrictionsDialog = null }) {
                    Text(stringResource(R.string.confirm))
                }
            }
        )
    }

    showGroupPickerDialog?.let { app ->
        AppGroupPickerDialog(
            app = app,
            groups = viewModel.groups,
            currentGroupId = viewModel.groupFor(app.packageName)?.id,
            onDismiss = { showGroupPickerDialog = null },
            onSelect = { groupId ->
                // Leaving a group (to none or to another) takes its restrictions away.
                val oldGroupId = viewModel.groupFor(app.packageName)?.id
                val leaving = oldGroupId != null && oldGroupId != groupId
                recoveryGate.change(
                    loosening = leaving,
                    actionType = LockPolicyEngine.ACTION_SET_APP_GROUP,
                    targetKey = app.packageName,
                    label = app.name,
                    payload = LockPolicyEngine.payload(
                        groupId ?: org.json.JSONObject.NULL,
                        oldGroupId ?: org.json.JSONObject.NULL
                    )
                ) { viewModel.setPackageGroup(app.packageName, groupId) }
                showGroupPickerDialog = null
            },
            onCreateNew = {
                showGroupPickerDialog = null
                showCreateGroupDialog = true
            }
        )
    }

    if (showGroupsManagementDialog) {
        GroupsManagementDialog(
            groups = viewModel.groups,
            onDismiss = { showGroupsManagementDialog = false },
            onCreateGroup = {
                showGroupsManagementDialog = false
                showCreateGroupDialog = true
            },
            onSelectGroup = { group ->
                showGroupsManagementDialog = false
                showEditGroupDialog = group
            }
        )
    }

    if (showCreateGroupDialog) {
        CreateGroupDialog(
            onDismiss = { showCreateGroupDialog = false },
            onConfirm = { name ->
                // An empty group restricts nothing, so creating one needs no session.
                viewModel.createGroup(name)
                showCreateGroupDialog = false
            }
        )
    }

    showEditGroupDialog?.let { group ->
        EditGroupDialog(
            group = group,
            allApps = viewModel.apps,
            onDismiss = { showEditGroupDialog = null },
            onSave = { name, limit, windows, packageNames, trackBackgroundMedia ->
                val loosening = isLooserLimit(group.timeLimit, limit) ||
                    isLooserWindows(group.timeWindows, windows) ||
                    !packageNames.containsAll(group.packageNames) ||
                    (group.trackBackgroundMedia && !trackBackgroundMedia)
                val updatedGroup = group.copy(
                    name = name,
                    timeLimit = limit,
                    timeWindows = windows,
                    packageNames = packageNames,
                    trackBackgroundMedia = trackBackgroundMedia
                )
                recoveryGate.change(
                    loosening = loosening,
                    actionType = LockPolicyEngine.ACTION_SET_GROUP_STATE,
                    targetKey = group.id,
                    label = group.name,
                    payload = LockPolicyEngine.payload(
                        LockPolicyEngine.encodeGroup(updatedGroup),
                        LockPolicyEngine.encodeGroup(group)
                    )
                ) {
                    if (name != group.name) viewModel.renameGroup(group.id, name)
                    viewModel.setGroupTimeLimit(group.id, limit)
                    viewModel.setGroupTimeWindows(group.id, windows)
                    viewModel.setGroupPackages(group.id, packageNames)
                    viewModel.setGroupTrackBackgroundMedia(group.id, trackBackgroundMedia)
                }
                showEditGroupDialog = null
            },
            onDelete = {
                recoveryGate.change(
                    loosening = true,
                    actionType = LockPolicyEngine.ACTION_SET_GROUP_STATE,
                    targetKey = group.id,
                    label = group.name,
                    payload = LockPolicyEngine.payload(null, LockPolicyEngine.encodeGroup(group))
                ) { viewModel.deleteGroup(group.id) }
                showEditGroupDialog = null
            }
        )
    }

    if (showNotificationAccessDialog) {
        NotificationAccessDialog(
            onDismiss = { showNotificationAccessDialog = false },
            onOpenSettings = {
                showNotificationAccessDialog = false
                MediaSessionMonitorService.openSettings(context)
            }
        )
    }

    RecoveryGateDialog(recoveryGate)
}


@Composable
fun LimitUsageRow(
    limit: TimeLimit,
    usedMinutes: Long,
    @androidx.annotation.StringRes limitLabelRes: Int,
    @androidx.annotation.StringRes usedLabelRes: Int
) {
    val fmtLimit = timeLimitSummary(limit, compact = true)

    val fmtUsed = if (usedMinutes > 0) durationText(usedMinutes) else ""

    Row {
        Text(
            stringResource(limitLabelRes, fmtLimit),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary
        )
        if (usedMinutes > 0) {
            Spacer(Modifier.width(4.dp))
            Text(
                stringResource(usedLabelRes, fmtUsed),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun AppRow(
    app: AppItem,
    viewModel: AppsViewModel,
    usageRefreshTick: Int = 0,
    countdownTick: Long = 0L,
    pendingItems: List<LockPolicyEngine.PendingUnlockItem> = emptyList(),
    refreshTick: Int = 0,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val group = remember(app.packageName, viewModel.groups) { viewModel.groupFor(app.packageName) }
    val appUsedMinutes by produceState(
        0L,
        app.packageName,
        usageRefreshTick,
        app.timeLimit
    ) {
        value = if (app.timeLimit.isSet) {
            withContext(Dispatchers.IO) {
                viewModel.getAppUsage(app.packageName, inMinutes = true)
            }
        } else {
            0L
        }
    }
    val groupUsedMinutes by produceState(
        0L,
        group?.id,
        usageRefreshTick,
        group?.timeLimit
    ) {
        val currentGroup = group
        value = if (currentGroup != null && currentGroup.timeLimit.isSet) {
            withContext(Dispatchers.IO) {
                viewModel.getGroupUsage(currentGroup.id, inMinutes = true)
            }
        } else {
            0L
        }
    }
    val quarantined = remember(app.packageName, viewModel.apps) {
        AutoQuarantineManager.isQuarantined(context, app.packageName)
    }
    val holdReasons = remember(app, refreshTick) {
        if (app.isSuspended) SuspensionCoordinator.getHolds(context, app.packageName) else emptySet()
    }
    val holdReasonText = holdReasons
        .sortedBy { it.ordinal }
        .map { context.getString(holdReasonRes(it)) }
        .joinToString(", ")
    val pendingCountdowns = remember(app.packageName, group?.id, pendingItems, countdownTick) {

        val targetKeys = buildSet {
            add(app.packageName)
            group?.id?.let { add(it) }
        }
        pendingItems
            .filter { it.targetKey in targetKeys }
            .map { item -> item to LockPolicyEngine.getRemainingMs(context, item) }
    }

    DechainerCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val iconBitmap = rememberDrawableBitmap(app.icon, app.packageName)
            if (iconBitmap != null) {
                Image(
                    bitmap = iconBitmap,
                    contentDescription = null,
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
            } else {
                Spacer(modifier = Modifier.size(42.dp))
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = app.name,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = app.packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                if (group != null) {
                    Text(
                        stringResource(R.string.group_label, group.name),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }

                if (app.timeLimit.isSet) {
                    LimitUsageRow(
                        limit = app.timeLimit,
                        usedMinutes = appUsedMinutes,
                        limitLabelRes = R.string.limit,
                        usedLabelRes = R.string.used
                    )
                }

                if (group != null && group.timeLimit.isSet) {
                    LimitUsageRow(
                        limit = group.timeLimit,
                        usedMinutes = groupUsedMinutes,
                        limitLabelRes = R.string.group_limit,
                        usedLabelRes = R.string.group_used
                    )
                }

                val effectiveWindows = if (group != null) TimeWindows.intersect(group.timeWindows, app.timeWindows)
                                       else app.timeWindows
                if (effectiveWindows.isNotEmpty()) {
                    Text(
                        stringResource(
                            R.string.time_windows_summary,
                            timeWindowsSummary(effectiveWindows, compact = true)
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }

                val hasBadges = app.isUninstallBlocked || app.isUpdateBlocked || app.isHidden ||
                    app.isSuspended || quarantined || pendingCountdowns.isNotEmpty()
                if (app.isSuspended && holdReasonText.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.suspension_hold_reasons, holdReasonText),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (hasBadges) {
                    Spacer(modifier = Modifier.height(4.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (quarantined) {
                            StatusBadge(
                                text = stringResource(R.string.quarantined_label),
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                        if (app.isHidden) {
                            StatusBadge(
                                text = stringResource(R.string.app_hidden_label),
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                        if (app.isUninstallBlocked) {
                            StatusBadge(
                                text = stringResource(R.string.protected_label),
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        if (app.isUpdateBlocked) {
                            StatusBadge(
                                text = stringResource(R.string.update_blocked_label),
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        if (app.isSuspended) {
                            StatusBadge(
                                text = stringResource(R.string.suspended),
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        pendingCountdowns.forEach { (item, remaining) ->
                            val countdown = countdownText(remaining)
                            if (item.isRelock) {
                                StatusBadge(
                                    text = stringResource(R.string.app_relock_countdown, countdown),
                                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                            } else {
                                Text(
                                    text = stringResource(R.string.unlock_inline_badge, countdown),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.clickable {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        LockPolicyEngine.cancelItem(context, item.id)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(text: String, containerColor: Color, contentColor: Color) {
    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
fun AppActionDialog(
    app: AppItem,
    onDismiss: () -> Unit,
    onToggleUninstall: () -> Unit,
    onToggleUpdateBlock: () -> Unit,
    onSuspend: () -> Unit,
    onSetTimeLimit: () -> Unit,
    onSetTimeWindows: () -> Unit,
    onSetGroup: () -> Unit,
    currentGroupName: String?,
    onManageRestrictions: () -> Unit,
    onToggleHidden: () -> Unit = {}
) {
    val context = LocalContext.current
    val holdReasons = remember(app) {
        if (app.isSuspended) SuspensionCoordinator.getHolds(context, app.packageName) else emptySet()
    }
    val holdReasonText = holdReasons
        .sortedBy { it.ordinal }
        .map { context.getString(holdReasonRes(it)) }
        .joinToString(", ")
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 0.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val iconBitmap = rememberDrawableBitmap(app.icon, app.packageName)
                    if (iconBitmap != null) {
                        Image(
                            bitmap = iconBitmap,
                            contentDescription = null,
                            modifier = Modifier.size(40.dp)
                        )
                    } else {
                        Spacer(modifier = Modifier.size(40.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(app.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            app.packageName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (app.isSuspended && holdReasonText.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.suspension_hold_reasons, holdReasonText),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(bottom = 4.dp))

                AppActionItem(
                    icon = Icons.Default.Group,
                    label = currentGroupName?.let { stringResource(R.string.group_label, it) } ?: stringResource(R.string.app_group),
                    onClick = onSetGroup,
                    pendingActionType = LockPolicyEngine.ACTION_SET_APP_GROUP,
                    pendingTargetKey = app.packageName
                )
                AppActionItem(
                    icon = Icons.Default.Timer,
                    label = stringResource(R.string.set_time_limit),
                    onClick = onSetTimeLimit,
                    pendingActionType = LockPolicyEngine.ACTION_SET_APP_LIMIT,
                    pendingTargetKey = app.packageName
                )
                AppActionItem(
                    icon = Icons.Default.Schedule,
                    label = stringResource(R.string.time_windows),
                    onClick = onSetTimeWindows,
                    pendingActionType = LockPolicyEngine.ACTION_SET_APP_WINDOWS,
                    pendingTargetKey = app.packageName
                )
                AppActionItem(
                    icon = Icons.Default.Block,
                    label = stringResource(R.string.manage_app_restrictions),
                    onClick = onManageRestrictions,
                    pendingActionType = LockPolicyEngine.ACTION_SET_APP_RESTRICTIONS,
                    pendingTargetKey = app.packageName
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                AppActionItem(
                    icon = if (app.isSuspended) Icons.Default.PlayArrow else Icons.Default.Pause,
                    label = if (app.isSuspended) stringResource(R.string.unsuspend) else stringResource(R.string.suspend),
                    onClick = onSuspend,
                    pendingActionType = LockPolicyEngine.ACTION_SET_APP_SUSPENDED,
                    pendingTargetKey = app.packageName
                )
                AppActionItem(
                    icon = if (app.isUninstallBlocked) Icons.Default.LockOpen else Icons.Default.Lock,
                    label = if (app.isUninstallBlocked) stringResource(R.string.allow_uninstall) else stringResource(R.string.prevent_uninstall),
                    onClick = onToggleUninstall,
                    pendingActionType = LockPolicyEngine.ACTION_SET_UNINSTALL_BLOCKED,
                    pendingTargetKey = app.packageName
                )
                AppActionItem(
                    icon = if (app.isUpdateBlocked) Icons.Outlined.SystemUpdate else Icons.Default.UpdateDisabled,
                    label = if (app.isUpdateBlocked) stringResource(R.string.allow_update) else stringResource(R.string.prevent_update),
                    onClick = onToggleUpdateBlock,
                    pendingActionType = LockPolicyEngine.ACTION_SET_UPDATE_BLOCKED,
                    pendingTargetKey = app.packageName
                )
                AppActionItem(
                    icon = if (app.isHidden) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                    label = if (app.isHidden) stringResource(R.string.show_app) else stringResource(R.string.hide_app),
                    onClick = onToggleHidden,
                    pendingActionType = LockPolicyEngine.ACTION_SET_APP_HIDDEN,
                    pendingTargetKey = app.packageName
                )
            }
        }
    }
}

private fun holdReasonRes(reason: HoldReason): Int = when (reason) {
    HoldReason.MANUAL -> R.string.suspension_reason_manual
    HoldReason.TIME_LIMIT -> R.string.suspension_reason_time_limit
    HoldReason.TIME_WINDOW -> R.string.suspension_reason_time_window
    HoldReason.BACKGROUND_MEDIA -> R.string.suspension_reason_background_media
    HoldReason.BOOT_LOCK -> R.string.hold_reason_boot_lock
    HoldReason.UNSUPPORTED_BROWSER -> R.string.suspension_reason_browser_unsupported
    HoldReason.QUARANTINE -> R.string.suspension_reason_quarantine
    HoldReason.WATCHDOG -> R.string.hold_reason_watchdog
    HoldReason.SPAM -> R.string.suspension_reason_blocked_activity_spam
    HoldReason.IMPULSE -> R.string.suspension_reason_impulse
}

@Composable
private fun AppActionItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    pendingActionType: String? = null,
    pendingTargetKey: String? = null
) {
    val haptics = LocalHapticFeedback.current
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                }
                .padding(horizontal = 24.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(20.dp))
            Text(label, style = MaterialTheme.typography.bodyLarge)
        }
        if (pendingActionType != null && pendingTargetKey != null) {
            PendingUnlockInlineRow(
                actionType = pendingActionType,
                targetKey = pendingTargetKey,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp)
            )
        }
    }
}

@Composable
fun NotificationAccessDialog(
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.notification_access_required_title)) },
        text = { Text(stringResource(R.string.notification_access_required_body)) },
        confirmButton = {
            TextButton(onClick = onOpenSettings) {
                Text(stringResource(R.string.open_notification_access))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@Composable
fun TimeLimitDialog(
    app: AppItem,
    onDismiss: () -> Unit,
    onConfirm: (TimeLimit, Int, Boolean) -> Unit
) {
    val limitState = rememberTimeLimitEditorState(app.timeLimit)
    var reopeningSeconds by remember { mutableIntStateOf(app.reopeningSeconds) }
    var trackBackgroundMedia by remember { mutableStateOf(app.trackBackgroundMedia) }
    val haptics = LocalHapticFeedback.current
    val hasEnabledLimit = if (limitState.perDay) {
        limitState.weeklyMinutes.any { it > 0 }
    } else {
        limitState.dailyMinutes > 0
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(stringResource(R.string.app_time_limit_dialog_title, app.name)) },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                TimeLimitEditor(limitState)
                if (hasEnabledLimit) {
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                trackBackgroundMedia = !trackBackgroundMedia
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = trackBackgroundMedia,
                            onCheckedChange = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                trackBackgroundMedia = it
                            }
                        )
                        Text(
                            text = stringResource(R.string.time_limit_count_background_audio),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(Modifier.height(16.dp))
                Text(stringResource(R.string.reopen_time))
                SecondInputField(
                    initialSeconds = reopeningSeconds,
                    onValueChange = { reopeningSeconds = it }
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val finalTrack = if (hasEnabledLimit) trackBackgroundMedia else false
                onConfirm(limitState.toTimeLimit(), reopeningSeconds, finalTrack)
            }) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@Composable
fun NumberPickerWheel(
    value: Int,
    range: IntRange,
    onValueChange: (Int) -> Unit,
    label: String,
    modifier: Modifier = Modifier.width(70.dp)
) {
    val items = range.toList()
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = items.indexOf(value))
    val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = listState)
    val currentOnValueChange by rememberUpdatedState(onValueChange)

    LaunchedEffect(listState.isScrollInProgress) {
        if (!listState.isScrollInProgress) {
            val centerIndex = listState.firstVisibleItemIndex
            if (centerIndex in items.indices) {
                currentOnValueChange(items[centerIndex])
            }
        }
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(bottom = 4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp)
                .background(
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                    MaterialTheme.shapes.medium
                ),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .background(
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
                    )
            )
            
            LazyColumn(
                state = listState,
                flingBehavior = snapFlingBehavior,
                contentPadding = PaddingValues(vertical = 40.dp),
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                items(items) { item ->
                    val isSelected = item == value
                    Box(
                        modifier = Modifier
                            .height(40.dp)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = item.toString().padStart(2, '0'),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            fontSize = if (isSelected) 22.sp else 18.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SecondInputField(
    initialSeconds: Int = 0,
    onValueChange: (Int) -> Unit
) {
    var seconds by remember { mutableIntStateOf(initialSeconds) }
    var textFieldValue by remember { mutableStateOf(seconds.toString()) }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxWidth().padding(16.dp)
    ) {
        SmallIncrementButton(label = "-15") {
            seconds = (seconds - 15).coerceAtLeast(0)
            textFieldValue = seconds.toString()
            onValueChange(seconds)
        }

        OutlinedTextField(
            value = textFieldValue,
            onValueChange = { typed ->
                val newValue = typed.westernDigits()
                if (newValue.all { it.isDigit() } || newValue.isEmpty()) {
                    textFieldValue = newValue
                    val parsed = newValue.toIntOrNull() ?: 0
                    seconds = parsed
                    onValueChange(parsed)
                }
            },
            modifier = Modifier
                .width(120.dp)
                .padding(horizontal = 8.dp),
            label = { Text(stringResource(R.string.seconds), fontSize = 12.sp) },
            textStyle = LocalTextStyle.current.copy(textAlign = TextAlign.Center),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true
        )

        SmallIncrementButton(label = "+15") {
            seconds += 15
            textFieldValue = seconds.toString()
            onValueChange(seconds)
        }
    }
}

@Composable
fun SmallIncrementButton(label: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        modifier = Modifier.height(40.dp)
    ) {
        Text(text = label, fontSize = 12.sp)
    }
}
