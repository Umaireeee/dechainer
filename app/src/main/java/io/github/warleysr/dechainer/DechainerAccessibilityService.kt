package io.github.warleysr.dechainer

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_ACTIVITY_NEW_TASK
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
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
import io.github.warleysr.dechainer.data.AutoQuarantineManager
import io.github.warleysr.dechainer.data.BrowserRestrictionsManager
import io.github.warleysr.dechainer.data.ColorFilterController
import io.github.warleysr.dechainer.data.ColorFilterSettings
import io.github.warleysr.dechainer.data.CrashLogRepository
import io.github.warleysr.dechainer.data.DeviceAdmin
import io.github.warleysr.dechainer.data.FocusMode
import io.github.warleysr.dechainer.data.NonCompliantBrowsers
import io.github.warleysr.dechainer.data.PermanentRestrictionsManager
import io.github.warleysr.dechainer.data.ScreenBlockerRepository
import io.github.warleysr.dechainer.data.StatsRepository
import io.github.warleysr.dechainer.data.SuspensionLogRepository
import io.github.warleysr.dechainer.data.TrustedApps
import io.github.warleysr.dechainer.data.TrustedAppsPause
import io.github.warleysr.dechainer.data.UsageLimitEngine
import io.github.warleysr.dechainer.models.BlockEventType
import io.github.warleysr.dechainer.models.ColorFilterMode
import io.github.warleysr.dechainer.models.ScreenBlockMode
import io.github.warleysr.dechainer.models.ScreenBlockRule
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.models.TimeWindow
import io.github.warleysr.dechainer.notifications.AccessibilityKeepAliveService
import io.github.warleysr.dechainer.notifications.BackgroundMediaMonitor
import io.github.warleysr.dechainer.notifications.FocusService
import io.github.warleysr.dechainer.notifications.MediaSessionMonitorService
import io.github.warleysr.dechainer.security.NotificationListenerWatchdog
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.security.ShortcutScrubber
import io.github.warleysr.dechainer.utils.EmbeddedBrowserDetector
import io.github.warleysr.dechainer.utils.HomeScreenDetector
import io.github.warleysr.dechainer.utils.NightLightOverlay
import io.github.warleysr.dechainer.utils.ScreenRuleMatcher
import io.github.warleysr.dechainer.utils.UsageAccess
import io.github.warleysr.dechainer.utils.WindowHierarchyTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("AccessibilityPolicy")
class DechainerAccessibilityService : AccessibilityService() {

    private data class BlockedPackageRules(
        val blockEntireApp: Boolean = false,
        val blockedLeafClasses: Set<String> = emptySet(),
        val pathRules: List<ScreenBlockRule> = emptyList()
    )

    private val handler = Handler(Looper.getMainLooper())
    private var ioThread: HandlerThread? = null
    private lateinit var ioHandler: Handler

    @Volatile
    private var currentPackage: String? = null
    private var lastForegroundPackage: String? = null

    private var backgroundMediaMonitor: BackgroundMediaMonitor? = null
    @Volatile
    private var rawPlayingMediaPackages: Set<String> = emptySet()

    private val homeScreenDetector by lazy { HomeScreenDetector(this) }
    private val nightLightOverlay by lazy { NightLightOverlay(this) }

    private lateinit var limitPrefs: SharedPreferences
    private lateinit var weeklyLimitPrefs: SharedPreferences
    private lateinit var timeWindowPrefs: SharedPreferences
    private lateinit var weeklyTimeWindowPrefs: SharedPreferences
    private lateinit var groupsPrefs: SharedPreferences
    private lateinit var backgroundMediaPrefs: SharedPreferences
    private lateinit var activityBlockerPrefs: SharedPreferences
    private lateinit var securityPrefs: SharedPreferences
    private lateinit var colorFilterPrefs: SharedPreferences
    private lateinit var embeddedBrowserPrefs: SharedPreferences
    private lateinit var autoQuarantinePrefs: SharedPreferences
    private lateinit var trustedAppsPrefs: SharedPreferences

    // O(1) in-memory hot-path caches (reloaded only on rule/pref/state changes, never per-event).
    @Volatile
    private var blockedActivitiesMap: Map<String, BlockedPackageRules> = emptyMap()
    @Volatile
    private var legacyBlockedClasses: Set<String> = emptySet()
    @Volatile
    private var quarantinedOrUnknownPackages: Set<String> = emptySet()
    @Volatile
    private var knownInstalledPackages: Set<String> = emptySet()
    @Volatile
    private var autoQuarantineEnabled: Boolean = false
    @Volatile
    private var suspendOemStoresEnabled: Boolean = false
    @Volatile
    private var optInEmbeddedBrowserPackages: Set<String> = emptySet()
    @Volatile
    private var trustedAppPackages: Set<String> = emptySet()
    @Volatile
    private var trackedLimitPackages: Set<String> = emptySet()
    @Volatile
    private var colorFilterDependsOnForeground: Boolean = false

    private val windowHierarchyTracker = WindowHierarchyTracker()
    private val activityClassCache = ConcurrentHashMap<String, Boolean>()
    private val nonSystemPackageCache = HashMap<String, Boolean>()
    private val browserRestrictionsSupportCache = HashMap<String, Boolean>()
    private val windowPackageClassMap = ConcurrentHashMap<Int, Pair<String, String>>()
    private val seenHierarchyPaths = HashSet<String>()
    private val activeMicroPulses = HashMap<String, Runnable>()

