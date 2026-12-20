package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.data.BootCoordinator
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.MonotonicClockEngine
import io.github.warleysr.dechainer.data.TimeWindowEnforcer
import io.github.warleysr.dechainer.data.WatchdogManager

/** Restarts optional services and re-arms policy alarms after a reboot, an app update or a clock change. */
class SystemEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                BootCoordinator.onUnlockedBoot(context)
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                MonotonicClockEngine.checkpointAll(context)
                LockPolicyEngine.processDueItems(context)
                LockPolicyEngine.rescheduleAlarm(context)
                TimeWindowEnforcer.reconcile(context)
                TimeWindowEnforcer.scheduleNextBoundary(context)
                TimeWindowEnforcer.scheduleMidnightRollover(context)
                restartKeepAliveIfNeeded(context)
            }
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            "android.intent.action.TIME_SET" -> {
                // Monotonic timers ignore wall-clock changes; re-arm exact wakeups and refresh
                // daily usage/time windows in the accessibility service.
                LockPolicyEngine.rescheduleAlarm(context)
                DechainerAccessibilityService.onTimeOrTimezoneChanged()
                TimeWindowEnforcer.reconcile(context)
                TimeWindowEnforcer.scheduleNextBoundary(context)
                TimeWindowEnforcer.scheduleMidnightRollover(context)
            }
            ACTION_TIME_WINDOW_BOUNDARY -> {
                TimeWindowEnforcer.reconcile(context)
                TimeWindowEnforcer.scheduleNextBoundary(context)
                DechainerAccessibilityService.onTimeWindowBoundary()
            }
            ACTION_MIDNIGHT_ROLLOVER -> {
                DechainerAccessibilityService.onMidnightRollover(context)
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

    companion object {
        const val ACTION_TIME_WINDOW_BOUNDARY =
            "io.github.warleysr.dechainer.action.TIME_WINDOW_BOUNDARY"
        const val ACTION_MIDNIGHT_ROLLOVER =
            "io.github.warleysr.dechainer.action.MIDNIGHT_ROLLOVER"
    }
}
