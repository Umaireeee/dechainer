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
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.dp
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.LockPolicyEngine.LockMode
import io.github.warleysr.dechainer.screens.common.AUTO_RELOCK_PRESETS
import io.github.warleysr.dechainer.screens.common.DurationPickerDialog
import io.github.warleysr.dechainer.screens.common.GLOBAL_DELAY_PRESETS
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.formatDurationMsShort
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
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
        if ((current == LockMode.UNLOCKED && newMode.isArmed) || newMode == LockMode.CODE_ONLY) {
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
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { requestModeChange(mode) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = lockMode == mode,
                            onClick = { requestModeChange(mode) }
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
                    subtitle = formatDurationMsShort(globalDelayMs),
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
                        subtitle = formatDurationMsShort(autoRelockDurationMs),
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
                                        stringResource(R.string.auto_relock_pending, formatDurationMsShort(remaining))
                                    } else {
                                        stringResource(R.string.unlock_pending, formatDurationMsShort(remaining))
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (item.isRelock) {
                                TextButton(
                                    onClick = {
                                        LockPolicyEngine.relockNow(context, item.id)
                                        refresh()
                                    }
                                ) {
                                    Text(stringResource(R.string.relock_now))
                                }
                            } else {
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
    }

    pendingMode?.let { targetMode ->
        ArmLockDialog(
            targetMode = targetMode,
            onDismiss = { pendingMode = null },
            onConfirm = {
                pendingMode = null
                if (targetMode == LockMode.UNLOCKED) LockPolicyEngine.disarm(context)
                else LockPolicyEngine.arm(context, targetMode)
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
