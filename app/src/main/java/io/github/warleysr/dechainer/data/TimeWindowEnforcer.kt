package io.github.warleysr.dechainer.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.models.TimeWindow
import io.github.warleysr.dechainer.notifications.SystemEventReceiver
import timber.log.Timber
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * Keeps [SuspensionCoordinator.HoldReason.TIME_WINDOW] holds in sync with the configured allowed
 * windows (including group/app intersections) and schedules exact AlarmManager wakeups at the
 * next window boundary and at midnight.
 */
object TimeWindowEnforcer {

    private const val WINDOW_ALARM_REQUEST_CODE = 0x71AE01
    private const val MIDNIGHT_ALARM_REQUEST_CODE = 0x71AE02

    fun currentMinuteOfDay(): Int {
        val now = LocalTime.now()
        return now.hour * 60 + now.minute
    }

    fun todayWindowsFor(context: Context, packageName: String): List<TimeWindow> {
        val app = context.applicationContext
        val daily = app.getSharedPreferences(AppTimeWindows.PREFS_NAME, Context.MODE_PRIVATE)
        val weekly = app.getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        val appWindows = AppTimeWindows.read(daily, weekly, packageName).todayWindows()
        val group = AppGroupRepository.getGroupForPackage(packageName)
        return if (group != null) {
            TimeWindow.intersect(group.timeWindows.todayWindows(), appWindows)
        } else {
            appWindows
        }
    }

    fun reconcile(context: Context, nowMinute: Int = currentMinuteOfDay()) {
        val app = context.applicationContext
        val candidates = mutableSetOf<String>()
        runCatching {
            val daily = app.getSharedPreferences(AppTimeWindows.PREFS_NAME, Context.MODE_PRIVATE)
            val weekly = app.getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
            candidates += AppTimeWindows.readAll(daily, weekly).keys
            AppGroupRepository.getGroups().forEach { group ->
                if (group.timeWindows.isNotEmpty()) candidates += group.packageNames
            }
        }.onFailure { Timber.w(it, "Failed to enumerate time-window packages") }
        SuspensionCoordinator.getHeldPackages(app).forEach { pkg ->
            if (SuspensionCoordinator.HoldReason.TIME_WINDOW in SuspensionCoordinator.getHolds(app, pkg)) {
                candidates += pkg
            }
        }

        candidates.forEach { pkg ->
            if (ProtectedPackages.isProtected(app, pkg)) return@forEach
            val windows = todayWindowsFor(app, pkg)
            val allowedNow = windows.isEmpty() || windows.any { it.contains(nowMinute) }
            val holds = SuspensionCoordinator.getHolds(app, pkg)
            if (allowedNow) {
                if (SuspensionCoordinator.HoldReason.TIME_WINDOW in holds) {
                    SuspensionCoordinator.removeHold(
                        app,
                        pkg,
                        SuspensionCoordinator.HoldReason.TIME_WINDOW
                    )
                }
            } else if (SuspensionCoordinator.HoldReason.TIME_WINDOW !in holds) {
                val applied = SuspensionCoordinator.addHold(
                    app,
                    pkg,
                    SuspensionCoordinator.HoldReason.TIME_WINDOW
                )
                if (applied) {
                    SuspensionLogRepository.log(
                        app,
                        pkg,
                        SuspensionReason.TIME_WINDOW,
                        "Outside allowed time window"
                    )
                }
            }
        }
    }

    fun scheduleNextBoundary(context: Context) {
        val app = context.applicationContext
        val alarmManager = app.getSystemService(AlarmManager::class.java)
        val now = LocalTime.now()
        val nowMinute = now.hour * 60 + now.minute

        val candidatePackages = mutableSetOf<String>()
        runCatching {
            val daily = app.getSharedPreferences(AppTimeWindows.PREFS_NAME, Context.MODE_PRIVATE)
            val weekly = app.getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
            candidatePackages += AppTimeWindows.readAll(daily, weekly).keys
            AppGroupRepository.getGroups().forEach { group ->
                if (group.timeWindows.isNotEmpty()) candidatePackages += group.packageNames
            }
        }.onFailure { Timber.w(it, "Failed to enumerate time-window packages") }

        val pendingIntent = boundaryPendingIntent(app)
        if (candidatePackages.isEmpty()) {
            runCatching { alarmManager?.cancel(pendingIntent) }
            return
        }
        if (alarmManager == null) return

        var nextDelayMinutes = 1440 - nowMinute
        candidatePackages.forEach { pkg ->
            val windows = todayWindowsFor(app, pkg)
            if (windows.isEmpty()) return@forEach
            windows.forEach { window ->
                val delay = window.nextBoundaryDelayMinutes(nowMinute)
                if (delay in 1 until nextDelayMinutes) nextDelayMinutes = delay
            }
        }

        val msIntoMinute = now.second * 1000L + now.nano / 1_000_000L
        val delayMs = (nextDelayMinutes * 60_000L - msIntoMinute).coerceAtLeast(1000L)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        runCatching {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                pendingIntent
            )
        }.onFailure {
            runCatching {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAt,
                    pendingIntent
                )
            }.onFailure { error -> Timber.w(error, "Failed to schedule time-window boundary alarm") }
        }
    }

    fun scheduleMidnightRollover(context: Context) {
        val app = context.applicationContext
        val alarmManager = app.getSystemService(AlarmManager::class.java) ?: return
        val now = LocalDateTime.now()
        val nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay()
        val delayMs = Duration.between(now, nextMidnight).toMillis().coerceAtLeast(1000L)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        val pendingIntent = midnightPendingIntent(app)
        runCatching {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                pendingIntent
            )
        }.onFailure {
            runCatching {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAt,
                    pendingIntent
                )
            }.onFailure { error -> Timber.w(error, "Failed to schedule midnight rollover alarm") }
        }
    }

    private fun boundaryPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context.applicationContext,
        WINDOW_ALARM_REQUEST_CODE,
        Intent(context.applicationContext, SystemEventReceiver::class.java)
            .setAction(SystemEventReceiver.ACTION_TIME_WINDOW_BOUNDARY),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun midnightPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context.applicationContext,
        MIDNIGHT_ALARM_REQUEST_CODE,
        Intent(context.applicationContext, SystemEventReceiver::class.java)
            .setAction(SystemEventReceiver.ACTION_MIDNIGHT_ROLLOVER),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}
