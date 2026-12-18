package io.github.warleysr.dechainer.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PatternAuthManagerTest {

    private class FakeTimeSource(
        var elapsedMs: Long = 5_000L,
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
        PatternAuthManager.resetForTest(context)
        clock = FakeTimeSource()
        DelayLockManager.timeSource = clock
        PatternAuthManager.timeSource = clock
    }

    @After
    fun tearDown() {
        PatternAuthManager.resetForTest(context)
        DelayLockManager.resetForTest(context)
    }

    @Test
    fun `validates pattern length, bounds, and distinctness`() {
        PatternAuthManager.isValidPattern(listOf(0, 1, 2)) shouldBe false
        PatternAuthManager.isValidPattern(listOf(0, 1, 2, 1)) shouldBe false
        PatternAuthManager.isValidPattern(listOf(0, 1, 2, 9)) shouldBe false
        PatternAuthManager.isValidPattern(listOf(0, 1, 2, 5)) shouldBe true
    }

    @Test
    fun `stores salted PBKDF2 hash and never plaintext`() {
        val pattern = listOf(0, 4, 8, 7)
        PatternAuthManager.setPattern(context, pattern) shouldBe true
        PatternAuthManager.isPatternSet(context) shouldBe true

        val prefs = context.getSharedPreferences(PatternAuthManager.PREFS_NAME, Context.MODE_PRIVATE)
        val firstSalt = prefs.getString("pattern_salt", null)
        val firstHash = prefs.getString("pattern_hash", null)
        firstSalt shouldNotBe null
        firstHash shouldNotBe null
        prefs.all.values.none { it.toString().contains("0-4-8-7") || it.toString().contains("0487") } shouldBe true

        // Same pattern with a fresh salt produces a different salt & hash
        PatternAuthManager.setPattern(context, pattern) shouldBe true
        prefs.getString("pattern_salt", null) shouldNotBe firstSalt
        prefs.getString("pattern_hash", null) shouldNotBe firstHash

        PatternAuthManager.verify(context, pattern) shouldBe PatternAuthManager.VerifyResult.Success
        PatternAuthManager.verify(context, listOf(1, 2, 3, 4))
            .shouldBeInstanceOf<PatternAuthManager.VerifyResult.Failed>()
    }

    @Test
    fun `enforces exponential monotonic cooldown after 5 failed attempts`() {
        val correct = listOf(0, 1, 4, 7)
        val wrong = listOf(2, 5, 8, 6)
        PatternAuthManager.setPattern(context, correct)

        // First 4 failures have no cooldown
        repeat(4) { i ->
            val res = PatternAuthManager.verify(context, wrong)
                .shouldBeInstanceOf<PatternAuthManager.VerifyResult.Failed>()
            res.failedAttempts shouldBe (i + 1)
            res.cooldownMs shouldBe 0L
        }

        // 5th failure triggers 30s cooldown
        val fifth = PatternAuthManager.verify(context, wrong)
            .shouldBeInstanceOf<PatternAuthManager.VerifyResult.Failed>()
        fifth.failedAttempts shouldBe 5
        fifth.cooldownMs shouldBe 30_000L

        // Wall-clock jump does NOT bypass cooldown
        clock.wallMs += 3_600_000L
        val locked = PatternAuthManager.verify(context, correct)
            .shouldBeInstanceOf<PatternAuthManager.VerifyResult.LockedOut>()
        locked.remainingMs shouldBe 30_000L

        // Reboot preserves remaining cooldown monotonically
        clock.elapsedMs += 10_000L
        PatternAuthManager.getCooldownRemainingMs(context) shouldBe 20_000L
        clock.bootCountValue = 2
        clock.elapsedMs = 5_000L
        PatternAuthManager.getCooldownRemainingMs(context) shouldBe 15_000L

        clock.elapsedMs += 15_000L
        PatternAuthManager.getCooldownRemainingMs(context) shouldBe 0L

        // 6th failure -> 2m cooldown
        val sixth = PatternAuthManager.verify(context, wrong)
            .shouldBeInstanceOf<PatternAuthManager.VerifyResult.Failed>()
        sixth.failedAttempts shouldBe 6
        sixth.cooldownMs shouldBe 120_000L

        clock.elapsedMs += 120_000L

        // 7th failure -> 10m cooldown
        val seventh = PatternAuthManager.verify(context, wrong)
            .shouldBeInstanceOf<PatternAuthManager.VerifyResult.Failed>()
        seventh.failedAttempts shouldBe 7
        seventh.cooldownMs shouldBe 600_000L

        clock.elapsedMs += 600_000L

        // Successful verify resets failed attempts
        PatternAuthManager.verify(context, correct) shouldBe PatternAuthManager.VerifyResult.Success
        PatternAuthManager.getFailedAttempts(context) shouldBe 0
    }

    @Test
    fun `changing or disabling pattern requires current pattern or pattern_reset unlock window`() {
        val initial = listOf(0, 1, 2, 3)
        val updated = listOf(3, 4, 5, 8)
        PatternAuthManager.setPattern(context, initial)

        // Wrong current pattern rejected
        PatternAuthManager.changePattern(context, listOf(8, 7, 6, 5), updated)
            .shouldBeInstanceOf<PatternAuthManager.ChangeResult.AuthRequired>()

        // Queue pattern_reset and wait out global delay (1d)
        DelayLockManager.queueUnlock(context, DelayLockManager.KEY_PATTERN_RESET, "Reset pattern")
        clock.elapsedMs += DelayLockManager.DEFAULT_GLOBAL_DELAY_MS
        DelayLockManager.isUnlocked(context, DelayLockManager.KEY_PATTERN_RESET) shouldBe true

        // Change succeeds without current pattern and consumes the unlock window
        PatternAuthManager.changePattern(context, null, updated) shouldBe
            PatternAuthManager.ChangeResult.Success
        DelayLockManager.isUnlocked(context, DelayLockManager.KEY_PATTERN_RESET) shouldBe false
        PatternAuthManager.verify(context, updated) shouldBe PatternAuthManager.VerifyResult.Success

        // Disabling with current pattern works and marks explicitly disabled
        PatternAuthManager.disablePattern(context, updated) shouldBe
            PatternAuthManager.ChangeResult.Success
        PatternAuthManager.isPatternSet(context) shouldBe false
        PatternAuthManager.isExplicitlyDisabled(context) shouldBe true
    }
}
