package io.github.warleysr.dechainer.data

import android.Manifest
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.models.FocusProfile
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.notifications.FocusNotifier
import io.github.warleysr.dechainer.notifications.FocusReceiver
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.security.NotificationListenerWatchdog
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.security.SystemTimeSource
import io.github.warleysr.dechainer.tiles.FocusModeTileService
import io.github.warleysr.dechainer.utils.ExactAlarmScheduler
import timber.log.Timber

/**
 * Pomodoro-style focus mode supporting both reusable [FocusProfile] lockdown sessions (with a
 * fixed wall-clock end boundary, Pomodoro cycle logging, and reboot persistence) and legacy
 * ad-hoc sessions. Every entry point (alarm, reboot, notification action, process start) calls
 * [sync], which is idempotent.
 */
object FocusMode {
    const val PREFS_NAME = "focus_prefs"

    const val FOCUS_MIN_MINUTES = 5
    const val FOCUS_MAX_MINUTES = 120
    const val FOCUS_DEFAULT_MINUTES = 25

    const val SHORT_BREAK_MIN_MINUTES = 1
    const val SHORT_BREAK_MAX_MINUTES = 30
    const val SHORT_BREAK_DEFAULT_MINUTES = 5

    const val LONG_BREAK_MIN_MINUTES = 5
    const val LONG_BREAK_MAX_MINUTES = 60
    const val LONG_BREAK_DEFAULT_MINUTES = 15

    const val CYCLES_MIN = 2
    const val CYCLES_MAX = 8
    const val CYCLES_DEFAULT = 4

    enum class Phase {
        FOCUS,
        SHORT_BREAK,
        LONG_BREAK,

        /** A break ran out without auto-start on: nothing is suspended until the next focus is started. */
        WAITING
    }

    data class Status(
        val phase: Phase,
        val paused: Boolean,
        val releasedApps: Boolean,
        val remainingMillis: Long,
        val phaseDurationMillis: Long,
        val completedFocus: Int,
        val cyclesBeforeLongBreak: Int,
        val profileId: String? = null,
        val profileName: String? = null,
        val profileColorHex: Long? = null,
        val profileIconName: String? = null,
        val sessionStartedAtWall: Long = 0L,
        val sessionEndsAtWall: Long = 0L,
        val sessionRemainingMillis: Long = 0L,
        val blockEarlyCancel: Boolean = false,
        val workMinutes: Int = 0,
        val breakMinutes: Int = 0
    ) {
        val isProfileSession: Boolean
            get() = profileId != null
    }

    private const val KEY_FOCUS_MINUTES = "focus_minutes"
    private const val KEY_SHORT_BREAK_MINUTES = "short_break_minutes"
    private const val KEY_LONG_BREAK_MINUTES = "long_break_minutes"
    private const val KEY_CYCLES = "cycles_before_long_break"
    private const val KEY_AUTO_START_FOCUS = "auto_start_focus"
    private const val KEY_SOUND_ENABLED = "sound_enabled"
    private const val KEY_VIBRATION_ENABLED = "vibration_enabled"
    private const val KEY_APPS = "suspended_apps"
    private const val KEY_GROUPS = "suspended_groups"
    private const val KEY_RESTRICTIONS = "focus_restrictions"

    private const val KEY_PHASE = "phase"
    private const val KEY_PHASE_START_RTC = "phase_start_rtc"
    private const val KEY_PHASE_START_ELAPSED = "phase_start_elapsed"
    private const val KEY_PHASE_DURATION = "phase_duration"
    private const val KEY_PHASE_BOOT_COUNT = "phase_boot_count"
    private const val KEY_PAUSED_REMAINING = "paused_remaining"
    private const val KEY_PAUSE_RELEASES = "pause_releases"
    private const val KEY_COMPLETED_FOCUS = "completed_focus"
    private const val KEY_ACTIVE_SUSPENSION = "active_suspension"
    private const val KEY_ACTIVE_RESTRICTIONS = "active_restrictions"

    // Active profile session keys
    private const val KEY_ACTIVE_PROFILE_ID = "active_profile_id"
    private const val KEY_ACTIVE_PROFILE_NAME = "active_profile_name"
    private const val KEY_ACTIVE_PROFILE_COLOR = "active_profile_color"
    private const val KEY_ACTIVE_PROFILE_ICON = "active_profile_icon"
    private const val KEY_SESSION_STARTED_WALL = "session_started_wall"
    private const val KEY_SESSION_ENDS_WALL = "session_ends_wall"
    private const val KEY_SESSION_STARTED_ELAPSED = "session_started_elapsed"
    private const val KEY_SESSION_ENDS_ELAPSED = "session_ends_elapsed"
    private const val KEY_SESSION_BOOT_COUNT = "session_boot_count"
    private const val KEY_SESSION_WORK_MINUTES = "session_work_minutes"
    private const val KEY_SESSION_BREAK_MINUTES = "session_break_minutes"
    private const val KEY_SESSION_BLOCK_EARLY_CANCEL = "session_block_early_cancel"
    private const val KEY_SESSION_WHITELIST = "session_whitelist"
    private const val KEY_SESSION_BREAK_WHITELIST = "session_break_whitelist"
    private const val KEY_SESSION_COMPLETED_POMODOROS = "session_completed_pomodoros"
    private const val KEY_SESSION_LAST_LOGGED_PHASE_START = "session_last_logged_phase_start"

    private const val ALARM_REQUEST_CODE_PHASE = 0x464F4301
    private const val ALARM_REQUEST_CODE_SESSION_END = 0x464F4310

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun nowWall(): Long = DelayLockManager.timeSource.wallClockMillis()

    private fun nowElapsed(): Long = DelayLockManager.timeSource.elapsedRealtime().coerceAtLeast(0L)

    private fun bootCount(context: Context): Int =
        DelayLockManager.timeSource.bootCount(context.applicationContext)

    fun getFocusMinutes(context: Context) = prefs(context)
        .getInt(KEY_FOCUS_MINUTES, FOCUS_DEFAULT_MINUTES).coerceIn(FOCUS_MIN_MINUTES, FOCUS_MAX_MINUTES)

