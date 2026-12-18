package io.github.warleysr.dechainer.security

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import io.github.warleysr.dechainer.activities.MainActivity
import io.github.warleysr.dechainer.notifications.DelayLockNotifier
import io.github.warleysr.dechainer.notifications.DelayLockReceiver
import org.json.JSONArray
import org.json.JSONObject

/**
 * Injectable monotonic + wall-clock + boot-count time provider for [DelayLockManager]
 * and [PatternAuthManager], enabling deterministic unit testing.
 */
interface TimeSource {
    fun elapsedRealtime(): Long
    fun wallClockMillis(): Long
    fun bootCount(context: Context): Int
}

object SystemTimeSource : TimeSource {
    override fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()

    override fun wallClockMillis(): Long = System.currentTimeMillis()

    override fun bootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)
}

/**
 * Granular global-delay lock engine.
 *
 * - Tightening any restriction or increasing the global delay applies immediately.
 * - Loosening any individual rule queues ONLY that specific rule key for the global delay
 *   (or `max(globalDelay, 72h)` for critical rules like [KEY_NUCLEAR_REMOVAL] and [KEY_SELF_UPDATE]).
 * - Decreasing the global delay waits out the *current* global delay first.
 * - Countdown expiry opens a 15-minute unlock window for that single rule, then auto-relocks.
 * - Progress advances strictly from monotonic `elapsedRealtime()` combined with `BOOT_COUNT` and
 *   a persisted wall-clock high-water mark so manual clock changes, timezone shifts,
 *   `cmd alarm set-time`, or offline reboots can never skip or fast-forward a countdown.
 */
object DelayLockManager {

    const val PREFS_NAME = "delay_lock_prefs"

    const val DEFAULT_GLOBAL_DELAY_MS = 24L * 60 * 60 * 1000 // 1d 0h 0m
    const val MIN_GLOBAL_DELAY_MS = 60_000L // 1 minute
    const val MAX_GLOBAL_DELAY_MS = 365L * 24 * 60 * 60 * 1000 // 365 days
    const val UNLOCK_WINDOW_MS = 15L * 60 * 1000 // 15 minutes
    const val MIN_CRITICAL_DELAY_MS = 72L * 60 * 60 * 1000 // 72 hours floor

    const val KEY_GLOBAL_DELAY_DECREASE = "global_delay_decrease"
    const val KEY_NUCLEAR_REMOVAL = "nuclear_removal"
    const val KEY_SELF_UPDATE = "self_update"
    const val KEY_PATTERN_RESET = "pattern_reset"
    const val KEY_BRAVE_POLICY = "brave_policy"
    const val KEY_AUTO_QUARANTINE = "auto_quarantine"
    const val KEY_KEEP_ALIVE = "keep_alive_notification"
    const val KEY_PERMANENT_EDIT = "permanent_restrictions_edit"
    const val KEY_PERMANENT_IMPORT_CANCEL = "permanent_import_cancel"

    fun appLimitKey(pkg: String): String = "app_limit:$pkg"
    fun appWindowKey(pkg: String): String = "app_window:$pkg"
    fun appBlockKey(pkg: String): String = "app_block:$pkg"
    fun appSuspendKey(pkg: String): String = "app_suspend:$pkg"
    fun appUninstallKey(pkg: String): String = "app_uninstall:$pkg"
    fun appBgMediaKey(pkg: String): String = "app_bg_media:$pkg"
    fun appGroupKey(id: String): String = "app_group:$id"
    fun appRestrictionsKey(pkg: String): String = "app_restrictions:$pkg"
    fun sysRestrictionKey(key: String): String = "sys_restriction:$key"
    fun permanentKey(key: String): String = "permanent:$key"
    fun quarantineKey(pkg: String): String = "quarantine:$pkg"

    private const val KEY_GLOBAL_DELAY_MS = "global_delay_ms"
    private const val KEY_LAST_ELAPSED_MS = "last_elapsed_ms"
    private const val KEY_LAST_BOOT_COUNT = "last_boot_count"
    private const val KEY_LAST_WALL_MS = "last_wall_ms"
    private const val KEY_HIGH_WATER_WALL_MS = "high_water_wall_ms"
    private const val KEY_ENTRIES_JSON = "entries_json"

    private const val ALARM_REQUEST_CODE = 0x444C5901

    @Volatile
    var timeSource: TimeSource = SystemTimeSource

    enum class EntryStatus {
        PENDING,
        UNLOCKED
    }

