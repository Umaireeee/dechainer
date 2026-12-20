package io.github.warleysr.dechainer.data

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.notifications.MediaSessionMonitorService
import timber.log.Timber

/**
 * Protects Accessibility-backed rules across reboots and unexpected disables:
 *
 * 1. Mirrors the expected-enabled flag and controlled packages in Device Protected Storage so a
 *    direct-boot-aware receiver can suspend controlled apps during `LOCKED_BOOT_COMPLETED` (before
 *    the user unlocks the device, including after hard reboots where `ACTION_SHUTDOWN` never ran)
 *    as well as on `ACTION_SHUTDOWN`.
 * 2. After unlock (`BOOT_COMPLETED`, or live via a `ContentObserver` on
 *    `ENABLED_ACCESSIBILITY_SERVICES`), if Accessibility was disabled outside a legitimate flow,
 *    re-enables it immediately when `WRITE_SECURE_SETTINGS` is held or falls back to
 *    [DechainerAccessibilityService.applyDisablePenalty].
 */
object AccessibilityBootProtection {

    enum class Outcome { NO_ACTION, REENABLED, PENALTY_APPLIED }

    internal const val PREFS_NAME = "accessibility_boot_protection"
    private const val KEY_EXPECTED_ENABLED = "expected_enabled"
    private const val KEY_CONTROLLED_PACKAGES = "controlled_packages"
    private const val AUTO_HEAL_COOLDOWN_MS = 2_000L

    private val lastReenableAttemptMs = java.util.WeakHashMap<Context, Long>()
    private val lastNotificationHealAttemptMs = java.util.WeakHashMap<Context, Long>()

    @Synchronized
    private fun beginAutoHealAttempt(
        attempts: java.util.WeakHashMap<Context, Long>,
        context: Context
    ): Boolean {
        val app = context.applicationContext
        val now = android.os.SystemClock.elapsedRealtime()
        val last = attempts[app]
        if (last != null && now >= last && now - last < AUTO_HEAL_COOLDOWN_MS) return false
        attempts[app] = now
        return true
    }

    private fun dpPrefs(context: Context): SharedPreferences =
        context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isExpectedEnabled(context: Context): Boolean =
        dpPrefs(context).getBoolean(KEY_EXPECTED_ENABLED, false)

    fun recordExpectedEnabled(context: Context, expected: Boolean) {
        dpPrefs(context).edit(commit = true) {
            putBoolean(KEY_EXPECTED_ENABLED, expected)
        }
    }

    fun getControlledPackages(context: Context): Set<String> =
        dpPrefs(context).getStringSet(KEY_CONTROLLED_PACKAGES, emptySet()).orEmpty().toSet()

    fun updateControlledPackages(context: Context, packages: Set<String>) {
        dpPrefs(context).edit(commit = true) {
            putStringSet(KEY_CONTROLLED_PACKAGES, packages.toSet())
        }
    }

    /**
     * Direct-boot-safe: reads only from Device Protected Storage and suspends controlled packages
     * via Device Owner so they stay blocked until [DechainerAccessibilityService.onServiceConnected]
     * unsuspends them.
     */
    fun suspendControlledForBoot(context: Context): Boolean {
        if (!isExpectedEnabled(context)) return false
        val app = context.applicationContext
        val packages = ProtectedPackages.filterAllowed(
            app,
            getControlledPackages(app) +
                WatchdogManager.getControlledPackages(app) +
                WatchdogManager.getHeldPackages(app)
        )
        if (packages.isEmpty()) return false

        val applied = SuspensionCoordinator.addHolds(
            app,
            packages,
            SuspensionCoordinator.HoldReason.BOOT_LOCK
        )
        return applied.isNotEmpty()
    }

    /**
     * True when Accessibility should be active (not legitimately disabled) yet is missing from
     * `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`.
     */
    fun shouldEnforceProtection(context: Context): Boolean {
        if (!isExpectedEnabled(context)) return false
        if (DechainerAccessibilityService.disablingService) return false
        return !DechainerAccessibilityService.isEnabledInSettings(context)
    }

