package io.github.warleysr.dechainer

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_ACTIVITY_NEW_TASK
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.LocalTime
import java.util.concurrent.TimeUnit
import androidx.core.content.edit
import io.github.warleysr.dechainer.activities.AccessibilityRequestActivity
import io.github.warleysr.dechainer.activities.BlockedActivityActivity
import io.github.warleysr.dechainer.activities.OutsideTimeWindowActivity
import io.github.warleysr.dechainer.activities.ReopeningLimitActivity
import io.github.warleysr.dechainer.activities.TimeUpActivity
import io.github.warleysr.dechainer.data.AccessibilityBootProtection
import io.github.warleysr.dechainer.data.ActivitySpamBreaker
import io.github.warleysr.dechainer.data.AppBackgroundMediaSettings
import io.github.warleysr.dechainer.data.AppGroupRepository
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.data.AppTimeLimits
import io.github.warleysr.dechainer.data.AppTimeWindows
import io.github.warleysr.dechainer.data.AutoQuarantineManager
import io.github.warleysr.dechainer.data.BrowserRestrictionsManager
import io.github.warleysr.dechainer.data.MonotonicClockEngine
import io.github.warleysr.dechainer.data.CrashLogRepository
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.ProtectedPackages
import io.github.warleysr.dechainer.data.SuspensionCoordinator
import io.github.warleysr.dechainer.data.SuspensionLogRepository
import io.github.warleysr.dechainer.data.TimeWindowEnforcer
import io.github.warleysr.dechainer.data.WatchdogManager
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.data.ScreenBlockerRepository
import io.github.warleysr.dechainer.data.SmartPrivateDnsEngine
import io.github.warleysr.dechainer.data.UsageWarningSettings
import io.github.warleysr.dechainer.models.AppGroup
import io.github.warleysr.dechainer.models.ScreenBlockMode
import io.github.warleysr.dechainer.models.ScreenBlockRule
import io.github.warleysr.dechainer.models.TimeWindow
import io.github.warleysr.dechainer.models.UsageAlertStage
import io.github.warleysr.dechainer.notifications.AccessibilityKeepAliveService
import io.github.warleysr.dechainer.notifications.BackgroundMediaDeadlineReceiver
import io.github.warleysr.dechainer.notifications.BackgroundMediaMonitor
import io.github.warleysr.dechainer.notifications.MediaSessionMonitorService
import io.github.warleysr.dechainer.notifications.UsageWarningNotifier
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.utils.HomeScreenDetector
import io.github.warleysr.dechainer.utils.ActiveUsageTracker
import io.github.warleysr.dechainer.utils.ScreenRuleMatcher
import io.github.warleysr.dechainer.utils.WindowHierarchyTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.math.max
import java.lang.ref.WeakReference
import java.time.Duration
import java.time.LocalDateTime

