package io.github.warleysr.dechainer.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.warleysr.dechainer.models.ChartBucket
import io.github.warleysr.dechainer.models.FocusLogEntry
import io.github.warleysr.dechainer.models.HeatmapCell
import io.github.warleysr.dechainer.models.OverallFocusSummary
import io.github.warleysr.dechainer.models.ProfileFocusSummary
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID

/**
 * Persists completed Pomodoro focus work blocks ([FocusLogEntry]) and aggregates per-profile
 * and overall analytics (daily/monthly buckets, streaks, and 12-week consistency heatmaps).
 * Break intervals are never logged.
 */
object FocusSessionLogger {
    const val PREFS_NAME = "focus_session_logs_prefs"
    private const val KEY_LOGS_JSON = "focus_logs_json"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun recordWorkBlock(
        context: Context,
        profileId: String,
        startEpochMs: Long,
        endEpochMs: Long,
        completedPomodoros: Int,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): FocusLogEntry? {
        if (profileId.isBlank() || endEpochMs <= startEpochMs) return null
        val minutes = ((endEpochMs - startEpochMs) / 60_000L).toInt()
        if (minutes <= 0) return null

        val localDate = Instant.ofEpochMilli(startEpochMs).atZone(zoneId).toLocalDate().toString()
        val entry = FocusLogEntry(
            profileId = profileId,
            startEpochMs = startEpochMs,
            endEpochMs = endEpochMs,
            focusedMinutes = minutes,
            completedPomodoros = completedPomodoros.coerceAtLeast(0),
            localDate = localDate
        )
        return if (recordEntry(context, entry)) entry else null
    }

    @Synchronized
    fun recordEntry(context: Context, entry: FocusLogEntry): Boolean {
        if (entry.profileId.isBlank() || entry.focusedMinutes <= 0 || entry.endEpochMs <= entry.startEpochMs) {
            return false
        }
        val current = readRawLogs(context).toMutableList()
        if (current.any { isDuplicate(it, entry) }) {
            return false
        }
        current.add(entry)
        writeLogs(context, current)
        return true
    }

    @Synchronized
    fun getAllLogs(context: Context): List<FocusLogEntry> =
        readRawLogs(context).sortedWith(
            compareByDescending<FocusLogEntry> { it.startEpochMs }
                .thenByDescending { it.endEpochMs }
        )

    @Synchronized
    fun getLogsForProfile(context: Context, profileId: String): List<FocusLogEntry> =
        getAllLogs(context).filter { it.profileId == profileId }

    @Synchronized
    fun mergeLogs(context: Context, incoming: List<FocusLogEntry>): Int {
        val current = readRawLogs(context).toMutableList()
        var added = 0
        for (entry in incoming) {
            if (entry.profileId.isBlank() || entry.focusedMinutes <= 0 || entry.endEpochMs <= entry.startEpochMs) {
                continue
            }
            if (current.none { isDuplicate(it, entry) }) {
                current.add(entry)
                added++
            }
        }
        if (added > 0) {
            writeLogs(context, current)
        }
        return added
    }

    fun getOverallSummary(context: Context, today: LocalDate = LocalDate.now()): OverallFocusSummary {
        val logs = readRawLogs(context)
        val todayStr = today.toString()
        val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

        var todayMin = 0
        var weekMin = 0
        var allMin = 0
        var todayPomos = 0
        var weekPomos = 0
        var allPomos = 0

        for (entry in logs) {
            allMin += entry.focusedMinutes
            allPomos += entry.completedPomodoros
            if (entry.localDate == todayStr) {
                todayMin += entry.focusedMinutes
                todayPomos += entry.completedPomodoros
            }
            val parsed = parseLocalDate(entry.localDate)
            if (parsed != null && !parsed.isBefore(weekStart) && !parsed.isAfter(today)) {
                weekMin += entry.focusedMinutes
                weekPomos += entry.completedPomodoros
            }
        }

        return OverallFocusSummary(
            todayMinutes = todayMin,
            weekMinutes = weekMin,
            allTimeMinutes = allMin,
            todayPomodoros = todayPomos,
            weekPomodoros = weekPomos,
            allTimePomodoros = allPomos
        )
    }

