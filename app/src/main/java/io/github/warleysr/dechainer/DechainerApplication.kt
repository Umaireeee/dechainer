package io.github.warleysr.dechainer

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import io.github.warleysr.dechainer.data.AccessibilityBootProtection
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.data.AutoQuarantineManager
import io.github.warleysr.dechainer.data.BootCoordinator
import io.github.warleysr.dechainer.data.BrowserRestrictionsManager
import io.github.warleysr.dechainer.data.CrashLogRepository
import io.github.warleysr.dechainer.data.DeviceOwnerRepository
import io.github.warleysr.dechainer.data.SmartPrivateDnsEngine
import io.github.warleysr.dechainer.data.StartupMigrations
import io.github.warleysr.dechainer.data.SuspensionCoordinator
import io.github.warleysr.dechainer.data.WatchdogManager
import io.github.warleysr.dechainer.notifications.AccessibilityKeepAliveService
import io.github.warleysr.dechainer.utils.LocaleUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.lsposed.hiddenapibypass.HiddenApiBypass
import timber.log.Timber

class DechainerApplication : Application() {

    companion object {
        private lateinit var instance: DechainerApplication

        fun getInstance() : DechainerApplication {
            return instance
        }
    }

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var unlockedInitialized = false

    private val userUnlockedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_UNLOCKED) {
                runCatching { unregisterReceiver(this) }
                ensureUnlockedInitialized()
            }
        }
    }

    private val accessibilitySettingObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            WatchdogManager.onAccessibilitySettingChanged(this@DechainerApplication)
        }
    }

    private val shortcutObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            AccessibilityBootProtection.scrubShortcutTargets(this@DechainerApplication)
        }
    }

    private val notificationAccessObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            WatchdogManager.onNotificationAccessChanged(this@DechainerApplication)
        }
    }

    private val privateDnsSettingObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            Log.i("PrivateDnsWatchdog", "observer fired selfChange=$selfChange uri=null")
            SmartPrivateDnsEngine.onPrivateDnsSettingsChanged(this@DechainerApplication)
        }

        override fun onChange(selfChange: Boolean, uri: Uri?) {
            Log.i("PrivateDnsWatchdog", "observer fired selfChange=$selfChange uri=$uri")
            SmartPrivateDnsEngine.onPrivateDnsSettingsChanged(this@DechainerApplication)
        }
    }

    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val packageName = intent.data?.encodedSchemeSpecificPart
            val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            when (action) {
                Intent.ACTION_PACKAGE_ADDED -> {
                    if (!replacing && packageName != null) {
                        AutoQuarantineManager.onPackageAdded(
                            this@DechainerApplication,
                            packageName,
                            replacing = false
                        )
                    }
                    applicationScope.launch {
                        BrowserRestrictionsManager(this@DechainerApplication).applyRestrictions()
                    }
                }
                Intent.ACTION_PACKAGE_REMOVED -> {
                    if (!replacing && packageName != null) {
                        cleanupRemovedPackage(packageName)
                    }
                }
                Intent.ACTION_PACKAGE_FULLY_REMOVED -> {
                    if (packageName != null) {
                        cleanupRemovedPackage(packageName)
                    }
                }
            }
            AppRepository.invalidateCache()
            applicationScope.launch { AppRepository.getApps() }
        }
    }

    private fun cleanupRemovedPackage(packageName: String) {
        AppRepository.clearManualSuspension(packageName)
        AutoQuarantineManager.onPackageRemoved(this, packageName)
        SuspensionCoordinator.forgetPackage(this, packageName)
    }

    override fun onCreate() {
        super.onCreate()

        instance = this

        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("")
            } catch (e: Throwable) {
                Timber.e(e, "Failed to add hidden api exemptions")
            }
        }

        contentResolver.registerContentObserver(
            Settings.Global.getUriFor("private_dns_mode"),
            false,
            privateDnsSettingObserver
        )
        contentResolver.registerContentObserver(
            Settings.Global.getUriFor("private_dns_specifier"),
            false,
            privateDnsSettingObserver
        )
        SmartPrivateDnsEngine.requestPolicyEnforcement(this)

        // During Direct Boot (LOCKED_BOOT_COMPLETED), Credential Encrypted storage is unavailable.
        // Defer CE-backed initialization until the user unlocks the device.
        val userManager = getSystemService(UserManager::class.java)
        if (userManager != null && !userManager.isUserUnlocked) {
            registerReceiver(userUnlockedReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED))
            return
        }

        ensureUnlockedInitialized()
    }

    /** Completes CE-storage initialization once the user is unlocked. Safe to call repeatedly. */
    fun ensureUnlockedInitialized() {
        synchronized(this) {
            if (unlockedInitialized) return
            val userManager = getSystemService(UserManager::class.java)
            if (userManager != null && !userManager.isUserUnlocked) return
            unlockedInitialized = true
        }

        CrashLogRepository.install(this)

        applicationScope.launch {
            StartupMigrations.run(this@DechainerApplication)
        }

        LocaleUtils.ensureWesternDigits(this)

        registerReceiver(packageChangeReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        })

        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            false,
            accessibilitySettingObserver
        )
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
            false,
            accessibilitySettingObserver
        )
        listOf(
            "accessibility_shortcut_target_service",
            "accessibility_button_targets",
            "accessibility_gesture_targets"
        ).forEach { key ->
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(key),
                false,
                shortcutObserver
            )
        }
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor("enabled_notification_listeners"),
            false,
            notificationAccessObserver
        )
        AccessibilityBootProtection.scrubShortcutTargets(this)

        WatchdogManager.onAccessibilitySettingChanged(this)
        WatchdogManager.onNotificationAccessChanged(this)

        applicationScope.launch {
            CrashLogRepository.captureHistoricalProcessExits(this@DechainerApplication)
        }

        applicationScope.launch {
            AppRepository.getApps()
        }

        applicationScope.launch {
            DeviceOwnerRepository.restoreStuckUserSetupComplete()
        }

        applicationScope.launch {
            SmartPrivateDnsEngine.startFromBackground(this@DechainerApplication)
        }

        applicationScope.launch {
            runCatching {
                io.github.warleysr.dechainer.data.LockPolicyEngine.processDueItems(this@DechainerApplication)
                io.github.warleysr.dechainer.data.LockPolicyEngine.rescheduleAlarm(this@DechainerApplication)
            }
        }

        applicationScope.launch {
            BrowserRestrictionsManager(this@DechainerApplication).applyRestrictions()
        }

        // Single idempotent per-boot initialization shared with the boot receivers.
        applicationScope.launch {
            BootCoordinator.onUnlockedBoot(this@DechainerApplication)
        }

        val advancedBlockingOn =
            DechainerAccessibilityService.isServiceEnabled(this) ||
                DechainerAccessibilityService.isRunning
        if (advancedBlockingOn) {
            AccessibilityKeepAliveService.start(this)
        } else {
            AccessibilityKeepAliveService.stop(this)
        }
    }
}
