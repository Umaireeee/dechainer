package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.DechainerApplication
import io.github.warleysr.dechainer.data.AccessibilityBootProtection
import io.github.warleysr.dechainer.data.BootCoordinator
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.MonotonicClockEngine

/**
 * Direct-boot-aware receiver that:
 * - Suspends controlled packages on `LOCKED_BOOT_COMPLETED` and `ACTION_SHUTDOWN`.
 * - Verifies Accessibility state on `BOOT_COMPLETED` and auto-reenables or applies the disable
 *   penalty if it was turned off during the boot window.
 * - Only listens to protected system broadcasts.
 */
class AccessibilityBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                BootCoordinator.onSafeBoot(context)
                if (!DechainerAccessibilityService.isRunning) {
                    AccessibilityBootProtection.suspendControlledForBoot(context)
                }
            }
            Intent.ACTION_SHUTDOWN -> {
                MonotonicClockEngine.onShutdown(context)
                LockPolicyEngine.checkpointAll(context)
                AccessibilityBootProtection.suspendControlledForBoot(context)
            }
            Intent.ACTION_SCREEN_OFF -> {
                MonotonicClockEngine.checkpointAll(context, commit = true)
                LockPolicyEngine.checkpointAll(context)
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                BootCoordinator.onUnlockedBoot(context)
                (context.applicationContext as? DechainerApplication)?.ensureUnlockedInitialized()
                AccessibilityBootProtection.enforceIfUnexpectedlyDisabled(context)
            }
        }
    }
}
