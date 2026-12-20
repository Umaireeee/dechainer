package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.DeviceAdmin
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.LockPolicyEngine.LockMode
import io.github.warleysr.dechainer.data.SystemRestrictions
import io.github.warleysr.dechainer.screens.common.countdownText
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import kotlinx.coroutines.delay

@Composable
fun ArmLockDialog(
    targetMode: LockMode,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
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
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    val currentMode = LockPolicyEngine.getLockMode(context)
                    if (targetMode.isArmed && !LockPolicyEngine.allowsDirectArm(currentMode, targetMode)) {
                        onDismiss()
                        return@Button
                    }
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
    val readiness = remember {
        val dpm = runCatching { DeviceAdmin.policyManager }.getOrNull()
        val admin = DeviceAdmin.component
        val restrictions = runCatching { dpm?.getUserRestrictions(admin) }.getOrNull()
        buildList {
            SystemRestrictions.recommendedProtections.forEach { key ->
                val labelRes = SystemRestrictions.resolveStringRes(context, key)
                val label = labelRes?.let { context.getString(it) }
                    ?: key.removePrefix("no_").removePrefix("disallow_")
                        .replace('_', ' ')
                        .replaceFirstChar { it.titlecase() }
                add(label to (restrictions?.getBoolean(key, false) == true))
            }
            val uninstallBlocked = runCatching {
                dpm?.isUninstallBlocked(admin, context.packageName) == true
            }.getOrDefault(false)
            add(context.getString(R.string.protect_app_from_uninstall) to uninstallBlocked)
            add(
                context.getString(R.string.auto_quarantine_new_apps) to
                    LockPolicyEngine.isAutoQuarantineEnabled(context)
            )
        }
    }
    val readyColor = Color(0xFF1F8A4C)
    val notReadyColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.lock_arm_confirm_intro),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(2.dp))
        readiness.forEach { (label, ready) ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = if (ready) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = if (ready) readyColor else notReadyColor,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (ready) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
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