@SuppressLint("AccessibilityPolicy")
class DechainerAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentPackage: String? = null
    private var lastObservedWindowPackage: String? = null
    private val lastClosedTimes = HashMap<String, Long>();

    private var backgroundMediaMonitor: BackgroundMediaMonitor? = null
    private var rawPlayingMediaPackages: Set<String> = emptySet()

    // Apps with a reopen interval that lost the screen, keyed to when. Leaving only counts as closing once
    // the home screen shows; coming back first (a popup, recents, an app opened from a notification) cancels it.
    private val pendingLeaves = HashMap<String, Long>()
    private val homeScreenDetector by lazy { HomeScreenDetector(this) }

    private lateinit var limitPrefs: SharedPreferences
    private lateinit var weeklyLimitPrefs: SharedPreferences
    private lateinit var usagePrefs: SharedPreferences
    private lateinit var reopenPrefs: SharedPreferences
    private lateinit var timeWindowPrefs: SharedPreferences
    private lateinit var weeklyTimeWindowPrefs: SharedPreferences
    private lateinit var groupsPrefs: SharedPreferences
    private lateinit var groupUsagePrefs: SharedPreferences
    private lateinit var backgroundMediaPrefs: SharedPreferences
    private lateinit var activityBlockerPrefs: SharedPreferences
    private lateinit var securityPrefs: SharedPreferences
    private lateinit var usageWarningPrefs: SharedPreferences

    private var compiledScreenRules: List<ScreenBlockRule> = emptyList()

    private val windowHierarchyTracker = WindowHierarchyTracker()
    private val activityClassCache = HashMap<String, Boolean>()
    private var lastBlockedActivityElapsedMs = 0L
    private var lastBlockedActivityPackage: String? = null
    private var lastExtensionPopupBackElapsedMs = 0L
    private var unboundHandled = false

    private var usageWarningEnabled: Boolean = UsageWarningSettings.DEFAULT_ENABLED
    private var usageWarningStages: List<UsageAlertStage> = emptyList()

    private var currentWarnKey: String? = null
    private var currentWarnIsGroup: Boolean = false

    private var activeStageId: String? = null

    // Pending "lift the suspension" callback for the impulse block, which suspends its whole app list as one unit.
    private var impulseReleaseRunnable: Runnable? = null

    private val midnightResetRunnable = Runnable { handleTimeOrTimezoneChanged() }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_PACKAGE_ADDED) return
            val packageName = intent.data?.encodedSchemeSpecificPart ?: return

            // ACTION_PACKAGE_ADDED is intentionally registered dynamically only (Android blocks
            // static implicit receivers for it). App updates must pass through untouched.
            val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            if (!replacing && packageName != this@DechainerAccessibilityService.packageName) {
                if (AutoQuarantineManager.onPackageAdded(applicationContext, packageName, replacing = false)) {
                    return
                }
            }

            if (AppRepository.isManuallyUnsuspended(packageName)) {
                Timber.d("Package $packageName is manually unsuspended by user, skipping automatic suspension")
                return
            }

            val manager = BrowserRestrictionsManager(applicationContext)
            if (manager.isBrowser(packageName)) {
                if (manager.supportsRestrictions(packageName)) {
                    manager.applyRestrictions()
                } else {
                    suspendPackage(packageName, reason = SuspensionReason.UNSUPPORTED_BROWSER)
                }
                return
            }

        }
    }

    private var lastForegroundPackage: String? = null

    private val unlockRetryRunnable = Runnable { if (currentPackage == null) trackAppAlreadyInFront() }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    MonotonicClockEngine.checkpointAll(applicationContext, commit = true)
                    LockPolicyEngine.checkpointAll(applicationContext)
                    handler.removeCallbacks(unlockRetryRunnable)
                    lastForegroundPackage = currentPackage
                    stopTrackingAndSave(screenOff = true)
                    currentPackage = null
                    windowHierarchyTracker.reset()
                    evaluateBackgroundMedia()
                }

                Intent.ACTION_SCREEN_ON -> {
                    lastForegroundPackage?.let {
                        checkDateReset()
                        val now = SystemClock.elapsedRealtime()
                        synchronized(usageLock) {
                            currentPackage = it
                            val delta = usageTracker.setForeground(it, now) { pkg ->
                                AppGroupRepository.getGroupForPackage(pkg)?.id
                            }
                            persistUsageDelta(delta)
                        }
                        startTracking(it)
                        evaluateBackgroundMedia()
                    }
                }

                // A service that connected under the lock screen found no app to track; try again now.
                Intent.ACTION_USER_PRESENT -> {
                    if (currentPackage == null) {
                        handler.removeCallbacks(unlockRetryRunnable)
                        trackAppAlreadyInFront()
                        // The app's window may not be listed until the lock screen has gone: try once more.
                        handler.postDelayed(unlockRetryRunnable, UNLOCK_RETRY_MS)
                    }
                }

                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED -> handleTimeOrTimezoneChanged()
            }
        }
    }

    private fun handleTimeOrTimezoneChanged() {
        checkDateReset()
        scheduleMidnightResetCheck()
        TimeWindowEnforcer.reconcile(applicationContext)
        TimeWindowEnforcer.scheduleNextBoundary(applicationContext)
        currentPackage?.let { pkg ->
            handler.removeCallbacks(blockRunnable)
            handler.removeCallbacks(windowEndRunnable)
            startTracking(pkg)
        }
        evaluateBackgroundMedia()
    }

    private fun scheduleMidnightResetCheck() {
        handler.removeCallbacks(midnightResetRunnable)
        val now = LocalDateTime.now()
        val nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay()
        val delayMs = Duration.between(now, nextMidnight).toMillis().coerceAtLeast(1000L)
        handler.postDelayed(midnightResetRunnable, delayMs)
        TimeWindowEnforcer.scheduleMidnightRollover(applicationContext)
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        when (prefs) {
            limitPrefs, weeklyLimitPrefs -> {
                if (key == currentPackage) {
                    handler.removeCallbacks(blockRunnable)
                    currentPackage?.let { startTracking(it) }
                }
                applyPlayingMediaPackages(rawPlayingMediaPackages)
                persistControlledPackages()
            }

            reopenPrefs -> {
                persistControlledPackages()
            }

            timeWindowPrefs, weeklyTimeWindowPrefs -> {
                if (key == currentPackage) {
                    handler.removeCallbacks(blockRunnable)
                    handler.removeCallbacks(windowEndRunnable)
                    currentPackage?.let { startTracking(it) }
                }
                TimeWindowEnforcer.reconcile(applicationContext)
                TimeWindowEnforcer.scheduleNextBoundary(applicationContext)
                applyPlayingMediaPackages(rawPlayingMediaPackages)
                persistControlledPackages()
            }

            groupsPrefs -> {
                handler.removeCallbacks(blockRunnable)
                handler.removeCallbacks(windowEndRunnable)
                currentPackage?.let { startTracking(it) }
                TimeWindowEnforcer.reconcile(applicationContext)
                TimeWindowEnforcer.scheduleNextBoundary(applicationContext)
                syncBackgroundMediaMonitor()
                persistControlledPackages()
            }

            backgroundMediaPrefs -> {
                syncBackgroundMediaMonitor()
                persistControlledPackages()
            }

            activityBlockerPrefs -> {
                if (key == ScreenBlockerRepository.KEY_RULES) {
                    updateScreenBlockRules()
                    persistControlledPackages()
                }
            }

            usageWarningPrefs -> {
                updateUsageWarningSettings()
                if (!usageWarningEnabled) {
                    cancelActiveUsageWarning()
                }
                currentPackage?.let { startTracking(it) }
            }

            securityPrefs -> {
                // Written by SecurityManager both when the panic button starts a block and when
                // the block is found to have run out.
                if (key == "impulse_block_active") syncImpulseSuspension()
            }
        }
    }

    private fun updateUsageWarningSettings() {
        usageWarningEnabled = usageWarningPrefs.getBoolean(
            UsageWarningSettings.KEY_ENABLED, UsageWarningSettings.DEFAULT_ENABLED
        )
        usageWarningStages = UsageWarningSettings.loadOrSeedStages(usageWarningPrefs)
            .sortedByDescending { it.minutesBefore }
    }

    private fun cancelActiveUsageWarning() {
        val key = currentWarnKey ?: return
        val stageId = activeStageId ?: return
        UsageWarningNotifier.cancel(applicationContext, key, stageId)
    }

    private fun updateScreenBlockRules() {
        compiledScreenRules = ScreenBlockerRepository.getRules(applicationContext, forceRefresh = true)
    }

    private val blockRunnable = Runnable {
        executeBlocking()
    }

    private val windowEndRunnable = Runnable {
        executeBlocking(outsideWindow = true)
    }

    private val warnTickRunnable = Runnable {
        tickUsageWarning()
    }

    companion object {

        var isRunning by mutableStateOf(false)
            private set

        var disablingService = false
            private set

        private val usageLock = Any()

        private val usageTracker = ActiveUsageTracker()

        private const val BG_MEDIA_DEADLINE_REQUEST_CODE = 0x0B6AED

        fun onBackgroundMediaDeadline() {
            instance?.get()?.let { service ->
                service.handler.post { service.evaluateBackgroundMedia() }
            }
        }

        fun onTimeOrTimezoneChanged() {
            instance?.get()?.let { service ->
                service.handler.post { service.handleTimeOrTimezoneChanged() }
            }
        }

        fun onTimeWindowBoundary() {
            instance?.get()?.let { service ->
                service.handler.post {
                    service.evaluateBackgroundMedia()
                    service.currentPackage?.let { pkg ->
                        service.handler.removeCallbacks(service.blockRunnable)
                        service.handler.removeCallbacks(service.windowEndRunnable)
                        service.startTracking(pkg)
                    }
                }
            }
        }

        fun onMidnightRollover(context: Context) {
            val app = context.applicationContext
            val service = instance?.get()
            if (service != null) {
                service.handler.post {
                    service.handleTimeOrTimezoneChanged()
                    TimeWindowEnforcer.reconcile(app)
                    TimeWindowEnforcer.scheduleNextBoundary(app)
                }
            } else {
                if (MonotonicClockEngine.shouldResetDaily(app)) {
                    app.getSharedPreferences("internal_usage_stats", Context.MODE_PRIVATE)
                        .edit().clear().apply()
                    app.getSharedPreferences("group_usage_stats", Context.MODE_PRIVATE)
                        .edit().clear().apply()
                    UsageWarningNotifier.resetAll(app)
                    SuspensionCoordinator.releaseDailyHolds(app)
                }
                TimeWindowEnforcer.reconcile(app)
                TimeWindowEnforcer.scheduleNextBoundary(app)
            }
            TimeWindowEnforcer.scheduleMidnightRollover(app)
        }

        fun syncBackgroundMedia() {
            instance?.get()?.let { service ->
                service.handler.post {
                    service.syncBackgroundMediaMonitor()
                    service.evaluateBackgroundMedia()
                }
            }
        }

        fun getAppUsageMillis(context: Context, packageName: String): Long = synchronized(usageLock) {
            val saved = context.getSharedPreferences("internal_usage_stats", MODE_PRIVATE)
                .getLong(packageName, 0L)
            saved + usageTracker.liveMillisForApp(packageName, SystemClock.elapsedRealtime())
        }

        fun getGroupUsageMillis(context: Context, groupId: String, packageNames: Set<String>): Long =
            synchronized(usageLock) {
                val saved = context.getSharedPreferences("group_usage_stats", MODE_PRIVATE)
                    .getLong(groupId, 0L)
                saved + usageTracker.liveMillisForGroup(packageNames, SystemClock.elapsedRealtime())
            }

        /** Persists any live foreground/background-media usage before limit edits or alarms. */
        fun flushLiveUsage(context: Context) {
            val app = context.applicationContext
            val delta = synchronized(usageLock) {
                usageTracker.flush(SystemClock.elapsedRealtime()) { pkg ->
                    AppGroupRepository.getGroupForPackage(pkg)?.id
                }
            }
            if (delta.isEmpty) return
            val usagePrefs = app.getSharedPreferences("internal_usage_stats", MODE_PRIVATE)
            val groupUsagePrefs = app.getSharedPreferences("group_usage_stats", MODE_PRIVATE)
            val daily = app.getSharedPreferences(AppTimeLimits.PREFS_NAME, MODE_PRIVATE)
            val weekly = app.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, MODE_PRIVATE)
            delta.activePackages.forEach { pkg ->
                val appLimit = AppTimeLimits.read(daily, weekly, pkg).todayMinutes()
                val group = AppGroupRepository.getGroupForPackage(pkg)
                val hasGroupLimit = group != null && group.timeLimit.todayMinutes() > 0
                if (appLimit > 0 || hasGroupLimit) {
                    usagePrefs.edit {
                        putLong(pkg, usagePrefs.getLong(pkg, 0L) + delta.elapsedMs)
                    }
                }
            }
            delta.activeGroupIds.forEach { groupId ->
                val group = AppGroupRepository.getGroups().firstOrNull { it.id == groupId }
                if (group != null && group.timeLimit.todayMinutes() > 0) {
                    groupUsagePrefs.edit {
                        putLong(groupId, groupUsagePrefs.getLong(groupId, 0L) + delta.elapsedMs)
                    }
                }
            }
        }

        fun prepareServiceDisable() { disablingService = true }

        /** Undoes [prepareServiceDisable] when the disable didn't happen, so a later one is punished again. */
        fun cancelServiceDisable() { disablingService = false }

        fun isServiceEnabled(context: Context): Boolean {
            val service = ComponentName(context, DechainerAccessibilityService::class.java)
            return android.provider.Settings.Secure.getString(
                context.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val UNKNOWN_WINDOW_TYPE = -1

        private const val UNLOCK_RETRY_MS = 1000L

        /**
         * Whether a window-state change means the user switched apps. These don't, because counting them
         * would move [currentPackage] away from the app actually in use (pausing its visual scans and
         * giving its usage time and colour filters to another app):
         * - a keyboard showed up: an input-method window, or an unlisted window from an enabled keyboard
         *   ([isInputMethodPackage]);
         * - a window appeared on a private virtual display, e.g. a hidden 1x1 one ([onPrivateDisplay]);
         *   public displays (desktop mode, external or cover screens) still count;
         * - another app's overlay, such as a chat head, changed. Overlays report one of
         *   [NON_APP_WINDOW_TYPES]; they count only once [windowFocused], when the user is actually using
         *   them (e.g. a floating browser).
         * Any other type counts, including one Android reports as unknown (-1, as some split-screen halves
         * are), and so does null, a window that isn't listed yet, so a real switch is never missed.
         */
        internal fun isAppSwitchWindow(
            onPrivateDisplay: Boolean,
            windowType: Int?,
            windowFocused: Boolean,
            isInputMethodPackage: Boolean
        ): Boolean {
            if (onPrivateDisplay || windowType == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return false
            // Only unlisted ones: a keyboard app's listed windows (e.g. its settings) still count.
            if (isInputMethodPackage && windowType == null) return false
            return windowFocused || windowType !in NON_APP_WINDOW_TYPES
        }

        /** Window types that are never an app's own screen: other apps' overlays and system decorations. */
        private val NON_APP_WINDOW_TYPES = setOf(
            AccessibilityWindowInfo.TYPE_SYSTEM,
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
        )

        /**
         * Whether [displayId] is a private display, given its [Display.getFlags] ([flags] is only asked
         * for other displays). The main display and events without a display are public. Android hides
         * other apps' private displays from this app, so a display it won't describe (null) is private.
         */
        internal fun isPrivateDisplay(displayId: Int, flags: () -> Int?): Boolean {
            if (displayId == Display.DEFAULT_DISPLAY || displayId == Display.INVALID_DISPLAY) return false
            val displayFlags = flags() ?: return true
            return displayFlags and Display.FLAG_PRIVATE != 0
        }

        @Volatile
        private var instance: WeakReference<DechainerAccessibilityService>? = null

        fun hasSecureSettingsPermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

        /** Packages with an app window on the default display; empty while the service isn't running. */
        fun visibleAppPackages(): Set<String> = runCatching {
            instance?.get()?.windows.orEmpty()
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.displayId == Display.DEFAULT_DISPLAY }
                .mapNotNullTo(mutableSetOf()) { it.root?.packageName?.toString() }
        }.getOrDefault(emptySet())

        private fun enabledServices(context: Context): List<String> =
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty().split(':').filter { it.isNotBlank() }

        /** Whether this service is in the system's enabled list (it may not be bound yet). */
        fun isEnabledInSettings(context: Context): Boolean {
            val self = ComponentName(context, DechainerAccessibilityService::class.java)
            return enabledServices(context).any { ComponentName.unflattenFromString(it) == self }
        }

        /**
         * Adds or removes this service in the enabled list, keeping every other service. Needs
         * WRITE_SECURE_SETTINGS; returns false without it.
         */
        fun setEnabledInSettings(context: Context, enabled: Boolean): Boolean {
            val self = ComponentName(context, DechainerAccessibilityService::class.java)
            val others = enabledServices(context).filter { ComponentName.unflattenFromString(it) != self }
            val services = if (enabled) others + self.flattenToString() else others
            return try {
                val resolver = context.contentResolver
                Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, services.joinToString(":"))
                if (enabled) {
                    Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                } else if (services.isEmpty()) {
                    Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
                }
                true
            } catch (e: SecurityException) {
                Timber.w(e, "WRITE_SECURE_SETTINGS missing; can't change the accessibility service")
                false
            }
        }

        private const val KEY_CONTROLLED_PACKAGES = "accessibility_controlled_packages"

        /**
         * What happens when the service goes away without [prepareServiceDisable]: the controlled apps (as
         * of the last unbind) are suspended and the user is asked to turn the service back on.
         * [onServiceConnected] undoes it. Also applied when a trusted-apps pause can't turn the
         * service back on.
         */
        fun applyDisablePenalty(context: Context) {
            val app = context.applicationContext
            val securityPrefs = app.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            val packages = securityPrefs.getStringSet(KEY_CONTROLLED_PACKAGES, emptySet()).orEmpty()
                .ifEmpty { AccessibilityBootProtection.getControlledPackages(app) }
            suspendPackages(app, packages.toTypedArray(), reason = SuspensionReason.ACCESSIBILITY_DISABLED)

            runCatching {
                app.startActivity(
                    Intent(app, AccessibilityRequestActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure { Timber.w(it, "Failed to open accessibility request activity") }
        }

        private fun holdReasonFor(reason: SuspensionReason?): SuspensionCoordinator.HoldReason? = when (reason) {
            SuspensionReason.MANUAL -> SuspensionCoordinator.HoldReason.MANUAL
            SuspensionReason.QUARANTINE -> SuspensionCoordinator.HoldReason.QUARANTINE
            SuspensionReason.TIME_LIMIT -> SuspensionCoordinator.HoldReason.TIME_LIMIT
            SuspensionReason.TIME_WINDOW -> SuspensionCoordinator.HoldReason.TIME_WINDOW
            SuspensionReason.BACKGROUND_MEDIA -> SuspensionCoordinator.HoldReason.BACKGROUND_MEDIA
            SuspensionReason.UNSUPPORTED_BROWSER,
            SuspensionReason.RATED_18_PLUS,
            SuspensionReason.VISUAL_BLOCKING -> SuspensionCoordinator.HoldReason.UNSUPPORTED_BROWSER
            SuspensionReason.ACCESSIBILITY_DISABLED,
            SuspensionReason.NOTIFICATION_ACCESS_REVOKED -> SuspensionCoordinator.HoldReason.WATCHDOG
            SuspensionReason.BLOCKED_ACTIVITY_SPAM -> SuspensionCoordinator.HoldReason.SPAM
            SuspensionReason.IMPULSE_LOCK -> SuspensionCoordinator.HoldReason.IMPULSE
            else -> null
        }

        private fun suspendPackages(
            context: Context,
            packages: Array<String>,
            suspend: Boolean = true,
            reason: SuspensionReason? = null,
            details: String? = null
        ) {
            val app = context.applicationContext
            val allowed = ProtectedPackages.filterAllowed(app, packages.toList()).toTypedArray()
            if (allowed.isEmpty()) return

            if (!suspend) {
                allowed.forEach { pkg ->
                    if (AppRepository.isManuallySuspended(pkg)) {
                        Timber.d("Skipping automatic un-suspension of %s: manually suspended by user", pkg)
                        return@forEach
                    }
                    val remaining = SuspensionCoordinator.prunePackage(app, pkg)
                    if (remaining.isNotEmpty()) {
                        Timber.d("Skipping unsuspend of %s: active suspension holds %s", pkg, remaining)
                        return@forEach
                    }
                    if (AutoQuarantineManager.isQuarantined(app, pkg)) return@forEach
                    SuspensionCoordinator.reconcilePackage(app, pkg)
                }
                return
            }

            val holdReason = holdReasonFor(reason) ?: SuspensionCoordinator.HoldReason.MANUAL
            val suspendedPackages = mutableListOf<String>()
            allowed.forEach { pkg ->
                if (reason != null && AppRepository.shouldBlockSuspension(pkg, reason)) {
                    Timber.d("Skipping automatic installation block (%s) for %s: manually unsuspended by user", reason, pkg)
                    return@forEach
                }
                val before = SuspensionCoordinator.getHolds(app, pkg)
                val suspended = SuspensionCoordinator.addHold(app, pkg, holdReason)
                if (suspended) {
                    suspendedPackages.add(pkg)
                    if (reason != null && holdReason !in before) {
                        SuspensionLogRepository.log(app, pkg, reason, details)
                    }
                }
            }
            if (suspendedPackages.isNotEmpty()) AppRepository.invalidateCache()
        }

        private const val BLOCKED_ACTIVITY_DEBOUNCE_MS = 450L
        private const val SETTINGS_PACKAGE = "com.android.settings"
        private const val EXTENSION_POPUP_DEBOUNCE_MS = 350L
        private const val EXTENSION_POPUP_MAX_NODES = 60
        private val EXTENSION_POPUP_MARKERS = listOf(
            "Manage extensions",
            "Discover more extensions",
            "Allow extensions on",
            "Pin to toolbar"
        )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true
        instance = WeakReference(this)
        disablingService = false
        recordServiceEventOffMain("onServiceConnected")

        limitPrefs = getSharedPreferences(AppTimeLimits.PREFS_NAME, MODE_PRIVATE)
        weeklyLimitPrefs = getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, MODE_PRIVATE)
        usagePrefs = getSharedPreferences("internal_usage_stats", MODE_PRIVATE)
        reopenPrefs = getSharedPreferences("reopen_times", MODE_PRIVATE)
        timeWindowPrefs = getSharedPreferences(AppTimeWindows.PREFS_NAME, MODE_PRIVATE)
        weeklyTimeWindowPrefs = getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, MODE_PRIVATE)
        groupsPrefs = getSharedPreferences(AppGroupRepository.PREFS_NAME, MODE_PRIVATE)
        groupUsagePrefs = getSharedPreferences("group_usage_stats", MODE_PRIVATE)
        backgroundMediaPrefs = getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, MODE_PRIVATE)

        checkDateReset()
        activityBlockerPrefs = getSharedPreferences(ScreenBlockerRepository.PREFS_NAME, MODE_PRIVATE)
        securityPrefs = getSharedPreferences("security_prefs", MODE_PRIVATE)
        usageWarningPrefs = getSharedPreferences(UsageWarningSettings.PREFS_NAME, MODE_PRIVATE)

        limitPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        weeklyLimitPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        reopenPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        timeWindowPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        weeklyTimeWindowPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        groupsPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        backgroundMediaPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        activityBlockerPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        usageWarningPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        securityPrefs.registerOnSharedPreferenceChangeListener(prefsListener)

        updateScreenBlockRules()
        updateUsageWarningSettings()
        scheduleMidnightResetCheck()
        TimeWindowEnforcer.reconcile(applicationContext)
        TimeWindowEnforcer.scheduleNextBoundary(applicationContext)
        AccessibilityBootProtection.scrubShortcutTargets(applicationContext)
        SmartPrivateDnsEngine.enforcePrivateDnsPolicyAsync(applicationContext)

        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_INPUT_METHODS), false, inputMethodObserver
        )

        unboundHandled = false
        WatchdogManager.onAdvancedBlockingChanged(applicationContext, true)
        WatchdogManager.onAccessibilityServiceConnected(applicationContext)
        ActivitySpamBreaker.reconcile(applicationContext)
        val blockedPackages = getControlledPackages()
        AccessibilityBootProtection.recordExpectedEnabled(applicationContext, true)
        persistControlledPackages()
        SuspensionCoordinator.removeAllHoldsWithReason(
            applicationContext,
            SuspensionCoordinator.HoldReason.BOOT_LOCK
        )
        SuspensionCoordinator.reconcileAll(applicationContext)
        val heldByWatchdogs = WatchdogManager.getHeldPackages(applicationContext) +
            ActivitySpamBreaker.getSuspendedPackages(applicationContext)
        suspendPackages(blockedPackages.filter { it !in heldByWatchdogs }.toTypedArray(), false)

        // Must run after the un-suspend above, which would otherwise release a package that is
        // still serving an impulse block.
        syncImpulseSuspension()

        // Catch installs that completed while the service/boot was down.
        AutoQuarantineManager.reconcile(applicationContext)

        AccessibilityKeepAliveService.start(this)

        val packageFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addDataScheme("package")
        }
        registerReceiver(packageReceiver, packageFilter)

        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        registerReceiver(screenReceiver, screenFilter)
        handler.post {
            trackAppAlreadyInFront()
        }

        backgroundMediaMonitor = BackgroundMediaMonitor(applicationContext, handler) { playing ->
            rawPlayingMediaPackages = playing
            applyPlayingMediaPackages(playing)
        }
        MediaSessionMonitorService.onConnectionChanged = { _ ->
            handler.post { syncBackgroundMediaMonitor() }
        }
        syncBackgroundMediaMonitor()
        SecurityManager.rescheduleImpulseBlockAlarm(applicationContext)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        recordServiceEventOffMain("onUnbind (disablingService=$disablingService)")
        unregisterReceiver(packageReceiver)
        unregisterReceiver(screenReceiver)
        limitPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        weeklyLimitPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        reopenPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        timeWindowPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        weeklyTimeWindowPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        groupsPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        backgroundMediaPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        MediaSessionMonitorService.onConnectionChanged = null
        backgroundMediaMonitor?.stop()
        backgroundMediaMonitor = null
        rawPlayingMediaPackages = emptySet()
        cancelBackgroundMediaDeadline()
        activityBlockerPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        usageWarningPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        securityPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        contentResolver.unregisterContentObserver(inputMethodObserver)
        handler.removeCallbacks(unlockRetryRunnable)
        handler.removeCallbacks(midnightResetRunnable)
        impulseReleaseRunnable?.let { handler.removeCallbacks(it) }
        impulseReleaseRunnable = null
        stopTrackingAndSave()
        synchronized(usageLock) {
            val delta = usageTracker.clear(SystemClock.elapsedRealtime()) { pkg ->
                AppGroupRepository.getGroupForPackage(pkg)?.id
            }
            persistUsageDelta(delta)
        }
        isRunning = false
        // An old instance can unbind after a newer one connected; only clear the reference to this one.
        if (instance?.get() === this) instance = null

        AccessibilityKeepAliveService.stop(applicationContext)
        if (disablingService) {
            WatchdogManager.onAdvancedBlockingChanged(applicationContext, false)
        }

        // Saved so a penalty applied while the service is off (or during Direct Boot) covers the same apps.
        persistControlledPackages()
        unboundHandled = true
        // Route tamper detection through the single debounced watchdog gate: it auto-heals first
        // and only applies the reactive suspension penalty when healing is unavailable/fails.
        WatchdogManager.onAccessibilityServiceLost(applicationContext)

        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (!unboundHandled) {
            runCatching { stopTrackingAndSave() }
            currentPackage = null
            runCatching {
                synchronized(usageLock) {
                    val delta = usageTracker.clear(SystemClock.elapsedRealtime()) { pkg ->
                        AppGroupRepository.getGroupForPackage(pkg)?.id
                    }
                    persistUsageDelta(delta)
                }
            }
            WatchdogManager.onAccessibilityServiceLost(applicationContext)
        }
        super.onDestroy()
    }

    override fun onInterrupt() {
        recordServiceEventOffMain("onInterrupt")
        handler.removeCallbacks(blockRunnable)
        handler.removeCallbacks(windowEndRunnable)
        handler.removeCallbacks(warnTickRunnable)
        handler.removeCallbacks(midnightResetRunnable)
        stopTrackingAndSave()
        currentPackage = null
        windowHierarchyTracker.reset()
        cancelBackgroundMediaDeadline()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val isSwitch = if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            maybeDismissTitaniumExtensionPopup(event)
            onSettingsWindowTransition(event.packageName?.toString())
            isAppSwitchEvent(event)
        } else {
            false
        }
        if (event.packageName == packageName) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val className = event.className?.toString()
                if (className != null && className.startsWith(packageName)) {
                    stopTrackingAndSave()
                    currentPackage = null
                    windowHierarchyTracker.reset()
                    syncBackgroundMediaMonitor()
                    evaluateBackgroundMedia()
                }
            }
            return
        }

        // App tracking to control time limits and time between re-openings.
        // Accessibility events are strictly scoped to TYPE_WINDOW_STATE_CHANGED.
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> handleWindowStateChanged(event, isSwitch)
        }
    }

    private fun maybeDismissTitaniumExtensionPopup(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (event.packageName?.toString() != BrowserRestrictionsManager.TITANIUM_BROWSER_PACKAGE) return
        if (!BrowserRestrictionsManager(this).isPolicyEnabled(BrowserRestrictionsManager.POLICY_LOCK_EXTENSIONS)) return

        val source = event.source ?: return
        val texts = mutableListOf<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(source)
        var obtained = 1
        try {
            while (queue.isNotEmpty() && obtained <= EXTENSION_POPUP_MAX_NODES) {
                val node = queue.removeFirst()
                try {
                    node.text?.toString()?.let { texts.add(it) }
                    node.contentDescription?.toString()?.let { texts.add(it) }
                    for (i in 0 until node.childCount) {
                        if (obtained >= EXTENSION_POPUP_MAX_NODES) break
                        val child = node.getChild(i) ?: continue
                        queue.add(child)
                        obtained++
                    }
                } finally {
                    node.recycle()
                }
            }
        } finally {
            while (queue.isNotEmpty()) {
                runCatching { queue.removeFirst().recycle() }
            }
        }

        val markerHits = EXTENSION_POPUP_MARKERS.count { marker ->
            texts.any { it.contains(marker, ignoreCase = true) }
        }
        val keepBackPlay = texts.any { it.contains("KeepBackPlay version", ignoreCase = true) }
        val extensionPopup = texts.any { it.contains("This site", ignoreCase = true) } &&
            texts.any { it.contains("Global settings", ignoreCase = true) }
        if (markerHits < 2 && !keepBackPlay && !extensionPopup) return

        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastExtensionPopupBackElapsedMs < EXTENSION_POPUP_DEBOUNCE_MS) return
        lastExtensionPopupBackElapsedMs = nowMs
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    private fun onSettingsWindowTransition(newPackage: String?) {
        if (newPackage.isNullOrBlank()) return
        if (newPackage == lastObservedWindowPackage) return
        val wasSettings = lastObservedWindowPackage == SETTINGS_PACKAGE
        val isSettings = newPackage == SETTINGS_PACKAGE
        lastObservedWindowPackage = newPackage
        if (wasSettings != isSettings) {
            Log.i(
                "PrivateDnsWatchdog",
                "settings window transition into=$isSettings pkg=$newPackage; enforcing private DNS"
            )
            SmartPrivateDnsEngine.enforcePrivateDnsPolicyAsync(applicationContext)
        }
    }

    private fun handleWindowStateChanged(event: AccessibilityEvent, isSwitch: Boolean) {
        val newPackage = event.packageName?.toString() ?: return
        val className = event.className?.toString() ?: ""

        if (isSwitch && newPackage != currentPackage) switchTo(newPackage)

        // Checked on every launcher event, not just on a package change: going from recents to home stays in the launcher.
        if (isSwitch && pendingLeaves.isNotEmpty() && homeScreenDetector.isHomeScreen(event, null)) {
            pendingLeaves.forEach { (pkg, leftAt) -> lastClosedTimes[pkg] = leftAt }
            pendingLeaves.clear()
        }

        val currentPath: List<String> = if (className.isNotBlank()) {
            if (isSwitch) {
                val isActivity = isActivityClass(newPackage, className)
                val liveWindowIds = getLiveAppWindowIds(newPackage)
                windowHierarchyTracker.onWindowStateChanged(
                    packageName = newPackage,
                    className = className,
                    windowId = event.windowId,
                    isActivity = isActivity,
                    liveWindowIds = liveWindowIds
                )
            } else {
                val tracked = windowHierarchyTracker.currentPath()
                if (tracked.lastOrNull() == className) tracked else listOf(className)
            }
        } else {
            windowHierarchyTracker.currentPath()
        }

        if (isSwitch && className.isNotBlank()) {
            ioScope.launch {
                ScreenBlockerRepository.recordPath(applicationContext, newPackage, currentPath)
            }
        }

        val totalMatch = compiledScreenRules.firstOrNull {
            it.mode == ScreenBlockMode.TOTAL &&
                ScreenRuleMatcher.matches(it, newPackage, currentPath)
        }
        if (totalMatch != null) {
            onBlockedActivityDetected(newPackage, currentPath)
            return
        }
    }

    private fun onBlockedActivityDetected(pkg: String, hierarchyPath: List<String>) {
        val nowMs = SystemClock.elapsedRealtime()
        if (pkg == lastBlockedActivityPackage && nowMs - lastBlockedActivityElapsedMs < BLOCKED_ACTIVITY_DEBOUNCE_MS) {
            return
        }
        lastBlockedActivityPackage = pkg
        lastBlockedActivityElapsedMs = nowMs

        ActivitySpamBreaker.recordBlockedActivity(applicationContext, pkg)
        launchBlockerActivity(pkg)
        performGlobalAction(GLOBAL_ACTION_HOME)
        Timber.d("Blocked activity: pkg=%s path=%s", pkg, hierarchyPath)
    }

    private fun launchBlockerActivity(pkg: String) {
        val intent = Intent(this, BlockedActivityActivity::class.java).apply {
            flags = FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_NO_ANIMATION or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            putExtra(BlockedActivityActivity.EXTRA_BLOCKED_PACKAGE, pkg)
        }
        runCatching { startActivity(intent) }
    }

    private fun switchTo(newPackage: String) {
        stopTrackingAndSave()
        pendingLeaves.remove(newPackage)
        checkDateReset()
        val now = SystemClock.elapsedRealtime()
        synchronized(usageLock) {
            currentPackage = newPackage
            val delta = usageTracker.setForeground(newPackage, now) { pkg ->
                AppGroupRepository.getGroupForPackage(pkg)?.id
            }
            persistUsageDelta(delta)
        }
        startTracking(newPackage)
        if (hasAnyBackgroundMediaTrackingEnabled() && backgroundMediaMonitor?.isStarted() == false) {
            syncBackgroundMediaMonitor()
        }
        evaluateBackgroundMedia()
    }

    /**
     * Nothing tells a newly connected service which app is already in front, and that app may send no
     * window-state change for a long time; without this its limits and checks wouldn't apply until then.
     */
    private fun trackAppAlreadyInFront() {
        if (!isRunning) return
        val pkg = runCatching {
            windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
                ?.root?.packageName?.toString()
        }.getOrNull() ?: return
        if (pkg == packageName || pkg == SYSTEM_UI_PACKAGE || pkg == currentPackage) return
        switchTo(pkg)
    }

    /** Evaluates whether [event] is an app switch for app tracking. */
    private fun isAppSwitchEvent(event: AccessibilityEvent): Boolean {
        val pkg = event.packageName?.toString() ?: return false
        if (pkg == SYSTEM_UI_PACKAGE) return false
        val displayId = eventDisplayId(event)
        val onPrivateDisplay = isPrivateDisplay(displayId)
        val window = if (onPrivateDisplay) null else windowOnDisplay(displayId, event.windowId)
        val isKeyboard = pkg in enabledInputMethodPackages()
        val appSwitch = isAppSwitchWindow(onPrivateDisplay, window?.type, window?.isFocused == true, isKeyboard)
        if (!appSwitch) {
            Timber.d(
                "Ignoring window change from $pkg (display=$displayId, private=$onPrivateDisplay, " +
                    "windowType=${window?.type}, focused=${window?.isFocused}, keyboard=$isKeyboard)"
            )
        }
        return appSwitch
    }

    // Enabled keyboards change rarely; cached, and cleared by inputMethodObserver when they do.
    @Volatile
    private var inputMethodPackages: Set<String>? = null

    private val inputMethodObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            inputMethodPackages = null
        }
    }

    // Cached only once read, so a failed lookup is retried on the next event.
    private fun enabledInputMethodPackages(): Set<String> = inputMethodPackages ?: runCatching {
        getSystemService(InputMethodManager::class.java)?.enabledInputMethodList
            ?.mapTo(mutableSetOf()) { it.packageName }
    }.getOrNull()?.also { inputMethodPackages = it } ?: emptySet()

    /**
     * The display [event] happened on. [AccessibilityEvent.getDisplayId] needs Android 13; before that the
     * event is taken to be on the main screen, so a real switch isn't missed. Android 11 and 12 don't list
     * windows of app-owned private displays to accessibility services at all, so there's no other way to
     * tell, and private displays aren't detected there.
     */
    private fun eventDisplayId(event: AccessibilityEvent): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) event.displayId else Display.DEFAULT_DISPLAY

    private fun isPrivateDisplay(displayId: Int): Boolean {
        val displayManager = getSystemService(DisplayManager::class.java) ?: return false
        return isPrivateDisplay(displayId) { displayManager.getDisplay(displayId)?.flags }
    }

    /** [getWindows] only lists the default display's windows. */
    private fun windowOnDisplay(displayId: Int, windowId: Int): AccessibilityWindowInfo? = runCatching {
        val displayWindows = if (displayId == Display.DEFAULT_DISPLAY) windows else windowsOnAllDisplays[displayId]
        displayWindows?.firstOrNull { it.id == windowId }
    }.getOrNull()

    private fun isActivityClass(pkg: String, className: String): Boolean {
        val key = "$pkg/$className"
        activityClassCache[key]?.let { return it }
        val isAct = try {
            packageManager.getActivityInfo(ComponentName(pkg, className), 0)
            true
        } catch (_: Exception) {
            false
        }
        if (activityClassCache.size > 500) activityClassCache.clear()
        activityClassCache[key] = isAct
        return isAct
    }

    private fun getLiveAppWindowIds(pkg: String): Set<Int> {
        val result = mutableSetOf<Int>()
        try {
            windows?.forEach { window ->
                if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    val root = window.root
                    if (root != null) {
                        try {
                            if (root.packageName?.toString() == pkg) {
                                result.add(window.id)
                            }
                        } finally {
                            root.recycle()
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    /**
     * Brings the app suspensions in line with the current state of the impulse block: suspends the
     * configured list while a block is running with [SecurityManager.ImpulseAction.TIMER_AND_SUSPEND]
     * selected, and releases whatever was suspended once it isn't.
     *
     * Called both from the prefs listener (the panic button, and the block expiring) and from
     * [onServiceConnected], which is what re-applies a block that outlived this service.
     */
    private fun syncImpulseSuspension() {
        val ctx = applicationContext
        val remaining = SecurityManager.getImpulseBlockRemainingTime(ctx)
        val targets = SecurityManager.getImpulseSuspendedApps(ctx)
        val shouldSuspend = remaining > 0 &&
            SecurityManager.getImpulseAction(ctx) == SecurityManager.ImpulseAction.TIMER_AND_SUSPEND &&
            targets.isNotEmpty()

        if (!shouldSuspend) {
            releaseImpulseSuspension()
            return
        }

        // The configured list may have changed since the block started; let go of anything that
        // is no longer part of it before applying the current one.
        val alreadySuspended = SecurityManager.getActiveImpulseSuspension(ctx)
        val dropped = alreadySuspended - targets
        dropped.forEach { pkg ->
            SuspensionCoordinator.removeHold(ctx, pkg, SuspensionCoordinator.HoldReason.IMPULSE)
        }

        val active = mutableSetOf<String>()
        targets.forEach { pkg ->
            val before = SuspensionCoordinator.getHolds(ctx, pkg)
            if (SuspensionCoordinator.addHold(ctx, pkg, SuspensionCoordinator.HoldReason.IMPULSE)) {
                active.add(pkg)
                if (SuspensionCoordinator.HoldReason.IMPULSE !in before) {
                    SuspensionLogRepository.log(ctx, pkg, SuspensionReason.IMPULSE_LOCK)
                }
            }
        }
        SecurityManager.setActiveImpulseSuspension(ctx, active)
        SecurityManager.scheduleImpulseBlockAlarm(ctx, remaining)

        impulseReleaseRunnable?.let { handler.removeCallbacks(it) }
        val release = Runnable {
            impulseReleaseRunnable = null
            releaseImpulseSuspension()
        }
        impulseReleaseRunnable = release
        handler.postDelayed(release, remaining)
        Timber.d("Impulse block: suspended ${active.size} app(s) for ${remaining}ms")
    }

    private fun releaseImpulseSuspension() {
        impulseReleaseRunnable?.let { handler.removeCallbacks(it) }
        impulseReleaseRunnable = null

        val ctx = applicationContext
        val suspended = SecurityManager.getActiveImpulseSuspension(ctx)
        if (suspended.isEmpty()) return

        suspended.forEach { pkg ->
            SuspensionCoordinator.removeHold(ctx, pkg, SuspensionCoordinator.HoldReason.IMPULSE)
        }
        SecurityManager.clearActiveImpulseSuspension(ctx)
        Timber.d("Impulse block: released ${suspended.size} app(s)")
    }

    private fun isHeldByOtherBlock(pkg: String): Boolean {
        val ctx = applicationContext
        return pkg in SecurityManager.getActiveImpulseSuspension(ctx) ||
            SuspensionCoordinator.hasHold(ctx, pkg)
    }

    private fun suspendPackages(
        packages: Array<String>,
        suspend: Boolean = true,
        reason: SuspensionReason? = null,
        details: String? = null
    ) = suspendPackages(applicationContext, packages, suspend, reason, details)

    private fun suspendPackage(
        packageName: String,
        suspend: Boolean = true,
        reason: SuspensionReason? = null,
        details: String? = null
    ) = suspendPackages(
        arrayOf(packageName), suspend, reason, details
    )

    /**
     * Adds a real TIME_LIMIT or TIME_WINDOW hold so Android tears down any active windows while the
     * package stays held until the limit rolls over or the allowed window reopens.
     */
    private fun pulseSuspension(pkg: String, outsideWindow: Boolean) {
        if (isHeldByOtherBlock(pkg) ||
            AppRepository.isManuallySuspended(pkg)
        ) {
            return
        }
        val reason = if (outsideWindow) SuspensionReason.TIME_WINDOW else SuspensionReason.TIME_LIMIT
        suspendPackage(
            pkg,
            reason = reason,
            details = if (outsideWindow) "Outside allowed time window" else "Time limit reached"
        )
    }

    private fun persistControlledPackages() {
        val packages = getControlledPackages().toSet()
        securityPrefs.edit(commit = true) { putStringSet(KEY_CONTROLLED_PACKAGES, packages) }
        AccessibilityBootProtection.updateControlledPackages(applicationContext, packages)
    }

    private fun getControlledPackages(): Array<String> {
        val restrictedGroupPackages = AppGroupRepository.getGroups()
            .filter { it.timeLimit.isSet || it.timeWindows.isNotEmpty() || it.trackBackgroundMedia }
            .flatMap { it.packageNames }
        val screenRulePackages = compiledScreenRules
            .mapNotNull { it.packageName.takeIf { pkg -> pkg.isNotBlank() } }
        val mediaPackages = AppBackgroundMediaSettings.readAll(backgroundMediaPrefs)

        return ProtectedPackages.filterAllowed(
            applicationContext,
            screenRulePackages
                .union(limitPrefs.all.keys)
                .union(weeklyLimitPrefs.all.keys)
                .union(reopenPrefs.all.keys)
                .union(timeWindowPrefs.all.keys)
                .union(weeklyTimeWindowPrefs.all.keys)
                .union(restrictedGroupPackages)
                .union(mediaPackages)
        ).toTypedArray()
    }

    /**
     * The app's own settings plus its group's, when it belongs to one. A group does not replace
     * the app's individual limit/windows — it adds another cap alongside them, and whichever of
     * the two is more restrictive is the one that actually applies (see [startTracking]).
     * Limits that vary by weekday are resolved to today's value here.
     */
    private data class TrackingConfig(
        val group: AppGroup?,
        val appLimitMinutes: Int,
        val groupLimitMinutes: Int,
        val windows: List<TimeWindow>,
        val trackBackgroundMedia: Boolean
    )

    private fun trackingConfigFor(pkg: String): TrackingConfig {
        val group = AppGroupRepository.getGroupForPackage(pkg)
        val appWindows = AppTimeWindows.read(timeWindowPrefs, weeklyTimeWindowPrefs, pkg).todayWindows()
        val appLimitMinutes = AppTimeLimits.read(limitPrefs, weeklyLimitPrefs, pkg).todayMinutes()
        val appBgMedia = AppBackgroundMediaSettings.isEnabled(backgroundMediaPrefs, pkg)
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

    private fun startTracking(pkg: String) {
        handler.removeCallbacks(warnTickRunnable)
        if (ProtectedPackages.isProtected(applicationContext, pkg)) return

        val config = trackingConfigFor(pkg)

        if (config.windows.isNotEmpty()) {
            val nowMinute = currentMinuteOfDay()
            val activeWindow = config.windows.firstOrNull { it.contains(nowMinute) }
            if (activeWindow == null) {
                executeBlocking(outsideWindow = true)
                return
            }
            handler.postDelayed(
                windowEndRunnable,
                TimeUnit.MINUTES.toMillis(activeWindow.minutesUntilEnd(nowMinute).toLong())
            )
        }

        val remainingSecondsReopening = getRemainingSecondsToReopen(pkg)
        if (config.appLimitMinutes <= 0 && config.groupLimitMinutes <= 0 &&
            remainingSecondsReopening <= 0
        ) return

        var appRemaining: Long? = null
        var groupRemaining: Long? = null
        var limitReached = false

        if (config.appLimitMinutes > 0) {
            val remaining = TimeUnit.MINUTES.toMillis(config.appLimitMinutes.toLong()) -
                getAppUsageMillis(applicationContext, pkg)
            if (remaining <= 0) limitReached = true else appRemaining = remaining
        }

        if (config.group != null && config.groupLimitMinutes > 0) {
            val remaining = TimeUnit.MINUTES.toMillis(config.groupLimitMinutes.toLong()) -
                getGroupUsageMillis(applicationContext, config.group.id, config.group.packageNames)
            if (remaining <= 0) limitReached = true else groupRemaining = remaining
        }

        if (limitReached) {
            executeBlocking()
            return
        }

        val remainingMillis = listOfNotNull(appRemaining, groupRemaining).minOrNull()
        if (remainingMillis != null) {
            handler.postDelayed(blockRunnable, remainingMillis)
        }

        scheduleUsageWarning(pkg, config, appRemaining, groupRemaining)

        if (remainingSecondsReopening > 0)
            executeBlocking(reopening = true, remainingSeconds = remainingSecondsReopening)
    }

    private fun scheduleUsageWarning(
        pkg: String,
        config: TrackingConfig,
        appRemaining: Long?,
        groupRemaining: Long?
    ) {
        currentWarnKey = null
        currentWarnIsGroup = false
        activeStageId = null
        if (!usageWarningEnabled || usageWarningStages.isEmpty()) return

        data class Candidate(val key: String, val remaining: Long, val isGroup: Boolean)
        val candidates = buildList {
            if (appRemaining != null) add(Candidate(pkg, appRemaining, isGroup = false))
            if (groupRemaining != null && config.group != null) {
                add(Candidate(config.group.id, groupRemaining, isGroup = true))
            }
        }
        val best = candidates.minByOrNull { it.remaining } ?: return

        currentWarnKey = best.key
        currentWarnIsGroup = best.isGroup

        val farthestMillis = stageMillis(usageWarningStages.first())
        if (best.remaining > farthestMillis) {
            Timber.d("UsageWarning: schedule(${best.key}) - outside every stage, entering farthest in ${best.remaining - farthestMillis}ms")
            handler.postDelayed(warnTickRunnable, best.remaining - farthestMillis)
        } else {
            tickUsageWarning()
        }
    }

    private fun stageMillis(stage: UsageAlertStage) = (stage.minutesBefore * 60_000).toLong()

    private fun tickUsageWarning() {
        handler.removeCallbacks(warnTickRunnable)
        val pkg = currentPackage ?: return
        val key = currentWarnKey ?: return
        if (usageWarningStages.isEmpty()) return

        val config = trackingConfigFor(pkg)
        val now = SystemClock.elapsedRealtime()
        val isGroupKey = currentWarnIsGroup

        val remaining = when {
            isGroupKey && config.group != null && config.groupLimitMinutes > 0 -> {
                val used = synchronized(usageLock) {
                    groupUsagePrefs.getLong(key, 0L) +
                        usageTracker.liveMillisForGroup(config.group.packageNames, now)
                }
                TimeUnit.MINUTES.toMillis(config.groupLimitMinutes.toLong()) - used
            }
            !isGroupKey && config.appLimitMinutes > 0 -> {
                val used = synchronized(usageLock) {
                    usagePrefs.getLong(pkg, 0L) + usageTracker.liveMillisForApp(pkg, now)
                }
                TimeUnit.MINUTES.toMillis(config.appLimitMinutes.toLong()) - used
            }
            else -> return
        }
        Timber.d("UsageWarning: tick($key) pkg=$pkg session=false remaining=${remaining}ms")

        if (remaining <= 0) {
            activeStageId?.let { UsageWarningNotifier.cancel(applicationContext, key, it) }
            activeStageId = null
            return
        }

        val enteredStage = usageWarningStages.lastOrNull { remaining <= stageMillis(it) }

        if (enteredStage == null) {
            activeStageId?.let { staleId ->
                UsageWarningNotifier.cancel(applicationContext, key, staleId)
                UsageWarningNotifier.reset(applicationContext, key, staleId)
            }
            activeStageId = null
            val farthestMillis = stageMillis(usageWarningStages.first())
            handler.postDelayed(warnTickRunnable, (remaining - farthestMillis).coerceAtLeast(500L))
            return
        }

        if (enteredStage.id != activeStageId) {
            activeStageId?.let { UsageWarningNotifier.cancel(applicationContext, key, it) }
            activeStageId = enteredStage.id
        }

        if (!UsageWarningNotifier.isDismissed(applicationContext, key, enteredStage.id)) {
            if (!UsageWarningNotifier.hasBeenShown(applicationContext, key, enteredStage.id)) {
                UsageWarningNotifier.markShown(applicationContext, key, enteredStage.id)
            }
            val displayName = if (isGroupKey) config.group?.name ?: key else appLabel(pkg)
            val barMillis = stageMillis(usageWarningStages.first())
            UsageWarningNotifier.showOrUpdate(
                applicationContext, key, enteredStage, displayName, remaining, barMillis,
                isSession = false
            )
        }

        val enteredIndex = usageWarningStages.indexOf(enteredStage)
        val nextStage = usageWarningStages.getOrNull(enteredIndex + 1)
        val nextDelay = if (nextStage != null) {
            (remaining - stageMillis(nextStage)).coerceAtLeast(500L)
        } else {
            remaining.coerceAtLeast(500L)
        }
        handler.postDelayed(warnTickRunnable, nextDelay)
    }

    private fun recordServiceEventOffMain(event: String) {
        val app = applicationContext
        ioScope.launch { CrashLogRepository.recordServiceEvent(app, event) }
    }

    private fun appLabel(pkg: String): String = try {
        packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager).toString()
    } catch (e: Exception) {
        pkg
    }

    private fun stopTrackingAndSave(screenOff: Boolean = false) {
        handler.removeCallbacks(blockRunnable)
        handler.removeCallbacks(windowEndRunnable)
        handler.removeCallbacks(warnTickRunnable)
        val pkg = currentPackage ?: return

        if (!screenOff && reopenPrefs.getInt(pkg, 0) > 0 && getRemainingSecondsToReopen(pkg) == 0)
            pendingLeaves[pkg] = SystemClock.elapsedRealtime()

        synchronized(usageLock) {
            val delta = usageTracker.setForeground(null, SystemClock.elapsedRealtime()) { p ->
                AppGroupRepository.getGroupForPackage(p)?.id
            }
            persistUsageDelta(delta)
        }
    }

    private fun persistUsageDelta(delta: ActiveUsageTracker.UsageDelta) {
        if (delta.isEmpty) return
        delta.activePackages.forEach { pkg ->
            val config = trackingConfigFor(pkg)
            val hasIndividualLimit = config.appLimitMinutes > 0
            val hasGroupLimit = config.group != null && config.groupLimitMinutes > 0
            if (hasIndividualLimit || hasGroupLimit) {
                usagePrefs.edit { putLong(pkg, usagePrefs.getLong(pkg, 0L) + delta.elapsedMs) }
            }
        }
        delta.activeGroupIds.forEach { groupId ->
            val group = AppGroupRepository.getGroups().firstOrNull { it.id == groupId }
            if (group != null && group.timeLimit.todayMinutes() > 0) {
                groupUsagePrefs.edit {
                    putLong(groupId, groupUsagePrefs.getLong(groupId, 0L) + delta.elapsedMs)
                }
            }
        }
    }

    private fun hasAnyBackgroundMediaTrackingEnabled(): Boolean {
        if (AppBackgroundMediaSettings.readAll(backgroundMediaPrefs).isNotEmpty()) return true
        return AppGroupRepository.getGroups().any { it.trackBackgroundMedia }
    }

    private fun syncBackgroundMediaMonitor() {
        val monitor = backgroundMediaMonitor ?: return
        val shouldMonitor = hasAnyBackgroundMediaTrackingEnabled() &&
            MediaSessionMonitorService.isEnabled(applicationContext)
        if (shouldMonitor) {
            if (!monitor.isStarted()) {
                monitor.start()
            } else {
                applyPlayingMediaPackages(rawPlayingMediaPackages)
            }
        } else {
            monitor.stop()
            rawPlayingMediaPackages = emptySet()
            cancelBackgroundMediaDeadline()
            synchronized(usageLock) {
                val delta = usageTracker.setBackgroundMedia(emptySet(), SystemClock.elapsedRealtime()) { p ->
                    AppGroupRepository.getGroupForPackage(p)?.id
                }
                persistUsageDelta(delta)
            }
        }
    }

    private fun applyPlayingMediaPackages(rawPlaying: Set<String>) {
        checkDateReset()
        val eligible = rawPlaying.filter { pkg ->
            if (ProtectedPackages.isProtected(applicationContext, pkg)) return@filter false
            val config = trackingConfigFor(pkg)
            config.trackBackgroundMedia &&
                (config.appLimitMinutes > 0 || config.groupLimitMinutes > 0 || config.windows.isNotEmpty())
        }.toSet()

        synchronized(usageLock) {
            val delta = usageTracker.setBackgroundMedia(eligible, SystemClock.elapsedRealtime()) { p ->
                AppGroupRepository.getGroupForPackage(p)?.id
            }
            persistUsageDelta(delta)
        }
        evaluateBackgroundMedia()
    }

    private fun evaluateBackgroundMedia() {
        checkDateReset()
        cancelBackgroundMediaDeadline()

        val now = SystemClock.elapsedRealtime()
        synchronized(usageLock) {
            val delta = usageTracker.flush(now) { p ->
                AppGroupRepository.getGroupForPackage(p)?.id
            }
            persistUsageDelta(delta)
        }

        val bgOnly = synchronized(usageLock) { usageTracker.backgroundOnlyPackages() }
        if (bgOnly.isEmpty()) return

        val nowMinute = currentMinuteOfDay()
        var earliestDeadlineMs: Long? = null
        val earliestDeadlinePackages = mutableSetOf<String>()

        for (pkg in bgOnly) {
            val config = trackingConfigFor(pkg)
            if (!config.trackBackgroundMedia) continue

            var windowRemainingMs: Long? = null
            if (config.windows.isNotEmpty()) {
                val activeWindow = config.windows.firstOrNull { it.contains(nowMinute) }
                if (activeWindow == null) {
                    executeBackgroundMediaBlocking(pkg, outsideWindow = true)
                    continue
                }
                windowRemainingMs = TimeUnit.MINUTES.toMillis(activeWindow.minutesUntilEnd(nowMinute).toLong())
                    .coerceAtLeast(1000L)
            }

            var appRemaining: Long? = null
            var groupRemaining: Long? = null
            var limitReached = false

            if (config.appLimitMinutes > 0) {
                val remaining = TimeUnit.MINUTES.toMillis(config.appLimitMinutes.toLong()) -
                    getAppUsageMillis(applicationContext, pkg)
                if (remaining <= 0L) limitReached = true else appRemaining = remaining
            }

            if (config.group != null && config.groupLimitMinutes > 0) {
                val remaining = TimeUnit.MINUTES.toMillis(config.groupLimitMinutes.toLong()) -
                    getGroupUsageMillis(applicationContext, config.group.id, config.group.packageNames)
                if (remaining <= 0L) limitReached = true else groupRemaining = remaining
            }

            if (limitReached) {
                executeBackgroundMediaBlocking(pkg, outsideWindow = false)
                continue
            }

            val pkgDeadline = listOfNotNull(
                appRemaining, groupRemaining, windowRemainingMs
            ).minOrNull()
            if (pkgDeadline != null) {
                val currentEarliest = earliestDeadlineMs
                if (currentEarliest == null || pkgDeadline < currentEarliest) {
                    earliestDeadlineMs = pkgDeadline
                    earliestDeadlinePackages.clear()
                    earliestDeadlinePackages.add(pkg)
                } else if (pkgDeadline == currentEarliest) {
                    earliestDeadlinePackages.add(pkg)
                }
            }
        }

        earliestDeadlineMs?.let { scheduleBackgroundMediaDeadline(it, earliestDeadlinePackages) }
    }

    private fun executeBackgroundMediaBlocking(pkg: String, outsideWindow: Boolean) {
        val config = trackingConfigFor(pkg)
        synchronized(usageLock) {
            val remaining = usageTracker.backgroundMediaPackages - pkg
            val delta = usageTracker.setBackgroundMedia(remaining, SystemClock.elapsedRealtime()) { p ->
                AppGroupRepository.getGroupForPackage(p)?.id
            }
            persistUsageDelta(delta)
        }
        backgroundMediaMonitor?.stopPlayback(pkg)
        suspendPackage(
            pkg,
            reason = SuspensionReason.BACKGROUND_MEDIA,
            details = if (outsideWindow) "Background media outside time window" else "Background media limit reached"
        )

        if (!outsideWindow) {
            usageWarningStages.forEach { stage ->
                UsageWarningNotifier.cancel(applicationContext, pkg, stage.id)
                config.group?.let { group ->
                    UsageWarningNotifier.cancel(applicationContext, group.id, stage.id)
                }
            }
        }
    }

    private fun scheduleBackgroundMediaDeadline(delayMs: Long, packages: Set<String>) {
        val safeDelay = delayMs.coerceAtLeast(500L)
        val alarmManager = getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = SystemClock.elapsedRealtime() + safeDelay
        val pendingIntent = bgMediaDeadlinePendingIntent(packages)
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
        if (canExact) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
        } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
        }
    }

    private fun cancelBackgroundMediaDeadline() {
        val alarmManager = getSystemService(AlarmManager::class.java) ?: return
        alarmManager.cancel(bgMediaDeadlinePendingIntent(emptySet()))
    }

    private fun bgMediaDeadlinePendingIntent(packages: Set<String>): PendingIntent =
        PendingIntent.getBroadcast(
            applicationContext,
            BG_MEDIA_DEADLINE_REQUEST_CODE,
            Intent(applicationContext, BackgroundMediaDeadlineReceiver::class.java)
                .setAction(BackgroundMediaDeadlineReceiver.ACTION_DEADLINE)
                .putExtra(BackgroundMediaDeadlineReceiver.EXTRA_PACKAGES, packages.toTypedArray()),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun executeBlocking(
        reopening: Boolean = false,
        remainingSeconds: Int = 0,
        outsideWindow: Boolean = false
    ) {
        val pkg = currentPackage ?: return
        val config = trackingConfigFor(pkg)

        stopTrackingAndSave()
        currentPackage = null

        if (!reopening) {
            synchronized(usageLock) {
                if (pkg in usageTracker.backgroundMediaPackages) {
                    val delta = usageTracker.setBackgroundMedia(
                        usageTracker.backgroundMediaPackages - pkg,
                        SystemClock.elapsedRealtime()
                    ) { p -> AppGroupRepository.getGroupForPackage(p)?.id }
                    persistUsageDelta(delta)
                }
            }
            backgroundMediaMonitor?.stopPlayback(pkg)
            pulseSuspension(pkg, outsideWindow)
        }

        if (!reopening && !outsideWindow) {
            usageWarningStages.forEach { stage ->
                UsageWarningNotifier.cancel(applicationContext, pkg, stage.id)
                UsageWarningNotifier.reset(applicationContext, pkg, stage.id)
                config.group?.let { group ->
                    UsageWarningNotifier.cancel(applicationContext, group.id, stage.id)
                    UsageWarningNotifier.reset(applicationContext, group.id, stage.id)
                }
            }
        }

        val individualAppName = appLabel(pkg)

        // Name and blame whichever cap actually ran out: the app's own,
        // or (when both are exhausted) the shared group cap, since that's the one still binding.
        var displayName = individualAppName
        var displayLimit = config.appLimitMinutes
        if (!reopening && !outsideWindow && config.group != null && config.groupLimitMinutes > 0) {
            val groupReached = getGroupUsageMillis(
                applicationContext,
                config.group.id,
                config.group.packageNames
            ) >= TimeUnit.MINUTES.toMillis(config.groupLimitMinutes.toLong())
            val appReached = config.appLimitMinutes > 0 &&
                getAppUsageMillis(applicationContext, pkg) >=
                TimeUnit.MINUTES.toMillis(config.appLimitMinutes.toLong())
            if (groupReached && !appReached) {
                displayName = config.group.name
                displayLimit = config.groupLimitMinutes
            }
        }

        val activityClass = when {
            outsideWindow -> OutsideTimeWindowActivity::class.java
            reopening -> ReopeningLimitActivity::class.java
            else -> TimeUpActivity::class.java
        }

        val intent = Intent(this, activityClass).apply {
            flags = FLAG_ACTIVITY_NEW_TASK
            putExtra("appName", displayName)
        }

        if (outsideWindow) {
            intent.putStringArrayListExtra("windows", ArrayList(config.windows.map { it.formatted() }))
        } else {
            intent.putExtra("limit", if (reopening) remainingSeconds else displayLimit)
        }

        startActivity(intent)
    }

    private fun currentMinuteOfDay(): Int {
        val now = LocalTime.now()
        return now.hour * 60 + now.minute
    }
    
    
    private fun checkDateReset() {
        // Both the local calendar day moving forward AND 20 monotonic hours must have elapsed, so
        // jumping the system clock/timezone can never reset daily usage counters.
        if (MonotonicClockEngine.shouldResetDaily(applicationContext)) {
            synchronized(usageLock) {
                val delta = usageTracker.flush(SystemClock.elapsedRealtime()) { p ->
                    AppGroupRepository.getGroupForPackage(p)?.id
                }
                persistUsageDelta(delta)
            }
            usagePrefs.edit { clear() }
            groupUsagePrefs.edit { clear() }
            SuspensionCoordinator.releaseDailyHolds(applicationContext)
            cancelActiveUsageWarning()
            activeStageId = null
            UsageWarningNotifier.resetAll(applicationContext)
        }
    }

    private fun getRemainingSecondsToReopen(pkg: String): Int {
        val reopenSeconds = reopenPrefs.getInt(pkg, 0)
        val lastClosedTime = lastClosedTimes.getOrDefault(pkg, 0L)
        if (reopenSeconds > 0 && lastClosedTime > 0) {
            val elapsed = SystemClock.elapsedRealtime() - lastClosedTime
            val elapsedSeconds = TimeUnit.MILLISECONDS.toSeconds(elapsed)
            if (elapsedSeconds <= reopenSeconds)
                return max(reopenSeconds - elapsedSeconds.toInt(), 0)
        }
        return 0
    }

}