    fun setFocusMinutes(context: Context, minutes: Int) = prefs(context).edit {
        putInt(KEY_FOCUS_MINUTES, minutes.coerceIn(FOCUS_MIN_MINUTES, FOCUS_MAX_MINUTES))
    }

    fun getShortBreakMinutes(context: Context) = prefs(context)
        .getInt(KEY_SHORT_BREAK_MINUTES, SHORT_BREAK_DEFAULT_MINUTES)
        .coerceIn(SHORT_BREAK_MIN_MINUTES, SHORT_BREAK_MAX_MINUTES)

    fun setShortBreakMinutes(context: Context, minutes: Int) = prefs(context).edit {
        putInt(KEY_SHORT_BREAK_MINUTES, minutes.coerceIn(SHORT_BREAK_MIN_MINUTES, SHORT_BREAK_MAX_MINUTES))
    }

    fun getLongBreakMinutes(context: Context) = prefs(context)
        .getInt(KEY_LONG_BREAK_MINUTES, LONG_BREAK_DEFAULT_MINUTES)
        .coerceIn(LONG_BREAK_MIN_MINUTES, LONG_BREAK_MAX_MINUTES)

    fun setLongBreakMinutes(context: Context, minutes: Int) = prefs(context).edit {
        putInt(KEY_LONG_BREAK_MINUTES, minutes.coerceIn(LONG_BREAK_MIN_MINUTES, LONG_BREAK_MAX_MINUTES))
    }

    fun getCyclesBeforeLongBreak(context: Context) = prefs(context)
        .getInt(KEY_CYCLES, CYCLES_DEFAULT).coerceIn(CYCLES_MIN, CYCLES_MAX)

    fun setCyclesBeforeLongBreak(context: Context, cycles: Int) {
        prefs(context).edit { putInt(KEY_CYCLES, cycles.coerceIn(CYCLES_MIN, CYCLES_MAX)) }
        FocusNotifier.showStatus(context)
    }

    fun isAutoStartFocus(context: Context) = prefs(context).getBoolean(KEY_AUTO_START_FOCUS, false)

    fun setAutoStartFocus(context: Context, enabled: Boolean) =
        prefs(context).edit { putBoolean(KEY_AUTO_START_FOCUS, enabled) }

    fun isSoundEnabled(context: Context) = prefs(context).getBoolean(KEY_SOUND_ENABLED, true)

    fun isVibrationEnabled(context: Context) = prefs(context).getBoolean(KEY_VIBRATION_ENABLED, true)

    fun setVibrationEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit { putBoolean(KEY_VIBRATION_ENABLED, enabled) }

    fun setSoundEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit { putBoolean(KEY_SOUND_ENABLED, enabled) }

    fun getApps(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_APPS, emptySet()) ?: emptySet()

    fun setApps(context: Context, packages: Set<String>) {
        prefs(context).edit { putStringSet(KEY_APPS, packages) }
        if (isEnforcing(context)) {
            applySuspension(context, enforce = true)
            FocusNotifier.showStatus(context)
        }
    }

    fun getGroupIds(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_GROUPS, emptySet()) ?: emptySet()

    fun setGroupIds(context: Context, groupIds: Set<String>) {
        prefs(context).edit { putStringSet(KEY_GROUPS, groupIds) }
        if (isEnforcing(context)) {
            applySuspension(context, enforce = true)
            FocusNotifier.showStatus(context)
        }
    }

    fun getAllTargetApps(context: Context): Set<String> {
        val individual = getApps(context)
        val groupIds = getGroupIds(context)
        val fromGroups = if (groupIds.isEmpty()) emptySet() else {
            AppGroupRepository.getGroups().filter { it.id in groupIds }.flatMap { it.packageNames }.toSet()
        }
        return individual + fromGroups
    }

    fun getFocusRestrictions(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_RESTRICTIONS, emptySet()) ?: emptySet()

    fun setFocusRestrictions(context: Context, restrictions: Set<String>) {
        prefs(context).edit { putStringSet(KEY_RESTRICTIONS, restrictions) }
        if (isEnforcing(context)) {
            applyRestrictions(context, enforce = true)
        }
    }

    fun getActiveRestrictions(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_ACTIVE_RESTRICTIONS, emptySet()) ?: emptySet()

    fun isActive(context: Context) = currentPhase(context) != null

    fun isProfileSessionActive(context: Context): Boolean =
        currentPhase(context) != null && !getActiveProfileId(context).isNullOrBlank()

    fun getActiveProfileId(context: Context): String? =
        prefs(context).getString(KEY_ACTIVE_PROFILE_ID, null)?.takeIf { it.isNotBlank() }

    fun canStopEarly(context: Context): Boolean {
        if (!isProfileSessionActive(context)) return true
        val p = prefs(context)
        val locked = p.getBoolean(KEY_SESSION_BLOCK_EARLY_CANCEL, true)
        if (!locked) return true
        return sessionRemainingMillis(context) <= 0L
    }

    private fun currentPhase(context: Context): Phase? = prefs(context).getString(KEY_PHASE, null)
        ?.let { runCatching { Phase.valueOf(it) }.getOrNull() }

    private fun isPaused(context: Context) = prefs(context).contains(KEY_PAUSED_REMAINING)

    private fun isTicking(context: Context): Boolean {
        val phase = currentPhase(context) ?: return false
        return phase != Phase.WAITING && !isPaused(context)
    }

    private fun isReleasedPause(context: Context) = prefs(context).getBoolean(KEY_PAUSE_RELEASES, false)

    private fun isEnforcing(context: Context): Boolean {
        val phase = currentPhase(context) ?: return false
        if (isPaused(context) && isReleasedPause(context)) return false
        return if (isProfileSessionActive(context)) {
            true
        } else {
            phase == Phase.FOCUS
        }
    }

