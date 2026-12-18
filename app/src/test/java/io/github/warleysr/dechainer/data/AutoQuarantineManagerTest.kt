package io.github.warleysr.dechainer.data

import android.app.AlarmManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.security.TimeSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AutoQuarantineManagerTest {

    private class FakeTimeSource(
        var elapsedMs: Long = 10_000L,
        var wallMs: Long = 1_700_000_000_000L,
        var bootCountValue: Int = 1
    ) : TimeSource {
        override fun elapsedRealtime(): Long = elapsedMs
        override fun wallClockMillis(): Long = wallMs
        override fun bootCount(context: Context): Int = bootCountValue
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val dpm: DevicePolicyManager get() = context.getSystemService(DevicePolicyManager::class.java)
    private val admin: ComponentName get() = ComponentName(context, DechainerDeviceAdminReceiver::class.java)
    private lateinit var clock: FakeTimeSource

    @Before
    fun setUp() {
        DelayLockManager.resetForTest(context)
        AutoQuarantineManager.resetForTest(context)
        clock = FakeTimeSource()
        DelayLockManager.timeSource = clock

        shadowOf(dpm).setDeviceOwner(admin)
        shadowOf(dpm).setActiveAdmin(admin)
    }

    @After
    fun tearDown() {
        AutoQuarantineManager.resetForTest(context)
        DelayLockManager.resetForTest(context)
    }

    private fun installPkg(pkg: String, isSystem: Boolean = false) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                flags = if (isSystem) ApplicationInfo.FLAG_SYSTEM else 0
            }
        })
    }

    @Test
    fun `brand-new user install is immediately suspended and scheduled with AlarmClock`() {
        installPkg("com.example.existing")
        AutoQuarantineManager.setEnabled(context, true)

        val newPkg = "com.example.brandnew"
        installPkg(newPkg)

        val action = AutoQuarantineManager.onPackageAdded(context, newPkg, isReplacing = false)

        assertEquals(AutoQuarantineManager.InstallAction.QUARANTINED, action)
        assertTrue(dpm.isPackageSuspended(admin, newPkg))
        assertTrue(AutoQuarantineManager.isQuarantined(context, newPkg))

        val am = context.getSystemService(AlarmManager::class.java)
        val nextAlarm = am.nextAlarmClock
        assertNotNull(nextAlarm)
        assertEquals(clock.wallMs + DelayLockManager.getGlobalDelayMs(context), nextAlarm!!.triggerTime)
    }

    @Test
    fun `EXTRA_REPLACING update and known packages are allowed untouched`() {
        val knownPkg = "com.example.known"
        installPkg(knownPkg)
        AutoQuarantineManager.setEnabled(context, true)

        assertEquals(
            AutoQuarantineManager.InstallAction.ALLOWED_KNOWN,
            AutoQuarantineManager.onPackageAdded(context, knownPkg, isReplacing = false)
        )
        assertFalse(dpm.isPackageSuspended(admin, knownPkg))

        val replacedNewPkg = "com.example.updated"
        installPkg(replacedNewPkg)
        assertEquals(
            AutoQuarantineManager.InstallAction.ALLOWED_UPDATE,
            AutoQuarantineManager.onPackageAdded(context, replacedNewPkg, isReplacing = true)
        )
        assertFalse(dpm.isPackageSuspended(admin, replacedNewPkg))
        assertTrue(replacedNewPkg in AutoQuarantineManager.getKnownPackages(context))
    }

    @Test
    fun `system apps are allowed untouched`() {
        AutoQuarantineManager.setEnabled(context, true)
        val sysPkg = "com.android.systemapp"
        installPkg(sysPkg, isSystem = true)

        val action = AutoQuarantineManager.onPackageAdded(context, sysPkg, isReplacing = false)
        assertEquals(AutoQuarantineManager.InstallAction.ALLOWED_SYSTEM, action)
        assertFalse(dpm.isPackageSuspended(admin, sysPkg))
    }

    @Test
    fun `scanInstalledPackages catches installs that happened while process was dead`() {
        installPkg("com.example.initial")
        AutoQuarantineManager.setEnabled(context, true)

        val slippedPkg = "com.example.slipped"
        installPkg(slippedPkg)

        val newlyQuarantined = AutoQuarantineManager.scanInstalledPackages(context)

        assertEquals(listOf(slippedPkg), newlyQuarantined)
        assertTrue(dpm.isPackageSuspended(admin, slippedPkg))
        assertTrue(AutoQuarantineManager.isQuarantined(context, slippedPkg))
    }

    @Test
    fun `quarantine expires strictly on monotonic clock and unsuspends into known packages`() {
        AutoQuarantineManager.setEnabled(context, true)
        val newPkg = "com.example.delayed"
        installPkg(newPkg)
        AutoQuarantineManager.onPackageAdded(context, newPkg, isReplacing = false)

        val delay = DelayLockManager.getGlobalDelayMs(context)
        // Wall clock jumps forward without elapsed uptime -> must NOT release.
        clock.wallMs += delay * 10
        assertTrue(AutoQuarantineManager.sync(context).isEmpty())
        assertTrue(dpm.isPackageSuspended(admin, newPkg))

        // Reboot advances only post-boot uptime.
        clock.bootCountValue += 1
        clock.elapsedMs = delay / 2
        assertTrue(AutoQuarantineManager.sync(context).isEmpty())
        assertTrue(dpm.isPackageSuspended(admin, newPkg))

        clock.elapsedMs += delay / 2
        val released = AutoQuarantineManager.sync(context)
        assertEquals(listOf(newPkg), released)
        assertFalse(dpm.isPackageSuspended(admin, newPkg))
        assertFalse(AutoQuarantineManager.isQuarantined(context, newPkg))
        assertTrue(newPkg in AutoQuarantineManager.getKnownPackages(context))
        assertNull(context.getSystemService(AlarmManager::class.java).nextAlarmClock)
    }

    @Test
    fun `disabling Auto-Quarantine is gated behind KEY_AUTO_QUARANTINE`() {
        AutoQuarantineManager.setEnabled(context, true)
        val newPkg = "com.example.held"
        installPkg(newPkg)
        AutoQuarantineManager.onPackageAdded(context, newPkg, isReplacing = false)

        val first = AutoQuarantineManager.setEnabled(context, false)
        assertTrue(first is AutoQuarantineManager.ToggleResult.Queued)
        assertTrue(AutoQuarantineManager.isEnabled(context))
        assertTrue(dpm.isPackageSuspended(admin, newPkg))

        clock.elapsedMs += DelayLockManager.getGlobalDelayMs(context)
        val second = AutoQuarantineManager.setEnabled(context, false)
        assertTrue(second is AutoQuarantineManager.ToggleResult.Applied)
        assertFalse(AutoQuarantineManager.isEnabled(context))
        assertFalse(dpm.isPackageSuspended(admin, newPkg))
    }

    @Test
    fun `early release of quarantined app is gated behind quarantine pkg key`() {
        AutoQuarantineManager.setEnabled(context, true)
        val pkg = "com.example.early"
        installPkg(pkg)
        AutoQuarantineManager.onPackageAdded(context, pkg, isReplacing = false)

        val res = AutoQuarantineManager.requestEarlyRelease(context, pkg)
        assertTrue(res is AutoQuarantineManager.ToggleResult.Queued)
        assertTrue(AutoQuarantineManager.isQuarantined(context, pkg))
        assertTrue(dpm.isPackageSuspended(admin, pkg))

        clock.elapsedMs += DelayLockManager.getGlobalDelayMs(context)
        val unlockedRes = AutoQuarantineManager.requestEarlyRelease(context, pkg)
        assertTrue(unlockedRes is AutoQuarantineManager.ToggleResult.Applied)
        assertFalse(AutoQuarantineManager.isQuarantined(context, pkg))
        assertFalse(dpm.isPackageSuspended(admin, pkg))
    }

    @Test
    fun `OEM app stores are suspended while Google Play Store remains usable`() {
        val getApps = "com.xiaomi.mipicks"
        val galaxyStore = "com.sec.android.app.samsungapps"
        val playStore = AutoQuarantineManager.PLAY_STORE_PACKAGE
        installPkg(getApps)
        installPkg(galaxyStore)
        installPkg(playStore)

        val enableRes = AutoQuarantineManager.setSuspendOemStores(context, true)
        assertTrue(enableRes is AutoQuarantineManager.ToggleResult.Applied)
        assertTrue(dpm.isPackageSuspended(admin, getApps))
        assertTrue(dpm.isPackageSuspended(admin, galaxyStore))
        assertFalse(dpm.isPackageSuspended(admin, playStore))

        // Disabling OEM store suspension is gated behind KEY_AUTO_QUARANTINE.
        val disableBlocked = AutoQuarantineManager.setSuspendOemStores(context, false)
        assertTrue(disableBlocked is AutoQuarantineManager.ToggleResult.Queued)
        assertTrue(dpm.isPackageSuspended(admin, getApps))

        clock.elapsedMs += DelayLockManager.getGlobalDelayMs(context)
        val disableApplied = AutoQuarantineManager.setSuspendOemStores(context, false)
        assertTrue(disableApplied is AutoQuarantineManager.ToggleResult.Applied)
        assertFalse(dpm.isPackageSuspended(admin, getApps))
        assertFalse(dpm.isPackageSuspended(admin, galaxyStore))
    }
}