    data class DelayEntry(
        val key: String,
        val label: String,
        val targetDurationMs: Long,
        val accumulatedMs: Long,
        val windowRemainingMs: Long,
        val payload: String? = null
    ) {
        val status: EntryStatus
            get() = if (windowRemainingMs >= 0L) EntryStatus.UNLOCKED else EntryStatus.PENDING

        val countdownRemainingMs: Long
            get() = (targetDurationMs - accumulatedMs).coerceAtLeast(0L)
    }

    sealed interface QueueResult {
        data class Queued(val entry: DelayEntry) : QueueResult
        data class AlreadyPending(val entry: DelayEntry) : QueueResult
        data class AlreadyUnlocked(val entry: DelayEntry) : QueueResult
    }

    sealed interface GlobalDelayChangeResult {
        data object AppliedImmediately : GlobalDelayChangeResult
        data object Unchanged : GlobalDelayChangeResult
        data class QueuedDecrease(val entry: DelayEntry, val targetDelayMs: Long) : GlobalDelayChangeResult
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun getGlobalDelayMs(context: Context): Long {
        val stored = prefs(context).getLong(KEY_GLOBAL_DELAY_MS, DEFAULT_GLOBAL_DELAY_MS)
        return stored.coerceIn(MIN_GLOBAL_DELAY_MS, MAX_GLOBAL_DELAY_MS)
    }

    @Synchronized
    fun getHighWaterWallMs(context: Context): Long {
        return prefs(context).getLong(KEY_HIGH_WATER_WALL_MS, 0L)
    }

    /**
     * Advances all countdowns and active unlock windows using monotonic elapsed uptime and
     * boot-count verification. Returns the up-to-date list of active entries.
     */
    @Synchronized
    fun sync(context: Context): List<DelayEntry> {
        val appContext = context.applicationContext
        val p = prefs(appContext)

        val nowElapsed = timeSource.elapsedRealtime().coerceAtLeast(0L)
        val nowWall = timeSource.wallClockMillis()
        val nowBoot = timeSource.bootCount(appContext)

        val lastElapsed = p.getLong(KEY_LAST_ELAPSED_MS, -1L)
        val lastBoot = p.getInt(KEY_LAST_BOOT_COUNT, -1)
        val highWaterWall = maxOf(p.getLong(KEY_HIGH_WATER_WALL_MS, 0L), nowWall)

        val rebooted = lastElapsed >= 0L &&
            ((lastBoot != -1 && nowBoot != -1 && nowBoot != lastBoot) || nowElapsed < lastElapsed)

        val delta = when {
            lastElapsed < 0L -> 0L
            rebooted -> nowElapsed
            else -> (nowElapsed - lastElapsed).coerceAtLeast(0L)
        }

        val currentEntries = decodeEntries(p.getString(KEY_ENTRIES_JSON, null))
        val hadNuclear = currentEntries.any { it.key == KEY_NUCLEAR_REMOVAL }
        var structureChanged = false
        val updated = mutableListOf<DelayEntry>()

        for (entry in currentEntries) {
            if (entry.status == EntryStatus.PENDING) {
                val newAcc = entry.accumulatedMs + delta
                if (newAcc < entry.targetDurationMs) {
                    updated.add(entry.copy(accumulatedMs = newAcc))
                } else {
                    val overflow = newAcc - entry.targetDurationMs
                    if (overflow < UNLOCK_WINDOW_MS) {
                        structureChanged = true
                        updated.add(
                            entry.copy(
                                accumulatedMs = entry.targetDurationMs,
                                windowRemainingMs = UNLOCK_WINDOW_MS - overflow
                            )
                        )
                    } else {
                        structureChanged = true
                    }
                }
            } else {
                val newWindow = entry.windowRemainingMs - delta
                if (newWindow > 0L) {
                    updated.add(entry.copy(windowRemainingMs = newWindow))
                } else {
                    structureChanged = true
                }
            }
        }

        val nuclearEntry = updated.firstOrNull { it.key == KEY_NUCLEAR_REMOVAL }
        val hasNuclear = nuclearEntry != null
        p.edit {
            putLong(KEY_LAST_ELAPSED_MS, nowElapsed)
            putInt(KEY_LAST_BOOT_COUNT, nowBoot)
            putLong(KEY_LAST_WALL_MS, nowWall)
            putLong(KEY_HIGH_WATER_WALL_MS, highWaterWall)
            putString(KEY_ENTRIES_JSON, encodeEntries(updated))
        }

        if (hadNuclear || hasNuclear) {
            runCatching { DelayLockNotifier.syncWithEntry(appContext, nuclearEntry) }
        }
        if (structureChanged) {
            runCatching { scheduleNextAlarm(appContext, updated) }
        }
        return updated
    }

