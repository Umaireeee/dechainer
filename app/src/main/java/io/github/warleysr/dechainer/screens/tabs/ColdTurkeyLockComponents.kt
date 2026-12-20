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
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.DeviceAdmin
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.LockPolicyEngine.LockMode
import io.github.warleysr.dechainer.data.SystemRestrictions
import io.github.warleysr.dechainer.screens.common.AUTO_RELOCK_PRESETS
import io.github.warleysr.dechainer.screens.common.DurationPickerDialog
import io.github.warleysr.dechainer.screens.common.GLOBAL_DELAY_PRESETS
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.countdownText
import io.github.warleysr.dechainer.screens.common.formatDurationMsShort
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.ui.theme.DechainerCard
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
        if ((current == LockMode.UNLOCKED && newMode.isArmed) || newMode == LockMode.CODE_ONLY) {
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

            HorizontalDivider()

            Text(
                text = stringResource(R.string.lock_mode),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            LockMode.entries.forEach { mode ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { requestModeChange(mode) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = lockMode == mode,
                        onClick = { requestModeChange(mode) }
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
                subtitle = formatDurationMsShort(globalDelayMs),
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
                    subtitle = formatDurationMsShort(autoRelockDurationMs),
                    onClick = { durationDialog = LockDurationTarget.AUTO_RELOCK }
                )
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
        val isGlobal = target == LockDurationTarget.GLOBAL_DELAY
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
fun ArmLockDialog(
    targetMode: LockMode,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val context = LocalContext.current
    val requiresCode = targetMode == LockMode.CODE_ONLY
    val existingCode = remember(targetMode) { SecurityManager.getRecoveryCode(context) }
    val generatedCode = remember(targetMode) {
        if (requiresCode && existingCode == null) SecurityManager.generateRecoveryCode() else null
    }
    var codeInput by remember(targetMode) { mutableStateOf("") }
    var wroteCode by remember(targetMode) { mutableStateOf(false) }
    val codeMatches = existingCode != null && codeInput == existingCode
    val canConfirm = when {
        !requiresCode -> true
        existingCode == null -> wroteCode
        else -> codeMatches
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(stringResource(R.string.lock_arm_confirm_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ArmLockConfirmChecklist()
                if (requiresCode) {
                    HorizontalDivider()
                    if (generatedCode != null) {
                        Text(
                            text = stringResource(R.string.lock_arm_code_create_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(R.string.lock_arm_code_create_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = generatedCode,
                                style = MaterialTheme.typography.titleLarge.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold
                                ),
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp)
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { wroteCode = !wroteCode }
                        ) {
                            Checkbox(checked = wroteCode, onCheckedChange = { wroteCode = it })
                            Text(
                                text = stringResource(R.string.lock_arm_code_written),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(start = 4.dp)
                            )
                        }
                    } else {
                        Text(
                            text = stringResource(R.string.lock_arm_code_enter),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        OutlinedTextField(
                            value = codeInput,
                            onValueChange = { input ->
                                codeInput = input.uppercase().filter { it in 'A'..'Z' }.take(16)
                            },
                            label = { Text(stringResource(R.string.enter_recovery_code)) },
                            placeholder = { Text(stringResource(R.string.recovery_code_hint)) },
                            singleLine = true,
                            isError = codeInput.length == 16 && !codeMatches,
                            supportingText = {
                                if (codeInput.length == 16 && !codeMatches) {
                                    Text(stringResource(R.string.invalid_recovery_code))
                                } else {
                                    Text("${codeInput.length}/16")
                                }
                            },
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Characters,
                                autoCorrectEnabled = false
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = canConfirm,
                onClick = {
                    if (generatedCode != null && existingCode == null) {
                        SecurityManager.saveRecoveryCode(context, generatedCode)
                    }
                    onConfirm()
                }
            ) {
                Text(stringResource(R.string.lock_arm_confirm_button))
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
                        if (item.isRelock) {
                            TextButton(
                                onClick = {
                                    LockPolicyEngine.relockNow(context, item.id)
                                    items = LockPolicyEngine.getPendingItems(context)
                                }
                            ) {
                                Text(stringResource(R.string.relock_now))
                            }
                        } else {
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
private fun lockModeLabel(mode: LockMode): String = stringResource(
    when (mode) {
        LockMode.UNLOCKED -> R.string.lock_mode_unlocked
        LockMode.DELAY_ONLY -> R.string.lock_mode_delay_only
        LockMode.CODE_ONLY -> R.string.lock_mode_code_only
    }
)

@Composable
private fun lockModeDescription(mode: LockMode): String = stringResource(
    when (mode) {
        LockMode.UNLOCKED -> R.string.lock_mode_unlocked_desc
        LockMode.DELAY_ONLY -> R.string.lock_mode_delay_only_desc
        LockMode.CODE_ONLY -> R.string.lock_mode_code_only_desc
    }
)
