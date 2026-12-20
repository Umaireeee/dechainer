package io.github.warleysr.dechainer.screens.tabs

import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.ui.theme.SettingsGroupDivider

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.AutoQuarantineManager
import io.github.warleysr.dechainer.data.BrowserRestrictionsManager
import io.github.warleysr.dechainer.data.LockPolicyEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import io.github.warleysr.dechainer.screens.common.PendingUnlockInlineRow
import io.github.warleysr.dechainer.screens.common.RecoveryGate
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.isLooserRestrictions
import io.github.warleysr.dechainer.screens.common.rememberDrawableBitmap
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.models.AppItem
import io.github.warleysr.dechainer.viewmodels.AppsViewModel
import io.github.warleysr.dechainer.viewmodels.BlockedList
import io.github.warleysr.dechainer.viewmodels.BrowserRestrictionsViewModel
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserRestrictionsScreen(
    viewModel: BrowserRestrictionsViewModel = viewModel(),
    appsViewModel: AppsViewModel = viewModel(),
    deviceOwnerViewModel: DeviceOwnerViewModel = viewModel(),
    navViewModel: NavigationViewModel = viewModel()
) {
    var showEditDialog by remember { mutableStateOf<BlockedList?>(null) }
    var isCreatingNew by remember { mutableStateOf(false) }
    var showNoRestrictionsDialog by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val recoveryGate = rememberRecoveryGate()
    val pendingItems by LockPolicyEngine.pendingItems.collectAsState()

    LifecycleResumeEffect(Unit) {
        deviceOwnerViewModel.refreshDeviceOwner()
        viewModel.refresh()
        scope.launch(Dispatchers.IO) {
            BrowserRestrictionsManager(context).applyRestrictions()
        }
        onPauseOrDispose { }
    }
    LaunchedEffect(Unit) {
        viewModel.refresh()
    }
    LaunchedEffect(pendingItems) {
        viewModel.refresh()
    }

    Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        ) {
            item {
                Spacer(Modifier.height(16.dp))
                Text(
                    stringResource(R.string.browser_protection_title),
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    stringResource(R.string.browser_titanium_policies_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                BrowserPolicyToggles(recoveryGate = recoveryGate)
                Spacer(Modifier.height(16.dp))

                Text(
                    stringResource(R.string.allowed_browsers),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                
                DechainerCard(modifier = Modifier.fillMaxWidth()) {
                    Column {
                        viewModel.browsers.forEachIndexed { index, browser ->
                            if (index > 0) SettingsGroupDivider()
                            val manager = BrowserRestrictionsManager(context)
                            val notSupported = !manager.supportsRestrictions(browser.packageName)
                            val browserIcon = rememberDrawableBitmap(browser.icon, browser.packageName)
                            Column {
                                ListItem(
                                    colors = ListItemDefaults.colors(
                                        containerColor = androidx.compose.ui.graphics.Color.Transparent
                                    ),
                                    modifier = Modifier.clickable {
                                        if (notSupported) {
                                            showNoRestrictionsDialog = browser.name
                                        } else {
                                            navViewModel.navigateToAppRestrictions(
                                                AppItem(
                                                    name = browser.name,
                                                    packageName = browser.packageName,
                                                    icon = browser.icon,
                                                    isSystem = false,
                                                    isUninstallBlocked = false
                                                )
                                            )
                                        }
                                    },
                                    headlineContent = { Text(browser.name) },
                                    supportingContent = {
                                        Column {
                                            Text(browser.packageName)
                                            if (notSupported) {
                                                Text(
                                                    stringResource(R.string.browser_support_warning),
                                                    color = MaterialTheme.colorScheme.error,
                                                    style = MaterialTheme.typography.labelSmall
                                                )
                                            }
                                        }
                                    },
                                    leadingContent = {
                                        if (browserIcon != null) {
                                            Image(
                                                bitmap = browserIcon,
                                                contentDescription = null,
                                                modifier = Modifier.size(32.dp)
                                            )
                                        } else {
                                            Spacer(Modifier.size(32.dp))
                                        }
                                    },
                                    trailingContent = {
                                        Switch(
                                            checked = !browser.isSuspended,
                                            onCheckedChange = { checked ->
                                                val wasSuspended = browser.isSuspended
                                                val newSuspended = !checked
                                                val quarantined = AutoQuarantineManager.isQuarantined(
                                                    context,
                                                    browser.packageName
                                                )
                                                val unsuspendingQuarantined = !newSuspended && quarantined
                                                recoveryGate.change(
                                                    loosening = checked,
                                                    actionType = if (unsuspendingQuarantined) {
                                                        LockPolicyEngine.ACTION_UNQUARANTINE_APP
                                                    } else {
                                                        LockPolicyEngine.ACTION_SET_APP_SUSPENDED
                                                    },
                                                    targetKey = browser.packageName,
                                                    label = browser.name,
                                                    payload = if (unsuspendingQuarantined) {
                                                        LockPolicyEngine.payload(true, false)
                                                    } else {
                                                        LockPolicyEngine.payload(newSuspended, wasSuspended)
                                                    }
                                                ) {
                                                    if (unsuspendingQuarantined) {
                                                        AutoQuarantineManager.approveAndUnsuspend(
                                                            context,
                                                            browser.packageName
                                                        )
                                                        viewModel.refresh()
                                                    } else {
                                                        viewModel.setBrowserSuspended(
                                                            browser.packageName,
                                                            newSuspended
                                                        )
                                                    }
                                                }
                                            }
                                        )
                                    }
                                )
                                PendingUnlockInlineRow(
                                    actionType = LockPolicyEngine.ACTION_SET_APP_SUSPENDED,
                                    targetKey = browser.packageName
                                )
                                PendingUnlockInlineRow(
                                    actionType = LockPolicyEngine.ACTION_UNQUARANTINE_APP,
                                    targetKey = browser.packageName
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))
            }

            item {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.blocked_sites),
                        style = MaterialTheme.typography.titleLarge
                    )
                    IconButton(onClick = { 
                        isCreatingNew = true
                        showEditDialog = BlockedList("", "", emptyList())
                    }) {
                        Icon(Icons.Default.Add, contentDescription = null)
                    }
                }
                PendingUnlockInlineRow(
                    actionType = LockPolicyEngine.ACTION_SET_BROWSER_LISTS,
                    targetKey = "browser_lists"
                )
            }

            items(viewModel.blockedLists, key = { "url_${it.id}" }) { list ->
                BlockedListAccordion(
                    list = list,
                    onEdit = { 
                        isCreatingNew = false
                        showEditDialog = list 
                    },
                    onDelete = {
                        val oldLists = viewModel.blockedLists
                        val newLists = oldLists.filterNot { it.id == list.id }
                        recoveryGate.change(
                            loosening = true,
                            actionType = LockPolicyEngine.ACTION_SET_BROWSER_LISTS,
                            targetKey = "browser_lists",
                            label = list.title,
                            payload = LockPolicyEngine.payload(
                                encodeBlockedLists(newLists),
                                encodeBlockedLists(oldLists)
                            )
                        ) { viewModel.removeList(list.id) }
                    }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

        }
    }



    showNoRestrictionsDialog?.let { browserName ->
        AlertDialog(
            onDismissRequest = { showNoRestrictionsDialog = null },
            title = { Text(browserName) },
            text = { Text(stringResource(R.string.no_restrictions_available, browserName)) },
            confirmButton = {
                TextButton(onClick = { showNoRestrictionsDialog = null }) {
                    Text(stringResource(R.string.confirm))
                }
            }
        )
    }

    if (showEditDialog != null) {
        val currentList = showEditDialog!!
        var title by remember { mutableStateOf(currentList.title) }
        var sites by remember { mutableStateOf(currentList.sites.joinToString("\n")) }
        
        AlertDialog(
            onDismissRequest = { showEditDialog = null },
            title = { 
                Text(
                    if (isCreatingNew) {
                        stringResource(R.string.add_site)
                    } else currentList.title
                )
            },
            text = {
                Column {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text(stringResource(R.string.list_title)) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = sites,
                        onValueChange = { sites = it },
                        label = { Text(stringResource(R.string.sites_lines)) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 5
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (title.isNotBlank()) {
                        val newSites = sites.lines().filter { it.isNotBlank() }.map { it.trim() }
                        val oldLists = viewModel.blockedLists
                        val newId = if (isCreatingNew) System.currentTimeMillis().toString() else currentList.id
                        val newList = BlockedList(newId, title, newSites)
                        val newLists = if (oldLists.any { it.id == newId }) {
                            oldLists.map { if (it.id == newId) newList else it }
                        } else oldLists + newList
                        recoveryGate.change(
                            loosening = !isCreatingNew && !newSites.containsAll(currentList.sites),
                            actionType = LockPolicyEngine.ACTION_SET_BROWSER_LISTS,
                            targetKey = "browser_lists",
                            label = title,
                            payload = LockPolicyEngine.payload(
                                encodeBlockedLists(newLists),
                                encodeBlockedLists(oldLists)
                            )
                        ) {
                            viewModel.saveOrUpdateList(
                                if (isCreatingNew) null else currentList.id,
                                title,
                                sites
                            )
                        }
                    }
                    showEditDialog = null
                }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showEditDialog = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    RecoveryGateDialog(recoveryGate)
}

private data class BrowserPolicyOption(
    val key: String,
    val titleRes: Int,
    val descriptionRes: Int
)

@Composable
fun BrowserPolicyToggles(
    recoveryGate: RecoveryGate,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val manager = remember { BrowserRestrictionsManager(context) }
    var flags by remember { mutableStateOf(manager.readPolicyFlags()) }
    val pendingItems by LockPolicyEngine.pendingItems.collectAsState()

    LifecycleResumeEffect(Unit) {
        flags = manager.readPolicyFlags()
        onPauseOrDispose { }
    }
    LaunchedEffect(pendingItems) {
        flags = manager.readPolicyFlags()
    }

    val options = listOf(
        BrowserPolicyOption(
            BrowserRestrictionsManager.POLICY_LOCK_EXTENSIONS,
            R.string.browser_policy_lock_extensions,
            R.string.browser_policy_lock_extensions_desc
        ),
        BrowserPolicyOption(
            BrowserRestrictionsManager.POLICY_DISABLE_INCOGNITO,
            R.string.browser_policy_disable_incognito,
            R.string.browser_policy_disable_incognito_desc
        ),
        BrowserPolicyOption(
            BrowserRestrictionsManager.POLICY_FORCE_SAFESEARCH,
            R.string.browser_policy_force_safesearch,
            R.string.browser_policy_force_safesearch_desc
        ),
        BrowserPolicyOption(
            BrowserRestrictionsManager.POLICY_FORCE_YOUTUBE_RESTRICT,
            R.string.browser_policy_force_youtube_restrict,
            R.string.browser_policy_force_youtube_restrict_desc
        ),
        BrowserPolicyOption(
            BrowserRestrictionsManager.POLICY_DISABLE_DOH,
            R.string.browser_policy_disable_doh,
            R.string.browser_policy_disable_doh_desc
        )
    )

    DechainerCard(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) {
            options.forEachIndexed { index, option ->
                if (index > 0) SettingsGroupDivider()
                val enabled = flags[option.key] ?: true
                val toggle: (Boolean) -> Unit = { checked ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    val loosening = enabled && !checked
                    recoveryGate.change(
                        loosening = loosening,
                        actionType = LockPolicyEngine.ACTION_SET_BROWSER_POLICY,
                        targetKey = option.key,
                        label = context.getString(option.titleRes),
                        payload = LockPolicyEngine.payload(checked, enabled)
                    ) {
                        manager.setPolicyEnabled(option.key, checked)
                        flags = manager.readPolicyFlags()
                    }
                }
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { toggle(!enabled) }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(
                                stringResource(option.titleRes),
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Text(
                                stringResource(option.descriptionRes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = enabled,
                            onCheckedChange = { checked -> toggle(checked) }
                        )
                    }
                    PendingUnlockInlineRow(
                        actionType = LockPolicyEngine.ACTION_SET_BROWSER_POLICY,
                        targetKey = option.key
                    )
                }
            }
        }
    }
}

private fun encodeBlockedLists(lists: List<BlockedList>): String {
    val array = org.json.JSONArray()
    lists.forEach { list ->
        array.put(
            org.json.JSONObject().apply {
                put("id", list.id)
                put("title", list.title)
                put("sites", org.json.JSONArray(list.sites))
            }
        )
    }
    return array.toString()
}

@Composable
fun BlockedListAccordion(
    list: BlockedList,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    
    DechainerCard(
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(list.title, style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.sites_count, list.sites.size), style = MaterialTheme.typography.labelSmall)
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = "")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = "")
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null
                )
            }
            
            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                    HorizontalDivider()
                    list.sites.forEach { site ->
                        Text(
                            site,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}