    private var lastScreenBlockElapsedMs = 0L
    private var lastTrustedCooldownToastMs = 0L
    private var lastEmbeddedBrowserScanElapsedMs = 0L
    private var lastEmbeddedBrowserBlockElapsedMs = 0L

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var impulseReleaseRunnable: Runnable? = null
    private var shortcutObserver: ContentObserver? = null

    private var colorFilterForegroundPackage: String? = null
    private var colorFilterAppliedModes: Set<ColorFilterMode> = emptySet()

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val packageName = intent.data?.encodedSchemeSpecificPart ?: return

            if (action == Intent.ACTION_PACKAGE_FULLY_REMOVED) {
                nonSystemPackageCache.remove(packageName)
                browserRestrictionsSupportCache.remove(packageName)
                AutoQuarantineManager.onPackageFullyRemoved(applicationContext, packageName)
                return
            }
            if (action != Intent.ACTION_PACKAGE_ADDED) return

            browserRestrictionsSupportCache.remove(packageName)
            nonSystemPackageCache.remove(packageName)

            val isUpdate = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            if (!isUpdate) {
                AppRepository.reapplyHiddenIfNeeded(packageName)
            }

            val quarantineAction = AutoQuarantineManager.onPackageAdded(applicationContext, packageName, isUpdate)
            reloadQuarantineState()
            if (quarantineAction == AutoQuarantineManager.InstallAction.QUARANTINED ||
                quarantineAction == AutoQuarantineManager.InstallAction.OEM_STORE_SUSPENDED
            ) {
                return
            }

            if (AppRepository.isManuallyUnsuspended(packageName)) {
                Timber.d("Package $packageName is manually unsuspended by user, skipping browser suspension")
                return
            }

            val manager = BrowserRestrictionsManager(applicationContext)
            if (manager.isBravePolicyEnabled()) {
                manager.applyBraveHardening()
                return
            }

