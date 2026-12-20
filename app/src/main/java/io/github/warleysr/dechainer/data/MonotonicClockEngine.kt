package io.github.warleysr.dechainer.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import io.github.warleysr.dechainer.notifications.TimerCheckpointReceiver
import timber.log.Timber
import java.time.LocalDate

/**
 * Reboot- and wall-clock-proof monotonic time source.
 *
 * Every timer is persisted in Device Protected Storage together with the boot id
 * ([Settings.Global.BOOT_COUNT]) and the [SystemClock.elapsedRealtime] at the last checkpoint.
 * Elapsed time is only ever derived from `elapsedRealtime` on the same boot: if the boot count
 * changed, the time between the last checkpoint and the reboot is intentionally discarded and
 * counting resumes from zero on the new boot. Wall-clock time (`currentTimeMillis`) is never used,
 * so changing the system clock through Settings or ADB has no effect on any timer.
 */
object MonotonicClockEngine {

    const val PREFS_NAME = "monotonic_clock_engine_prefs"

    private const val KEY_TIMER_KEYS = "timer_keys"
    private const val TIMER_PREFIX = "timer."
    private const val TIMER_DURATION = ".duration"
    private const val TIMER_ACCUMULATED = ".accumulated"
    private const val TIMER_BOOT = ".boot"
    private const val TIMER_ELAPSED = ".elapsed"

    private const val KEY_DAILY_LAST_DAY = "daily_last_day_epoch"
    private const val KEY_DAILY_ACCUMULATED = "daily_accumulated_ms"
    private const val KEY_DAILY_BOOT = "daily_last_boot_count"
    private const val KEY_DAILY_ELAPSED = "daily_last_elapsed_realtime"

    const val DAILY_MINIMUM_MONOTONIC_MS = 20L * 60 * 60 * 1000
    const val ONE_HOUR_MS = 60L * 60 * 1000

    const val PERSIST_THROTTLE_MS = 15_000L
    const val CHECKPOINT_INTERVAL_MS = 60_000L
    private const val CHECKPOINT_REQUEST_CODE = 0x0C4EC4

    data class TimerState(
        val key: String,
        val durationMs: Long,
        val accumulatedMs: Long,
        val lastBootCount: Int,
        val lastElapsedRealtime: Long,
        val active: Boolean = true
    ) {
        val remainingMs: Long get() = (durationMs - accumulatedMs).coerceAtLeast(0L)
        val expired: Boolean get() = accumulatedMs >= durationMs
    }

