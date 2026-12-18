package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.PermanentRestrictionsManager
import io.github.warleysr.dechainer.data.SystemRestrictions
import io.github.warleysr.dechainer.screens.common.NoDeviceOwnerPrivileges
import io.github.warleysr.dechainer.screens.common.PendingChange
import io.github.warleysr.dechainer.screens.common.PermanentBadge
import io.github.warleysr.dechainer.screens.common.RecoveryGate
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel
import io.github.warleysr.dechainer.viewmodels.RestrictionsViewModel
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

@Composable
fun RestrictionsTab(
    deviceOwnerViewModel: DeviceOwnerViewModel = viewModel(),
    restrictionsViewModel: RestrictionsViewModel = viewModel(),
    navViewModel: NavigationViewModel = viewModel()
) {
    val context = LocalContext.current
    val recoveryGate = rememberRecoveryGate()
    var delayEntries by remember {
        mutableStateOf(DelayLockManager.getAllEntries(context).associateBy { it.key })
    }
    var queuedResults by remember { mutableStateOf<List<DelayLockManager.QueueResult>>(emptyList()) }

    LaunchedEffect(Unit) {
        while (true) {
            delayEntries = DelayLockManager.getAllEntries(context).associateBy { it.key }
            delay(1.seconds)
        }
    }

    if (!deviceOwnerViewModel.isDeviceOwner()) {
        NoDeviceOwnerPrivileges(navViewModel)
    } else {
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
                RestrictionAccordion(
                    title = stringResource(R.string.os_armor_title),
                    keys = restrictionsViewModel.recommendedKeys,
                    viewModel = restrictionsViewModel,
                    recoveryGate = recoveryGate,
                    delayEntries = delayEntries,
                    defaultExpanded = true
                )

                Spacer(modifier = Modifier.height(16.dp))

                RestrictionAccordion(
                    title = stringResource(R.string.other_restrictions),
                    keys = restrictionsViewModel.otherKeys,
                    viewModel = restrictionsViewModel,
                    recoveryGate = recoveryGate,
                    delayEntries = delayEntries,
                    defaultExpanded = false,
                    showSearch = true
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = {
                    val enables = restrictionsViewModel.pendingEnables()
                    val disables = restrictionsViewModel.pendingDisables()
                    if (disables.isNotEmpty()) {
                        val results = restrictionsViewModel.applyDisables(context, disables)
                        delayEntries = DelayLockManager.getAllEntries(context).associateBy { it.key }
                        if (results.isNotEmpty()) {
                            queuedResults = results
                        }
                    }
                    if (enables.isNotEmpty()) {
                        PendingChange.schedule(
                            messageForSeconds = { seconds ->
                                context.resources.getQuantityString(R.plurals.restriction_pending, seconds, seconds)
                            },
                            undoLabel = context.getString(R.string.undo),
                            onUndo = { restrictionsViewModel.rollbackEnableDrafts(enables) },
                            action = { restrictionsViewModel.applyEnables(enables) }
                        )
                    }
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
    }

    if (queuedResults.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { queuedResults = emptyList() },
            title = { Text(stringResource(R.string.os_armor_queued_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.os_armor_queued_dialog_intro))
                    queuedResults.forEach { result ->
                        val entry = when (result) {
                            is DelayLockManager.QueueResult.Queued -> result.entry
                            is DelayLockManager.QueueResult.AlreadyPending -> result.entry
                            is DelayLockManager.QueueResult.AlreadyUnlocked -> result.entry
                        }
                        Text(
                            text = "• ${entry.label} (${DelayLockManager.formatDurationDhm(entry.countdownRemainingMs)})",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { queuedResults = emptyList() }) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }

    RecoveryGateDialog(recoveryGate)
}

@Composable
private fun RestrictionAccordion(
    title: String,
    keys: List<String>,
    viewModel: RestrictionsViewModel,
    recoveryGate: RecoveryGate,
    delayEntries: Map<String, DelayLockManager.DelayEntry>,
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
                        val delayEntry = delayEntries[DelayLockManager.sysRestrictionKey(key)]
                        RestrictionItem(
                            label = labelMap[key]?.let { stringResource(it) } ?: key,
                            value = key,
                            checked = viewModel.draftRestrictions[key] == true,
                            isApplied = viewModel.appliedRestrictions[key] == true,
                            isPermanent = isPermanent,
                            delayEntry = delayEntry,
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
    delayEntry: DelayLockManager.DelayEntry? = null,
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
        } else if (delayEntry != null) {
            val isUnlocked = delayEntry.status == DelayLockManager.EntryStatus.UNLOCKED
            Surface(
                color = if (isUnlocked) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.tertiaryContainer,
                shape = MaterialTheme.shapes.extraSmall,
                modifier = Modifier.padding(start = 8.dp)
            ) {
                Text(
                    text = if (isUnlocked) {
                        stringResource(R.string.os_armor_badge_unlocked)
                    } else {
                        stringResource(R.string.os_armor_badge_queued)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    color = if (isUnlocked) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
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