    /**
     * Increases take effect immediately; decreases must wait out the *current* global delay
     * unless [KEY_GLOBAL_DELAY_DECREASE] is currently inside its 15-minute unlock window.
     */
    @Synchronized
    fun requestGlobalDelayChange(
        context: Context,
        newDelayMs: Long,
        label: String = "Decrease global delay"
    ): GlobalDelayChangeResult {
        val appContext = context.applicationContext
        val entries = sync(appContext).toMutableList()
        val current = getGlobalDelayMs(appContext)
        val clamped = newDelayMs.coerceIn(MIN_GLOBAL_DELAY_MS, MAX_GLOBAL_DELAY_MS)

        if (clamped == current) {
            return GlobalDelayChangeResult.Unchanged
        }

        if (clamped > current) {
            entries.removeAll { it.key == KEY_GLOBAL_DELAY_DECREASE }
            saveEntriesAndAnchor(appContext, entries, commit = true, newGlobalDelayMs = clamped)
            return GlobalDelayChangeResult.AppliedImmediately
        }

        val existing = entries.firstOrNull { it.key == KEY_GLOBAL_DELAY_DECREASE }
        if (existing != null && existing.status == EntryStatus.UNLOCKED) {
            entries.removeAll { it.key == KEY_GLOBAL_DELAY_DECREASE }
            saveEntriesAndAnchor(appContext, entries, commit = true, newGlobalDelayMs = clamped)
            return GlobalDelayChangeResult.AppliedImmediately
        }

        if (existing != null) {
            val updatedEntry = existing.copy(label = label, payload = clamped.toString())
            val idx = entries.indexOfFirst { it.key == KEY_GLOBAL_DELAY_DECREASE }
            entries[idx] = updatedEntry
            saveEntriesAndAnchor(appContext, entries, commit = true)
            return GlobalDelayChangeResult.QueuedDecrease(updatedEntry, clamped)
        }

        val newEntry = DelayEntry(
            key = KEY_GLOBAL_DELAY_DECREASE,
            label = label,
            targetDurationMs = current,
            accumulatedMs = 0L,
            windowRemainingMs = -1L,
            payload = clamped.toString()
        )
        entries.add(newEntry)
        saveEntriesAndAnchor(appContext, entries, commit = true)
        return GlobalDelayChangeResult.QueuedDecrease(newEntry, clamped)
    }

    /** Applies a queued global delay decrease once [KEY_GLOBAL_DELAY_DECREASE] is unlocked. */
    @Synchronized
    fun applyPendingGlobalDelayDecrease(context: Context): Boolean {
        val appContext = context.applicationContext
        val entries = sync(appContext).toMutableList()
        val entry = entries.firstOrNull { it.key == KEY_GLOBAL_DELAY_DECREASE } ?: return false
        if (entry.status != EntryStatus.UNLOCKED) return false
        val targetDelay = entry.payload?.toLongOrNull()?.coerceIn(MIN_GLOBAL_DELAY_MS, MAX_GLOBAL_DELAY_MS)
            ?: return false

        entries.removeAll { it.key == KEY_GLOBAL_DELAY_DECREASE }
        saveEntriesAndAnchor(appContext, entries, commit = true, newGlobalDelayMs = targetDelay)
        return true
    }

    @Synchronized
    fun queueUnlock(
        context: Context,
        key: String,
        label: String = key,
        durationMs: Long = getGlobalDelayMs(context),
        payload: String? = null
    ): QueueResult {
        val appContext = context.applicationContext
        val entries = sync(appContext).toMutableList()
        val existing = entries.firstOrNull { it.key == key }
        if (existing != null) {
            return if (existing.status == EntryStatus.UNLOCKED) {
                QueueResult.AlreadyUnlocked(existing)
            } else {
                QueueResult.AlreadyPending(existing)
            }
        }

        val globalDelay = getGlobalDelayMs(appContext)
        val effectiveDuration = when (key) {
            KEY_NUCLEAR_REMOVAL, KEY_SELF_UPDATE -> maxOf(durationMs, globalDelay, MIN_CRITICAL_DELAY_MS)
            else -> durationMs.coerceAtLeast(MIN_GLOBAL_DELAY_MS)
        }

        val entry = DelayEntry(
            key = key,
            label = label,
            targetDurationMs = effectiveDuration,
            accumulatedMs = 0L,
            windowRemainingMs = -1L,
            payload = payload
        )
        entries.add(entry)
        saveEntriesAndAnchor(appContext, entries, commit = true)
        return QueueResult.Queued(entry)
    }

