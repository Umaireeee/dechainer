package io.github.warleysr.dechainer.models

enum class BlockEventType {
    ACTIVITY
}

data class BlockEvent(
    val id: String = java.util.UUID.randomUUID().toString(),
    val type: BlockEventType,
    val packageName: String,
    val appName: String,
    val timestamp: Long = System.currentTimeMillis(),
    val date: String,
    val details: String? = null
)

data class DailyStats(
    val date: String,
    val totalUsageMillis: Long = 0L,
    val totalLimitMillis: Long = 0L,
    val appUsageMillis: Map<String, Long> = emptyMap(),
    val activityBlocks: Int = 0
) {
    val totalCriticalBlocks: Int
        get() = activityBlocks
}

data class AppUsageSummary(
    val packageName: String,
    val appName: String,
    val usedMillis: Long,
    val weeklyLimitMillis: Long
)

data class WeeklyUsageSummary(
    val startDate: String,
    val endDate: String,
    val days: List<DailyStats>,
    val totalUsageMillis: Long,
    val totalLimitMillis: Long,
    val averageDailyMillis: Long,
    val appSummaries: List<AppUsageSummary>,
    val hasPreviousData: Boolean
)

data class AppBlockSummary(
    val packageName: String,
    val appName: String,
    val activityCount: Int
) {
    val totalCount: Int
        get() = activityCount
}