    /**
     * Attempts to turn the Accessibility Service back on directly using `WRITE_SECURE_SETTINGS`.
     * Returns false when the permission is missing or writing fails.
     */
    fun tryAutoReenable(context: Context): Boolean {
        if (!DechainerAccessibilityService.hasSecureSettingsPermission(context)) return false
        if (!beginAutoHealAttempt(lastReenableAttemptMs, context)) return false
        return DechainerAccessibilityService.setEnabledInSettings(context, true)
    }

    /**
     * Removes Déchaîner from the system accessibility shortcut targets. Other targets are preserved.
     */
    fun scrubShortcutTargets(context: Context): Boolean {
        if (!DechainerAccessibilityService.hasSecureSettingsPermission(context)) return false
        val self = ComponentName(context, DechainerAccessibilityService::class.java)
        val resolver = context.contentResolver
        var changed = false
        listOf(
            "accessibility_shortcut_target_service",
            "accessibility_button_targets",
            "accessibility_gesture_targets"
        ).forEach { key ->
            val raw = runCatching { Settings.Secure.getString(resolver, key) }.getOrNull()
            if (raw.isNullOrBlank()) return@forEach
            val tokens = raw.split(':')
            val filtered = tokens.filterNot { token ->
                val trimmed = token.trim()
                if (trimmed.isEmpty()) return@filterNot false
                val parsed = ComponentName.unflattenFromString(trimmed)
                parsed == self || trimmed.contains("DechainerAccessibilityService")
            }
            if (filtered.size != tokens.size) {
                val updated = filtered.filter { it.isNotBlank() }.joinToString(":")
                val newValue: String? = if (updated.isEmpty()) null else updated
                runCatching {
                    Settings.Secure.putString(resolver, key, newValue)
                    changed = true
                }.onFailure { Timber.w(it, "Failed to scrub %s", key) }
            }
        }
        return changed
    }

    /**
     * Auto-heals `enabled_notification_listeners` while preserving every other listener. Requires
     * WRITE_SECURE_SETTINGS; returns true only when [NotificationManager] confirms the grant
     * afterwards (Android 15/16 may ignore direct Settings.Secure writes).
     */
    fun tryAutoHealNotificationListener(context: Context): Boolean {
        if (!DechainerAccessibilityService.hasSecureSettingsPermission(context)) return false
        if (!beginAutoHealAttempt(lastNotificationHealAttemptMs, context)) return false
        val app = context.applicationContext
        val target = MediaSessionMonitorService.componentName(app)
        val resolver = app.contentResolver
        val raw = runCatching {
            Settings.Secure.getString(resolver, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        val tokens = raw.split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        val alreadyPresent = tokens.any { token ->
            runCatching { ComponentName.unflattenFromString(token) == target }.getOrDefault(false)
        }
        if (!alreadyPresent) {
            val updated = (tokens + target.flattenToString()).joinToString(":")
            val written = runCatching {
                Settings.Secure.putString(resolver, "enabled_notification_listeners", updated)
                true
            }.onFailure { Timber.w(it, "Failed to auto-heal notification listener access") }
                .getOrDefault(false)
            if (!written) return false
        }
        val notificationManager = app.getSystemService(NotificationManager::class.java)
            ?: return false
        return runCatching {
            notificationManager.isNotificationListenerAccessGranted(target)
        }.getOrDefault(false)
    }

    /**
     * Called on `BOOT_COMPLETED` and when settings/access change: auto-heals first if permitted,
     * otherwise applies the reactive disable penalty.
     */
    fun enforceIfUnexpectedlyDisabled(context: Context): Outcome {
        if (!shouldEnforceProtection(context)) return Outcome.NO_ACTION
        scrubShortcutTargets(context)
        if (tryAutoReenable(context)) {
            Timber.i("Accessibility service was unexpectedly disabled; re-enabled via WRITE_SECURE_SETTINGS")
            return Outcome.REENABLED
        }
        Timber.w("Accessibility service was unexpectedly disabled; applying disable penalty")
        WatchdogManager.enforceAccessibilityPenalty(context)
        DechainerAccessibilityService.applyDisablePenalty(context)
        return Outcome.PENALTY_APPLIED
    }
}
