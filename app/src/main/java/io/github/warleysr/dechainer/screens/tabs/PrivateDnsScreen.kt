package io.github.warleysr.dechainer.screens.tabs

import android.app.admin.DevicePolicyManager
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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import io.github.warleysr.dechainer.screens.common.PendingUnlockInlineRow
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private data class PrivateDnsOption(val name: String, val host: String)

private val PRIVATE_DNS_OPTIONS = listOf(
    PrivateDnsOption("Cloudflare", "family.cloudflare-dns.com"),
    PrivateDnsOption("AdGuard DNS", "family.adguard-dns.com"),
    PrivateDnsOption("CleanBrowsing", "adult-filter-dns.cleanbrowsing.org")
)

@Composable
fun PrivateDnsScreen(
    deviceOwnerViewModel: DeviceOwnerViewModel = viewModel()
) {
    val context = LocalContext.current
    val recoveryGate = rememberRecoveryGate()
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    var currentDns by remember { mutableStateOf(runCatching { deviceOwnerViewModel.getPrivateDNS() }.getOrNull()) }
    var selectedOption by remember {
        mutableStateOf(
            when {
                PRIVATE_DNS_OPTIONS.any { it.host == currentDns } -> currentDns
                currentDns != null -> "custom"
                else -> null
            }
        )
    }
    var customHost by remember { mutableStateOf(if (selectedOption == "custom") currentDns ?: "" else "") }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    var isApplying by remember { mutableStateOf(false) }

    LifecycleResumeEffect(Unit) {
        currentDns = runCatching { deviceOwnerViewModel.getPrivateDNS() }.getOrNull()
        if (selectedOption == null) {
            selectedOption = when {
                PRIVATE_DNS_OPTIONS.any { it.host == currentDns } -> currentDns
                currentDns != null -> "custom"
                else -> null
            }
        }
        onPauseOrDispose { }
    }

    val isCustomValid = remember(customHost) {
        customHost.matches(Regex("^([a-z0-9]+(-[a-z0-9]+)*\\.)+[a-z]{2,}\$"))
    }
    val canApply = selectedOption != null && (selectedOption != "custom" || isCustomValid) && !isApplying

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
                    text = stringResource(R.string.smart_private_dns),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = currentDns?.let { stringResource(R.string.private_dns_pinned, it) }
                        ?: stringResource(R.string.private_dns_none),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (currentDns != null) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                PendingUnlockInlineRow(
                    actionType = LockPolicyEngine.ACTION_SET_PRIVATE_DNS,
                    targetKey = "private_dns"
                )
            }
        }

        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                PRIVATE_DNS_OPTIONS.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !isApplying) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                selectedOption = option.host
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = selectedOption == option.host,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                selectedOption = option.host
                            },
                            enabled = !isApplying
                        )
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(option.name, fontWeight = FontWeight.Bold)
                            Text(option.host, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !isApplying) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            selectedOption = "custom"
                        }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = selectedOption == "custom",
                        onClick = { selectedOption = "custom" },
                        enabled = !isApplying
                    )
                    Text(
                        stringResource(R.string.custom),
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(start = 8.dp)
                    )
                }
                if (selectedOption == "custom") {
                    OutlinedTextField(
                        value = customHost,
                        onValueChange = { customHost = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        shape = RoundedCornerShape(16.dp),
                        placeholder = { Text(stringResource(R.string.dns_host_hint)) },
                        singleLine = true,
                        enabled = !isApplying,
                        isError = !isCustomValid && customHost.isNotEmpty(),
                        supportingText = {
                            if (!isCustomValid && customHost.isNotEmpty()) {
                                Text(stringResource(R.string.invalid_dns_host))
                            }
                        }
                    )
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

        Button(
            enabled = canApply,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                val finalHost = if (selectedOption == "custom") customHost else selectedOption.orEmpty()
                if (finalHost.isNotBlank()) {
                    recoveryGate.change(
                        loosening = true,
                        actionType = LockPolicyEngine.ACTION_SET_PRIVATE_DNS,
                        targetKey = "private_dns",
                        label = context.getString(R.string.dns_settings),
                        payload = LockPolicyEngine.payload(
                            finalHost,
                            currentDns ?: org.json.JSONObject.NULL
                        )
                    ) {
                        errorRes = null
                        isApplying = true
                        scope.launch {
                            val result = withTimeoutOrNull(15_000L) {
                                withContext(Dispatchers.IO) {
                                    runCatching { deviceOwnerViewModel.setPrivateDNS(finalHost) }
                                        .getOrDefault(DevicePolicyManager.PRIVATE_DNS_SET_ERROR_FAILURE_SETTING)
                                }
                            }
                            isApplying = false
                            if (result == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR) {
                                currentDns = finalHost
                            } else {
                                errorRes = when (result) {
                                    DevicePolicyManager.PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING ->
                                        R.string.dns_error_not_serving
                                    else -> R.string.dns_error_failure
                                }
                            }
                        }
                    }
                }
            }
        ) {
            if (isApplying) {
                CircularProgressIndicator(modifier = Modifier.width(18.dp), strokeWidth = 2.dp)
            } else {
                Text(stringResource(R.string.apply))
            }
        }
    }

    RecoveryGateDialog(recoveryGate)
}
