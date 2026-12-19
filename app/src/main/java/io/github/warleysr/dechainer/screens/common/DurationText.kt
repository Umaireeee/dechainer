package io.github.warleysr.dechainer.screens.common

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.warleysr.dechainer.R

/** How [durationText] writes hours and minutes. */
enum class DurationStyle { FULL, SHORT, COMPACT }

/**
 * [minutes] as "1h 30min", "2h" or "45min" in the app's language ([DurationStyle.SHORT]: "1h 30m",
 * "45m"; [DurationStyle.COMPACT], for day chips: "1h30", "45m"). Units come from the string
 * resources so they're translated.
 */
@Composable
fun durationText(minutes: Long, style: DurationStyle = DurationStyle.FULL): String {
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h > 0 && m > 0 -> stringResource(
            when (style) {
                DurationStyle.FULL -> R.string.time_hours_minutes
                DurationStyle.SHORT -> R.string.time_hours_minutes_short
                DurationStyle.COMPACT -> R.string.time_hours_minutes_compact
            },
            h, m
        )
        h > 0 -> stringResource(R.string.time_hours, h)
        else -> stringResource(if (style == DurationStyle.FULL) R.string.time_minutes else R.string.time_minutes_short, m)
    }
}

/** Live countdown text from monotonic milliseconds, e.g. "1d 2h", "3h 12m", "4m 05s", "12s". */
@Composable
fun countdownText(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val days = totalSeconds / 86_400L
    val hours = (totalSeconds % 86_400L) / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return when {
        days > 0 -> stringResource(R.string.time_days_hours, days, hours)
        hours > 0 -> stringResource(R.string.time_hours_minutes, hours, minutes)
        minutes > 0 -> stringResource(R.string.time_minutes_seconds, minutes, seconds)
        else -> stringResource(R.string.time_seconds, seconds)
    }
}
