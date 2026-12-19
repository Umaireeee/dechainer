package io.github.warleysr.dechainer

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import io.github.warleysr.dechainer.data.AccessibilityBootProtection
import io.github.warleysr.dechainer.data.AccessibilityKeepAliveSettings
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.data.AutoQuarantineManager
import io.github.warleysr.dechainer.data.CrashLogRepository
import io.github.warleysr.dechainer.data.DeviceOwnerRepository
import io.github.warleysr.dechainer.data.LockPolicyEngine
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
            AccessibilityBootProtection.enforceIfUnexpectedlyDisabled(this@DechainerApplication)
        }
    }

    private val notificationAccessObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            WatchdogManager.onNotificationAccessChanged(this@DechainerApplication)
        }
    }

    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_PACKAGE_FULLY_REMOVED) {
                val packageName = intent.data?.encodedSchemeSpecificPart
                if (packageName != null) {
                    AppRepository.clearManualSuspension(packageName)
                    AutoQuarantineManager.onPackageRemoved(this@DechainerApplication, packageName)
                }
            }
            AppRepository.invalidateCache()
            applicationScope.launch { AppRepository.getApps() }
        }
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
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor("enabled_notification_listeners"),
            false,
            notificationAccessObserver
        )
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

        // Applies any imported permanent restrictions whose 48-hour waiting period has elapsed.
        io.github.warleysr.dechainer.data.PermanentRestrictionsManager.applyPendingImportWithDefaults(this)

        // Re-arm exact wakeups for any pending queue items and catch up on quarantining.
        LockPolicyEngine.rescheduleAlarm(this)
        LockPolicyEngine.enforceArmorIfArmed(this)
        AutoQuarantineManager.reconcile(this)

        if (AccessibilityKeepAliveSettings.isEnabled(this) && DechainerAccessibilityService.isServiceEnabled(this)) {
            AccessibilityKeepAliveService.start(this)
        }
    }
}
