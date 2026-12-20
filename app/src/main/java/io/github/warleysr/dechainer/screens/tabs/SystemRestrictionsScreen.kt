package io.github.warleysr.dechainer.screens.tabs

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.UserManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.DeviceAdmin
import io.github.warleysr.dechainer.data.DeviceOwnerRepository
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.SystemRestrictions
import io.github.warleysr.dechainer.screens.common.NoDeviceOwnerPrivileges
import io.github.warleysr.dechainer.screens.common.PendingUnlockInlineRow
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun SystemRestrictionsScreen(
    deviceOwnerViewModel: DeviceOwnerViewModel = viewModel(),
    navViewModel: NavigationViewModel = viewModel()
) {
    val context = LocalContext.current
    val recoveryGate = rememberRecoveryGate()
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val dpm = remember { runCatching { DeviceAdmin.policyManager }.getOrNull() }

    var restrictions by remember { mutableStateOf(readRestrictions(dpm)) }
    var autoQuarantineEnabled by remember { mutableStateOf(LockPolicyEngine.isAutoQuarantineEnabled(context)) }
    var uninstallBlocked by remember { mutableStateOf(isSelfUninstallBlocked(context)) }
    val lockState by LockPolicyEngine.lockState.collectAsState()
    val pendingItems by LockPolicyEngine.pendingItems.collectAsState()

    fun refresh() {
        restrictions = readRestrictions(dpm)
        autoQuarantineEnabled = LockPolicyEngine.isAutoQuarantineEnabled(context)
        uninstallBlocked = isSelfUninstallBlocked(context)
    }

    LifecycleResumeEffect(Unit) {
        deviceOwnerViewModel.refreshDeviceOwner()
        LockPolicyEngine.refreshState(context)
        refresh()
        onPauseOrDispose { }
    }
    LaunchedEffect(Unit) {
        LockPolicyEngine.refreshState(context)
        refresh()
    }
    LaunchedEffect(lockState, pendingItems) {
        refresh()
    }

    if (!deviceOwnerViewModel.isDeviceOwner()) {
        NoDeviceOwnerPrivileges(navViewModel)
        return
    }

    fun applyDpmRestriction(key: String, checked: Boolean) {
        val result = SystemRestrictions.setDpmRestriction(key, checked)
        if (result.isFailure) {
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.dpm_restriction_failed))
            }
        }
        refresh()
    }

    fun applyDpmToggle(key: String, checked: Boolean, label: String) {
        if (checked) {
            recoveryGate.change(
                loosening = false,
                actionType = LockPolicyEngine.ACTION_APPLY_DPM_RESTRICTIONS,
                targetKey = key,
                label = label,
                payload = LockPolicyEngine.payload(
                    org.json.JSONObject().put(key, true),
                    org.json.JSONObject().put(key, false)
                )
            ) {
                applyDpmRestriction(key, true)
            }
            return
        }
        recoveryGate.change(
            loosening = true,
            actionType = LockPolicyEngine.ACTION_APPLY_DPM_RESTRICTIONS,
            targetKey = key,
            label = label,
            payload = LockPolicyEngine.payload(
                org.json.JSONObject().put(key, false),
                org.json.JSONObject().put(key, true)
            )
        ) {
            applyDpmRestriction(key, false)
        }
    }

    val coreKeys = SystemRestrictions.coreAntiTamperKeys
    val otherKeys = remember {
        SystemRestrictions.allKeys
            .filterNot { it in SystemRestrictions.coreAntiTamperKeys }
            .sortedBy { it.lowercase(Locale.getDefault()) }
    }
    var otherExpanded by remember { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            Column {
                Text(
                    text = stringResource(R.string.system_restrictions_protection_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                RestrictionSwitchRow(
                    label = stringResource(R.string.auto_quarantine_new_apps),
                    supporting = stringResource(R.string.auto_quarantine_new_apps_desc),
                    checked = autoQuarantineEnabled,
                    actionType = LockPolicyEngine.ACTION_SET_AUTO_QUARANTINE,
                    targetKey = "auto_quarantine",
                    onCheckedChange = { checked ->
                        if (checked) {
                            recoveryGate.change(
                                loosening = false,
                                actionType = LockPolicyEngine.ACTION_SET_AUTO_QUARANTINE,
                                targetKey = "auto_quarantine",
                                label = context.getString(R.string.auto_quarantine_new_apps),
                                payload = LockPolicyEngine.payload(true, false)
                            ) {
                                LockPolicyEngine.setAutoQuarantineEnabled(context, true)
                                refresh()
                            }
                        } else {
                            recoveryGate.change(
                                loosening = true,
                                actionType = LockPolicyEngine.ACTION_SET_AUTO_QUARANTINE,
                                targetKey = "auto_quarantine",
                                label = context.getString(R.string.auto_quarantine_new_apps),
                                payload = LockPolicyEngine.payload(false, autoQuarantineEnabled)
                            ) {
                                LockPolicyEngine.setAutoQuarantineEnabled(context, false)
                                refresh()
                            }
                        }
                    }
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                RestrictionSwitchRow(
                    label = stringResource(R.string.protect_app_from_uninstall),
                    supporting = stringResource(R.string.protect_app_from_uninstall_desc),
                    checked = uninstallBlocked,
                    actionType = LockPolicyEngine.ACTION_SET_UNINSTALL_BLOCKED,
                    targetKey = context.packageName,
                    onCheckedChange = { checked ->
                        val applyUninstallBlock = {
                            val succeeded = DeviceOwnerRepository.setUninstallBlocked(
                                context.packageName,
                                checked
                            )
                            if (succeeded) refresh()
                        }
                        if (checked) {
                            recoveryGate.change(
                                loosening = false,
                                actionType = LockPolicyEngine.ACTION_SET_UNINSTALL_BLOCKED,
                                targetKey = context.packageName,
                                label = context.getString(R.string.protect_app_from_uninstall),
                                payload = LockPolicyEngine.payload(true, false)
                            ) {
                                applyUninstallBlock()
                            }
                        } else {
                            recoveryGate.change(
                                loosening = uninstallBlocked,
                                actionType = LockPolicyEngine.ACTION_SET_UNINSTALL_BLOCKED,
                                targetKey = context.packageName,
                                label = context.getString(R.string.protect_app_from_uninstall),
                                payload = LockPolicyEngine.payload(false, uninstallBlocked)
                            ) {
                                applyUninstallBlock()
                            }
                        }
                    }
                )
            }
        }

        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            Column {
                Text(
                    text = stringResource(R.string.system_restrictions_core_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                coreKeys.forEachIndexed { index, key ->
                    if (index > 0) HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    val label = coreRestrictionLabel(key)
                    RestrictionSwitchRow(
                        label = label,
                        supporting = null,
                        checked = restrictions[key] == true,
                        actionType = LockPolicyEngine.ACTION_APPLY_DPM_RESTRICTIONS,
                        targetKey = key,
                        onCheckedChange = { checked -> applyDpmToggle(key, checked, label) }
                    )
                }
            }
        }

        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            otherExpanded = !otherExpanded
                        }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.system_restrictions_other_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = otherKeys.size.toString(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        imageVector = if (otherExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null
                    )
                }
                AnimatedVisibility(visible = otherExpanded) {
                    Column {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        otherKeys.forEachIndexed { index, key ->
                            if (index > 0) HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            val label = otherRestrictionLabel(key)
                            RestrictionSwitchRow(
                                label = label,
                                supporting = null,
                                checked = restrictions[key] == true,
                                actionType = LockPolicyEngine.ACTION_APPLY_DPM_RESTRICTIONS,
                                targetKey = key,
                                onCheckedChange = { checked -> applyDpmToggle(key, checked, label) }
                            )
                        }
                    }
                }
            }
        }
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }

    RecoveryGateDialog(recoveryGate)
}

