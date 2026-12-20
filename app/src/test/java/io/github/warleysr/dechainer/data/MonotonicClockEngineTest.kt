package io.github.warleysr.dechainer.data

import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MonotonicClockEngineTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 1)
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(MonotonicClockEngine.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @After
    fun tearDown() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(MonotonicClockEngine.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `reboot with boot count increment preserves checkpointed timer progress`() {
        val key = "timer_progress"
        MonotonicClockEngine.startTimer(
            context = context,
            key = key,
            durationMs = 10_000L,
            nowElapsed = 1_000L,
            bootCount = 1
        )
        val checkpointed = MonotonicClockEngine.getTimer(
            context = context,
            key = key,
            nowElapsed = 5_000L,
            bootCount = 1,
            persist = true,
            persistCommit = true
        )!!
        assertEquals(4_000L, checkpointed.accumulatedMs)

        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 2)
        MonotonicClockEngine.onBootCompleted(
            context = context,
            nowElapsed = 300L,
            bootCount = 2
        )

        val afterBoot = MonotonicClockEngine.getTimer(
            context = context,
            key = key,
            nowElapsed = 300L,
            bootCount = 2
        )!!
        assertEquals(4_000L, afterBoot.accumulatedMs)
        assertEquals(2, afterBoot.lastBootCount)
        assertEquals(300L, afterBoot.lastElapsedRealtime)

        val later = MonotonicClockEngine.getTimer(
            context = context,
            key = key,
            nowElapsed = 1_300L,
            bootCount = 2
        )!!
        assertEquals(5_000L, later.accumulatedMs)
    }
}
