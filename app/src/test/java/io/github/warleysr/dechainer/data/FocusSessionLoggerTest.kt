package io.github.warleysr.dechainer.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.models.FocusLogEntry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
class FocusSessionLoggerTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val zone = ZoneId.of("UTC")

    @Before
    fun setUp() {
        FocusSessionLogger.resetForTest(context)
    }

    @After
    fun tearDown() {
        FocusSessionLogger.resetForTest(context)
    }

    private fun epochAt(date: LocalDate, hour: Int, minute: Int = 0): Long =
        date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `records completed work block and rejects invalid or zero-minute blocks`() {
        val today = LocalDate.of(2026, 12, 18)
        val start = epochAt(today, 9, 0)
        val end = start + 25 * 60_000L

        val recorded = FocusSessionLogger.recordWorkBlock(
            context = context,
            profileId = "study",
            startEpochMs = start,
            endEpochMs = end,
            completedPomodoros = 1,
            zoneId = zone
        )
        assertNotNull(recorded)
        assertEquals(25, recorded!!.focusedMinutes)
        assertEquals(1, recorded.completedPomodoros)
        assertEquals("2026-12-18", recorded.localDate)

        // Sub-minute block ignored
        assertNull(
            FocusSessionLogger.recordWorkBlock(context, "study", end, end + 30_000L, 0, zone)
        )
        // Blank profileId ignored
        assertNull(
            FocusSessionLogger.recordWorkBlock(context, "   ", start, end, 1, zone)
        )
        // Duplicate exact window ignored
        assertNull(
            FocusSessionLogger.recordWorkBlock(context, "study", start, end, 1, zone)
        )

        assertEquals(1, FocusSessionLogger.getLogsForProfile(context, "study").size)
    }

    @Test
    fun `aggregates multiple morning and afternoon runs under one profile`() {
        val today = LocalDate.of(2026, 12, 18) // Friday
        val yesterday = today.minusDays(1)
        val lastWeek = today.minusDays(10)

        // Morning run: 2 blocks (50m + 50m = 100m, 2 Pomodoros)
        FocusSessionLogger.recordWorkBlock(
            context, "study", epochAt(today, 9, 0), epochAt(today, 9, 50), 1, zone
        )
        FocusSessionLogger.recordWorkBlock(
            context, "study", epochAt(today, 10, 0), epochAt(today, 10, 50), 1, zone
        )
        // Afternoon run on the same profile: 50m + partial 20m = 70m, 1 Pomodoro
        FocusSessionLogger.recordWorkBlock(
            context, "study", epochAt(today, 15, 0), epochAt(today, 15, 50), 1, zone
        )
        FocusSessionLogger.recordWorkBlock(
            context, "study", epochAt(today, 16, 0), epochAt(today, 16, 20), 0, zone
        )
        // Yesterday run on same profile: 30m
        FocusSessionLogger.recordWorkBlock(
            context, "study", epochAt(yesterday, 11, 0), epochAt(yesterday, 11, 30), 1, zone
        )
        // Older run (10 days ago) on same profile: 40m
        FocusSessionLogger.recordWorkBlock(
            context, "study", epochAt(lastWeek, 14, 0), epochAt(lastWeek, 14, 40), 1, zone
        )
        // Different profile today: 25m
        FocusSessionLogger.recordWorkBlock(
            context, "deep", epochAt(today, 18, 0), epochAt(today, 18, 25), 1, zone
        )

        val overall = FocusSessionLogger.getOverallSummary(context, today = today)
        assertEquals(195, overall.todayMinutes) // 170 + 25
        assertEquals(225, overall.weekMinutes)  // 195 + 30 (lastWeek is prior week)
        assertEquals(265, overall.allTimeMinutes)
        assertEquals(4, overall.todayPomodoros)

        val studySummary = FocusSessionLogger.getProfileSummary(context, "study", today = today)
        assertEquals(240, studySummary.totalMinutes)
        assertEquals(5, studySummary.completedPomodoros)
        assertEquals(40, studySummary.averageSessionMinutes) // 240 / 6 blocks
        assertEquals(2, studySummary.currentStreakDays) // yesterday + today
        assertEquals(listOf(0, 0, 0, 0, 0, 30, 170), studySummary.last7DaysMinutes)

        val buckets7 = FocusSessionLogger.getDailyBuckets(context, "study", days = 7, today = today)
        assertEquals(7, buckets7.size)
        assertEquals(30, buckets7[5].minutes)
        assertEquals(170, buckets7[6].minutes)

        val buckets30 = FocusSessionLogger.getDailyBuckets(context, "study", days = 30, today = today)
        assertEquals(30, buckets30.size)
        assertEquals(240, buckets30.sumOf { it.minutes })

        val monthly12 = FocusSessionLogger.getMonthlyBuckets(context, "study", months = 12, today = today)
        assertEquals(12, monthly12.size)
        assertEquals(240, monthly12.last().minutes)
    }

    @Test
    fun `streak and 12-week heatmap calculate levels accurately`() {
        val today = LocalDate.of(2026, 12, 18)
        // Active yesterday and 2 days ago, 0 today -> streak is still 2
        FocusSessionLogger.recordWorkBlock(
            context, "reading", epochAt(today.minusDays(1), 20, 0), epochAt(today.minusDays(1), 20, 30), 1, zone
        )
        FocusSessionLogger.recordWorkBlock(
            context, "reading", epochAt(today.minusDays(2), 20, 0), epochAt(today.minusDays(2), 21, 0), 2, zone
        )

        val summary = FocusSessionLogger.getProfileSummary(context, "reading", today = today)
        assertEquals(2, summary.currentStreakDays)

        val heatmap = FocusSessionLogger.getHeatmap(context, "reading", weeks = 12, today = today)
        assertEquals(84, heatmap.size)
        assertEquals(4, heatmap[81].level) // 60 min (max) -> level 4
        assertEquals(2, heatmap[82].level) // 30 min (50%) -> level 2
        assertEquals(0, heatmap[83].level) // today (0m) -> level 0
    }

    @Test
    fun `mergeLogs is additive and deduplicates by id and window`() {
        val today = LocalDate.of(2026, 12, 18)
        val e1 = FocusLogEntry(
            id = "log-1",
            profileId = "study",
            startEpochMs = epochAt(today, 9, 0),
            endEpochMs = epochAt(today, 9, 25),
            focusedMinutes = 25,
            completedPomodoros = 1,
            localDate = today.toString()
        )
        assertTrue(FocusSessionLogger.recordEntry(context, e1))

        val incoming = listOf(
            e1, // exact duplicate id
            FocusLogEntry(
                id = "log-1-dup-window",
                profileId = "study",
                startEpochMs = epochAt(today, 9, 0),
                endEpochMs = epochAt(today, 9, 25),
                focusedMinutes = 25,
                completedPomodoros = 1,
                localDate = today.toString()
            ),
            FocusLogEntry(
                id = "log-2",
                profileId = "study",
                startEpochMs = epochAt(today, 10, 0),
                endEpochMs = epochAt(today, 10, 25),
                focusedMinutes = 25,
                completedPomodoros = 1,
                localDate = today.toString()
            )
        )

        val added = FocusSessionLogger.mergeLogs(context, incoming)
        assertEquals(1, added)
        assertEquals(2, FocusSessionLogger.getAllLogs(context).size)

        val encoded = FocusSessionLogger.encode(FocusSessionLogger.getAllLogs(context))
        val decoded = FocusSessionLogger.decode(encoded)
        assertEquals(2, decoded.size)
    }
}
