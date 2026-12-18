package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.PermanentRestrictionsManager
import io.github.warleysr.dechainer.screens.common.AppPickerDialog
import io.github.warleysr.dechainer.screens.common.PermanentRestrictionBanner
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.durationText
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.viewmodels.ImpulseLockViewModel

@Composable
fun ImpulseLockScreen(viewModel: ImpulseLockViewModel = viewModel()) {
    var showAppSelectionDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val isPermanent = remember {
        PermanentRestrictionsManager.isPermanent(context, PermanentRestrictionsManager.KEY_IMPULSE_LOCK)
    }
    val recoveryGate = rememberRecoveryGate(PermanentRestrictionsManager.KEY_IMPULSE_LOCK)

    val canEdit = !isPermanent
    val accessibilityActive = DechainerAccessibilityService.isRunning

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        if (isPermanent) {
            item {
                PermanentRestrictionBanner()
            }
        }
        item {
            Text(
                stringResource(R.string.impulse_lock_explanation),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(16.dp)
            )
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        }

        // --- What the panic button does ---
        item {
            SectionHeader(
                title = stringResource(R.string.impulse_action_section),
                description = stringResource(R.string.impulse_action_desc)
            )
            SecurityManager.ImpulseAction.entries.forEach { action ->
                OptionRow(
                    selected = viewModel.action == action,
                    enabled = canEdit,
                    title = when (action) {
                        SecurityManager.ImpulseAction.TIMER_ONLY ->
                            stringResource(R.string.impulse_action_timer_only)
                        SecurityManager.ImpulseAction.TIMER_AND_SUSPEND ->
                            stringResource(R.string.impulse_action_suspend_apps)
                    },
                    supporting = when (action) {
                        SecurityManager.ImpulseAction.TIMER_ONLY ->
                            stringResource(R.string.impulse_action_timer_only_desc)
                        SecurityManager.ImpulseAction.TIMER_AND_SUSPEND ->
                            stringResource(R.string.impulse_action_suspend_apps_desc)
                    },
                    onClick = {
                        if (action != viewModel.action) {
                            val loosening = viewModel.action == SecurityManager.ImpulseAction.TIMER_AND_SUSPEND &&
                                action == SecurityManager.ImpulseAction.TIMER_ONLY
                            recoveryGate.change(loosening = loosening) { viewModel.updateAction(action) }
                        }
                    }
                )
            }
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }

        // --- How long the block lasts ---
        item {
            SectionHeader(
                title = stringResource(R.string.impulse_duration_section),
                description = stringResource(R.string.impulse_duration_desc)
            )
            var draftDuration by remember(viewModel.durationMinutes) {
                mutableFloatStateOf(viewModel.durationMinutes.toFloat())
            }
            Text(
                formatDuration(draftDuration.toInt()),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
            Slider(
                value = draftDuration,
                enabled = canEdit,
                onValueChange = { draftDuration = it },
                onValueChangeFinished = {
                    val target = draftDuration.toInt().coerceIn(
                        SecurityManager.IMPULSE_MIN_DURATION_MINUTES,
                        SecurityManager.IMPULSE_MAX_DURATION_MINUTES
                    )
                    if (target != viewModel.durationMinutes) {
                        recoveryGate.change(
                            loosening = target < viewModel.durationMinutes,
                            onCancel = { draftDuration = viewModel.durationMinutes.toFloat() }
                        ) {
                            viewModel.updateDurationMinutes(target)
                        }
                    }
                },
                valueRange = SecurityManager.IMPULSE_MIN_DURATION_MINUTES.toFloat()..
                    SecurityManager.IMPULSE_MAX_DURATION_MINUTES.toFloat(),
                // 15-minute increments between the two bounds.
                steps = ((SecurityManager.IMPULSE_MAX_DURATION_MINUTES -
                    SecurityManager.IMPULSE_MIN_DURATION_MINUTES) / 15) - 1,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    formatDuration(SecurityManager.IMPULSE_MIN_DURATION_MINUTES),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    formatDuration(SecurityManager.IMPULSE_MAX_DURATION_MINUTES),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        // --- Apps to suspend, only relevant for the second action ---
        if (viewModel.action == SecurityManager.ImpulseAction.TIMER_AND_SUSPEND) {
            item {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                ListItem(
                    headlineContent = { Text(stringResource(R.string.impulse_apps_section)) },
                    supportingContent = {
                        val count = viewModel.suspendedApps.size
                        Text(
                            if (count == 0) stringResource(R.string.no_apps)
                            else stringResource(R.string.visual_blocking_apps_selected, count)
                        )
                    },
                    leadingContent = { Icon(Icons.Outlined.Apps, null) },
                    trailingContent = {
                        Button(
                            enabled = canEdit,
                            onClick = { showAppSelectionDialog = true }
                        ) {
                            Text(stringResource(R.string.select_apps))
                        }
                    }
                )
                if (!accessibilityActive) {
                    Text(
                        stringResource(R.string.impulse_apps_requires_accessibility),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                }
            }
        }

        item { Spacer(Modifier.height(24.dp)) }
    }

    if (showAppSelectionDialog) {
        AppPickerDialog(
            apps = viewModel.apps,
            isLoading = viewModel.isLoadingApps,
            isSelected = { viewModel.suspendedApps.contains(it) },
            onToggle = {
                val removing = viewModel.suspendedApps.contains(it)
                recoveryGate.change(loosening = removing) { viewModel.toggleAppSelection(it) }
            },
            onDismiss = { showAppSelectionDialog = false }
        )
    }

    RecoveryGateDialog(recoveryGate)
}

@Composable
private fun SectionHeader(title: String, description: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    )
    Text(
        description,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 16.dp)
    )
}

@Composable
private fun OptionRow(
    selected: Boolean,
    enabled: Boolean,
    title: String,
    onClick: () -> Unit,
    supporting: String? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, enabled = enabled, onClick = onClick)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(title, fontWeight = FontWeight.Bold)
            if (supporting != null) {
                Text(supporting, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun formatDuration(minutes: Int): String = durationText(minutes.toLong())
