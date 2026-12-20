package io.github.warleysr.dechainer.screens.tabs

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Accessibility
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.WatchdogManager
import io.github.warleysr.dechainer.notifications.MediaSessionMonitorService
import io.github.warleysr.dechainer.screens.common.countdownText
import io.github.warleysr.dechainer.screens.common.rememberCountdownTicker
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.ui.theme.SettingsGroupDivider
import io.github.warleysr.dechainer.ui.theme.SettingsGroupItem
import io.github.warleysr.dechainer.ui.theme.SettingsItemTitle
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel

@Composable
fun AdvancedBlockingScreen(
    navViewModel: NavigationViewModel = viewModel()
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var refreshKey by remember { mutableIntStateOf(0) }
    var notificationPenalty by remember {
        mutableStateOf(WatchdogManager.getNotificationPenaltyRemainingMs(context))
    }
    val tick = rememberCountdownTicker(notificationPenalty > 0L)

    LifecycleResumeEffect(Unit) {
        refreshKey++
        notificationPenalty = WatchdogManager.getNotificationPenaltyRemainingMs(context)
        onPauseOrDispose { }
    }
    LaunchedEffect(refreshKey, tick) {
        notificationPenalty = WatchdogManager.getNotificationPenaltyRemainingMs(context)
    }

    val accessibilityOn = remember(refreshKey) {
        DechainerAccessibilityService.isEnabledInSettings(context) ||
            DechainerAccessibilityService.isRunning
    }
    val notificationEnabled = remember(refreshKey) { MediaSessionMonitorService.isEnabled(context) }
    val mediaTracking = remember(refreshKey) { WatchdogManager.hasAnyBackgroundMediaTracking(context) }

    val openAccessibilitySettings = {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
        Unit
    }

    val statusColor = if (accessibilityOn) Color(0xFF1F8A4C) else MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        DechainerCard(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (accessibilityOn) {
                        navViewModel.navigateTo("activity_blocker")
                    } else {
                        openAccessibilitySettings()
                    }
                }
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.Accessibility,
                        contentDescription = null,
                        tint = if (accessibilityOn) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.advanced_blocking_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = stringResource(R.string.activity_blocker_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = statusColor.copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = stringResource(
                                if (accessibilityOn) R.string.advanced_blocking_status_on
                                else R.string.advanced_blocking_status_off
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = statusColor,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
                Spacer(Modifier.size(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(
                            if (accessibilityOn) R.string.advanced_blocking_tap_rules
                            else R.string.advanced_blocking_tap_settings
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (accessibilityOn) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                }
            }
        }

        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(vertical = 4.dp)) {
                if (accessibilityOn) {
                    SettingsGroupItem(
                        icon = Icons.Outlined.Block,
                        headline = { SettingsItemTitle(stringResource(R.string.blocked_activities)) },
                        supportingText = stringResource(R.string.blocked_activities_desc),
                        trailingContent = {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                            )
                        },
                        onClick = { navViewModel.navigateTo("activity_blocker") }
                    )
                    SettingsGroupDivider()
                }
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.advanced_blocking_watchdog_section),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.watchdog_notification_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp, bottom = 12.dp)
                    )
                    val canOpenNotificationSettings =
                        !notificationEnabled || notificationPenalty > 0L
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = canOpenNotificationSettings) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                MediaSessionMonitorService.openSettings(context)
                            }
                            .padding(vertical = 4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Notifications,
                            contentDescription = null,
                            tint = if (notificationPenalty > 0L || (!notificationEnabled && mediaTracking)) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.watchdog_notification_title),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = when {
                                    notificationPenalty > 0L -> stringResource(
                                        R.string.watchdog_penalty_cooldown,
                                        countdownText(notificationPenalty)
                                    )
                                    !notificationEnabled && mediaTracking ->
                                        stringResource(R.string.watchdog_status_revoked)
                                    notificationEnabled && mediaTracking ->
                                        stringResource(R.string.watchdog_status_protected)
                                    notificationEnabled ->
                                        stringResource(R.string.watchdog_status_protected)
                                    else -> stringResource(R.string.watchdog_notification_idle)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val statusText = when {
                            notificationPenalty > 0L -> stringResource(
                                R.string.watchdog_penalty_cooldown,
                                countdownText(notificationPenalty)
                            )
                            !notificationEnabled && mediaTracking ->
                                stringResource(R.string.watchdog_status_revoked)
                            notificationEnabled -> stringResource(R.string.watchdog_status_protected)
                            else -> stringResource(R.string.watchdog_status_off)
                        }
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = when {
                                notificationPenalty > 0L || (!notificationEnabled && mediaTracking) ->
                                    MaterialTheme.colorScheme.errorContainer
                                notificationEnabled && mediaTracking ->
                                    MaterialTheme.colorScheme.primaryContainer
                                else -> MaterialTheme.colorScheme.surfaceVariant
                            }
                        ) {
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelSmall,
                                color = when {
                                    notificationPenalty > 0L || (!notificationEnabled && mediaTracking) ->
                                        MaterialTheme.colorScheme.onErrorContainer
                                    notificationEnabled && mediaTracking ->
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
