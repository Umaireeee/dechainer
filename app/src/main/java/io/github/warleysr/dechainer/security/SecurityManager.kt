package io.github.warleysr.dechainer.security

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.os.UserManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.warleysr.dechainer.BuildConfig
import io.github.warleysr.dechainer.data.DeviceAdmin
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.MonotonicClockEngine
import io.github.warleysr.dechainer.data.SuspensionCoordinator
import io.github.warleysr.dechainer.data.SuspensionLogRepository
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.notifications.ImpulseBlockAlarmReceiver
import io.github.warleysr.dechainer.tiles.ImpulseLockTileService
import timber.log.Timber
import java.security.SecureRandom
import androidx.core.content.edit

class SecurityManager {

    /** What the "I'm having impulses" panic button does on top of locking Dechainer itself. */
    enum class ImpulseAction {
        /** Only the timer that already blocks access to Dechainer. */
        TIMER_ONLY,

        /** The timer, plus suspending a user-picked list of apps until it runs out. */
        TIMER_AND_SUSPEND
    }

    companion object {
        private const val CHAR_POOL = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"

        const val IMPULSE_MIN_DURATION_MINUTES = 15
        const val IMPULSE_MAX_DURATION_MINUTES = 360
        const val IMPULSE_DEFAULT_DURATION_MINUTES = 60

        const val DEBUG_AUTO_START_SESSION_KEY = "debug_auto_start_session"

        private const val DEBUG_RESTORE_UNKNOWN_SOURCES_KEY = "debug_restore_unknown_sources_restriction"
        internal const val TIMER_IMPULSE_BLOCK = "impulse_block"
        private const val IMPULSE_ALARM_REQUEST_CODE = 0x0A17E1

        private val isRecoveryKeySet = mutableStateOf(false)

        /** Elapsed-realtime deadline of the current recovery session (never wall-clock). */
        var sessionEndTime by mutableLongStateOf(0L)
            private set

        fun isSessionActive(): Boolean =
            sessionEndTime > 0L && SystemClock.elapsedRealtime() < sessionEndTime

        fun getSessionRemainingMs(): Long =
            if (sessionEndTime <= 0L) 0L
            else (sessionEndTime - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

        fun startSession() {
            sessionEndTime = SystemClock.elapsedRealtime() + (10 * 60 * 1000) // 10 minutes
        }

        /** Restarts the 10-minute countdown of a session that is still active; an expired one needs the code again. */
        fun renewSession() {
            if (isSessionActive()) startSession()
        }

        fun endSession() {
            sessionEndTime = 0L
        }

        fun consumeDebugAutoStartSession(context: Context): Boolean {
            if (!BuildConfig.DEBUG) return false

            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean(DEBUG_AUTO_START_SESSION_KEY, false)) return false

            prefs.edit { remove(DEBUG_AUTO_START_SESSION_KEY) }
            startSession()
            return true
        }

        fun suspendUnknownSourcesRestrictionForDebugInstall(context: Context) {
            if (!BuildConfig.DEBUG) return

            val dpm = DeviceAdmin.policyManager
            val admin = DeviceAdmin.component
            if (!dpm.isAdminActive(admin)) return

            val wasActive = dpm.getUserRestrictions(admin)
                .getBoolean(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)
            if (wasActive) {
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)
            }

            context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE).edit {
                putBoolean(DEBUG_RESTORE_UNKNOWN_SOURCES_KEY, wasActive)
            }
        }

        fun consumeDebugRestoreUnknownSourcesRestriction(context: Context) {
            if (!BuildConfig.DEBUG) return

            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean(DEBUG_RESTORE_UNKNOWN_SOURCES_KEY, false)) return
            prefs.edit { remove(DEBUG_RESTORE_UNKNOWN_SOURCES_KEY) }

            val dpm = DeviceAdmin.policyManager
            val admin = DeviceAdmin.component
            if (dpm.isAdminActive(admin)) {
                dpm.addUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY)
            }
        }

        fun isImpulseEditingUnlocked(context: Context): Boolean {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            return prefs.getBoolean("impulse_edit_unlocked", false)
        }

        fun setImpulseEditingUnlocked(context: Context, unlocked: Boolean) {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            prefs.edit { putBoolean("impulse_edit_unlocked", unlocked) }
        }

        fun getImpulseAction(context: Context): ImpulseAction {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            val stored = prefs.getString("impulse_action", ImpulseAction.TIMER_ONLY.name)!!
            return runCatching { ImpulseAction.valueOf(stored) }.getOrDefault(ImpulseAction.TIMER_ONLY)
        }

        fun setImpulseAction(context: Context, action: ImpulseAction) {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            prefs.edit { putString("impulse_action", action.name) }
        }

        /** Always inside [IMPULSE_MIN_DURATION_MINUTES]..[IMPULSE_MAX_DURATION_MINUTES]. */
        fun getImpulseDurationMinutes(context: Context): Int {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            return prefs.getInt("impulse_duration_minutes", IMPULSE_DEFAULT_DURATION_MINUTES)
                .coerceIn(IMPULSE_MIN_DURATION_MINUTES, IMPULSE_MAX_DURATION_MINUTES)
        }

        fun setImpulseDurationMinutes(context: Context, minutes: Int) {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            prefs.edit {
                putInt(
                    "impulse_duration_minutes",
                    minutes.coerceIn(IMPULSE_MIN_DURATION_MINUTES, IMPULSE_MAX_DURATION_MINUTES)
                )
            }
            ImpulseLockTileService.requestUpdate(context)
        }

        /** Apps the user picked to be suspended while an impulse block is running. */
        fun getImpulseSuspendedApps(context: Context): Set<String> {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            return prefs.getStringSet("impulse_suspended_apps", emptySet()) ?: emptySet()
        }

        fun setImpulseSuspendedApps(context: Context, packages: Set<String>) {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            prefs.edit { putStringSet("impulse_suspended_apps", packages) }
        }

        /**
         * Apps that are suspended *right now* because of an impulse block, as opposed to the list
         * the user configured — the two can differ if the configuration changes mid-block, and
         * releasing has to act on what was actually suspended.
         */
        fun getActiveImpulseSuspension(context: Context): Set<String> {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            return prefs.getStringSet("impulse_active_suspension", emptySet()) ?: emptySet()
        }

        fun setActiveImpulseSuspension(context: Context, packages: Set<String>) {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            prefs.edit { putStringSet("impulse_active_suspension", packages) }
        }

        fun clearActiveImpulseSuspension(context: Context) {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            prefs.edit { remove("impulse_active_suspension") }
        }

        fun startImpulseBlock(context: Context) {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            val duration = getImpulseDurationMinutes(app) * 60 * 1000L
            MonotonicClockEngine.startTimer(app, TIMER_IMPULSE_BLOCK, duration)
            prefs.edit(commit = true) {
                putBoolean("impulse_block_active", true)
            }
            scheduleImpulseBlockAlarm(app, duration)
            if (getImpulseAction(app) == ImpulseAction.TIMER_AND_SUSPEND) {
                applyImpulseSuspension(app)
            }
            ImpulseLockTileService.requestUpdate(app)
        }

        fun applyImpulseSuspension(context: Context): Set<String> {
            val app = context.applicationContext
            if (getImpulseAction(app) != ImpulseAction.TIMER_AND_SUSPEND) return emptySet()
            val targets = getImpulseSuspendedApps(app)
            val alreadySuspended = getActiveImpulseSuspension(app)
            if (targets.isEmpty()) {
                alreadySuspended.forEach { pkg ->
                    SuspensionCoordinator.removeHold(app, pkg, SuspensionCoordinator.HoldReason.IMPULSE)
                }
                clearActiveImpulseSuspension(app)
                return emptySet()
            }
            (alreadySuspended - targets).forEach { pkg ->
                SuspensionCoordinator.removeHold(app, pkg, SuspensionCoordinator.HoldReason.IMPULSE)
            }
            val active = mutableSetOf<String>()
            targets.forEach { pkg ->
                val before = SuspensionCoordinator.getHolds(app, pkg)
                if (SuspensionCoordinator.addHold(app, pkg, SuspensionCoordinator.HoldReason.IMPULSE)) {
                    active.add(pkg)
                    if (SuspensionCoordinator.HoldReason.IMPULSE !in before) {
                        SuspensionLogRepository.log(app, pkg, SuspensionReason.IMPULSE_LOCK)
                    }
                }
            }
            setActiveImpulseSuspension(app, active)
            return active
        }

        internal fun isImpulseHoldStale(context: Context, packageName: String): Boolean {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            val activeSet = getActiveImpulseSuspension(app)
            val blockActive = prefs.getBoolean("impulse_block_active", false)
            if (!blockActive && packageName !in activeSet) return false
            if (!blockActive) return true
            val remaining = MonotonicClockEngine.getRemainingMs(app, TIMER_IMPULSE_BLOCK) ?: 0L
            return remaining <= 0L
        }

        internal fun cleanupExpiredImpulseMetadata(context: Context, packageName: String) {
            val app = context.applicationContext
            if (!isImpulseHoldStale(app, packageName)) return
            val prefs = app.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("impulse_block_active", false)) {
                expireImpulseBlock(app)
                return
            }
            val active = getActiveImpulseSuspension(app)
            if (packageName in active) {
                val updated = active - packageName
                if (updated.isEmpty()) clearActiveImpulseSuspension(app)
                else setActiveImpulseSuspension(app, updated)
            }
            val remaining = MonotonicClockEngine.getRemainingMs(app, TIMER_IMPULSE_BLOCK) ?: 0L
            if (remaining <= 0L) MonotonicClockEngine.cancelTimer(app, TIMER_IMPULSE_BLOCK)
        }

        fun getImpulseBlockRemainingTime(context: Context): Long {
            val prefs = context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("impulse_block_active", false)) return -1L

            val remaining = MonotonicClockEngine.getRemainingMs(context, TIMER_IMPULSE_BLOCK)
            if (remaining == null || remaining <= 0L) {
                expireImpulseBlock(context)
                return -1L
            }
            return remaining
        }

        /** Releases all impulse holds and clears persistent block state. */
        fun expireImpulseBlock(context: Context) {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            MonotonicClockEngine.cancelTimer(app, TIMER_IMPULSE_BLOCK)
            prefs.edit(commit = true) { putBoolean("impulse_block_active", false) }
            val active = getActiveImpulseSuspension(app)
            active.forEach { pkg ->
                SuspensionCoordinator.removeHold(app, pkg, SuspensionCoordinator.HoldReason.IMPULSE)
            }
            SuspensionCoordinator.removeAllHoldsWithReason(
                app,
                SuspensionCoordinator.HoldReason.IMPULSE
            )
            clearActiveImpulseSuspension(app)
            cancelImpulseBlockAlarm(app)
            ImpulseLockTileService.requestUpdate(app)
        }

        fun onImpulseBlockAlarm(context: Context) {
            val app = context.applicationContext
            val remaining = getImpulseBlockRemainingTime(app)
            if (remaining > 0L) {
                scheduleImpulseBlockAlarm(app, remaining)
                if (getImpulseAction(app) == ImpulseAction.TIMER_AND_SUSPEND) {
                    applyImpulseSuspension(app)
                }
            } else {
                expireImpulseBlock(app)
            }
        }

        /** Re-arms the exact impulse expiry wakeup after boot/process death. */
        fun rescheduleImpulseBlockAlarm(context: Context) {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("impulse_block_active", false)) {
                cancelImpulseBlockAlarm(app)
                return
            }
            val remaining = getImpulseBlockRemainingTime(app)
            if (remaining > 0L) {
                scheduleImpulseBlockAlarm(app, remaining)
                if (getImpulseAction(app) == ImpulseAction.TIMER_AND_SUSPEND) {
                    applyImpulseSuspension(app)
                }
            } else {
                cancelImpulseBlockAlarm(app)
            }
        }

        fun scheduleImpulseBlockAlarm(context: Context, remainingMs: Long) {
            if (remainingMs <= 0L) return
            val app = context.applicationContext
            val alarmManager = app.getSystemService(AlarmManager::class.java) ?: return
            val triggerAt = MonotonicClockEngine.nowElapsedRealtime() + remainingMs
            val pendingIntent = impulseAlarmPendingIntent(app)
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
                }.onFailure { error ->
                    Timber.w(error, "Failed to schedule impulse block alarm")
                }
            }
        }

        private fun cancelImpulseBlockAlarm(context: Context) {
            val app = context.applicationContext
            val alarmManager = app.getSystemService(AlarmManager::class.java) ?: return
            runCatching { alarmManager.cancel(impulseAlarmPendingIntent(app)) }
        }

        private fun impulseAlarmPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context.applicationContext,
            IMPULSE_ALARM_REQUEST_CODE,
            Intent(context.applicationContext, ImpulseBlockAlarmReceiver::class.java).apply {
                action = ImpulseBlockAlarmReceiver.ACTION_IMPULSE_BLOCK_ALARM
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        fun generateRecoveryCode(length: Int = 16): String {
            val random = SecureRandom()
            return (1..length)
                .map { CHAR_POOL[random.nextInt(CHAR_POOL.length)] }
                .joinToString("")
        }

        fun getRecoveryCode(context: Context) : String? {
            return context.getSharedPreferences("recovery_prefs", Context.MODE_PRIVATE).getString("recovery_code", null)
        }

        fun isRecoveryCodeSet(context: Context) : Boolean  {
            isRecoveryKeySet.value = getRecoveryCode(context) != null
            return isRecoveryKeySet.value
        }

        fun saveRecoveryCode(context: Context, code: String) {
            val prefs = context.getSharedPreferences("recovery_prefs", Context.MODE_PRIVATE)
            prefs.edit { putString("recovery_code", code) }
            isRecoveryKeySet.value = true
        }

        fun validateRecoveryCode(userInput: String, storedKey: String): Boolean {
            if (isSessionActive()) return true

            return userInput == storedKey
        }

        fun startForcedRemoval(context: Context) {
            LockPolicyEngine.startNuclearRemoval(context)
        }

        fun cancelForcedRemoval(context: Context) {
            LockPolicyEngine.cancelNuclearRemoval(context)
        }

        fun getForcedRemovalRemainingTime(context: Context): Long {
            return LockPolicyEngine.getNuclearRemovalRemainingMs(context)
        }

        fun completeForcedRemoval(context: Context) {
            LockPolicyEngine.completeNuclearRemoval(context)
        }

    }
}
