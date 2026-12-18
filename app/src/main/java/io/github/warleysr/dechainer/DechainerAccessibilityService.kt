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
import android.os.UserManager
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.TimeUnit
import androidx.core.content.edit
import io.github.warleysr.dechainer.activities.AccessibilityRequestActivity
import io.github.warleysr.dechainer.activities.EmbeddedBrowserBlockedActivity
import io.github.warleysr.dechainer.activities.OutsideTimeWindowActivity
import io.github.warleysr.dechainer.activities.TimeUpActivity
import io.github.warleysr.dechainer.data.AccessibilityBootProtection
import io.github.warleysr.dechainer.data.AccessibilityKeepAliveSettings
import io.github.warleysr.dechainer.data.ApkUpdateInstaller
import io.github.warleysr.dechainer.data.AppBackgroundMediaSettings
import io.github.warleysr.dechainer.data.AppGroupRepository
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.data.AppTimeLimits
import io.github.warleysr.dechainer.data.AppTimeWindows
import io.github.warleysr.dechainer.data.BrowserRestrictionsManager
import io.github.warleysr.dechainer.data.ColorFilterController
import io.github.warleysr.dechainer.data.ColorFilterSettings
import io.github.warleysr.dechainer.data.TrustedApps
import io.github.warleysr.dechainer.data.TrustedAppsPause
import io.github.warleysr.dechainer.data.CrashLogRepository
import io.github.warleysr.dechainer.data.DeviceAdmin
import io.github.warleysr.dechainer.data.FocusMode
import io.github.warleysr.dechainer.data.NonCompliantBrowsers
import io.github.warleysr.dechainer.data.PermanentRestrictionsManager
import io.github.warleysr.dechainer.data.StatsRepository
import io.github.warleysr.dechainer.data.SuspensionLogRepository
import io.github.warleysr.dechainer.models.BlockEventType
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.data.ScreenBlockerRepository
import io.github.warleysr.dechainer.data.UsageWarningSettings
import io.github.warleysr.dechainer.models.AppGroup
import io.github.warleysr.dechainer.models.ColorFilterMode
import io.github.warleysr.dechainer.models.ScreenBlockMode
import io.github.warleysr.dechainer.models.ScreenBlockRule
import io.github.warleysr.dechainer.models.TimeWindow
import io.github.warleysr.dechainer.models.UsageAlertStage
import io.github.warleysr.dechainer.notifications.AccessibilityKeepAliveService
import io.github.warleysr.dechainer.notifications.BackgroundMediaDeadlineReceiver
import io.github.warleysr.dechainer.notifications.BackgroundMediaMonitor
import io.github.warleysr.dechainer.notifications.FocusService
import io.github.warleysr.dechainer.notifications.MediaSessionMonitorService
import io.github.warleysr.dechainer.notifications.UsageWarningNotifier
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.utils.HomeScreenDetector
import io.github.warleysr.dechainer.utils.NightLightOverlay
import io.github.warleysr.dechainer.utils.ActiveUsageTracker
import io.github.warleysr.dechainer.utils.EmbeddedBrowserDetector
import io.github.warleysr.dechainer.utils.ScreenRuleMatcher
import io.github.warleysr.dechainer.utils.WindowHierarchyTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.lang.ref.WeakReference