    fun getStatus(context: Context): Status? {
        val phase = currentPhase(context) ?: return null
        val p = prefs(context)
        val paused = isPaused(context)
        val profileId = getActiveProfileId(context)
        val isProfile = profileId != null
        return Status(
            phase = phase,
            paused = paused,
            releasedApps = paused && isReleasedPause(context),
            remainingMillis = when {
                phase == Phase.WAITING -> 0L
                paused -> p.getLong(KEY_PAUSED_REMAINING, 0L)
                else -> remainingMillis(context).coerceAtLeast(0L)
            },
            phaseDurationMillis = p.getLong(KEY_PHASE_DURATION, 0L),
            completedFocus = if (isProfile) {
                p.getInt(KEY_SESSION_COMPLETED_POMODOROS, 0)
            } else {
                p.getInt(KEY_COMPLETED_FOCUS, 0)
            },
            cyclesBeforeLongBreak = getCyclesBeforeLongBreak(context),
            profileId = profileId,
            profileName = if (isProfile) p.getString(KEY_ACTIVE_PROFILE_NAME, null) else null,
            profileColorHex = if (isProfile && p.contains(KEY_ACTIVE_PROFILE_COLOR)) {
                p.getLong(KEY_ACTIVE_PROFILE_COLOR, 0xFF3B82F6L)
            } else null,
            profileIconName = if (isProfile) p.getString(KEY_ACTIVE_PROFILE_ICON, null) else null,
            sessionStartedAtWall = if (isProfile) p.getLong(KEY_SESSION_STARTED_WALL, 0L) else 0L,
            sessionEndsAtWall = if (isProfile) p.getLong(KEY_SESSION_ENDS_WALL, 0L) else 0L,
            sessionRemainingMillis = if (isProfile) sessionRemainingMillis(context).coerceAtLeast(0L) else 0L,
            blockEarlyCancel = if (isProfile) p.getBoolean(KEY_SESSION_BLOCK_EARLY_CANCEL, true) else false,
            workMinutes = if (isProfile) p.getInt(KEY_SESSION_WORK_MINUTES, 25) else getFocusMinutes(context),
            breakMinutes = if (isProfile) p.getInt(KEY_SESSION_BREAK_MINUTES, 5) else getShortBreakMinutes(context)
        )
    }

    /** What was actually suspended — releasing acts on this, since the configured list may have changed. */
    fun getActiveSuspension(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_ACTIVE_SUSPENSION, emptySet()) ?: emptySet()

    fun isHolding(context: Context, pkg: String) = pkg in getActiveSuspension(context)

    @Synchronized
    fun startProfileSession(
        context: Context,
        profile: FocusProfile,
        durationMillis: Long,
        workMinutesOverride: Int? = null,
        breakMinutesOverride: Int? = null
    ): Boolean {
        val ctx = context.applicationContext
        if (durationMillis <= 0L) return false
        if (isProfileSessionActive(ctx) && !canStopEarly(ctx)) return false

        val workMin = (workMinutesOverride ?: profile.defaultWorkMinutes)
            .coerceIn(FocusProfileRepository.WORK_MIN_MINUTES, FocusProfileRepository.WORK_MAX_MINUTES)
        val breakMin = (breakMinutesOverride ?: profile.defaultBreakMinutes)
            .coerceIn(FocusProfileRepository.BREAK_MIN_MINUTES, FocusProfileRepository.BREAK_MAX_MINUTES)

        val wall = nowWall()
        val elapsed = nowElapsed()
        val boot = bootCount(ctx)
        val endsWall = wall + durationMillis
        val endsElapsed = elapsed + durationMillis
        val firstPhaseDuration = minOf(workMin * 60_000L, durationMillis).coerceAtLeast(1L)

        prefs(ctx).edit(commit = true) {
            remove(KEY_PAUSED_REMAINING)
            remove(KEY_PAUSE_RELEASES)
            remove(KEY_SESSION_LAST_LOGGED_PHASE_START)
            putString(KEY_PHASE, Phase.FOCUS.name)
            putLong(KEY_PHASE_START_RTC, wall)
            putLong(KEY_PHASE_START_ELAPSED, elapsed)
            putLong(KEY_PHASE_DURATION, firstPhaseDuration)
            putInt(KEY_PHASE_BOOT_COUNT, boot)
            putInt(KEY_COMPLETED_FOCUS, 0)

            putString(KEY_ACTIVE_PROFILE_ID, profile.id)
            putString(KEY_ACTIVE_PROFILE_NAME, profile.name)
            putLong(KEY_ACTIVE_PROFILE_COLOR, profile.colorHex)
            putString(KEY_ACTIVE_PROFILE_ICON, profile.iconName)
            putLong(KEY_SESSION_STARTED_WALL, wall)
            putLong(KEY_SESSION_ENDS_WALL, endsWall)
            putLong(KEY_SESSION_STARTED_ELAPSED, elapsed)
            putLong(KEY_SESSION_ENDS_ELAPSED, endsElapsed)
            putInt(KEY_SESSION_BOOT_COUNT, boot)
            putInt(KEY_SESSION_WORK_MINUTES, workMin)
            putInt(KEY_SESSION_BREAK_MINUTES, breakMin)
            putBoolean(KEY_SESSION_BLOCK_EARLY_CANCEL, profile.blockEarlyCancel)
            putStringSet(KEY_SESSION_WHITELIST, profile.whitelistedPackages.toSet())
            putStringSet(KEY_SESSION_BREAK_WHITELIST, profile.breakWhitelistedPackages.toSet())
            putInt(KEY_SESSION_COMPLETED_POMODOROS, 0)
        }

        grantNotificationPermission(ctx)
        applyState(ctx)
        return true
    }

    fun startProfileSessionUntil(
        context: Context,
        profile: FocusProfile,
        endsAtWallMs: Long,
        workMinutesOverride: Int? = null,
        breakMinutesOverride: Int? = null
    ): Boolean {
        val duration = endsAtWallMs - nowWall()
        return startProfileSession(context, profile, duration, workMinutesOverride, breakMinutesOverride)
    }

