package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.LockClock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material.icons.outlined.Web
import androidx.compose.material3.Badge
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.AutoQuarantineManager
import io.github.warleysr.dechainer.data.BrowserRestrictionsManager
import io.github.warleysr.dechainer.data.DeviceOwnerRepository
import io.github.warleysr.dechainer.data.SystemRestrictions
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.ui.theme.LocalDechainerThemeStyle
import io.github.warleysr.dechainer.ui.theme.SettingsGroupDivider
import io.github.warleysr.dechainer.ui.theme.SettingsGroupItem
import io.github.warleysr.dechainer.ui.theme.SettingsItemTitle
import io.github.warleysr.dechainer.ui.theme.SettingsSectionHeader
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

@Composable
fun ShieldTab(
    deviceOwnerViewModel: DeviceOwnerViewModel = viewModel(),
    navViewModel: NavigationViewModel = viewModel()
) {
    val context = LocalContext.current
    val browserManager = remember(context) { BrowserRestrictionsManager(context) }

    var isDeviceOwner by remember { mutableStateOf(deviceOwnerViewModel.isDeviceOwner()) }
    var osArmorActive by remember {
        mutableIntStateOf(if (isDeviceOwner) DeviceOwnerRepository.getActiveOsArmorKeys().size else 0)
    }
    val osArmorTotal = remember { SystemRestrictions.osArmorKeys.size }
    var braveEnabled by remember { mutableStateOf(browserManager.isBravePolicyEnabled()) }
    var quarantineEnabled by remember { mutableStateOf(AutoQuarantineManager.isEnabled(context)) }
    var quarantineCount by remember { mutableIntStateOf(AutoQuarantineManager.getQuarantinedEntries(context).size) }
    var delayEntries by remember { mutableStateOf(DelayLockManager.getAllEntries(context)) }
    var globalDelayMs by remember { mutableLongStateOf(DelayLockManager.getGlobalDelayMs(context)) }

    fun refreshState() {
        isDeviceOwner = deviceOwnerViewModel.isDeviceOwner()
        osArmorActive = if (isDeviceOwner) DeviceOwnerRepository.getActiveOsArmorKeys().size else 0
        braveEnabled = browserManager.isBravePolicyEnabled()
        quarantineEnabled = AutoQuarantineManager.isEnabled(context)
        quarantineCount = AutoQuarantineManager.getQuarantinedEntries(context).size
        delayEntries = DelayLockManager.getAllEntries(context)
        globalDelayMs = DelayLockManager.getGlobalDelayMs(context)
    }

    LifecycleResumeEffect(Unit) {
        refreshState()
        onPauseOrDispose { }
    }

    LaunchedEffect(Unit) {
        while (true) {
            refreshState()
            delay(1.seconds)
        }
    }

    val nuclearEntry = delayEntries.firstOrNull { it.key == DelayLockManager.KEY_NUCLEAR_REMOVAL }
    val unlockedCount = delayEntries.count { it.status == DelayLockManager.EntryStatus.UNLOCKED }
    val style = LocalDechainerThemeStyle.current

    val chevron: @Composable () -> Unit = {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (nuclearEntry != null) {
            item(key = "nuclear_banner") {
                val nuclearText = if (nuclearEntry.status == DelayLockManager.EntryStatus.UNLOCKED) {
                    stringResource(
                        R.string.nuclear_removal_unlocked_status,
                        DelayLockManager.formatCountdownShort(nuclearEntry.windowRemainingMs)
                    )
                } else {
                    stringResource(
                        R.string.nuclear_removal_pending_status,
                        DelayLockManager.formatDurationDhm(nuclearEntry.countdownRemainingMs)
                    )
                }
                DechainerCard(
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(
                        alpha = if (style.isLiquidGlass) 0.75f else 0.92f
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { navViewModel.navigateTo("delay_queue") }
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.nuclear_removal_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = nuclearText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                        chevron()
                    }
                }
            }
        }

        if (unlockedCount > 0) {
            item(key = "unlocked_banner") {
                DechainerCard(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(
                        alpha = if (style.isLiquidGlass) 0.72f else 0.90f
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { navViewModel.navigateTo("delay_queue") }
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.LockOpen,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.shield_active_windows_banner, unlockedCount),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        chevron()
                    }
                }
            }
        }

        item(key = "protection_section") {
            SettingsSectionHeader(
                title = stringResource(R.string.shield_section_protection),
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            DechainerCard(modifier = Modifier.fillMaxWidth()) {
                SettingsGroupItem(
                    icon = Icons.Outlined.Shield,
                    headline = { SettingsItemTitle(stringResource(R.string.os_armor_title)) },
                    supportingText = stringResource(R.string.shield_os_armor_desc),
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (isDeviceOwner) {
                                StatusPill(
                                    text = "$osArmorActive/$osArmorTotal",
                                    active = osArmorActive > 0
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            chevron()
                        }
                    },
                    onClick = { navViewModel.navigateTo("restrictions") }
                )
                SettingsGroupDivider()
                SettingsGroupItem(
                    icon = Icons.Outlined.Web,
                    headline = { SettingsItemTitle(stringResource(R.string.brave_doh_hardening_title)) },
                    supportingText = stringResource(R.string.browser_restrictions_desc),
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StatusPill(
                                text = stringResource(if (braveEnabled) R.string.shield_status_on else R.string.shield_status_off),
                                active = braveEnabled
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            chevron()
                        }
                    },
                    onClick = { navViewModel.navigateTo("browser_restrictions") }
                )
                SettingsGroupDivider()
                SettingsGroupItem(
                    icon = Icons.Outlined.VerifiedUser,
                    headline = { SettingsItemTitle(stringResource(R.string.shield_auto_quarantine_title)) },
                    supportingText = stringResource(R.string.shield_auto_quarantine_desc),
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (quarantineCount > 0) {
                                Badge(
                                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                                ) {
                                    Text(quarantineCount.toString())
                                }
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            StatusPill(
                                text = stringResource(
                                    if (quarantineEnabled) R.string.shield_status_on else R.string.shield_status_off
                                ),
                                active = quarantineEnabled
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            chevron()
                        }
                    },
                    onClick = { navViewModel.navigateTo("auto_quarantine") }
                )
            }
        }

        item(key = "controls_section") {
            SettingsSectionHeader(
                title = stringResource(R.string.shield_section_controls),
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            DechainerCard(modifier = Modifier.fillMaxWidth()) {
                SettingsGroupItem(
                    icon = Icons.Outlined.Schedule,
                    headline = { SettingsItemTitle(stringResource(R.string.delay_queue_title)) },
                    supportingText = stringResource(
                        R.string.delay_queue_config_desc,
                        DelayLockManager.formatDurationDhm(globalDelayMs)
                    ),
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (delayEntries.isNotEmpty()) {
                                Badge(
                                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                                ) {
                                    Text(delayEntries.size.toString())
                                }
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            chevron()
                        }
                    },
                    onClick = { navViewModel.navigateTo("delay_queue") }
                )
                SettingsGroupDivider()
                SettingsGroupItem(
                    icon = Icons.Outlined.LockClock,
                    headline = { SettingsItemTitle(stringResource(R.string.nuclear_removal_title)) },
                    supportingText = stringResource(
                        R.string.nuclear_removal_desc,
                        DelayLockManager.formatDurationDhm(DelayLockManager.nuclearRemovalDurationMs(context))
                    ),
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (nuclearEntry != null) {
                                val text = if (nuclearEntry.status == DelayLockManager.EntryStatus.UNLOCKED) {
                                    stringResource(R.string.active)
                                } else {
                                    DelayLockManager.formatDurationDhm(nuclearEntry.countdownRemainingMs)
                                }
                                Text(
                                    text = text,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            chevron()
                        }
                    },
                    onClick = { navViewModel.navigateTo("delay_queue") }
                )
            }
        }
    }
}

@Composable
private fun StatusPill(text: String, active: Boolean) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (active) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
        }
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = if (active) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
        )
    }
}
