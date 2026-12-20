package io.github.warleysr.dechainer.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.models.AppGroup
import io.github.warleysr.dechainer.models.TimeLimit
import io.github.warleysr.dechainer.models.TimeWindows
import io.github.warleysr.dechainer.notifications.AccessibilityKeepAliveService
import io.github.warleysr.dechainer.notifications.DelayQueueReceiver
import io.github.warleysr.dechainer.security.SecurityManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Cold-Turkey style lock policy: one-way tightening/loosening rules, a per-item delay queue with
 * exact monotonic wakeups and auto-relock, and the fixed 72h nuclear removal timer.
 *
 * All persistent state lives in Device Protected Storage so the engine works during Direct Boot.
 */
object LockPolicyEngine {

    const val PREFS_NAME = "lock_policy_prefs"

    private const val KEY_LOCK_MODE = "lock_mode"
    private const val KEY_GLOBAL_DELAY_MS = "global_delay_ms"
    private const val KEY_AUTO_RELOCK_ENABLED = "auto_relock_enabled"
    private const val KEY_AUTO_RELOCK_DURATION_MS = "auto_relock_duration_ms"
    private const val KEY_AUTO_QUARANTINE_ENABLED = "auto_quarantine_enabled"
    private const val KEY_QUEUE = "delay_queue"

    const val MIN_GLOBAL_DELAY_MS = 5L * 60 * 1000
    const val MAX_GLOBAL_DELAY_MS = 30L * 24 * 60 * 60 * 1000
    const val DEFAULT_GLOBAL_DELAY_MS = MIN_GLOBAL_DELAY_MS

    const val MIN_AUTO_RELOCK_MS = 15L * 60 * 1000
    const val MAX_AUTO_RELOCK_MS = 24L * 60 * 60 * 1000
    const val DEFAULT_AUTO_RELOCK_MS = MIN_AUTO_RELOCK_MS

    const val NUCLEAR_DURATION_MS = 72L * 60 * 60 * 1000
    private const val NUCLEAR_TIMER_KEY = "nuclear_removal"

    const val RELOCK_PREFIX = "relock:"

    const val ACTION_SET_APP_SUSPENDED = "set_app_suspended"
    const val ACTION_UNQUARANTINE_APP = "unquarantine_app"
    const val ACTION_SET_APP_LIMIT = "set_app_limit"
    const val ACTION_SET_APP_WINDOWS = "set_app_windows"
    const val ACTION_SET_APP_HIDDEN = "set_app_hidden"
    const val ACTION_SET_APP_TRACK_BG = "set_app_track_bg"
    const val ACTION_SET_UNINSTALL_BLOCKED = "set_uninstall_blocked"
    const val ACTION_SET_UPDATE_BLOCKED = "set_update_blocked"
    const val ACTION_SET_APP_GROUP = "set_app_group"
    const val ACTION_SET_GROUP_STATE = "set_group_state"
    const val ACTION_APPLY_DPM_RESTRICTIONS = "apply_dpm_restrictions"
    const val ACTION_CLEAR_DPM_RESTRICTION = "clear_dpm_restriction"
    const val ACTION_SET_SCREEN_RULES = "set_screen_rules"
    const val ACTION_SET_BROWSER_LISTS = "set_browser_lists"
    const val ACTION_SET_BROWSER_POLICY = "set_browser_policy"
    const val ACTION_SET_APP_RESTRICTIONS = "set_app_restrictions"
    const val ACTION_SET_ACCESSIBILITY = "set_accessibility"
    const val ACTION_SET_PRIVATE_DNS = "set_private_dns"
    const val ACTION_SET_AUTO_RELOCK = "set_auto_relock"
    const val ACTION_SET_AUTO_RELOCK_DURATION = "set_auto_relock_duration"
    const val ACTION_SET_GLOBAL_DELAY = "set_global_delay"
    const val ACTION_SET_LOCK_MODE = "set_lock_mode"
    const val ACTION_SET_AUTO_QUARANTINE = "set_auto_quarantine"
    const val ACTION_UNLOCK_IMPULSE_EDIT = "unlock_impulse_edit"
    const val ACTION_DISABLE_SMART_DNS = "disable_smart_dns"
    const val ACTION_REMOVE_DEVICE_OWNER = "remove_device_owner"
    const val ACTION_EPHEMERAL = "ephemeral"

    private val ALARM_REQUEST_CODE = 0x0D31A1
    private const val LOCKED_BOOT_RETRY_MS = 5000L

    enum class LockMode(val strength: Int) {
        UNLOCKED(0),
        CODE_ONLY(1),
        DELAY_ONLY(2);

        val isArmed: Boolean get() = this != UNLOCKED
    }

    private const val LEGACY_DELAY_AND_CODE = "DELAY_AND_CODE"

    data class PendingUnlockItem(
        val id: String,
        val actionType: String,
        val targetKey: String,
        val label: String,
        val requiredMonotonicMs: Long,
        val accumulatedMs: Long,
        val lastBootCount: Int,
        val lastElapsedRealtime: Long,
        val payload: String? = null
    ) {
        val isRelock: Boolean get() = actionType.startsWith(RELOCK_PREFIX)
        val baseActionType: String get() = actionType.removePrefix(RELOCK_PREFIX)
    }

    data class LockPolicyState(
        val mode: LockMode = LockMode.UNLOCKED,
        val globalDelayMs: Long = DEFAULT_GLOBAL_DELAY_MS,
        val autoRelockEnabled: Boolean = false,
        val autoRelockDurationMs: Long = DEFAULT_AUTO_RELOCK_MS,
        val autoQuarantineEnabled: Boolean = false
    )

    private val ephemeralExecutors = ConcurrentHashMap<String, () -> Unit>()
    private val queueLock = Any()

    private val _lockState = MutableStateFlow(LockPolicyState())
    val lockState: StateFlow<LockPolicyState> = _lockState.asStateFlow()
    val state: StateFlow<LockPolicyState> get() = lockState