    @Synchronized
    fun extendSession(context: Context, additionalMillis: Long): Boolean {
        val ctx = context.applicationContext
        if (!isProfileSessionActive(ctx) || additionalMillis <= 0L) return false
        sync(ctx)
        if (!isProfileSessionActive(ctx)) return false

        val p = prefs(ctx)
        val oldEndsWall = p.getLong(KEY_SESSION_ENDS_WALL, 0L)
        val oldEndsElapsed = p.getLong(KEY_SESSION_ENDS_ELAPSED, 0L)
        val newEndsWall = oldEndsWall + additionalMillis
        val newEndsElapsed = oldEndsElapsed + additionalMillis

        val phase = currentPhase(ctx)
        val phaseStartWall = p.getLong(KEY_PHASE_START_RTC, 0L)
        val phaseDuration = p.getLong(KEY_PHASE_DURATION, 0L)
        val nominalMs = when (phase) {
            Phase.FOCUS -> p.getInt(KEY_SESSION_WORK_MINUTES, 25) * 60_000L
            Phase.SHORT_BREAK, Phase.LONG_BREAK -> p.getInt(KEY_SESSION_BREAK_MINUTES, 5) * 60_000L
            else -> 0L
        }
        val expandedPhaseDuration = if (nominalMs > 0L && phaseDuration < nominalMs && phaseStartWall > 0L) {
            minOf(nominalMs, (newEndsWall - phaseStartWall).coerceAtLeast(phaseDuration))
        } else {
            phaseDuration
        }

        p.edit(commit = true) {
            putLong(KEY_SESSION_ENDS_WALL, newEndsWall)
            putLong(KEY_SESSION_ENDS_ELAPSED, newEndsElapsed)
            if (expandedPhaseDuration > phaseDuration) {
                putLong(KEY_PHASE_DURATION, expandedPhaseDuration)
            }
        }
        applyState(ctx)
        return true
    }

    fun extendSessionUntil(context: Context, newEndsAtWallMs: Long): Boolean {
        val ctx = context.applicationContext
        if (!isProfileSessionActive(ctx)) return false
        val currentEnd = prefs(ctx).getLong(KEY_SESSION_ENDS_WALL, 0L)
        return extendSession(ctx, newEndsAtWallMs - currentEnd)
    }

    @Synchronized
    fun onActiveProfileTightened(context: Context, profile: FocusProfile) {
        val ctx = context.applicationContext
        if (!isProfileSessionActive(ctx) || getActiveProfileId(ctx) != profile.id) return
        prefs(ctx).edit(commit = true) {
            putString(KEY_ACTIVE_PROFILE_NAME, profile.name)
            putLong(KEY_ACTIVE_PROFILE_COLOR, profile.colorHex)
            putString(KEY_ACTIVE_PROFILE_ICON, profile.iconName)
            putStringSet(KEY_SESSION_WHITELIST, profile.whitelistedPackages.toSet())
            putStringSet(KEY_SESSION_BREAK_WHITELIST, profile.breakWhitelistedPackages.toSet())
            putBoolean(KEY_SESSION_BLOCK_EARLY_CANCEL, profile.blockEarlyCancel)
        }
        applyState(ctx)
    }

    @Synchronized
    fun startFocus(context: Context) {
        val ctx = context.applicationContext
        if (isProfileSessionActive(ctx)) {
            if (currentPhase(ctx) == Phase.WAITING) {
                val remSession = sessionRemainingMillis(ctx)
                if (remSession <= 0L) {
                    sync(ctx)
                } else {
                    val workMs = prefs(ctx).getInt(KEY_SESSION_WORK_MINUTES, 25) * 60_000L
                    startProfilePhase(ctx, Phase.FOCUS, minOf(workMs, remSession).coerceAtLeast(1L))
                    applyState(ctx)
                }
            }
            return
        }
        if (!isActive(ctx)) prefs(ctx).edit { putInt(KEY_COMPLETED_FOCUS, 0) }
        grantNotificationPermission(ctx)
        enterPhase(ctx, Phase.FOCUS)
    }

    @Synchronized
    fun skipBreak(context: Context) {
        val ctx = context.applicationContext
        val phase = currentPhase(ctx)
        if (phase != Phase.SHORT_BREAK && phase != Phase.LONG_BREAK) return
        if (isProfileSessionActive(ctx)) {
            val remSession = sessionRemainingMillis(ctx)
            if (remSession <= 0L) {
                sync(ctx)
                return
            }
            val workMs = prefs(ctx).getInt(KEY_SESSION_WORK_MINUTES, 25) * 60_000L
            startProfilePhase(ctx, Phase.FOCUS, minOf(workMs, remSession).coerceAtLeast(1L))
            applyState(ctx)
            return
        }
        if (phase == Phase.LONG_BREAK) prefs(ctx).edit { putInt(KEY_COMPLETED_FOCUS, 0) }
        enterPhase(ctx, Phase.FOCUS)
    }

    /** With [releaseApps] the apps come back too, so callers gate that one behind the recovery code. */
    @Synchronized
    fun pause(context: Context, releaseApps: Boolean) {
        val ctx = context.applicationContext
        if (!isTicking(ctx)) return
        val allowRelease = if (isProfileSessionActive(ctx) &&
            prefs(ctx).getBoolean(KEY_SESSION_BLOCK_EARLY_CANCEL, true)
        ) {
            false
        } else {
            releaseApps
        }
        prefs(ctx).edit(commit = true) {
            putLong(KEY_PAUSED_REMAINING, remainingMillis(ctx).coerceAtLeast(0L))
            putBoolean(KEY_PAUSE_RELEASES, allowRelease)
        }
        sync(ctx)
    }

    @Synchronized
    fun resume(context: Context) {
        val ctx = context.applicationContext
        val p = prefs(ctx)
        if (!p.contains(KEY_PAUSED_REMAINING)) return
        if (isProfileSessionActive(ctx)) {
            val sessionRem = sessionRemainingMillis(ctx)
            if (sessionRem <= 0L) {
                sync(ctx)
                return
            }
            val pausedRem = p.getLong(KEY_PAUSED_REMAINING, 0L).coerceAtMost(sessionRem)
            val duration = p.getLong(KEY_PHASE_DURATION, 0L)
            val elapsedSoFar = (duration - pausedRem).coerceAtLeast(0L)
            p.edit(commit = true) {
                remove(KEY_PAUSED_REMAINING)
                remove(KEY_PAUSE_RELEASES)
                putLong(KEY_PHASE_START_RTC, nowWall() - elapsedSoFar)
                putLong(KEY_PHASE_START_ELAPSED, nowElapsed() - elapsedSoFar)
                putInt(KEY_PHASE_BOOT_COUNT, bootCount(ctx))
            }
            sync(ctx)
            return
        }
        val remaining = p.getLong(KEY_PAUSED_REMAINING, 0L)
        val elapsedSoFar = p.getLong(KEY_PHASE_DURATION, 0L) - remaining
        // Re-anchor the start so the phase ends `remaining` from now and the progress picks up where it was.
        p.edit(commit = true) {
            remove(KEY_PAUSED_REMAINING)
            remove(KEY_PAUSE_RELEASES)
            putLong(KEY_PHASE_START_RTC, nowWall() - elapsedSoFar)
            putLong(KEY_PHASE_START_ELAPSED, nowElapsed() - elapsedSoFar)
            putInt(KEY_PHASE_BOOT_COUNT, bootCount(ctx))
        }
        sync(ctx)
    }

