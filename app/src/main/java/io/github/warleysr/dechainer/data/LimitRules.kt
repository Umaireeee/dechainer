package io.github.warleysr.dechainer.data

import android.content.Context
import io.github.warleysr.dechainer.DechainerAccessibilityService

/**
 * Shared evaluation of app/group limits, allowed windows and background-media tracking so limit
 * editing and suspension reconciliation always agree on whether a restriction is still active.
 */
object LimitRules {
    private const val MS_PER_MINUTE = 60_000L

    fun appLimitMinutesToday(context: Context, packageName: String): Int {
        val app = context.applicationContext
        val daily = app.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
        val weekly = app.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        return AppTimeLimits.read(daily, weekly, packageName).todayMinutes()
    }

    fun isAppLimitReached(context: Context, packageName: String): Boolean {
        val limitMinutes = appLimitMinutesToday(context, packageName)
        if (limitMinutes <= 0) return false
        val used = DechainerAccessibilityService.getAppUsageMillis(context, packageName)
        return used >= limitMinutes.toLong() * MS_PER_MINUTE
    }

    fun isGroupLimitReached(context: Context, group: io.github.warleysr.dechainer.models.AppGroup): Boolean {
        val limitMinutes = group.timeLimit.todayMinutes()
        if (limitMinutes <= 0) return false
        val used = DechainerAccessibilityService.getGroupUsageMillis(
            context,
            group.id,
            group.packageNames
        )
        return used >= limitMinutes.toLong() * MS_PER_MINUTE
    }

    fun isTimeLimitReached(context: Context, packageName: String): Boolean {
        if (isAppLimitReached(context, packageName)) return true
        val group = AppGroupRepository.getGroupForPackage(packageName) ?: return false
        return isGroupLimitReached(context, group)
    }

    fun isOutsideTimeWindow(
        context: Context,
        packageName: String,
        nowMinute: Int = TimeWindowEnforcer.currentMinuteOfDay()
    ): Boolean {
        val windows = TimeWindowEnforcer.todayWindowsFor(context, packageName)
        if (windows.isEmpty()) return false
        return windows.none { it.contains(nowMinute) }
    }

    fun isBackgroundMediaRestricted(
        context: Context,
        packageName: String,
        nowMinute: Int = TimeWindowEnforcer.currentMinuteOfDay()
    ): Boolean {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, Context.MODE_PRIVATE)
        val group = AppGroupRepository.getGroupForPackage(packageName)
        val tracking = AppBackgroundMediaSettings.isEnabled(prefs, packageName) ||
            group?.trackBackgroundMedia == true
        if (!tracking) return false
        if (isOutsideTimeWindow(app, packageName, nowMinute)) return true
        return isTimeLimitReached(app, packageName)
    }
}