    private val _lockMode = MutableStateFlow(LockMode.UNLOCKED)
    val lockMode: StateFlow<LockMode> = _lockMode.asStateFlow()

    private val _pendingItems = MutableStateFlow<List<PendingUnlockItem>>(emptyList())
    val pendingItems: StateFlow<List<PendingUnlockItem>> = _pendingItems.asStateFlow()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun publishConfig(context: Context) {
        val mode = runCatching { getLockMode(context) }.getOrDefault(LockMode.UNLOCKED)
        _lockMode.value = mode
        _lockState.value = LockPolicyState(
            mode = mode,
            globalDelayMs = getGlobalDelayMs(context),
            autoRelockEnabled = getAutoRelockEnabled(context),
            autoRelockDurationMs = getAutoRelockDurationMs(context),
            autoQuarantineEnabled = getAutoQuarantineEnabled(context)
        )
    }

    private fun publishQueue(items: List<PendingUnlockItem>) {
        _pendingItems.value = items
    }

    /** Reloads the reactive snapshots from persistent storage. */
    fun refreshState(context: Context) {
        publishConfig(context)
        publishQueue(synchronized(queueLock) { loadQueue(context) })
    }

    // ---------------------------------------------------------------------------------------------
    // Lock configuration
    // ---------------------------------------------------------------------------------------------

    fun getLockMode(context: Context): LockMode {
        val stored = prefs(context).getString(KEY_LOCK_MODE, LockMode.UNLOCKED.name)
        if (stored == LEGACY_DELAY_AND_CODE) {
            prefs(context).edit(commit = true) { putString(KEY_LOCK_MODE, LockMode.DELAY_ONLY.name) }
            return LockMode.DELAY_ONLY
        }
        return runCatching { LockMode.valueOf(stored!!) }.getOrDefault(LockMode.UNLOCKED)
    }

    private fun parseStoredMode(name: String): LockMode? {
        if (name == LEGACY_DELAY_AND_CODE) return LockMode.DELAY_ONLY
        return runCatching { LockMode.valueOf(name) }.getOrNull()
    }

    fun isArmed(context: Context): Boolean = getLockMode(context).isArmed

    fun requiresDelay(context: Context): Boolean = getLockMode(context) == LockMode.DELAY_ONLY

    fun requiresCode(context: Context): Boolean = getLockMode(context) == LockMode.CODE_ONLY

    fun getGlobalDelayMs(context: Context): Long =
        prefs(context).getLong(KEY_GLOBAL_DELAY_MS, DEFAULT_GLOBAL_DELAY_MS)
            .coerceIn(MIN_GLOBAL_DELAY_MS, MAX_GLOBAL_DELAY_MS)

    fun setGlobalDelayMs(context: Context, durationMs: Long) {
        prefs(context).edit(commit = true) {
            putLong(KEY_GLOBAL_DELAY_MS, durationMs.coerceIn(MIN_GLOBAL_DELAY_MS, MAX_GLOBAL_DELAY_MS))
        }
        publishConfig(context)
    }