    /**
     * Stops the current session if allowed. When an active profile session has `blockEarlyCancel = true`
     * and time remains, returns `false` without stopping.
     */
    @Synchronized
    fun tryStop(context: Context): Boolean {
        val ctx = context.applicationContext
        if (!canStopEarly(ctx)) return false
        if (isProfileSessionActive(ctx)) {
            val p = prefs(ctx)
            if (currentPhase(ctx) == Phase.FOCUS) {
                val profileId = getActiveProfileId(ctx)
                val phaseStartWall = p.getLong(KEY_PHASE_START_RTC, 0L)
                val endsAtWall = p.getLong(KEY_SESSION_ENDS_WALL, nowWall())
                val phaseDuration = p.getLong(KEY_PHASE_DURATION, 0L)
                val workMin = p.getInt(KEY_SESSION_WORK_MINUTES, 25)
                val endWall = if (isPaused(ctx)) {
                    val pausedRem = p.getLong(KEY_PAUSED_REMAINING, 0L)
                    val elapsed = (phaseDuration - pausedRem).coerceAtLeast(0L)
                    minOf(endsAtWall, phaseStartWall + elapsed)
                } else {
                    minOf(endsAtWall, nowWall())
                }
                if (profileId != null && phaseStartWall > 0L && endWall > phaseStartWall) {
                    val completed = if ((endWall - phaseStartWall) >= workMin * 60_000L) 1 else 0
                    logWorkBlockIfEligible(ctx, profileId, phaseStartWall, endWall, completed)
                }
            }
        }
        stopInternal(ctx)
        return true
    }

    /** Outside [Phase.WAITING] this loosens the session, so callers gate it behind the recovery code. */
    fun stop(context: Context) {
        tryStop(context)
    }

    /** Advances a phase that ran out (with the alert), then re-applies suspension, alarm and notification. */
    @Synchronized
    fun sync(context: Context) {
        val ctx = context.applicationContext
        if (isProfileSessionActive(ctx)) {
            syncProfileSession(ctx)
            return
        }

        var phase = currentPhase(ctx) ?: run {
            if (getActiveSuspension(ctx).isNotEmpty()) releaseSuspension(ctx)
            if (getActiveRestrictions(ctx).isNotEmpty()) releaseRestrictions(ctx)
            return
        }

        if (isTicking(ctx) && remainingMillis(ctx) <= 0L) {
            val finished = phase
            phase = nextPhase(ctx, finished)
            Timber.d("Focus mode: $finished ran out, moving to $phase")
            startPhase(ctx, phase)
            FocusNotifier.alertPhaseEnded(ctx)
        }

        applyState(ctx)
    }

    fun syncIfDue(context: Context) {
        if ((isTicking(context) && remainingMillis(context) <= 0L) ||
            (isProfileSessionActive(context) && sessionRemainingMillis(context) <= 0L)
        ) {
            sync(context)
        }
    }

    @Synchronized
    fun resetForTest(context: Context) {
        val ctx = context.applicationContext
        prefs(ctx).edit(commit = true) { clear() }
        cancelAlarm(ctx)
        DelayLockManager.timeSource = SystemTimeSource
    }

    private fun syncProfileSession(ctx: Context) {
        val p = prefs(ctx)
        // Re-anchor session monotonic boundary after reboot before evaluating phase progress.
        sessionRemainingMillis(ctx)

        var transitioned = false
        var steps = 0
        while (isTicking(ctx) && remainingMillis(ctx) <= 0L && steps++ < 500) {
            val phase = currentPhase(ctx) ?: break
            val profileId = getActiveProfileId(ctx) ?: break
            val phaseStartWall = p.getLong(KEY_PHASE_START_RTC, 0L)
            val phaseStartElapsed = p.getLong(KEY_PHASE_START_ELAPSED, 0L)
            val phaseDuration = p.getLong(KEY_PHASE_DURATION, 0L)
            val endsAtWall = p.getLong(KEY_SESSION_ENDS_WALL, 0L)
            val workMin = p.getInt(KEY_SESSION_WORK_MINUTES, 25)
            val breakMin = p.getInt(KEY_SESSION_BREAK_MINUTES, 5)

            if (phaseDuration <= 0L) break

            val phaseEndWall = minOf(phaseStartWall + phaseDuration, endsAtWall)
            val phaseSpan = (phaseEndWall - phaseStartWall).coerceAtLeast(0L)

            if (phase == Phase.FOCUS) {
                val isFull = phaseSpan >= workMin * 60_000L
                logWorkBlockIfEligible(ctx, profileId, phaseStartWall, phaseEndWall, if (isFull) 1 else 0)
                if (isFull) {
                    val nextCount = p.getInt(KEY_SESSION_COMPLETED_POMODOROS, 0) + 1
                    p.edit(commit = true) {
                        putInt(KEY_SESSION_COMPLETED_POMODOROS, nextCount)
                        putInt(KEY_COMPLETED_FOCUS, nextCount)
                    }
                }
            }

            if (phaseEndWall >= endsAtWall) {
                finishProfileSession(ctx, alert = true)
                return
            }

            val nextPhase = when (phase) {
                Phase.FOCUS -> if (breakMin > 0) Phase.SHORT_BREAK else Phase.FOCUS
                Phase.SHORT_BREAK, Phase.LONG_BREAK, Phase.WAITING -> Phase.FOCUS
            }
            val nextNominalMs = (if (nextPhase == Phase.FOCUS) workMin else breakMin) * 60_000L
            val nextDurationMs = minOf(nextNominalMs, endsAtWall - phaseEndWall).coerceAtLeast(1L)
            val nextStartElapsed = phaseStartElapsed + phaseSpan

            p.edit(commit = true) {
                remove(KEY_PAUSED_REMAINING)
                remove(KEY_PAUSE_RELEASES)
                putString(KEY_PHASE, nextPhase.name)
                putLong(KEY_PHASE_START_RTC, phaseEndWall)
                putLong(KEY_PHASE_START_ELAPSED, nextStartElapsed)
                putLong(KEY_PHASE_DURATION, nextDurationMs)
                putInt(KEY_PHASE_BOOT_COUNT, bootCount(ctx))
            }
            transitioned = true
        }

        if (sessionRemainingMillis(ctx) <= 0L) {
            if (currentPhase(ctx) == Phase.FOCUS) {
                val profileId = getActiveProfileId(ctx)
                val phaseStartWall = p.getLong(KEY_PHASE_START_RTC, 0L)
                val endsAtWall = p.getLong(KEY_SESSION_ENDS_WALL, nowWall())
                val phaseDuration = p.getLong(KEY_PHASE_DURATION, 0L)
                val endWall = if (isPaused(ctx)) {
                    val pausedRem = p.getLong(KEY_PAUSED_REMAINING, 0L)
                    val elapsed = (phaseDuration - pausedRem).coerceAtLeast(0L)
                    minOf(endsAtWall, phaseStartWall + elapsed)
                } else {
                    minOf(endsAtWall, nowWall())
                }
                if (profileId != null && phaseStartWall > 0L && endWall > phaseStartWall) {
                    val workMin = p.getInt(KEY_SESSION_WORK_MINUTES, 25)
                    val completed = if ((endWall - phaseStartWall) >= workMin * 60_000L) 1 else 0
                    logWorkBlockIfEligible(ctx, profileId, phaseStartWall, endWall, completed)
                }
            }
            finishProfileSession(ctx, alert = true)
            return
        }

        if (transitioned) {
            FocusNotifier.alertPhaseEnded(ctx)
        }
        applyState(ctx)
    }

