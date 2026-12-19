package io.github.warleysr.dechainer.screens.tabs

import android.app.admin.DevicePolicyManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Accessibility
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Web
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.BrowserRestrictionsManager
import io.github.warleysr.dechainer.data.DeviceAdmin
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.PermanentRestrictionsManager
import io.github.warleysr.dechainer.data.SystemRestrictions
import io.github.warleysr.dechainer.data.WatchdogManager
import io.github.warleysr.dechainer.notifications.MediaSessionMonitorService
import io.github.warleysr.dechainer.screens.common.NoDeviceOwnerPrivileges
import io.github.warleysr.dechainer.screens.common.PermanentBadge
import io.github.warleysr.dechainer.screens.common.RecoveryGate
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.countdownText
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel
import io.github.warleysr.dechainer.viewmodels.RestrictionsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RestrictionsTab(
    deviceOwnerViewModel: DeviceOwnerViewModel = viewModel(),
    restrictionsViewModel: RestrictionsViewModel = viewModel(),
    navViewModel: NavigationViewModel = viewModel()
) {
    val recoveryGate = rememberRecoveryGate()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var showDnsDialog by remember { mutableStateOf(false) }
    var dnsErrorRes by remember { mutableStateOf<Int?>(null) }
    var isApplyingDns by remember { mutableStateOf(false) }
    var autoQuarantineEnabled by remember { mutableStateOf(LockPolicyEngine.isAutoQuarantineEnabled(context)) }
    var uninstallBlocked by remember { mutableStateOf(isSelfUninstallBlocked(context)) }

    val advancedBlockingRequired = stringResource(R.string.advanced_blocking_required)

    LifecycleResumeEffect(Unit) {
        autoQuarantineEnabled = LockPolicyEngine.isAutoQuarantineEnabled(context)
        uninstallBlocked = isSelfUninstallBlocked(context)
        restrictionsViewModel.loadRestrictions()
        onPauseOrDispose { }
    }

    if (!deviceOwnerViewModel.isDeviceOwner()) {
        NoDeviceOwnerPrivileges(navViewModel)
    } else {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                ) {
                    WatchdogStatusCards()
                    Spacer(modifier = Modifier.height(16.dp))

                    DeviceProtectionCard(
                        recoveryGate = recoveryGate,
                        autoQuarantineEnabled = autoQuarantineEnabled,
                        onAutoQuarantineChange = { checked ->
                            recoveryGate.change(
                                loosening = !checked,
                                actionType = LockPolicyEngine.ACTION_SET_AUTO_QUARANTINE,
                                targetKey = "auto_quarantine",
                                label = context.getString(R.string.auto_quarantine_new_apps),
                                payload = LockPolicyEngine.payload(checked, autoQuarantineEnabled)
                            ) {
                                LockPolicyEngine.setAutoQuarantineEnabled(context, checked)
                                autoQuarantineEnabled = checked
                            }
                        },
                        uninstallBlocked = uninstallBlocked,
                        onUninstallBlockedChange = { checked ->
                            recoveryGate.change(
                                loosening = uninstallBlocked && !checked,
                                actionType = LockPolicyEngine.ACTION_SET_UNINSTALL_BLOCKED,
                                targetKey = context.packageName,
                                label = context.getString(R.string.protect_app_from_uninstall),
                                payload = LockPolicyEngine.payload(checked, uninstallBlocked)
                            ) {
                                val succeeded = runCatching {
                                    DeviceAdmin.policyManager.setUninstallBlocked(
                                        DeviceAdmin.component,
                                        context.packageName,
                                        checked
                                    )
                                }.isSuccess
                                if (succeeded) uninstallBlocked = checked
                            }
                        },
                        currentDns = runCatching { deviceOwnerViewModel.getPrivateDNS() }.getOrNull(),
                        onOpenDns = {
                            dnsErrorRes = null
                            showDnsDialog = true
                        },
                        onOpenBrowserRestrictions = { navViewModel.navigateTo("browser_restrictions") },
                        onOpenActivityBlocker = {
                            if (!DechainerAccessibilityService.isRunning) {
                                scope.launch { snackbarHostState.showSnackbar(advancedBlockingRequired) }
                            } else {
                                navViewModel.navigateTo("activity_blocker")
                            }
                        }
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    RestrictionAccordion(
                        title = stringResource(R.string.recommended_configs),
                        keys = restrictionsViewModel.recommendedKeys,
                        viewModel = restrictionsViewModel,
                        recoveryGate = recoveryGate,
                        defaultExpanded = true
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    RestrictionAccordion(
                        title = stringResource(R.string.other_restrictions),
                        keys = restrictionsViewModel.otherKeys,
                        viewModel = restrictionsViewModel,
                        recoveryGate = recoveryGate,
                        defaultExpanded = false,
                        showSearch = true
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Button(
                    onClick = {
                        val applyObj = org.json.JSONObject()
                        val relockObj = org.json.JSONObject()
                        val keys = (
                            SystemRestrictions.allKeys +
                                restrictionsViewModel.draftRestrictions.keys +
                                restrictionsViewModel.appliedRestrictions.keys
                            ).distinct()
                        keys.forEach { key ->
                            applyObj.put(key, restrictionsViewModel.draftRestrictions[key] ?: false)
                            relockObj.put(key, restrictionsViewModel.appliedRestrictions[key] ?: false)
                        }
                        recoveryGate.change(
                            loosening = restrictionsViewModel.isLoosening(),
                            actionType = LockPolicyEngine.ACTION_APPLY_DPM_RESTRICTIONS,
                            targetKey = "dpm_restrictions",
                            label = context.getString(R.string.restrictions),
                            payload = LockPolicyEngine.payload(applyObj, relockObj)
                        ) { restrictionsViewModel.applyChanges() }
                    },
                    enabled = restrictionsViewModel.hasPendingChanges(),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Block,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.apply_restrictions),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }

    if (showDnsDialog) {
        val currentDns = deviceOwnerViewModel.getPrivateDNS()
        DnsSelectionDialog(
            currentDns = currentDns,
            errorRes = dnsErrorRes,
            isLoading = isApplyingDns,
            onDismiss = { if (!isApplyingDns) showDnsDialog = false },
            onApply = { host ->
                recoveryGate.changeForFeature(
                    PermanentRestrictionsManager.KEY_DNS_SETTINGS,
                    loosening = true,
                    actionType = LockPolicyEngine.ACTION_SET_PRIVATE_DNS,
                    targetKey = "private_dns",
                    label = context.getString(R.string.dns_settings),
                    payload = LockPolicyEngine.payload(host, currentDns ?: org.json.JSONObject.NULL)
                ) {
                    dnsErrorRes = null
                    isApplyingDns = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { deviceOwnerViewModel.setPrivateDNS(host) }
                                .getOrDefault(DevicePolicyManager.PRIVATE_DNS_SET_ERROR_FAILURE_SETTING)
                        }
                        isApplyingDns = false
                        if (result == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR) {
                            showDnsDialog = false
                        } else {
                            dnsErrorRes = when (result) {
                                DevicePolicyManager.PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING ->
                                    R.string.dns_error_not_serving
                                else -> R.string.dns_error_failure
                            }
                        }
                    }
                }
            }
        )
    }

    RecoveryGateDialog(recoveryGate)
}

@Composable
private fun WatchdogStatusCards() {
    val context = LocalContext.current
    var tick by remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) {
        while (true) {
            tick++
            delay(1_000L)
        }
    }

    val accEnabled = remember(tick) {
        DechainerAccessibilityService.isEnabledInSettings(context) ||
            DechainerAccessibilityService.isRunning
    }
    val accPenalty = remember(tick) {
        WatchdogManager.getAccessibilityPenaltyRemainingMs(context)
    }
    val notifEnabled = remember(tick) { MediaSessionMonitorService.isEnabled(context) }
    val notifPenalty = remember(tick) {
        WatchdogManager.getNotificationPenaltyRemainingMs(context)
    }
    val mediaTracking = remember(tick) {
        WatchdogManager.hasAnyBackgroundMediaTracking(context)
    }

    DechainerCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(R.string.watchdog_section_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            WatchdogStatusRow(
                icon = Icons.Outlined.Accessibility,
                title = stringResource(R.string.watchdog_accessibility_title),
                description = stringResource(R.string.watchdog_accessibility_desc),
                status = when {
                    accPenalty > 0L -> stringResource(
                        R.string.watchdog_penalty_cooldown,
                        countdownText(accPenalty)
                    )
                    accEnabled -> stringResource(R.string.watchdog_status_protected)
                    else -> stringResource(R.string.watchdog_status_off)
                },
                active = accEnabled || accPenalty > 0L,
                warning = accPenalty > 0L || !accEnabled
            )
            HorizontalDivider()
            WatchdogStatusRow(
                icon = Icons.Outlined.Notifications,
                title = stringResource(R.string.watchdog_notification_title),
                description = stringResource(R.string.watchdog_notification_desc),
                status = when {
                    notifPenalty > 0L -> stringResource(
                        R.string.watchdog_penalty_cooldown,
                        countdownText(notifPenalty)
                    )
                    !notifEnabled && mediaTracking -> stringResource(R.string.watchdog_status_revoked)
                    notifEnabled && mediaTracking -> stringResource(R.string.watchdog_status_protected)
                    notifEnabled -> stringResource(R.string.watchdog_status_protected)
                    else -> stringResource(R.string.watchdog_notification_idle)
                },
                active = notifEnabled && mediaTracking,
                warning = notifPenalty > 0L || (!notifEnabled && mediaTracking)
            )
        }
    }
}