    fun getProfileSummary(
        context: Context,
        profileId: String,
        today: LocalDate = LocalDate.now()
    ): ProfileFocusSummary {
        val logs = getLogsForProfile(context, profileId)
        val totalMin = logs.sumOf { it.focusedMinutes }
        val totalPomos = logs.sumOf { it.completedPomodoros }
        val avgMin = if (logs.isEmpty()) 0 else totalMin / logs.size
        val lastEpoch = logs.maxOfOrNull { it.endEpochMs } ?: 0L

        val minutesByDate = HashMap<LocalDate, Int>()
        for (entry in logs) {
            val date = parseLocalDate(entry.localDate) ?: continue
            minutesByDate[date] = (minutesByDate[date] ?: 0) + entry.focusedMinutes
        }

        var streak = 0
        var cursor = if ((minutesByDate[today] ?: 0) > 0) today else today.minusDays(1)
        while ((minutesByDate[cursor] ?: 0) > 0) {
            streak++
            cursor = cursor.minusDays(1)
        }

        val last7 = (6 downTo 0).map { offset ->
            minutesByDate[today.minusDays(offset.toLong())] ?: 0
        }

        return ProfileFocusSummary(
            profileId = profileId,
            totalMinutes = totalMin,
            completedPomodoros = totalPomos,
            averageSessionMinutes = avgMin,
            currentStreakDays = streak,
            lastSessionEpochMs = lastEpoch,
            last7DaysMinutes = last7
        )
    }