@SuppressLint("AccessibilityPolicy")
class DechainerAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var currentPackage: String? = null
    private var lastCheckDate: String = LocalDate.now().toString()

    private var backgroundMediaMonitor: BackgroundMediaMonitor? = null
    private var rawPlayingMediaPackages: Set<String> = emptySet()

    private val homeScreenDetector by lazy { HomeScreenDetector(this) }

    private lateinit var limitPrefs: SharedPreferences
    private lateinit var weeklyLimitPrefs: SharedPreferences
    private lateinit var usagePrefs: SharedPreferences
    private lateinit var timeWindowPrefs: SharedPreferences
    private lateinit var weeklyTimeWindowPrefs: SharedPreferences
    private lateinit var groupsPrefs: SharedPreferences
    private lateinit var groupUsagePrefs: SharedPreferences
    private lateinit var backgroundMediaPrefs: SharedPreferences
    private lateinit var activityBlockerPrefs: SharedPreferences
    private lateinit var securityPrefs: SharedPreferences
    private lateinit var usageWarningPrefs: SharedPreferences
    private lateinit var colorFilterPrefs: SharedPreferences
    private lateinit var embeddedBrowserPrefs: SharedPreferences

    private var screenBlockRules: List<ScreenBlockRule> = emptyList()
    private var embeddedBrowserOptInPackages: Set<String> = emptySet()

    private val windowHierarchyTracker = WindowHierarchyTracker()
    private val activityClassCache = HashMap<String, Boolean>()
    private val browserRestrictionsSupportCache = HashMap<String, Boolean>()
    private var lastScreenBlockElapsedMs = 0L
    private var lastTrustedCooldownToastMs = 0L
    private var lastEmbeddedBrowserScanElapsedMs = 0L
    private var lastEmbeddedBrowserBlockElapsedMs = 0L

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private var usageWarningEnabled: Boolean = UsageWarningSettings.DEFAULT_ENABLED
    private var usageWarningStages: List<UsageAlertStage> = emptyList()

    private var currentWarnKey: String? = null

    private var activeStageId: String? = null

    // Pending release callback for the impulse block, which suspends its whole app list as one unit.
    private var impulseReleaseRunnable: Runnable? = null

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_PACKAGE_ADDED) return
            val packageName = intent.data?.encodedSchemeSpecificPart ?: return
            browserRestrictionsSupportCache.remove(packageName)

            val isUpdate = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            if (!isUpdate) {
                AppRepository.reapplyHiddenIfNeeded(packageName)
            }

            if (AppRepository.isManuallyUnsuspended(packageName)) {
                Timber.d("Package $packageName is manually unsuspended by user, skipping automatic suspension")
                return
            }

            val manager = BrowserRestrictionsManager(applicationContext)
            val isBrowser = manager.isBrowser(packageName)
            val isNonCompliant = NonCompliantBrowsers.isNonCompliant(applicationContext, packageName)

            if (isBrowser || isNonCompliant) {
                val supportsRestrictions = manager.supportsRestrictions(packageName)
                if (supportsRestrictions) {
                    manager.applyRestrictions(installed = true)
                    return
                }

                suspendPackage(packageName, reason = SuspensionReason.UNSUPPORTED_BROWSER)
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
                    handler.removeCallbacks(unlockRetryRunnable)
                    lastForegroundPackage = currentPackage
                    stopTrackingAndSave()
                    currentPackage = null
                    windowHierarchyTracker.reset()
                    evaluateBackgroundMedia()
                }

                Intent.ACTION_SCREEN_ON -> {
                    syncColorFilters()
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

                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> syncColorFilters()
            }
        }
    }

    private val colorFilterObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            syncColorFilters()
        }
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

            timeWindowPrefs, weeklyTimeWindowPrefs -> {
                if (key == currentPackage) {
                    handler.removeCallbacks(blockRunnable)
                    handler.removeCallbacks(windowEndRunnable)
                    currentPackage?.let { startTracking(it) }
                }
                applyPlayingMediaPackages(rawPlayingMediaPackages)
                persistControlledPackages()
            }

            groupsPrefs -> {
                handler.removeCallbacks(blockRunnable)
                handler.removeCallbacks(windowEndRunnable)
                currentPackage?.let { startTracking(it) }
                syncBackgroundMediaMonitor()
                persistControlledPackages()
            }

            backgroundMediaPrefs -> {
                syncBackgroundMediaMonitor()
            }

            activityBlockerPrefs -> {
                if (key == ScreenBlockerRepository.KEY_RULES) {
                    updateScreenBlockRules()
                    persistControlledPackages()
                }
            }

            embeddedBrowserPrefs -> {
                updateEmbeddedBrowserOptInPackages()
            }

            colorFilterPrefs -> {
                syncColorFilters()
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

    private fun updateEmbeddedBrowserOptInPackages() {
        embeddedBrowserOptInPackages = EmbeddedBrowserDetector.getOptInPackages(applicationContext)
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
        screenBlockRules = ScreenBlockerRepository.getRules(applicationContext, forceRefresh = true)
    }

    private val blockRunnable = Runnable {
        executeBlocking()
    }

    private val windowEndRunnable = Runnable {
        executeBlocking(outsideWindow = true)
    }

    private val bgMediaDeadlineRunnable = Runnable {
        evaluateBackgroundMedia()
    }

    private val warnTickRunnable = Runnable {
        tickUsageWarning()
    }

    private val colorFilterSyncRunnable = Runnable {
        syncColorFilters()
    }

    private val nightLightOverlay by lazy { NightLightOverlay(this) }

    private var colorFilterForegroundPackage: String? = null
    private var colorFilterAppliedModes: Set<ColorFilterMode> = emptySet()

    companion object {
        private const val USAGE_WARNING_TICK_INTERVAL_MS = 2000L

        private const val KEY_ACCESSIBILITY_ADDED_DISALLOW_INSTALL_APPS =
            "accessibility_added_disallow_install_apps"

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
        private const val ANDROID_PACKAGE = "android"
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

        /**
         * Stricter than [isAppSwitchWindow]: colour-filter toggles write `Settings.Secure` (e.g.
         * `accessibility_display_daltonizer_enabled`), which triggers a display refresh that can
         * dismiss transient overlays (screenshot UI, IME bars, autofill/clipboard popups). Only real
         * app windows (`TYPE_APPLICATION`, unknown `-1` split-screen halves, or unlisted fullscreen
         * launches from non-keyboard packages) move the colour-filter foreground package; system or
         * accessibility overlays and unlisted non-fullscreen popups preserve the current filter state.
         */
        internal fun isColorFilterSwitchWindow(
            onPrivateDisplay: Boolean,
            windowType: Int?,
            isFullScreen: Boolean,
            isInputMethodPackage: Boolean
        ): Boolean {
            if (onPrivateDisplay) return false
            if (windowType == AccessibilityWindowInfo.TYPE_APPLICATION || windowType == UNKNOWN_WINDOW_TYPE) {
                return !isInputMethodPackage || isFullScreen
            }
            if (windowType == null) return isFullScreen && !isInputMethodPackage
            return false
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
         * of the last unbind) are suspended, installs are blocked and the user is asked to turn the service
         * back on. [onServiceConnected] undoes it. Also applied when a trusted-apps pause can't turn the
         * service back on.
         */
        fun applyDisablePenalty(context: Context) {
            val app = context.applicationContext
            val securityPrefs = app.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            val packages = securityPrefs.getStringSet(KEY_CONTROLLED_PACKAGES, emptySet()).orEmpty()
                .ifEmpty { AccessibilityBootProtection.getControlledPackages(app) }
            suspendPackages(app, packages.toTypedArray(), reason = SuspensionReason.ACCESSIBILITY_DISABLED)

            val dpm = app.getSystemService(DevicePolicyManager::class.java)
            val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
            if (dpm != null && dpm.isDeviceOwnerApp(app.packageName)) {
                val alreadyRestricted = dpm.getUserRestrictions(admin)
                    .getBoolean(UserManager.DISALLOW_INSTALL_APPS)
                if (!alreadyRestricted) {
                    securityPrefs.edit(commit = true) {
                        putBoolean(KEY_ACCESSIBILITY_ADDED_DISALLOW_INSTALL_APPS, true)
                    }
                    dpm.addUserRestriction(admin, UserManager.DISALLOW_INSTALL_APPS)
                }
            }

            app.startActivity(Intent(app, AccessibilityRequestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        private fun suspendPackages(
            context: Context,
            packages: Array<String>,
            suspend: Boolean = true,
            reason: SuspensionReason? = null,
            details: String? = null
        ) {
            val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
            val admin = ComponentName(context, DechainerDeviceAdminReceiver::class.java)
            if (!dpm.isAdminActive(admin)) return

            val eligiblePackages = packages.filter { pkg ->
                if (suspend) {
                    if (AppRepository.shouldBlockSuspension(pkg, reason)) {
                        Timber.d("Skipping automatic installation block ($reason) for $pkg: manually unsuspended by user")
                        false
                    } else {
                        true
                    }
                } else {
                    val manuallySuspended = AppRepository.isManuallySuspended(pkg)
                    if (manuallySuspended) {
                        Timber.d("Skipping automatic un-suspension of $pkg: manually suspended by user")
                    }
                    !manuallySuspended
                }
            }.toTypedArray()

            if (eligiblePackages.isEmpty()) return

            dpm.setPackagesSuspended(admin, eligiblePackages, suspend)
            // Suspension changed outside AppRepository, so the cached AppItem list is now stale.
            // Without this the Apps tab keeps showing the pre-suspension state (e.g. "Suspend" on an
            // app the browser rules just suspended).
            AppRepository.invalidateCache()
            if (suspend && reason != null) {
                eligiblePackages.forEach { pkg ->
                    SuspensionLogRepository.log(context, pkg, reason, details)
                }
            }
        }

        private const val SCREEN_BLOCK_DEBOUNCE_MS = 450L
        private const val EMBEDDED_BROWSER_SCAN_INTERVAL_MS = 500L
        private const val EMBEDDED_BROWSER_BLOCK_DEBOUNCE_MS = 1500L
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true
        instance = WeakReference(this)
        disablingService = false
        CrashLogRepository.recordServiceEvent(applicationContext, "onServiceConnected")

        limitPrefs = getSharedPreferences(AppTimeLimits.PREFS_NAME, MODE_PRIVATE)
        weeklyLimitPrefs = getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, MODE_PRIVATE)
        usagePrefs = getSharedPreferences("internal_usage_stats", MODE_PRIVATE)
        timeWindowPrefs = getSharedPreferences(AppTimeWindows.PREFS_NAME, MODE_PRIVATE)
        weeklyTimeWindowPrefs = getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, MODE_PRIVATE)
        groupsPrefs = getSharedPreferences(AppGroupRepository.PREFS_NAME, MODE_PRIVATE)
        groupUsagePrefs = getSharedPreferences("group_usage_stats", MODE_PRIVATE)
        backgroundMediaPrefs = getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, MODE_PRIVATE)

        val persistedUsageDate = StatsRepository.getLiveUsageDate(applicationContext)
        if (persistedUsageDate != null) {
            lastCheckDate = persistedUsageDate
        } else {
            lastCheckDate = LocalDate.now().toString()
            StatsRepository.setLiveUsageDate(applicationContext, lastCheckDate)
        }
        checkDateReset()
        activityBlockerPrefs = getSharedPreferences(ScreenBlockerRepository.PREFS_NAME, MODE_PRIVATE)
        securityPrefs = getSharedPreferences("security_prefs", MODE_PRIVATE)
        usageWarningPrefs = getSharedPreferences(UsageWarningSettings.PREFS_NAME, MODE_PRIVATE)
        colorFilterPrefs = getSharedPreferences(ColorFilterSettings.PREFS_NAME, MODE_PRIVATE)
        embeddedBrowserPrefs = getSharedPreferences(EmbeddedBrowserDetector.PREFS_NAME, MODE_PRIVATE)
        ColorFilterSettings.migrate(colorFilterPrefs)

        limitPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        weeklyLimitPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        timeWindowPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        weeklyTimeWindowPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        groupsPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        backgroundMediaPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        activityBlockerPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        usageWarningPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        colorFilterPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        embeddedBrowserPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        securityPrefs.registerOnSharedPreferenceChangeListener(prefsListener)

        updateScreenBlockRules()
        updateEmbeddedBrowserOptInPackages()
        updateUsageWarningSettings()

        ColorFilterController.observedUris.forEach {
            contentResolver.registerContentObserver(it, false, colorFilterObserver)
        }
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_INPUT_METHODS), false, inputMethodObserver
        )
        syncColorFilters()

        val blockedPackages = getControlledPackages()
        AccessibilityBootProtection.recordExpectedEnabled(applicationContext, true)
        persistControlledPackages()
        suspendPackages(blockedPackages, false)

        // Must run after the un-suspend above, which would otherwise release a package that is
        // still serving an impulse block or a focus period.
        syncImpulseSuspension()
        FocusMode.sync(applicationContext)
        enforceNonCompliantBrowsers()
        syncNonCompliantBrowsers()

        if (AccessibilityKeepAliveSettings.isEnabled(this)) {
            AccessibilityKeepAliveService.start(this)
        }

        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(this, DechainerDeviceAdminReceiver::class.java)
        if (securityPrefs.getBoolean(KEY_ACCESSIBILITY_ADDED_DISALLOW_INSTALL_APPS, false)) {
            securityPrefs.edit { remove(KEY_ACCESSIBILITY_ADDED_DISALLOW_INSTALL_APPS) }
            if (dpm.isDeviceOwnerApp(packageName) &&
                !PermanentRestrictionsManager.isDpcPermanent(this, UserManager.DISALLOW_INSTALL_APPS)
            ) {
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_APPS)
            }
        }
        ApkUpdateInstaller.restoreUnknownSourcesRestrictionsIfIdle(applicationContext)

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

        if (BuildConfig.DEBUG) {
            val filter = IntentFilter("io.github.warleysr.dechainer.DEBUG_INSTALL")
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    disablingService = true
                    AccessibilityBootProtection.recordExpectedEnabled(context, false)
                    context.getSharedPreferences("security_prefs", MODE_PRIVATE).edit {
                        putBoolean(SecurityManager.DEBUG_AUTO_START_SESSION_KEY, true)
                    }
                    SecurityManager.suspendUnknownSourcesRestrictionForDebugInstall(context)
                    FocusService.stopForDebugInstall(context)
                    AccessibilityKeepAliveService.stopForDebugInstall(context)
                    disableSelf()
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        CrashLogRepository.recordServiceEvent(
            applicationContext,
            "onUnbind (disablingService=$disablingService)"
        )
        unregisterReceiver(packageReceiver)
        unregisterReceiver(screenReceiver)
        limitPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        weeklyLimitPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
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
        colorFilterPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        embeddedBrowserPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        securityPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        contentResolver.unregisterContentObserver(colorFilterObserver)
        contentResolver.unregisterContentObserver(inputMethodObserver)
        handler.removeCallbacks(colorFilterSyncRunnable)
        handler.removeCallbacks(unlockRetryRunnable)
        // Must run after unregistering the observer, or restoring would re-enforce the modes.
        ColorFilterController.release(applicationContext)
        nightLightOverlay.hide()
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

        if (disablingService) {
            AccessibilityKeepAliveService.stop(applicationContext)
        }

        // Saved so a penalty applied while the service is off (or during Direct Boot) covers the same apps.
        persistControlledPackages()
        if (!disablingService && !AccessibilityBootProtection.tryAutoReenable(this)) {
            applyDisablePenalty(this)
        }

        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        CrashLogRepository.recordServiceEvent(applicationContext, "onInterrupt")
        handler.removeCallbacks(blockRunnable)
        handler.removeCallbacks(windowEndRunnable)
        handler.removeCallbacks(warnTickRunnable)
        cancelBackgroundMediaDeadline()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val switchContext = evaluateWindowSwitch(event)
        val isSwitch = switchContext.isAppSwitch
        if (switchContext.isColorFilterSwitch) {
            onColorFilterForegroundChanged(event)
        }
        if (event.packageName == packageName) {
            val className = event.className?.toString()
            if (className != null && (className.startsWith("io.github.warleysr.dechainer.") || className.startsWith(packageName))) {
                stopTrackingAndSave()
                currentPackage = null
                windowHierarchyTracker.reset()
                syncBackgroundMediaMonitor()
                evaluateBackgroundMedia()
            }
            return
        }

        val newPackage = event.packageName?.toString() ?: return
        val className = event.className?.toString() ?: ""
        if (!isSwitch) return

        if (newPackage != currentPackage && handleTrustedAppLaunch(newPackage)) return

        if (newPackage != currentPackage) switchTo(newPackage)

        if (className.isNotBlank()) {
            val isActivity = isActivityClass(newPackage, className)
            val liveWindowIds = getLiveAppWindowIds(newPackage)
            val currentPath = windowHierarchyTracker.onWindowStateChanged(
                packageName = newPackage,
                className = className,
                windowId = event.windowId,
                isActivity = isActivity,
                liveWindowIds = liveWindowIds
            )
            ScreenBlockerRepository.recordPath(applicationContext, newPackage, currentPath)

            val totalMatch = screenBlockRules.firstOrNull { rule ->
                rule.mode == ScreenBlockMode.TOTAL &&
                    ScreenRuleMatcher.matches(rule, newPackage, currentPath)
            }
            if (totalMatch != null) {
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - lastScreenBlockElapsedMs >= SCREEN_BLOCK_DEBOUNCE_MS) {
                    lastScreenBlockElapsedMs = nowMs
                    StatsRepository.recordBlockEvent(
                        applicationContext,
                        BlockEventType.ACTIVITY,
                        newPackage,
                        currentPath.joinToString(" > ")
                    )
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                return
            }
        }
        checkEmbeddedBrowser(newPackage, forceImmediate = true)
    }

    private fun switchTo(newPackage: String) {
        stopTrackingAndSave()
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
        if (pkg in TrustedApps.getPackages(applicationContext) &&
            TrustedAppsPause.cooldownRemainingMillis(applicationContext) > 0
        ) {
            blockTrustedAppDuringCooldown()
            return
        }
        switchTo(pkg)
        setColorFilterForeground(pkg)
        checkEmbeddedBrowser(pkg, forceImmediate = true)
    }

    private fun handleTrustedAppLaunch(pkg: String): Boolean {
        return when (TrustedAppsPause.pauseForApp(applicationContext, pkg)) {
            TrustedAppsPause.Result.STARTED -> true
            TrustedAppsPause.Result.COOLDOWN -> {
                blockTrustedAppDuringCooldown()
                true
            }
            TrustedAppsPause.Result.NOT_ALLOWED -> false
        }
    }

    private fun blockTrustedAppDuringCooldown() {
        performGlobalAction(GLOBAL_ACTION_HOME)
        val now = SystemClock.elapsedRealtime()
        if (now - lastTrustedCooldownToastMs >= 1500L) {
            lastTrustedCooldownToastMs = now
            val seconds = (TrustedAppsPause.cooldownRemainingMillis(applicationContext) + 999) / 1000
            handler.post {
                Toast.makeText(
                    applicationContext,
                    getString(R.string.trusted_apps_cooldown_active, seconds),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private data class WindowSwitchContext(
        val isAppSwitch: Boolean,
        val isColorFilterSwitch: Boolean
    )

    /** Evaluates whether [event] is an app switch for app tracking and (more strictly) for colour filters. */
    private fun evaluateWindowSwitch(event: AccessibilityEvent): WindowSwitchContext {
        val pkg = event.packageName?.toString() ?: return WindowSwitchContext(false, false)
        if (pkg == SYSTEM_UI_PACKAGE) return WindowSwitchContext(false, false)
        val displayId = eventDisplayId(event)
        val onPrivateDisplay = isPrivateDisplay(displayId)
        val window = if (onPrivateDisplay) null else windowOnDisplay(displayId, event.windowId)
        val isKeyboard = pkg in enabledInputMethodPackages()
        val appSwitch = isAppSwitchWindow(onPrivateDisplay, window?.type, window?.isFocused == true, isKeyboard)
        val colorFilterSwitch = appSwitch &&
            pkg != ANDROID_PACKAGE &&
            isColorFilterSwitchWindow(onPrivateDisplay, window?.type, event.isFullScreen, isKeyboard)
        if (!appSwitch) {
            Timber.d(
                "Ignoring window change from $pkg (display=$displayId, private=$onPrivateDisplay, " +
                    "windowType=${window?.type}, focused=${window?.isFocused}, keyboard=$isKeyboard)"
            )
        } else if (!colorFilterSwitch) {
            Timber.d(
                "Preserving colour filter state on transient window from $pkg " +
                    "(windowType=${window?.type}, fullScreen=${event.isFullScreen}, keyboard=$isKeyboard)"
            )
        }
        return WindowSwitchContext(appSwitch, colorFilterSwitch)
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

    private fun enforceNonCompliantBrowsers() {
        val packages = NonCompliantBrowsers.getPackages(applicationContext)
        if (packages.isEmpty()) return

        val toSuspend = packages.filter { pkg ->
            val installed = runCatching { packageManager.getPackageInfo(pkg, 0) }.isSuccess
            installed &&
                !DeviceAdmin.isPackageSuspended(pkg, ifUnreadable = true) &&
                !AppRepository.isManuallyUnsuspended(pkg)
        }
        if (toSuspend.isNotEmpty()) {
            suspendPackages(toSuspend.toTypedArray(), reason = SuspensionReason.UNSUPPORTED_BROWSER)
        }
    }

    private fun syncNonCompliantBrowsers() {
        serviceScope.launch(Dispatchers.IO) {
            val result = NonCompliantBrowsers.syncIfNeeded(applicationContext)
            if (result is NonCompliantBrowsers.SyncResult.Updated) {
                withContext(Dispatchers.Main) {
                    browserRestrictionsSupportCache.clear()
                    enforceNonCompliantBrowsers()
                }
            }
        }
    }

    private fun supportsBrowserRestrictionsCached(pkg: String): Boolean {
        browserRestrictionsSupportCache[pkg]?.let { return it }
        val supported = BrowserRestrictionsManager(applicationContext).supportsRestrictions(pkg)
        if (browserRestrictionsSupportCache.size > 200) browserRestrictionsSupportCache.clear()
        browserRestrictionsSupportCache[pkg] = supported
        return supported
    }

    private fun checkEmbeddedBrowser(pkg: String, forceImmediate: Boolean = false) {
        if (!EmbeddedBrowserDetector.isOptedIn(pkg, embeddedBrowserOptInPackages)) return
        if (pkg == packageName || EmbeddedBrowserDetector.isExemptPackage(pkg)) return
        if (supportsBrowserRestrictionsCached(pkg)) return
        if (AppRepository.isManuallyUnsuspended(pkg)) return

        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastEmbeddedBrowserBlockElapsedMs < EMBEDDED_BROWSER_BLOCK_DEBOUNCE_MS) return
        if (!forceImmediate && nowMs - lastEmbeddedBrowserScanElapsedMs < EMBEDDED_BROWSER_SCAN_INTERVAL_MS) return
        lastEmbeddedBrowserScanElapsedMs = nowMs

        val root = rootInActiveWindow ?: return
        val result = try {
            if (root.packageName?.toString() != pkg) null
            else EmbeddedBrowserDetector.detectIfOptedIn(pkg, root, embeddedBrowserOptInPackages)
        } finally {
            root.recycle()
        } ?: return

        lastEmbeddedBrowserBlockElapsedMs = nowMs
        Timber.d(
            "Embedded browser detected in $pkg (signal=${result.signal}, host=${result.detectedHost})"
        )
        suspendPackage(pkg, reason = SuspensionReason.UNSUPPORTED_BROWSER, details = result.detectedHost)
        showEmbeddedBrowserBlockedActivity(result.detectedHost)
    }

    private fun showEmbeddedBrowserBlockedActivity(detectedHost: String?) {
        serviceScope.launch {
            withContext(Dispatchers.Main) {
                val intent = Intent(
                    this@DechainerAccessibilityService, EmbeddedBrowserBlockedActivity::class.java
                ).apply {
                    flags = FLAG_ACTIVITY_NEW_TASK
                    if (!detectedHost.isNullOrBlank()) {
                        putExtra(EmbeddedBrowserBlockedActivity.EXTRA_HOST, detectedHost)
                    }
                }
                startActivity(intent)
            }
        }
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
        val dropped = (alreadySuspended - targets).filterNot { FocusMode.isHolding(ctx, it) }
        if (dropped.isNotEmpty()) suspendPackages(dropped.toTypedArray(), false)

        suspendPackages(targets.toTypedArray(), true, reason = SuspensionReason.IMPULSE_LOCK)
        SecurityManager.setActiveImpulseSuspension(ctx, targets)

        impulseReleaseRunnable?.let { handler.removeCallbacks(it) }
        val release = Runnable {
            impulseReleaseRunnable = null
            releaseImpulseSuspension()
        }
        impulseReleaseRunnable = release
        handler.postDelayed(release, remaining)
        Timber.d("Impulse block: suspended ${targets.size} app(s) for ${remaining}ms")
    }

    private fun releaseImpulseSuspension() {
        impulseReleaseRunnable?.let { handler.removeCallbacks(it) }
        impulseReleaseRunnable = null

        val ctx = applicationContext
        val suspended = SecurityManager.getActiveImpulseSuspension(ctx)
        if (suspended.isEmpty()) return

        // A package can be serving a focus period at the same time;
        // releasing it here would cut that one short, so those are left alone for their own timer to lift.
        val releasable = suspended.filterNot { FocusMode.isHolding(ctx, it) }
        if (releasable.isNotEmpty()) suspendPackages(releasable.toTypedArray(), false)

        SecurityManager.clearActiveImpulseSuspension(ctx)
        Timber.d("Impulse block: released ${releasable.size} app(s)")
    }

    private fun isHeldByOtherBlock(pkg: String): Boolean {
        val ctx = applicationContext
        return pkg in SecurityManager.getActiveImpulseSuspension(ctx) || FocusMode.isHolding(ctx, pkg)
    }

    private fun syncColorFilters() {
        handler.removeCallbacks(colorFilterSyncRunnable)

        val modes = ColorFilterSettings.modesToApply(colorFilterPrefs, colorFilterForegroundPackage)
        colorFilterAppliedModes = modes
        if (modes.isNotEmpty()) {
            ColorFilterController.enforce(applicationContext, ColorFilterController.targetsFor(colorFilterPrefs, modes))
        } else {
            ColorFilterController.release(applicationContext)
        }

        val overlayNightLight = !ColorFilterController.platformNightLight && ColorFilterMode.NIGHT_LIGHT in modes
        if (overlayNightLight) {
            nightLightOverlay.show(
                ColorFilterSettings.nightLightTemperature(colorFilterPrefs),
                ColorFilterSettings.nightLightIntensity(colorFilterPrefs)
            )
        } else {
            nightLightOverlay.hide()
        }

        if (!ColorFilterSettings.isEnabled(colorFilterPrefs)) return
        val delay = ColorFilterSettings.millisUntilNextBoundary(ColorFilterSettings.scheduledWindows(colorFilterPrefs))
            ?: return
        handler.postDelayed(colorFilterSyncRunnable, delay)
    }

    // Kept apart from currentPackage, which skips Déchaîner's own screens and is cleared when an app gets blocked.
    private fun onColorFilterForegroundChanged(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        val className = event.className?.toString() ?: return
        // System UI, framework dialogs, keyboards and transient overlays are already filtered out.
        // Our own overlays (e.g. night light) aren't a screen the user switched to.
        if (pkg == packageName && !className.startsWith("io.github.warleysr.dechainer.") && !className.startsWith(packageName)) return
        // Swiping up to Recents shifts focus to the launcher; preserve the current filter state
        // so the display refresh doesn't dismiss the screenshot UI.
        if (homeScreenDetector.isRecents(event) { rootInActiveWindow }) {
            Timber.d("Preserving colour filter state during Recents from $pkg")
            return
        }
        setColorFilterForeground(pkg)
    }

    private fun setColorFilterForeground(pkg: String) {
        if (pkg == colorFilterForegroundPackage) return

        colorFilterForegroundPackage = pkg
        if (!ColorFilterSettings.dependsOnForegroundApp(colorFilterPrefs)) return
        val modes = ColorFilterSettings.modesToApply(colorFilterPrefs, pkg)
        if (modes != colorFilterAppliedModes) syncColorFilters()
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
     * Briefly toggles suspension on [pkg] without logging so Android tears down any active
     * windows (including floating/split-screen windows) while keeping the app available on the launcher.
     */
    private fun pulseSuspension(pkg: String) {
        if (isHeldByOtherBlock(pkg) ||
            AppRepository.isManuallySuspended(pkg)
        ) {
            return
        }
        suspendPackage(pkg)
        suspendPackage(pkg, suspend = false)
    }

    private fun persistControlledPackages() {
        val packages = getControlledPackages().toSet()
        securityPrefs.edit(commit = true) { putStringSet(KEY_CONTROLLED_PACKAGES, packages) }
        AccessibilityBootProtection.updateControlledPackages(applicationContext, packages)
    }

    private fun getControlledPackages(): Array<String> {
        val restrictedGroupPackages = AppGroupRepository.getGroups()
            .filter { it.timeLimit.isSet || it.timeWindows.isNotEmpty() }
            .flatMap { it.packageNames }
        val screenRulePackages = screenBlockRules
            .mapNotNull { it.packageName.takeIf { pkg -> pkg.isNotBlank() } }

        return screenRulePackages
            .union(limitPrefs.all.keys)
            .union(weeklyLimitPrefs.all.keys)
            .union(timeWindowPrefs.all.keys)
            .union(weeklyTimeWindowPrefs.all.keys)
            .union(restrictedGroupPackages)
            .toTypedArray()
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

        if (config.appLimitMinutes <= 0 && config.groupLimitMinutes <= 0) return

        var appRemaining: Long? = null
        var groupRemaining: Long? = null
        var limitReached = false

        if (config.appLimitMinutes > 0) {
            val remaining = TimeUnit.MINUTES.toMillis(config.appLimitMinutes.toLong()) - usagePrefs.getLong(pkg, 0L)
            if (remaining <= 0) limitReached = true else appRemaining = remaining
        }

        if (config.group != null && config.groupLimitMinutes > 0) {
            val remaining = TimeUnit.MINUTES.toMillis(config.groupLimitMinutes.toLong()) -
                groupUsagePrefs.getLong(config.group.id, 0L)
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
    }

    private fun scheduleUsageWarning(pkg: String, config: TrackingConfig, appRemaining: Long?, groupRemaining: Long?) {
        currentWarnKey = null
        activeStageId = null
        if (!usageWarningEnabled || usageWarningStages.isEmpty()) return

        val useGroup = groupRemaining != null && config.group != null &&
            (appRemaining == null || groupRemaining < appRemaining)
        val key = when {
            useGroup -> config.group!!.id
            appRemaining != null -> pkg
            else -> return
        }
        val remaining = if (useGroup) groupRemaining!! else appRemaining!!

        currentWarnKey = key

        val farthestMillis = stageMillis(usageWarningStages.first())
        if (remaining > farthestMillis) {
            Timber.d("UsageWarning: schedule($key) - outside every stage, entering farthest in ${remaining - farthestMillis}ms")
            handler.postDelayed(warnTickRunnable, remaining - farthestMillis)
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
        val isGroupKey = config.group?.id == key

        val remaining = when {
            isGroupKey && config.groupLimitMinutes > 0 -> {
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
        Timber.d("UsageWarning: tick($key) pkg=$pkg remaining=${remaining}ms")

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
                applicationContext, key, enteredStage, displayName, remaining, barMillis
            )
        }

        handler.postDelayed(warnTickRunnable, USAGE_WARNING_TICK_INTERVAL_MS)
    }

    private fun appLabel(pkg: String): String = try {
        packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager).toString()
    } catch (e: Exception) {
        pkg
    }

    private fun stopTrackingAndSave() {
        handler.removeCallbacks(blockRunnable)
        handler.removeCallbacks(windowEndRunnable)
        handler.removeCallbacks(warnTickRunnable)
        if (currentPackage == null) return

        synchronized(usageLock) {
            val delta = usageTracker.setForeground(null, SystemClock.elapsedRealtime()) { p ->
                AppGroupRepository.getGroupForPackage(p)?.id
            }
            persistUsageDelta(delta)
        }
    }

    private fun persistUsageDelta(delta: ActiveUsageTracker.UsageDelta) {
        if (delta.isEmpty) return
        var appUsageUpdated = false
        delta.activePackages.forEach { pkg ->
            val config = trackingConfigFor(pkg)
            val hasIndividualLimit = config.appLimitMinutes > 0
            val hasGroupLimit = config.group != null && config.groupLimitMinutes > 0
            if (hasIndividualLimit || hasGroupLimit) {
                usagePrefs.edit { putLong(pkg, usagePrefs.getLong(pkg, 0L) + delta.elapsedMs) }
                appUsageUpdated = true
            }
        }
        if (appUsageUpdated) {
            StatsRepository.setLiveUsageDate(applicationContext, lastCheckDate)
            val appUsageMap = usagePrefs.all.mapNotNull { (p, v) ->
                (v as? Long)?.takeIf { it > 0L }?.let { p to it }
            }.toMap()
            StatsRepository.updateDailyUsage(
                applicationContext,
                lastCheckDate,
                appUsageMap.values.sum(),
                appUsageMap
            )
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
                    usagePrefs.getLong(pkg, 0L)
                if (remaining <= 0L) limitReached = true else appRemaining = remaining
            }

            if (config.group != null && config.groupLimitMinutes > 0) {
                val remaining = TimeUnit.MINUTES.toMillis(config.groupLimitMinutes.toLong()) -
                    groupUsagePrefs.getLong(config.group.id, 0L)
                if (remaining <= 0L) limitReached = true else groupRemaining = remaining
            }

            if (limitReached) {
                executeBackgroundMediaBlocking(pkg, outsideWindow = false)
                continue
            }

            val pkgDeadline = listOfNotNull(appRemaining, groupRemaining, windowRemainingMs).minOrNull()
            if (pkgDeadline != null) {
                earliestDeadlineMs = if (earliestDeadlineMs == null) pkgDeadline else minOf(earliestDeadlineMs, pkgDeadline)
            }
        }

        earliestDeadlineMs?.let { scheduleBackgroundMediaDeadline(it) }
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
        pulseSuspension(pkg)

        if (!outsideWindow) {
            usageWarningStages.forEach { stage ->
                UsageWarningNotifier.cancel(applicationContext, pkg, stage.id)
                config.group?.let { UsageWarningNotifier.cancel(applicationContext, it.id, stage.id) }
            }
        }
    }

    private fun scheduleBackgroundMediaDeadline(delayMs: Long) {
        val safeDelay = delayMs.coerceAtLeast(500L)
        handler.postDelayed(bgMediaDeadlineRunnable, safeDelay)
        val alarmManager = getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = SystemClock.elapsedRealtime() + safeDelay
        val pendingIntent = bgMediaDeadlinePendingIntent()
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
        if (canExact) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
        } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
        }
    }

    private fun cancelBackgroundMediaDeadline() {
        handler.removeCallbacks(bgMediaDeadlineRunnable)
        val alarmManager = getSystemService(AlarmManager::class.java) ?: return
        alarmManager.cancel(bgMediaDeadlinePendingIntent())
    }

    private fun bgMediaDeadlinePendingIntent(): PendingIntent =
        PendingIntent.getBroadcast(
            applicationContext,
            BG_MEDIA_DEADLINE_REQUEST_CODE,
            Intent(applicationContext, BackgroundMediaDeadlineReceiver::class.java)
                .setAction(BackgroundMediaDeadlineReceiver.ACTION_DEADLINE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun executeBlocking(outsideWindow: Boolean = false) {
        val pkg = currentPackage ?: return
        val config = trackingConfigFor(pkg)

        stopTrackingAndSave()
        currentPackage = null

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
        pulseSuspension(pkg)

        if (!outsideWindow) {
            usageWarningStages.forEach { stage ->
                UsageWarningNotifier.cancel(applicationContext, pkg, stage.id)
                config.group?.let { UsageWarningNotifier.cancel(applicationContext, it.id, stage.id) }
            }
        }

        val individualAppName = appLabel(pkg)

        // For a plain limit block, name and blame whichever cap actually ran out: the app's own,
        // or (when both are exhausted) the shared group cap, since that's the one still binding.
        var displayName = individualAppName
        var displayLimit = config.appLimitMinutes
        if (!outsideWindow && config.group != null && config.groupLimitMinutes > 0) {
            val groupReached = groupUsagePrefs.getLong(config.group.id, 0L) >=
                TimeUnit.MINUTES.toMillis(config.groupLimitMinutes.toLong())
            val appReached = config.appLimitMinutes > 0 &&
                usagePrefs.getLong(pkg, 0L) >= TimeUnit.MINUTES.toMillis(config.appLimitMinutes.toLong())
            if (groupReached && !appReached) {
                displayName = config.group.name
                displayLimit = config.groupLimitMinutes
            }
        }

        val activityClass = if (outsideWindow) OutsideTimeWindowActivity::class.java else TimeUpActivity::class.java

        val intent = Intent(this, activityClass).apply {
            flags = FLAG_ACTIVITY_NEW_TASK
            putExtra("appName", displayName)
        }

        if (outsideWindow) {
            intent.putStringArrayListExtra("windows", ArrayList(config.windows.map { it.formatted() }))
        } else {
            intent.putExtra("limit", displayLimit)
        }

        startActivity(intent)
    }

    private fun currentMinuteOfDay(): Int {
        val now = LocalTime.now()
        return now.hour * 60 + now.minute
    }
    
    
    private fun checkDateReset() {
        val today = LocalDate.now().toString()
        if (today != lastCheckDate) {
            synchronized(usageLock) {
                val delta = usageTracker.flush(SystemClock.elapsedRealtime()) { p ->
                    AppGroupRepository.getGroupForPackage(p)?.id
                }
                persistUsageDelta(delta)
            }
            val previousAppUsage = usagePrefs.all.mapNotNull { (p, v) ->
                (v as? Long)?.takeIf { it > 0L }?.let { p to it }
            }.toMap()
            val previousTotal = previousAppUsage.values.sum()
            if (previousTotal > 0L) {
                StatsRepository.updateDailyUsage(
                    applicationContext,
                    lastCheckDate,
                    previousTotal,
                    previousAppUsage
                )
            }
            usagePrefs.edit { clear() }
            groupUsagePrefs.edit { clear() }
            cancelActiveUsageWarning()
            activeStageId = null
            UsageWarningNotifier.resetAll(applicationContext)
            lastCheckDate = today
            StatsRepository.setLiveUsageDate(applicationContext, today)
            syncNonCompliantBrowsers()
        }
    }

}