    private fun logWorkBlockIfEligible(
        ctx: Context,
        profileId: String,
        startWall: Long,
        endWall: Long,
        completedPomodoros: Int
    ) {
        val p = prefs(ctx)
        val lastLoggedStart = p.getLong(KEY_SESSION_LAST_LOGGED_PHASE_START, -1L)
        if (lastLoggedStart == startWall) return
        val logged = FocusSessionLogger.recordWorkBlock(
            context = ctx,
            profileId = profileId,
            startEpochMs = startWall,
            endEpochMs = endWall,
            completedPomodoros = completedPomodoros
        )
        if (logged != null) {
            p.edit(commit = true) {
                putLong(KEY_SESSION_LAST_LOGGED_PHASE_START, startWall)
            }
        }
    }

    private fun startProfilePhase(ctx: Context, phase: Phase, durationMs: Long) {
        prefs(ctx).edit(commit = true) {
            remove(KEY_PAUSED_REMAINING)
            remove(KEY_PAUSE_RELEASES)
            putString(KEY_PHASE, phase.name)
            putLong(KEY_PHASE_START_RTC, nowWall())
            putLong(KEY_PHASE_START_ELAPSED, nowElapsed())
            putLong(KEY_PHASE_DURATION, durationMs.coerceAtLeast(1L))
            putInt(KEY_PHASE_BOOT_COUNT, bootCount(ctx))
        }
    }

    private fun finishProfileSession(ctx: Context, alert: Boolean) {
        stopInternal(ctx)
        if (alert) {
            FocusNotifier.alertPhaseEnded(ctx)
        }
    }

    private fun stopInternal(ctx: Context) {
        prefs(ctx).edit(commit = true) {
            remove(KEY_PHASE)
            remove(KEY_PHASE_START_RTC)
            remove(KEY_PHASE_START_ELAPSED)
            remove(KEY_PHASE_DURATION)
            remove(KEY_PHASE_BOOT_COUNT)
            remove(KEY_PAUSED_REMAINING)
            remove(KEY_PAUSE_RELEASES)
            remove(KEY_COMPLETED_FOCUS)
            remove(KEY_ACTIVE_PROFILE_ID)
            remove(KEY_ACTIVE_PROFILE_NAME)
            remove(KEY_ACTIVE_PROFILE_COLOR)
            remove(KEY_ACTIVE_PROFILE_ICON)
            remove(KEY_SESSION_STARTED_WALL)
            remove(KEY_SESSION_ENDS_WALL)
            remove(KEY_SESSION_STARTED_ELAPSED)
            remove(KEY_SESSION_ENDS_ELAPSED)
            remove(KEY_SESSION_BOOT_COUNT)
            remove(KEY_SESSION_WORK_MINUTES)
            remove(KEY_SESSION_BREAK_MINUTES)
            remove(KEY_SESSION_BLOCK_EARLY_CANCEL)
            remove(KEY_SESSION_WHITELIST)
            remove(KEY_SESSION_BREAK_WHITELIST)
            remove(KEY_SESSION_COMPLETED_POMODOROS)
            remove(KEY_SESSION_LAST_LOGGED_PHASE_START)
        }
        releaseSuspension(ctx)
        releaseRestrictions(ctx)
        cancelAlarm(ctx)
        FocusNotifier.cancel(ctx)
        FocusModeTileService.requestUpdate(ctx)
    }

    private fun enterPhase(context: Context, phase: Phase) {
        val ctx = context.applicationContext
        startPhase(ctx, phase)
        applyState(ctx)
    }

    private fun applyState(context: Context) {
        applySuspension(context, enforce = isEnforcing(context))
        applyRestrictions(context, enforce = isEnforcing(context))
        scheduleAlarm(context)
        FocusNotifier.showStatus(context)
        FocusModeTileService.requestUpdate(context)
    }

