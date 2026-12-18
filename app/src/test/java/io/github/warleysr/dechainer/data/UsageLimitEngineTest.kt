package io.github.warleysr.dechainer.data

import android.app.usage.UsageEvents
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UsageLimitEngineTest {

    @Test
    fun `computeUsageDeltas tracks split-screen apps simultaneously without double-counting shared group`() {
        val groupMap = mapOf(
            "com.app.a" to "social",
            "com.app.b" to "social",
            "com.app.c" to "video"
        )
        val events = listOf(
            UsageLimitEngine.ActivityEvent("com.app.a", "MainA", UsageEvents.Event.ACTIVITY_RESUMED, 1_000L),
            UsageLimitEngine.ActivityEvent("com.app.b", "MainB", UsageEvents.Event.ACTIVITY_RESUMED, 2_000L),
            UsageLimitEngine.ActivityEvent("com.app.a", "MainA", UsageEvents.Event.ACTIVITY_PAUSED, 5_000L),
            UsageLimitEngine.ActivityEvent("com.app.b", "MainB", UsageEvents.Event.ACTIVITY_PAUSED, 7_000L)
        )

        val res = UsageLimitEngine.computeUsageDeltas(
            events = events,
            initiallyResumed = emptySet(),
            windowStartMs = 0L,
            windowEndMs = 10_000L,
            backgroundMediaPackages = setOf("com.app.c"),
            groupIdFor = { groupMap[it] }
        )

        // com.app.a resumed [1000..5000] = 4000ms; com.app.b resumed [2000..7000] = 5000ms
        assertEquals(4_000L, res.packageDeltasMs["com.app.a"])
        assertEquals(5_000L, res.packageDeltasMs["com.app.b"])
        // background media com.app.c active across entire [0..10000] = 10000ms
        assertEquals(10_000L, res.packageDeltasMs["com.app.c"])
        // social group active during union [1000..7000] = 6000ms (overlap [2000..5000] counted once)
        assertEquals(6_000L, res.groupDeltasMs["social"])
        assertEquals(10_000L, res.groupDeltasMs["video"])
        assertEquals(emptySet<Pair<String, String>>(), res.resumedAtEnd)
    }

    @Test
    fun `computeUsageDeltas clears resumed windows on screen off`() {
        val events = listOf(
            UsageLimitEngine.ActivityEvent("com.app.a", "MainA", UsageEvents.Event.ACTIVITY_RESUMED, 1_000L),
            UsageLimitEngine.ActivityEvent("android", "", UsageEvents.Event.SCREEN_NON_INTERACTIVE, 4_000L)
        )

        val res = UsageLimitEngine.computeUsageDeltas(
            events = events,
            initiallyResumed = emptySet(),
            windowStartMs = 0L,
            windowEndMs = 10_000L,
            backgroundMediaPackages = emptySet(),
            groupIdFor = { null }
        )

        assertEquals(3_000L, res.packageDeltasMs["com.app.a"])
        assertEquals(emptySet<Pair<String, String>>(), res.resumedAtEnd)
    }
}