@Composable
private fun WatchdogStatusRow(
    icon: ImageVector,
    title: String,
    description: String,
    status: String,
    active: Boolean,
    warning: Boolean
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(8.dp))
        Surface(
            shape = RoundedCornerShape(50),
            color = when {
                warning -> MaterialTheme.colorScheme.errorContainer
                active -> MaterialTheme.colorScheme.primaryContainer
                else -> MaterialTheme.colorScheme.surfaceVariant
            }
        ) {
            Text(
                text = status,
                style = MaterialTheme.typography.labelSmall,
                color = when {
                    warning -> MaterialTheme.colorScheme.onErrorContainer
                    active -> MaterialTheme.colorScheme.onPrimaryContainer
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
            )
        }
    }
}

@Composable
private fun DeviceProtectionCard(
    recoveryGate: RecoveryGate,
    autoQuarantineEnabled: Boolean,
    onAutoQuarantineChange: (Boolean) -> Unit,
    uninstallBlocked: Boolean,
    onUninstallBlockedChange: (Boolean) -> Unit,
    currentDns: String?,
    onOpenDns: () -> Unit,
    onOpenBrowserRestrictions: () -> Unit,
    onOpenActivityBlocker: () -> Unit
) {
    DechainerCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) {
            Text(
                text = stringResource(R.string.device_protection_section),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
            )
            HorizontalDivider()
            ProtectionActionRow(
                icon = Icons.Outlined.Dns,
                title = stringResource(R.string.dns_settings),
                supporting = currentDns?.let { stringResource(R.string.private_dns_pinned, it) }
                    ?: stringResource(R.string.private_dns_none),
                onClick = onOpenDns
            )
            HorizontalDivider()
            ProtectionActionRow(
                icon = Icons.Outlined.Web,
                title = stringResource(R.string.browser_titanium_policies),
                supporting = stringResource(R.string.browser_titanium_policies_desc),
                onClick = onOpenBrowserRestrictions
            )
            BrowserPolicyToggles(
                recoveryGate = recoveryGate,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
            )
            HorizontalDivider()
            ProtectionActionRow(
                icon = Icons.Outlined.Security,
                title = stringResource(R.string.activity_blocker),
                supporting = stringResource(R.string.activity_blocker_description),
                onClick = onOpenActivityBlocker
            )
            HorizontalDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Outlined.Security,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        stringResource(R.string.auto_quarantine_new_apps),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        stringResource(R.string.auto_quarantine_new_apps_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = autoQuarantineEnabled,
                    onCheckedChange = onAutoQuarantineChange
                )
            }
            HorizontalDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Outlined.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        stringResource(R.string.protect_app_from_uninstall),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        stringResource(R.string.protect_app_from_uninstall_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = uninstallBlocked,
                    onCheckedChange = onUninstallBlockedChange
                )
            }
        }
    }
}

