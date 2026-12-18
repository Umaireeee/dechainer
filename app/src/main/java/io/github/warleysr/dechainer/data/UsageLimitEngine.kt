package io.github.warleysr.dechainer.data

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.models.AppGroup
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.models.TimeWindow
import io.github.warleysr.dechainer.models.UsageAlertStage
import io.github.warleysr.dechainer.notifications.UsageDeadlineReceiver
import io.github.warleysr.dechainer.notifications.UsageWarningNotifier
import io.github.warleysr.dechainer.security.NotificationListenerWatchdog
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.utils.ActiveUsageTracker
import io.github.warleysr.dechainer.utils.ExactAlarmScheduler
import io.github.warleysr.dechainer.utils.UsageAccess
import timber.log.Timber
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Zero-polling enforcement engine for daily/weekly Time Limits, App Groups, Time Windows,
 * Background Media deadlines, and Usage Warnings.
 *
 * Usage accounting relies on [UsageStatsManager.queryEvents] (`ACTIVITY_RESUMED` / `ACTIVITY_PAUSED`
 * across foreground, split-screen, and floating windows) when Usage Access is granted (with an
 * event-driven [ActiveUsageTracker] fallback otherwise), paired with [AlarmManager.setAlarmClock]
 * exact boundaries via [ExactAlarmScheduler] and [DevicePolicyManager.setPackagesSuspended].
 */
object UsageLimitEngine {

    private const val USAGE_PREFS_NAME = "internal_usage_stats"
    private const val GROUP_USAGE_PREFS_NAME = "group_usage_stats"
    private const val ENGINE_PREFS_NAME = "usage_limit_engine_prefs"

    private const val KEY_LAST_EVENT_CURSOR_WALL_MS = "last_event_cursor_wall_ms"
    private const val KEY_LIMIT_SUSPENDED_PACKAGES = "limit_suspended_packages"
    private const val KEY_WINDOW_SUSPENDED_PACKAGES = "window_suspended_packages"

    private const val DEADLINE_REQUEST_CODE = 0x55534701
    private const val WARNING_REQUEST_CODE = 0x55534702

    private val lock = Any()
    private val fallbackTracker = ActiveUsageTracker()

    private var resumedWindows: Set<Pair<String, String>> = emptySet()
    private var lastBackgroundMediaPackages: Set<String> = emptySet()
    private var activeWarningKey: String? = null
    private var activeWarningStageId: String? = null

    internal data class ActivityEvent(
        val packageName: String,
        val className: String,
        val type: Int,
        val timestampMs: Long
    )

    internal data class AggregatedUsage(
        val packageDeltasMs: Map<String, Long>,
        val groupDeltasMs: Map<String, Long>,
        val resumedAtEnd: Set<Pair<String, String>>
    )

    private data class TrackingConfig(
        val group: AppGroup?,
        val appLimitMinutes: Int,
        val groupLimitMinutes: Int,
        val windows: List<TimeWindow>,
        val trackBackgroundMedia: Boolean
    )

