package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.runtime.*
import androidx.compose.material3.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.R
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
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.security.SecurityManager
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
    var showGroupsManagementDialog by remember { mutableStateOf(false) }
    var showCreateGroupDialog by remember { mutableStateOf(false) }
    var showEditGroupDialog by remember { mutableStateOf<AppGroup?>(null) }
    var showNotificationAccessDialog by remember { mutableStateOf(false) }
    val recoveryGate = rememberRecoveryGate()

    selectedApp?.let { snapshot ->
        val app = viewModel.apps.find { it.packageName == snapshot.packageName } ?: snapshot
        AppActionDialog(
            app = app,
            onDismiss = onDismissSelectedApp,
            onBlock = {
                recoveryGate.changeForFeature(DelayLockManager.appBlockKey(app.packageName), loosening = app.isHidden) {
                    viewModel.blockApp(app.packageName, !app.isHidden)
                }
                onDismissSelectedApp()
            },
            onToggleUninstall = {
                recoveryGate.changeForFeature(DelayLockManager.appUninstallKey(app.packageName), loosening = app.isUninstallBlocked) {
                    viewModel.setUninstallBlocked(app.packageName, !app.isUninstallBlocked)
                }
                onDismissSelectedApp()
            },
            onSuspend = {
                recoveryGate.changeForFeature(DelayLockManager.appSuspendKey(app.packageName), loosening = app.isSuspended) {
                    viewModel.suspendApp(app.packageName, !app.isSuspended)
                }
                onDismissSelectedApp()
            },
            onSetTimeLimit = {
                showTimeLimitDialog = app
            },
            onSetTimeWindows = {
                showTimeWindowsDialog = app
            },
            onToggleBackgroundMedia = { enabled ->
                recoveryGate.changeForFeature(DelayLockManager.appBgMediaKey(app.packageName), loosening = app.trackBackgroundMedia && !enabled) {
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
            onConfirm = { limit ->
                recoveryGate.changeForFeature(DelayLockManager.appLimitKey(app.packageName), isLooserLimit(app.timeLimit, limit)) {
                    viewModel.setAppTimeLimit(app.packageName, limit)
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
                recoveryGate.changeForFeature(DelayLockManager.appWindowKey(app.packageName), isLooserWindows(app.timeWindows, windows)) {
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
                val currentGroupId = viewModel.groupFor(app.packageName)?.id
                val leaving = currentGroupId != null && currentGroupId != groupId
                val key = currentGroupId?.let { DelayLockManager.appGroupKey(it) } ?: DelayLockManager.appLimitKey(app.packageName)
                recoveryGate.changeForFeature(key, leaving) { viewModel.setPackageGroup(app.packageName, groupId) }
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
                val addedPackages = packageNames - group.packageNames
                val lockedSourceGroup = viewModel.groups.firstOrNull { other ->
                    other.id != group.id &&
                        addedPackages.any { it in other.packageNames } &&
                        !SecurityManager.isSessionActive() &&
                        !DelayLockManager.isUnlocked(context, DelayLockManager.appGroupKey(other.id))
                }
                if (lockedSourceGroup != null) {
                    recoveryGate.runForFeature(DelayLockManager.appGroupKey(lockedSourceGroup.id)) {}
                } else {
                    val loosening = isLooserLimit(group.timeLimit, limit) ||
                        isLooserWindows(group.timeWindows, windows) ||
                        !packageNames.containsAll(group.packageNames) ||
                        (group.trackBackgroundMedia && !trackBackgroundMedia)
                    recoveryGate.changeForFeature(DelayLockManager.appGroupKey(group.id), loosening) {
                        if (name != group.name) viewModel.renameGroup(group.id, name)
                        viewModel.setGroupTimeLimit(group.id, limit)
                        viewModel.setGroupTimeWindows(group.id, windows)
                        viewModel.setGroupPackages(group.id, packageNames)
                        viewModel.setGroupTrackBackgroundMedia(group.id, trackBackgroundMedia)
                    }
                }
                showEditGroupDialog = null
            },
            onDelete = {
                recoveryGate.runForFeature(DelayLockManager.appGroupKey(group.id)) { viewModel.deleteGroup(group.id) }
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