@Composable
private fun ProtectionActionRow(
    icon: ImageVector,
    title: String,
    supporting: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RestrictionAccordion(
    title: String,
    keys: List<String>,
    viewModel: RestrictionsViewModel,
    recoveryGate: RecoveryGate,
    defaultExpanded: Boolean,
    showSearch: Boolean = false
) {
    var expanded by remember { mutableStateOf(defaultExpanded) }
    var searchQuery by remember { mutableStateOf("") }
    val context = LocalContext.current
    val permanentDpcKeys = remember(keys) {
        keys.filter { PermanentRestrictionsManager.isDpcPermanent(context, it) }.toSet()
    }

    val labelMap = remember(keys) {
        keys.associateWith { key ->
            SystemRestrictions.resolveStringRes(context, key)
        }
    }

    val filteredKeys = remember(keys, searchQuery, labelMap) {
        if (searchQuery.isEmpty()) {
            keys
        } else {
            val queryNorm = SystemRestrictions.normalizeForSearch(searchQuery)
            keys.filter { key ->
                val label = labelMap[key]?.let { context.getString(it) } ?: key
                SystemRestrictions.normalizeForSearch(label).contains(queryNorm) ||
                    SystemRestrictions.normalizeForSearch(key).contains(queryNorm)
            }
        }
    }

    val isAllEnabled = viewModel.isAllDraftsEnabled(filteredKeys)
    val enabledCount = keys.count { viewModel.draftRestrictions[it] == true }

    DechainerCard(
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(
                    checked = isAllEnabled,
                    onCheckedChange = { checked ->
                        viewModel.toggleAllDrafts(filteredKeys, checked, permanentDpcKeys)
                        if (!checked && filteredKeys.any { it in permanentDpcKeys }) {
                            recoveryGate.showPermanentBlockedDialog()
                        }
                    }
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f).padding(start = 6.dp)
                )
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                ) {
                    Text(
                        text = "$enabledCount/${keys.size}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                    )
                }
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null
                    )
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .padding(start = 12.dp, end = 12.dp, bottom = 14.dp)
                ) {
                    HorizontalDivider(
                        modifier = Modifier.padding(bottom = 10.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                    )

                    if (showSearch) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 10.dp),
                            shape = RoundedCornerShape(14.dp),
                            placeholder = { Text(stringResource(R.string.search_restrictions)) },
                            leadingIcon = { Icon(Icons.Default.Search, null) },
                            singleLine = true
                        )
                    }

                    filteredKeys.forEach { key ->
                        val isPermanent = key in permanentDpcKeys
                        RestrictionItem(
                            label = labelMap[key]?.let { stringResource(it) } ?: key,
                            value = key,
                            checked = viewModel.draftRestrictions[key] == true,
                            isApplied = viewModel.appliedRestrictions[key] == true,
                            isPermanent = isPermanent,
                            onCheckedChange = { checked ->
                                if (!checked && isPermanent) {
                                    recoveryGate.showPermanentBlockedDialog()
                                } else {
                                    viewModel.toggleDraft(key, checked)
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun RestrictionItem(
    label: String,
    value: String,
    checked: Boolean,
    isApplied: Boolean,
    isPermanent: Boolean = false,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
        Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (isPermanent) {
            PermanentBadge(modifier = Modifier.padding(start = 8.dp))
        } else if (isApplied) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.extraSmall,
                modifier = Modifier.padding(start = 8.dp)
            ) {
                Text(
                    text = stringResource(R.string.active),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
    }
}

private fun isSelfUninstallBlocked(context: Context): Boolean = runCatching {
    val dpm = DeviceAdmin.policyManager
    dpm.isUninstallBlocked(DeviceAdmin.component, context.packageName)
}.getOrDefault(false)
