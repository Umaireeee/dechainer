package io.github.warleysr.dechainer.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DelayLockManagerTest {

    private class FakeTimeSource(
        var elapsedMs: Long = 10_000L,
        var wallMs: Long = 1_700_000_000_000L,
        var bootCountValue: Int = 1
    ) : TimeSource {
        override fun elapsedRealtime(): Long = elapsedMs
        override fun wallClockMillis(): Long = wallMs
        override fun bootCount(context: Context): Int = bootCountValue
    }

    private lateinit var context: Context
    private lateinit var clock: FakeTimeSource

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        DelayLockManager.resetForTest(context)
        clock = FakeTimeSource()
        DelayLockManager.timeSource = clock
    }

    @After
    fun tearDown() {
        DelayLockManager.resetForTest(context)
    }

    @Test
    fun `default global delay is 1 day and DHM conversion roundtrips`() {
        DelayLockManager.getGlobalDelayMs(context) shouldBe DelayLockManager.DEFAULT_GLOBAL_DELAY_MS
        DelayLockManager.toDaysHoursMinutes(DelayLockManager.DEFAULT_GLOBAL_DELAY_MS) shouldBe Triple(1, 0, 0)

        val customMs = DelayLockManager.fromDaysHoursMinutes(3, 5, 45)
        DelayLockManager.toDaysHoursMinutes(customMs) shouldBe Triple(3, 5, 45)
    }

    @Test
    fun `per-rule isolation keeps unrelated rules locked`() {
        val pkgA = DelayLockManager.appLimitKey("com.example.a")
        val pkgB = DelayLockManager.appLimitKey("com.example.b")

        DelayLockManager.queueUnlock(context, pkgA, "Limit A", durationMs = 60_000L)
            .shouldBeInstanceOf<DelayLockManager.QueueResult.Queued>()

        clock.elapsedMs += 30_000L
        DelayLockManager.queueUnlock(context, pkgB, "Limit B", durationMs = 60_000L)
            .shouldBeInstanceOf<DelayLockManager.QueueResult.Queued>()

        clock.elapsedMs += 30_000L
        DelayLockManager.isUnlocked(context, pkgA) shouldBe true
        DelayLockManager.isUnlocked(context, pkgB) shouldBe false
        DelayLockManager.getEntry(context, pkgB)?.countdownRemainingMs shouldBe 30_000L

        DelayLockManager.cancel(context, pkgA) shouldBe true
        DelayLockManager.getEntry(context, pkgA).shouldBeNull()
        DelayLockManager.getEntry(context, pkgB).shouldNotBeNull()
    }

    @Test
    fun `wall-clock jumps forward or backward cannot fast-forward countdown`() {
        val key = DelayLockManager.sysRestrictionKey("no_debugging_features")
        DelayLockManager.queueUnlock(context, key, "ADB", durationMs = 3_600_000L)

        // Jump wall clock forward by 10 days (e.g. manual time change or cmd alarm set-time)
        clock.wallMs += 10L * 24 * 60 * 60 * 1000
        DelayLockManager.isUnlocked(context, key) shouldBe false
        DelayLockManager.getEntry(context, key)?.countdownRemainingMs shouldBe 3_600_000L
        val highWaterAfterForward = DelayLockManager.getHighWaterWallMs(context)

        // Jump wall clock backward by 20 days -> high-water mark never decreases, countdown unaffected
        clock.wallMs -= 20L * 24 * 60 * 60 * 1000
        DelayLockManager.sync(context)
        DelayLockManager.getHighWaterWallMs(context) shouldBe highWaterAfterForward
        DelayLockManager.isUnlocked(context, key) shouldBe false
        DelayLockManager.getEntry(context, key)?.countdownRemainingMs shouldBe 3_600_000L
    }

    @Test
    fun `reboot continuity preserves progress and ignores offline wall-clock jumps`() {
        val key = DelayLockManager.appWindowKey("com.example.video")
        DelayLockManager.queueUnlock(context, key, "Windows", durationMs = 100_000L)

        // Advance 40s before reboot
        clock.elapsedMs += 40_000L
        DelayLockManager.getEntry(context, key)?.countdownRemainingMs shouldBe 60_000L

        // Simulate reboot: BOOT_COUNT increments, elapsedRealtime resets, wall clock jumps +30 days
        clock.bootCountValue = 2
        clock.elapsedMs = 15_000L // 15s uptime since boot (note: could even be > old elapsed if uptime grew)
        clock.wallMs += 30L * 24 * 60 * 60 * 1000

        DelayLockManager.isUnlocked(context, key) shouldBe false
        DelayLockManager.getEntry(context, key)?.countdownRemainingMs shouldBe 45_000L

        // Reboot again with new elapsed > previous elapsed (verifies BOOT_COUNT catches reboot)
        clock.bootCountValue = 3
        clock.elapsedMs = 20_000L
        DelayLockManager.getEntry(context, key)?.countdownRemainingMs shouldBe 25_000L

        // Remaining 25s in same boot unlocks it
        clock.elapsedMs += 25_000L
        DelayLockManager.isUnlocked(context, key) shouldBe true
    }

    @Test
    fun `15-minute unlock window expires and auto-relocks`() {
        val key = DelayLockManager.KEY_BRAVE_POLICY
        DelayLockManager.queueUnlock(context, key, "Brave Policy", durationMs = 60_000L)

        // Exact expiry opens full 15m window
        clock.elapsedMs += 60_000L
        val unlocked = DelayLockManager.getEntry(context, key).shouldNotBeNull()
        unlocked.status shouldBe DelayLockManager.EntryStatus.UNLOCKED
        unlocked.windowRemainingMs shouldBe DelayLockManager.UNLOCK_WINDOW_MS

        // Still open after 14 minutes
        clock.elapsedMs += 14L * 60 * 1000
        DelayLockManager.isUnlocked(context, key) shouldBe true
        DelayLockManager.getEntry(context, key)?.windowRemainingMs shouldBe 60_000L

        // Auto-relocks after 15 minutes
        clock.elapsedMs += 60_000L
        DelayLockManager.isUnlocked(context, key) shouldBe false
        DelayLockManager.getEntry(context, key).shouldBeNull()

        // Overshooting both countdown and 15-minute window in one jump also auto-relocks
        DelayLockManager.queueUnlock(context, key, "Brave Policy", durationMs = 60_000L)
        clock.elapsedMs += 60_000L + DelayLockManager.UNLOCK_WINDOW_MS + 1_000L
        DelayLockManager.isUnlocked(context, key) shouldBe false
        DelayLockManager.getAllEntries(context).shouldBeEmpty()
    }

    @Test
    fun `global delay increase applies immediately while decrease waits current delay`() {
        // Default is 1d; increasing to 2d applies immediately
        val twoDays = DelayLockManager.fromDaysHoursMinutes(2, 0, 0)
        DelayLockManager.requestGlobalDelayChange(context, twoDays) shouldBe
            DelayLockManager.GlobalDelayChangeResult.AppliedImmediately
        DelayLockManager.getGlobalDelayMs(context) shouldBe twoDays

        // Decreasing to 2h must wait out the *current* 2d delay
        val twoHours = DelayLockManager.fromDaysHoursMinutes(0, 2, 0)
        val queued = DelayLockManager.requestGlobalDelayChange(context, twoHours)
            .shouldBeInstanceOf<DelayLockManager.GlobalDelayChangeResult.QueuedDecrease>()
        queued.entry.targetDurationMs shouldBe twoDays
        DelayLockManager.getGlobalDelayMs(context) shouldBe twoDays

        // Increasing to 3d cancels the pending decrease and applies immediately
        val threeDays = DelayLockManager.fromDaysHoursMinutes(3, 0, 0)
        DelayLockManager.requestGlobalDelayChange(context, threeDays) shouldBe
            DelayLockManager.GlobalDelayChangeResult.AppliedImmediately
        DelayLockManager.getGlobalDelayMs(context) shouldBe threeDays
        DelayLockManager.getEntry(context, DelayLockManager.KEY_GLOBAL_DELAY_DECREASE).shouldBeNull()

        // Queue decrease to 1h -> waits 3 days -> applies when unlocked
        val oneHour = DelayLockManager.fromDaysHoursMinutes(0, 1, 0)
        DelayLockManager.requestGlobalDelayChange(context, oneHour)
            .shouldBeInstanceOf<DelayLockManager.GlobalDelayChangeResult.QueuedDecrease>()

        clock.elapsedMs += twoDays
        DelayLockManager.getGlobalDelayMs(context) shouldBe threeDays

        clock.elapsedMs += DelayLockManager.fromDaysHoursMinutes(1, 0, 0)
        DelayLockManager.isUnlocked(context, DelayLockManager.KEY_GLOBAL_DELAY_DECREASE) shouldBe true
        DelayLockManager.applyPendingGlobalDelayDecrease(context) shouldBe true
        DelayLockManager.getGlobalDelayMs(context) shouldBe oneHour
    }

    @Test
    fun `nuclear removal enforces 72h floor and scales above when global delay is larger`() {
        // Default global delay is 1d -> nuclear removal must still be 72h
        val seventyTwoHours = 72L * 60 * 60 * 1000
        DelayLockManager.nuclearRemovalDurationMs(context) shouldBe seventyTwoHours

        SecurityManager.startForcedRemoval(context)
        // At 48 hours (old timer), still locked with 24h left
        clock.elapsedMs += 48L * 60 * 60 * 1000
        DelayLockManager.isNuclearRemovalUnlocked(context) shouldBe false
        SecurityManager.getForcedRemovalRemainingTime(context) shouldBe 24L * 60 * 60 * 1000

        // At 72 hours, unlocked
        clock.elapsedMs += 24L * 60 * 60 * 1000
        DelayLockManager.isNuclearRemovalUnlocked(context) shouldBe true
        SecurityManager.getForcedRemovalRemainingTime(context) shouldBe 0L

        // Cancel and increase global delay to 5 days -> nuclear removal becomes 5 days
        SecurityManager.cancelForcedRemoval(context)
        val fiveDays = DelayLockManager.fromDaysHoursMinutes(5, 0, 0)
        DelayLockManager.requestGlobalDelayChange(context, fiveDays)
        DelayLockManager.nuclearRemovalDurationMs(context) shouldBe fiveDays
        DelayLockManager.selfUpdateDurationMs(context) shouldBe fiveDays
    }
}
