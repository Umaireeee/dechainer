package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.data.SuspensionCoordinator.HoldReason
import io.github.warleysr.dechainer.models.TimeLimit
import io.github.warleysr.dechainer.security.SecurityManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class TimeLimitSuspensionRegressionTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val dpm: DevicePolicyManager
        get() = context.getSystemService(DevicePolicyManager::class.java)
    private val admin: ComponentName
        get() = ComponentName(context, DechainerDeviceAdminReceiver::class.java)
    private val pkg = "org.auxio"

    @Before
    fun setUp() {
        val dp = context.createDeviceProtectedStorageContext()
        listOf(
            "suspension_coordinator_prefs",
            "monotonic_clock_engine_prefs",
            "watchdog_prefs",
            "activity_spam_breaker_prefs",
            "auto_quarantine_prefs",
            LockPolicyEngine.PREFS_NAME
        ).forEach { name ->
            dp.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        listOf(
            AppTimeLimits.PREFS_NAME,
            AppTimeLimits.WEEKLY_PREFS_NAME,
            AppTimeWindows.PREFS_NAME,
            AppTimeWindows.WEEKLY_PREFS_NAME,
            AppBackgroundMediaSettings.PREFS_NAME,
            "internal_usage_stats",
            "group_usage_stats",
            "app_groups",
            "security_prefs",
            "manual_suspensions_prefs",
            "reopen_times",
            "lock_policy_prefs"
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        AppGroupRepository.getGroups(forceRefresh = true)
        AppRepository.invalidateCache()
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        dp.getSharedPreferences("boot_coordinator_prefs", Context.MODE_PRIVATE).edit()
            .clear()
            .putInt("last_safe_boot_count", 0)
            .putInt("last_unlocked_boot_count", 0)
            .commit()
        // Wait for any in-flight startup BootCoordinator work from the test Application.
        BootCoordinator.onUnlockedBoot(context)
        shadowOf(dpm).setDeviceOwner(admin)
        shadowOf(dpm).setActiveAdmin(admin)
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg }
        })
    }

    private fun setUsage(millis: Long) {
        context.getSharedPreferences("internal_usage_stats", Context.MODE_PRIVATE)
            .edit().putLong(pkg, millis).commit()
    }

    @Test
    fun `raising or deleting a time limit on a suspended app immediately releases TIME_LIMIT`() {
        setUsage(60_000L)
        AppRepository.setAppTimeLimit(pkg, TimeLimit.daily(1))

        assertTrue(HoldReason.TIME_LIMIT in SuspensionCoordinator.getHolds(context, pkg))
        assertTrue(dpm.isPackageSuspended(admin, pkg))

        AppRepository.setAppTimeLimit(pkg, TimeLimit.daily(13))

        assertFalse(HoldReason.TIME_LIMIT in SuspensionCoordinator.getHolds(context, pkg))
        assertFalse(SuspensionCoordinator.hasHold(context, pkg))
        assertFalse(dpm.isPackageSuspended(admin, pkg))

        AppRepository.setAppTimeLimit(pkg, TimeLimit.daily(1))
        assertTrue(dpm.isPackageSuspended(admin, pkg))

        AppRepository.setAppTimeLimit(pkg, TimeLimit.NONE)
        assertFalse(SuspensionCoordinator.hasHold(context, pkg))
        assertFalse(dpm.isPackageSuspended(admin, pkg))
    }

    @Test
    fun `tapping unsuspend reconciles stale time limit and expired timed holds`() {
        setUsage(60_000L)
        AppRepository.setAppTimeLimit(pkg, TimeLimit.daily(1))
        AppRepository.setAppSuspended(pkg, true)

        // Simulate an out-of-band raise (legacy stale TIME_LIMIT hold).
        AppTimeLimits.write(
            context.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE),
            context.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE),
            pkg,
            TimeLimit.daily(13)
        )
        // Simulate an impulse hold whose monotonic block timer is gone/expired.
        SecurityManager.setImpulseAction(context, SecurityManager.ImpulseAction.TIMER_AND_SUSPEND)
        SecurityManager.setImpulseSuspendedApps(context, setOf(pkg))
        SecurityManager.applyImpulseSuspension(context)

        assertTrue(HoldReason.TIME_LIMIT in SuspensionCoordinator.getHolds(context, pkg))
        assertTrue(HoldReason.MANUAL in SuspensionCoordinator.getHolds(context, pkg))
        assertTrue(HoldReason.IMPULSE in SuspensionCoordinator.getHolds(context, pkg))
        assertTrue(dpm.isPackageSuspended(admin, pkg))

        AppRepository.setAppSuspended(pkg, false)

        assertEquals(emptySet<HoldReason>(), SuspensionCoordinator.getHolds(context, pkg))
        assertFalse(dpm.isPackageSuspended(admin, pkg))
    }

    @Test
    fun `reconcileAll lifts temporary spam suspension after its cooldown expires`() {
        repeat(3) { ActivitySpamBreaker.recordBlockedActivity(context, pkg) }

        assertTrue(HoldReason.SPAM in SuspensionCoordinator.getHolds(context, pkg))
        assertTrue(dpm.isPackageSuspended(admin, pkg))
        assertTrue(pkg in ActivitySpamBreaker.getSuspendedPackages(context))

        MonotonicClockEngine.startTimer(context, "spam_suspension:$pkg", 0L)
        SuspensionCoordinator.reconcileAll(context)

        assertFalse(HoldReason.SPAM in SuspensionCoordinator.getHolds(context, pkg))
        assertFalse(pkg in ActivitySpamBreaker.getSuspendedPackages(context))
        assertFalse(dpm.isPackageSuspended(admin, pkg))
    }

    @Test
    fun `reconcileAll lifts orphan OS suspension with zero valid holds`() {
        dpm.setPackagesSuspended(admin, arrayOf(pkg), true)
        assertTrue(dpm.isPackageSuspended(admin, pkg))
        assertFalse(SuspensionCoordinator.hasHold(context, pkg))

        SuspensionCoordinator.reconcileAll(context, includeSuspendedScan = true)

        assertFalse(dpm.isPackageSuspended(admin, pkg))
    }
}
