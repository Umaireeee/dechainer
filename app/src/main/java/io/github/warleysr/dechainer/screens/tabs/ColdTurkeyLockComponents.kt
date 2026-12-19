package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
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
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.DeviceAdmin
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.LockPolicyEngine.LockMode
import io.github.warleysr.dechainer.data.SystemRestrictions
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.countdownText
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.utils.westernDigits
import kotlinx.coroutines.delay

private enum class LockDurationTarget { GLOBAL_DELAY, AUTO_RELOCK }

@Composable
fun ColdTurkeyLockCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val recoveryGate = rememberRecoveryGate()

    var lockMode by remember { mutableStateOf(LockPolicyEngine.getLockMode(context)) }
    var globalDelayMs by remember { mutableLongStateOf(LockPolicyEngine.getGlobalDelayMs(context)) }
    var autoRelockEnabled by remember { mutableStateOf(LockPolicyEngine.getAutoRelockEnabled(context)) }
    var autoRelockDurationMs by remember {
        mutableLongStateOf(LockPolicyEngine.getAutoRelockDurationMs(context))
    }
    var pendingMode by remember { mutableStateOf<LockMode?>(null) }
    var durationDialog by remember { mutableStateOf<LockDurationTarget?>(null) }

    val hasRecoveryCode = remember { SecurityManager.getRecoveryCode(context) != null }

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
        recoveryGate.change(
            loosening = clamped < old,
            actionType = LockPolicyEngine.ACTION_SET_GLOBAL_DELAY,
            targetKey = "global_delay",
            label = context.getString(R.string.global_delay),
            payload = LockPolicyEngine.payload(clamped, old)
        ) {
            LockPolicyEngine.setGlobalDelayMs(context, clamped)
            refresh()
        }
    }

    fun requestAutoRelockToggle(enabled: Boolean) {
        recoveryGate.change(
            loosening = !enabled,
            actionType = LockPolicyEngine.ACTION_SET_AUTO_RELOCK,
            targetKey = "auto_relock",
            label = context.getString(R.string.auto_relock),
            payload = LockPolicyEngine.payload(enabled, autoRelockEnabled)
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
        recoveryGate.change(
            loosening = clamped > old,
            actionType = LockPolicyEngine.ACTION_SET_AUTO_RELOCK_DURATION,
            targetKey = "auto_relock_duration",
            label = context.getString(R.string.auto_relock_duration),
            payload = LockPolicyEngine.payload(clamped, old)
        ) {
            LockPolicyEngine.setAutoRelockDurationMs(context, clamped)
            refresh()
        }
    }

    val statusColor = if (lockMode.isArmed) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }

    DechainerCard(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.cold_turkey_lock_section),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    shape = RoundedCornerShape(50),
                    color = statusColor.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = stringResource(
                            if (lockMode.isArmed) R.string.lock_status_armed
                            else R.string.lock_status_unlocked
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = statusColor,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            Text(
                text = stringResource(R.string.current_mode, lockModeLabel(lockMode)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
            if (!hasRecoveryCode &&
                lockMode != LockMode.CODE_ONLY &&
                lockMode != LockMode.DELAY_AND_CODE
            ) {
                Text(
                    text = stringResource(R.string.lock_recovery_code_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.lock_mode),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            LockMode.entries.forEach { mode ->
                val modeRequiresCode = mode == LockMode.CODE_ONLY || mode == LockMode.DELAY_AND_CODE
                val enabled = !modeRequiresCode || hasRecoveryCode || lockMode == mode
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = enabled) { requestModeChange(mode) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = lockMode == mode,
                        onClick = { requestModeChange(mode) },
                        enabled = enabled
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(lockModeLabel(mode), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            lockModeDescription(mode),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            HorizontalDivider()

            PickerRow(
                title = stringResource(R.string.global_delay),
                subtitle = formatDurationLabel(globalDelayMs),
                onClick = { durationDialog = LockDurationTarget.GLOBAL_DELAY }
            )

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
                PickerRow(
                    title = stringResource(R.string.auto_relock_duration),
                    subtitle = formatDurationLabel(autoRelockDurationMs),
                    onClick = { durationDialog = LockDurationTarget.AUTO_RELOCK }
                )
            }
        }
    }

    pendingMode?.let { targetMode ->
        AlertDialog(
            onDismissRequest = { pendingMode = null },
            title = { Text(stringResource(R.string.lock_arm_confirm_title)) },
            text = { ArmLockConfirmChecklist() },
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
        val isGlobal = target == LockDurationTarget.GLOBAL_DELAY
        DurationPickerDialog(
            title = stringResource(
                if (isGlobal) R.string.global_delay else R.string.auto_relock_duration
            ),
            initialMs = if (isGlobal) globalDelayMs else autoRelockDurationMs,
            minMs = if (isGlobal) LockPolicyEngine.MIN_GLOBAL_DELAY_MS else LockPolicyEngine.MIN_AUTO_RELOCK_MS,
            maxMs = if (isGlobal) LockPolicyEngine.MAX_GLOBAL_DELAY_MS else LockPolicyEngine.MAX_AUTO_RELOCK_MS,
            presets = if (isGlobal) listOf(
                5L * 60_000,
                15L * 60_000,
                30L * 60_000,
                60L * 60_000,
                3L * 3_600_000,
                6L * 3_600_000,
                12L * 3_600_000,
                24L * 3_600_000,
                3L * 86_400_000,
                7L * 86_400_000,
                14L * 86_400_000,
                30L * 86_400_000
            ) else listOf(
                15L * 60_000,
                30L * 60_000,
                60L * 60_000,
                3L * 3_600_000,
                6L * 3_600_000,
                12L * 3_600_000,
                24L * 3_600_000
            ),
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
fun ArmLockConfirmChecklist() {
    val context = LocalContext.current
    val offProtections = remember {
        val dpm = runCatching { DeviceAdmin.policyManager }.getOrNull()
        val admin = DeviceAdmin.component
        val restrictions = runCatching { dpm?.getUserRestrictions(admin) }.getOrNull()
        buildList {
            if (restrictions != null) {
                SystemRestrictions.recommendedProtections.forEach { key ->
                    if (!restrictions.getBoolean(key, false)) {
                        val labelRes = SystemRestrictions.resolveStringRes(context, key)
                        add(labelRes?.let { context.getString(it) } ?: key)
                    }
                }
            }
            val uninstallBlocked = runCatching {
                dpm?.isUninstallBlocked(admin, context.packageName) == true
            }.getOrDefault(false)
            if (!uninstallBlocked) add(context.getString(R.string.protect_app_from_uninstall))
            if (!LockPolicyEngine.isAutoQuarantineEnabled(context)) {
                add(context.getString(R.string.auto_quarantine_new_apps))
            }
        }
    }
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = stringResource(R.string.lock_arm_confirm_intro),
            style = MaterialTheme.typography.bodyMedium
        )
        if (offProtections.isEmpty()) {
            Text(
                text = stringResource(R.string.lock_arm_all_protections_on),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        } else {
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.lock_arm_off_protections_header),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            offProtections.forEach { label ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = false, onCheckedChange = null, enabled = false)
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun PendingQueueCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var items by remember { mutableStateOf(LockPolicyEngine.getPendingItems(context)) }
    var tick by remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) {
        while (true) {
            items = LockPolicyEngine.getPendingItems(context)
            tick++
            delay(1_000L)
        }
    }

    DechainerCard(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.pending_queue_section),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            if (items.isEmpty()) {
                Text(
                    text = stringResource(R.string.delay_queue_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                items.forEach { item ->
                    val remaining = remember(item.id, item.accumulatedMs, tick) {
                        LockPolicyEngine.getRemainingMs(context, item)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(item.label, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = if (item.isRelock) {
                                    stringResource(R.string.auto_relock_pending, countdownText(remaining))
                                } else {
                                    stringResource(R.string.unlock_pending, countdownText(remaining))
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(
                            onClick = {
                                LockPolicyEngine.cancelItem(context, item.id)
                                items = LockPolicyEngine.getPendingItems(context)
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

@Composable
private fun PickerRow(title: String, subtitle: String, onClick: () -> Unit) {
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
        OutlinedButton(
            onClick = onClick,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Text(stringResource(R.string.change))
        }
    }
}

@Composable
fun DurationPickerDialog(
    title: String,
    initialMs: Long,
    minMs: Long,
    maxMs: Long,
    presets: List<Long>,
    onDismiss: () -> Unit,
    onConfirm: (Long) -> Unit
) {
    var text by remember { mutableStateOf((initialMs / 60_000L).toString()) }
    val parsedMinutes = text.toLongOrNull()
    val valid = parsedMinutes != null &&
        parsedMinutes * 60_000L in minMs..maxMs
    val minMinutes = minMs / 60_000L
    val maxMinutes = maxMs / 60_000L

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = stringResource(R.string.duration_minutes_range, minMinutes, maxMinutes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { input ->
                        text = input.westernDigits().filter { it.isDigit() }
                    },
                    label = { Text(stringResource(R.string.duration_minutes)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = text.isNotEmpty() && !valid
                )
                presets.forEach { preset ->
                    val presetMinutes = preset / 60_000L
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { text = presetMinutes.toString() }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = parsedMinutes == presetMinutes,
                            onClick = { text = presetMinutes.toString() }
                        )
                        Text(formatDurationLabel(preset), modifier = Modifier.padding(start = 8.dp))
                    }
                }
                if (valid && parsedMinutes != null) {
                    Text(
                        text = formatDurationLabel(parsedMinutes * 60_000L),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = { parsedMinutes?.let { onConfirm(it * 60_000L) } }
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
private fun lockModeLabel(mode: LockMode): String = stringResource(
    when (mode) {
        LockMode.UNLOCKED -> R.string.lock_mode_unlocked
        LockMode.DELAY_ONLY -> R.string.lock_mode_delay_only
        LockMode.CODE_ONLY -> R.string.lock_mode_code_only
        LockMode.DELAY_AND_CODE -> R.string.lock_mode_delay_and_code
    }
)

@Composable
private fun lockModeDescription(mode: LockMode): String = stringResource(
    when (mode) {
        LockMode.UNLOCKED -> R.string.lock_mode_unlocked_desc
        LockMode.DELAY_ONLY -> R.string.lock_mode_delay_only_desc
        LockMode.CODE_ONLY -> R.string.lock_mode_code_only_desc
        LockMode.DELAY_AND_CODE -> R.string.lock_mode_delay_and_code_desc
    }
)

internal fun formatDurationLabel(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val days = totalSeconds / 86_400L
    val hours = (totalSeconds % 86_400L) / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return buildList {
        if (days > 0) add("${days}d")
        if (hours > 0) add("${hours}h")
        if (minutes > 0) add("${minutes}m")
        if (days == 0L && hours == 0L && minutes == 0L) add("${seconds}s")
    }.joinToString(" ")
}
