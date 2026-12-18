package io.github.warleysr.dechainer.models

import java.time.LocalDate
import java.util.UUID

data class FocusLogEntry(
    val id: String = UUID.randomUUID().toString(),
    val profileId: String,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val focusedMinutes: Int,
    val completedPomodoros: Int,
    val localDate: String // ISO-8601 "YYYY-MM-DD"
)

enum class AnalyticsRange { DAYS_7, DAYS_30, MONTHS_12 }

data class ChartBucket(
    val key: String,
    val label: String,
    val fullLabel: String,
    val minutes: Int,
    val completedPomodoros: Int
)

data class HeatmapCell(
    val date: LocalDate,
    val minutes: Int,
    val level: Int // 0..4
)

data class OverallFocusSummary(
    val todayMinutes: Int,
    val weekMinutes: Int,
    val allTimeMinutes: Int,
    val todayPomodoros: Int,
    val weekPomodoros: Int,
    val allTimePomodoros: Int
)

data class ProfileFocusSummary(
    val profileId: String,
    val totalMinutes: Int,
    val completedPomodoros: Int,
    val averageSessionMinutes: Int,
    val currentStreakDays: Int,
    val lastSessionEpochMs: Long,
    val last7DaysMinutes: List<Int> // length 7, oldest -> newest
)