    fun getDailyBuckets(
        context: Context,
        profileId: String,
        days: Int,
        today: LocalDate = LocalDate.now()
    ): List<ChartBucket> {
        val safeDays = days.coerceAtLeast(1)
        val logs = getLogsForProfile(context, profileId)
        val minutesByDate = HashMap<LocalDate, Int>()
        val pomosByDate = HashMap<LocalDate, Int>()
        for (entry in logs) {
            val date = parseLocalDate(entry.localDate) ?: continue
            minutesByDate[date] = (minutesByDate[date] ?: 0) + entry.focusedMinutes
            pomosByDate[date] = (pomosByDate[date] ?: 0) + entry.completedPomodoros
        }

        val fullFmt = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault())
        return (safeDays - 1 downTo 0).map { offset ->
            val date = today.minusDays(offset.toLong())
            val shortLabel = if (safeDays <= 7) {
                date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())
                    .replace(".", "")
                    .take(3)
            } else {
                "${date.dayOfMonth}/${date.monthValue}"
            }
            ChartBucket(
                key = date.toString(),
                label = shortLabel,
                fullLabel = date.format(fullFmt),
                minutes = minutesByDate[date] ?: 0,
                completedPomodoros = pomosByDate[date] ?: 0
            )
        }
    }

    fun getMonthlyBuckets(
        context: Context,
        profileId: String,
        months: Int = 12,
        today: LocalDate = LocalDate.now()
    ): List<ChartBucket> {
        val safeMonths = months.coerceAtLeast(1)
        val logs = getLogsForProfile(context, profileId)
        val minutesByMonth = HashMap<YearMonth, Int>()
        val pomosByMonth = HashMap<YearMonth, Int>()
        for (entry in logs) {
            val date = parseLocalDate(entry.localDate) ?: continue
            val ym = YearMonth.from(date)
            minutesByMonth[ym] = (minutesByMonth[ym] ?: 0) + entry.focusedMinutes
            pomosByMonth[ym] = (pomosByMonth[ym] ?: 0) + entry.completedPomodoros
        }

        val currentYm = YearMonth.from(today)
        val fullFmt = DateTimeFormatter.ofPattern("MMM yyyy", Locale.getDefault())
        return (safeMonths - 1 downTo 0).map { offset ->
            val ym = currentYm.minusMonths(offset.toLong())
            val label = ym.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())
                .replace(".", "")
                .take(3)
            ChartBucket(
                key = ym.toString(),
                label = label,
                fullLabel = ym.atDay(1).format(fullFmt),
                minutes = minutesByMonth[ym] ?: 0,
                completedPomodoros = pomosByMonth[ym] ?: 0
            )
        }
    }

    fun getHeatmap(
        context: Context,
        profileId: String,
        weeks: Int = 12,
        today: LocalDate = LocalDate.now()
    ): List<HeatmapCell> {
        val totalDays = weeks.coerceAtLeast(1) * 7
        val logs = getLogsForProfile(context, profileId)
        val minutesByDate = HashMap<LocalDate, Int>()
        for (entry in logs) {
            val date = parseLocalDate(entry.localDate) ?: continue
            minutesByDate[date] = (minutesByDate[date] ?: 0) + entry.focusedMinutes
        }

        val rawCells = (totalDays - 1 downTo 0).map { offset ->
            val date = today.minusDays(offset.toLong())
            date to (minutesByDate[date] ?: 0)
        }
        val maxMin = rawCells.maxOfOrNull { it.second } ?: 0
        return rawCells.map { (date, minutes) ->
            val level = when {
                minutes <= 0 || maxMin <= 0 -> 0
                minutes.toFloat() / maxMin <= 0.25f -> 1
                minutes.toFloat() / maxMin <= 0.50f -> 2
                minutes.toFloat() / maxMin <= 0.75f -> 3
                else -> 4
            }
            HeatmapCell(date = date, minutes = minutes, level = level)
        }
    }

    fun getLogsGroupedByDate(
        context: Context,
        profileId: String
    ): List<Pair<String, List<FocusLogEntry>>> =
        getLogsForProfile(context, profileId)
            .groupBy { it.localDate }
            .entries
            .sortedByDescending { it.key }
            .map { it.key to it.value }

    fun encode(logs: List<FocusLogEntry>): String {
        val array = JSONArray()
        logs.forEach { entry ->
            array.put(JSONObject().apply {
                put("id", entry.id)
                put("profileId", entry.profileId)
                put("startEpochMs", entry.startEpochMs)
                put("endEpochMs", entry.endEpochMs)
                put("focusedMinutes", entry.focusedMinutes)
                put("completedPomodoros", entry.completedPomodoros)
                put("localDate", entry.localDate)
            })
        }
        return array.toString()
    }

    fun decode(raw: String): List<FocusLogEntry> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val id = obj.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
                val profileId = obj.optString("profileId", "").trim()
                val startEpochMs = obj.optLong("startEpochMs", 0L)
                val endEpochMs = obj.optLong("endEpochMs", 0L)
                val focusedMinutes = obj.optInt("focusedMinutes", 0)
                val completedPomodoros = obj.optInt("completedPomodoros", 0).coerceAtLeast(0)
                val localDate = obj.optString("localDate", "").trim()
                if (profileId.isEmpty() || focusedMinutes <= 0 || endEpochMs <= startEpochMs || localDate.isEmpty()) {
                    return@mapNotNull null
                }
                FocusLogEntry(
                    id = id,
                    profileId = profileId,
                    startEpochMs = startEpochMs,
                    endEpochMs = endEpochMs,
                    focusedMinutes = focusedMinutes,
                    completedPomodoros = completedPomodoros,
                    localDate = localDate
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun resetForTest(context: Context) {
        prefs(context).edit(commit = true) { clear() }
    }

    private fun readRawLogs(context: Context): List<FocusLogEntry> =
        decode(prefs(context).getString(KEY_LOGS_JSON, null).orEmpty())

    private fun writeLogs(context: Context, logs: List<FocusLogEntry>) {
        prefs(context).edit(commit = true) {
            putString(KEY_LOGS_JSON, encode(logs))
        }
    }

    private fun isDuplicate(a: FocusLogEntry, b: FocusLogEntry): Boolean =
        a.id == b.id ||
            (a.profileId == b.profileId && a.startEpochMs == b.startEpochMs && a.endEpochMs == b.endEpochMs)

    private fun parseLocalDate(isoDate: String): LocalDate? =
        runCatching { LocalDate.parse(isoDate) }.getOrNull()
}
