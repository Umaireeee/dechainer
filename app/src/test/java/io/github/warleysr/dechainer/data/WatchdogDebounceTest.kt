package io.github.warleysr.dechainer.data

import android.Manifest
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class WatchdogDebounceTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val dpm: DevicePolicyManager
        get() = context.getSystemService(DevicePolicyManager::class.java)
    private val admin: ComponentName
        get() = ComponentName(context, DechainerDeviceAdminReceiver::class.java)
    private val pkg = "com.example.watched"

    @Before
    fun setUp() {
        WatchdogManager.resetForTest()
        DechainerAccessibilityService.cancelServiceDisable()
        val dp = context.createDeviceProtectedStorageContext()
        listOf(
            "watchdog_prefs",
            "monotonic_clock_engine_prefs",
            "suspension_coordinator_prefs",
            "boot_coordinator_prefs",
            AccessibilityBootProtection.PREFS_NAME
        ).forEach { name ->
            dp.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        dp.getSharedPreferences("boot_coordinator_prefs", Context.MODE_PRIVATE)
            .edit()
            .putInt("last_safe_boot_count", 0)
            .putInt("last_unlocked_boot_count", 0)
            .commit()
        // Wait for any in-flight startup BootCoordinator work from earlier Robolectric tests.
        BootCoordinator.onUnlockedBoot(context)

        shadowOf(dpm).setDeviceOwner(admin)
        shadowOf(dpm).setActiveAdmin(admin)
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg }
        })
        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ""
        )
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
    }

    @After
    fun tearDown() {
        WatchdogManager.resetForTest()
        DechainerAccessibilityService.cancelServiceDisable()
        val dp = context.createDeviceProtectedStorageContext()
        listOf(
            "watchdog_prefs",
            "monotonic_clock_engine_prefs",
            "suspension_coordinator_prefs",
            AccessibilityBootProtection.PREFS_NAME
        ).forEach { name ->
            dp.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `duplicate tamper callbacks coalesce into one short penalty`() {
        shadowOf(context as Application).denyPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        AccessibilityBootProtection.recordExpectedEnabled(context, true)
        AccessibilityBootProtection.updateControlledPackages(context, setOf(pkg))

        WatchdogManager.onAccessibilitySettingChanged(context)
        WatchdogManager.onAccessibilitySettingChanged(context)

        shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)

        val timer = MonotonicClockEngine.getTimer(context, WatchdogManager.TIMER_ACCESSIBILITY_PENALTY)
        assertNotNull(timer)
        assertEquals(WatchdogManager.SHORT_PENALTY_MS, timer!!.durationMs)
    }
}