    /**
     * Pure event-stream aggregator across simultaneous resumed windows (foreground, split-screen,
     * floating) and active background-media packages without double-counting overlapping time.
     */
    internal fun computeUsageDeltas(
        events: List<ActivityEvent>,
        initiallyResumed: Set<Pair<String, String>>,
        windowStartMs: Long,
        windowEndMs: Long,
        backgroundMediaPackages: Set<String> = emptySet(),
        groupIdFor: (String) -> String?
    ): AggregatedUsage {
        if (windowEndMs <= windowStartMs) {
            return AggregatedUsage(emptyMap(), emptyMap(), initiallyResumed)
        }

        val resumed = initiallyResumed.toMutableSet()
        val pkgDeltas = HashMap<String, Long>()
        val groupDeltas = HashMap<String, Long>()
        var cursor = windowStartMs

        fun accrue(fromMs: Long, toMs: Long) {
            val dt = (toMs - fromMs).coerceAtLeast(0L)
            if (dt <= 0L) return
            val activePkgs = HashSet<String>(resumed.size + backgroundMediaPackages.size).apply {
                resumed.forEach { add(it.first) }
                addAll(backgroundMediaPackages)
            }
            if (activePkgs.isEmpty()) return
            activePkgs.forEach { pkg ->
                pkgDeltas[pkg] = (pkgDeltas[pkg] ?: 0L) + dt
            }
            val activeGroups = HashSet<String>()
            activePkgs.forEach { pkg ->
                groupIdFor(pkg)?.let { activeGroups.add(it) }
            }
            activeGroups.forEach { gid ->
                groupDeltas[gid] = (groupDeltas[gid] ?: 0L) + dt
            }
        }

        val sorted = if (events.size <= 1) events else events.sortedBy { it.timestampMs }
        for (event in sorted) {
            val t = event.timestampMs.coerceIn(cursor, windowEndMs)
            accrue(cursor, t)
            cursor = t

            when (event.type) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    if (event.packageName.isNotBlank()) {
                        resumed.add(event.packageName to event.className)
                    }
                }
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    val exact = event.packageName to event.className
                    if (!resumed.remove(exact) && event.className.isBlank()) {
                        resumed.removeAll { it.first == event.packageName }
                    }
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                UsageEvents.Event.DEVICE_SHUTDOWN -> {
                    resumed.clear()
                }
            }
        }

        accrue(cursor, windowEndMs)
        return AggregatedUsage(pkgDeltas, groupDeltas, resumed.toSet())
    }

    private fun usagePrefs(context: Context) =
        context.applicationContext.getSharedPreferences(USAGE_PREFS_NAME, Context.MODE_PRIVATE)

    private fun groupUsagePrefs(context: Context) =
        context.applicationContext.getSharedPreferences(GROUP_USAGE_PREFS_NAME, Context.MODE_PRIVATE)

    private fun enginePrefs(context: Context) =
        context.applicationContext.getSharedPreferences(ENGINE_PREFS_NAME, Context.MODE_PRIVATE)

    fun isLimitSuspended(context: Context, packageName: String): Boolean = synchronized(lock) {
        packageName in enginePrefs(context).getStringSet(KEY_LIMIT_SUSPENDED_PACKAGES, emptySet()).orEmpty()
    }

    fun isWindowSuspended(context: Context, packageName: String): Boolean = synchronized(lock) {
        packageName in enginePrefs(context).getStringSet(KEY_WINDOW_SUSPENDED_PACKAGES, emptySet()).orEmpty()
    }

    fun isLimitOrWindowSuspended(context: Context, packageName: String): Boolean = synchronized(lock) {
        val ep = enginePrefs(context)
        packageName in ep.getStringSet(KEY_LIMIT_SUSPENDED_PACKAGES, emptySet()).orEmpty() ||
            packageName in ep.getStringSet(KEY_WINDOW_SUSPENDED_PACKAGES, emptySet()).orEmpty()
    }

    /**
     * Central cross-feature suspension guard so one module lifting its suspension never
     * prematurely unsuspends an app still held by another active rule.
     */
    fun shouldKeepSuspended(
        context: Context,
        packageName: String,
        ignoreQuarantine: Boolean = false,
        ignoreOemStore: Boolean = false,
        ignoreNotificationListenerPenalty: Boolean = false,
        ignoreLimitOrWindow: Boolean = false,
        ignoreBrowserPolicy: Boolean = false
    ): Boolean {
        val app = context.applicationContext
        if (runCatching { AppRepository.isManuallySuspended(packageName) }.getOrDefault(false)) return true
        if (FocusMode.isHolding(app, packageName)) return true
        if (packageName in SecurityManager.getActiveImpulseSuspension(app)) return true
        if (!ignoreQuarantine && AutoQuarantineManager.isQuarantined(app, packageName)) return true
        if (!ignoreOemStore && AutoQuarantineManager.isOemStoreSuspended(app, packageName)) return true
        if (!ignoreNotificationListenerPenalty && NotificationListenerWatchdog.isPenaltySuspended(app, packageName)) return true
        if (!ignoreLimitOrWindow && isLimitOrWindowSuspended(app, packageName)) return true
        if (!ignoreBrowserPolicy && BrowserRestrictionsManager.isSuspendedByPolicy(app, packageName)) return true
        return false
    }

    fun getTrackedPackages(context: Context): Set<String> {
        val app = context.applicationContext
        val dailyLimits = app.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyLimits = app.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        val dailyWindows = app.getSharedPreferences(AppTimeWindows.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyWindows = app.getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        val bgMediaPrefs = app.getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, Context.MODE_PRIVATE)

        val result = mutableSetOf<String>()
        result.addAll(AppTimeLimits.readAll(dailyLimits, weeklyLimits).keys)
        result.addAll(AppTimeWindows.readAll(dailyWindows, weeklyWindows).keys)
        result.addAll(AppBackgroundMediaSettings.readAll(bgMediaPrefs))
        runCatching {
            AppGroupRepository.getGroups().forEach { group ->
                if (group.timeLimit.isSet || group.timeWindows.isSet || group.trackBackgroundMedia) {
                    result.addAll(group.packageNames)
                }
            }
        }
        result.remove(app.packageName)
        return result
    }

    fun setForegroundFallback(packageName: String?, context: Context) {
        synchronized(lock) {
            val delta = fallbackTracker.setForeground(packageName, SystemClock.elapsedRealtime()) { pkg ->
                runCatching { AppGroupRepository.getGroupForPackage(pkg)?.id }.getOrNull()
            }
            persistFallbackDelta(context.applicationContext, delta)
        }
    }

    fun setBackgroundMediaPackages(context: Context, packages: Set<String>) {
        val app = context.applicationContext
        synchronized(lock) {
            if (UsageAccess.isGranted(app)) {
                // Flush the interval up to now under the *previous* background-media set first.
                syncFromUsageEventsLocked(app, System.currentTimeMillis(), lastBackgroundMediaPackages)
            } else {
                val delta = fallbackTracker.setBackgroundMedia(packages, SystemClock.elapsedRealtime()) { pkg ->
                    runCatching { AppGroupRepository.getGroupForPackage(pkg)?.id }.getOrNull()
                }
                persistFallbackDelta(app, delta)
            }
            lastBackgroundMediaPackages = packages.toSet()
        }
    }

    fun getAppUsageMillis(context: Context, packageName: String): Long = synchronized(lock) {
        val app = context.applicationContext
        val saved = usagePrefs(app).getLong(packageName, 0L)
        if (UsageAccess.isGranted(app)) {
            val cursor = enginePrefs(app).getLong(KEY_LAST_EVENT_CURSOR_WALL_MS, 0L)
            val isLive = resumedWindows.any { it.first == packageName } || packageName in lastBackgroundMediaPackages
            val live = if (isLive && cursor > 0L) (System.currentTimeMillis() - cursor).coerceAtLeast(0L) else 0L
            saved + live
        } else {
            saved + fallbackTracker.liveMillisForApp(packageName, SystemClock.elapsedRealtime())
        }
    }

    fun getGroupUsageMillis(context: Context, groupId: String, packageNames: Set<String>): Long = synchronized(lock) {
        val app = context.applicationContext
        val saved = groupUsagePrefs(app).getLong(groupId, 0L)
        if (UsageAccess.isGranted(app)) {
            val cursor = enginePrefs(app).getLong(KEY_LAST_EVENT_CURSOR_WALL_MS, 0L)
            val isLive = packageNames.isNotEmpty() && (
                resumedWindows.any { it.first in packageNames } ||
                    lastBackgroundMediaPackages.any { it in packageNames }
                )
            val live = if (isLive && cursor > 0L) (System.currentTimeMillis() - cursor).coerceAtLeast(0L) else 0L
            saved + live
        } else {
            saved + fallbackTracker.liveMillisForGroup(packageNames, SystemClock.elapsedRealtime())
        }
    }

    fun checkDateReset(context: Context, nowDate: LocalDate = LocalDate.now()) {
        val app = context.applicationContext
        synchronized(lock) {
            val today = nowDate.toString()
            val persistedDate = StatsRepository.getLiveUsageDate(app)
            if (persistedDate == null) {
                StatsRepository.setLiveUsageDate(app, today)
                return
            }
            if (persistedDate == today) return

            if (UsageAccess.isGranted(app)) {
                val endOfPrevDayMs = nowDate.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                syncFromUsageEventsLocked(app, endOfPrevDayMs, lastBackgroundMediaPackages)
            } else {
                val delta = fallbackTracker.flush(SystemClock.elapsedRealtime()) { pkg ->
                    runCatching { AppGroupRepository.getGroupForPackage(pkg)?.id }.getOrNull()
                }
                persistFallbackDelta(app, delta)
            }

            val up = usagePrefs(app)
            val prevAppUsage = up.all.mapNotNull { (p, v) ->
                (v as? Long)?.takeIf { it > 0L }?.let { p to it }
            }.toMap()
            val prevTotal = prevAppUsage.values.sum()
            if (prevTotal > 0L) {
                StatsRepository.updateDailyUsage(app, persistedDate, prevTotal, prevAppUsage)
            }

            up.edit(commit = true) { clear() }
            groupUsagePrefs(app).edit(commit = true) { clear() }
            activeWarningKey?.let { key ->
                activeWarningStageId?.let { stageId -> UsageWarningNotifier.cancel(app, key, stageId) }
            }
            activeWarningKey = null
            activeWarningStageId = null
            UsageWarningNotifier.resetAll(app)

            val ep = enginePrefs(app)
            val limitSuspended = ep.getStringSet(KEY_LIMIT_SUSPENDED_PACKAGES, emptySet()).orEmpty().toSet()
            ep.edit(commit = true) {
                remove(KEY_LIMIT_SUSPENDED_PACKAGES)
                putLong(KEY_LAST_EVENT_CURSOR_WALL_MS, nowDate.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
            }
            val releasable = limitSuspended.filterNot { shouldKeepSuspended(app, it, ignoreLimitOrWindow = true) }
            if (releasable.isNotEmpty()) {
                suspendViaDpm(app, releasable.toTypedArray(), false)
            }

            StatsRepository.setLiveUsageDate(app, today)
        }
    }

    fun syncFromUsageEvents(
        context: Context,
        nowWallMs: Long = System.currentTimeMillis(),
        backgroundMediaPackages: Set<String> = lastBackgroundMediaPackages
    ) {
        val app = context.applicationContext
        synchronized(lock) {
            syncFromUsageEventsLocked(app, nowWallMs, backgroundMediaPackages)
        }
    }

    fun evaluateAndSchedule(
        context: Context,
        foregroundPackages: Set<String>,
        backgroundMediaPackages: Set<String> = lastBackgroundMediaPackages,
        stopPlayback: (String) -> Unit = {},
        onForegroundBlocked: (
            pkg: String,
            outsideWindow: Boolean,
            displayName: String,
            displayLimit: Int,
            windows: List<TimeWindow>
        ) -> Unit = { _, _, _, _, _ -> }
    ) {
        val app = context.applicationContext
        synchronized(lock) {
            val today = LocalDate.now()
            checkDateReset(app, today)

            val nowWallMs = System.currentTimeMillis()
            if (UsageAccess.isGranted(app)) {
                syncFromUsageEventsLocked(app, nowWallMs, lastBackgroundMediaPackages)
                lastBackgroundMediaPackages = backgroundMediaPackages.toSet()
            } else {
                val delta = fallbackTracker.flush(SystemClock.elapsedRealtime()) { pkg ->
                    runCatching { AppGroupRepository.getGroupForPackage(pkg)?.id }.getOrNull()
                }
                persistFallbackDelta(app, delta)
                lastBackgroundMediaPackages = backgroundMediaPackages.toSet()
            }

            val ep = enginePrefs(app)
            val limitSuspended = ep.getStringSet(KEY_LIMIT_SUSPENDED_PACKAGES, emptySet()).orEmpty().toMutableSet()
            val windowSuspended = ep.getStringSet(KEY_WINDOW_SUSPENDED_PACKAGES, emptySet()).orEmpty().toMutableSet()
            val nowTime = LocalTime.now()
            val nowMinute = nowTime.hour * 60 + nowTime.minute

            // 1. Reconcile previously suspended packages whose limits or windows opened up.
            val toUnsuspend = mutableSetOf<String>()
            val limitIterator = limitSuspended.iterator()
            while (limitIterator.hasNext()) {
                val pkg = limitIterator.next()
                val cfg = trackingConfigFor(app, pkg)
                val appExhausted = cfg.appLimitMinutes > 0 &&
                    usagePrefs(app).getLong(pkg, 0L) >= TimeUnit.MINUTES.toMillis(cfg.appLimitMinutes.toLong())
                val groupExhausted = cfg.group != null && cfg.groupLimitMinutes > 0 &&
                    groupUsagePrefs(app).getLong(cfg.group.id, 0L) >= TimeUnit.MINUTES.toMillis(cfg.groupLimitMinutes.toLong())
                if (!appExhausted && !groupExhausted) {
                    limitIterator.remove()
                    toUnsuspend.add(pkg)
                }
            }

            val windowIterator = windowSuspended.iterator()
            while (windowIterator.hasNext()) {
                val pkg = windowIterator.next()
                val cfg = trackingConfigFor(app, pkg)
                val insideAllowed = cfg.windows.isEmpty() || cfg.windows.any { it.contains(nowMinute) }
                if (insideAllowed) {
                    windowIterator.remove()
                    toUnsuspend.add(pkg)
                }
            }

            if (toUnsuspend.isNotEmpty()) {
                ep.edit(commit = true) {
                    putStringSet(KEY_LIMIT_SUSPENDED_PACKAGES, limitSuspended)
                    putStringSet(KEY_WINDOW_SUSPENDED_PACKAGES, windowSuspended)
                }
                val releasable = toUnsuspend.filterNot { shouldKeepSuspended(app, it) }
                if (releasable.isNotEmpty()) {
                    suspendViaDpm(app, releasable.toTypedArray(), false)
                }
            }

            // 2. Evaluate active packages (foreground, split-screen/floating, and background media).
            val activeAll = (foregroundPackages + backgroundMediaPackages + resumedWindows.map { it.first }).toSet()
            var earliestDeadlineWallMs: Long? = null
            var primaryFgPkg: String? = null
            var primaryFgConfig: TrackingConfig? = null
            var primaryAppRemainingMs: Long? = null
            var primaryGroupRemainingMs: Long? = null

            val up = usagePrefs(app)
            val gp = groupUsagePrefs(app)
            val warnPrefs = app.getSharedPreferences(UsageWarningSettings.PREFS_NAME, Context.MODE_PRIVATE)
            val warnStages = UsageWarningSettings.loadOrSeedStages(warnPrefs)

            for (pkg in activeAll) {
                val cfg = trackingConfigFor(app, pkg)
                val isFg = pkg in foregroundPackages
                val isBg = pkg in backgroundMediaPackages && cfg.trackBackgroundMedia
                if (!isFg && !isBg) continue

                if (cfg.windows.isNotEmpty()) {
                    val activeWindow = cfg.windows.firstOrNull { it.contains(nowMinute) }
                    if (activeWindow == null) {
                        stopPlayback(pkg)
                        val newlyAdded = windowSuspended.add(pkg)
                        if (newlyAdded) {
                            ep.edit(commit = true) { putStringSet(KEY_WINDOW_SUSPENDED_PACKAGES, windowSuspended) }
                        }
                        if (suspendViaDpm(app, arrayOf(pkg), true) && newlyAdded) {
                            SuspensionLogRepository.log(app, pkg, SuspensionReason.OUTSIDE_TIME_WINDOW)
                        }
                        if (isFg) {
                            onForegroundBlocked(pkg, true, appLabel(app, pkg), 0, cfg.windows)
                        }
                        continue
                    } else {
                        val msUntilEnd = millisUntilMinuteOfDay(nowTime, activeWindow.endMinute)
                        val boundaryWall = nowWallMs + msUntilEnd
                        earliestDeadlineWallMs = minOfNullable(earliestDeadlineWallMs, boundaryWall)
                    }
                }

                var appRemaining: Long? = null
                var groupRemaining: Long? = null
                var limitReached = false

                if (cfg.appLimitMinutes > 0) {
                    val rem = TimeUnit.MINUTES.toMillis(cfg.appLimitMinutes.toLong()) - up.getLong(pkg, 0L)
                    if (rem <= 0L) limitReached = true else appRemaining = rem
                }
                if (cfg.group != null && cfg.groupLimitMinutes > 0) {
                    val rem = TimeUnit.MINUTES.toMillis(cfg.groupLimitMinutes.toLong()) - gp.getLong(cfg.group.id, 0L)
                    if (rem <= 0L) limitReached = true else groupRemaining = rem
                }

                if (limitReached) {
                    stopPlayback(pkg)
                    val newlyAdded = limitSuspended.add(pkg)
                    if (newlyAdded) {
                        ep.edit(commit = true) { putStringSet(KEY_LIMIT_SUSPENDED_PACKAGES, limitSuspended) }
                    }
                    if (suspendViaDpm(app, arrayOf(pkg), true) && newlyAdded) {
                        SuspensionLogRepository.log(app, pkg, SuspensionReason.TIME_LIMIT)
                    }
                    warnStages.forEach { stage ->
                        UsageWarningNotifier.cancel(app, pkg, stage.id)
                        cfg.group?.let { UsageWarningNotifier.cancel(app, it.id, stage.id) }
                    }
                    if (isFg) {
                        val (displayName, displayLimit) = resolveLimitBlame(app, pkg, cfg, up, gp)
                        onForegroundBlocked(pkg, false, displayName, displayLimit, emptyList())
                    }
                    continue
                }

                val minRem = listOfNotNull(appRemaining, groupRemaining).minOrNull()
                if (minRem != null) {
                    earliestDeadlineWallMs = minOfNullable(earliestDeadlineWallMs, nowWallMs + minRem)
                }

                if (isFg && primaryFgPkg == null && minRem != null) {
                    primaryFgPkg = pkg
                    primaryFgConfig = cfg
                    primaryAppRemainingMs = appRemaining
                    primaryGroupRemainingMs = groupRemaining
                }
            }

            // 3. Schedule unlock wakeups for any currently limit/window suspended packages.
            if (limitSuspended.isNotEmpty()) {
                val nextMidnightWall = today.plusDays(1)
                    .atStartOfDay(ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
                earliestDeadlineWallMs = minOfNullable(earliestDeadlineWallMs, nextMidnightWall)
            }
            for (pkg in windowSuspended) {
                val cfg = trackingConfigFor(app, pkg)
                val nextStartMs = cfg.windows.minOfOrNull { w ->
                    millisUntilMinuteOfDay(nowTime, w.startMinute)
                }
                if (nextStartMs != null) {
                    earliestDeadlineWallMs = minOfNullable(earliestDeadlineWallMs, nowWallMs + nextStartMs)
                }
            }

            val deadlinePi = deadlinePendingIntent(app)
            if (earliestDeadlineWallMs != null) {
                ExactAlarmScheduler.schedule(
                    context = app,
                    requestCode = DEADLINE_REQUEST_CODE,
                    triggerWallMs = earliestDeadlineWallMs,
                    operation = deadlinePi
                )
            } else {
                ExactAlarmScheduler.cancel(app, deadlinePi)
            }

            // 4. Zero-polling stage-transition usage warnings for the active foreground app.
            updateUsageWarningsLocked(
                app = app,
                fgPkg = primaryFgPkg,
                fgConfig = primaryFgConfig,
                appRemaining = primaryAppRemainingMs,
                groupRemaining = primaryGroupRemainingMs,
                nowWallMs = nowWallMs,
                warnPrefs = warnPrefs,
                stagesDesc = warnStages.sortedByDescending { it.minutesBefore }
            )
        }
    }

    fun onDeadlineAlarm(context: Context) {
        val app = context.applicationContext
        val fg = DechainerAccessibilityService.visibleAppPackages()
        val bg = synchronized(lock) { lastBackgroundMediaPackages }
        evaluateAndSchedule(app, fg, bg)
    }

    fun onWarningAlarm(context: Context) {
        onDeadlineAlarm(context)
    }

    fun resetForTest(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            usagePrefs(app).edit(commit = true) { clear() }
            groupUsagePrefs(app).edit(commit = true) { clear() }
            enginePrefs(app).edit(commit = true) { clear() }
            fallbackTracker.clear(0L) { null }
            resumedWindows = emptySet()
            lastBackgroundMediaPackages = emptySet()
            activeWarningKey = null
            activeWarningStageId = null
        }
    }

    private fun syncFromUsageEventsLocked(
        app: Context,
        nowWallMs: Long,
        bgMediaPackages: Set<String>
    ) {
        val usm = app.getSystemService(UsageStatsManager::class.java) ?: return
        val todayStartMs = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val ep = enginePrefs(app)
        val storedCursor = ep.getLong(KEY_LAST_EVENT_CURSOR_WALL_MS, 0L)
        val startMs = maxOf(todayStartMs, storedCursor).coerceAtMost(nowWallMs)

        if (storedCursor <= 0L) {
            ep.edit(commit = true) { putLong(KEY_LAST_EVENT_CURSOR_WALL_MS, nowWallMs) }
            return
        }
        if (nowWallMs <= startMs) return

        val rawEvents = runCatching { usm.queryEvents(startMs, nowWallMs) }.getOrNull() ?: return
        val eventsList = mutableListOf<ActivityEvent>()
        val eventOut = UsageEvents.Event()
        while (rawEvents.hasNextEvent()) {
            if (!rawEvents.getNextEvent(eventOut)) break
            val pkg = eventOut.packageName ?: continue
            val cls = eventOut.className ?: ""
            eventsList.add(ActivityEvent(pkg, cls, eventOut.eventType, eventOut.timeStamp))
        }

        val aggregated = computeUsageDeltas(
            events = eventsList,
            initiallyResumed = resumedWindows,
            windowStartMs = startMs,
            windowEndMs = nowWallMs,
            backgroundMediaPackages = bgMediaPackages
        ) { pkg ->
            runCatching { AppGroupRepository.getGroupForPackage(pkg)?.id }.getOrNull()
        }

        resumedWindows = aggregated.resumedAtEnd
        ep.edit(commit = true) { putLong(KEY_LAST_EVENT_CURSOR_WALL_MS, nowWallMs) }

        if (aggregated.packageDeltasMs.isNotEmpty() || aggregated.groupDeltasMs.isNotEmpty()) {
            persistUsageMap(app, aggregated.packageDeltasMs, aggregated.groupDeltasMs)
        }
    }

    private fun persistFallbackDelta(app: Context, delta: ActiveUsageTracker.UsageDelta) {
        if (delta.isEmpty) return
        val pkgMap = delta.activePackages.associateWith { delta.elapsedMs }
        val groupMap = delta.activeGroupIds.associateWith { delta.elapsedMs }
        persistUsageMap(app, pkgMap, groupMap)
    }

    private fun persistUsageMap(
        app: Context,
        packageDeltasMs: Map<String, Long>,
        groupDeltasMs: Map<String, Long>
    ) {
        val up = usagePrefs(app)
        var appUsageUpdated = false
        up.edit(commit = true) {
            packageDeltasMs.forEach { (pkg, dt) ->
                if (dt <= 0L) return@forEach
                val cfg = trackingConfigFor(app, pkg)
                val hasLimit = cfg.appLimitMinutes > 0 || (cfg.group != null && cfg.groupLimitMinutes > 0)
                if (hasLimit) {
                    putLong(pkg, up.getLong(pkg, 0L) + dt)
                    appUsageUpdated = true
                }
            }
        }
        if (appUsageUpdated) {
            val today = LocalDate.now().toString()
            StatsRepository.setLiveUsageDate(app, today)
            val appUsageMap = up.all.mapNotNull { (p, v) ->
                (v as? Long)?.takeIf { it > 0L }?.let { p to it }
            }.toMap()
            StatsRepository.updateDailyUsage(app, today, appUsageMap.values.sum(), appUsageMap)
        }

        if (groupDeltasMs.isNotEmpty()) {
            val gp = groupUsagePrefs(app)
            val groups = runCatching { AppGroupRepository.getGroups() }.getOrDefault(emptyList())
            gp.edit(commit = true) {
                groupDeltasMs.forEach { (gid, dt) ->
                    if (dt <= 0L) return@forEach
                    val group = groups.firstOrNull { it.id == gid }
                    if (group != null && group.timeLimit.todayMinutes() > 0) {
                        putLong(gid, gp.getLong(gid, 0L) + dt)
                    }
                }
            }
        }
    }

    private fun updateUsageWarningsLocked(
        app: Context,
        fgPkg: String?,
        fgConfig: TrackingConfig?,
        appRemaining: Long?,
        groupRemaining: Long?,
        nowWallMs: Long,
        warnPrefs: android.content.SharedPreferences,
        stagesDesc: List<UsageAlertStage>
    ) {
        val warningPi = warningPendingIntent(app)
        val enabled = warnPrefs.getBoolean(UsageWarningSettings.KEY_ENABLED, UsageWarningSettings.DEFAULT_ENABLED)
        if (!enabled || stagesDesc.isEmpty() || fgPkg == null || fgConfig == null) {
            cancelActiveWarning(app)
            ExactAlarmScheduler.cancel(app, warningPi)
            return
        }

        val useGroup = groupRemaining != null && fgConfig.group != null &&
            (appRemaining == null || groupRemaining < appRemaining)
        val key = when {
            useGroup -> fgConfig.group!!.id
            appRemaining != null -> fgPkg
            else -> {
                cancelActiveWarning(app)
                ExactAlarmScheduler.cancel(app, warningPi)
                return
            }
        }
        val remaining = if (useGroup) groupRemaining!! else appRemaining!!
        val enteredStage = stagesDesc.lastOrNull { remaining <= stageMillis(it) }

        if (enteredStage == null) {
            activeWarningStageId?.let { staleId ->
                activeWarningKey?.let { staleKey ->
                    UsageWarningNotifier.cancel(app, staleKey, staleId)
                    UsageWarningNotifier.reset(app, staleKey, staleId)
                }
            }
            activeWarningKey = key
            activeWarningStageId = null
            val delay = (remaining - stageMillis(stagesDesc.first())).coerceAtLeast(500L)
            ExactAlarmScheduler.schedule(app, WARNING_REQUEST_CODE, nowWallMs + delay, warningPi)
            return
        }

        val stageChanged = activeWarningKey != key || activeWarningStageId != enteredStage.id
        if (stageChanged) {
            activeWarningStageId?.let { prevId ->
                activeWarningKey?.let { prevKey -> UsageWarningNotifier.cancel(app, prevKey, prevId) }
            }
            activeWarningKey = key
            activeWarningStageId = enteredStage.id
        }

        if (!UsageWarningNotifier.isDismissed(app, key, enteredStage.id)) {
            if (!UsageWarningNotifier.hasBeenShown(app, key, enteredStage.id) || stageChanged) {
                UsageWarningNotifier.markShown(app, key, enteredStage.id)
                val displayName = if (useGroup) fgConfig.group?.name ?: key else appLabel(app, fgPkg)
                val barMillis = stageMillis(stagesDesc.first())
                UsageWarningNotifier.showOrUpdate(app, key, enteredStage, displayName, remaining, barMillis)
            }
        }

        val nextStage = stagesDesc.firstOrNull { stageMillis(it) < stageMillis(enteredStage) }
        if (nextStage != null) {
            val delay = (remaining - stageMillis(nextStage)).coerceAtLeast(500L)
            ExactAlarmScheduler.schedule(app, WARNING_REQUEST_CODE, nowWallMs + delay, warningPi)
        } else {
            ExactAlarmScheduler.cancel(app, warningPi)
        }
    }

    private fun cancelActiveWarning(app: Context) {
        val key = activeWarningKey
        val stageId = activeWarningStageId
        if (key != null && stageId != null) {
            UsageWarningNotifier.cancel(app, key, stageId)
        }
        activeWarningKey = null
        activeWarningStageId = null
    }

    private fun stageMillis(stage: UsageAlertStage): Long = (stage.minutesBefore * 60_000f).toLong()

    private fun trackingConfigFor(app: Context, pkg: String): TrackingConfig {
        val limitPrefs = app.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyLimitPrefs = app.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        val timeWindowPrefs = app.getSharedPreferences(AppTimeWindows.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyTimeWindowPrefs = app.getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        val bgMediaPrefs = app.getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, Context.MODE_PRIVATE)

        val group = runCatching { AppGroupRepository.getGroupForPackage(pkg) }.getOrNull()
        val appWindows = AppTimeWindows.read(timeWindowPrefs, weeklyTimeWindowPrefs, pkg).todayWindows()
        val appLimitMinutes = AppTimeLimits.read(limitPrefs, weeklyLimitPrefs, pkg).todayMinutes()
        val appBgMedia = AppBackgroundMediaSettings.isEnabled(bgMediaPrefs, pkg)

        return if (group != null) {
            TrackingConfig(
                group = group,
                appLimitMinutes = appLimitMinutes,
                groupLimitMinutes = group.timeLimit.todayMinutes(),
                windows = TimeWindow.intersect(group.timeWindows.todayWindows(), appWindows),
                trackBackgroundMedia = appBgMedia || group.trackBackgroundMedia
            )
        } else {
            TrackingConfig(null, appLimitMinutes, 0, appWindows, appBgMedia)
        }
    }

    private fun resolveLimitBlame(
        app: Context,
        pkg: String,
        cfg: TrackingConfig,
        up: android.content.SharedPreferences,
        gp: android.content.SharedPreferences
    ): Pair<String, Int> {
        var displayName = appLabel(app, pkg)
        var displayLimit = cfg.appLimitMinutes
        if (cfg.group != null && cfg.groupLimitMinutes > 0) {
            val groupReached = gp.getLong(cfg.group.id, 0L) >= TimeUnit.MINUTES.toMillis(cfg.groupLimitMinutes.toLong())
            val appReached = cfg.appLimitMinutes > 0 &&
                up.getLong(pkg, 0L) >= TimeUnit.MINUTES.toMillis(cfg.appLimitMinutes.toLong())
            if (groupReached && !appReached) {
                displayName = cfg.group.name
                displayLimit = cfg.groupLimitMinutes
            }
        }
        return displayName to displayLimit
    }

    private fun millisUntilMinuteOfDay(nowTime: LocalTime, targetMinute: Int): Long {
        val nowMinute = nowTime.hour * 60 + nowTime.minute
        val minutes = if (targetMinute > nowMinute) targetMinute - nowMinute else (1440 - nowMinute) + targetMinute
        val subMinuteMs = nowTime.second * 1000L + (nowTime.nano / 1_000_000L)
        return (minutes * 60_000L - subMinuteMs).coerceAtLeast(1_000L)
    }

    private fun minOfNullable(a: Long?, b: Long?): Long? = when {
        a == null -> b
        b == null -> a
        else -> minOf(a, b)
    }

    private fun appLabel(app: Context, pkg: String): String = runCatching {
        app.packageManager.getApplicationInfo(pkg, 0).loadLabel(app.packageManager).toString()
    }.getOrDefault(pkg)

    private fun suspendViaDpm(context: Context, packages: Array<String>, suspend: Boolean): Boolean {
        if (packages.isEmpty()) return false
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = ComponentName(context, DechainerDeviceAdminReceiver::class.java)
        if (!dpm.isDeviceOwnerApp(context.packageName) && !dpm.isAdminActive(admin)) return false
        return runCatching {
            dpm.setPackagesSuspended(admin, packages, suspend)
            AppRepository.invalidateCache()
            true
        }.onFailure { e ->
            Timber.w(e, "UsageLimitEngine: failed to setPackagesSuspended($suspend)")
        }.getOrDefault(false)
    }

    private fun deadlinePendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            DEADLINE_REQUEST_CODE,
            Intent(context, UsageDeadlineReceiver::class.java).setAction(UsageDeadlineReceiver.ACTION_DEADLINE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun warningPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            WARNING_REQUEST_CODE,
            Intent(context, UsageDeadlineReceiver::class.java).setAction(UsageDeadlineReceiver.ACTION_WARNING_TICK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
}
