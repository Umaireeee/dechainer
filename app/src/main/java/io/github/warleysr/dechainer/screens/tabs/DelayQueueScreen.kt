package io.github.warleysr.dechainer.screens.tabs

import android.app.Activity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.outlined.LockClock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.PermanentRestrictionsManager
import io.github.warleysr.dechainer.screens.common.PendingChange
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.ui.theme.LocalDechainerThemeStyle
import io.github.warleysr.dechainer.ui.theme.SettingsGroupDivider
import io.github.warleysr.dechainer.ui.theme.SettingsSectionHeader
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

@Composable
fun DelayQueueScreen(
    deviceOwnerViewModel: DeviceOwnerViewModel = viewModel()
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var globalDelayMs by remember { mutableLongStateOf(DelayLockManager.getGlobalDelayMs(context)) }
    val initialDhm = remember(globalDelayMs) { DelayLockManager.toDaysHoursMinutes(globalDelayMs) }
    var draftDays by remember { mutableIntStateOf(initialDhm.first) }
    var draftHours by remember { mutableIntStateOf(initialDhm.second) }
    var draftMinutes by remember { mutableIntStateOf(initialDhm.third) }

    var entries by remember { mutableStateOf(DelayLockManager.getAllEntries(context)) }
    var showStartNuclearDialog by remember { mutableStateOf(false) }
    var showFinishNuclearDialog by remember { mutableStateOf(false) }
    var confirmNuclearChecked by remember { mutableStateOf(false) }

    val delayIncreasedMsg = stringResource(R.string.delay_queue_global_increased)
    val delayDecreaseQueuedMsg = stringResource(R.string.delay_queue_global_decrease_queued)
    val delayDecreaseAppliedMsg = stringResource(R.string.delay_queue_global_decrease_applied)
    val undoLabel = stringResource(R.string.undo)

    fun refreshState(syncDraftToGlobal: Boolean = false) {
        val currentGlobal = DelayLockManager.getGlobalDelayMs(context)
        globalDelayMs = currentGlobal
        entries = DelayLockManager.getAllEntries(context)
        if (syncDraftToGlobal) {
            val (d, h, m) = DelayLockManager.toDaysHoursMinutes(currentGlobal)
            draftDays = d
            draftHours = h
            draftMinutes = m
        }
    }

    LifecycleResumeEffect(Unit) {
        refreshState()
        onPauseOrDispose {}
    }

    LaunchedEffect(Unit) {
        while (true) {
            refreshState()
            delay(1.seconds)
        }
    }

    val draftMs = DelayLockManager.fromDaysHoursMinutes(draftDays, draftHours, draftMinutes)
    val unlockedEntries = entries.filter { it.status == DelayLockManager.EntryStatus.UNLOCKED }
    val pendingEntries = entries.filter { it.status == DelayLockManager.EntryStatus.PENDING }
    val pendingDecreaseEntry = entries.firstOrNull { it.key == DelayLockManager.KEY_GLOBAL_DELAY_DECREASE }
    val selfUpdateEntry = entries.firstOrNull { it.key == DelayLockManager.KEY_SELF_UPDATE }
    val nuclearEntry = entries.firstOrNull { it.key == DelayLockManager.KEY_NUCLEAR_REMOVAL }
    val isDeviceOwner = deviceOwnerViewModel.isDeviceOwner()

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Global Delay DD:HH:MM Configurator
            item {
                SettingsSectionHeader(title = stringResource(R.string.delay_queue_global_section))
                DechainerCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Schedule,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(
                                        R.string.delay_queue_current_delay,
                                        DelayLockManager.formatDurationDhm(globalDelayMs)
                                    ),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = stringResource(R.string.delay_queue_global_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            DhmStepper(
                                label = stringResource(R.string.delay_unit_days),
                                value = draftDays,
                                onDecrement = {
                                    val nextDays = (draftDays - 1).coerceAtLeast(0)
                                    if (nextDays == 0 && draftHours == 0 && draftMinutes == 0) {
                                        draftDays = 0
                                        draftMinutes = 1
                                    } else {
                                        draftDays = nextDays
                                    }
                                },
                                onIncrement = { draftDays = (draftDays + 1).coerceAtMost(365) },
                                modifier = Modifier.weight(1f)
                            )
                            DhmStepper(
                                label = stringResource(R.string.delay_unit_hours),
                                value = draftHours,
                                onDecrement = {
                                    val nextHours = if (draftHours == 0) 23 else draftHours - 1
                                    if (draftDays == 0 && nextHours == 0 && draftMinutes == 0) {
                                        draftHours = 0
                                        draftMinutes = 1
                                    } else {
                                        draftHours = nextHours
                                    }
                                },
                                onIncrement = { draftHours = (draftHours + 1) % 24 },
                                modifier = Modifier.weight(1f)
                            )
                            DhmStepper(
                                label = stringResource(R.string.delay_unit_minutes),
                                value = draftMinutes,
                                onDecrement = {
                                    val nextMin = if (draftMinutes == 0) 59 else draftMinutes - 1
                                    if (draftDays == 0 && draftHours == 0 && nextMin == 0) {
                                        draftMinutes = 1
                                    } else {
                                        draftMinutes = nextMin
                                    }
                                },
                                onIncrement = {
                                    val nextMin = (draftMinutes + 1) % 60
                                    draftMinutes = if (draftDays == 0 && draftHours == 0 && nextMin == 0) 1 else nextMin
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }

                        if (pendingDecreaseEntry != null) {
                            val targetMs = pendingDecreaseEntry.payload?.toLongOrNull()
                            val targetStr = targetMs?.let { DelayLockManager.formatDurationDhm(it) } ?: ""
                            if (pendingDecreaseEntry.status == DelayLockManager.EntryStatus.UNLOCKED) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = stringResource(
                                                R.string.delay_queue_decrease_ready,
                                                targetStr,
                                                DelayLockManager.formatCountdownShort(pendingDecreaseEntry.windowRemainingMs)
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Button(
                                            onClick = {
                                                if (DelayLockManager.applyPendingGlobalDelayDecrease(context)) {
                                                    refreshState(syncDraftToGlobal = true)
                                                    scope.launch { snackbarHostState.showSnackbar(delayDecreaseAppliedMsg) }
                                                }
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(stringResource(R.string.delay_queue_apply_decrease))
                                        }
                                    }
                                }
                            } else {
                                Text(
                                    text = stringResource(
                                        R.string.delay_queue_decrease_pending,
                                        targetStr,
                                        DelayLockManager.formatDurationDhm(pendingDecreaseEntry.countdownRemainingMs)
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                            }
                        }

                        Button(
                            onClick = {
                                if (draftMs > globalDelayMs) {
                                    val targetMs = draftMs
                                    PendingChange.schedule(
                                        messageForSeconds = { seconds ->
                                            context.resources.getQuantityString(
                                                R.plurals.restriction_pending,
                                                seconds,
                                                seconds
                                            )
                                        },
                                        undoLabel = undoLabel,
                                        onUndo = { refreshState(syncDraftToGlobal = true) },
                                        action = {
                                            DelayLockManager.requestGlobalDelayChange(context, targetMs)
                                            refreshState(syncDraftToGlobal = true)
                                            scope.launch { snackbarHostState.showSnackbar(delayIncreasedMsg) }
                                        }
                                    )
                                } else {
                                    val result = DelayLockManager.requestGlobalDelayChange(
                                        context,
                                        draftMs,
                                        label = context.getString(R.string.delay_label_global_decrease)
                                    )
                                    refreshState(
                                        syncDraftToGlobal = result is DelayLockManager.GlobalDelayChangeResult.AppliedImmediately
                                    )
                                    if (result is DelayLockManager.GlobalDelayChangeResult.QueuedDecrease) {
                                        scope.launch { snackbarHostState.showSnackbar(delayDecreaseQueuedMsg) }
                                    } else if (result is DelayLockManager.GlobalDelayChangeResult.AppliedImmediately) {
                                        scope.launch { snackbarHostState.showSnackbar(delayDecreaseAppliedMsg) }
                                    }
                                }
                            },
                            enabled = draftMs != globalDelayMs,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = when {
                                    draftMs > globalDelayMs -> stringResource(R.string.delay_queue_increase_now)
                                    draftMs < globalDelayMs -> stringResource(R.string.delay_queue_queue_decrease)
                                    else -> stringResource(R.string.delay_queue_unchanged)
                                }
                            )
                        }
                    }
                }
            }

            // 2. Open 15-Minute Edit Windows
            if (unlockedEntries.isNotEmpty()) {
                item {
                    SettingsSectionHeader(title = stringResource(R.string.delay_queue_unlocked_section))
                    DechainerCard(modifier = Modifier.fillMaxWidth()) {
                        unlockedEntries.forEachIndexed { index, entry ->
                            if (index > 0) SettingsGroupDivider()
                            UnlockedEntryRow(
                                entry = entry,
                                onLockNow = {
                                    DelayLockManager.cancel(context, entry.key)
                                    refreshState()
                                }
                            )
                        }
                    }
                }
            }

            // 3. Pending Unlock Countdowns
            item {
                SettingsSectionHeader(title = stringResource(R.string.delay_queue_pending_section))
                DechainerCard(modifier = Modifier.fillMaxWidth()) {
                    if (pendingEntries.isEmpty()) {
                        Text(
                            text = stringResource(R.string.delay_queue_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    } else {
                        pendingEntries.forEachIndexed { index, entry ->
                            if (index > 0) SettingsGroupDivider()
                            PendingEntryRow(
                                entry = entry,
                                onCancel = {
                                    DelayLockManager.cancel(context, entry.key)
                                    refreshState()
                                }
                            )
                        }
                    }
                }
            }

            // 4. Self-Update Exploit Lock Gate
            item {
                SettingsSectionHeader(title = stringResource(R.string.delay_queue_self_update_section))
                DechainerCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Outlined.SystemUpdate,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.delay_queue_self_update_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = stringResource(
                                        R.string.delay_queue_self_update_desc,
                                        DelayLockManager.formatDurationDhm(DelayLockManager.selfUpdateDurationMs(context))
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        when {
                            selfUpdateEntry == null -> {
                                OutlinedButton(
                                    onClick = {
                                        DelayLockManager.startSelfUpdateUnlock(
                                            context,
                                            label = context.getString(R.string.delay_queue_self_update_title)
                                        )
                                        refreshState()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(stringResource(R.string.delay_queue_self_update_request))
                                }
                            }
                            selfUpdateEntry.status == DelayLockManager.EntryStatus.UNLOCKED -> {
                                Text(
                                    text = stringResource(
                                        R.string.delay_queue_self_update_unlocked,
                                        DelayLockManager.formatCountdownShort(selfUpdateEntry.windowRemainingMs)
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            else -> {
                                Text(
                                    text = stringResource(
                                        R.string.delay_queue_self_update_pending,
                                        DelayLockManager.formatDurationDhm(selfUpdateEntry.countdownRemainingMs)
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                            }
                        }
                    }
                }
            }

            // 5. Nuclear Removal Emergency Timer
            item {
                SettingsSectionHeader(title = stringResource(R.string.nuclear_removal_title))
                val style = LocalDechainerThemeStyle.current
                DechainerCard(
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(
                        alpha = if (style.isLiquidGlass) 0.72f else 0.9f
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Outlined.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.nuclear_removal_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                Text(
                                    text = stringResource(
                                        R.string.nuclear_removal_desc,
                                        DelayLockManager.formatDurationDhm(DelayLockManager.nuclearRemovalDurationMs(context))
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.9f)
                                )
                            }
                        }

                        when {
                            nuclearEntry == null -> {
                                Button(
                                    onClick = { showStartNuclearDialog = true },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(stringResource(R.string.nuclear_removal_start))
                                }
                            }
                            nuclearEntry.status == DelayLockManager.EntryStatus.PENDING -> {
                                Text(
                                    text = stringResource(
                                        R.string.nuclear_removal_pending_status,
                                        DelayLockManager.formatDurationDhm(nuclearEntry.countdownRemainingMs)
                                    ),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                OutlinedButton(
                                    onClick = {
                                        DelayLockManager.cancelNuclearRemoval(context)
                                        refreshState()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = stringResource(R.string.cancel),
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                            else -> {
                                Text(
                                    text = stringResource(
                                        R.string.nuclear_removal_unlocked_status,
                                        DelayLockManager.formatCountdownShort(nuclearEntry.windowRemainingMs)
                                    ),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                if (isDeviceOwner) {
                                    Button(
                                        onClick = {
                                            confirmNuclearChecked = false
                                            showFinishNuclearDialog = true
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = MaterialTheme.colorScheme.error,
                                            contentColor = MaterialTheme.colorScheme.onError
                                        ),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(stringResource(R.string.nuclear_removal_execute))
                                    }
                                }
                                OutlinedButton(
                                    onClick = {
                                        DelayLockManager.cancelNuclearRemoval(context)
                                        refreshState()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = stringResource(R.string.cancel),
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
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

    if (showStartNuclearDialog) {
        AlertDialog(
            onDismissRequest = { showStartNuclearDialog = false },
            title = { Text(stringResource(R.string.nuclear_removal_start_dialog_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.nuclear_removal_start_dialog_text,
                        DelayLockManager.formatDurationDhm(DelayLockManager.nuclearRemovalDurationMs(context))
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        DelayLockManager.startNuclearRemoval(
                            context,
                            label = context.getString(R.string.nuclear_removal_title)
                        )
                        refreshState()
                        showStartNuclearDialog = false
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showStartNuclearDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    if (showFinishNuclearDialog) {
        AlertDialog(
            onDismissRequest = {
                showFinishNuclearDialog = false
                confirmNuclearChecked = false
            },
            title = { Text(stringResource(R.string.nuclear_removal_finish_dialog_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.nuclear_removal_finish_dialog_text))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { confirmNuclearChecked = !confirmNuclearChecked }
                            .padding(top = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = confirmNuclearChecked,
                            onCheckedChange = { confirmNuclearChecked = it }
                        )
                        Text(
                            text = stringResource(R.string.forced_removal_confirm_checkbox),
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = confirmNuclearChecked,
                    onClick = {
                        if (!DelayLockManager.isNuclearRemovalUnlocked(context)) {
                            showFinishNuclearDialog = false
                            confirmNuclearChecked = false
                            refreshState()
                            return@TextButton
                        }
                        PermanentRestrictionsManager.clearAll(context)
                        DelayLockManager.cancelAll(context)
                        deviceOwnerViewModel.removeDeviceOwner()
                        showFinishNuclearDialog = false
                        confirmNuclearChecked = false
                        (context as? Activity)?.recreate()
                    }
                ) {
                    Text(stringResource(R.string.confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showFinishNuclearDialog = false
                        confirmNuclearChecked = false
                    }
                ) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun DhmStepper(
    label: String,
    value: Int,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDecrement, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.Remove, contentDescription = null, modifier = Modifier.size(16.dp))
                }
                Text(
                    text = "%02d".format(value),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                IconButton(onClick = onIncrement, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun UnlockedEntryRow(
    entry: DelayLockManager.DelayEntry,
    onLockNow: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Outlined.LockOpen,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.label,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = entry.key,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(
                    R.string.delay_queue_window_remaining,
                    DelayLockManager.formatCountdownShort(entry.windowRemainingMs)
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        OutlinedButton(onClick = onLockNow) {
            Text(stringResource(R.string.delay_queue_lock_now))
        }
    }
}

@Composable
private fun PendingEntryRow(
    entry: DelayLockManager.DelayEntry,
    onCancel: () -> Unit
) {
    val fraction = (entry.accumulatedMs.toFloat() / entry.targetDurationMs.toFloat()).coerceIn(0f, 1f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Outlined.LockClock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.label,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = entry.key,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = DelayLockManager.formatDurationDhm(entry.countdownRemainingMs),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.tertiary
            )
        }
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape)
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.cancel))
            }
        }
    }
}
