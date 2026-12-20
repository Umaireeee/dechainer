package io.github.warleysr.dechainer.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.notifications.ActivitySpamAlarmReceiver
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.util.ArrayDeque

/**
 * Spam-breaker OS suspension for blocked activities. Three blocked-activity hits for the same
 * package inside [HIT_WINDOW_MS] suspend that package via Device Owner for a monotonic cooldown
 * (60 seconds, escalating to 5 minutes on a repeat inside [ESCALATION_WINDOW_MS]).
 */
object ActivitySpamBreaker {

    const val HIT_COUNT = 3
    const val HIT_WINDOW_MS = 10_000L
    const val SHORT_COOLDOWN_MS = 60_000L
    const val LONG_COOLDOWN_MS = 5L * 60_000L
    const val ESCALATION_WINDOW_MS = 10L * 60_000L

    const val ACTION_SPAM_ALARM = "io.github.warleysr.dechainer.action.ACTIVITY_SPAM_ALARM"
    const val EXTRA_PACKAGE = "package"

    internal const val PREFS_NAME = "activity_spam_breaker_prefs"
    private const val KEY_SUSPENDED_PACKAGES = "spam_suspended_packages"
    private const val KEY_HITS_PREFIX = "blocked_activity_hits:"

    private const val TIMER_PREFIX = "spam_suspension:"
    private const val KEY_LAST_TRIGGER_PREFIX = "last_trigger_elapsed:"
    private const val KEY_LAST_TRIGGER_BOOT_PREFIX = "last_trigger_boot:"

    private val hitsLock = Any()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun timerKey(pkg: String): String = "$TIMER_PREFIX$pkg"

