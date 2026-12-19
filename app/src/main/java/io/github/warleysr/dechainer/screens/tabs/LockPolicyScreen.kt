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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.LockPolicyEngine.LockMode
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.utils.westernDigits
import kotlinx.coroutines.delay

private enum class DurationTarget { GLOBAL_DELAY, AUTO_RELOCK }

@Composable
fun LockPolicyScreen() {
    val context = LocalContext.current
    val recoveryGate = rememberRecoveryGate()

    var lockMode by remember { mutableStateOf(LockPolicyEngine.getLockMode(context)) }
    var globalDelayMs by remember { mutableLongStateOf(LockPolicyEngine.getGlobalDelayMs(context)) }
    var autoRelockEnabled by remember { mutableStateOf(LockPolicyEngine.getAutoRelockEnabled(context)) }
    var autoRelockDurationMs by remember { mutableLongStateOf(LockPolicyEngine.getAutoRelockDurationMs(context)) }
    var autoQuarantineEnabled by remember { mutableStateOf(LockPolicyEngine.isAutoQuarantineEnabled(context)) }
    var pendingItems by remember { mutableStateOf(LockPolicyEngine.getPendingItems(context)) }
    var tick by remember { mutableLongStateOf(0L) }

    var pendingMode by remember { mutableStateOf<LockMode?>(null) }
    var durationDialog by remember { mutableStateOf<DurationTarget?>(null) }

    val hasRecoveryCode = remember { SecurityManager.getRecoveryCode(context) != null }

    fun refresh() {
        lockMode = LockPolicyEngine.getLockMode(context)
        globalDelayMs = LockPolicyEngine.getGlobalDelayMs(context)
        autoRelockEnabled = LockPolicyEngine.getAutoRelockEnabled(context)
        autoRelockDurationMs = LockPolicyEngine.getAutoRelockDurationMs(context)
        autoQuarantineEnabled = LockPolicyEngine.isAutoQuarantineEnabled(context)
        pendingItems = LockPolicyEngine.getPendingItems(context)
    }

    LaunchedEffect(Unit) {
        while (true) {
            refresh()
            tick++
            delay(1000L)
        }
    }

    fun requestModeChange(newMode: LockMode) {
        if (newMode == lockMode) return
        val current = lockMode
        if (current == LockMode.UNLOCKED && newMode.isArmed) {
            if ((newMode == LockMode.CODE_ONLY || newMode == LockMode.DELAY_AND_CODE) && !hasRecoveryCode) {
                return
            }
            pendingMode = newMode
            return
        }
        val label = context.getString(R.string.lock_mode)
        val payload = LockPolicyEngine.payload(newMode.name, current.name)
        val loosening = current.isArmed && (!newMode.isArmed || newMode.strength < current.strength)
        val action = {
            if (newMode == LockMode.UNLOCKED) LockPolicyEngine.disarm(context)
            else LockPolicyEngine.arm(context, newMode)
            refresh()
        }
        recoveryGate.change(
            loosening = loosening,
            actionType = LockPolicyEngine.ACTION_SET_LOCK_MODE,
            targetKey = "lock_mode",
            label = label,
            payload = payload,
            action = action
        )
    }

    fun requestGlobalDelayChange(newMs: Long) {
        val clamped = newMs.coerceIn(
            LockPolicyEngine.MIN_GLOBAL_DELAY_MS,
            LockPolicyEngine.MAX_GLOBAL_DELAY_MS
        )
        val old = globalDelayMs
        if (clamped == old) return
        val payload = LockPolicyEngine.payload(clamped, old)
        val label = context.getString(R.string.global_delay)
        recoveryGate.change(
            loosening = clamped < old,
            actionType = LockPolicyEngine.ACTION_SET_GLOBAL_DELAY,
            targetKey = "global_delay",
            label = label,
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

    fun requestAutoQuarantineToggle(enabled: Boolean) {
        val payload = LockPolicyEngine.payload(enabled, autoQuarantineEnabled)
        recoveryGate.change(
            loosening = !enabled,
            actionType = LockPolicyEngine.ACTION_SET_AUTO_QUARANTINE,
            targetKey = "auto_quarantine",
            label = context.getString(R.string.auto_quarantine_new_apps),
            payload = payload
        ) {
            LockPolicyEngine.setAutoQuarantineEnabled(context, enabled)
            refresh()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = stringResource(R.string.lock_policy),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.current_mode, modeLabel(lockMode)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                if (!hasRecoveryCode && lockMode != LockMode.CODE_ONLY && lockMode != LockMode.DELAY_AND_CODE) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.lock_recovery_code_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = stringResource(R.string.lock_mode),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(4.dp))
                LockMode.entries.forEach { mode ->
                    val modeRequiresCode = mode == LockMode.CODE_ONLY || mode == LockMode.DELAY_AND_CODE
                    val enabled = !modeRequiresCode || hasRecoveryCode || lockMode == mode
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = enabled) { requestModeChange(mode) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = lockMode == mode,
                            onClick = { requestModeChange(mode) },
                            enabled = enabled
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
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                SettingsRow(
                    title = stringResource(R.string.global_delay),
                    subtitle = formatDurationMs(globalDelayMs),
                    onClick = { durationDialog = DurationTarget.GLOBAL_DELAY }
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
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
                        onCheckedChange = { requestAutoRelockToggle(it) }
                    )
                }
                if (autoRelockEnabled) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                    SettingsRow(
                        title = stringResource(R.string.auto_relock_duration),
                        subtitle = formatDurationMs(autoRelockDurationMs),
                        onClick = { durationDialog = DurationTarget.AUTO_RELOCK }
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.auto_quarantine_new_apps),
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            stringResource(R.string.auto_quarantine_new_apps_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = autoQuarantineEnabled,
                        onCheckedChange = { requestAutoQuarantineToggle(it) }
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = stringResource(R.string.delay_queue),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(8.dp))
                if (pendingItems.isEmpty()) {
                    Text(
                        text = stringResource(R.string.delay_queue_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    pendingItems.forEach { item ->
                        val remaining = LockPolicyEngine.getRemainingMs(context, item)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.label, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = if (item.isRelock) {
                                        stringResource(R.string.auto_relock_pending, formatDurationMs(remaining))
                                    } else {
                                        stringResource(R.string.unlock_pending, formatDurationMs(remaining))
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(
                                onClick = {
                                    LockPolicyEngine.cancelItem(context, item.id)
                                    refresh()
                                }
                            ) {
                                Text(stringResource(R.string.cancel))
                            }
                        }
                    }
                }
            }
        }
    }

    pendingMode?.let { targetMode ->
        AlertDialog(
            onDismissRequest = { pendingMode = null },
            title = { Text(stringResource(R.string.lock_arm_confirm_title)) },
            text = { Text(stringResource(R.string.lock_arm_confirm_text)) },
            confirmButton = {
                Button(onClick = {
                    pendingMode = null
                    LockPolicyEngine.arm(context, targetMode)
                    refresh()
                }) {
                    Text(stringResource(R.string.lock_arm_confirm_button))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingMode = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    durationDialog?.let { target ->
        DurationInputDialog(
            title = stringResource(
                if (target == DurationTarget.GLOBAL_DELAY) R.string.global_delay
                else R.string.auto_relock_duration
            ),
            initialMinutes = (if (target == DurationTarget.GLOBAL_DELAY) globalDelayMs else autoRelockDurationMs) / 60_000L,
            minMinutes = if (target == DurationTarget.GLOBAL_DELAY) 5L else 15L,
            maxMinutes = if (target == DurationTarget.GLOBAL_DELAY) 30L * 24 * 60 else 24L * 60,
            onDismiss = { durationDialog = null },
            onConfirm = { minutes ->
                durationDialog = null
                val ms = minutes * 60_000L
                if (target == DurationTarget.GLOBAL_DELAY) requestGlobalDelayChange(ms)
                else requestAutoRelockDuration(ms)
            }
        )
    }

    RecoveryGateDialog(recoveryGate)
}

@Composable
private fun SettingsRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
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
        OutlinedButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
            Text(stringResource(R.string.change))
        }
    }
}

@Composable
private fun DurationInputDialog(
    title: String,
    initialMinutes: Long,
    minMinutes: Long,
    maxMinutes: Long,
    onDismiss: () -> Unit,
    onConfirm: (Long) -> Unit
) {
    var text by remember { mutableStateOf(initialMinutes.toString()) }
    val parsed = text.toLongOrNull()
    val valid = parsed != null && parsed in minMinutes..maxMinutes
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(
                    stringResource(R.string.duration_minutes_range, minMinutes, maxMinutes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { input ->
                        val digits = input.westernDigits().filter { it.isDigit() }
                        text = digits
                    },
                    label = { Text(stringResource(R.string.duration_minutes)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = text.isNotEmpty() && !valid
                )
                if (valid && parsed != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        formatDurationMs(parsed * 60_000L),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = { parsed?.let(onConfirm) }
            ) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@Composable
private fun modeLabel(mode: LockMode): String = stringResource(
    when (mode) {
        LockMode.UNLOCKED -> R.string.lock_mode_unlocked
        LockMode.DELAY_ONLY -> R.string.lock_mode_delay_only
        LockMode.CODE_ONLY -> R.string.lock_mode_code_only
        LockMode.DELAY_AND_CODE -> R.string.lock_mode_delay_and_code
    }
)

@Composable
private fun modeDescription(mode: LockMode): String = stringResource(
    when (mode) {
        LockMode.UNLOCKED -> R.string.lock_mode_unlocked_desc
        LockMode.DELAY_ONLY -> R.string.lock_mode_delay_only_desc
        LockMode.CODE_ONLY -> R.string.lock_mode_code_only_desc
        LockMode.DELAY_AND_CODE -> R.string.lock_mode_delay_and_code_desc
    }
)

private fun formatDurationMs(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val days = totalSeconds / 86_400
    val hours = (totalSeconds % 86_400) / 3_600
    val minutes = (totalSeconds % 3_600) / 60
    val seconds = totalSeconds % 60
    return buildList {
        if (days > 0) add("${days}d")
        if (hours > 0) add("${hours}h")
        if (minutes > 0) add("${minutes}m")
        if (days == 0L && hours == 0L && minutes == 0L) add("${seconds}s")
    }.joinToString(" ")
}
