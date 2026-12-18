package io.github.warleysr.dechainer.screens.common

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.security.LockGate
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.security.TimeSource
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RecoveryGateTest {

    private class FakeTimeSource(
        var elapsedMs: Long = 1_000L,
        var wallMs: Long = 1_700_000_000_000L,
        var bootCountValue: Int = 1
    ) : TimeSource {
        override fun elapsedRealtime(): Long = elapsedMs
        override fun wallClockMillis(): Long = wallMs
        override fun bootCount(context: Context): Int = bootCountValue
    }

    private lateinit var context: Context
    private lateinit var gate: RecoveryGate
    private lateinit var clock: FakeTimeSource

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        DelayLockManager.resetForTest(context)
        clock = FakeTimeSource()
        DelayLockManager.timeSource = clock
        gate = RecoveryGate(context)
        SecurityManager.endSession()
    }

    @After
    fun tearDown() {
        SecurityManager.endSession()
        DelayLockManager.resetForTest(context)
    }

    @Test
    fun `change executes action immediately when session is active`() {
        SecurityManager.startSession()

        var tighteningExecuted = false
        gate.change(loosening = false) {
            tighteningExecuted = true
        }

        assertTrue(tighteningExecuted)

        var looseningExecuted = false
        gate.change(loosening = true) {
            looseningExecuted = true
        }

        assertTrue(looseningExecuted)
    }

    @Test
    fun `change does not execute tightening action immediately when session is not active`() {
        SecurityManager.endSession()

        var tighteningExecuted = false
        gate.change(loosening = false) {
            tighteningExecuted = true
        }

        // Tightening without active session schedules a delayed change (5 seconds undo window)
        assertFalse(tighteningExecuted)
    }

    @Test
    fun `loosening delegates to LockGate and respects granted vs canceled`() {
        var granted = false
        val grantingGate = RecoveryGate(context, lockGate = object : LockGate {
            override fun isUnlocked(context: Context, featureKey: String?) = false
            override fun requestUnlock(
                context: Context,
                featureKey: String?,
                onCancel: (() -> Unit)?,
                onGranted: () -> Unit
            ) {
                onGranted()
            }
        })
        grantingGate.change(loosening = true) { granted = true }
        assertTrue(granted)

        var canceled = false
        var actionRan = false
        val cancelingGate = RecoveryGate(context, lockGate = object : LockGate {
            override fun isUnlocked(context: Context, featureKey: String?) = false
            override fun requestUnlock(
                context: Context,
                featureKey: String?,
                onCancel: (() -> Unit)?,
                onGranted: () -> Unit
            ) {
                onCancel?.invoke()
            }
        })
        cancelingGate.change(loosening = true, onCancel = { canceled = true }) { actionRan = true }
        assertTrue(canceled)
        assertFalse(actionRan)
    }

    @Test
    fun `default DelayLockGate queues featureKey and runs only when unlocked`() {
        val key = DelayLockManager.appLimitKey("com.example.app")
        val featureGate = RecoveryGate(context, permanentKey = key)
        var actionRan = false
        var canceled = false

        featureGate.change(loosening = true, onCancel = { canceled = true }) {
            actionRan = true
        }
        assertFalse(actionRan)
        assertTrue(canceled)
        assertTrue(DelayLockManager.getEntry(context, key) != null)

        // Advance past default 1d delay -> unlock window opens -> action executes immediately
        clock.elapsedMs += DelayLockManager.DEFAULT_GLOBAL_DELAY_MS
        featureGate.change(loosening = true) { actionRan = true }
        assertTrue(actionRan)
    }
}