    @Synchronized
    fun isUnlocked(context: Context, key: String): Boolean {
        return getEntry(context, key)?.status == EntryStatus.UNLOCKED
    }

    @Synchronized
    fun getEntry(context: Context, key: String): DelayEntry? {
        return sync(context).firstOrNull { it.key == key }
    }

    @Synchronized
    fun getAllEntries(context: Context): List<DelayEntry> {
        return sync(context).sortedWith(
            compareBy<DelayEntry> { if (it.status == EntryStatus.UNLOCKED) 0 else 1 }
                .thenBy { if (it.status == EntryStatus.UNLOCKED) it.windowRemainingMs else it.countdownRemainingMs }
        )
    }

    @Synchronized
    fun getPendingEntries(context: Context): List<DelayEntry> {
        return getAllEntries(context).filter { it.status == EntryStatus.PENDING }
    }

    @Synchronized
    fun getUnlockedEntries(context: Context): List<DelayEntry> {
        return getAllEntries(context).filter { it.status == EntryStatus.UNLOCKED }
    }

    @Synchronized
    fun consumeUnlock(context: Context, key: String): Boolean {
        val appContext = context.applicationContext
        val entries = sync(appContext).toMutableList()
        val entry = entries.firstOrNull { it.key == key } ?: return false
        if (entry.status != EntryStatus.UNLOCKED) return false
        entries.removeAll { it.key == key }
        saveEntriesAndAnchor(appContext, entries, commit = true)
        return true
    }

    @Synchronized
    fun cancel(context: Context, key: String): Boolean {
        val appContext = context.applicationContext
        val entries = sync(appContext).toMutableList()
        val removed = entries.removeAll { it.key == key }
        if (removed) {
            saveEntriesAndAnchor(appContext, entries, commit = true)
        }
        return removed
    }

    @Synchronized
    fun cancelAll(context: Context) {
        val appContext = context.applicationContext
        sync(appContext)
        saveEntriesAndAnchor(appContext, emptyList(), commit = true)
    }

    fun nuclearRemovalDurationMs(context: Context): Long =
        maxOf(getGlobalDelayMs(context), MIN_CRITICAL_DELAY_MS)

    fun startNuclearRemoval(context: Context, label: String = "Nuclear Device Owner removal"): QueueResult =
        queueUnlock(
            context = context,
            key = KEY_NUCLEAR_REMOVAL,
            label = label,
            durationMs = nuclearRemovalDurationMs(context)
        )

    fun cancelNuclearRemoval(context: Context): Boolean = cancel(context, KEY_NUCLEAR_REMOVAL)

    fun getNuclearRemovalEntry(context: Context): DelayEntry? = getEntry(context, KEY_NUCLEAR_REMOVAL)

    fun isNuclearRemovalUnlocked(context: Context): Boolean = isUnlocked(context, KEY_NUCLEAR_REMOVAL)

    fun selfUpdateDurationMs(context: Context): Long =
        maxOf(getGlobalDelayMs(context), MIN_CRITICAL_DELAY_MS)

    fun startSelfUpdateUnlock(context: Context, label: String = "FocusGuard self-update"): QueueResult =
        queueUnlock(
            context = context,
            key = KEY_SELF_UPDATE,
            label = label,
            durationMs = selfUpdateDurationMs(context)
        )

    fun isSelfUpdateUnlocked(context: Context): Boolean = isUnlocked(context, KEY_SELF_UPDATE)

