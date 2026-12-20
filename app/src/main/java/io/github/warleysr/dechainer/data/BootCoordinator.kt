package io.github.warleysr.dechainer.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.notifications.AccessibilityKeepAliveService
import io.github.warleysr.dechainer.security.SecurityManager

/**
 * Idempotent per-boot coordinator shared by receivers, application startup and lock policy so the
 * boot initialization runs once per boot instead of four times.
 */
object BootCoordinator {

    private const val PREFS_NAME = "boot_coordinator_prefs"
    private const val KEY_SAFE_BOOT = "last_safe_boot_count"
    private const val KEY_UNLOCKED_BOOT = "last_unlocked_boot_count"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Direct-boot-safe work: monotonic timers, lock policy and watchdog re-arm. */
    @Synchronized
    fun onSafeBoot(context: Context): Boolean {
        val app = context.applicationContext
        val bootCount = MonotonicClockEngine.currentBootCount(app)
        val p = prefs(app)
        if (p.getInt(KEY_SAFE_BOOT, Int.MIN_VALUE) == bootCount) return false
        p.edit(commit = true) { putInt(KEY_SAFE_BOOT, bootCount) }

        AccessibilityBootProtection.scrubShortcutTargets(app)
        // LockPolicyEngine.onBootCompleted advances the monotonic timers and processes due items.
        LockPolicyEngine.onBootCompleted(app)
        WatchdogManager.onLockedBootCompleted(app)
        SmartPrivateDnsEngine.requestPolicyEnforcement(app)
        return true
    }

    /** Credential-storage and unlocked-state work. Also guarantees the safe phase ran. */
    @Synchronized
    fun onUnlockedBoot(context: Context): Boolean {
        val app = context.applicationContext
        onSafeBoot(app)
        val bootCount = MonotonicClockEngine.currentBootCount(app)
        val p = prefs(app)
        if (p.getInt(KEY_UNLOCKED_BOOT, Int.MIN_VALUE) == bootCount) return false
        p.edit(commit = true) { putInt(KEY_UNLOCKED_BOOT, bootCount) }

        ActivitySpamBreaker.reconcile(app)
        AutoQuarantineManager.reconcile(app)
        LockPolicyEngine.processDueItems(app)
        LockPolicyEngine.rescheduleAlarm(app)
        SecurityManager.rescheduleImpulseBlockAlarm(app)
        SmartPrivateDnsEngine.startFromBackground(app)
        SmartPrivateDnsEngine.requestPolicyEnforcement(app)
        BrowserRestrictionsManager(app).applyRestrictions()
        AccessibilityBootProtection.scrubShortcutTargets(app)
        TimeWindowEnforcer.reconcile(app)
        TimeWindowEnforcer.scheduleNextBoundary(app)
        TimeWindowEnforcer.scheduleMidnightRollover(app)
        SuspensionCoordinator.reconcileAll(app, includeSuspendedScan = true)

        val advancedBlockingOn =
            DechainerAccessibilityService.isServiceEnabled(app) ||
                DechainerAccessibilityService.isRunning
        WatchdogManager.onAdvancedBlockingChanged(app, advancedBlockingOn)
        if (advancedBlockingOn) {
            AccessibilityKeepAliveService.start(app)
        } else {
            AccessibilityKeepAliveService.stop(app)
        }
        return true
    }
}
