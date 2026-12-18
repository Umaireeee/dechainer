package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.HourglassBottom
import androidx.compose.material.icons.outlined.Storefront
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.AutoQuarantineManager
import io.github.warleysr.dechainer.screens.common.NoDeviceOwnerPrivileges
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.ui.theme.SettingsGroupDivider
import io.github.warleysr.dechainer.ui.theme.SettingsGroupItem
import io.github.warleysr.dechainer.ui.theme.SettingsItemTitle
import io.github.warleysr.dechainer.ui.theme.SettingsSectionHeader
import io.github.warleysr.dechainer.utils.labelOrPackage
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

@Composable
fun AutoQuarantineScreen(
    deviceOwnerViewModel: DeviceOwnerViewModel = viewModel(),
    navViewModel: NavigationViewModel = viewModel()
) {
    if (!deviceOwnerViewModel.isDeviceOwner()) {
        NoDeviceOwnerPrivileges(navViewModel)
        return
    }

    val context = LocalContext.current
    var enabled by remember { mutableStateOf(AutoQuarantineManager.isEnabled(context)) }
    var suspendOemStores by remember { mutableStateOf(AutoQuarantineManager.isSuspendOemStoresEnabled(context)) }
    var entries by remember { mutableStateOf(AutoQuarantineManager.getQuarantinedEntries(context)) }
    var globalDelayMs by remember { mutableLongStateOf(DelayLockManager.getGlobalDelayMs(context)) }
    var delayEntries by remember {
        mutableStateOf(DelayLockManager.getAllEntries(context).associateBy { it.key })
    }
    var queuedDialogEntry by remember { mutableStateOf<Pair<DelayLockManager.DelayEntry, Boolean>?>(null) }

    fun refreshState() {
        AutoQuarantineManager.sync(context)
        enabled = AutoQuarantineManager.isEnabled(context)
        suspendOemStores = AutoQuarantineManager.isSuspendOemStoresEnabled(context)
        entries = AutoQuarantineManager.getQuarantinedEntries(context)
        globalDelayMs = DelayLockManager.getGlobalDelayMs(context)
        delayEntries = DelayLockManager.getAllEntries(context).associateBy { it.key }
    }

    fun handleToggleResult(result: AutoQuarantineManager.ToggleResult) {
        refreshState()
        when (result) {
            is AutoQuarantineManager.ToggleResult.Applied -> Unit
            is AutoQuarantineManager.ToggleResult.Queued -> {
                queuedDialogEntry = result.entry to false
            }
            is AutoQuarantineManager.ToggleResult.AlreadyPending -> {
                queuedDialogEntry = result.entry to true
            }
        }
    }

    LifecycleResumeEffect(Unit) {
        refreshState()
        onPauseOrDispose { }
    }

    LaunchedEffect(Unit) {
        while (true) {
            refreshState()
            delay(1.seconds)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SettingsSectionHeader(title = stringResource(R.string.auto_quarantine_settings_section))
            DechainerCard(modifier = Modifier.fillMaxWidth()) {
                SettingsGroupItem(
                    icon = Icons.Outlined.VerifiedUser,
                    headline = { SettingsItemTitle(stringResource(R.string.auto_quarantine_enable_title)) },
                    supportingText = stringResource(
                        R.string.auto_quarantine_enable_desc,
                        DelayLockManager.formatDurationDhm(globalDelayMs)
                    ),
                    trailingContent = {
                        Switch(
                            checked = enabled,
                            onCheckedChange = { checked ->
                                handleToggleResult(AutoQuarantineManager.setEnabled(context, checked))
                            }
                        )
                    }
                )
                SettingsGroupDivider()
                SettingsGroupItem(
                    icon = Icons.Outlined.Storefront,
                    headline = { SettingsItemTitle(stringResource(R.string.auto_quarantine_oem_title)) },
                    supportingText = stringResource(R.string.auto_quarantine_oem_desc),
                    trailingContent = {
                        Switch(
                            checked = suspendOemStores,
                            onCheckedChange = { checked ->
                                handleToggleResult(AutoQuarantineManager.setSuspendOemStores(context, checked))
                            }
                        )
                    }
                )
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${stringResource(R.string.auto_quarantine_queue_section)} (${entries.size})",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                TextButton(
                    onClick = {
                        AutoQuarantineManager.syncAndScan(context)
                        refreshState()
                    }
                ) {
                    Text(stringResource(R.string.auto_quarantine_scan_now))
                }
            }

            DechainerCard(modifier = Modifier.fillMaxWidth()) {
                if (entries.isEmpty()) {
                    Text(
                        text = stringResource(R.string.auto_quarantine_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                } else {
                    entries.forEachIndexed { index, entry ->
                        if (index > 0) SettingsGroupDivider()
                        val appLabel = remember(entry.packageName) {
                            context.packageManager.labelOrPackage(entry.packageName)
                        }
                        val delayEntry = delayEntries[DelayLockManager.quarantineKey(entry.packageName)]
                        QuarantineEntryRow(
                            appLabel = appLabel,
                            entry = entry,
                            delayEntry = delayEntry,
                            onRequestEarlyRelease = {
                                handleToggleResult(
                                    AutoQuarantineManager.requestEarlyRelease(context, entry.packageName)
                                )
                            }
                        )
                    }
                }
            }
        }
    }

    queuedDialogEntry?.let { (entry, alreadyPending) ->
        AlertDialog(
            onDismissRequest = { queuedDialogEntry = null },
            title = {
                Text(
                    stringResource(
                        if (alreadyPending) R.string.delay_already_pending_title
                        else R.string.delay_queued_title
                    )
                )
            },
            text = {
                Text(
                    stringResource(
                        if (alreadyPending) R.string.delay_already_pending_text
                        else R.string.delay_queued_text,
                        entry.label,
                        DelayLockManager.formatDurationDhm(entry.countdownRemainingMs)
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = { queuedDialogEntry = null }) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }
}

@Composable
private fun QuarantineEntryRow(
    appLabel: String,
    entry: AutoQuarantineManager.QuarantineEntry,
    delayEntry: DelayLockManager.DelayEntry?,
    onRequestEarlyRelease: () -> Unit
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
                imageVector = Icons.Outlined.HourglassBottom,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = appLabel,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = entry.packageName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = DelayLockManager.formatDurationDhm(entry.remainingMs),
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
            when {
                delayEntry?.status == DelayLockManager.EntryStatus.UNLOCKED -> {
                    Button(onClick = onRequestEarlyRelease) {
                        Text(stringResource(R.string.auto_quarantine_apply_release))
                    }
                }
                delayEntry != null -> {
                    OutlinedButton(onClick = onRequestEarlyRelease) {
                        Text(
                            stringResource(
                                R.string.auto_quarantine_release_queued,
                                DelayLockManager.formatDurationDhm(delayEntry.countdownRemainingMs)
                            )
                        )
                    }
                }
                else -> {
                    TextButton(onClick = onRequestEarlyRelease) {
                        Text(stringResource(R.string.auto_quarantine_release_early))
                    }
                }
            }
        }
    }
}
