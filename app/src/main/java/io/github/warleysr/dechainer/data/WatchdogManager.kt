package io.github.warleysr.dechainer.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.notifications.MediaSessionMonitorService
import io.github.warleysr.dechainer.notifications.WatchdogAlarmReceiver
import timber.log.Timber

/**
 * Zero-battery dual watchdog manager:
 *
 * - Accessibility watchdog: observes the accessibility setting (ContentObserver), service lifecycle
 *   and direct boot. If Accessibility is disabled, or rapidly toggled off/on via shortcuts, all
 *   controlled apps are suspended, installs are blocked and a mandatory monotonic cooldown starts
 *   (3 minutes, escalating to 10 minutes on repeated toggles). Apps stay suspended until the
 *   cooldown expires even if Accessibility comes right back.
 * - Notification watchdog: observes Notification Access and listener lifecycle. If access is revoked
 *   while any app has Background Media Tracking enabled, media-tracked and controlled apps are
 *   suspended under the same monotonic cooldown.
 *
 * Only OS callbacks, ContentObservers and ELAPSED_REALTIME_WAKEUP alarms are used — no polling.
 */
object WatchdogManager {

    enum class Watchdog { ACCESSIBILITY, NOTIFICATION }

    const val ACTION_WATCHDOG_ALARM = "io.github.warleysr.dechainer.action.WATCHDOG_ALARM"
    const val EXTRA_WATCHDOG = "watchdog"

    const val TIMER_ACCESSIBILITY_PENALTY = "watchdog_accessibility_penalty"
    const val TIMER_NOTIFICATION_PENALTY = "watchdog_notification_penalty"

    const val SHORT_PENALTY_MS = 3L * 60 * 1000
    const val LONG_PENALTY_MS = 10L * 60 * 1000
    const val ESCALATION_WINDOW_MS = 10L * 60 * 1000
    private const val RAPID_TOGGLE_WINDOW_MS = 15_000L
    private const val TAMPER_DEBOUNCE_MS = 150L

    internal const val PREFS_NAME = "watchdog_prefs"
    private const val KEY_ACC_SUSPENDED = "acc_suspended_packages"
    private const val KEY_MEDIA_SUSPENDED = "media_suspended_packages"
    private const val KEY_LAST_ACC_ENABLED_SEEN = "last_acc_enabled_seen"
    private const val KEY_ACC_LAST_CHANGE_ELAPSED = "acc_last_change_elapsed"
    private const val KEY_ACC_LAST_CHANGE_BOOT = "acc_last_change_boot"
    private const val KEY_ACC_LAST_PENALTY_ELAPSED = "acc_last_penalty_elapsed"
    private const val KEY_ACC_LAST_PENALTY_BOOT = "acc_last_penalty_boot"
    private const val KEY_MEDIA_LAST_PENALTY_ELAPSED = "media_last_penalty_elapsed"
    private const val KEY_MEDIA_LAST_PENALTY_BOOT = "media_last_penalty_boot"

    private const val ACC_ALARM_REQUEST_CODE = 0x0A11AC
    private const val MEDIA_ALARM_REQUEST_CODE = 0x0A11ED

    private val tamperGate = TamperGate()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Advanced blocking is the Accessibility service. Both watchdogs only run while it is active;
     * turning it off cleanly releases any held packages, timers and alarms.
     */
    fun isAdvancedBlockingOn(context: Context): Boolean {
        val app = context.applicationContext
        return DechainerAccessibilityService.isRunning ||
            DechainerAccessibilityService.isEnabledInSettings(app) ||
            AccessibilityBootProtection.isExpectedEnabled(app)
    }

    fun onAdvancedBlockingChanged(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        if (!enabled) {
            tamperGate.cancel(Watchdog.ACCESSIBILITY)
            tamperGate.cancel(Watchdog.NOTIFICATION)
            stopAll(app)
            return
        }
        Watchdog.entries.forEach { watchdog ->
            val remaining = getPenaltyRemainingMs(app, watchdog)
            if (remaining > 0L) scheduleAlarm(app, watchdog, remaining)
        }
        // B23: when Advanced Blocking turns on, detect already-revoked Notification Access too.
        if (hasAnyBackgroundMediaTracking(app) && !MediaSessionMonitorService.isEnabled(app)) {
            scheduleNotificationGate(app)
        }
    }

