package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.runtime.*
import androidx.compose.material3.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.models.AppGroup
import io.github.warleysr.dechainer.models.AppItem
import io.github.warleysr.dechainer.notifications.MediaSessionMonitorService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.isLooserLimit
import io.github.warleysr.dechainer.screens.common.isLooserRestrictions
import io.github.warleysr.dechainer.screens.common.isLooserWindows
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.viewmodels.AppsViewModel
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel

@Composable
fun AppManagementDialogs(
    selectedApp: AppItem?,
    onDismissSelectedApp: () -> Unit,
    viewModel: AppsViewModel = viewModel(),
    deviceOwnerViewModel: DeviceOwnerViewModel = viewModel(),
    navViewModel: NavigationViewModel = viewModel()
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showTimeLimitDialog by remember { mutableStateOf<AppItem?>(null) }
    var showTimeWindowsDialog by remember { mutableStateOf<AppItem?>(null) }
    var showNoRestrictionsDialog by remember { mutableStateOf<AppItem?>(null) }
    var showGroupPickerDialog by remember { mutableStateOf<AppItem?>(null) }
    var showCreateGroupDialog by remember { mutableStateOf(false) }
    var showEditGroupDialog by remember { mutableStateOf<AppGroup?>(null) }
    var showNotificationAccessDialog by remember { mutableStateOf(false) }
    val recoveryGate = rememberRecoveryGate()
    val pendingItems by LockPolicyEngine.pendingItems.collectAsState()
    LaunchedEffect(pendingItems) {
        viewModel.loadApps(forceRefresh = true)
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

    selectedApp?.let { snapshot ->
        val app = viewModel.apps.find { it.packageName == snapshot.packageName } ?: snapshot
        AppActionDialog(
            app = app,
            onDismiss = onDismissSelectedApp,
            onToggleUninstall = {
                val newValue = !app.isUninstallBlocked
                recoveryGate.change(
                    loosening = app.isUninstallBlocked,
                    actionType = LockPolicyEngine.ACTION_SET_UNINSTALL_BLOCKED,
                    targetKey = app.packageName,
                    label = app.name,
                    payload = LockPolicyEngine.payload(newValue, app.isUninstallBlocked)
                ) { viewModel.setUninstallBlocked(app.packageName, newValue) }
                onDismissSelectedApp()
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
                onDismissSelectedApp()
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
                onDismissSelectedApp()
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
                onDismissSelectedApp()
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
                    onDismissSelectedApp()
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

    if (showCreateGroupDialog) {
        CreateGroupDialog(
            onDismiss = { showCreateGroupDialog = false },
            onConfirm = { name ->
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