    private val prefsLock = Any()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun currentBootCount(context: Context): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
    } catch (_: Exception) {
        0
    }

    fun nowElapsedRealtime(): Long = SystemClock.elapsedRealtime()

    /**
     * Pure monotonic accumulation. On a different boot (or a non-monotonic reading) no time is
     * credited — reboot pauses progress instead of skipping forward.
     */
    fun advanceAccumulated(
        accumulatedMs: Long,
        lastBootCount: Int,
        lastElapsedRealtime: Long,
        nowBootCount: Int,
        nowElapsedRealtime: Long
    ): Long {
        if (lastBootCount != nowBootCount) return accumulatedMs
        if (nowElapsedRealtime < lastElapsedRealtime) return accumulatedMs
        return accumulatedMs + (nowElapsedRealtime - lastElapsedRealtime)
    }

    fun startTimer(
        context: Context,
        key: String,
        durationMs: Long,
        nowElapsed: Long = nowElapsedRealtime(),
        bootCount: Int = currentBootCount(context)
    ): TimerState {
        val state = TimerState(
            key = key,
            durationMs = durationMs.coerceAtLeast(0L),
            accumulatedMs = 0L,
            lastBootCount = bootCount,
            lastElapsedRealtime = nowElapsed
        )
        saveTimer(context, state)
        syncCheckpointAlarm(context)
        return state
    }

    fun createTimer(context: Context, key: String, durationMs: Long): TimerState =
        startTimer(context, key, durationMs)

    fun saveTimer(context: Context, state: TimerState, commit: Boolean = true) {
        synchronized(prefsLock) {
            val prefs = prefs(context)
            val keys = prefs.getStringSet(KEY_TIMER_KEYS, emptySet()).orEmpty().toMutableSet()
            keys.add(state.key)
            prefs.edit(commit = commit) {
                putStringSet(KEY_TIMER_KEYS, keys)
                putLong("$TIMER_PREFIX${state.key}$TIMER_DURATION", state.durationMs)
                putLong("$TIMER_PREFIX${state.key}$TIMER_ACCUMULATED", state.accumulatedMs)
                putInt("$TIMER_PREFIX${state.key}$TIMER_BOOT", state.lastBootCount)
                putLong("$TIMER_PREFIX${state.key}$TIMER_ELAPSED", state.lastElapsedRealtime)
            }
        }
    }

    fun getTimer(
        context: Context,
        key: String,
        nowElapsed: Long = nowElapsedRealtime(),
        bootCount: Int = currentBootCount(context),
        persist: Boolean = false,
        persistCommit: Boolean = false
    ): TimerState? = synchronized(prefsLock) {
        val prefs = prefs(context)
        val keys = prefs.getStringSet(KEY_TIMER_KEYS, emptySet()).orEmpty()
        if (key !in keys) return@synchronized null
        val durationKey = "$TIMER_PREFIX$key$TIMER_DURATION"
        if (!prefs.contains(durationKey)) return@synchronized null

        val stored = TimerState(
            key = key,
            durationMs = prefs.getLong(durationKey, 0L),
            accumulatedMs = prefs.getLong("$TIMER_PREFIX$key$TIMER_ACCUMULATED", 0L),
            lastBootCount = prefs.getInt("$TIMER_PREFIX$key$TIMER_BOOT", bootCount),
            lastElapsedRealtime = prefs.getLong("$TIMER_PREFIX$key$TIMER_ELAPSED", nowElapsed)
        )
        // A lower boot count is stale (e.g. a fallback read of BOOT_COUNT); never regress the baseline.
        if (bootCount < stored.lastBootCount) return@synchronized stored
        val accumulated = advanceAccumulated(
            stored.accumulatedMs,
            stored.lastBootCount,
            stored.lastElapsedRealtime,
            bootCount,
            nowElapsed
        )
        val advanced = stored.copy(
            accumulatedMs = accumulated,
            lastBootCount = bootCount,
            lastElapsedRealtime = nowElapsed
        )
        val bootChanged = stored.lastBootCount != bootCount
        val elapsedSincePersist = nowElapsed - stored.lastElapsedRealtime
        val nonMonotonic = nowElapsed < stored.lastElapsedRealtime
        val throttleDue = bootChanged || nonMonotonic ||
            elapsedSincePersist >= PERSIST_THROTTLE_MS
        if (persist) {
            saveTimer(context, advanced, commit = persistCommit || throttleDue)
        } else if (throttleDue) {
            saveTimer(context, advanced, commit = true)
        }
        advanced
    }

    fun getRemainingMs(
        context: Context,
        key: String,
        nowElapsed: Long = nowElapsedRealtime(),
        bootCount: Int = currentBootCount(context)
    ): Long? {
        val state = getTimer(context, key, nowElapsed, bootCount) ?: return null
        return state.remainingMs
    }

    fun cancelTimer(context: Context, key: String) {
        val removed = synchronized(prefsLock) {
            val prefs = prefs(context)
            val keys = prefs.getStringSet(KEY_TIMER_KEYS, emptySet()).orEmpty().toMutableSet()
            if (!keys.remove(key)) return@synchronized false
            prefs.edit(commit = true) {
                putStringSet(KEY_TIMER_KEYS, keys)
                remove("$TIMER_PREFIX$key$TIMER_DURATION")
                remove("$TIMER_PREFIX$key$TIMER_ACCUMULATED")
                remove("$TIMER_PREFIX$key$TIMER_BOOT")
                remove("$TIMER_PREFIX$key$TIMER_ELAPSED")
            }
            true
        }
        if (removed) syncCheckpointAlarm(context)
    }

    fun checkpoint(context: Context, key: String) {
        getTimer(context, key, persist = true, persistCommit = true)
    }

    /** Credits elapsed monotonic time up to now for every stored timer and the daily accumulator. */
    fun checkpointAll(
        context: Context,
        nowElapsed: Long = nowElapsedRealtime(),
        bootCount: Int = currentBootCount(context),
        commit: Boolean = true
    ) {
        synchronized(prefsLock) {
            val prefs = prefs(context)
            val keys = prefs.getStringSet(KEY_TIMER_KEYS, emptySet()).orEmpty().toList()
            keys.forEach { key ->
                getTimer(
                    context,
                    key,
                    nowElapsed,
                    bootCount,
                    persist = true,
                    persistCommit = commit
                )
            }
            checkpointDaily(context, nowElapsed, bootCount, commit)
        }
        syncCheckpointAlarm(context)
    }

    /**
     * Called on shutdown: credits all elapsed time up to now. If a checkpoint cannot be written
     * (hard reboot), only the time since the previous checkpoint is lost.
     */
    fun onShutdown(context: Context) {
        checkpointAll(context, commit = true)
    }

    /** Reads a persisted timer without advancing or writing it back. */
    private fun readTimerRaw(context: Context, key: String): TimerState? = synchronized(prefsLock) {
        val prefs = prefs(context)
        val keys = prefs.getStringSet(KEY_TIMER_KEYS, emptySet()).orEmpty()
        if (key !in keys) return@synchronized null
        val durationKey = "$TIMER_PREFIX$key$TIMER_DURATION"
        if (!prefs.contains(durationKey)) return@synchronized null
        TimerState(
            key = key,
            durationMs = prefs.getLong(durationKey, 0L),
            accumulatedMs = prefs.getLong("$TIMER_PREFIX$key$TIMER_ACCUMULATED", 0L),
            lastBootCount = prefs.getInt("$TIMER_PREFIX$key$TIMER_BOOT", currentBootCount(context)),
            lastElapsedRealtime = prefs.getLong("$TIMER_PREFIX$key$TIMER_ELAPSED", 0L)
        )
    }

    /** True when at least one persisted monotonic timer still has time remaining. */
    fun hasAnyActiveTimer(context: Context): Boolean {
        val app = context.applicationContext
        val keys = synchronized(prefsLock) {
            prefs(app).getStringSet(KEY_TIMER_KEYS, emptySet()).orEmpty().toList()
        }
        val nowElapsed = nowElapsedRealtime()
        val bootCount = currentBootCount(app)
        return keys.any { key ->
            val stored = readTimerRaw(app, key) ?: return@any false
            val accumulated = advanceAccumulated(
                stored.accumulatedMs,
                stored.lastBootCount,
                stored.lastElapsedRealtime,
                bootCount,
                nowElapsed
            )
            stored.durationMs - accumulated > 0L
        }
    }

    /**
     * Schedules one 60s checkpoint alarm only while a timer or queue entry is active, and cancels it
     * so idle time produces zero wakeups.
     */
    fun syncCheckpointAlarm(context: Context) {
        val app = context.applicationContext
        val alarmManager = app.getSystemService(AlarmManager::class.java) ?: return
        val pendingIntent = checkpointPendingIntent(app)
        val hasQueue = runCatching { LockPolicyEngine.getPendingItems(app).isNotEmpty() }
            .getOrDefault(false)
        if (!hasQueue && !hasAnyActiveTimer(app)) {
            runCatching { alarmManager.cancel(pendingIntent) }
            return
        }
        val triggerAt = nowElapsedRealtime() + CHECKPOINT_INTERVAL_MS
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
            }.onFailure { error -> Timber.w(error, "Failed to schedule checkpoint alarm") }
        }
    }

    private fun checkpointPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context.applicationContext,
        CHECKPOINT_REQUEST_CODE,
        Intent(context.applicationContext, TimerCheckpointReceiver::class.java)
            .setAction(TimerCheckpointReceiver.ACTION_TIMER_CHECKPOINT),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /**
     * Called on `LOCKED_BOOT_COMPLETED` / `BOOT_COMPLETED`. If this is a new boot, the stored
     * baseline is moved to "now" without crediting any time (reboot pauses progress). If the boot
     * was already resumed by an earlier boot broadcast, normal monotonic time since then is kept.
     */
    fun onBootCompleted(
        context: Context,
        nowElapsed: Long = nowElapsedRealtime(),
        bootCount: Int = currentBootCount(context)
    ) {
        synchronized(prefsLock) {
            val prefs = prefs(context)
            val keys = prefs.getStringSet(KEY_TIMER_KEYS, emptySet()).orEmpty().toList()
            keys.forEach { key ->
                val durationKey = "$TIMER_PREFIX$key$TIMER_DURATION"
                if (!prefs.contains(durationKey)) return@forEach
                val storedAccumulated = prefs.getLong("$TIMER_PREFIX$key$TIMER_ACCUMULATED", 0L)
                val storedBoot = prefs.getInt("$TIMER_PREFIX$key$TIMER_BOOT", bootCount)
                if (storedBoot > bootCount) return@forEach
                val storedElapsed = prefs.getLong("$TIMER_PREFIX$key$TIMER_ELAPSED", nowElapsed)
                val accumulated = if (storedBoot == bootCount) {
                    advanceAccumulated(storedAccumulated, storedBoot, storedElapsed, bootCount, nowElapsed)
                } else {
                    storedAccumulated
                }
                saveTimer(
                    context,
                    TimerState(
                        key = key,
                        durationMs = prefs.getLong(durationKey, 0L),
                        accumulatedMs = accumulated,
                        lastBootCount = bootCount,
                        lastElapsedRealtime = nowElapsed
                    )
                )
            }

            if (prefs.contains(KEY_DAILY_LAST_DAY)) {
                val storedAccumulated = prefs.getLong(KEY_DAILY_ACCUMULATED, 0L)
                val storedBoot = prefs.getInt(KEY_DAILY_BOOT, bootCount)
                if (storedBoot <= bootCount) {
                    val storedElapsed = prefs.getLong(KEY_DAILY_ELAPSED, nowElapsed)
                    val accumulated = if (storedBoot == bootCount) {
                        advanceAccumulated(storedAccumulated, storedBoot, storedElapsed, bootCount, nowElapsed)
                    } else {
                        storedAccumulated
                    }
                    prefs.edit(commit = true) {
                        putLong(KEY_DAILY_ACCUMULATED, accumulated)
                        putInt(KEY_DAILY_BOOT, bootCount)
                        putLong(KEY_DAILY_ELAPSED, nowElapsed)
                    }
                }
            }
        }
        syncCheckpointAlarm(context)
    }

    private fun checkpointDaily(
        context: Context,
        nowElapsed: Long,
        bootCount: Int,
        commit: Boolean = false
    ) {
        synchronized(prefsLock) {
            val prefs = prefs(context)
            if (!prefs.contains(KEY_DAILY_LAST_DAY)) return
            val accumulated = advanceAccumulated(
                prefs.getLong(KEY_DAILY_ACCUMULATED, 0L),
                prefs.getInt(KEY_DAILY_BOOT, bootCount),
                prefs.getLong(KEY_DAILY_ELAPSED, nowElapsed),
                bootCount,
                nowElapsed
            )
            prefs.edit(commit = commit) {
                putLong(KEY_DAILY_ACCUMULATED, accumulated)
                putInt(KEY_DAILY_BOOT, bootCount)
                putLong(KEY_DAILY_ELAPSED, nowElapsed)
            }
        }
    }

    /** Monotonic milliseconds accumulated since the last daily reset (reboot pauses progress). */
    fun getMonotonicSinceDailyReset(
        context: Context,
        nowElapsed: Long = nowElapsedRealtime(),
        bootCount: Int = currentBootCount(context)
    ): Long = synchronized(prefsLock) {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_DAILY_LAST_DAY)) return@synchronized 0L
        val storedBoot = prefs.getInt(KEY_DAILY_BOOT, bootCount)
        val storedElapsed = prefs.getLong(KEY_DAILY_ELAPSED, nowElapsed)
        val accumulated = advanceAccumulated(
            prefs.getLong(KEY_DAILY_ACCUMULATED, 0L),
            storedBoot,
            storedElapsed,
            bootCount,
            nowElapsed
        )
        if (storedBoot != bootCount || nowElapsed < storedElapsed ||
            nowElapsed - storedElapsed >= PERSIST_THROTTLE_MS
        ) {
            prefs.edit(commit = true) {
                putLong(KEY_DAILY_ACCUMULATED, accumulated)
                putInt(KEY_DAILY_BOOT, bootCount)
                putLong(KEY_DAILY_ELAPSED, nowElapsed)
            }
        }
        accumulated
    }

    /**
     * Clock-immune daily reset gate. Returns `true` only when BOTH the local calendar day moved
     * forward AND at least 20 monotonic hours accumulated since the previous reset. When it returns
     * `true` the accumulator and day are reset to the new day at `now`.
     *
     * The first call only initializes the baseline and never resets stored counters.
     */
    fun shouldResetDaily(
        context: Context,
        today: LocalDate = LocalDate.now(),
        nowElapsed: Long = nowElapsedRealtime(),
        bootCount: Int = currentBootCount(context)
    ): Boolean = synchronized(prefsLock) {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_DAILY_LAST_DAY)) {
            prefs.edit(commit = true) {
                putLong(KEY_DAILY_LAST_DAY, today.toEpochDay())
                putLong(KEY_DAILY_ACCUMULATED, 0L)
                putInt(KEY_DAILY_BOOT, bootCount)
                putLong(KEY_DAILY_ELAPSED, nowElapsed)
            }
            return@synchronized false
        }

        val lastDayEpoch = prefs.getLong(KEY_DAILY_LAST_DAY, today.toEpochDay())
        val accumulated = advanceAccumulated(
            prefs.getLong(KEY_DAILY_ACCUMULATED, 0L),
            prefs.getInt(KEY_DAILY_BOOT, bootCount),
            prefs.getLong(KEY_DAILY_ELAPSED, nowElapsed),
            bootCount,
            nowElapsed
        )

        val dayMovedForward = today.toEpochDay() > lastDayEpoch
        if (dayMovedForward && accumulated >= DAILY_MINIMUM_MONOTONIC_MS) {
            prefs.edit(commit = true) {
                putLong(KEY_DAILY_LAST_DAY, today.toEpochDay())
                putLong(KEY_DAILY_ACCUMULATED, 0L)
                putInt(KEY_DAILY_BOOT, bootCount)
                putLong(KEY_DAILY_ELAPSED, nowElapsed)
            }
            return@synchronized true
        }

        prefs.edit(commit = false) {
            putLong(KEY_DAILY_ACCUMULATED, accumulated)
            putInt(KEY_DAILY_BOOT, bootCount)
            putLong(KEY_DAILY_ELAPSED, nowElapsed)
        }
        false
    }

    fun resetDailyTracking(
        context: Context,
        today: LocalDate = LocalDate.now(),
        nowElapsed: Long = nowElapsedRealtime(),
        bootCount: Int = currentBootCount(context)
    ) {
        synchronized(prefsLock) {
            prefs(context).edit(commit = true) {
                putLong(KEY_DAILY_LAST_DAY, today.toEpochDay())
                putLong(KEY_DAILY_ACCUMULATED, 0L)
                putInt(KEY_DAILY_BOOT, bootCount)
                putLong(KEY_DAILY_ELAPSED, nowElapsed)
            }
        }
    }
}