    private fun nextPhase(context: Context, finished: Phase): Phase {
        val completed = prefs(context).getInt(KEY_COMPLETED_FOCUS, 0)
        val (next, newCompleted) = FocusCycle.next(
            finished = finished,
            completedFocus = completed,
            cyclesBeforeLongBreak = getCyclesBeforeLongBreak(context),
            autoStartFocus = isAutoStartFocus(context)
        )
        prefs(context).edit { putInt(KEY_COMPLETED_FOCUS, newCompleted) }
        return next
    }

    private fun startPhase(context: Context, phase: Phase) {
        val minutes = when (phase) {
            Phase.FOCUS -> getFocusMinutes(context)
            Phase.SHORT_BREAK -> getShortBreakMinutes(context)
            Phase.LONG_BREAK -> getLongBreakMinutes(context)
            Phase.WAITING -> 0
        }
        prefs(context).edit {
            remove(KEY_PAUSED_REMAINING)
            remove(KEY_PAUSE_RELEASES)
            putString(KEY_PHASE, phase.name)
            putLong(KEY_PHASE_START_RTC, nowWall())
            putLong(KEY_PHASE_START_ELAPSED, nowElapsed())
            putLong(KEY_PHASE_DURATION, minutes * 60_000L)
            putInt(KEY_PHASE_BOOT_COUNT, bootCount(context))
        }
    }

    // After a reboot only the wall clock is left; re-anchoring on the new boot hands back to elapsed realtime.
    private fun remainingMillis(context: Context): Long {
        val p = prefs(context)
        val duration = p.getLong(KEY_PHASE_DURATION, 0L)
        val startElapsed = p.getLong(KEY_PHASE_START_ELAPSED, 0L)
        val currentElapsed = nowElapsed()
        val currentBoot = bootCount(context)

        if (p.getInt(KEY_PHASE_BOOT_COUNT, -1) == currentBoot && currentElapsed >= startElapsed) {
            return startElapsed + duration - currentElapsed
        }

        val remaining = p.getLong(KEY_PHASE_START_RTC, 0L) + duration - nowWall()
        p.edit(commit = true) {
            putLong(KEY_PHASE_START_ELAPSED, currentElapsed + remaining - duration)
            putInt(KEY_PHASE_BOOT_COUNT, currentBoot)
        }
        return remaining
    }

    private fun sessionRemainingMillis(context: Context): Long {
        val p = prefs(context)
        val endsElapsed = p.getLong(KEY_SESSION_ENDS_ELAPSED, 0L)
        val startedElapsed = p.getLong(KEY_SESSION_STARTED_ELAPSED, 0L)
        val currentElapsed = nowElapsed()
        val currentBoot = bootCount(context)

        if (p.getInt(KEY_SESSION_BOOT_COUNT, -1) == currentBoot && currentElapsed >= startedElapsed) {
            return endsElapsed - currentElapsed
        }

        val endsWall = p.getLong(KEY_SESSION_ENDS_WALL, 0L)
        val startedWall = p.getLong(KEY_SESSION_STARTED_WALL, 0L)
        val wall = nowWall()
        val remaining = endsWall - wall
        p.edit(commit = true) {
            putLong(KEY_SESSION_ENDS_ELAPSED, currentElapsed + remaining)
            putLong(KEY_SESSION_STARTED_ELAPSED, currentElapsed - (wall - startedWall).coerceAtLeast(0L))
            putInt(KEY_SESSION_BOOT_COUNT, currentBoot)
        }
        return remaining
    }

    // An app already suspended by something untracked (e.g. the user) is left unclaimed, so ending focus won't release it.
    private fun applySuspension(context: Context, enforce: Boolean) {
        if (!enforce) {
            releaseSuspension(context)
            return
        }

        val app = context.applicationContext
        val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
        val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
        if (!dpm.isAdminActive(admin)) return

        val targets = if (isProfileSessionActive(app)) {
            val phase = currentPhase(app)
            val whitelist = prefs(app).getStringSet(KEY_SESSION_WHITELIST, emptySet()).orEmpty()
            val breakWhitelist = prefs(app).getStringSet(KEY_SESSION_BREAK_WHITELIST, emptySet()).orEmpty()
            val allowed = if (phase == Phase.SHORT_BREAK || phase == Phase.LONG_BREAK) {
                whitelist + breakWhitelist
            } else {
                whitelist
            }
            FocusProfileRepository.computePackagesToSuspend(app, allowed)
        } else {
            getAllTargetApps(app)
        }

        val claimed = getActiveSuspension(app)
        val dropped = claimed - targets
        if (dropped.isNotEmpty()) release(app, dropped)

        val toClaim = targets.filter { pkg ->
            val alreadySuspended = runCatching { dpm.isPackageSuspended(admin, pkg) }.getOrDefault(false)
            pkg in claimed || !alreadySuspended || isTrackedElsewhere(app, pkg)
        }
        val failed = if (toClaim.isEmpty()) emptyArray()
        else dpm.setPackagesSuspended(admin, toClaim.toTypedArray(), true)

        val nowClaimed = toClaim.toSet() - failed.toSet()
        if (nowClaimed.isNotEmpty()) {
            AppRepository.invalidateCache()
        }
        (nowClaimed - claimed).forEach { pkg ->
            SuspensionLogRepository.log(app, pkg, SuspensionReason.FOCUS_MODE)
        }
        prefs(app).edit(commit = true) { putStringSet(KEY_ACTIVE_SUSPENSION, nowClaimed) }
        if (failed.isNotEmpty()) Timber.w("Focus mode: could not suspend ${failed.joinToString()}")
    }

    private fun releaseSuspension(context: Context) {
        val claimed = getActiveSuspension(context)
        prefs(context).edit(commit = true) { remove(KEY_ACTIVE_SUSPENSION) }
        if (claimed.isNotEmpty()) release(context, claimed)
    }

