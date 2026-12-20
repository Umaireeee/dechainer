package io.github.warleysr.dechainer.screens.common

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.warleysr.dechainer.R

private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 60 * MINUTE_MS
private const val DAY_MS = 24 * HOUR_MS

val GLOBAL_DELAY_PRESETS: List<Long> = listOf(
    5 * MINUTE_MS,
    15 * MINUTE_MS,
    HOUR_MS,
    6 * HOUR_MS,
    12 * HOUR_MS,
    DAY_MS,
    3 * DAY_MS
)

val AUTO_RELOCK_PRESETS: List<Long> = listOf(
    15 * MINUTE_MS,
    30 * MINUTE_MS,
    HOUR_MS,
    3 * HOUR_MS,
    6 * HOUR_MS,
    12 * HOUR_MS,
    DAY_MS
)

fun formatDurationMsShort(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val days = totalSeconds / 86_400L
    val hours = (totalSeconds % 86_400L) / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return buildList {
        if (days > 0) add("${days}d")
        if (hours > 0) add("${hours}h")
        if (minutes > 0) add("${minutes}m")
        if (days == 0L && hours == 0L && minutes == 0L) add("${seconds}s")
    }.joinToString(" ")
}

@Composable
fun DurationPickerDialog(
    title: String,
    initialMs: Long,
    minMs: Long,
    maxMs: Long,
    presets: List<Long>,
    onDismiss: () -> Unit,
    onConfirm: (Long) -> Unit
) {
    val clampedInitial = initialMs.coerceIn(minMs, maxMs)
    var days by remember {
        mutableIntStateOf((clampedInitial / DAY_MS).toInt())
    }
    var hours by remember {
        mutableIntStateOf(((clampedInitial % DAY_MS) / HOUR_MS).toInt())
    }
    var minutes by remember {
        mutableIntStateOf(((clampedInitial % HOUR_MS) / MINUTE_MS).toInt())
    }
    val totalMs = days * DAY_MS + hours * HOUR_MS + minutes * MINUTE_MS
    val valid = totalMs in minMs..maxMs
    val maxDays = (maxMs / DAY_MS).toInt().coerceAtLeast(0)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    presets.distinct().forEach { preset ->
                        FilterChip(
                            selected = totalMs == preset,
                            onClick = {
                                days = (preset / DAY_MS).toInt()
                                hours = ((preset % DAY_MS) / HOUR_MS).toInt()
                                minutes = ((preset % HOUR_MS) / MINUTE_MS).toInt()
                            },
                            label = { Text(formatDurationMsShort(preset)) }
                        )
                    }
                }

                Spacer(Modifier.height(2.dp))

                DurationStepper(
                    label = stringResource(R.string.duration_days),
                    value = days,
                    range = 0..maxDays,
                    onChange = { days = it }
                )
                DurationStepper(
                    label = stringResource(R.string.duration_hours),
                    value = hours,
                    range = 0..23,
                    onChange = { hours = it }
                )
                DurationStepper(
                    label = stringResource(R.string.duration_minutes),
                    value = minutes,
                    range = 0..59,
                    onChange = { minutes = it }
                )

                Text(
                    text = formatDurationMsShort(totalMs),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (valid) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    textAlign = TextAlign.Center
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = { onConfirm(totalMs) }
            ) {
                Text(stringResource(R.string.confirm))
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
private fun DurationStepper(
    label: String,
    value: Int,
    range: IntRange,
    onChange: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f)
        )
        IconButton(
            onClick = { if (value > range.first) onChange(value - 1) },
            enabled = value > range.first
        ) {
            Icon(Icons.Default.Remove, contentDescription = null)
        }
        Text(
            text = value.toString().padStart(2, '0'),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(min = 36.dp)
        )
        IconButton(
            onClick = { if (value < range.last) onChange(value + 1) },
            enabled = value < range.last
        ) {
            Icon(Icons.Default.Add, contentDescription = null)
        }
    }
}