    fun stopAll(context: Context) {
        val app = context.applicationContext
        clearAccessibilityPenalty(app)
        clearNotificationPenalty(app)
    }

    private fun timerKey(watchdog: Watchdog): String = when (watchdog) {
        Watchdog.ACCESSIBILITY -> TIMER_ACCESSIBILITY_PENALTY
        Watchdog.NOTIFICATION -> TIMER_NOTIFICATION_PENALTY
    }

    private fun suspendedKey(watchdog: Watchdog): String = when (watchdog) {
        Watchdog.ACCESSIBILITY -> KEY_ACC_SUSPENDED
        Watchdog.NOTIFICATION -> KEY_MEDIA_SUSPENDED
    }

    private fun lastElapsedKey(watchdog: Watchdog): String = when (watchdog) {
        Watchdog.ACCESSIBILITY -> KEY_ACC_LAST_PENALTY_ELAPSED
        Watchdog.NOTIFICATION -> KEY_MEDIA_LAST_PENALTY_ELAPSED
    }

    private fun lastBootKey(watchdog: Watchdog): String = when (watchdog) {
        Watchdog.ACCESSIBILITY -> KEY_ACC_LAST_PENALTY_BOOT
        Watchdog.NOTIFICATION -> KEY_MEDIA_LAST_PENALTY_BOOT
    }

    // ---------------------------------------------------------------------------------------------
    // Package sets
    // ---------------------------------------------------------------------------------------------

    /** Apps with time limits, schedules, activity rules, reopen cooldowns or media tracking. */
    fun getControlledPackages(context: Context): Set<String> {
        val app = context.applicationContext
        val result = mutableSetOf<String>()
        runCatching {
            val appLimitsDaily = app.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
            val appLimitsWeekly = app.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
            val appWindowsDaily = app.getSharedPreferences(AppTimeWindows.PREFS_NAME, Context.MODE_PRIVATE)
            val appWindowsWeekly = app.getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
            val reopenPrefs = app.getSharedPreferences("reopen_times", Context.MODE_PRIVATE)
            val bgMediaPrefs = app.getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, Context.MODE_PRIVATE)

            result += AppTimeLimits.readAll(appLimitsDaily, appLimitsWeekly).keys
            result += AppTimeWindows.readAll(appWindowsDaily, appWindowsWeekly).keys
            result += reopenPrefs.all.keys
            result += AppBackgroundMediaSettings.readAll(bgMediaPrefs)

            AppGroupRepository.getGroups().forEach { group ->
                if (group.timeLimit.isSet || group.timeWindows.isNotEmpty() || group.trackBackgroundMedia) {
                    result += group.packageNames
                }
            }

            result += ScreenBlockerRepository.getRules(app)
                .mapNotNull { it.packageName.takeIf(String::isNotBlank) }

            val securityPrefs = app.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            result += securityPrefs.getStringSet("accessibility_controlled_packages", emptySet()).orEmpty()
        }.onFailure { Timber.w(it, "Failed to enumerate controlled packages") }
        runCatching {
            result += AccessibilityBootProtection.getControlledPackages(app)
        }.onFailure { Timber.w(it, "Failed to read boot-protected packages") }