    private fun applyRestrictions(context: Context, enforce: Boolean) {
        if (!enforce) {
            releaseRestrictions(context)
            return
        }

        val app = context.applicationContext
        val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
        val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
        if (!dpm.isDeviceOwnerApp(admin.packageName)) return

        val configured = getFocusRestrictions(app)
        val claimed = getActiveRestrictions(app)

        // Clear restrictions that were deselected while the session was running
        val dropped = claimed - configured
        if (dropped.isNotEmpty()) {
            dropped.forEach { key ->
                runCatching { dpm.clearUserRestriction(admin, key) }
            }
        }

        val currentDpmRestrictions = dpm.getUserRestrictions(admin)
        val newlyClaimed = mutableSetOf<String>()

        configured.forEach { key ->
            if (key in claimed) {
                // Already managed by our active session
            } else if (!currentDpmRestrictions.containsKey(key)) {
                // Not previously set in system -> apply and claim it so we can revert it later
                try {
                    dpm.addUserRestriction(admin, key)
                    newlyClaimed.add(key)
                } catch (e: Exception) {
                    Timber.w(e, "Focus mode: could not add user restriction $key")
                }
            }
        }

        val nowClaimed = (claimed - dropped) + newlyClaimed
        prefs(app).edit { putStringSet(KEY_ACTIVE_RESTRICTIONS, nowClaimed) }
    }

    private fun releaseRestrictions(context: Context) {
        val claimed = getActiveRestrictions(context)
        prefs(context).edit { remove(KEY_ACTIVE_RESTRICTIONS) }
        if (claimed.isEmpty()) return

        val app = context.applicationContext
        val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
        val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
        if (!dpm.isDeviceOwnerApp(admin.packageName)) return

        claimed.forEach { key ->
            runCatching { dpm.clearUserRestriction(admin, key) }
                .onFailure { Timber.w(it, "Focus mode: could not clear user restriction $key") }
        }
    }

    // Leaves out what an impulse block, limit/window, quarantine, or manual suspension still holds.
    private fun release(context: Context, packages: Set<String>) {
        val app = context.applicationContext
        val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
        val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
        if (!dpm.isAdminActive(admin)) return
        val releasable = packages.filterNot { isTrackedElsewhere(app, it) }
        if (releasable.isNotEmpty()) {
            dpm.setPackagesSuspended(admin, releasable.toTypedArray(), false)
            AppRepository.invalidateCache()
        }
    }

    private fun isTrackedElsewhere(context: Context, pkg: String) =
        pkg in SecurityManager.getActiveImpulseSuspension(context) ||
            runCatching { AppRepository.isManuallySuspended(pkg) }.getOrDefault(false) ||
            AutoQuarantineManager.isQuarantined(context, pkg) ||
            AutoQuarantineManager.isOemStoreSuspended(context, pkg) ||
            UsageLimitEngine.isLimitOrWindowSuspended(context, pkg) ||
            NotificationListenerWatchdog.isPenaltySuspended(context, pkg) ||
            BrowserRestrictionsManager.isSuspendedByPolicy(context, pkg)

    private fun phaseAlarmIntent(context: Context) = PendingIntent.getBroadcast(
        context.applicationContext,
        ALARM_REQUEST_CODE_PHASE,
        Intent(context.applicationContext, FocusReceiver::class.java).setAction(FocusReceiver.ACTION_PHASE_END),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun sessionEndAlarmIntent(context: Context) = PendingIntent.getBroadcast(
        context.applicationContext,
        ALARM_REQUEST_CODE_SESSION_END,
        Intent(context.applicationContext, FocusReceiver::class.java).setAction(FocusReceiver.ACTION_SESSION_END),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun scheduleAlarm(context: Context) {
        val app = context.applicationContext
        val wall = nowWall()
        if (isTicking(app)) {
            val triggerWall = wall + remainingMillis(app).coerceAtLeast(500L)
            ExactAlarmScheduler.schedule(
                context = app,
                requestCode = ALARM_REQUEST_CODE_PHASE,
                triggerWallMs = triggerWall,
                operation = phaseAlarmIntent(app),
                showScreen = "focus_mode",
                minTriggerWallMs = wall + 500L
            )
        } else {
            ExactAlarmScheduler.cancel(app, phaseAlarmIntent(app))
        }

        if (isProfileSessionActive(app)) {
            val endsWall = prefs(app).getLong(KEY_SESSION_ENDS_WALL, wall)
            ExactAlarmScheduler.schedule(
                context = app,
                requestCode = ALARM_REQUEST_CODE_SESSION_END,
                triggerWallMs = endsWall,
                operation = sessionEndAlarmIntent(app),
                showScreen = "focus_mode",
                minTriggerWallMs = wall + 500L
            )
        } else {
            ExactAlarmScheduler.cancel(app, sessionEndAlarmIntent(app))
        }
    }

    private fun cancelAlarm(context: Context) {
        val app = context.applicationContext
        ExactAlarmScheduler.cancel(app, phaseAlarmIntent(app))
        ExactAlarmScheduler.cancel(app, sessionEndAlarmIntent(app))
    }

    // Resetting to the default policy after granting keeps the permission granted but still revocable.
    private fun grantNotificationPermission(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val app = context.applicationContext
        val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return
        val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
        if (!dpm.isDeviceOwnerApp(app.packageName)) return
        runCatching {
            if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                return
            }
            listOf(
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
                DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
            ).forEach { state ->
                dpm.setPermissionGrantState(
                    admin, app.packageName, Manifest.permission.POST_NOTIFICATIONS, state
                )
            }
        }.onFailure { Timber.w(it, "Focus mode: could not grant notification permission") }
    }
}

object FocusCycle {
    fun next(
        finished: FocusMode.Phase,
        completedFocus: Int,
        cyclesBeforeLongBreak: Int,
        autoStartFocus: Boolean
    ): Pair<FocusMode.Phase, Int> = when (finished) {
        FocusMode.Phase.FOCUS -> {
            val completed = completedFocus + 1
            if (completed >= cyclesBeforeLongBreak) FocusMode.Phase.LONG_BREAK to completed
            else FocusMode.Phase.SHORT_BREAK to completed
        }
        FocusMode.Phase.SHORT_BREAK ->
            (if (autoStartFocus) FocusMode.Phase.FOCUS else FocusMode.Phase.WAITING) to completedFocus
        FocusMode.Phase.LONG_BREAK ->
            (if (autoStartFocus) FocusMode.Phase.FOCUS else FocusMode.Phase.WAITING) to 0
        FocusMode.Phase.WAITING -> FocusMode.Phase.WAITING to completedFocus
    }
}
