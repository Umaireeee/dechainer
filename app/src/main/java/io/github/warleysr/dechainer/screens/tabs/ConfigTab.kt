package io.github.warleysr.dechainer.screens.tabs

import android.app.admin.DevicePolicyManager
import android.os.UserManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Accessibility
import androidx.compose.material.icons.outlined.Badge
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockClock
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Web
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.BrowserRestrictionsManager
import io.github.warleysr.dechainer.data.DeviceAdmin
import io.github.warleysr.dechainer.data.DeviceOwnerRepository
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.LockPolicyEngine.LockMode
import io.github.warleysr.dechainer.data.SMART_DNS_PROVIDERS
import io.github.warleysr.dechainer.data.SmartPrivateDnsEngine
import io.github.warleysr.dechainer.data.SystemRestrictions
import io.github.warleysr.dechainer.screens.common.formatDurationMsShort
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.ui.theme.SettingsGroupDivider
import io.github.warleysr.dechainer.ui.theme.SettingsGroupItem
import io.github.warleysr.dechainer.ui.theme.SettingsItemTitle
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class ConfigSnapshot(
    val browserFlags: Map<String, Boolean> = emptyMap(),
    val currentDns: String? = null,
    val accessibilityOn: Boolean = false,
    val userRestrictions: android.os.Bundle? = null,
    val isOwner: Boolean = false
)

