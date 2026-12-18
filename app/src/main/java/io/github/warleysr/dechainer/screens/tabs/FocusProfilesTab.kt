package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.data.DeviceOwnerRepository
import io.github.warleysr.dechainer.data.FocusMode
import io.github.warleysr.dechainer.data.FocusProfileRepository
import io.github.warleysr.dechainer.data.FocusSessionLogger
import io.github.warleysr.dechainer.data.PermanentRestrictionsManager
import io.github.warleysr.dechainer.models.AppItem
import io.github.warleysr.dechainer.models.FocusProfile
import io.github.warleysr.dechainer.models.ProfileFocusSummary
import io.github.warleysr.dechainer.screens.common.ExtendFocusSessionDialog
import io.github.warleysr.dechainer.screens.common.FocusProfileEditorDialog
import io.github.warleysr.dechainer.screens.common.FocusSessionCard
import io.github.warleysr.dechainer.screens.common.ProfileIconBadge
import io.github.warleysr.dechainer.screens.common.RecoveryGateDialog
import io.github.warleysr.dechainer.screens.common.StartFocusProfileSheet
import io.github.warleysr.dechainer.screens.common.formatClockTime
import io.github.warleysr.dechainer.screens.common.formatFocusMinutes
import io.github.warleysr.dechainer.screens.common.formatTimerCountdown
import io.github.warleysr.dechainer.screens.common.rememberRecoveryGate
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import io.github.warleysr.dechainer.ui.theme.SettingsGroupDivider
import io.github.warleysr.dechainer.ui.theme.SettingsGroupItem
import io.github.warleysr.dechainer.ui.theme.SettingsItemTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun FocusProfilesTab() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val recoveryGate = rememberRecoveryGate(PermanentRestrictionsManager.KEY_FOCUS_MODE)

    var profiles by remember { mutableStateOf(FocusProfileRepository.getProfiles(context)) }
    var status by remember { mutableStateOf(FocusMode.getStatus(context)) }
    var summaries by remember { mutableStateOf<Map<String, ProfileFocusSummary>>(emptyMap()) }
    var soundEnabled by remember { mutableStateOf(FocusMode.isSoundEnabled(context)) }
    var vibrationEnabled by remember { mutableStateOf(FocusMode.isVibrationEnabled(context)) }

    var apps by remember { mutableStateOf<List<AppItem>>(emptyList()) }
    var isLoadingApps by remember { mutableStateOf(false) }

    var profileToStart by remember { mutableStateOf<FocusProfile?>(null) }
    var editingProfile by remember { mutableStateOf<FocusProfile?>(null) }
    var creatingNew by remember { mutableStateOf(false) }
    var editorError by remember { mutableStateOf<String?>(null) }
    var showingExtendDialog by remember { mutableStateOf(false) }

    val isDeviceOwner = remember { DeviceOwnerRepository.isDeviceOwner() }

    fun refreshData() {
        val loadedProfiles = FocusProfileRepository.getProfiles(context)
        profiles = loadedProfiles
        status = FocusMode.getStatus(context)
        summaries = loadedProfiles.associate { p ->
            p.id to FocusSessionLogger.getProfileSummary(context, p.id)
        }
    }

    fun ensureAppsLoaded() {
        if (apps.isNotEmpty() || isLoadingApps) return
        scope.launch {
            isLoadingApps = true
            apps = withContext(Dispatchers.IO) { AppRepository.getApps() }
            isLoadingApps = false
        }
    }

    LifecycleResumeEffect(Unit) {
        FocusMode.syncIfDue(context)
        refreshData()
        onPauseOrDispose { }
    }

    LaunchedEffect(Unit) {
        summaries = profiles.associate { p ->
            p.id to FocusSessionLogger.getProfileSummary(context, p.id)
        }
        while (true) {
            val prevCompleted = status?.completedFocus ?: -1
            val prevActive = status != null
            FocusMode.syncIfDue(context)
            val nextStatus = FocusMode.getStatus(context)
            status = nextStatus
            if ((nextStatus == null && prevActive) ||
                (nextStatus != null && nextStatus.completedFocus != prevCompleted)
            ) {
                summaries = profiles.associate { p ->
                    p.id to FocusSessionLogger.getProfileSummary(context, p.id)
                }
            }
            delay(1000L)
        }
    }

    val currentStatus = status
    val isProfileSessionActive = currentStatus?.isProfileSession == true

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (currentStatus != null && currentStatus.isProfileSession) {
                item(key = "active_profile_session") {
                    ActiveProfileSessionCard(
                        status = currentStatus,
                        onChanged = { refreshData() },
                        onRequestExtend = { showingExtendDialog = true }
                    )
                }
            } else if (currentStatus != null) {
                item(key = "active_legacy_session") {
                    FocusSessionCard(
                        status = currentStatus,
                        gate = recoveryGate,
                        onChanged = { refreshData() }
                    )
                }
            } else if (!isDeviceOwner) {
                item(key = "do_notice") {
                    DechainerCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Outlined.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = stringResource(R.string.focus_requires_device_owner),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            item(key = "profiles_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.focus_profiles_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    FilledTonalButton(
                        onClick = {
                            ensureAppsLoaded()
                            editorError = null
                            editingProfile = null
                            creatingNew = true
                        }
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.focus_profile_new_button))
                    }
                }
            }

            if (profiles.isEmpty()) {
                item(key = "empty_profiles") {
                    DechainerCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.focus_profiles_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            } else {
                items(profiles, key = { it.id }) { profile ->
                    val summary = summaries[profile.id]
                    FocusProfileCard(
                        profile = profile,
                        totalMinutes = summary?.totalMinutes ?: 0,
                        canStart = currentStatus == null,
                        onStart = { profileToStart = profile },
                        onEdit = {
                            ensureAppsLoaded()
                            editorError = null
                            creatingNew = false
                            editingProfile = profile
                        }
                    )
                }
            }

            item(key = "alert_settings") {
                DechainerCard(modifier = Modifier.fillMaxWidth()) {
                    SettingsGroupItem(
                        icon = Icons.Outlined.NotificationsActive,
                        headline = { SettingsItemTitle(stringResource(R.string.focus_sound)) },
                        supportingText = stringResource(R.string.focus_sound_desc),
                        trailingContent = {
                            Switch(
                                checked = soundEnabled,
                                onCheckedChange = {
                                    soundEnabled = it
                                    FocusMode.setSoundEnabled(context, it)
                                }
                            )
                        }
                    )
                    SettingsGroupDivider()
                    SettingsGroupItem(
                        icon = Icons.Outlined.Vibration,
                        headline = { SettingsItemTitle(stringResource(R.string.focus_vibration)) },
                        supportingText = stringResource(R.string.focus_vibration_desc),
                        trailingContent = {
                            Switch(
                                checked = vibrationEnabled,
                                onCheckedChange = {
                                    vibrationEnabled = it
                                    FocusMode.setVibrationEnabled(context, it)
                                }
                            )
                        }
                    )
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }

    profileToStart?.let { profile ->
        StartFocusProfileSheet(
            profile = profile,
            onDismiss = { profileToStart = null },
            onStarted = {
                profileToStart = null
                refreshData()
            }
        )
    }

    if (creatingNew || editingProfile != null) {
        FocusProfileEditorDialog(
            existing = if (creatingNew) null else editingProfile,
            apps = apps,
            isLoadingApps = isLoadingApps,
            isSessionActive = isProfileSessionActive,
            errorMessage = editorError,
            onDismiss = {
                creatingNew = false
                editingProfile = null
                editorError = null
            },
            onSave = { updated ->
                when (val result = FocusProfileRepository.saveProfile(context, updated)) {
                    FocusProfileRepository.MutationResult.Success -> {
                        creatingNew = false
                        editingProfile = null
                        editorError = null
                        refreshData()
                    }
                    is FocusProfileRepository.MutationResult.Blocked -> {
                        editorError = result.reason
                    }
                }
            },
            onDelete = if (creatingNew) null else { toDelete ->
                when (val result = FocusProfileRepository.deleteProfile(context, toDelete.id)) {
                    FocusProfileRepository.MutationResult.Success -> {
                        editingProfile = null
                        editorError = null
                        refreshData()
                    }
                    is FocusProfileRepository.MutationResult.Blocked -> {
                        editorError = result.reason
                        scope.launch { snackbarHostState.showSnackbar(result.reason) }
                    }
                }
            }
        )
    }

    if (showingExtendDialog && currentStatus != null && currentStatus.isProfileSession) {
        ExtendFocusSessionDialog(
            currentEndsAtWall = currentStatus.sessionEndsAtWall,
            onDismiss = { showingExtendDialog = false },
            onExtend = { extraMs ->
                FocusMode.extendSession(context, extraMs)
                showingExtendDialog = false
                refreshData()
            }
        )
    }

    RecoveryGateDialog(recoveryGate)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveProfileSessionCard(
    status: FocusMode.Status,
    onChanged: () -> Unit,
    onRequestExtend: () -> Unit
) {
    val context = LocalContext.current
    val accent = Color(status.profileColorHex ?: 0xFF3B82F6L)
    val isBreak = status.phase == FocusMode.Phase.SHORT_BREAK || status.phase == FocusMode.Phase.LONG_BREAK
    val ringColor = if (isBreak) Color(0xFF10B981L) else accent
    val fraction = if (status.phaseDurationMillis > 0L) {
        (status.remainingMillis.toFloat() / status.phaseDurationMillis.toFloat()).coerceIn(0f, 1f)
    } else 0f

    val phaseTitle = when (status.phase) {
        FocusMode.Phase.FOCUS -> stringResource(R.string.focus_phase_work_num, status.completedFocus + 1)
        FocusMode.Phase.SHORT_BREAK, FocusMode.Phase.LONG_BREAK -> stringResource(R.string.focus_phase_short_break)
        FocusMode.Phase.WAITING -> stringResource(R.string.focus_phase_waiting)
    }
    val endClock = formatClockTime(status.sessionEndsAtWall)

    DechainerCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    ProfileIconBadge(
                        iconName = status.profileIconName ?: "timer",
                        colorHex = status.profileColorHex ?: 0xFF3B82F6L,
                        size = 40.dp,
                        iconSize = 22.dp
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            text = status.profileName.orEmpty(),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (status.paused) "$phaseTitle · ${stringResource(R.string.tile_focus_paused)}" else phaseTitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = ringColor,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = accent.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.28f))
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        if (status.blockEarlyCancel) {
                            Icon(
                                Icons.Outlined.Lock,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(
                            text = stringResource(R.string.focus_until_time, endClock),
                            style = MaterialTheme.typography.labelMedium,
                            color = accent,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            Spacer(Modifier.height(18.dp))

            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(204.dp)) {
                CircularProgressIndicator(
                    progress = { fraction },
                    strokeWidth = 10.dp,
                    color = ringColor,
                    trackColor = ringColor.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxSize()
                )
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = formatTimerCountdown(status.remainingMillis),
                        style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            R.string.focus_session_left,
                            formatFocusMinutes(((status.sessionRemainingMillis + 59_999L) / 60_000L).toInt())
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            Text(
                text = stringResource(R.string.focus_completed_pomodoros_count, status.completedFocus),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(14.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                when {
                    status.phase == FocusMode.Phase.WAITING -> {
                        Button(
                            onClick = {
                                FocusMode.startFocus(context)
                                onChanged()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White)
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.focus_start_next_cycle))
                        }
                    }
                    status.paused -> {
                        Button(
                            onClick = {
                                FocusMode.resume(context)
                                onChanged()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White)
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.focus_resume))
                        }
                    }
                    isBreak -> {
                        Button(
                            onClick = {
                                FocusMode.skipBreak(context)
                                onChanged()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White)
                        ) {
                            Icon(Icons.Outlined.SkipNext, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.focus_skip_break))
                        }
                    }
                    else -> {
                        OutlinedButton(
                            onClick = {
                                FocusMode.pause(context, releaseApps = false)
                                onChanged()
                            }
                        ) {
                            Icon(Icons.Outlined.Pause, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.focus_pause))
                        }
                    }
                }

                FilledTonalButton(onClick = onRequestExtend) {
                    Icon(Icons.Outlined.Schedule, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.focus_extend_time))
                }

                if (!status.blockEarlyCancel) {
                    OutlinedButton(
                        onClick = {
                            FocusMode.tryStop(context)
                            onChanged()
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Icon(Icons.Outlined.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.focus_end_session))
                    }
                }
            }

            if (status.blockEarlyCancel) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.focus_early_cancel_locked_hint, endClock),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun FocusProfileCard(
    profile: FocusProfile,
    totalMinutes: Int,
    canStart: Boolean,
    onStart: () -> Unit,
    onEdit: () -> Unit
) {
    val accent = Color(profile.colorHex)
    DechainerCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ProfileIconBadge(iconName = profile.iconName, colorHex = profile.colorHex)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = profile.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (profile.blockEarlyCancel) {
                            Spacer(Modifier.width(6.dp))
                            Icon(
                                Icons.Outlined.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                    Text(
                        text = stringResource(
                            R.string.focus_profile_ratio_and_apps,
                            profile.defaultWorkMinutes,
                            profile.defaultBreakMinutes,
                            profile.whitelistedPackages.size
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Surface(
                    shape = RoundedCornerShape(50),
                    color = accent.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = formatFocusMinutes(totalMinutes),
                        style = MaterialTheme.typography.labelMedium,
                        color = accent,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onEdit,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.focus_profile_edit_button))
                }
                Button(
                    onClick = onStart,
                    enabled = canStart,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accent,
                        contentColor = Color.White
                    ),
                    modifier = Modifier.weight(1.4f)
                ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.focus_profile_start_button))
                }
            }
        }
    }
}
