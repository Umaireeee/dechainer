package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.SMART_DNS_PROVIDERS
import io.github.warleysr.dechainer.data.SmartDnsProviderStatus
import io.github.warleysr.dechainer.data.SmartPrivateDnsEngine
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.formatDurationMsShort
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val HealthyGreen = Color(0xFF22C55E)
private val StatusGrey = Color(0xFF9CA3AF)

@Composable
fun PrivateDnsScreen() {
    val context = LocalContext.current
    val recoveryGate = rememberRecoveryGate()
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val state by SmartPrivateDnsEngine.state.collectAsState()

    var errorRes by remember { mutableStateOf<Int?>(null) }
    var isApplyingProvider by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        SmartPrivateDnsEngine.startFromBackground(context)
    }

    LifecycleResumeEffect(Unit) {
        SmartPrivateDnsEngine.onAppResume(context)
        onPauseOrDispose { }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        val activeProvider = state.activeIndex?.let { SMART_DNS_PROVIDERS.getOrNull(it) }

        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.smart_private_dns),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.smart_dns_master_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = state.isEnabled,
                        onCheckedChange = { enabled ->
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            errorRes = null
                            if (enabled) {
                                SmartPrivateDnsEngine.setEnabled(context, true)
                            } else {
                                recoveryGate.change(
                                    loosening = true,
                                    actionType = LockPolicyEngine.ACTION_DISABLE_SMART_DNS,
                                    targetKey = SmartPrivateDnsEngine.SMART_DNS_TARGET_KEY,
                                    label = context.getString(R.string.smart_private_dns),
                                    payload = LockPolicyEngine.payload(true, false)
                                ) {
                                    SmartPrivateDnsEngine.setEnabled(context, false)
                                }
                            }
                        }
                    )
                }
                PendingDisableInlineRow(
                    label = stringResource(R.string.smart_private_dns),
                    modifier = Modifier.padding(top = 4.dp)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = when {
                        !state.isEnabled -> stringResource(R.string.smart_dns_off)
                        state.fallbackActive -> stringResource(R.string.smart_dns_subtitle_fallback)
                        activeProvider != null -> stringResource(
                            R.string.smart_dns_active_provider,
                            activeProvider.name
                        )
                        else -> stringResource(R.string.smart_dns_status_checking)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = when {
                        state.fallbackActive -> MaterialTheme.colorScheme.error
                        state.isEnabled -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }

        if (state.fallbackActive) {
            DechainerCard(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.smart_dns_fallback_banner),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }

        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = stringResource(R.string.smart_dns_pool_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(8.dp))
                state.providers.forEachIndexed { index, status ->
                    ProviderStatusRow(
                        index = index,
                        status = status,
                        isActive = state.activeIndex == index,
                        enabled = state.isEnabled && !isApplyingProvider && !state.isChecking,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            errorRes = null
                            isApplyingProvider = true
                            scope.launch {
                                val applied = SmartPrivateDnsEngine.selectProvider(context, index)
                                isApplyingProvider = false
                                if (!applied) {
                                    errorRes = R.string.dns_error_failure
                                }
                            }
                        }
                    )
                    if (index != state.providers.lastIndex) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                    }
                }
                if (errorRes != null) {
                    Text(
                        text = stringResource(errorRes!!),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Button(
                enabled = state.isEnabled && !state.isChecking && !isApplyingProvider,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp),
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    errorRes = null
                    scope.launch { SmartPrivateDnsEngine.checkNow(context) }
                }
            ) {
                if (state.isChecking) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(stringResource(R.string.smart_dns_check_switch_now))
                }
            }
            if (state.fallbackActive || (state.activeIndex != null && state.activeIndex != 0)) {
                OutlinedButton(
                    enabled = state.isEnabled && !state.isChecking && !isApplyingProvider,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp),
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        errorRes = null
                        scope.launch { SmartPrivateDnsEngine.checkNow(context) }
                    }
                ) {
                    Text(stringResource(R.string.smart_dns_retry_preferred))
                }
            }
        }
    }

    RecoveryGateDialog(recoveryGate)
}

@Composable
private fun ProviderStatusRow(
    index: Int,
    status: SmartDnsProviderStatus,
    isActive: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val provider = SMART_DNS_PROVIDERS[index]
    val dotColor = when {
        !status.checked -> StatusGrey
        status.reachable == true -> HealthyGreen
        else -> MaterialTheme.colorScheme.error
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(12.dp)
                .background(dotColor, CircleShape)
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "${index + 1}. ${provider.name}",
                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium
                )
                if (isActive) {
                    Text(
                        text = stringResource(R.string.smart_dns_active_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Text(
                text = "${provider.host} · ${provider.ipv4}:853",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(
                    if (provider.flexible) R.string.smart_dns_flexible
                    else R.string.smart_dns_strict_fallback
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = when {
                !status.checked -> "—"
                status.reachable == true -> status.latencyMs?.let {
                    stringResource(R.string.smart_dns_latency_ms, it)
                } ?: stringResource(R.string.smart_dns_reachable)
                else -> stringResource(R.string.smart_dns_unreachable)
            },
            style = MaterialTheme.typography.labelMedium,
            color = dotColor
        )
    }
}

@Composable
private fun PendingDisableInlineRow(
    label: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var tick by remember { mutableLongStateOf(0L) }
    var refresh by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000L)
            tick++
        }
    }

    val item = remember(tick, refresh, label) {
        LockPolicyEngine.getPendingItems(context).firstOrNull {
            !it.isRelock &&
                it.actionType == LockPolicyEngine.ACTION_DISABLE_SMART_DNS &&
                it.targetKey == SmartPrivateDnsEngine.SMART_DNS_TARGET_KEY
        }
    } ?: return
    val remaining = remember(item.id, item.accumulatedMs, item.lastElapsedRealtime, tick, refresh) {
        LockPolicyEngine.getRemainingMs(context, item)
    }

    Text(
        text = stringResource(R.string.unlock_inline_badge, formatDurationMsShort(remaining)),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .fillMaxWidth()
            .clickable {
                LockPolicyEngine.cancelItem(context, item.id)
                refresh++
            }
            .padding(vertical = 4.dp)
    )
}