@Composable
private fun RestrictionSwitchRow(
    label: String,
    supporting: String?,
    checked: Boolean,
    actionType: String,
    targetKey: String,
    onCheckedChange: (Boolean) -> Unit
) {
    val haptics = LocalHapticFeedback.current
    val toggle: (Boolean) -> Unit = {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onCheckedChange(it)
    }
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { toggle(!checked) }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                if (supporting != null) {
                    Text(
                        supporting,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Switch(checked = checked, onCheckedChange = toggle)
        }
        PendingUnlockInlineRow(actionType = actionType, targetKey = targetKey)
    }
}

@Composable
private fun coreRestrictionLabel(key: String): String = when (key) {
    UserManager.DISALLOW_DEBUGGING_FEATURES -> stringResource(R.string.disallow_debugging_features)
    UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY ->
        stringResource(R.string.prohibit_unknown_sources_globally)
    UserManager.DISALLOW_SAFE_BOOT -> stringResource(R.string.disallow_safe_boot)
    UserManager.DISALLOW_FACTORY_RESET -> stringResource(R.string.disallow_factory_reset)
    UserManager.DISALLOW_CONFIG_DATE_TIME -> stringResource(R.string.prohibit_date_time_changes)
    UserManager.DISALLOW_ADD_USER -> stringResource(R.string.disallow_add_user)
    "no_add_clone_profile" -> stringResource(R.string.prohibit_clone_profile)
    UserManager.DISALLOW_CONFIG_VPN -> stringResource(R.string.disallow_config_vpn)
    UserManager.DISALLOW_CONFIG_PRIVATE_DNS -> stringResource(R.string.disallow_config_private_dns)
    else -> humanizeRestrictionKey(key)
}

@Composable
private fun otherRestrictionLabel(key: String): String {
    val context = LocalContext.current
    val resId = remember(key) { SystemRestrictions.resolveStringRes(context, key) }
    return if (resId != null) stringResource(resId) else remember(key) { humanizeRestrictionKey(key) }
}

private fun humanizeRestrictionKey(key: String): String =
    key.removePrefix("no_")
        .removePrefix("disallow_")
        .removePrefix("allow_")
        .removePrefix("ensure_")
        .replace('_', ' ')
        .trim()
        .replaceFirstChar { it.titlecase(Locale.getDefault()) }

private fun readRestrictions(dpm: DevicePolicyManager?): Map<String, Boolean> {
    val manager = dpm ?: return emptyMap()
    val bundle = runCatching { manager.getUserRestrictions(DeviceAdmin.component) }.getOrNull()
        ?: return emptyMap()
    return SystemRestrictions.allKeys.associateWith { bundle.getBoolean(it, false) }
}

private fun isSelfUninstallBlocked(context: Context): Boolean = runCatching {
    DeviceAdmin.policyManager.isUninstallBlocked(DeviceAdmin.component, context.packageName)
}.getOrDefault(false)
