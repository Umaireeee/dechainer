package io.github.warleysr.dechainer.screens.tabs

import android.content.Intent
import android.net.Uri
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
import androidx.compose.material.icons.outlined.Badge
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.screens.common.PendingUnlockInlineRow
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.ui.theme.SettingsGroupDivider
import io.github.warleysr.dechainer.ui.theme.SettingsGroupItem
import io.github.warleysr.dechainer.ui.theme.SettingsItemTitle
import io.github.warleysr.dechainer.viewmodels.DeviceOwnerViewModel
import io.github.warleysr.dechainer.viewmodels.NavigationViewModel
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

@Composable
fun DeviceOwnerAppearanceScreen(
    viewModel: DeviceOwnerViewModel = viewModel(),
    navViewModel: NavigationViewModel = viewModel()
) {
    val context = LocalContext.current
    val recoveryGate = rememberRecoveryGate()
    val haptics = LocalHapticFeedback.current
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose { }
    }

    val isOwner = viewModel.isDeviceOwner()
    val ownerColor = if (isOwner) Color(0xFF1F8A4C) else MaterialTheme.colorScheme.error
    val chevron: @Composable () -> Unit = {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
        )
    }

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
                    navViewModel.navigateTo("setup_device_owner")
                }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Outlined.Badge,
                    contentDescription = null,
                    tint = ownerColor
                )
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.device_owner_state),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.device_owner_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(50),
                    color = ownerColor.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = stringResource(if (isOwner) R.string.granted else R.string.not_granted),
                        style = MaterialTheme.typography.labelMedium,
                        color = ownerColor,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        }

        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            SettingsGroupItem(
                icon = Icons.Outlined.Info,
                headline = { SettingsItemTitle(stringResource(R.string.open_app_info)) },
                supportingText = stringResource(R.string.open_app_info_desc),
                trailingContent = chevron,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}")
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { context.startActivity(intent) }
                }
            )
            if (isOwner) {
                SettingsGroupDivider()
                SettingsGroupItem(
                    icon = Icons.Outlined.Lock,
                    headline = { SettingsItemTitle(stringResource(R.string.remove_device_owner_standard)) },
                    supportingText = stringResource(R.string.remove_device_owner_standard_desc),
                    trailingContent = chevron,
                    iconTint = MaterialTheme.colorScheme.error,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        recoveryGate.change(
                            loosening = true,
                            actionType = LockPolicyEngine.ACTION_REMOVE_DEVICE_OWNER,
                            targetKey = context.packageName,
                            label = context.getString(R.string.remove_device_owner_standard),
                            payload = null
                        ) {
                            viewModel.processDeviceOwnerPrivileges(remove = true)
                        }
                    }
                )
                PendingUnlockInlineRow(
                    actionType = LockPolicyEngine.ACTION_REMOVE_DEVICE_OWNER,
                    targetKey = context.packageName
                )
            }
        }

        Text(
            text = stringResource(R.string.appearance_settings),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        AppearanceSettingsContent()
    }

    RecoveryGateDialog(recoveryGate)
}
