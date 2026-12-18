package io.github.warleysr.dechainer.security

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.data.AppBackgroundMediaSettings
import io.github.warleysr.dechainer.data.AppGroupRepository
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.data.AppTimeLimits
import io.github.warleysr.dechainer.data.AppTimeWindows
import io.github.warleysr.dechainer.data.SuspensionLogRepository
import io.github.warleysr.dechainer.data.UsageLimitEngine
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.notifications.MediaSessionMonitorService
import timber.log.Timber

/**
 * Watchdog for [MediaSessionMonitorService] (`enabled_notification_listeners`), mirroring
 * [io.github.warleysr.dechainer.data.AccessibilityBootProtection]:
 *
 * - Auto-reenables `MediaSessionMonitorService` immediately via `WRITE_SECURE_SETTINGS` if revoked.
 * - If re-enable fails, suspends all tracked background-media and time-limited packages via Device Owner
 *   until notification listener access is restored.
 */
object NotificationListenerWatchdog {

    enum class Outcome { NO_ACTION, REENABLED, PENALTY_APPLIED }

    internal const val PREFS_NAME = "notification_listener_watchdog"
    private const val KEY_EXPECTED_ENABLED = "expected_enabled"
    private const val KEY_TRACKED_PACKAGES = "tracked_packages"
    private const val KEY_PENALTY_SUSPENDED_PACKAGES = "penalty_suspended_packages"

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

    fun updateTrackedPackages(context: Context, packages: Set<String>) {
        val selfPkg = context.packageName
        dpPrefs(context).edit(commit = true) {
            putStringSet(KEY_TRACKED_PACKAGES, packages.filterTo(mutableSetOf()) { it != selfPkg })
        }
    }

    fun getPenaltySuspendedPackages(context: Context): Set<String> =
        dpPrefs(context).getStringSet(KEY_PENALTY_SUSPENDED_PACKAGES, emptySet()).orEmpty().toSet()

    fun isPenaltySuspended(context: Context, packageName: String): Boolean =
        packageName in getPenaltySuspendedPackages(context)

    /**
     * Returns all packages configured for background-media tracking, time limits, or time windows,
     * unioned with the persisted device-protected snapshot.
     */
    fun getTrackedMediaAndLimitedPackages(context: Context): Set<String> {
        val app = context.applicationContext
        val result = mutableSetOf<String>()
        result.addAll(dpPrefs(app).getStringSet(KEY_TRACKED_PACKAGES, emptySet()).orEmpty())

        runCatching {
            val bgPrefs = app.getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, Context.MODE_PRIVATE)
            result.addAll(AppBackgroundMediaSettings.readAll(bgPrefs))

            val dailyLimits = app.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
            val weeklyLimits = app.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
            result.addAll(AppTimeLimits.readAll(dailyLimits, weeklyLimits).keys)

            val dailyWindows = app.getSharedPreferences(AppTimeWindows.PREFS_NAME, Context.MODE_PRIVATE)
            val weeklyWindows = app.getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
            result.addAll(AppTimeWindows.readAll(dailyWindows, weeklyWindows).keys)

            AppGroupRepository.getGroups().forEach { group ->
                if (group.trackBackgroundMedia || group.timeLimit.isSet || group.timeWindows.isSet) {
                    result.addAll(group.packageNames)
                }
            }
        }

        result.remove(app.packageName)
        return result
    }

    fun shouldEnforceProtection(context: Context): Boolean {
        if (!isExpectedEnabled(context)) return false
        return !MediaSessionMonitorService.isEnabledInSettings(context)
    }

    fun tryAutoReenable(context: Context): Boolean {
        if (!DechainerAccessibilityService.hasSecureSettingsPermission(context)) return false
        if (!MediaSessionMonitorService.setEnabledInSettings(context, true)) return false
        return MediaSessionMonitorService.isEnabledInSettings(context)
    }

    @Synchronized
    fun enforceIfUnexpectedlyDisabled(context: Context): Outcome {
        val app = context.applicationContext
        if (!shouldEnforceProtection(app)) {
            clearPenaltyIfNeeded(app)
            return Outcome.NO_ACTION
        }
        if (tryAutoReenable(app)) {
            Timber.i("MediaSessionMonitorService was unexpectedly disabled; re-enabled via WRITE_SECURE_SETTINGS")
            clearPenaltyIfNeeded(app)
            return Outcome.REENABLED
        }
        Timber.w("MediaSessionMonitorService was unexpectedly disabled; applying tamper suspension")
        applyDisablePenalty(app)
        return Outcome.PENALTY_APPLIED
    }

    @Synchronized
    fun applyDisablePenalty(context: Context) {
        val app = context.applicationContext
        val targets = getTrackedMediaAndLimitedPackages(app)
        if (targets.isEmpty()) return

        val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
        val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
        if (!dpm.isDeviceOwnerApp(app.packageName) && !dpm.isAdminActive(admin)) return

        runCatching {
            dpm.setPackagesSuspended(admin, targets.toTypedArray(), true)
            val updated = getPenaltySuspendedPackages(app) + targets
            dpPrefs(app).edit(commit = true) {
                putStringSet(KEY_PENALTY_SUSPENDED_PACKAGES, updated)
            }
            AppRepository.invalidateCache()
            targets.forEach { pkg ->
                SuspensionLogRepository.log(
                    app,
                    pkg,
                    SuspensionReason.NOTIFICATION_LISTENER_DISABLED
                )
            }
        }.onFailure { e ->
            Timber.w(e, "Failed to suspend tracked media/limited packages on listener tamper")
        }
    }

    @Synchronized
    fun clearPenaltyIfNeeded(context: Context) {
        val app = context.applicationContext
        val penalized = getPenaltySuspendedPackages(app)
        if (penalized.isEmpty()) return
        if (!MediaSessionMonitorService.isEnabledInSettings(app) && !MediaSessionMonitorService.isConnected) {
            return
        }

        val dpm = app.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
        if (dpm != null && (dpm.isDeviceOwnerApp(app.packageName) || dpm.isAdminActive(admin))) {
            val releasable = penalized.filterNot { pkg ->
                UsageLimitEngine.shouldKeepSuspended(
                    app,
                    pkg,
                    ignoreNotificationListenerPenalty = true
                )
            }
            if (releasable.isNotEmpty()) {
                runCatching {
                    dpm.setPackagesSuspended(admin, releasable.toTypedArray(), false)
                    AppRepository.invalidateCache()
                }
            }
        }
        dpPrefs(app).edit(commit = true) {
            remove(KEY_PENALTY_SUSPENDED_PACKAGES)
        }
    }

    fun register(
        context: Context,
        handler: Handler = Handler(Looper.getMainLooper())
    ): ContentObserver {
        val app = context.applicationContext
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                enforceIfUnexpectedlyDisabled(app)
            }
        }
        runCatching {
            app.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(MediaSessionMonitorService.ENABLED_NOTIFICATION_LISTENERS),
                false,
                observer
            )
        }
        return observer
    }

    fun unregister(context: Context, observer: ContentObserver) {
        runCatching {
            context.applicationContext.contentResolver.unregisterContentObserver(observer)
        }
    }

    @Synchronized
    fun resetForTest(context: Context) {
        dpPrefs(context).edit(commit = true) { clear() }
    }
}