@Composable
fun ConfigTab(
    viewModel: DeviceOwnerViewModel = viewModel(),
    navViewModel: NavigationViewModel = viewModel()
) {
    val context = LocalContext.current
    val chevron: @Composable () -> Unit = {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
        )
    }

    val lockState by LockPolicyEngine.lockState.collectAsState()
    val pendingItems by LockPolicyEngine.pendingItems.collectAsState()
    val smartDnsState by SmartPrivateDnsEngine.state.collectAsState()
    var refreshKey by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        SmartPrivateDnsEngine.startFromBackground(context)
        LockPolicyEngine.refreshState(context)
        refreshKey++
    }
    LifecycleResumeEffect(Unit) {
        viewModel.refreshDeviceOwner()
        LockPolicyEngine.refreshState(context)
        refreshKey++
        onPauseOrDispose { }
    }
    LaunchedEffect(lockState, pendingItems) {
        refreshKey++
    }

    val fallbackIsOwner = viewModel.isDeviceOwner()
    val snapshot by produceState(ConfigSnapshot(), refreshKey) {
        value = withContext(Dispatchers.IO) {
            ConfigSnapshot(
                browserFlags = runCatching {
                    BrowserRestrictionsManager(context).readPolicyFlags()
                }.getOrDefault(emptyMap()),
                currentDns = runCatching { viewModel.getPrivateDNS() }.getOrNull(),
                accessibilityOn = DechainerAccessibilityService.isEnabledInSettings(context) ||
                    DechainerAccessibilityService.isRunning,
                userRestrictions = runCatching {
                    DeviceAdmin.policyManager.getUserRestrictions(DeviceAdmin.component)
                }.getOrNull(),
                isOwner = runCatching { DeviceOwnerRepository.isDeviceOwner() }
                    .getOrDefault(fallbackIsOwner)
            )
        }
    }

    val lockMode = lockState.mode
    val globalDelayMs = lockState.globalDelayMs
    val pendingCount = pendingItems.size
    val browserFlags = snapshot.browserFlags
    val enabledBrowserPolicies = browserFlags.values.count { it }
    val currentDns = snapshot.currentDns
    val smartDnsSubtitle = when {
        smartDnsState.initialized && smartDnsState.isEnabled -> {
            if (smartDnsState.fallbackActive) {
                stringResource(R.string.smart_dns_temporary_fallback)
            } else {
                val activeIndex = smartDnsState.activeIndex
                val activeProvider = activeIndex?.let { SMART_DNS_PROVIDERS.getOrNull(it) }
                val latencyMs = activeIndex?.let { smartDnsState.providers.getOrNull(it)?.latencyMs }
                when {
                    activeProvider != null && latencyMs != null -> stringResource(
                        R.string.smart_dns_subtitle_active,
                        activeProvider.name,
                        latencyMs.toInt()
                    )
                    activeProvider != null -> stringResource(
                        R.string.smart_dns_active_provider,
                        activeProvider.name
                    )
                    smartDnsState.isChecking -> stringResource(R.string.smart_dns_checking_short)
                    smartDnsState.providers.isNotEmpty() &&
                        smartDnsState.providers.all { it.checked && it.reachable == false } ->
                        stringResource(R.string.smart_dns_unreachable)
                    else -> stringResource(R.string.smart_dns_checking_short)
                }
            }
        }
        smartDnsState.initialized -> currentDns?.let {
            stringResource(R.string.private_dns_pinned, it)
        } ?: stringResource(R.string.smart_dns_off)
        else -> currentDns?.let {
            stringResource(R.string.private_dns_pinned, it)
        } ?: stringResource(R.string.private_dns_none)
    }
    val accessibilityOn = snapshot.accessibilityOn
    val userRestrictions = snapshot.userRestrictions
    val coreEnabledCount = SystemRestrictions.coreAntiTamperKeys.count {
        userRestrictions?.getBoolean(it, false) == true
    }
    val isOwner = snapshot.isOwner

    val delaySummary = if (globalDelayMs >= 24L * 60 * 60 * 1000) {
        "${globalDelayMs / (60 * 60 * 1000)}h"
    } else {
        formatDurationMsShort(globalDelayMs)
    }
    val lockStatusText = when (lockMode) {
        LockMode.UNLOCKED -> stringResource(R.string.lock_mode_unlocked)
        LockMode.DELAY_ONLY -> stringResource(
            R.string.settings_lock_status_delay,
            delaySummary
        )
        LockMode.CODE_ONLY -> stringResource(R.string.lock_mode_code_only)
    }
    val lockStatusColor = if (lockMode.isArmed) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }
    val lockSubtitle = when (lockMode) {
        LockMode.UNLOCKED -> stringResource(R.string.settings_hero_unlocked_subtitle)
        LockMode.DELAY_ONLY -> lockStatusText
        LockMode.CODE_ONLY -> stringResource(R.string.lock_mode_code_only_desc)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item(key = "lock_hero") {
                DechainerCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { navViewModel.navigateTo("lock_policy") }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Lock,
                            contentDescription = null,
                            tint = lockStatusColor,
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(Modifier.width(14.dp))
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.settings_hero_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = lockStatusColor.copy(alpha = 0.14f)
                                ) {
                                    Text(
                                        text = lockStatusText,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = lockStatusColor,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                                if (pendingCount > 0) {
                                    Text(
                                        text = stringResource(R.string.settings_hero_pending, pendingCount),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                        chevron()
                    }
                }
            }

            item(key = "settings_menu") {
                DechainerCard(modifier = Modifier.fillMaxWidth()) {
                    Column {
                        SettingsGroupItem(
                            icon = Icons.Outlined.LockClock,
                            headline = { SettingsItemTitle(stringResource(R.string.lock_and_delay_title)) },
                            supportingText = lockSubtitle,
                            trailingContent = chevron,
                            onClick = { navViewModel.navigateTo("lock_policy") }
                        )
                        SettingsGroupDivider()
                        SettingsGroupItem(
                            icon = Icons.Outlined.Web,
                            headline = { SettingsItemTitle(stringResource(R.string.browser_protection_title)) },
                            supportingText = stringResource(
                                R.string.settings_browser_subtitle,
                                enabledBrowserPolicies,
                                BrowserRestrictionsManager.ALL_POLICY_KEYS.size
                            ),
                            trailingContent = chevron,
                            onClick = { navViewModel.navigateTo("browser_restrictions") }
                        )
                        SettingsGroupDivider()
                        SettingsGroupItem(
                            icon = Icons.Outlined.Dns,
                            headline = { SettingsItemTitle(stringResource(R.string.smart_private_dns)) },
                            supportingText = smartDnsSubtitle,
                            trailingContent = chevron,
                            onClick = { navViewModel.navigateTo("private_dns") }
                        )
                        SettingsGroupDivider()
                        SettingsGroupItem(
                            icon = Icons.Outlined.Accessibility,
                            headline = { SettingsItemTitle(stringResource(R.string.advanced_blocking_title)) },
                            supportingText = stringResource(
                                if (accessibilityOn) R.string.settings_advanced_blocking_on
                                else R.string.settings_advanced_blocking_off
                            ),
                            trailingContent = chevron,
                            onClick = { navViewModel.navigateTo("advanced_blocking") }
                        )
                        SettingsGroupDivider()
                        SettingsGroupItem(
                            icon = Icons.Outlined.Security,
                            headline = { SettingsItemTitle(stringResource(R.string.system_restrictions_title)) },
                            supportingText = stringResource(
                                R.string.settings_system_restrictions_subtitle,
                                coreEnabledCount,
                                SystemRestrictions.coreAntiTamperKeys.size
                            ),
                            trailingContent = chevron,
                            onClick = { navViewModel.navigateTo("system_restrictions") }
                        )
                        SettingsGroupDivider()
                        SettingsGroupItem(
                            icon = Icons.Outlined.Badge,
                            headline = { SettingsItemTitle(stringResource(R.string.device_owner_appearance_title)) },
                            supportingText = stringResource(
                                if (isOwner) R.string.settings_device_owner_active
                                else R.string.settings_device_owner_inactive
                            ),
                            trailingContent = chevron,
                            onClick = { navViewModel.navigateTo("device_owner_settings") }
                        )
                    }
                }
            }
        }
    }
}