    fun getSuspendedPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_SUSPENDED_PACKAGES, emptySet()).orEmpty().toSet()

    fun isSuspended(context: Context, packageName: String): Boolean =
        packageName in getSuspendedPackages(context)

    fun recordBlockedActivity(context: Context, packageName: String) {
        if (packageName.isBlank() || ProtectedPackages.isProtected(context, packageName)) return
        if (isSuspended(context, packageName)) return

        val app = context.applicationContext
        val now = SystemClock.elapsedRealtime()
        val bootCount = MonotonicClockEngine.currentBootCount(app)
        val prefs = prefs(app)
        val key = KEY_HITS_PREFIX + packageName
        var triggered = false

        synchronized(hitsLock) {
            val deque = ArrayDeque<Long>()
            val stored = prefs.getString(key, null)
            if (stored != null) {
                runCatching {
                    val obj = JSONObject(stored)
                    if (obj.optInt("boot", -1) == bootCount) {
                        val array = obj.optJSONArray("hits")
                        if (array != null) {
                            for (i in 0 until array.length()) {
                                deque.addLast(array.optLong(i))
                            }
                        }
                    }
                }
            }
            while (deque.isNotEmpty()) {
                val earliest = deque.peekFirst() ?: break
                if (now - earliest <= HIT_WINDOW_MS) break
                deque.removeFirst()
            }
            deque.addLast(now)
            if (deque.size >= HIT_COUNT) {
                deque.clear()
                prefs.edit(commit = true) { remove(key) }
                triggered = true
            } else {
                val encoded = JSONObject()
                    .put("boot", bootCount)
                    .put("hits", JSONArray(deque.toList()))
                    .toString()
                prefs.edit(commit = true) { putString(key, encoded) }
            }
        }
        if (triggered) {
            triggerSuspension(app, packageName, now)
        }
    }

    private fun triggerSuspension(context: Context, packageName: String, nowElapsed: Long) {
        if (ProtectedPackages.isProtected(context, packageName)) return
        val bootCount = MonotonicClockEngine.currentBootCount(context)
        val prefs = prefs(context)
        val lastElapsedKey = KEY_LAST_TRIGGER_PREFIX + packageName
        val lastBootKey = KEY_LAST_TRIGGER_BOOT_PREFIX + packageName
        val lastTriggerElapsed = prefs.getLong(lastElapsedKey, -1L)
        val lastTriggerBoot = prefs.getInt(lastBootKey, -1)
        val sameBoot = lastTriggerBoot == bootCount
        val elapsedSinceLast = if (sameBoot && lastTriggerElapsed >= 0L) {
            nowElapsed - lastTriggerElapsed
        } else {
            Long.MAX_VALUE
        }
        val escalated = sameBoot && lastTriggerElapsed >= 0L &&
            elapsedSinceLast in 0..ESCALATION_WINDOW_MS
        val cooldownMs = if (escalated) LONG_COOLDOWN_MS else SHORT_COOLDOWN_MS

        val key = timerKey(packageName)
        val existing = MonotonicClockEngine.getTimer(context, key)
        val existingRemaining = existing?.remainingMs ?: 0L
        val finalRemaining = if (existingRemaining >= cooldownMs) existingRemaining else {
            MonotonicClockEngine.startTimer(context, key, cooldownMs, nowElapsed, bootCount)
            cooldownMs
        }

        val suspended = getSuspendedPackages(context) + packageName
        prefs.edit(commit = true) {
            putStringSet(KEY_SUSPENDED_PACKAGES, suspended)
            putLong(lastElapsedKey, nowElapsed)
            putInt(lastBootKey, bootCount)
        }

        suspendPackage(context, packageName, cooldownMs)
        scheduleAlarm(context, packageName, finalRemaining)
    }

    private fun suspendPackage(context: Context, packageName: String, cooldownMs: Long) {
        val app = context.applicationContext
        if (ProtectedPackages.isProtected(app, packageName)) return
        val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
        val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
        val canManage = runCatching {
            dpm.isAdminActive(admin) || dpm.isDeviceOwnerApp(app.packageName)
        }.getOrDefault(false)
        if (!canManage) return
        val previousHolds = SuspensionCoordinator.getHolds(app, packageName)
        runCatching {
            SuspensionCoordinator.addHold(
                app,
                packageName,
                SuspensionCoordinator.HoldReason.SPAM
            )
        }.onSuccess { suspended ->
            if (suspended && SuspensionCoordinator.HoldReason.SPAM !in previousHolds) {
                SuspensionLogRepository.log(
                    app,
                    packageName,
                    SuspensionReason.BLOCKED_ACTIVITY_SPAM,
                    "Cooldown ${cooldownMs / 1000}s"
                )
            }
        }.onFailure { error ->
            Timber.w(error, "Failed to spam-suspend %s", packageName)
        }
    }

    internal fun isHoldExpired(context: Context, packageName: String): Boolean {
        val app = context.applicationContext
        if (packageName !in getSuspendedPackages(app)) return false
        val timer = MonotonicClockEngine.getTimer(app, timerKey(packageName))
        return timer == null || timer.expired
    }

    internal fun cleanupExpiredMetadata(context: Context, packageName: String) {
        val app = context.applicationContext
        if (!isHoldExpired(app, packageName)) return
        MonotonicClockEngine.cancelTimer(app, timerKey(packageName))
        val suspended = getSuspendedPackages(app)
        if (packageName in suspended) {
            prefs(app).edit(commit = true) {
                putStringSet(KEY_SUSPENDED_PACKAGES, suspended - packageName)
            }
        }
    }

    fun onAlarm(context: Context, packageName: String) {
        val app = context.applicationContext
        val key = timerKey(packageName)
        val timer = MonotonicClockEngine.getTimer(app, key)
        if (timer != null && !timer.expired) {
            scheduleAlarm(app, packageName, timer.remainingMs)
            return
        }
        MonotonicClockEngine.cancelTimer(app, key)

        val suspended = getSuspendedPackages(app)
        if (packageName !in suspended) return
        prefs(app).edit(commit = true) {
            putStringSet(KEY_SUSPENDED_PACKAGES, suspended - packageName)
        }
        SuspensionCoordinator.removeHold(
            app,
            packageName,
            SuspensionCoordinator.HoldReason.SPAM
        )
    }

    /** Re-arms alarms for active cooldowns and releases any that expired while the process was dead. */
    fun reconcile(context: Context) {
        val app = context.applicationContext
        val suspended = getSuspendedPackages(app)
        if (suspended.isEmpty()) return
        val now = MonotonicClockEngine.nowElapsedRealtime()
        val boot = MonotonicClockEngine.currentBootCount(app)
        suspended.toList().forEach { pkg ->
            val timer = MonotonicClockEngine.getTimer(app, timerKey(pkg), now, boot)
            if (timer == null || timer.expired) {
                onAlarm(app, pkg)
            } else {
                scheduleAlarm(app, pkg, timer.remainingMs)
            }
        }
    }

    private fun scheduleAlarm(context: Context, packageName: String, delayMs: Long) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = MonotonicClockEngine.nowElapsedRealtime() + delayMs.coerceAtLeast(1L)
        val intent = Intent(context, ActivitySpamAlarmReceiver::class.java).apply {
            action = ACTION_SPAM_ALARM
            putExtra(EXTRA_PACKAGE, packageName)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context.applicationContext,
            packageName.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
        }.onFailure {
            runCatching {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
            }.onFailure { error -> Timber.w(error, "Failed to schedule spam suspension alarm") }
        }
    }
}
