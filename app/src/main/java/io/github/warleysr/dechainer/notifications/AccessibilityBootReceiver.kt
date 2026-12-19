package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.DechainerApplication
import io.github.warleysr.dechainer.data.AccessibilityBootProtection
import io.github.warleysr.dechainer.data.ActivitySpamBreaker
import io.github.warleysr.dechainer.data.AutoQuarantineManager
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.MonotonicClockEngine
import io.github.warleysr.dechainer.data.WatchdogManager

/**
 * Direct-boot-aware receiver that:
 * - Suspends controlled packages on `LOCKED_BOOT_COMPLETED` (before user unlock, covering hard
 *   reboots) and on `ACTION_SHUTDOWN` / OEM quick-boot poweroff.
 * - Verifies Accessibility state on `BOOT_COMPLETED` and auto-reenables or applies the disable
 *   penalty if it was turned off during the boot window.
 */
class AccessibilityBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                MonotonicClockEngine.onBootCompleted(context)
                LockPolicyEngine.onBootCompleted(context)
                WatchdogManager.onLockedBootCompleted(context)
                if (!DechainerAccessibilityService.isRunning) {
                    AccessibilityBootProtection.suspendControlledForBoot(context)
                }
            }
            Intent.ACTION_SHUTDOWN,
            ACTION_QUICKBOOT_POWEROFF,
            ACTION_HTC_QUICKBOOT_POWEROFF -> {
                MonotonicClockEngine.onShutdown(context)
                LockPolicyEngine.checkpointAll(context)
                AccessibilityBootProtection.suspendControlledForBoot(context)
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                MonotonicClockEngine.onBootCompleted(context)
                LockPolicyEngine.onBootCompleted(context)
                ActivitySpamBreaker.reconcile(context)
                AutoQuarantineManager.reconcile(context)
                (context.applicationContext as? DechainerApplication)?.ensureUnlockedInitialized()
                AccessibilityBootProtection.enforceIfUnexpectedlyDisabled(context)
            }
            Intent.ACTION_USER_UNLOCKED -> {
                ActivitySpamBreaker.reconcile(context)
                AutoQuarantineManager.reconcile(context)
                LockPolicyEngine.processDueItems(context)
                LockPolicyEngine.rescheduleAlarm(context)
            }
        }
    }

    companion object {
        const val ACTION_QUICKBOOT_POWEROFF = "android.intent.action.QUICKBOOT_POWEROFF"
        const val ACTION_HTC_QUICKBOOT_POWEROFF = "com.htc.intent.action.QUICKBOOT_POWEROFF"
    }
}
