package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.outlined.AvTimer
import androidx.compose.material.icons.outlined.CheckCircleOutline
import androidx.compose.material.icons.outlined.LocalFireDepartment
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.FocusProfileRepository
import io.github.warleysr.dechainer.data.FocusSessionLogger
import io.github.warleysr.dechainer.models.AnalyticsRange
import io.github.warleysr.dechainer.models.ChartBucket
import io.github.warleysr.dechainer.models.FocusLogEntry
import io.github.warleysr.dechainer.models.FocusProfile
import io.github.warleysr.dechainer.models.HeatmapCell
import io.github.warleysr.dechainer.models.ProfileFocusSummary
import io.github.warleysr.dechainer.screens.common.ProfileIconBadge
import io.github.warleysr.dechainer.screens.common.formatClockTime
import io.github.warleysr.dechainer.screens.common.formatFocusMinutes
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private data class ProfileDetailState(
    val profile: FocusProfile,
    val summary: ProfileFocusSummary,
    val buckets: List<ChartBucket>,
    val heatmap: List<HeatmapCell>,
    val groupedLogs: List<Pair<String, List<FocusLogEntry>>>
)

@Composable
fun ProfileDetailScreen(
    profileId: String,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var selectedRange by remember { mutableStateOf(AnalyticsRange.DAYS_7) }
    var refreshTrigger by remember { mutableIntStateOf(0) }

    LifecycleResumeEffect(Unit) {
        refreshTrigger++
        onPauseOrDispose { }
    }

    val state by produceState<ProfileDetailState?>(null, profileId, selectedRange, refreshTrigger) {
        value = withContext(Dispatchers.IO) {
            val profile = FocusProfileRepository.getProfile(context, profileId) ?: FocusProfile(
                id = profileId,
                name = context.getString(R.string.focus_analytics_deleted_profile),
                colorHex = 0xFF64748BL,
                iconName = "timer"
            )
            val summary = FocusSessionLogger.getProfileSummary(context, profileId)
            val buckets = when (selectedRange) {
                AnalyticsRange.DAYS_7 -> FocusSessionLogger.getDailyBuckets(context, profileId, days = 7)
                AnalyticsRange.DAYS_30 -> FocusSessionLogger.getDailyBuckets(context, profileId, days = 30)
                AnalyticsRange.MONTHS_12 -> FocusSessionLogger.getMonthlyBuckets(context, profileId, months = 12)
            }
            val heatmap = FocusSessionLogger.getHeatmap(context, profileId, weeks = 12)
            val groupedLogs = FocusSessionLogger.getLogsGroupedByDate(context, profileId)
            ProfileDetailState(profile, summary, buckets, heatmap, groupedLogs)
        }
    }

    val data = state
    if (data == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    val accent = Color(data.profile.colorHex)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "header_kpis") {
            ProfileHeaderAndKpisCard(
                profile = data.profile,
                summary = data.summary,
                accent = accent
            )
        }

        item(key = "bar_chart") {
            FocusActivityChartCard(
                range = selectedRange,
                onSelectRange = { selectedRange = it },
                buckets = data.buckets,
                accent = accent
            )
        }

        item(key = "heatmap") {
            ConsistencyHeatmapCard(
                cells = data.heatmap,
                accent = accent
            )
        }

        item(key = "recent_header") {
            Text(
                text = stringResource(R.string.focus_analytics_recent_sessions),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        if (data.groupedLogs.isEmpty()) {
            item(key = "no_sessions") {
                DechainerCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.focus_analytics_no_sessions),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        } else {
            items(data.groupedLogs, key = { it.first }) { (isoDate, entries) ->
                SessionDateGroupCard(
                    isoDate = isoDate,
                    entries = entries,
                    accent = accent
                )
            }
        }
    }
}

@Composable
private fun ProfileHeaderAndKpisCard(
    profile: FocusProfile,
    summary: ProfileFocusSummary,
    accent: Color
) {
    DechainerCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProfileIconBadge(
                    iconName = profile.iconName,
                    colorHex = profile.colorHex,
                    size = 48.dp,
                    iconSize = 26.dp
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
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
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    KpiBox(
                        label = stringResource(R.string.focus_analytics_total_time),
                        value = formatFocusMinutes(summary.totalMinutes),
                        icon = Icons.Outlined.Schedule,
                        tint = accent,
                        modifier = Modifier.weight(1f)
                    )
                    KpiBox(
                        label = stringResource(R.string.focus_analytics_pomodoros),
                        value = summary.completedPomodoros.toString(),
                        icon = Icons.Outlined.CheckCircleOutline,
                        tint = accent,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    KpiBox(
                        label = stringResource(R.string.focus_analytics_avg_session),
                        value = formatFocusMinutes(summary.averageSessionMinutes),
                        icon = Icons.Outlined.AvTimer,
                        tint = accent,
                        modifier = Modifier.weight(1f)
                    )
                    KpiBox(
                        label = stringResource(R.string.focus_analytics_streak),
                        value = stringResource(R.string.focus_analytics_streak_days, summary.currentStreakDays),
                        icon = Icons.Outlined.LocalFireDepartment,
                        tint = accent,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun KpiBox(
    label: String,
    value: String,
    icon: ImageVector,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun FocusActivityChartCard(
    range: AnalyticsRange,
    onSelectRange: (AnalyticsRange) -> Unit,
    buckets: List<ChartBucket>,
    accent: Color
) {
    var selectedIndex by remember(range, buckets) { mutableStateOf<Int?>(null) }

    val maxActual = remember(buckets) { buckets.maxOfOrNull { it.minutes } ?: 0 }
    val chartMaxMinutes = remember(maxActual) {
        when {
            maxActual <= 0 -> 60
            maxActual < 60 -> ((maxActual + 14) / 15) * 15
            else -> ((maxActual + 59) / 60) * 60
        }.coerceAtLeast(15)
    }

    val selectedBucket = selectedIndex?.let { buckets.getOrNull(it) }
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    val zeroStubColor = MaterialTheme.colorScheme.surfaceContainerHighest

    DechainerCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.focus_analytics_activity_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (selectedBucket != null) {
                        "${selectedBucket.fullLabel} · ${formatFocusMinutes(selectedBucket.minutes)}"
                    } else {
                        stringResource(R.string.focus_analytics_tap_bar_hint)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selectedBucket != null) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = if (selectedBucket != null) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = range == AnalyticsRange.DAYS_7,
                    onClick = { onSelectRange(AnalyticsRange.DAYS_7) },
                    label = { Text(stringResource(R.string.focus_analytics_range_7d)) }
                )
                FilterChip(
                    selected = range == AnalyticsRange.DAYS_30,
                    onClick = { onSelectRange(AnalyticsRange.DAYS_30) },
                    label = { Text(stringResource(R.string.focus_analytics_range_30d)) }
                )
                FilterChip(
                    selected = range == AnalyticsRange.MONTHS_12,
                    onClick = { onSelectRange(AnalyticsRange.MONTHS_12) },
                    label = { Text(stringResource(R.string.focus_analytics_range_12m)) }
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(176.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                Column(
                    modifier = Modifier
                        .width(38.dp)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.End
                ) {
                    Text(
                        text = formatAxisMinutes(chartMaxMinutes),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = formatAxisMinutes(chartMaxMinutes / 2),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "0",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(Modifier.width(8.dp))

                Canvas(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .pointerInput(buckets) {
                            detectTapGestures { offset ->
                                if (buckets.isEmpty()) return@detectTapGestures
                                val slotWidth = size.width.toFloat() / buckets.size
                                val idx = (offset.x / slotWidth).toInt().coerceIn(0, buckets.lastIndex)
                                selectedIndex = if (selectedIndex == idx) null else idx
                            }
                        }
                ) {
                    val count = buckets.size
                    if (count == 0) return@Canvas

                    val topY = 4.dp.toPx()
                    val bottomY = size.height - 2.dp.toPx()
                    val midY = (topY + bottomY) / 2f

                    listOf(topY, midY, bottomY).forEach { y ->
                        drawLine(
                            color = gridColor,
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = 1.dp.toPx()
                        )
                    }

                    val slotWidth = size.width / count
                    val barFraction = when {
                        count <= 7 -> 0.55f
                        count <= 12 -> 0.60f
                        else -> 0.68f
                    }
                    val barWidth = (slotWidth * barFraction).coerceAtLeast(3.dp.toPx())
                    val corner = CornerRadius(barWidth.coerceAtMost(8.dp.toPx()) / 2f, barWidth.coerceAtMost(8.dp.toPx()) / 2f)
                    val usableHeight = (bottomY - topY).coerceAtLeast(1f)

                    buckets.forEachIndexed { index, bucket ->
                        val left = index * slotWidth + (slotWidth - barWidth) / 2f
                        val isSelected = selectedIndex == index
                        val fraction = (bucket.minutes.toFloat() / chartMaxMinutes.toFloat()).coerceIn(0f, 1f)
                        val barH = if (bucket.minutes <= 0) {
                            3.dp.toPx()
                        } else {
                            (usableHeight * fraction).coerceAtLeast(5.dp.toPx())
                        }
                        val barColor = when {
                            bucket.minutes <= 0 -> if (isSelected) accent.copy(alpha = 0.45f) else zeroStubColor
                            isSelected -> accent
                            selectedIndex != null -> accent.copy(alpha = 0.42f)
                            else -> accent.copy(alpha = 0.82f)
                        }
                        drawRoundRect(
                            color = barColor,
                            topLeft = Offset(left, bottomY - barH),
                            size = Size(barWidth, barH),
                            cornerRadius = corner
                        )
                    }
                }
            }

            // X-axis labels aligned with the Canvas area
            Row(modifier = Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(46.dp))
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    when (range) {
                        AnalyticsRange.DAYS_7 -> {
                            buckets.forEach { bucket ->
                                Text(
                                    text = bucket.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        AnalyticsRange.DAYS_30 -> {
                            val indices = listOf(0, 7, 14, 21, buckets.lastIndex).filter { it in buckets.indices }.distinct()
                            indices.forEach { idx ->
                                Text(
                                    text = buckets[idx].label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        AnalyticsRange.MONTHS_12 -> {
                            buckets.forEachIndexed { idx, bucket ->
                                Text(
                                    text = if (idx % 2 == 0) bucket.label.take(1) else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConsistencyHeatmapCard(
    cells: List<HeatmapCell>,
    accent: Color
) {
    var selectedCell by remember(cells) { mutableStateOf<HeatmapCell?>(null) }
    val emptyColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f)
    val dateFmt = remember { DateTimeFormatter.ofPattern("MMM d", Locale.getDefault()) }

    fun cellColor(level: Int): Color = when (level) {
        1 -> accent.copy(alpha = 0.25f)
        2 -> accent.copy(alpha = 0.48f)
        3 -> accent.copy(alpha = 0.74f)
        4 -> accent
        else -> emptyColor
    }

    val columns = remember(cells) { cells.chunked(7) }

    DechainerCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.focus_analytics_heatmap_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                selectedCell?.let { cell ->
                    Text(
                        text = "${cell.date.format(dateFmt)} · ${formatFocusMinutes(cell.minutes)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = accent,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                columns.forEach { week ->
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        week.forEach { cell ->
                            val isSelected = selectedCell?.date == cell.date
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(cellColor(cell.level))
                                    .then(
                                        if (isSelected) Modifier.border(
                                            1.5.dp,
                                            MaterialTheme.colorScheme.onSurface,
                                            RoundedCornerShape(3.dp)
                                        ) else Modifier
                                    )
                                    .clickable {
                                        selectedCell = if (isSelected) null else cell
                                    }
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.focus_analytics_heatmap_less),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(6.dp))
                (0..4).forEach { lvl ->
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 2.dp)
                            .size(11.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(cellColor(lvl))
                    )
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.focus_analytics_heatmap_more),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SessionDateGroupCard(
    isoDate: String,
    entries: List<FocusLogEntry>,
    accent: Color
) {
    val dateLabel = formatFriendlyIsoDate(isoDate)
    DechainerCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = dateLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold
            )
            entries.forEachIndexed { idx, entry ->
                if (idx > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${formatClockTime(entry.startEpochMs)} – ${formatClockTime(entry.endEpochMs)}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (entry.completedPomodoros > 0) {
                                stringResource(R.string.focus_completed_pomodoros_count, entry.completedPomodoros)
                            } else {
                                stringResource(R.string.focus_analytics_partial_block)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = formatFocusMinutes(entry.focusedMinutes),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = accent
                    )
                }
            }
        }
    }
}

private fun formatAxisMinutes(minutes: Int): String = when {
    minutes <= 0 -> "0"
    minutes % 60 == 0 -> "${minutes / 60}h"
    minutes > 60 -> "${minutes / 60}h${minutes % 60}"
    else -> "${minutes}m"
}

@Composable
private fun formatFriendlyIsoDate(isoDate: String): String {
    val parsed = runCatching { LocalDate.parse(isoDate) }.getOrNull() ?: return isoDate
    val today = LocalDate.now()
    return when (parsed) {
        today -> stringResource(R.string.focus_analytics_today)
        today.minusDays(1) -> stringResource(R.string.focus_analytics_yesterday)
        else -> parsed.format(DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault()))
    }
}
