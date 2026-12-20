package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.data.AutoQuarantineManager
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.MonotonicClockEngine
import io.github.warleysr.dechainer.data.WatchdogManager

/** Restarts optional services and re-arms policy alarms after a reboot, an app update or a clock change. */
class SystemEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                MonotonicClockEngine.onBootCompleted(context)
                LockPolicyEngine.onBootCompleted(context)
                WatchdogManager.onLockedBootCompleted(context)
                AutoQuarantineManager.reconcile(context)
                restartKeepAliveIfNeeded(context)
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                MonotonicClockEngine.checkpointAll(context)
                LockPolicyEngine.processDueItems(context)
                LockPolicyEngine.rescheduleAlarm(context)
                restartKeepAliveIfNeeded(context)
            }
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            "android.intent.action.TIME_SET" -> {
                // Monotonic timers ignore wall-clock changes; just re-arm exact wakeups.
                LockPolicyEngine.rescheduleAlarm(context)
            }
        }
    }

    private fun restartKeepAliveIfNeeded(context: Context) {
        val advancedBlockingOn =
            DechainerAccessibilityService.isServiceEnabled(context) ||
                DechainerAccessibilityService.isRunning
        WatchdogManager.onAdvancedBlockingChanged(context, advancedBlockingOn)
        if (advancedBlockingOn) {
            AccessibilityKeepAliveService.start(context)
        } else {
            AccessibilityKeepAliveService.stop(context)
        }
    }
}