    fun getAutoRelockEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_RELOCK_ENABLED, false)

    fun setAutoRelockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit(commit = true) { putBoolean(KEY_AUTO_RELOCK_ENABLED, enabled) }
        publishConfig(context)
    }

    fun getAutoRelockDurationMs(context: Context): Long =
        prefs(context).getLong(KEY_AUTO_RELOCK_DURATION_MS, DEFAULT_AUTO_RELOCK_MS)
            .coerceIn(MIN_AUTO_RELOCK_MS, MAX_AUTO_RELOCK_MS)

    fun setAutoRelockDurationMs(context: Context, durationMs: Long) {
        prefs(context).edit(commit = true) {
            putLong(
                KEY_AUTO_RELOCK_DURATION_MS,
                durationMs.coerceIn(MIN_AUTO_RELOCK_MS, MAX_AUTO_RELOCK_MS)
            )
        }
        publishConfig(context)
    }

    private fun getAutoQuarantineEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_QUARANTINE_ENABLED, false)

    fun isAutoQuarantineEnabled(context: Context): Boolean = getAutoQuarantineEnabled(context)

    fun setAutoQuarantineEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit(commit = true) { putBoolean(KEY_AUTO_QUARANTINE_ENABLED, enabled) }
        publishConfig(context)
        if (enabled) {
            if (isArmed(context)) {
                AutoQuarantineManager.onArmed(context, approveInstalled = false)
            } else {
                AutoQuarantineManager.ensureInitializedAsync(context)
            }
        } else {
            AutoQuarantineManager.releaseAllQuarantines(context)
        }
    }

    /** True only when [newMode] can be armed directly without recovery/delay gating. */
    fun allowsDirectArm(current: LockMode, newMode: LockMode): Boolean =
        newMode.isArmed && (current == LockMode.UNLOCKED || current == newMode)

    /**
     * Arms the lock in [mode] without changing any restriction or toggle automatically.
     * A direct call can never bypass an armed DELAY_ONLY lock: switching from DELAY_ONLY to
     * another mode must go through the recovery gate/delay queue (which uses the internal path).
     */
    fun arm(context: Context, mode: LockMode) {
        require(mode.isArmed) { "Use disarm() to leave the armed state" }
        val current = getLockMode(context)
        if (current == LockMode.DELAY_ONLY && mode != LockMode.DELAY_ONLY) {
            Timber.w("Blocked direct arm(%s) while lock mode is %s", mode, current)
            return
        }
        applyArmInternal(context, mode)
    }

    private fun applyArmInternal(context: Context, mode: LockMode) {
        require(mode.isArmed) { "Use disarm() to leave the armed state" }
        SecurityManager.setImpulseEditingUnlocked(context, false)
        prefs(context).edit(commit = true) { putString(KEY_LOCK_MODE, mode.name) }
        publishConfig(context)
        if (isAutoQuarantineEnabled(context)) {
            AutoQuarantineManager.onArmed(context)
        }
    }

    /** Disarms immediately. Policy gating happens before calling this; queued unlocks are preserved. */
    fun disarm(context: Context) {
        applyDisarmInternal(context)
    }

    fun setLockMode(context: Context, mode: LockMode) {
        if (mode == LockMode.UNLOCKED) disarm(context) else arm(context, mode)
    }

    fun isAutoRelockEnabled(context: Context): Boolean = getAutoRelockEnabled(context)

    private fun applyDisarmInternal(context: Context) {
        SecurityManager.setImpulseEditingUnlocked(context, false)
        prefs(context).edit(commit = true) { putString(KEY_LOCK_MODE, LockMode.UNLOCKED.name) }
        publishConfig(context)
        AutoQuarantineManager.releaseAllQuarantines(context)
    }

    // ---------------------------------------------------------------------------------------------
    // Per-item delay queue
    // ---------------------------------------------------------------------------------------------

    fun getPendingItems(context: Context): List<PendingUnlockItem> =
        synchronized(queueLock) {
            val nowElapsed = MonotonicClockEngine.nowElapsedRealtime()
            val bootCount = MonotonicClockEngine.currentBootCount(context)
            val queue = loadQueue(context)
            var changed = false
            val updated = queue.map { item ->
                val bootChanged = item.lastBootCount != bootCount
                val elapsed = nowElapsed - item.lastElapsedRealtime
                val throttleDue = bootChanged || nowElapsed < item.lastElapsedRealtime ||
                    elapsed >= MonotonicClockEngine.PERSIST_THROTTLE_MS
                if (throttleDue) {
                    changed = true
                    advanceItemClock(item, nowElapsed, bootCount)
                } else {
                    item
                }
            }
            if (changed) saveQueue(context, updated, commit = true)
            updated
        }

    /** Lock-free check used by the checkpoint alarm scheduler to avoid queue-lock recursion. */
    internal fun hasQueuedItems(context: Context): Boolean {
        val raw = runCatching { prefs(context).getString(KEY_QUEUE, null) }.getOrNull()
        if (raw.isNullOrBlank()) return false
        return runCatching { JSONArray(raw).length() > 0 }.getOrDefault(false)
    }

    fun getRemainingMs(context: Context, item: PendingUnlockItem): Long {
        val nowElapsed = MonotonicClockEngine.nowElapsedRealtime()
        val bootCount = MonotonicClockEngine.currentBootCount(context)
        val accumulated = MonotonicClockEngine.advanceAccumulated(
            item.accumulatedMs,
            item.lastBootCount,
            item.lastElapsedRealtime,
            bootCount,
            nowElapsed
        )
        return (item.requiredMonotonicMs - accumulated).coerceAtLeast(0L)
    }

    fun enqueueUnlockItem(
        context: Context,
        actionType: String,
        targetKey: String,
        label: String,
        payload: String? = null,
        requiredMonotonicMs: Long = getGlobalDelayMs(context)
    ): PendingUnlockItem = synchronized(queueLock) {
        val queue = loadQueue(context).toMutableList()
        val index = queue.indexOfFirst {
            !it.isRelock && it.actionType == actionType && it.targetKey == targetKey
        }
        if (index >= 0) {
            val existing = queue[index]
            val updated = existing.copy(
                label = label.ifBlank { existing.label },
                payload = payload
            )
            if (updated != existing) {
                queue[index] = updated
                saveQueue(context, queue)
            }
            rescheduleAlarm(context)
            return@synchronized updated
        }
        val item = newItem(
            context = context,
            actionType = actionType,
            targetKey = targetKey,
            label = label,
            payload = payload,
            requiredMonotonicMs = requiredMonotonicMs
        )
        queue.add(item)
        saveQueue(context, queue)
        rescheduleAlarm(context)
        item
    }

    /**
     * Fallback for UI actions that could not be described declaratively. It still enforces the
     * full monotonic delay; if the process dies before expiry the closure cannot be recovered.
     */
    fun enqueueEphemeral(context: Context, label: String, action: () -> Unit) {
        val id = UUID.randomUUID().toString()
        ephemeralExecutors[id] = action
        val item = newItem(
            context = context,
            id = id,
            actionType = ACTION_EPHEMERAL,
            targetKey = id,
            label = label,
            payload = null,
            requiredMonotonicMs = getGlobalDelayMs(context)
        )
        synchronized(queueLock) {
            val queue = loadQueue(context).toMutableList()
            queue.add(item)
            saveQueue(context, queue)
            rescheduleAlarm(context)
        }
    }

    fun cancelItem(context: Context, itemId: String) {
        synchronized(queueLock) {
            val queue = loadQueue(context)
            if (queue.any { (it.id == itemId || it.targetKey == itemId) && it.isRelock }) return
            val remaining = queue.filterNot { it.id == itemId || it.targetKey == itemId }
            saveQueue(context, remaining)
            ephemeralExecutors.remove(itemId)
            rescheduleAlarm(context)
        }
    }

    /** Cancels pending (non-relock) loosening entries matching both [actionType] and [targetKey]. */
    fun cancelItem(context: Context, actionType: String, targetKey: String) {
        synchronized(queueLock) {
            val queue = loadQueue(context)
            val remaining = queue.filterNot {
                !it.isRelock && it.actionType == actionType && it.targetKey == targetKey
            }
            if (remaining.size == queue.size) return
            queue
                .filter { !it.isRelock && it.actionType == actionType && it.targetKey == targetKey }
                .forEach { ephemeralExecutors.remove(it.id) }
            saveQueue(context, remaining)
            rescheduleAlarm(context)
        }
    }

    /** Applies an active auto-relock immediately instead of waiting for its countdown. */
    fun relockNow(context: Context, itemId: String) {
        synchronized(queueLock) {
            val queue = loadQueue(context)
            val item = queue.firstOrNull { it.id == itemId && it.isRelock } ?: return
            runCatching { executeItem(context, item) }
                .onFailure { Timber.e(it, "Failed to relock %s now", item.targetKey) }
            saveQueue(context, queue.filterNot { it.id == itemId })
            ephemeralExecutors.remove(itemId)
            rescheduleAlarm(context)
        }
    }

    fun cancelAllQueueItems(context: Context) {
        synchronized(queueLock) {
            ephemeralExecutors.clear()
            saveQueue(context, emptyList())
            val am = context.getSystemService(AlarmManager::class.java)
            runCatching { am?.cancel(alarmPendingIntent(context)) }
        }
        MonotonicClockEngine.syncCheckpointAlarm(context)
    }

    private fun newItem(
        context: Context,
        actionType: String,
        targetKey: String,
        label: String,
        payload: String?,
        requiredMonotonicMs: Long,
        id: String = UUID.randomUUID().toString()
    ): PendingUnlockItem = PendingUnlockItem(
        id = id,
        actionType = actionType,
        targetKey = targetKey,
        label = label,
        requiredMonotonicMs = requiredMonotonicMs.coerceAtLeast(0L),
        accumulatedMs = 0L,
        lastBootCount = MonotonicClockEngine.currentBootCount(context),
        lastElapsedRealtime = MonotonicClockEngine.nowElapsedRealtime(),
        payload = payload
    )

    /** Advances every queue item to "now", executing any that reached zero immediately. */
    fun processDueItems(context: Context) {
        synchronized(queueLock) {
            val nowElapsed = MonotonicClockEngine.nowElapsedRealtime()
            val bootCount = MonotonicClockEngine.currentBootCount(context)
            val queue = loadQueue(context)

            if (queue.isEmpty()) {
                rescheduleAlarm(context)
                return
            }

            val userUnlocked = runCatching {
                context.getSystemService(UserManager::class.java)?.isUserUnlocked ?: true
            }.getOrDefault(true)
            if (!userUnlocked) {
                val checkpointed = queue.map { advanceItemClock(it, nowElapsed, bootCount) }
                saveQueue(context, checkpointed)
                rescheduleAlarm(context, minimumDelayMs = LOCKED_BOOT_RETRY_MS)
                return
            }

            val remaining = mutableListOf<PendingUnlockItem>()
            val autoRelocks = mutableListOf<PendingUnlockItem>()
            var clearQueue = false

            for (item in queue) {
                val advanced = advanceItemClock(item, nowElapsed, bootCount)
                if (advanced.accumulatedMs >= advanced.requiredMonotonicMs) {
                    val isRemoveDeviceOwner = advanced.baseActionType == ACTION_REMOVE_DEVICE_OWNER
                    runCatching { executeItem(context, advanced) }
                        .onFailure { Timber.e(it, "Failed to execute queued action %s", advanced.actionType) }

                    if (!advanced.isRelock && getAutoRelockEnabled(context)) {
                        buildRelockItem(context, advanced)?.let { autoRelocks.add(it) }
                    }
                    if (isRemoveDeviceOwner) {
                        clearQueue = true
                        break
                    }
                } else {
                    remaining.add(advanced)
                }
            }

            val dedupedRelocks = autoRelocks.asReversed()
                .distinctBy { it.actionType to it.targetKey }
                .asReversed()
            val relockKeys = dedupedRelocks.map { it.actionType to it.targetKey }.toSet()
            val remainingFiltered = remaining.filterNot {
                it.isRelock && (it.actionType to it.targetKey) in relockKeys
            }
            val nextQueue = if (clearQueue) {
                if (dedupedRelocks.isNotEmpty()) dedupedRelocks else emptyList()
            } else {
                remainingFiltered + dedupedRelocks
            }
            saveQueue(context, nextQueue)
            rescheduleAlarm(context)
        }
    }

    /** Credits elapsed monotonic time for all queue entries without executing them. */
    fun checkpointAll(context: Context) {
        MonotonicClockEngine.checkpointAll(context, commit = true)
        synchronized(queueLock) {
            val nowElapsed = MonotonicClockEngine.nowElapsedRealtime()
            val bootCount = MonotonicClockEngine.currentBootCount(context)
            val queue = loadQueue(context)
            if (queue.isNotEmpty()) {
                saveQueue(
                    context,
                    queue.map { advanceItemClock(it, nowElapsed, bootCount) },
                    commit = true
                )
            }
        }
        MonotonicClockEngine.syncCheckpointAlarm(context)
    }

    fun onCheckpointAlarm(context: Context) {
        checkpointAll(context)
        MonotonicClockEngine.syncCheckpointAlarm(context)
    }

    fun onBootCompleted(context: Context) {
        val app = context.applicationContext
        val bootCount = MonotonicClockEngine.currentBootCount(app)
        val p = prefs(app)
        synchronized(queueLock) {
            if (p.getInt("lock_policy_boot_init_boot", Int.MIN_VALUE) == bootCount) return
            p.edit(commit = true) { putInt("lock_policy_boot_init_boot", bootCount) }
        }
        MonotonicClockEngine.onBootCompleted(app)
        synchronized(queueLock) {
            val nowElapsed = MonotonicClockEngine.nowElapsedRealtime()
            val queue = loadQueue(app)
            if (queue.isNotEmpty()) {
                // On a new boot the advance function keeps the accumulated value and moves the baseline
                // to now; BOTH boot broadcasts in the same boot keep counting monotonic time.
                saveQueue(
                    app,
                    queue.map { advanceItemClock(it, nowElapsed, bootCount) },
                    commit = true
                )
            }
        }
        processDueItems(app)
        MonotonicClockEngine.syncCheckpointAlarm(app)
    }

    fun onAlarmFired(context: Context) {
        MonotonicClockEngine.checkpointAll(context, commit = true)
        processDueItems(context)
    }

    private fun advanceItemClock(
        item: PendingUnlockItem,
        nowElapsed: Long,
        bootCount: Int
    ): PendingUnlockItem {
        val accumulated = MonotonicClockEngine.advanceAccumulated(
            item.accumulatedMs,
            item.lastBootCount,
            item.lastElapsedRealtime,
            bootCount,
            nowElapsed
        )
        return item.copy(
            accumulatedMs = accumulated,
            lastBootCount = bootCount,
            lastElapsedRealtime = nowElapsed
        )
    }

    private fun buildRelockItem(context: Context, item: PendingUnlockItem): PendingUnlockItem? {
        val payload = item.payload ?: return null
        val root = runCatching { JSONObject(payload) }.getOrNull() ?: return null
        val baseType = item.baseActionType
        val relockValue: Any = if (root.has("relock") && !root.isNull("relock")) {
            root.opt("relock") ?: return null
        } else {
            val applyValue = root.opt("apply")
            val inferred = when (baseType) {
                ACTION_SET_APP_SUSPENDED,
                ACTION_UNQUARANTINE_APP,
                ACTION_SET_APP_HIDDEN,
                ACTION_SET_APP_TRACK_BG,
                ACTION_SET_UNINSTALL_BLOCKED,
                ACTION_SET_UPDATE_BLOCKED,
                ACTION_SET_ACCESSIBILITY,
                ACTION_SET_AUTO_RELOCK,
                ACTION_SET_AUTO_QUARANTINE,
                ACTION_SET_BROWSER_POLICY,
                ACTION_UNLOCK_IMPULSE_EDIT,
                ACTION_DISABLE_SMART_DNS -> (applyValue as? Boolean)?.let { !it }
                else -> null
            }
            inferred ?: return null
        }
        val relockPayload = JSONObject().put("apply", relockValue).toString()
        val required = getAutoRelockDurationMs(context)
        return newItem(
            context = context,
            actionType = RELOCK_PREFIX + item.baseActionType,
            targetKey = item.targetKey,
            label = item.label,
            payload = relockPayload,
            requiredMonotonicMs = required
        )
    }

    /**
     * Schedules an auto-relock entry for an action that was executed immediately (e.g. CODE_ONLY
     * mode or unlocked mode with auto-relock enabled).
     */
    fun scheduleAutoRelockForAction(
        context: Context,
        actionType: String,
        targetKey: String,
        label: String,
        payload: String?
    ) {
        if (!getAutoRelockEnabled(context)) return
        val synthetic = PendingUnlockItem(
            id = UUID.randomUUID().toString(),
            actionType = actionType,
            targetKey = targetKey,
            label = label,
            requiredMonotonicMs = 0L,
            accumulatedMs = 0L,
            lastBootCount = MonotonicClockEngine.currentBootCount(context),
            lastElapsedRealtime = MonotonicClockEngine.nowElapsedRealtime(),
            payload = payload
        )
        val relock = buildRelockItem(context, synthetic) ?: return
        synchronized(queueLock) {
            val queue = loadQueue(context).toMutableList()
            val index = queue.indexOfFirst {
                it.isRelock && it.actionType == relock.actionType && it.targetKey == relock.targetKey
            }
            if (index >= 0) {
                queue[index] = relock
            } else {
                queue.add(relock)
            }
            saveQueue(context, queue)
            rescheduleAlarm(context)
        }
    }

    fun executeImmediate(
        context: Context,
        actionType: String,
        targetKey: String,
        label: String,
        payload: String?,
        fallback: (() -> Unit)? = null
    ) {
        if (fallback != null) {
            fallback()
        } else {
            runCatching {
                executeItem(
                    context,
                    PendingUnlockItem(
                        id = UUID.randomUUID().toString(),
                        actionType = actionType,
                        targetKey = targetKey,
                        label = label,
                        requiredMonotonicMs = 0L,
                        accumulatedMs = 0L,
                        lastBootCount = MonotonicClockEngine.currentBootCount(context),
                        lastElapsedRealtime = MonotonicClockEngine.nowElapsedRealtime(),
                        payload = payload
                    )
                )
            }.onFailure { Timber.e(it, "Failed to execute immediate action %s", actionType) }
        }
        scheduleAutoRelockForAction(context, actionType, targetKey, label, payload)
    }

    private fun payloadApplyValue(payload: String?): Any? {
        if (payload == null) return null
        val root = runCatching { JSONObject(payload) }.getOrNull() ?: return null
        val value = root.opt("apply")
        return if (value == null || value == JSONObject.NULL) null else value
    }

    private fun loadQueue(context: Context): List<PendingUnlockItem> {
        val json = prefs(context).getString(KEY_QUEUE, null)
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                PendingUnlockItem(
                    id = obj.optString("id"),
                    actionType = obj.optString("actionType"),
                    targetKey = obj.optString("targetKey"),
                    label = obj.optString("label"),
                    requiredMonotonicMs = obj.optLong("requiredMonotonicMs", 0L),
                    accumulatedMs = obj.optLong("accumulatedMs", 0L),
                    lastBootCount = obj.optInt("lastBootCount", 0),
                    lastElapsedRealtime = obj.optLong("lastElapsedRealtime", 0L),
                    payload = if (obj.isNull("payload")) null else obj.optString("payload").takeIf { it.isNotEmpty() }
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveQueue(context: Context, items: List<PendingUnlockItem>, commit: Boolean = true) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(JSONObject().apply {
                put("id", item.id)
                put("actionType", item.actionType)
                put("targetKey", item.targetKey)
                put("label", item.label)
                put("requiredMonotonicMs", item.requiredMonotonicMs)
                put("accumulatedMs", item.accumulatedMs)
                put("lastBootCount", item.lastBootCount)
                put("lastElapsedRealtime", item.lastElapsedRealtime)
                put("payload", item.payload ?: JSONObject.NULL)
            })
        }
        prefs(context).edit(commit = commit) { putString(KEY_QUEUE, array.toString()) }
        publishQueue(items)
    }

    // ---------------------------------------------------------------------------------------------
    // Exact wakeups
    // ---------------------------------------------------------------------------------------------

    fun rescheduleAlarm(context: Context, minimumDelayMs: Long = 0L) {
        val am = context.getSystemService(AlarmManager::class.java)
        val pi = alarmPendingIntent(context)
        val queue = synchronized(queueLock) { loadQueue(context) }
        if (queue.isEmpty()) {
            runCatching { am?.cancel(pi) }
            MonotonicClockEngine.syncCheckpointAlarm(context)
            return
        }

        val nowElapsed = MonotonicClockEngine.nowElapsedRealtime()
        val bootCount = MonotonicClockEngine.currentBootCount(context)
        var nextDelay = Long.MAX_VALUE
        queue.forEach { item ->
            val accumulated = MonotonicClockEngine.advanceAccumulated(
                item.accumulatedMs,
                item.lastBootCount,
                item.lastElapsedRealtime,
                bootCount,
                nowElapsed
            )
            val remaining = (item.requiredMonotonicMs - accumulated).coerceAtLeast(0L)
            if (remaining < nextDelay) nextDelay = remaining
        }
        if (nextDelay == Long.MAX_VALUE) {
            MonotonicClockEngine.syncCheckpointAlarm(context)
            return
        }
        val triggerAt = nowElapsed + maxOf(nextDelay, minimumDelayMs)
        if (am != null) {
            runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }.onFailure {
                runCatching {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }.onFailure { error -> Timber.w(error, "Failed to schedule delay queue alarm") }
            }
        }
        MonotonicClockEngine.syncCheckpointAlarm(context)
    }

    private fun alarmPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context.applicationContext,
        ALARM_REQUEST_CODE,
        Intent(context.applicationContext, DelayQueueReceiver::class.java)
            .setAction(DelayQueueReceiver.ACTION_DELAY_QUEUE_ALARM),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    // ---------------------------------------------------------------------------------------------
    // Nuclear removal (fixed 72 hours, code-free, cancellable)
    // ---------------------------------------------------------------------------------------------

    fun startNuclearRemoval(context: Context) {
        MonotonicClockEngine.startTimer(context, NUCLEAR_TIMER_KEY, NUCLEAR_DURATION_MS)
    }

    fun cancelNuclearRemoval(context: Context) {
        MonotonicClockEngine.cancelTimer(context, NUCLEAR_TIMER_KEY)
    }

    /** Returns -1 when inactive, 0 when the 72 hours have elapsed, else remaining ms. */
    fun getNuclearRemovalRemainingMs(context: Context): Long {
        val timer = MonotonicClockEngine.getTimer(context, NUCLEAR_TIMER_KEY) ?: return -1L
        return timer.remainingMs
    }

    fun completeNuclearRemoval(context: Context) {
        cancelNuclearRemoval(context)
        cancelAllQueueItems(context)
        clearDeviceOwner(context)
        applyDisarmInternal(context)
    }

    /** Clears queued unlock/relock state after Device Owner removal, whether gated or immediate. */
    fun applyDeviceOwnerRemovedCleanup(context: Context) {
        val app = context.applicationContext
        cancelAllQueueItems(app)
        applyDisarmInternal(app)
    }

    private fun clearDeviceOwner(context: Context) {
        val dpm = runCatching { DeviceAdmin.policyManager }.getOrNull() ?: return
        runCatching { dpm.clearDeviceOwnerApp(context.packageName) }
            .onFailure { Timber.w(it, "Failed to clear device owner") }
    }

    // ---------------------------------------------------------------------------------------------
    // Action execution
    // ---------------------------------------------------------------------------------------------

    private fun executeItem(context: Context, item: PendingUnlockItem) {
        if (item.actionType == ACTION_EPHEMERAL) {
            ephemeralExecutors.remove(item.id)?.invoke()
            return
        }
        val baseType = item.baseActionType
        val root = item.payload?.let { runCatching { JSONObject(it) }.getOrNull() }
        val value = root?.opt("apply")?.takeUnless { it == JSONObject.NULL }
        executeAction(context, baseType, item.targetKey, value)
    }

    private fun executeAction(context: Context, actionType: String, targetKey: String, value: Any?) {
        val dpm = runCatching { DeviceAdmin.policyManager }.getOrNull()
        val admin = DeviceAdmin.component
        when (actionType) {
            ACTION_SET_APP_SUSPENDED -> {
                val suspended = value as? Boolean ?: return
                AppRepository.setAppSuspended(targetKey, suspended)
            }
            ACTION_UNQUARANTINE_APP -> {
                val unquarantine = value as? Boolean ?: true
                if (unquarantine) {
                    AutoQuarantineManager.approveAndUnsuspend(context, targetKey)
                } else {
                    AutoQuarantineManager.requarantinePackage(context, targetKey)
                }
                AppRepository.invalidateCache()
            }
            ACTION_SET_APP_LIMIT -> {
                val obj = value as? JSONObject ?: return
                val limitObj = obj.optJSONObject("limit") ?: return
                val limit = decodeTimeLimit(limitObj)
                val reopen = obj.optInt("reopen", 0)
                AppRepository.setAppTimeLimit(targetKey, limit)
                AppRepository.setAppReopenTime(targetKey, reopen)
            }
            ACTION_SET_APP_WINDOWS -> {
                val obj = value as? JSONObject ?: return
                AppRepository.setAppTimeWindows(targetKey, decodeTimeWindows(obj))
            }
            ACTION_SET_APP_HIDDEN -> {
                val hidden = value as? Boolean ?: return
                AppRepository.setAppHidden(targetKey, hidden)
            }
            ACTION_SET_APP_TRACK_BG -> {
                val enabled = value as? Boolean ?: return
                AppRepository.setAppTrackBackgroundMedia(targetKey, enabled)
            }
            ACTION_SET_UNINSTALL_BLOCKED -> {
                val block = value as? Boolean ?: return
                AppRepository.setUninstallBlocked(targetKey, block)
            }
            ACTION_SET_UPDATE_BLOCKED -> {
                val block = value as? Boolean ?: return
                AppRepository.setUpdateBlocked(targetKey, block)
            }
            ACTION_SET_APP_GROUP -> {
                val groupId = (value as? String)?.takeIf { it.isNotBlank() }
                AppGroupRepository.setPackageGroup(targetKey, groupId)
            }
            ACTION_SET_GROUP_STATE -> {
                if (value == null) {
                    AppGroupRepository.deleteGroup(targetKey)
                } else if (value is JSONObject) {
                    val group = decodeGroup(targetKey, value)
                    val groups = AppGroupRepository.getGroups().filterNot { it.id == targetKey } + group
                    AppGroupRepository.replaceGroups(groups)
                }
            }
            ACTION_APPLY_DPM_RESTRICTIONS -> {
                val obj = value as? JSONObject ?: return
                if (dpm == null) return
                obj.keys().forEach { key ->
                    val enabled = obj.optBoolean(key, false)
                    runCatching {
                        if (enabled) {
                            dpm.addUserRestriction(admin, key)
                            if (key == UserManager.DISALLOW_CONFIG_DATE_TIME) {
                                dpm.setAutoTimeEnabled(admin, true)
                                dpm.setAutoTimeZoneEnabled(admin, true)
                            }
                        } else {
                            dpm.clearUserRestriction(admin, key)
                        }
                    }.onFailure { Timber.w(it, "Failed to apply DPM restriction %s", key) }
                }
            }
            ACTION_CLEAR_DPM_RESTRICTION -> {
                if (dpm != null && targetKey.isNotBlank()) {
                    runCatching { dpm.clearUserRestriction(admin, targetKey) }
                }
            }
            ACTION_SET_SCREEN_RULES -> {
                val encoded = value as? String ?: return
                ScreenBlockerRepository.replaceRules(
                    context,
                    ScreenBlockerRepository.decodeRules(encoded)
                )
            }
            ACTION_SET_BROWSER_LISTS -> {
                val encoded = value as? String ?: return
                context.getSharedPreferences("browser_prefs", Context.MODE_PRIVATE)
                    .edit(commit = true) { putString("blocked_lists_json", encoded) }
                runCatching { BrowserRestrictionsManager(context).applyRestrictions() }
            }
            ACTION_SET_BROWSER_POLICY -> {
                val enabled = value as? Boolean ?: return
                if (targetKey.isNotBlank()) {
                    runCatching {
                        BrowserRestrictionsManager(context).setPolicyEnabled(targetKey, enabled)
                    }
                }
            }
            ACTION_SET_APP_RESTRICTIONS -> {
                val encoded = value as? String ?: return
                val bundle = deserializeBundle(encoded)
                AppRepository.setApplicationRestrictions(targetKey, bundle, merge = false)
            }
            ACTION_SET_ACCESSIBILITY -> {
                val enabled = value as? Boolean ?: return
                AccessibilityBootProtection.recordExpectedEnabled(context, enabled)
                WatchdogManager.onAdvancedBlockingChanged(context, enabled)
                if (enabled) {
                    DechainerAccessibilityService.cancelServiceDisable()
                    AccessibilityKeepAliveService.start(context)
                    DeviceOwnerRepository.changeAccessibilityPermission(true)
                } else {
                    AccessibilityKeepAliveService.stop(context)
                    DechainerAccessibilityService.prepareServiceDisable()
                    DeviceOwnerRepository.changeAccessibilityPermission(false)
                }
            }
            ACTION_SET_PRIVATE_DNS -> {
                val host = value as? String ?: targetKey
                if (dpm != null && host.isNotBlank()) {
                    runCatching { dpm.setGlobalPrivateDnsModeSpecifiedHost(admin, host) }
                }
            }
            ACTION_SET_AUTO_RELOCK -> {
                val enabled = value as? Boolean ?: return
                setAutoRelockEnabled(context, enabled)
            }
            ACTION_SET_AUTO_RELOCK_DURATION -> {
                val ms = (value as? Number)?.toLong() ?: (value as? String)?.toLongOrNull() ?: return
                setAutoRelockDurationMs(context, ms)
            }
            ACTION_SET_GLOBAL_DELAY -> {
                val ms = (value as? Number)?.toLong() ?: (value as? String)?.toLongOrNull() ?: return
                setGlobalDelayMs(context, ms)
            }
            ACTION_SET_LOCK_MODE -> {
                val modeName = value as? String ?: return
                val mode = parseStoredMode(modeName) ?: return
                if (mode == LockMode.UNLOCKED) applyDisarmInternal(context)
                else applyArmInternal(context, mode)
            }
            ACTION_SET_AUTO_QUARANTINE -> {
                val enabled = value as? Boolean ?: return
                setAutoQuarantineEnabled(context, enabled)
            }
            ACTION_UNLOCK_IMPULSE_EDIT -> {
                val unlocked = value as? Boolean ?: true
                SecurityManager.setImpulseEditingUnlocked(context, unlocked)
            }
            ACTION_DISABLE_SMART_DNS -> {
                val disable = value as? Boolean ?: true
                SmartPrivateDnsEngine.setEnabled(context, enabled = !disable)
            }
            ACTION_REMOVE_DEVICE_OWNER -> {
                clearDeviceOwner(context)
                applyDeviceOwnerRemovedCleanup(context)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Payload helpers shared with UI screens
    // ---------------------------------------------------------------------------------------------

    fun payload(apply: Any?, relock: Any? = null): String {
        val obj = JSONObject()
        obj.put("apply", apply ?: JSONObject.NULL)
        if (relock != null) obj.put("relock", relock)
        return obj.toString()
    }

    fun encodeTimeLimit(limit: TimeLimit): JSONObject = JSONObject().apply {
        put("daily", limit.dailyMinutes)
        limit.weeklyMinutes?.let { put("weekly", JSONArray(it)) }
    }

    fun decodeTimeLimit(obj: JSONObject): TimeLimit {
        val weekly = obj.optJSONArray("weekly")?.let { arr ->
            (0 until arr.length()).map { arr.optInt(it) }
        }?.takeIf { it.size == 7 }
        return if (weekly != null) TimeLimit.perDay(weekly) else TimeLimit.daily(obj.optInt("daily", 0))
    }

    fun encodeTimeWindows(windows: TimeWindows): JSONObject = JSONObject().apply {
        put("daily", AppTimeWindows.encodeList(windows.dailyWindows))
        windows.weeklyWindows?.let { put("weekly", AppTimeWindows.encodeWeekly(it)) }
    }

    fun decodeTimeWindows(obj: JSONObject): TimeWindows {
        val weeklyArray = obj.optJSONArray("weekly")
        if (weeklyArray != null) {
            AppTimeWindows.decodeWeekly(weeklyArray)?.let { return TimeWindows.perDay(it) }
        }
        val dailyArray = obj.optJSONArray("daily")
        val daily = if (dailyArray != null) AppTimeWindows.decode(dailyArray.toString()) else emptyList()
        return TimeWindows.daily(daily)
    }

    fun encodeGroup(group: AppGroup): JSONObject = JSONObject().apply {
        put("name", group.name)
        put("packages", JSONArray(group.packageNames.toList()))
        put("limit", encodeTimeLimit(group.timeLimit))
        put("windows", encodeTimeWindows(group.timeWindows))
        put("trackBackgroundMedia", group.trackBackgroundMedia)
    }

    fun decodeGroup(id: String, obj: JSONObject): AppGroup {
        val packagesArray = obj.optJSONArray("packages")
        val packages = if (packagesArray != null) {
            (0 until packagesArray.length()).mapNotNull { packagesArray.optString(it).takeIf(String::isNotBlank) }.toSet()
        } else emptySet()
        val limit = obj.optJSONObject("limit")?.let { decodeTimeLimit(it) } ?: TimeLimit.NONE
        val windows = obj.optJSONObject("windows")?.let { decodeTimeWindows(it) } ?: TimeWindows.NONE
        return AppGroup(
            id = id,
            name = obj.optString("name", ""),
            packageNames = packages,
            timeLimit = limit,
            timeWindows = windows,
            trackBackgroundMedia = obj.optBoolean("trackBackgroundMedia", false)
        )
    }

    fun serializeBundle(bundle: Bundle): String {
        val obj = JSONObject()
        bundle.keySet().forEach { key ->
            val encoded = encodeBundleValue(bundle.get(key)) ?: return@forEach
            obj.put(key, encoded)
        }
        return obj.toString()
    }

    fun deserializeBundle(json: String): Bundle {
        val bundle = Bundle()
        runCatching {
            val obj = JSONObject(json)
            obj.keys().forEach { key ->
                val encoded = obj.optJSONObject(key) ?: return@forEach
                decodeBundleValue(encoded)?.let { putBundleValue(bundle, key, it) }
            }
        }
        return bundle
    }

    private fun encodeBundleValue(value: Any?): JSONObject? = when (value) {
        is Boolean -> JSONObject().put("t", "b").put("v", value)
        is String -> JSONObject().put("t", "s").put("v", value)
        is Int -> JSONObject().put("t", "i").put("v", value)
        is Long -> JSONObject().put("t", "l").put("v", value)
        is Array<*> -> {
            if (value.all { it is String? }) {
                JSONObject().put("t", "a").put("v", JSONArray(value.map { it as? String }))
            } else if (value.all { it is Bundle? }) {
                val array = JSONArray()
                value.forEach { item ->
                    (item as? Bundle)?.let { bundle ->
                        array.put(JSONObject(serializeBundle(bundle)))
                    }
                }
                JSONObject().put("t", "ba").put("v", array)
            } else null
        }
        is Bundle -> JSONObject().put("t", "bu").put("v", JSONObject(serializeBundle(value)))
        else -> null
    }

    private fun decodeBundleValue(obj: JSONObject): Any? = when (obj.optString("t")) {
        "b" -> obj.optBoolean("v")
        "s" -> obj.optString("v")
        "i" -> obj.optInt("v")
        "l" -> obj.optLong("v")
        "a" -> {
            val arr = obj.optJSONArray("v") ?: JSONArray()
            Array(arr.length()) { index -> arr.optString(index) }
        }
        "bu" -> obj.optJSONObject("v")?.let { deserializeBundle(it.toString()) }
        "ba" -> {
            val arr = obj.optJSONArray("v") ?: JSONArray()
            Array<Bundle?>(arr.length()) { index ->
                arr.optJSONObject(index)?.let { deserializeBundle(it.toString()) }
            }
        }
        else -> null
    }

    private fun putBundleValue(bundle: Bundle, key: String, value: Any) {
        when (value) {
            is Boolean -> bundle.putBoolean(key, value)
            is String -> bundle.putString(key, value)
            is Int -> bundle.putInt(key, value)
            is Long -> bundle.putLong(key, value)
            is Array<*> -> {
                if (value.isNotEmpty() && value[0] is Bundle) {
                    val parcels = Array<android.os.Parcelable>(value.size) { index ->
                        (value[index] as? Bundle) ?: Bundle()
                    }
                    bundle.putParcelableArray(key, parcels)
                } else {
                    val strings = Array(value.size) { index ->
                        (value[index] as? String) ?: ""
                    }
                    bundle.putStringArray(key, strings)
                }
            }
            is Bundle -> bundle.putBundle(key, value)
        }
    }
}

typealias PendingUnlockItem = LockPolicyEngine.PendingUnlockItem
