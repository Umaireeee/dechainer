package io.github.warleysr.dechainer.screens.common

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.FitnessCenter
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.SelfImprovement
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Work
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.FocusMode
import io.github.warleysr.dechainer.data.FocusProfileRepository
import io.github.warleysr.dechainer.models.AppItem
import io.github.warleysr.dechainer.models.FocusProfile
import io.github.warleysr.dechainer.notifications.FocusNotifier
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID

val FOCUS_PROFILE_COLORS: List<Long> = listOf(
    0xFF3B82F6L, // Blue
    0xFF8B5CF6L, // Violet
    0xFF10B981L, // Emerald
    0xFFF59E0BL, // Amber
    0xFFF43F5EL, // Rose
    0xFF06B6D4L, // Cyan
    0xFF6366F1L, // Indigo
    0xFF14B8A6L  // Teal
)

val FOCUS_PROFILE_ICONS: List<Pair<String, ImageVector>> = listOf(
    "school" to Icons.Outlined.School,
    "bolt" to Icons.Outlined.Bolt,
    "menu_book" to Icons.Outlined.MenuBook,
    "code" to Icons.Outlined.Code,
    "edit_note" to Icons.Outlined.EditNote,
    "fitness_center" to Icons.Outlined.FitnessCenter,
    "palette" to Icons.Outlined.Palette,
    "headphones" to Icons.Outlined.Headphones,
    "science" to Icons.Outlined.Science,
    "work" to Icons.Outlined.Work,
    "self_improvement" to Icons.Outlined.SelfImprovement,
    "timer" to Icons.Outlined.Timer
)

fun focusProfileIcon(name: String): ImageVector =
    FOCUS_PROFILE_ICONS.firstOrNull { it.first == name }?.second ?: Icons.Outlined.Timer

fun formatFocusMinutes(totalMinutes: Int): String {
    val safe = totalMinutes.coerceAtLeast(0)
    val h = safe / 60
    val m = safe % 60
    return when {
        h > 0 && m > 0 -> "${h}h ${m}m"
        h > 0 -> "${h}h"
        else -> "${m}m"
    }
}

fun formatClockTime(epochMs: Long): String {
    if (epochMs <= 0L) return ""
    return Instant.ofEpochMilli(epochMs)
        .atZone(ZoneId.systemDefault())
        .toLocalTime()
        .format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
}

fun formatTimerCountdown(millis: Long): String {
    val totalSeconds = ((millis.coerceAtLeast(0L) + 999L) / 1000L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) "%d:%02d:%02d".format(hours, minutes, seconds)
    else "%02d:%02d".format(minutes, seconds)
}