        result.removeAll(ProtectedPackages.all(app))
        return result
    }

    fun getMediaTrackedPackages(context: Context): Set<String> {
        val app = context.applicationContext
        val result = mutableSetOf<String>()
        runCatching {
            val bgMediaPrefs = app.getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, Context.MODE_PRIVATE)
            result += AppBackgroundMediaSettings.readAll(bgMediaPrefs)
            AppGroupRepository.getGroups().forEach { group ->
                if (group.trackBackgroundMedia) result += group.packageNames
            }
        }.onFailure { Timber.w(it, "Failed to enumerate media-tracked packages") }
        result.removeAll(ProtectedPackages.all(app))
        return result
    }

    fun hasAnyBackgroundMediaTracking(context: Context): Boolean = getMediaTrackedPackages(context).isNotEmpty()

    private fun getSuspendedSet(context: Context, watchdog: Watchdog): Set<String> =
        prefs(context).getStringSet(suspendedKey(watchdog), emptySet()).orEmpty().toSet()

    fun getHeldPackages(context: Context): Set<String> {
        val p = prefs(context)
        return p.getStringSet(KEY_ACC_SUSPENDED, emptySet()).orEmpty() +
            p.getStringSet(KEY_MEDIA_SUSPENDED, emptySet()).orEmpty()
    }

    fun isPackageHeldByWatchdog(context: Context, packageName: String): Boolean =
        packageName in getHeldPackages(context)

    internal fun isHoldExpired(context: Context, packageName: String): Boolean {
        val app = context.applicationContext
        val acc = getSuspendedSet(app, Watchdog.ACCESSIBILITY)
        val media = getSuspendedSet(app, Watchdog.NOTIFICATION)
        val inAcc = packageName in acc
        val inMedia = packageName in media
        if (!inAcc && !inMedia) return false
        val accActive = inAcc && getPenaltyRemainingMs(app, Watchdog.ACCESSIBILITY) > 0L
        val mediaActive = inMedia && getPenaltyRemainingMs(app, Watchdog.NOTIFICATION) > 0L
        return !accActive && !mediaActive
    }

    internal fun cleanupExpiredMetadata(context: Context, packageName: String) {
        val app = context.applicationContext
        val acc = getSuspendedSet(app, Watchdog.ACCESSIBILITY)
        val media = getSuspendedSet(app, Watchdog.NOTIFICATION)
        val accActive = packageName in acc && getPenaltyRemainingMs(app, Watchdog.ACCESSIBILITY) > 0L
        val mediaActive = packageName in media && getPenaltyRemainingMs(app, Watchdog.NOTIFICATION) > 0L
        val newAcc = if (packageName in acc && !accActive) acc - packageName else acc
        val newMedia = if (packageName in media && !mediaActive) media - packageName else media
        if (newAcc != acc || newMedia != media) {
            prefs(app).edit(commit = true) {
                putStringSet(KEY_ACC_SUSPENDED, newAcc)
                putStringSet(KEY_MEDIA_SUSPENDED, newMedia)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Penalty state / alarms
    // ---------------------------------------------------------------------------------------------

    fun getPenaltyRemainingMs(context: Context, watchdog: Watchdog): Long {
        val app = context.applicationContext
        val key = timerKey(watchdog)
        val timer = MonotonicClockEngine.getTimer(app, key) ?: return 0L
        if (timer.expired) {
            MonotonicClockEngine.cancelTimer(app, key)
            return 0L
        }
        return timer.remainingMs
    }

    fun getAccessibilityPenaltyRemainingMs(context: Context): Long =
        getPenaltyRemainingMs(context, Watchdog.ACCESSIBILITY)

    fun getNotificationPenaltyRemainingMs(context: Context): Long =
        getPenaltyRemainingMs(context, Watchdog.NOTIFICATION)

    fun isPenaltyActive(context: Context, watchdog: Watchdog): Boolean =
        getPenaltyRemainingMs(context, watchdog) > 0L

    private fun startPenalty(context: Context, watchdog: Watchdog, allowEscalation: Boolean = true): Long {
        val app = context.applicationContext
        val now = MonotonicClockEngine.nowElapsedRealtime()
        val boot = MonotonicClockEngine.currentBootCount(app)
        val p = prefs(app)
        val lastElapsed = p.getLong(lastElapsedKey(watchdog), -1L)
        val lastBoot = p.getInt(lastBootKey(watchdog), -1)
        val sameBoot = lastBoot == boot
        val sinceLast = if (sameBoot && lastElapsed >= 0L) now - lastElapsed else Long.MAX_VALUE
        val existing = MonotonicClockEngine.getTimer(app, timerKey(watchdog))
        val existingRemaining = if (existing != null && !existing.expired) existing.remainingMs else 0L

        val escalated = allowEscalation && sameBoot && lastElapsed >= 0L &&
            sinceLast in 0..ESCALATION_WINDOW_MS
        val duration = if (escalated) LONG_PENALTY_MS else SHORT_PENALTY_MS
        val finalRemaining = if (existingRemaining >= duration) {
            existingRemaining
        } else {
            MonotonicClockEngine.startTimer(app, timerKey(watchdog), duration, now, boot)
            duration
        }
        p.edit(commit = true) {
            putLong(lastElapsedKey(watchdog), now)
            putInt(lastBootKey(watchdog), boot)
        }
        return finalRemaining
    }

    private fun scheduleAlarm(context: Context, watchdog: Watchdog, delayMs: Long) {
        val app = context.applicationContext
        val alarmManager = app.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = MonotonicClockEngine.nowElapsedRealtime() + delayMs.coerceAtLeast(1L)
        val intent = Intent(app, WatchdogAlarmReceiver::class.java).apply {
            action = ACTION_WATCHDOG_ALARM
            putExtra(EXTRA_WATCHDOG, watchdog.name)
        }
        val requestCode = when (watchdog) {
            Watchdog.ACCESSIBILITY -> ACC_ALARM_REQUEST_CODE
            Watchdog.NOTIFICATION -> MEDIA_ALARM_REQUEST_CODE
        }
        val pendingIntent = PendingIntent.getBroadcast(
            app,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
        }.onFailure {
            runCatching {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
            }.onFailure { error -> Timber.w(error, "Failed to schedule watchdog alarm") }
        }
    }

    private fun cancelAlarm(context: Context, watchdog: Watchdog) {
        val app = context.applicationContext
        val alarmManager = app.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(app, WatchdogAlarmReceiver::class.java).apply {
            action = ACTION_WATCHDOG_ALARM
            putExtra(EXTRA_WATCHDOG, watchdog.name)
        }
        val requestCode = when (watchdog) {
            Watchdog.ACCESSIBILITY -> ACC_ALARM_REQUEST_CODE
            Watchdog.NOTIFICATION -> MEDIA_ALARM_REQUEST_CODE
        }
        val pendingIntent = PendingIntent.getBroadcast(
            app,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching { alarmManager.cancel(pendingIntent) }
    }

    // ---------------------------------------------------------------------------------------------
    // DPM suspension
    // ---------------------------------------------------------------------------------------------

    private fun canManagePackages(context: Context, dpm: DevicePolicyManager, admin: ComponentName): Boolean =
        runCatching { dpm.isAdminActive(admin) || dpm.isDeviceOwnerApp(context.packageName) }.getOrDefault(false)

    private fun suspendPackages(
        context: Context,
        packages: Set<String>,
        reason: SuspensionReason,
        details: String
    ) {
        val app = context.applicationContext
        val eligible = ProtectedPackages.filterAllowed(app, packages)
        if (eligible.isEmpty()) return
        val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
        val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
        if (!canManagePackages(app, dpm, admin)) return
        eligible.forEach { pkg ->
            val previousHolds = SuspensionCoordinator.getHolds(app, pkg)
            val suspended = SuspensionCoordinator.addHold(
                app,
                pkg,
                SuspensionCoordinator.HoldReason.WATCHDOG
            )
            if (suspended && SuspensionCoordinator.HoldReason.WATCHDOG !in previousHolds) {
                SuspensionLogRepository.log(app, pkg, reason, details)
            }
        }
    }

    private fun releaseWatchdogHolds(context: Context, packages: Set<String>) {
        val app = context.applicationContext
        packages.forEach { pkg ->
            SuspensionCoordinator.removeHold(app, pkg, SuspensionCoordinator.HoldReason.WATCHDOG)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Accessibility watchdog
    // ---------------------------------------------------------------------------------------------

    fun enforceAccessibilityPenalty(context: Context, allowEscalation: Boolean = true) {
        val app = context.applicationContext
        val remaining = startPenalty(app, Watchdog.ACCESSIBILITY, allowEscalation)
        val packages = getControlledPackages(app)
        val suspended = getSuspendedSet(app, Watchdog.ACCESSIBILITY) + packages
        prefs(app).edit(commit = true) {
            putStringSet(KEY_ACC_SUSPENDED, suspended)
        }
        suspendPackages(
            app,
            suspended,
            SuspensionReason.ACCESSIBILITY_DISABLED,
            "Accessibility watchdog cooldown"
        )
        scheduleAlarm(app, Watchdog.ACCESSIBILITY, remaining)
    }

    private fun releaseAccessibilityPenaltyIfDue(context: Context): Boolean {
        val app = context.applicationContext
        if (getPenaltyRemainingMs(app, Watchdog.ACCESSIBILITY) > 0L) {
            scheduleAlarm(app, Watchdog.ACCESSIBILITY, getPenaltyRemainingMs(app, Watchdog.ACCESSIBILITY))
            return false
        }
        cancelAlarm(app, Watchdog.ACCESSIBILITY)
        val held = getSuspendedSet(app, Watchdog.ACCESSIBILITY)
        val mediaHeld = getSuspendedSet(app, Watchdog.NOTIFICATION)
        prefs(app).edit(commit = true) {
            putStringSet(KEY_ACC_SUSPENDED, emptySet<String>())
        }
        releaseWatchdogHolds(app, held - mediaHeld)
        return true
    }

    private fun clearAccessibilityPenalty(context: Context) {
        val app = context.applicationContext
        MonotonicClockEngine.cancelTimer(app, TIMER_ACCESSIBILITY_PENALTY)
        cancelAlarm(app, Watchdog.ACCESSIBILITY)
        val held = getSuspendedSet(app, Watchdog.ACCESSIBILITY)
        val mediaHeld = getSuspendedSet(app, Watchdog.NOTIFICATION)
        prefs(app).edit(commit = true) {
            putStringSet(KEY_ACC_SUSPENDED, emptySet<String>())
        }
        releaseWatchdogHolds(app, held - mediaHeld)
    }

    fun onAccessibilityServiceConnected(context: Context) {
        val app = context.applicationContext
        if (!isAdvancedBlockingOn(app)) return
        val remaining = getPenaltyRemainingMs(app, Watchdog.ACCESSIBILITY)
        if (remaining > 0L) {
            val held = getSuspendedSet(app, Watchdog.ACCESSIBILITY)
            if (held.isNotEmpty()) {
                suspendPackages(
                    app,
                    held,
                    SuspensionReason.ACCESSIBILITY_DISABLED,
                    "Accessibility watchdog cooldown"
                )
            }
            scheduleAlarm(app, Watchdog.ACCESSIBILITY, remaining)
        } else {
            releaseAccessibilityPenaltyIfDue(app)
        }
    }

    private fun scheduleAccessibilityGate(context: Context) {
        val app = context.applicationContext
        tamperGate.schedule(TAMPER_DEBOUNCE_MS, Watchdog.ACCESSIBILITY) {
            processAccessibilityGate(app)
        }
    }

    private fun processAccessibilityGate(context: Context) {
        val app = context.applicationContext
        if (!isAdvancedBlockingOn(app)) {
            stopAll(app)
            return
        }
        AccessibilityBootProtection.scrubShortcutTargets(app)
        val expected = AccessibilityBootProtection.isExpectedEnabled(app)
        if (!expected || DechainerAccessibilityService.disablingService) {
            if (!expected) clearAccessibilityPenalty(app)
            return
        }
        if (!DechainerAccessibilityService.isEnabledInSettings(app)) {
            val existingRemaining = getPenaltyRemainingMs(app, Watchdog.ACCESSIBILITY)
            if (existingRemaining > 0L) {
                scheduleAlarm(app, Watchdog.ACCESSIBILITY, existingRemaining)
                return
            }
            // Auto-heal first; reactive suspension penalty only if the heal fails/is unavailable.
            AccessibilityBootProtection.enforceIfUnexpectedlyDisabled(app)
            return
        }
        releaseAccessibilityPenaltyIfDue(app)
    }

    /** Called from onUnbind/onDestroy. Ignored for legitimate recovery-code disables. */
    fun onAccessibilityServiceLost(context: Context) {
        val app = context.applicationContext
        if (DechainerAccessibilityService.disablingService) return
        if (!isAdvancedBlockingOn(app)) return
        if (!AccessibilityBootProtection.isExpectedEnabled(app)) return
        scheduleAccessibilityGate(app)
    }

    fun onAccessibilitySettingChanged(context: Context) {
        val app = context.applicationContext
        if (!isAdvancedBlockingOn(app)) {
            stopAll(app)
            return
        }
        scheduleAccessibilityGate(app)
    }

    // ---------------------------------------------------------------------------------------------
    // Notification access watchdog
    // ---------------------------------------------------------------------------------------------

    fun enforceNotificationPenalty(context: Context) {
        val app = context.applicationContext
        val remaining = startPenalty(app, Watchdog.NOTIFICATION)
        val packages = getMediaTrackedPackages(app) + getControlledPackages(app)
        val suspended = getSuspendedSet(app, Watchdog.NOTIFICATION) + packages
        prefs(app).edit(commit = true) {
            putStringSet(KEY_MEDIA_SUSPENDED, suspended)
        }
        suspendPackages(
            app,
            suspended,
            SuspensionReason.NOTIFICATION_ACCESS_REVOKED,
            "Notification access watchdog cooldown"
        )
        scheduleAlarm(app, Watchdog.NOTIFICATION, remaining)
    }

    private fun releaseNotificationPenaltyIfDue(context: Context): Boolean {
        val app = context.applicationContext
        if (getPenaltyRemainingMs(app, Watchdog.NOTIFICATION) > 0L) {
            scheduleAlarm(app, Watchdog.NOTIFICATION, getPenaltyRemainingMs(app, Watchdog.NOTIFICATION))
            return false
        }
        cancelAlarm(app, Watchdog.NOTIFICATION)
        val held = getSuspendedSet(app, Watchdog.NOTIFICATION)
        val accHeld = getSuspendedSet(app, Watchdog.ACCESSIBILITY)
        prefs(app).edit(commit = true) {
            putStringSet(KEY_MEDIA_SUSPENDED, emptySet<String>())
        }
        releaseWatchdogHolds(app, held - accHeld)
        return true
    }

    private fun clearNotificationPenalty(context: Context) {
        val app = context.applicationContext
        MonotonicClockEngine.cancelTimer(app, TIMER_NOTIFICATION_PENALTY)
        cancelAlarm(app, Watchdog.NOTIFICATION)
        val held = getSuspendedSet(app, Watchdog.NOTIFICATION)
        val accHeld = getSuspendedSet(app, Watchdog.ACCESSIBILITY)
        prefs(app).edit(commit = true) {
            putStringSet(KEY_MEDIA_SUSPENDED, emptySet<String>())
        }
        releaseWatchdogHolds(app, held - accHeld)
    }

    private fun scheduleNotificationGate(context: Context) {
        val app = context.applicationContext
        tamperGate.schedule(TAMPER_DEBOUNCE_MS, Watchdog.NOTIFICATION) {
            processNotificationGate(app)
        }
    }

    private fun processNotificationGate(context: Context) {
        val app = context.applicationContext
        if (!hasAnyBackgroundMediaTracking(app)) {
            clearNotificationPenalty(app)
            return
        }
        if (MediaSessionMonitorService.isEnabled(app)) {
            releaseNotificationPenaltyIfDue(app)
            return
        }
        if (AccessibilityBootProtection.tryAutoHealNotificationListener(app)) {
            releaseNotificationPenaltyIfDue(app)
            return
        }
        val existingRemaining = getPenaltyRemainingMs(app, Watchdog.NOTIFICATION)
        if (existingRemaining > 0L) {
            scheduleAlarm(app, Watchdog.NOTIFICATION, existingRemaining)
            return
        }
        enforceNotificationPenalty(app)
    }

    fun onNotificationAccessChanged(context: Context) {
        val app = context.applicationContext
        if (!isAdvancedBlockingOn(app)) return
        scheduleNotificationGate(app)
    }

    fun onNotificationAccessRevoked(context: Context) {
        val app = context.applicationContext
        if (!isAdvancedBlockingOn(app)) return
        scheduleNotificationGate(app)
    }

    fun onNotificationAccessRestored(context: Context) {
        val app = context.applicationContext
        if (!isAdvancedBlockingOn(app)) return
        scheduleNotificationGate(app)
    }

    // ---------------------------------------------------------------------------------------------
    // Alarms / boot
    // ---------------------------------------------------------------------------------------------

    fun onAlarm(context: Context, watchdogName: String?) {
        val watchdog = when (watchdogName) {
            Watchdog.ACCESSIBILITY.name -> Watchdog.ACCESSIBILITY
            Watchdog.NOTIFICATION.name -> Watchdog.NOTIFICATION
            else -> return
        }
        val app = context.applicationContext
        if (!isAdvancedBlockingOn(app)) {
            stopAll(app)
            return
        }
        val remaining = getPenaltyRemainingMs(app, watchdog)
        if (remaining > 0L) {
            scheduleAlarm(app, watchdog, remaining)
            return
        }
        when (watchdog) {
            Watchdog.ACCESSIBILITY -> {
                releaseAccessibilityPenaltyIfDue(app)
            }
            Watchdog.NOTIFICATION -> {
                if (!hasAnyBackgroundMediaTracking(app)) {
                    clearNotificationPenalty(app)
                } else {
                    releaseNotificationPenaltyIfDue(app)
                }
            }
        }
    }

    fun onLockedBootCompleted(context: Context) {
        val app = context.applicationContext
        if (!isAdvancedBlockingOn(app)) {
            stopAll(app)
            return
        }
        Watchdog.ACCESSIBILITY.let { watchdog ->
            val remaining = getPenaltyRemainingMs(app, watchdog)
            if (remaining > 0L) scheduleAlarm(app, watchdog, remaining)
            else if (getSuspendedSet(app, watchdog).isNotEmpty()) releaseAccessibilityPenaltyIfDue(app)
        }
        Watchdog.NOTIFICATION.let { watchdog ->
            val remaining = getPenaltyRemainingMs(app, watchdog)
            if (remaining > 0L) scheduleAlarm(app, watchdog, remaining)
            else if (getSuspendedSet(app, watchdog).isNotEmpty()) releaseNotificationPenaltyIfDue(app)
        }
    }

    internal fun resetForTest() {
        tamperGate.cancelAll()
    }
}

/** Coalesces rapid ContentObserver/OS callbacks (~150ms) into one tamper handling pass. */
private class TamperGate {
    private class Pending(val handler: Handler, val runnable: Runnable)

    private val lock = Any()
    private val pending = mutableMapOf<WatchdogManager.Watchdog, Pending>()

    fun schedule(delayMs: Long, watchdog: WatchdogManager.Watchdog, action: () -> Unit) {
        synchronized(lock) {
            pending.remove(watchdog)?.let { previous ->
                previous.handler.removeCallbacks(previous.runnable)
            }
            val handler = Handler(Looper.getMainLooper())
            val runnable = object : Runnable {
                override fun run() {
                    synchronized(lock) {
                        if (pending[watchdog]?.runnable === this) pending.remove(watchdog)
                    }
                    action()
                }
            }
            pending[watchdog] = Pending(handler, runnable)
            handler.postDelayed(runnable, delayMs)
        }
    }

    fun cancel(watchdog: WatchdogManager.Watchdog) {
        synchronized(lock) {
            pending.remove(watchdog)?.let { it.handler.removeCallbacks(it.runnable) }
        }
    }

    fun cancelAll() {
        synchronized(lock) {
            pending.values.forEach { it.handler.removeCallbacks(it.runnable) }
            pending.clear()
        }
    }
}
