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
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Cold-Turkey style lock policy: one-way tightening/loosening rules, a per-item delay queue with
 * exact monotonic wakeups and auto-relock, the self-protection armor applied on arming, and the
 * fixed 72h nuclear removal timer.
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
    private const val KEY_ARMOR_ADDED_KEYS = "armor_added_keys"
    private const val KEY_ARMOR_SELF_UNINSTALL_BLOCKED = "armor_self_uninstall_blocked"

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
    const val ACTION_SET_PERSISTENT_NOTIFICATION = "set_persistent_notification"
    const val ACTION_SET_BLOCK_TORRENTS = "set_block_torrents"
    const val ACTION_SET_SHUFFLE_KEYBOARD = "set_shuffle_keyboard"
    const val ACTION_SET_PRIVATE_DNS = "set_private_dns"
    const val ACTION_SET_AUTO_RELOCK = "set_auto_relock"
    const val ACTION_SET_AUTO_RELOCK_DURATION = "set_auto_relock_duration"
    const val ACTION_SET_GLOBAL_DELAY = "set_global_delay"
    const val ACTION_SET_LOCK_MODE = "set_lock_mode"
    const val ACTION_SET_AUTO_QUARANTINE = "set_auto_quarantine"
    const val ACTION_REMOVE_DEVICE_OWNER = "remove_device_owner"
    const val ACTION_EPHEMERAL = "ephemeral"

    private const val ARMOR_NO_ADD_CLONE_PROFILE = "no_add_clone_profile"

    /** DPM restrictions that are automatically locked while the Cold Turkey lock is armed. */
    val ARMOR_RESTRICTION_KEYS: List<String> = listOf(
        UserManager.DISALLOW_CONFIG_DATE_TIME,
        UserManager.DISALLOW_DEBUGGING_FEATURES,
        UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY,
        UserManager.DISALLOW_SAFE_BOOT,
        UserManager.DISALLOW_FACTORY_RESET,
        UserManager.DISALLOW_ADD_USER,
        ARMOR_NO_ADD_CLONE_PROFILE
    )

    fun isAutoLockedWhileArmed(context: Context, restrictionKey: String): Boolean =
        isArmed(context) && restrictionKey in ARMOR_RESTRICTION_KEYS

    private val ALARM_REQUEST_CODE = 0x0D31A1
    private const val LOCKED_BOOT_RETRY_MS = 5000L

    enum class LockMode(val strength: Int) {
        UNLOCKED(0),
        CODE_ONLY(1),
        DELAY_ONLY(2),
        DELAY_AND_CODE(3);

        val isArmed: Boolean get() = this != UNLOCKED
    }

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

    private val ephemeralExecutors = ConcurrentHashMap<String, () -> Unit>()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ---------------------------------------------------------------------------------------------
    // Lock configuration
    // ---------------------------------------------------------------------------------------------

    fun getLockMode(context: Context): LockMode {
        val stored = prefs(context).getString(KEY_LOCK_MODE, LockMode.UNLOCKED.name)
        return runCatching { LockMode.valueOf(stored!!) }.getOrDefault(LockMode.UNLOCKED)
    }

    fun isArmed(context: Context): Boolean = getLockMode(context).isArmed

    fun requiresDelay(context: Context): Boolean {
        val mode = getLockMode(context)
        return mode == LockMode.DELAY_ONLY || mode == LockMode.DELAY_AND_CODE
    }

    fun requiresCode(context: Context): Boolean {
        val mode = getLockMode(context)
        return mode == LockMode.CODE_ONLY || mode == LockMode.DELAY_AND_CODE
    }

    fun getGlobalDelayMs(context: Context): Long =
        prefs(context).getLong(KEY_GLOBAL_DELAY_MS, DEFAULT_GLOBAL_DELAY_MS)
            .coerceIn(MIN_GLOBAL_DELAY_MS, MAX_GLOBAL_DELAY_MS)

    fun setGlobalDelayMs(context: Context, durationMs: Long) {
        prefs(context).edit(commit = true) {
            putLong(KEY_GLOBAL_DELAY_MS, durationMs.coerceIn(MIN_GLOBAL_DELAY_MS, MAX_GLOBAL_DELAY_MS))
        }
    }

    fun getAutoRelockEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_RELOCK_ENABLED, false)

    fun setAutoRelockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit(commit = true) { putBoolean(KEY_AUTO_RELOCK_ENABLED, enabled) }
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
    }

    fun isAutoQuarantineEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_QUARANTINE_ENABLED, true)

    fun setAutoQuarantineEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit(commit = true) { putBoolean(KEY_AUTO_QUARANTINE_ENABLED, enabled) }
        if (enabled) {
            AutoQuarantineManager.ensureInitialized(context)
            if (isArmed(context)) AutoQuarantineManager.onArmed(context)
        }
    }

    /** Arms the lock in [mode], snapping network time first and then applying the self-protection armor. */
    fun arm(context: Context, mode: LockMode) {
        require(mode.isArmed) { "Use disarm() to leave the armed state" }
        val previous = getLockMode(context)
        prefs(context).edit(commit = true) { putString(KEY_LOCK_MODE, mode.name) }
        if (previous == LockMode.UNLOCKED) {
            applyArmor(context)
        }
        if (isAutoQuarantineEnabled(context)) {
            AutoQuarantineManager.onArmed(context)
        }
    }

    /** Disarms immediately. Policy gating happens before calling this. */
    fun disarm(context: Context) {
        applyDisarmInternal(context)
        cancelAllQueueItems(context)
    }

    fun setLockMode(context: Context, mode: LockMode) {
        if (mode == LockMode.UNLOCKED) disarm(context) else arm(context, mode)
    }

    fun isAutoRelockEnabled(context: Context): Boolean = getAutoRelockEnabled(context)

    private fun applyDisarmInternal(context: Context) {
        prefs(context).edit(commit = true) { putString(KEY_LOCK_MODE, LockMode.UNLOCKED.name) }
        clearArmor(context)
    }

    // ---------------------------------------------------------------------------------------------
    // Self-protection armor
    // ---------------------------------------------------------------------------------------------

    private fun applyArmor(context: Context) {
        val dpm = runCatching { DeviceAdmin.policyManager }.getOrNull() ?: return
        val admin = DeviceAdmin.component
        val packageName = context.packageName
        val isOwner = runCatching { dpm.isDeviceOwnerApp(packageName) }.getOrDefault(false)
        if (!isOwner) return

        // Snap to network time first so the monotonic/calendar baselines start from a truthful clock.
        runCatching { dpm.setAutoTimeEnabled(admin, true) }
            .onFailure { Timber.w(it, "setAutoTimeEnabled failed") }
        runCatching { dpm.setAutoTimeZoneEnabled(admin, true) }
            .onFailure { Timber.w(it, "setAutoTimeZoneEnabled failed") }

        val current = runCatching { dpm.getUserRestrictions(admin) }.getOrNull() ?: Bundle()
        val newlyAdded = prefs(context).getStringSet(KEY_ARMOR_ADDED_KEYS, emptySet()).orEmpty().toMutableSet()
        ARMOR_RESTRICTION_KEYS.forEach { key ->
            val alreadyActive = runCatching { current.getBoolean(key) }.getOrDefault(false)
            runCatching { dpm.addUserRestriction(admin, key) }
                .onSuccess { if (!alreadyActive) newlyAdded.add(key) }
                .onFailure { Timber.w(it, "Failed to add armor restriction %s", key) }
        }
        prefs(context).edit(commit = true) { putStringSet(KEY_ARMOR_ADDED_KEYS, newlyAdded) }

        val uninstallBlocked = runCatching { dpm.isUninstallBlocked(admin, packageName) }.getOrDefault(false)
        if (!uninstallBlocked) {
            runCatching {
                dpm.setUninstallBlocked(admin, packageName, true)
                prefs(context).edit(commit = true) { putBoolean(KEY_ARMOR_SELF_UNINSTALL_BLOCKED, true) }
            }.onFailure { Timber.w(it, "Failed to block uninstall of self") }
        }
    }

    /** Re-applies armor restrictions that were removed while armed (e.g. after a reboot). */
    fun enforceArmorIfArmed(context: Context) {
        if (isArmed(context)) applyArmor(context)
    }

    private fun clearArmor(context: Context) {
        val dpm = runCatching { DeviceAdmin.policyManager }.getOrNull() ?: return
        val admin = DeviceAdmin.component
        val isOwner = runCatching { dpm.isDeviceOwnerApp(context.packageName) }.getOrDefault(false)
        if (!isOwner) return

        val added = prefs(context).getStringSet(KEY_ARMOR_ADDED_KEYS, emptySet()).orEmpty().toSet()
        added.forEach { key ->
            if (!PermanentRestrictionsManager.isDpcPermanent(context, key)) {
                runCatching { dpm.clearUserRestriction(admin, key) }
                    .onFailure { Timber.w(it, "Failed to clear armor restriction %s", key) }
            }
        }
        prefs(context).edit(commit = true) { remove(KEY_ARMOR_ADDED_KEYS) }

        if (prefs(context).getBoolean(KEY_ARMOR_SELF_UNINSTALL_BLOCKED, false)) {
            runCatching { dpm.setUninstallBlocked(admin, context.packageName, false) }
            prefs(context).edit(commit = true) { remove(KEY_ARMOR_SELF_UNINSTALL_BLOCKED) }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Per-item delay queue
    // ---------------------------------------------------------------------------------------------

    fun getPendingItems(context: Context): List<PendingUnlockItem> = loadQueue(context)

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
    ): PendingUnlockItem {
        val queue = loadQueue(context).toMutableList()
        val existing = queue.firstOrNull {
            !it.isRelock && it.actionType == actionType && it.targetKey == targetKey
        }
        if (existing != null) {
            rescheduleAlarm(context)
            return existing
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
        return item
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
        val queue = loadQueue(context).toMutableList()
        queue.add(item)
        saveQueue(context, queue)
        rescheduleAlarm(context)
    }

    fun cancelItem(context: Context, itemId: String) {
        val queue = loadQueue(context).filterNot { it.id == itemId || it.targetKey == itemId }
        saveQueue(context, queue)
        ephemeralExecutors.remove(itemId)
        rescheduleAlarm(context)
    }

    fun cancelAllQueueItems(context: Context) {
        ephemeralExecutors.clear()
        saveQueue(context, emptyList())
        val am = context.getSystemService(AlarmManager::class.java)
        runCatching { am?.cancel(alarmPendingIntent(context)) }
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
                val value = payloadApplyValue(advanced.payload)
                val isDisarm = advanced.baseActionType == ACTION_SET_LOCK_MODE &&
                    value == LockMode.UNLOCKED.name
                val isRemoveDeviceOwner = advanced.baseActionType == ACTION_REMOVE_DEVICE_OWNER
                runCatching { executeItem(context, advanced) }
                    .onFailure { Timber.e(it, "Failed to execute queued action %s", advanced.actionType) }

                if (!advanced.isRelock && getAutoRelockEnabled(context)) {
                    buildRelockItem(context, advanced)?.let { autoRelocks.add(it) }
                }
                if (isDisarm || isRemoveDeviceOwner) {
                    clearQueue = true
                    break
                }
            } else {
                remaining.add(advanced)
            }
        }

        val nextQueue = if (clearQueue) {
            if (autoRelocks.isNotEmpty()) autoRelocks.toList() else emptyList()
        } else {
            remaining + autoRelocks
        }
        saveQueue(context, nextQueue)
        rescheduleAlarm(context)
    }

    /** Credits elapsed monotonic time for all queue entries without executing them. */
    fun checkpointAll(context: Context) {
        MonotonicClockEngine.checkpointAll(context)
        val nowElapsed = MonotonicClockEngine.nowElapsedRealtime()
        val bootCount = MonotonicClockEngine.currentBootCount(context)
        val queue = loadQueue(context)
        if (queue.isNotEmpty()) {
            saveQueue(context, queue.map { advanceItemClock(it, nowElapsed, bootCount) })
        }
    }

    fun onBootCompleted(context: Context) {
        MonotonicClockEngine.onBootCompleted(context)
        val nowElapsed = MonotonicClockEngine.nowElapsedRealtime()
        val bootCount = MonotonicClockEngine.currentBootCount(context)
        val queue = loadQueue(context)
        if (queue.isNotEmpty()) {
            // On a new boot the advance function keeps the accumulated value and moves the baseline
            // to now; BOTH boot broadcasts in the same boot keep counting monotonic time.
            saveQueue(context, queue.map { advanceItemClock(it, nowElapsed, bootCount) })
        }
        enforceArmorIfArmed(context)
        processDueItems(context)
    }

    fun onAlarmFired(context: Context) {
        MonotonicClockEngine.checkpointAll(context)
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
                ACTION_SET_APP_TRACK_BG,
                ACTION_SET_UNINSTALL_BLOCKED,
                ACTION_SET_UPDATE_BLOCKED,
                ACTION_SET_ACCESSIBILITY,
                ACTION_SET_PERSISTENT_NOTIFICATION,
                ACTION_SET_BLOCK_TORRENTS,
                ACTION_SET_SHUFFLE_KEYBOARD,
                ACTION_SET_AUTO_RELOCK,
                ACTION_SET_AUTO_QUARANTINE,
                ACTION_SET_BROWSER_POLICY -> (applyValue as? Boolean)?.let { !it }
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
        val queue = loadQueue(context).toMutableList()
        val duplicate = queue.any {
            it.isRelock && it.actionType == relock.actionType && it.targetKey == relock.targetKey
        }
        if (duplicate) return
        queue.add(relock)
        saveQueue(context, queue)
        rescheduleAlarm(context)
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

    private fun saveQueue(context: Context, items: List<PendingUnlockItem>) {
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
        prefs(context).edit(commit = true) { putString(KEY_QUEUE, array.toString()) }
    }

    // ---------------------------------------------------------------------------------------------
    // Exact wakeups
    // ---------------------------------------------------------------------------------------------

    fun rescheduleAlarm(context: Context, minimumDelayMs: Long = 0L) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = alarmPendingIntent(context)
        val queue = loadQueue(context)
        if (queue.isEmpty()) {
            runCatching { am.cancel(pi) }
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
        if (nextDelay == Long.MAX_VALUE) return
        val triggerAt = nowElapsed + maxOf(nextDelay, minimumDelayMs)
        runCatching {
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }.onFailure {
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }.onFailure { error -> Timber.w(error, "Failed to schedule delay queue alarm") }
        }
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
        PermanentRestrictionsManager.clearAll(context)
        cancelAllQueueItems(context)
        clearDeviceOwner(context)
        applyDisarmInternal(context)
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
        val value = root?.opt("apply")?.takeUnless { it == null || it == JSONObject.NULL }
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
                        if (enabled) dpm.addUserRestriction(admin, key)
                        else dpm.clearUserRestriction(admin, key)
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
                if (enabled) {
                    DechainerAccessibilityService.cancelServiceDisable()
                    DeviceOwnerRepository.changeAccessibilityPermission(true)
                } else {
                    AccessibilityKeepAliveService.stop(context)
                    DechainerAccessibilityService.prepareServiceDisable()
                    DeviceOwnerRepository.changeAccessibilityPermission(false)
                }
            }
            ACTION_SET_PERSISTENT_NOTIFICATION -> {
                val enabled = value as? Boolean ?: return
                AccessibilityKeepAliveSettings.setEnabled(context, enabled)
                if (enabled) AccessibilityKeepAliveService.start(context)
                else AccessibilityKeepAliveService.stop(context)
            }
            ACTION_SET_BLOCK_TORRENTS -> {
                val enabled = value as? Boolean ?: return
                SecurityManager.setBlockTorrentsEnabled(context, enabled)
            }
            ACTION_SET_SHUFFLE_KEYBOARD -> {
                val enabled = value as? Boolean ?: return
                SecurityManager.setShuffleKeyboardEnabled(context, enabled)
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
                val mode = runCatching { LockMode.valueOf(modeName) }.getOrNull() ?: return
                if (mode == LockMode.UNLOCKED) applyDisarmInternal(context)
                else arm(context, mode)
            }
            ACTION_SET_AUTO_QUARANTINE -> {
                val enabled = value as? Boolean ?: return
                setAutoQuarantineEnabled(context, enabled)
            }
            ACTION_REMOVE_DEVICE_OWNER -> {
                clearDeviceOwner(context)
                cancelAllQueueItems(context)
                applyDisarmInternal(context)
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