@Composable
fun ProfileIconBadge(
    iconName: String,
    colorHex: Long,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    iconSize: Dp = 24.dp
) {
    val accent = Color(colorHex)
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(13.dp))
            .background(accent.copy(alpha = 0.16f))
            .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(13.dp)),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = focusProfileIcon(iconName),
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(iconSize)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun StartFocusProfileSheet(
    profile: FocusProfile,
    onDismiss: () -> Unit,
    onStarted: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) FocusNotifier.showStatus(context) }

    var useEndTime by remember { mutableStateOf(false) }
    var durationMinutes by remember { mutableIntStateOf(60) }
    var workMinutes by remember { mutableIntStateOf(profile.defaultWorkMinutes) }
    var breakMinutes by remember { mutableIntStateOf(profile.defaultBreakMinutes) }

    val defaultEnd = remember {
        val now = LocalTime.now().plusHours(1)
        val roundedMin = ((now.minute + 4) / 5) * 5
        if (roundedMin >= 60) now.plusHours(1).withMinute(0) else now.withMinute(roundedMin)
    }
    val timePickerState = rememberTimePickerState(
        initialHour = defaultEnd.hour,
        initialMinute = defaultEnd.minute,
        is24Hour = DateFormat.is24HourFormat(context)
    )

    val zone = ZoneId.systemDefault()
    val nowZoned = ZonedDateTime.now(zone)
    val pickedDateTime = remember(timePickerState.hour, timePickerState.minute, useEndTime) {
        val targetToday = ZonedDateTime.of(
            LocalDate.now(zone),
            LocalTime.of(timePickerState.hour, timePickerState.minute),
            zone
        )
        if (targetToday.toInstant().toEpochMilli() <= System.currentTimeMillis() + 60_000L) {
            targetToday.plusDays(1)
        } else {
            targetToday
        }
    }
    val endTimeDurationMin = ((pickedDateTime.toInstant().toEpochMilli() - System.currentTimeMillis()) / 60_000L)
        .toInt()
        .coerceAtLeast(1)
    val isTomorrow = pickedDateTime.toLocalDate().isAfter(nowZoned.toLocalDate())

    val quickDurations = listOf(30, 60, 90, 120, 180, 240)
    val accent = Color(profile.colorHex)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProfileIconBadge(iconName = profile.iconName, colorHex = profile.colorHex)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(
                            R.string.focus_profile_allowed_count,
                            profile.whitelistedPackages.size
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !useEndTime,
                    onClick = { useEndTime = false },
                    label = { Text(stringResource(R.string.focus_start_mode_duration)) }
                )
                FilterChip(
                    selected = useEndTime,
                    onClick = { useEndTime = true },
                    label = { Text(stringResource(R.string.focus_start_mode_end_time)) }
                )
            }

            if (!useEndTime) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    quickDurations.forEach { mins ->
                        FilterChip(
                            selected = durationMinutes == mins,
                            onClick = { durationMinutes = mins },
                            label = { Text(formatFocusMinutes(mins)) }
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = formatFocusMinutes(durationMinutes),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        val endsAtPreview = formatClockTime(System.currentTimeMillis() + durationMinutes * 60_000L)
                        Text(
                            text = stringResource(R.string.focus_until_time, endsAtPreview),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FilledTonalIconButton(
                            onClick = { durationMinutes = (durationMinutes - 15).coerceAtLeast(5) }
                        ) {
                            Icon(Icons.Outlined.Remove, contentDescription = null)
                        }
                        Spacer(Modifier.width(8.dp))
                        FilledTonalIconButton(
                            onClick = { durationMinutes = (durationMinutes + 15).coerceAtMost(12 * 60) }
                        ) {
                            Icon(Icons.Outlined.Add, contentDescription = null)
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    TimeInput(state = timePickerState)
                }
                val endClockStr = formatClockTime(pickedDateTime.toInstant().toEpochMilli())
                val durStr = formatFocusMinutes(endTimeDurationMin)
                Text(
                    text = if (isTomorrow) {
                        stringResource(R.string.focus_until_tomorrow_summary, endClockStr, durStr)
                    } else {
                        stringResource(R.string.focus_until_today_summary, endClockStr, durStr)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium
                )
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.focus_start_pomodoro_tweak),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                MinuteStepperTile(
                    label = stringResource(R.string.focus_profile_work_label),
                    minutes = workMinutes,
                    onDecrement = { workMinutes = (workMinutes - 5).coerceAtLeast(FocusProfileRepository.WORK_MIN_MINUTES) },
                    onIncrement = { workMinutes = (workMinutes + 5).coerceAtMost(FocusProfileRepository.WORK_MAX_MINUTES) },
                    modifier = Modifier.weight(1f)
                )
                MinuteStepperTile(
                    label = stringResource(R.string.focus_profile_break_label),
                    minutes = breakMinutes,
                    onDecrement = {
                        val step = if (breakMinutes <= 5) 1 else 5
                        breakMinutes = (breakMinutes - step).coerceAtLeast(FocusProfileRepository.BREAK_MIN_MINUTES)
                    },
                    onIncrement = {
                        val step = if (breakMinutes < 5) 1 else 5
                        breakMinutes = (breakMinutes + step).coerceAtMost(FocusProfileRepository.BREAK_MAX_MINUTES)
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            Button(
                onClick = {
                    val started = if (useEndTime) {
                        FocusMode.startProfileSessionUntil(
                            context = context,
                            profile = profile,
                            endsAtWallMs = pickedDateTime.toInstant().toEpochMilli(),
                            workMinutesOverride = workMinutes,
                            breakMinutesOverride = breakMinutes
                        )
                    } else {
                        FocusMode.startProfileSession(
                            context = context,
                            profile = profile,
                            durationMillis = durationMinutes * 60_000L,
                            workMinutesOverride = workMinutes,
                            breakMinutesOverride = breakMinutes
                        )
                    }
                    if (started) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        onStarted()
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = accent,
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.focus_start),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun MinuteStepperTile(
    label: String,
    minutes: Int,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDecrement, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Remove, contentDescription = null, modifier = Modifier.size(16.dp))
                }
                Text(
                    text = "${minutes}m",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                IconButton(onClick = onIncrement, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExtendFocusSessionDialog(
    currentEndsAtWall: Long,
    onDismiss: () -> Unit,
    onExtend: (Long) -> Unit
) {
    val options = listOf(15, 30, 45, 60, 120)
    var selectedMinutes by remember { mutableIntStateOf(30) }
    val newEndStr = formatClockTime(currentEndsAtWall + selectedMinutes * 60_000L)

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Schedule, contentDescription = null) },
        title = { Text(stringResource(R.string.focus_extend_time)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    options.forEach { mins ->
                        FilterChip(
                            selected = selectedMinutes == mins,
                            onClick = { selectedMinutes = mins },
                            label = { Text("+${formatFocusMinutes(mins)}") }
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.focus_extend_preview, newEndStr),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        },
        confirmButton = {
            Button(onClick = { onExtend(selectedMinutes * 60_000L) }) {
                Text(stringResource(R.string.focus_extend_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FocusProfileEditorDialog(
    existing: FocusProfile?,
    apps: List<AppItem>,
    isLoadingApps: Boolean,
    isSessionActive: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onSave: (FocusProfile) -> Unit,
    onDelete: ((FocusProfile) -> Unit)?
) {
    var name by remember(existing) { mutableStateOf(existing?.name ?: "") }
    var colorHex by remember(existing) { mutableStateOf(existing?.colorHex ?: FOCUS_PROFILE_COLORS.first()) }
    var iconName by remember(existing) { mutableStateOf(existing?.iconName ?: FOCUS_PROFILE_ICONS.first().first) }
    var workMinutes by remember(existing) { mutableIntStateOf(existing?.defaultWorkMinutes ?: 25) }
    var breakMinutes by remember(existing) { mutableIntStateOf(existing?.defaultBreakMinutes ?: 5) }
    var whitelisted by remember(existing) { mutableStateOf(existing?.whitelistedPackages ?: emptySet()) }
    var breakWhitelisted by remember(existing) { mutableStateOf(existing?.breakWhitelistedPackages ?: emptySet()) }
    var blockEarlyCancel by remember(existing) { mutableStateOf(existing?.blockEarlyCancel ?: true) }

    var showMainPicker by remember { mutableStateOf(false) }
    var showBreakPicker by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (existing == null) R.string.focus_profile_new_title
                    else R.string.focus_profile_edit_title
                )
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (errorMessage != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.focus_profile_name_label)) },
                    placeholder = { Text(stringResource(R.string.focus_profile_name_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    text = stringResource(R.string.focus_profile_color_label),
                    style = MaterialTheme.typography.labelLarge
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    FOCUS_PROFILE_COLORS.forEach { hex ->
                        val selected = colorHex == hex
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(Color(hex))
                                .then(
                                    if (selected) Modifier.border(2.5.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                    else Modifier
                                )
                                .clickable { colorHex = hex },
                            contentAlignment = Alignment.Center
                        ) {
                            if (selected) {
                                Icon(
                                    Icons.Outlined.Check,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }

                Text(
                    text = stringResource(R.string.focus_profile_icon_label),
                    style = MaterialTheme.typography.labelLarge
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FOCUS_PROFILE_ICONS.forEach { (key, vector) ->
                        val selected = iconName == key
                        val tint = if (selected) Color(colorHex) else MaterialTheme.colorScheme.onSurfaceVariant
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) Color(colorHex).copy(alpha = 0.16f)
                            else MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = if (selected) BorderStroke(1.5.dp, Color(colorHex)) else null,
                            modifier = Modifier
                                .size(40.dp)
                                .clickable { iconName = key }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(vector, contentDescription = key, tint = tint, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MinuteStepperTile(
                        label = stringResource(R.string.focus_profile_work_label),
                        minutes = workMinutes,
                        onDecrement = { workMinutes = (workMinutes - 5).coerceAtLeast(FocusProfileRepository.WORK_MIN_MINUTES) },
                        onIncrement = { workMinutes = (workMinutes + 5).coerceAtMost(FocusProfileRepository.WORK_MAX_MINUTES) },
                        modifier = Modifier.weight(1f)
                    )
                    MinuteStepperTile(
                        label = stringResource(R.string.focus_profile_break_label),
                        minutes = breakMinutes,
                        onDecrement = {
                            val step = if (breakMinutes <= 5) 1 else 5
                            breakMinutes = (breakMinutes - step).coerceAtLeast(FocusProfileRepository.BREAK_MIN_MINUTES)
                        },
                        onIncrement = {
                            val step = if (breakMinutes < 5) 1 else 5
                            breakMinutes = (breakMinutes + step).coerceAtMost(FocusProfileRepository.BREAK_MAX_MINUTES)
                        },
                        modifier = Modifier.weight(1f)
                    )
                }

                OutlinedButton(
                    onClick = { showMainPicker = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Outlined.Apps, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(
                            R.string.focus_profile_whitelist_button,
                            whitelisted.size
                        )
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(
                        onClick = { showBreakPicker = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Outlined.Apps, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(
                                R.string.focus_profile_break_whitelist_button,
                                breakWhitelisted.size
                            )
                        )
                    }
                    Text(
                        text = stringResource(R.string.focus_profile_break_whitelist_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = stringResource(R.string.focus_profile_block_early_cancel),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = stringResource(R.string.focus_profile_block_early_cancel_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = blockEarlyCancel,
                        onCheckedChange = { blockEarlyCancel = it }
                    )
                }

                if (existing != null && onDelete != null) {
                    TextButton(
                        onClick = { confirmDelete = true },
                        enabled = !isSessionActive,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Icon(Icons.Outlined.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.focus_profile_delete))
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val result = FocusProfile(
                        id = existing?.id ?: UUID.randomUUID().toString(),
                        name = name.trim().ifEmpty { "Focus" },
                        colorHex = colorHex,
                        iconName = iconName,
                        whitelistedPackages = whitelisted,
                        defaultWorkMinutes = workMinutes,
                        defaultBreakMinutes = breakMinutes,
                        breakWhitelistedPackages = breakWhitelisted,
                        blockEarlyCancel = blockEarlyCancel
                    )
                    onSave(result)
                }
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )

    if (showMainPicker) {
        AppPickerDialog(
            apps = apps,
            isLoading = isLoadingApps,
            isSelected = { it in whitelisted },
            onToggle = { pkg ->
                whitelisted = if (pkg in whitelisted) whitelisted - pkg else whitelisted + pkg
            },
            onDismiss = { showMainPicker = false }
        )
    }

    if (showBreakPicker) {
        AppPickerDialog(
            apps = apps,
            isLoading = isLoadingApps,
            isSelected = { it in breakWhitelisted },
            onToggle = { pkg ->
                breakWhitelisted = if (pkg in breakWhitelisted) breakWhitelisted - pkg else breakWhitelisted + pkg
            },
            onDismiss = { showBreakPicker = false }
        )
    }

    if (confirmDelete && existing != null && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.focus_profile_delete_confirm_title)) },
            text = { Text(stringResource(R.string.focus_profile_delete_confirm_text, existing.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        onDelete(existing)
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.focus_profile_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

@Composable
fun CompactActiveProfileCard(
    status: FocusMode.Status,
    onChanged: () -> Unit,
    onRequestExtend: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val accent = Color(status.profileColorHex ?: 0xFF3B82F6L)
    val isBreak = status.phase == FocusMode.Phase.SHORT_BREAK || status.phase == FocusMode.Phase.LONG_BREAK
    val ringColor = if (isBreak) Color(0xFF10B981L) else accent
    val fraction = if (status.phaseDurationMillis > 0L) {
        (status.remainingMillis.toFloat() / status.phaseDurationMillis.toFloat()).coerceIn(0f, 1f)
    } else 0f

    val phaseLabel = when (status.phase) {
        FocusMode.Phase.FOCUS -> stringResource(R.string.focus_phase_work_num, status.completedFocus + 1)
        FocusMode.Phase.SHORT_BREAK, FocusMode.Phase.LONG_BREAK -> stringResource(R.string.focus_phase_short_break)
        FocusMode.Phase.WAITING -> stringResource(R.string.focus_phase_waiting)
    }
    val untilStr = formatClockTime(status.sessionEndsAtWall)

    DechainerCard(modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(72.dp)) {
                CircularProgressIndicator(
                    progress = { fraction },
                    strokeWidth = 5.dp,
                    color = ringColor,
                    trackColor = ringColor.copy(alpha = 0.16f),
                    modifier = Modifier.fillMaxSize()
                )
                Text(
                    text = formatTimerCountdown(status.remainingMillis),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = status.profileName.orEmpty(),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (status.blockEarlyCancel) {
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            Icons.Outlined.Lock,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
                Text(
                    text = if (status.paused) "$phaseLabel · ${stringResource(R.string.tile_focus_paused)}" else phaseLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = ringColor,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = stringResource(R.string.focus_until_time, untilStr),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (status.paused) {
                FilledIconButton(
                    onClick = {
                        FocusMode.resume(context)
                        onChanged()
                    },
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = accent)
                ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = stringResource(R.string.focus_resume))
                }
            } else if (isBreak) {
                FilledIconButton(
                    onClick = {
                        FocusMode.skipBreak(context)
                        onChanged()
                    },
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = accent)
                ) {
                    Icon(Icons.Outlined.SkipNext, contentDescription = stringResource(R.string.focus_skip_break))
                }
            } else {
                FilledTonalIconButton(
                    onClick = {
                        FocusMode.pause(context, releaseApps = false)
                        onChanged()
                    }
                ) {
                    Icon(Icons.Outlined.Pause, contentDescription = stringResource(R.string.focus_pause))
                }
            }
            Spacer(Modifier.width(6.dp))
            FilledTonalIconButton(onClick = onRequestExtend) {
                Icon(Icons.Outlined.Add, contentDescription = stringResource(R.string.focus_extend_time))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickFocusProfilePickerSheet(
    profiles: List<FocusProfile>,
    onSelect: (FocusProfile) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.focus_pick_profile_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.focus_pick_profile_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            if (profiles.isEmpty()) {
                Text(
                    text = stringResource(R.string.focus_profiles_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                profiles.forEach { profile ->
                    DechainerCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(profile) }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ProfileIconBadge(iconName = profile.iconName, colorHex = profile.colorHex)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = profile.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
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
                            Icon(
                                Icons.Outlined.PlayArrow,
                                contentDescription = null,
                                tint = Color(profile.colorHex)
                            )
                        }
                    }
                }
            }
        }
    }
}