    fun scheduleNextAlarm(context: Context, preSyncedEntries: List<DelayEntry>? = null) {
        val appContext = context.applicationContext
        val entries = preSyncedEntries ?: sync(appContext)
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        val triggerIntent = PendingIntent.getBroadcast(
            appContext,
            ALARM_REQUEST_CODE,
            Intent(appContext, DelayLockReceiver::class.java).setAction(DelayLockReceiver.ACTION_ALARM_TICK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val minRemainingMs = entries.minOfOrNull { entry ->
            if (entry.status == EntryStatus.UNLOCKED) entry.windowRemainingMs else entry.countdownRemainingMs
        }?.coerceAtLeast(1_000L)

        if (minRemainingMs == null) {
            runCatching { alarmManager.cancel(triggerIntent) }
            return
        }

        val showIntent = PendingIntent.getActivity(
            appContext,
            ALARM_REQUEST_CODE + 1,
            Intent(appContext, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_SCREEN, "delay_queue")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val triggerWallMs = timeSource.wallClockMillis() + minRemainingMs
        runCatching {
            alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerWallMs, showIntent), triggerIntent)
        }
    }

    @Synchronized
    fun resetForTest(context: Context) {
        prefs(context).edit(commit = true) { clear() }
        timeSource = SystemTimeSource
    }

    fun toDaysHoursMinutes(durationMs: Long): Triple<Int, Int, Int> {
        val totalMinutes = (durationMs / 60_000L).coerceAtLeast(0L)
        val days = (totalMinutes / (24 * 60)).toInt()
        val hours = ((totalMinutes % (24 * 60)) / 60).toInt()
        val minutes = (totalMinutes % 60).toInt()
        return Triple(days, hours, minutes)
    }

    fun fromDaysHoursMinutes(days: Int, hours: Int, minutes: Int): Long {
        val totalMinutes = days.coerceAtLeast(0).toLong() * 24L * 60L +
            hours.coerceIn(0, 23).toLong() * 60L +
            minutes.coerceIn(0, 59).toLong()
        return (totalMinutes * 60_000L).coerceIn(MIN_GLOBAL_DELAY_MS, MAX_GLOBAL_DELAY_MS)
    }

    fun formatDurationDhm(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
        val days = totalSeconds / 86_400L
        val hours = (totalSeconds % 86_400L) / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            days > 0 -> "${days}d ${hours}h ${minutes}m"
            hours > 0 -> "${hours}h ${minutes}m"
            minutes > 0 -> "${minutes}m ${seconds}s"
            else -> "${seconds}s"
        }
    }

    fun formatCountdownShort(remainingMs: Long): String {
        val totalSeconds = (remainingMs / 1000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return "%02d:%02d".format(minutes, seconds)
    }

    private fun saveEntriesAndAnchor(
        appContext: Context,
        entries: List<DelayEntry>,
        commit: Boolean,
        newGlobalDelayMs: Long? = null
    ) {
        val nowElapsed = timeSource.elapsedRealtime().coerceAtLeast(0L)
        val nowWall = timeSource.wallClockMillis()
        val nowBoot = timeSource.bootCount(appContext)
        val p = prefs(appContext)
        val highWaterWall = maxOf(p.getLong(KEY_HIGH_WATER_WALL_MS, 0L), nowWall)

        p.edit(commit = commit) {
            if (newGlobalDelayMs != null) {
                putLong(KEY_GLOBAL_DELAY_MS, newGlobalDelayMs)
            }
            putLong(KEY_LAST_ELAPSED_MS, nowElapsed)
            putInt(KEY_LAST_BOOT_COUNT, nowBoot)
            putLong(KEY_LAST_WALL_MS, nowWall)
            putLong(KEY_HIGH_WATER_WALL_MS, highWaterWall)
            putString(KEY_ENTRIES_JSON, encodeEntries(entries))
        }
        runCatching {
            DelayLockNotifier.syncWithEntry(
                appContext,
                entries.firstOrNull { it.key == KEY_NUCLEAR_REMOVAL }
            )
        }
        runCatching { scheduleNextAlarm(appContext, entries) }
    }

    private fun encodeEntries(entries: List<DelayEntry>): String {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(JSONObject().apply {
                put("key", entry.key)
                put("label", entry.label)
                put("targetDurationMs", entry.targetDurationMs)
                put("accumulatedMs", entry.accumulatedMs)
                put("windowRemainingMs", entry.windowRemainingMs)
                if (entry.payload != null) put("payload", entry.payload)
            })
        }
        return array.toString()
    }

    private fun decodeEntries(raw: String?): List<DelayEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val key = obj.optString("key", "").trim()
                if (key.isEmpty()) return@mapNotNull null
                DelayEntry(
                    key = key,
                    label = obj.optString("label", key),
                    targetDurationMs = obj.optLong("targetDurationMs", DEFAULT_GLOBAL_DELAY_MS).coerceAtLeast(1L),
                    accumulatedMs = obj.optLong("accumulatedMs", 0L).coerceAtLeast(0L),
                    windowRemainingMs = obj.optLong("windowRemainingMs", -1L),
                    payload = if (obj.has("payload") && !obj.isNull("payload")) obj.optString("payload") else null
                )
            }
        }.getOrDefault(emptyList())
    }
}
