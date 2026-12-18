package io.github.warleysr.dechainer.screens.tabs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.FocusProfileRepository
import io.github.warleysr.dechainer.data.FocusSessionLogger
import io.github.warleysr.dechainer.models.FocusProfile
import io.github.warleysr.dechainer.models.OverallFocusSummary
import io.github.warleysr.dechainer.models.ProfileFocusSummary
import io.github.warleysr.dechainer.screens.common.ProfileIconBadge
import io.github.warleysr.dechainer.screens.common.formatFocusMinutes
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class ProfileSort {
    RECENT,
    TOTAL_TIME
}

private data class ProfileAnalyticsItem(
    val profile: FocusProfile,
    val summary: ProfileFocusSummary,
    val isDeleted: Boolean
)

private data class AnalyticsOverviewState(
    val overall: OverallFocusSummary,
    val items: List<ProfileAnalyticsItem>
)

@Composable
fun ProfileAnalyticsTab(
    onOpenProfile: (String) -> Unit
) {
    val context = LocalContext.current
    var sortMode by remember { mutableStateOf(ProfileSort.RECENT) }
    var refreshTrigger by remember { mutableIntStateOf(0) }

    LifecycleResumeEffect(Unit) {
        refreshTrigger++
        onPauseOrDispose { }
    }

    val state by produceState<AnalyticsOverviewState?>(null, refreshTrigger) {
        value = withContext(Dispatchers.IO) {
            val overall = FocusSessionLogger.getOverallSummary(context)
            val profiles = FocusProfileRepository.getProfiles(context)
            val profileById = profiles.associateBy { it.id }
            val allLogs = FocusSessionLogger.getAllLogs(context)
            val orphanedIds = allLogs.map { it.profileId }.distinct().filter { it !in profileById }

            val activeItems = profiles.map { profile ->
                ProfileAnalyticsItem(
                    profile = profile,
                    summary = FocusSessionLogger.getProfileSummary(context, profile.id),
                    isDeleted = false
                )
            }
            val orphanedItems = orphanedIds.map { orphanId ->
                ProfileAnalyticsItem(
                    profile = FocusProfile(
                        id = orphanId,
                        name = context.getString(R.string.focus_analytics_deleted_profile),
                        colorHex = 0xFF64748BL,
                        iconName = "timer"
                    ),
                    summary = FocusSessionLogger.getProfileSummary(context, orphanId),
                    isDeleted = true
                )
            }
            AnalyticsOverviewState(overall = overall, items = activeItems + orphanedItems)
        }
    }

    val data = state
    if (data == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    val sortedItems = remember(data.items, sortMode) {
        when (sortMode) {
            ProfileSort.RECENT -> data.items.sortedWith(
                compareByDescending<ProfileAnalyticsItem> { it.summary.lastSessionEpochMs }
                    .thenByDescending { it.summary.totalMinutes }
                    .thenBy { it.profile.name.lowercase() }
            )
            ProfileSort.TOTAL_TIME -> data.items.sortedWith(
                compareByDescending<ProfileAnalyticsItem> { it.summary.totalMinutes }
                    .thenByDescending { it.summary.lastSessionEpochMs }
                    .thenBy { it.profile.name.lowercase() }
            )
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "overall_summary") {
            OverallFocusCard(data.overall)
        }

        item(key = "profiles_sort_header") {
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
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = sortMode == ProfileSort.RECENT,
                        onClick = { sortMode = ProfileSort.RECENT },
                        label = { Text(stringResource(R.string.focus_analytics_sort_recent)) }
                    )
                    FilterChip(
                        selected = sortMode == ProfileSort.TOTAL_TIME,
                        onClick = { sortMode = ProfileSort.TOTAL_TIME },
                        label = { Text(stringResource(R.string.focus_analytics_sort_total)) }
                    )
                }
            }
        }

        items(sortedItems, key = { it.profile.id }) { item ->
            ProfileSummaryRowCard(
                item = item,
                onClick = { onOpenProfile(item.profile.id) }
            )
        }

        if (data.overall.allTimeMinutes == 0) {
            item(key = "no_logs_hint") {
                DechainerCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.focus_analytics_empty_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun OverallFocusCard(overall: OverallFocusSummary) {
    DechainerCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.focus_analytics_overall_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(
                        R.string.focus_completed_pomodoros_count,
                        overall.allTimePomodoros
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Max),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AnalyticsMetricBox(
                    label = stringResource(R.string.focus_analytics_today),
                    value = formatFocusMinutes(overall.todayMinutes),
                    icon = Icons.Outlined.Today,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
                AnalyticsMetricBox(
                    label = stringResource(R.string.focus_analytics_this_week),
                    value = formatFocusMinutes(overall.weekMinutes),
                    icon = Icons.Outlined.CalendarToday,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
                AnalyticsMetricBox(
                    label = stringResource(R.string.focus_analytics_all_time),
                    value = formatFocusMinutes(overall.allTimeMinutes),
                    icon = Icons.Outlined.History,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
            }
        }
    }
}

@Composable
private fun AnalyticsMetricBox(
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
        Column(modifier = Modifier.padding(10.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.height(6.dp))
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

@Composable
private fun ProfileSummaryRowCard(
    item: ProfileAnalyticsItem,
    onClick: () -> Unit
) {
    val accent = Color(item.profile.colorHex)
    DechainerCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ProfileIconBadge(
                iconName = item.profile.iconName,
                colorHex = item.profile.colorHex
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.profile.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(
                        R.string.focus_analytics_profile_subtitle,
                        item.summary.completedPomodoros,
                        item.summary.currentStreakDays
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.width(10.dp))

            MiniSevenDaySparkBars(
                values = item.summary.last7DaysMinutes,
                accentColor = accent,
                modifier = Modifier.size(width = 64.dp, height = 28.dp)
            )

            Spacer(Modifier.width(10.dp))

            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = formatFocusMinutes(item.summary.totalMinutes),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = accent
                )
            }

            Spacer(Modifier.width(2.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
        }
    }
}

@Composable
private fun MiniSevenDaySparkBars(
    values: List<Int>,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    val maxVal = (values.maxOrNull() ?: 0).coerceAtLeast(1)
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    Canvas(modifier = modifier) {
        val count = 7
        val gap = 3.dp.toPx()
        val barWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2f)
        val radius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
        for (i in 0 until count) {
            val v = values.getOrElse(i) { 0 }
            val left = i * (barWidth + gap)
            val barH = if (v <= 0) {
                3.dp.toPx()
            } else {
                (size.height * (v.toFloat() / maxVal.toFloat())).coerceIn(4.dp.toPx(), size.height)
            }
            drawRoundRect(
                color = if (v <= 0) trackColor else accentColor.copy(alpha = 0.85f),
                topLeft = Offset(left, size.height - barH),
                size = Size(barWidth, barH),
                cornerRadius = radius
            )
        }
    }
}
