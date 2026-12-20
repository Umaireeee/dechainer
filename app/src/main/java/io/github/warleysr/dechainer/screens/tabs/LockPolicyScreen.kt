package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.LockClock
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.LockPolicyEngine.LockMode
import io.github.warleysr.dechainer.screens.common.AUTO_RELOCK_PRESETS
import io.github.warleysr.dechainer.screens.common.DurationPickerDialog
import io.github.warleysr.dechainer.screens.common.GLOBAL_DELAY_PRESETS
import io.github.warleysr.dechainer.screens.common.PendingUnlockInlineRow
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.formatDurationMsShort
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel
import kotlinx.coroutines.delay

private enum class DurationTarget { GLOBAL_DELAY, AUTO_RELOCK }

@Composable
fun LockPolicyScreen(
    navViewModel: NavigationViewModel = viewModel()
) {
    val context = LocalContext.current
    val recoveryGate = rememberRecoveryGate()
    val haptics = LocalHapticFeedback.current

    var lockMode by remember { mutableStateOf(LockPolicyEngine.getLockMode(context)) }
    var globalDelayMs by remember { mutableLongStateOf(LockPolicyEngine.getGlobalDelayMs(context)) }
    var autoRelockEnabled by remember { mutableStateOf(LockPolicyEngine.getAutoRelockEnabled(context)) }
    var autoRelockDurationMs by remember { mutableLongStateOf(LockPolicyEngine.getAutoRelockDurationMs(context)) }
    var pendingMode by remember { mutableStateOf<LockMode?>(null) }
    var durationDialog by remember { mutableStateOf<DurationTarget?>(null) }

    fun refresh() {
        lockMode = LockPolicyEngine.getLockMode(context)
        globalDelayMs = LockPolicyEngine.getGlobalDelayMs(context)
        autoRelockEnabled = LockPolicyEngine.getAutoRelockEnabled(context)
        autoRelockDurationMs = LockPolicyEngine.getAutoRelockDurationMs(context)
    }

    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose { }
    }

    LaunchedEffect(Unit) {
        while (true) {
            refresh()
            delay(1_000L)
        }
    }

    fun requestModeChange(newMode: LockMode) {
        if (newMode == lockMode) return
        val current = lockMode
        // Direct arming is only allowed from UNLOCKED. Every change out of an armed mode
        // (including DELAY_ONLY -> CODE_ONLY / UNLOCKED) must pass through RecoveryGate/delay queue.
        if (LockPolicyEngine.allowsDirectArm(current, newMode)) {
            pendingMode = newMode
            return
        }
        val payload = LockPolicyEngine.payload(newMode.name, current.name)
        val loosening = current.isArmed && (!newMode.isArmed || newMode.strength < current.strength)
        recoveryGate.change(
            loosening = loosening,
            actionType = LockPolicyEngine.ACTION_SET_LOCK_MODE,
            targetKey = "lock_mode",
            label = context.getString(R.string.lock_mode),
            payload = payload
        ) {
            if (newMode == LockMode.UNLOCKED) LockPolicyEngine.disarm(context)
            else LockPolicyEngine.arm(context, newMode)
            refresh()
        }
    }

    fun requestGlobalDelayChange(newMs: Long) {
        val clamped = newMs.coerceIn(
            LockPolicyEngine.MIN_GLOBAL_DELAY_MS,
            LockPolicyEngine.MAX_GLOBAL_DELAY_MS
        )
        val old = globalDelayMs
        if (clamped == old) return
        val payload = LockPolicyEngine.payload(clamped, old)
        recoveryGate.change(
            loosening = clamped < old,
            actionType = LockPolicyEngine.ACTION_SET_GLOBAL_DELAY,
            targetKey = "global_delay",
            label = context.getString(R.string.global_delay),
            payload = payload
        ) {
            LockPolicyEngine.setGlobalDelayMs(context, clamped)
            refresh()
        }
    }

    fun requestAutoRelockToggle(enabled: Boolean) {
        val payload = LockPolicyEngine.payload(enabled, autoRelockEnabled)
        recoveryGate.change(
            loosening = !enabled,
            actionType = LockPolicyEngine.ACTION_SET_AUTO_RELOCK,
            targetKey = "auto_relock",
            label = context.getString(R.string.auto_relock),
            payload = payload
        ) {
            LockPolicyEngine.setAutoRelockEnabled(context, enabled)
            refresh()
        }
    }

    fun requestAutoRelockDuration(newMs: Long) {
        val clamped = newMs.coerceIn(
            LockPolicyEngine.MIN_AUTO_RELOCK_MS,
            LockPolicyEngine.MAX_AUTO_RELOCK_MS
        )
        val old = autoRelockDurationMs
        if (clamped == old) return
        val payload = LockPolicyEngine.payload(clamped, old)
        recoveryGate.change(
            loosening = clamped > old,
            actionType = LockPolicyEngine.ACTION_SET_AUTO_RELOCK_DURATION,
            targetKey = "auto_relock_duration",
            label = context.getString(R.string.auto_relock_duration),
            payload = payload
        ) {
            LockPolicyEngine.setAutoRelockDurationMs(context, clamped)
            refresh()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = stringResource(R.string.lock_mode),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(4.dp))
                LockMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                requestModeChange(mode)
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = lockMode == mode,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                requestModeChange(mode)
                            }
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(modeLabel(mode), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = modeDescription(mode),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                PendingUnlockInlineRow(
                    actionType = LockPolicyEngine.ACTION_SET_LOCK_MODE,
                    targetKey = "lock_mode"
                )
            }
        }

        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                SettingsRow(
                    title = stringResource(R.string.global_delay),
                    subtitle = formatDurationMsShort(globalDelayMs),
                    onClick = { durationDialog = DurationTarget.GLOBAL_DELAY }
                )
                PendingUnlockInlineRow(
                    actionType = LockPolicyEngine.ACTION_SET_GLOBAL_DELAY,
                    targetKey = "global_delay"
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.auto_relock), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            stringResource(R.string.auto_relock_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = autoRelockEnabled,
                        onCheckedChange = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            requestAutoRelockToggle(it)
                        }
                    )
                }
                PendingUnlockInlineRow(
                    actionType = LockPolicyEngine.ACTION_SET_AUTO_RELOCK,
                    targetKey = "auto_relock"
                )
                if (autoRelockEnabled) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                    SettingsRow(
                        title = stringResource(R.string.auto_relock_duration),
                        subtitle = formatDurationMsShort(autoRelockDurationMs),
                        onClick = { durationDialog = DurationTarget.AUTO_RELOCK }
                    )
                    PendingUnlockInlineRow(
                        actionType = LockPolicyEngine.ACTION_SET_AUTO_RELOCK_DURATION,
                        targetKey = "auto_relock_duration"
                    )
                }
            }
        }

        PendingQueueCard()

        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        navViewModel.navigateTo("impulse_lock")
                    }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Outlined.LockClock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.impulse_lock),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = stringResource(R.string.impulse_lock_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            }
        }

        Button(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                if (lockMode.isArmed) {
                    requestModeChange(LockMode.UNLOCKED)
                } else {
                    pendingMode = LockMode.DELAY_ONLY
                }
            },
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text(
                text = stringResource(
                    if (lockMode.isArmed) R.string.disarm_lock_button else R.string.lock_arm_confirm_button
                ),
                style = MaterialTheme.typography.titleMedium
            )
        }
    }

    pendingMode?.let { targetMode ->
        ArmLockDialog(
            targetMode = targetMode,
            onDismiss = { pendingMode = null },
            onConfirm = {
                pendingMode = null
                val currentMode = LockPolicyEngine.getLockMode(context)
                if (targetMode.isArmed && LockPolicyEngine.allowsDirectArm(currentMode, targetMode)) {
                    LockPolicyEngine.arm(context, targetMode)
                }
                refresh()
            }
        )
    }

    durationDialog?.let { target ->
        val isGlobal = target == DurationTarget.GLOBAL_DELAY
        DurationPickerDialog(
            title = stringResource(
                if (isGlobal) R.string.global_delay else R.string.auto_relock_duration
            ),
            initialMs = if (isGlobal) globalDelayMs else autoRelockDurationMs,
            minMs = if (isGlobal) LockPolicyEngine.MIN_GLOBAL_DELAY_MS else LockPolicyEngine.MIN_AUTO_RELOCK_MS,
            maxMs = if (isGlobal) LockPolicyEngine.MAX_GLOBAL_DELAY_MS else LockPolicyEngine.MAX_AUTO_RELOCK_MS,
            presets = if (isGlobal) GLOBAL_DELAY_PRESETS else AUTO_RELOCK_PRESETS,
            onDismiss = { durationDialog = null },
            onConfirm = { ms ->
                durationDialog = null
                if (isGlobal) requestGlobalDelayChange(ms) else requestAutoRelockDuration(ms)
            }
        )
    }

    RecoveryGateDialog(recoveryGate)
}

@Composable
private fun SettingsRow(title: String, subtitle: String, onClick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val click = {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onClick()
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = click)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        OutlinedButton(onClick = click, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
            Text(stringResource(R.string.change))
        }
    }
}

@Composable
private fun modeLabel(mode: LockMode): String = stringResource(
    when (mode) {
        LockMode.UNLOCKED -> R.string.lock_mode_unlocked
        LockMode.DELAY_ONLY -> R.string.lock_mode_delay_only
        LockMode.CODE_ONLY -> R.string.lock_mode_code_only
    }
)

@Composable
private fun modeDescription(mode: LockMode): String = stringResource(
    when (mode) {
        LockMode.UNLOCKED -> R.string.lock_mode_unlocked_desc
        LockMode.DELAY_ONLY -> R.string.lock_mode_delay_only_desc
        LockMode.CODE_ONLY -> R.string.lock_mode_code_only_desc
    }
)