            val isBrowser = manager.isBrowser(packageName)
            val isNonCompliant = NonCompliantBrowsers.isNonCompliant(applicationContext, packageName)
            if (isBrowser || isNonCompliant) {
                if (manager.supportsRestrictions(packageName)) {
                    manager.applyRestrictions(installed = true)
                    return
                }
                suspendPackage(packageName, reason = SuspensionReason.UNSUPPORTED_BROWSER)
            }
        }
    }

    private val unlockRetryRunnable = Runnable { if (currentPackage == null) trackAppAlreadyInFront() }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    handler.removeCallbacks(unlockRetryRunnable)
                    lastForegroundPackage = currentPackage
                    currentPackage = null
                    windowHierarchyTracker.reset()
                    if (!UsageAccess.isGranted(applicationContext)) {
                        UsageLimitEngine.setForegroundFallback(null, applicationContext)
                    }
                    ioHandler.post { evaluateUsageLimits() }
                }

                Intent.ACTION_SCREEN_ON -> {
                    syncColorFilters()
                    lastForegroundPackage?.let { pkg ->
                        currentPackage = pkg
                        if (!UsageAccess.isGranted(applicationContext)) {
                            UsageLimitEngine.setForegroundFallback(pkg, applicationContext)
                        }
                        if (pkg in trackedLimitPackages || rawPlayingMediaPackages.isNotEmpty()) {
                            ioHandler.post { evaluateUsageLimits() }
                        }
                    }
                }

                Intent.ACTION_USER_PRESENT -> {
                    if (currentPackage == null) {
                        handler.removeCallbacks(unlockRetryRunnable)
                        trackAppAlreadyInFront()
                        handler.postDelayed(unlockRetryRunnable, UNLOCK_RETRY_MS)
                    }
                }

                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> {
                    syncColorFilters()
                    ioHandler.post { evaluateUsageLimits() }
                }
            }
        }
    }

    private val colorFilterObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            syncColorFilters()
        }
    }

    @Volatile
    private var inputMethodPackages: Set<String>? = null

    private val inputMethodObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            inputMethodPackages = null
        }
    }

    private val colorFilterSyncRunnable = Runnable { syncColorFilters() }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        when (prefs) {
            limitPrefs, weeklyLimitPrefs, timeWindowPrefs, weeklyTimeWindowPrefs, groupsPrefs -> {
                reloadTrustedAndTrackedSets()
                syncBackgroundMediaMonitor()
                persistControlledPackages()
                ioHandler.post { evaluateUsageLimits() }
            }

            backgroundMediaPrefs -> {
                reloadTrustedAndTrackedSets()
                syncBackgroundMediaMonitor()
                ioHandler.post { evaluateUsageLimits() }
            }

            activityBlockerPrefs -> {
                if (key == ScreenBlockerRepository.KEY_RULES) {
                    reloadScreenBlockRules()
                    persistControlledPackages()
                }
            }

            embeddedBrowserPrefs -> reloadEmbeddedBrowserOptInPackages()

            colorFilterPrefs -> {
                reloadColorFilterDependency()
                syncColorFilters()
            }

            securityPrefs -> {
                if (key == "impulse_block_active") syncImpulseSuspension()
            }

            autoQuarantinePrefs -> reloadQuarantineState()

            trustedAppsPrefs -> reloadTrustedAndTrackedSets()
        }
    }

    companion object {
        private const val KEY_ACCESSIBILITY_ADDED_DISALLOW_INSTALL_APPS =
            "accessibility_added_disallow_install_apps"
        private const val KEY_CONTROLLED_PACKAGES = "accessibility_controlled_packages"
        private const val MICRO_PULSE_DURATION_MS = 4_000L
        private const val SCREEN_BLOCK_DEBOUNCE_MS = 450L
        private const val EMBEDDED_BROWSER_SCAN_INTERVAL_MS = 500L
        private const val EMBEDDED_BROWSER_BLOCK_DEBOUNCE_MS = 1500L
        private const val UNLOCK_RETRY_MS = 1000L
        private const val MAX_SEEN_HIERARCHY_PATHS = 1024

        const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val ANDROID_PACKAGE = "android"
        private const val UNKNOWN_WINDOW_TYPE = -1

        private val NON_APP_WINDOW_TYPES = setOf(
            AccessibilityWindowInfo.TYPE_SYSTEM,
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
        )

        var isRunning by mutableStateOf(false)
            private set

        var disablingService = false
            private set

        @Volatile
        private var instance: WeakReference<DechainerAccessibilityService>? = null

        fun onBackgroundMediaDeadline() {
            val service = instance?.get()
            if (service != null) {
                service.ioHandler.post { service.evaluateUsageLimits() }
            } else {
                UsageLimitEngine.onDeadlineAlarm(DechainerApplication.getInstance())
            }
        }

        fun syncBackgroundMedia() {
            instance?.get()?.let { service ->
                service.handler.post {
                    service.reloadTrustedAndTrackedSets()
                    service.syncBackgroundMediaMonitor()
                    service.ioHandler.post { service.evaluateUsageLimits() }
                }
            }
        }

        fun getAppUsageMillis(context: Context, packageName: String): Long =
            UsageLimitEngine.getAppUsageMillis(context, packageName)

        fun getGroupUsageMillis(context: Context, groupId: String, packageNames: Set<String>): Long =
            UsageLimitEngine.getGroupUsageMillis(context, groupId, packageNames)

        fun prepareServiceDisable() {
            disablingService = true
        }

        /** Undoes [prepareServiceDisable] when the disable didn't happen, so a later one is punished again. */
        fun cancelServiceDisable() {
            disablingService = false
        }

        fun isServiceEnabled(context: Context): Boolean {
            val service = ComponentName(context, DechainerAccessibilityService::class.java)
            return Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        fun hasSecureSettingsPermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

        /** Packages with an app window on the default display; empty while the service isn't running. */
        fun visibleAppPackages(): Set<String> = runCatching {
            instance?.get()?.windows.orEmpty()
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.displayId == Display.DEFAULT_DISPLAY }
                .mapNotNullTo(mutableSetOf()) { w ->
                    w.root?.let { root ->
                        try {
                            root.packageName?.toString()
                        } finally {
                            root.recycle()
                        }
                    }
                }
        }.getOrDefault(emptySet())

        private fun enabledServices(context: Context): List<String> =
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty().split(':').filter { it.isNotBlank() }

        /** Whether this service is in the system's enabled list (it may not be bound yet). */
        fun isEnabledInSettings(context: Context): Boolean {
            val self = ComponentName(context, DechainerAccessibilityService::class.java)
            return enabledServices(context).any { ComponentName.unflattenFromString(it) == self }
        }

        /** Whether the master accessibility toggle (`Settings.Secure.ACCESSIBILITY_ENABLED`) is 1. */
        fun isAccessibilityMasterEnabled(context: Context): Boolean =
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1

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

        fun applyDisablePenalty(context: Context) {
            val app = context.applicationContext
            val securityPrefs = app.getSharedPreferences("security_prefs", MODE_PRIVATE)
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

            app.startActivity(Intent(app, AccessibilityRequestActivity::class.java).addFlags(FLAG_ACTIVITY_NEW_TASK))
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
                    !AppRepository.shouldBlockSuspension(pkg, reason)
                } else {
                    !AppRepository.isManuallySuspended(pkg)
                }
            }.toTypedArray()

            if (eligiblePackages.isEmpty()) return

            dpm.setPackagesSuspended(admin, eligiblePackages, suspend)
            AppRepository.invalidateCache()
            if (suspend && reason != null) {
                eligiblePackages.forEach { pkg ->
                    SuspensionLogRepository.log(context, pkg, reason, details)
                }
            }
        }

        internal fun isAppSwitchWindow(
            onPrivateDisplay: Boolean,
            windowType: Int?,
            windowFocused: Boolean,
            isInputMethodPackage: Boolean
        ): Boolean {
            if (onPrivateDisplay || windowType == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return false
            if (isInputMethodPackage && windowType == null) return false
            return windowFocused || windowType !in NON_APP_WINDOW_TYPES
        }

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

        internal fun isPrivateDisplay(displayId: Int, flags: () -> Int?): Boolean {
            if (displayId == Display.DEFAULT_DISPLAY || displayId == Display.INVALID_DISPLAY) return false
            val displayFlags = flags() ?: return true
            return displayFlags and Display.FLAG_PRIVATE != 0
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true
        instance = WeakReference(this)
        disablingService = false
        ioThread = HandlerThread("fg-a11y-io").apply { start() }
        ioHandler = Handler(ioThread!!.looper)
        CrashLogRepository.recordServiceEvent(applicationContext, "onServiceConnected")

        limitPrefs = getSharedPreferences(AppTimeLimits.PREFS_NAME, MODE_PRIVATE)
        weeklyLimitPrefs = getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, MODE_PRIVATE)
        timeWindowPrefs = getSharedPreferences(AppTimeWindows.PREFS_NAME, MODE_PRIVATE)
        weeklyTimeWindowPrefs = getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, MODE_PRIVATE)
        groupsPrefs = getSharedPreferences(AppGroupRepository.PREFS_NAME, MODE_PRIVATE)
        backgroundMediaPrefs = getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, MODE_PRIVATE)
        activityBlockerPrefs = getSharedPreferences(ScreenBlockerRepository.PREFS_NAME, MODE_PRIVATE)
        securityPrefs = getSharedPreferences("security_prefs", MODE_PRIVATE)
        colorFilterPrefs = getSharedPreferences(ColorFilterSettings.PREFS_NAME, MODE_PRIVATE)
        embeddedBrowserPrefs = getSharedPreferences(EmbeddedBrowserDetector.PREFS_NAME, MODE_PRIVATE)
        autoQuarantinePrefs = getSharedPreferences(AutoQuarantineManager.PREFS_NAME, MODE_PRIVATE)
        trustedAppsPrefs = getSharedPreferences("trusted_apps_prefs", MODE_PRIVATE)
        ColorFilterSettings.migrate(colorFilterPrefs)

        listOf(
            limitPrefs, weeklyLimitPrefs, timeWindowPrefs, weeklyTimeWindowPrefs,
            groupsPrefs, backgroundMediaPrefs, activityBlockerPrefs, colorFilterPrefs,
            embeddedBrowserPrefs, securityPrefs, autoQuarantinePrefs, trustedAppsPrefs
        ).forEach { it.registerOnSharedPreferenceChangeListener(prefsListener) }

        AutoQuarantineManager.onStateChanged = { reloadQuarantineState() }
        shortcutObserver = ShortcutScrubber.register(applicationContext, handler)

        reloadScreenBlockRules()
        reloadEmbeddedBrowserOptInPackages()
        reloadTrustedAndTrackedSets()
        reloadColorFilterDependency()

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
        val releasableOnBoot = blockedPackages.filterNot { pkg ->
            UsageLimitEngine.shouldKeepSuspended(applicationContext, pkg)
        }
        if (releasableOnBoot.isNotEmpty()) {
            suspendPackages(releasableOnBoot.toTypedArray(), false)
        }

        syncImpulseSuspension()
        FocusMode.sync(applicationContext)
        AutoQuarantineManager.syncAndScan(applicationContext)
        reloadQuarantineState()
        BrowserRestrictionsManager(applicationContext).let { manager ->
            if (manager.isBravePolicyEnabled()) manager.applyBraveHardening()
        }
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
            addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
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

        backgroundMediaMonitor = BackgroundMediaMonitor(applicationContext, handler) { playing ->
            rawPlayingMediaPackages = playing
            ioHandler.post {
                UsageLimitEngine.setBackgroundMediaPackages(applicationContext, playing)
                evaluateUsageLimits()
            }
        }
        MediaSessionMonitorService.onConnectionChanged = { _ ->
            handler.post { syncBackgroundMediaMonitor() }
        }
        syncBackgroundMediaMonitor()

        handler.post {
            trackAppAlreadyInFront()
            ioHandler.post { evaluateUsageLimits() }
        }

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
        runCatching { unregisterReceiver(packageReceiver) }
        runCatching { unregisterReceiver(screenReceiver) }
        listOf(
            limitPrefs, weeklyLimitPrefs, timeWindowPrefs, weeklyTimeWindowPrefs,
            groupsPrefs, backgroundMediaPrefs, activityBlockerPrefs, colorFilterPrefs,
            embeddedBrowserPrefs, securityPrefs, autoQuarantinePrefs, trustedAppsPrefs
        ).forEach { it.unregisterOnSharedPreferenceChangeListener(prefsListener) }

        AutoQuarantineManager.onStateChanged = null
        shortcutObserver?.let { ShortcutScrubber.unregister(applicationContext, it) }
        shortcutObserver = null

        MediaSessionMonitorService.onConnectionChanged = null
        backgroundMediaMonitor?.stop()
        backgroundMediaMonitor = null
        rawPlayingMediaPackages = emptySet()

        contentResolver.unregisterContentObserver(colorFilterObserver)
        contentResolver.unregisterContentObserver(inputMethodObserver)
        handler.removeCallbacks(colorFilterSyncRunnable)
        handler.removeCallbacks(unlockRetryRunnable)
        activeMicroPulses.values.forEach { handler.removeCallbacks(it) }
        activeMicroPulses.clear()

        ColorFilterController.release(applicationContext)
        nightLightOverlay.hide()
        impulseReleaseRunnable?.let { handler.removeCallbacks(it) }
        impulseReleaseRunnable = null
        if (!UsageAccess.isGranted(applicationContext)) {
            UsageLimitEngine.setForegroundFallback(null, applicationContext)
        }
        ioThread?.quitSafely()
        ioThread = null

        isRunning = false
        if (instance?.get() === this) instance = null

        if (disablingService) {
            AccessibilityKeepAliveService.stop(applicationContext)
        }

        persistControlledPackages()
        if (!disablingService && !AccessibilityBootProtection.tryAutoReenable(this)) {
            applyDisablePenalty(this)
        }
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        CrashLogRepository.recordServiceEvent(applicationContext, "onInterrupt")
    }

    /**
     * Minimal, zero-polling, O(1) hot path subscribed strictly to `TYPE_WINDOW_STATE_CHANGED`.
     * Never touches SharedPreferences, coroutines, or `rootInActiveWindow` (except when the
     * foreground package is explicitly in [optInEmbeddedBrowserPackages]).
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val newPackage = event.packageName?.toString() ?: return
        if (newPackage == SYSTEM_UI_PACKAGE) return
        val className = event.className?.toString() ?: ""

        if (newPackage == packageName) {
            if (className.startsWith("io.github.warleysr.dechainer.") || className.startsWith(packageName)) {
                currentPackage = null
                windowHierarchyTracker.reset()
                if (!UsageAccess.isGranted(applicationContext)) {
                    UsageLimitEngine.setForegroundFallback(null, applicationContext)
                }
            }
            return
        }

        val switchContext = evaluateWindowSwitch(event)
        if (event.windowId != -1) {
            if (windowPackageClassMap.size > 256) windowPackageClassMap.clear()
            windowPackageClassMap[event.windowId] = newPackage to className
        }

        // 1. Frame-1 Auto-Quarantine fallback on the event package.
        if (isAutoQuarantineCandidate(newPackage)) {
            triggerFrameOneQuarantine(newPackage)
            return
        }

        // 2. O(1) Blocked Activity check + click-bombardment micro-pulse defense.
        if (checkBlockedTargetAndEject(newPackage, className, event.windowId)) {
            return
        }

        // 3. Scan all interactive windows (split-screen / floating / PiP) for quarantined or blocked targets.
        if ((blockedActivitiesMap.isNotEmpty() || legacyBlockedClasses.isNotEmpty() || autoQuarantineEnabled) &&
            scanInteractiveWindowsForBlocks()
        ) {
            return
        }

        if (switchContext.isColorFilterSwitch && colorFilterDependsOnForeground) {
            onColorFilterForegroundChanged(event)
        }
        if (!switchContext.isAppSwitch) return

        val prevPackage = currentPackage
        if (newPackage != prevPackage && newPackage in trustedAppPackages && handleTrustedAppLaunch(newPackage)) {
            return
        }

        if (newPackage != prevPackage) {
            currentPackage = newPackage
            if (!UsageAccess.isGranted(applicationContext)) {
                UsageLimitEngine.setForegroundFallback(newPackage, applicationContext)
            }
            if (newPackage in trackedLimitPackages || prevPackage in trackedLimitPackages || rawPlayingMediaPackages.isNotEmpty()) {
                ioHandler.post { evaluateUsageLimits() }
            }
        }

        if (className.isNotBlank()) {
            val cacheKey = "$newPackage/$className"
            if (cacheKey !in seenHierarchyPaths) {
                if (seenHierarchyPaths.size >= MAX_SEEN_HIERARCHY_PATHS) seenHierarchyPaths.clear()
                seenHierarchyPaths.add(cacheKey)
                val parentClass = windowPackageClassMap[event.windowId]?.second
                    ?.takeIf { it.isNotBlank() && it != className }
                ioHandler.post {
                    val isAct = isActivityClass(newPackage, className)
                    val path = if (isAct) listOf(className) else listOfNotNull(parentClass, className)
                    ScreenBlockerRepository.recordPath(applicationContext, newPackage, path)
                }
            }
        }

        if (newPackage in optInEmbeddedBrowserPackages) {
            checkEmbeddedBrowser(newPackage, forceImmediate = true)
        }
    }

    private fun checkBlockedTargetAndEject(pkg: String, className: String, windowId: Int): Boolean {
        val pkgRules = blockedActivitiesMap[pkg]
        if (pkgRules != null) {
            if (pkgRules.blockEntireApp) {
                ejectWithMicroPulse(pkg, pkg)
                return true
            }
            if (className.isNotBlank() && className in pkgRules.blockedLeafClasses) {
                ejectWithMicroPulse(pkg, className)
                return true
            }
            if (className.isNotBlank() && pkgRules.pathRules.isNotEmpty()) {
                val isAct = isActivityClass(pkg, className)
                val liveIds = getLiveAppWindowIds(pkg)
                val currentPath = windowHierarchyTracker.onWindowStateChanged(
                    packageName = pkg,
                    className = className,
                    windowId = windowId,
                    isActivity = isAct,
                    liveWindowIds = liveIds
                )
                val matched = pkgRules.pathRules.any { rule ->
                    ScreenRuleMatcher.matches(rule, pkg, currentPath)
                }
                if (matched) {
                    ejectWithMicroPulse(pkg, currentPath.joinToString(" > "))
                    return true
                }
            }
        }

        if (className.isNotBlank() && className in legacyBlockedClasses) {
            ejectWithMicroPulse(pkg, className)
            return true
        }
        return false
    }

    private fun scanInteractiveWindowsForBlocks(): Boolean {
        val allDisplayWindows = runCatching { windowsOnAllDisplays }.getOrNull() ?: return false
        for (i in 0 until allDisplayWindows.size()) {
            val displayId = allDisplayWindows.keyAt(i)
            if (isPrivateDisplay(displayId)) continue
            val list = allDisplayWindows.valueAt(i) ?: continue
            for (window in list) {
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION && window.type != UNKNOWN_WINDOW_TYPE) {
                    continue
                }
                val cached = windowPackageClassMap[window.id]
                val wPkg = cached?.first ?: runCatching {
                    window.root?.let { root ->
                        try {
                            root.packageName?.toString()
                        } finally {
                            root.recycle()
                        }
                    }
                }.getOrNull() ?: continue
                if (wPkg == packageName || wPkg == SYSTEM_UI_PACKAGE) continue
                val wClass = cached?.second ?: ""
                if (cached == null && window.id != -1) {
                    windowPackageClassMap[window.id] = wPkg to wClass
                }

                if (isAutoQuarantineCandidate(wPkg)) {
                    triggerFrameOneQuarantine(wPkg)
                    return true
                }

                val pkgRules = blockedActivitiesMap[wPkg]
                if (pkgRules != null) {
                    if (pkgRules.blockEntireApp) {
                        ejectWithMicroPulse(wPkg, wPkg)
                        return true
                    }
                    if (wClass.isNotBlank() && wClass in pkgRules.blockedLeafClasses) {
                        ejectWithMicroPulse(wPkg, wClass)
                        return true
                    }
                }
                if (wClass.isNotBlank() && wClass in legacyBlockedClasses) {
                    ejectWithMicroPulse(wPkg, wClass)
                    return true
                }
            }
        }
        return false
    }

    private fun ejectWithMicroPulse(pkg: String, details: String) {
        performGlobalAction(GLOBAL_ACTION_HOME)
        suspendPackage(pkg, suspend = true)

        activeMicroPulses.remove(pkg)?.let { handler.removeCallbacks(it) }
        val releaseRunnable = Runnable {
            activeMicroPulses.remove(pkg)
            ioHandler.post {
                if (!UsageLimitEngine.shouldKeepSuspended(applicationContext, pkg)) {
                    suspendPackage(pkg, suspend = false)
                }
            }
        }
        activeMicroPulses[pkg] = releaseRunnable
        handler.postDelayed(releaseRunnable, MICRO_PULSE_DURATION_MS)

        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastScreenBlockElapsedMs >= SCREEN_BLOCK_DEBOUNCE_MS) {
            lastScreenBlockElapsedMs = nowMs
            ioHandler.post {
                StatsRepository.recordBlockEvent(applicationContext, BlockEventType.ACTIVITY, pkg, details)
            }
        }
    }

    private fun triggerFrameOneQuarantine(pkg: String) {
        performGlobalAction(GLOBAL_ACTION_HOME)
        quarantinedOrUnknownPackages = quarantinedOrUnknownPackages + pkg
        suspendPackage(pkg, suspend = true)
        ioHandler.post {
            AutoQuarantineManager.handlePackageOpened(applicationContext, pkg)
            reloadQuarantineState()
        }
    }

    private fun isAutoQuarantineCandidate(pkg: String): Boolean {
        if (pkg.isBlank() || pkg == packageName || pkg == SYSTEM_UI_PACKAGE || pkg == ANDROID_PACKAGE) return false
        if (suspendOemStoresEnabled &&
            pkg in AutoQuarantineManager.OEM_APP_STORE_PACKAGES &&
            pkg != AutoQuarantineManager.PLAY_STORE_PACKAGE
        ) {
            return true
        }
        if (!autoQuarantineEnabled) return false
        if (pkg in quarantinedOrUnknownPackages) return true
        if (pkg in knownInstalledPackages) return false
        return isNonSystemPackageCached(pkg)
    }

    private fun isNonSystemPackageCached(pkg: String): Boolean {
        nonSystemPackageCache[pkg]?.let { return it }
        val isNonSystem = runCatching {
            val info = packageManager.getApplicationInfo(pkg, 0)
            (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0 &&
                (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
        }.getOrDefault(false)
        if (nonSystemPackageCache.size > 512) nonSystemPackageCache.clear()
        nonSystemPackageCache[pkg] = isNonSystem
        return isNonSystem
    }

    private fun evaluateUsageLimits() {
        val fgSet = HashSet<String>()
        currentPackage?.let { fgSet.add(it) }
        visibleAppPackages().forEach { pkg ->
            if (pkg != packageName && pkg != SYSTEM_UI_PACKAGE) fgSet.add(pkg)
        }
        UsageLimitEngine.evaluateAndSchedule(
            context = applicationContext,
            foregroundPackages = fgSet,
            backgroundMediaPackages = rawPlayingMediaPackages,
            stopPlayback = { pkg -> handler.post { backgroundMediaMonitor?.stopPlayback(pkg) } },
            onForegroundBlocked = { pkg, outsideWindow, displayName, displayLimit, windows ->
                handler.post {
                    if (currentPackage == pkg) currentPackage = null
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    val activityClass = if (outsideWindow) OutsideTimeWindowActivity::class.java else TimeUpActivity::class.java
                    val intent = Intent(this, activityClass).apply {
                        flags = FLAG_ACTIVITY_NEW_TASK
                        putExtra("appName", displayName)
                        if (outsideWindow) {
                            putStringArrayListExtra("windows", ArrayList(windows.map { it.formatted() }))
                        } else {
                            putExtra("limit", displayLimit)
                        }
                    }
                    startActivity(intent)
                }
            }
        )
    }

    private fun reloadScreenBlockRules() {
        val rules = ScreenBlockerRepository.getRules(applicationContext, forceRefresh = true)
        val map = HashMap<String, BlockedPackageRules>()
        val legacy = HashSet<String>()
        rules.forEach { rule ->
            if (rule.mode != ScreenBlockMode.TOTAL) return@forEach
            if (rule.isLegacyClassOnly) {
                rule.hierarchyPath.firstOrNull()?.let { legacy.add(it) }
                return@forEach
            }
            if (rule.packageName.isBlank()) return@forEach
            val existing = map[rule.packageName] ?: BlockedPackageRules()
            map[rule.packageName] = when {
                rule.hierarchyPath.isEmpty() -> existing.copy(blockEntireApp = true)
                rule.hierarchyPath.size == 1 -> existing.copy(
                    blockedLeafClasses = existing.blockedLeafClasses + rule.hierarchyPath[0],
                    pathRules = existing.pathRules + rule
                )
                else -> existing.copy(pathRules = existing.pathRules + rule)
            }
        }
        blockedActivitiesMap = map
        legacyBlockedClasses = legacy
    }

    private fun reloadQuarantineState() {
        autoQuarantineEnabled = AutoQuarantineManager.isEnabled(applicationContext)
        suspendOemStoresEnabled = AutoQuarantineManager.isSuspendOemStoresEnabled(applicationContext)
        knownInstalledPackages = AutoQuarantineManager.getKnownPackages(applicationContext)
        quarantinedOrUnknownPackages = AutoQuarantineManager.getQuarantinedPackages(applicationContext)
    }

    private fun reloadEmbeddedBrowserOptInPackages() {
        optInEmbeddedBrowserPackages = EmbeddedBrowserDetector.getOptInPackages(applicationContext)
    }

    private fun reloadTrustedAndTrackedSets() {
        trustedAppPackages = TrustedApps.getPackages(applicationContext)
        val tracked = UsageLimitEngine.getTrackedPackages(applicationContext)
        trackedLimitPackages = tracked
        NotificationListenerWatchdog.updateTrackedPackages(applicationContext, tracked)
    }

    private fun reloadColorFilterDependency() {
        colorFilterDependsOnForeground = ColorFilterSettings.dependsOnForegroundApp(colorFilterPrefs)
    }

    private fun trackAppAlreadyInFront() {
        if (!isRunning) return
        val pkg = runCatching {
            windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
                ?.root?.let { root ->
                    try {
                        root.packageName?.toString()
                    } finally {
                        root.recycle()
                    }
                }
        }.getOrNull() ?: return
        if (pkg == packageName || pkg == SYSTEM_UI_PACKAGE || pkg == currentPackage) return

        if (isAutoQuarantineCandidate(pkg)) {
            triggerFrameOneQuarantine(pkg)
            return
        }
        if (checkBlockedTargetAndEject(pkg, "", -1)) return
        if (pkg in trustedAppPackages && handleTrustedAppLaunch(pkg)) return

        currentPackage = pkg
        if (!UsageAccess.isGranted(applicationContext)) {
            UsageLimitEngine.setForegroundFallback(pkg, applicationContext)
        }
        setColorFilterForeground(pkg)
        if (pkg in trackedLimitPackages) {
            ioHandler.post { evaluateUsageLimits() }
        }
        if (pkg in optInEmbeddedBrowserPackages) {
            checkEmbeddedBrowser(pkg, forceImmediate = true)
        }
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
        return WindowSwitchContext(appSwitch, colorFilterSwitch)
    }

    private fun enabledInputMethodPackages(): Set<String> = inputMethodPackages ?: runCatching {
        getSystemService(InputMethodManager::class.java)?.enabledInputMethodList
            ?.mapTo(mutableSetOf()) { it.packageName }
    }.getOrNull()?.also { inputMethodPackages = it } ?: emptySet()

    private fun eventDisplayId(event: AccessibilityEvent): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) event.displayId else Display.DEFAULT_DISPLAY

    private fun isPrivateDisplay(displayId: Int): Boolean {
        val displayManager = getSystemService(DisplayManager::class.java) ?: return false
        return isPrivateDisplay(displayId) { displayManager.getDisplay(displayId)?.flags }
    }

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
        runCatching {
            windows?.forEach { window ->
                if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    val cachedPkg = windowPackageClassMap[window.id]?.first
                    if (cachedPkg != null) {
                        if (cachedPkg == pkg) result.add(window.id)
                    } else {
                        val root = window.root
                        if (root != null) {
                            try {
                                if (root.packageName?.toString() == pkg) result.add(window.id)
                            } finally {
                                root.recycle()
                            }
                        }
                    }
                }
            }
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
        if (!EmbeddedBrowserDetector.isOptedIn(pkg, optInEmbeddedBrowserPackages)) return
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
            else EmbeddedBrowserDetector.detectIfOptedIn(pkg, root, optInEmbeddedBrowserPackages)
        } finally {
            root.recycle()
        } ?: return

        lastEmbeddedBrowserBlockElapsedMs = nowMs
        Timber.d("Embedded browser detected in $pkg (signal=${result.signal}, host=${result.detectedHost})")
        suspendPackage(pkg, reason = SuspensionReason.UNSUPPORTED_BROWSER, details = result.detectedHost)
        showEmbeddedBrowserBlockedActivity(result.detectedHost)
    }

    private fun showEmbeddedBrowserBlockedActivity(detectedHost: String?) {
        val intent = Intent(this, EmbeddedBrowserBlockedActivity::class.java).apply {
            flags = FLAG_ACTIVITY_NEW_TASK
            if (!detectedHost.isNullOrBlank()) {
                putExtra(EmbeddedBrowserBlockedActivity.EXTRA_HOST, detectedHost)
            }
        }
        startActivity(intent)
    }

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

        val alreadySuspended = SecurityManager.getActiveImpulseSuspension(ctx)
        val dropped = (alreadySuspended - targets).filterNot {
            UsageLimitEngine.shouldKeepSuspended(ctx, it)
        }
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
    }

    private fun releaseImpulseSuspension() {
        impulseReleaseRunnable?.let { handler.removeCallbacks(it) }
        impulseReleaseRunnable = null

        val ctx = applicationContext
        val suspended = SecurityManager.getActiveImpulseSuspension(ctx)
        if (suspended.isEmpty()) return

        SecurityManager.clearActiveImpulseSuspension(ctx)
        val releasable = suspended.filterNot { UsageLimitEngine.shouldKeepSuspended(ctx, it) }
        if (releasable.isNotEmpty()) suspendPackages(releasable.toTypedArray(), false)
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

    private fun onColorFilterForegroundChanged(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        val className = event.className?.toString() ?: return
        if (pkg == packageName && !className.startsWith("io.github.warleysr.dechainer.") && !className.startsWith(packageName)) return
        if (homeScreenDetector.isRecents(event) { null }) return
        setColorFilterForeground(pkg)
    }

    private fun setColorFilterForeground(pkg: String) {
        if (pkg == colorFilterForegroundPackage) return
        colorFilterForegroundPackage = pkg
        if (!colorFilterDependsOnForeground) return
        val modes = ColorFilterSettings.modesToApply(colorFilterPrefs, pkg)
        if (modes != colorFilterAppliedModes) syncColorFilters()
    }

    private fun hasAnyBackgroundMediaTrackingEnabled(): Boolean {
        if (AppBackgroundMediaSettings.readAll(backgroundMediaPrefs).isNotEmpty()) return true
        return AppGroupRepository.getGroups().any { it.trackBackgroundMedia }
    }

    private fun syncBackgroundMediaMonitor() {
        val monitor = backgroundMediaMonitor ?: return
        val trackingConfigured = hasAnyBackgroundMediaTrackingEnabled()
        NotificationListenerWatchdog.recordExpectedEnabled(applicationContext, trackingConfigured)
        val shouldMonitor = trackingConfigured && MediaSessionMonitorService.isEnabled(applicationContext)
        if (shouldMonitor) {
            if (!monitor.isStarted()) {
                monitor.start()
            } else {
                ioHandler.post {
                    UsageLimitEngine.setBackgroundMediaPackages(applicationContext, rawPlayingMediaPackages)
                    evaluateUsageLimits()
                }
            }
        } else {
            monitor.stop()
            rawPlayingMediaPackages = emptySet()
            ioHandler.post {
                UsageLimitEngine.setBackgroundMediaPackages(applicationContext, emptySet())
                evaluateUsageLimits()
            }
        }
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
    ) = suspendPackages(arrayOf(packageName), suspend, reason, details)

    private fun persistControlledPackages() {
        val packages = getControlledPackages().toSet()
        securityPrefs.edit(commit = true) { putStringSet(KEY_CONTROLLED_PACKAGES, packages) }
        AccessibilityBootProtection.updateControlledPackages(applicationContext, packages)
    }

    private fun getControlledPackages(): Array<String> {
        val restrictedGroupPackages = AppGroupRepository.getGroups()
            .filter { it.timeLimit.isSet || it.timeWindows.isNotEmpty() }
            .flatMap { it.packageNames }
        val screenRulePackages = blockedActivitiesMap.keys
            .filter { it.isNotBlank() }

        return screenRulePackages
            .union(limitPrefs.all.keys)
            .union(weeklyLimitPrefs.all.keys)
            .union(timeWindowPrefs.all.keys)
            .union(weeklyTimeWindowPrefs.all.keys)
            .union(restrictedGroupPackages)
            .toTypedArray()
    }
}
