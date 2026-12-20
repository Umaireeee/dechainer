package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.data.SuspensionCoordinator.HoldReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SuspensionCoordinatorTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val dpm: DevicePolicyManager
        get() = context.getSystemService(DevicePolicyManager::class.java)
    private val admin: ComponentName
        get() = ComponentName(context, DechainerDeviceAdminReceiver::class.java)
    private val pkg = "com.example.held"

    @Before
    fun setUp() {
        val dp = context.createDeviceProtectedStorageContext()
        dp.getSharedPreferences("suspension_coordinator_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        shadowOf(dpm).setDeviceOwner(admin)
        shadowOf(dpm).setActiveAdmin(admin)
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg }
        })
    }

    @Test
    fun `removing one hold keeps package suspended until all holds are gone`() {
        assertTrue(SuspensionCoordinator.addHold(context, pkg, HoldReason.MANUAL))
        assertTrue(dpm.isPackageSuspended(admin, pkg))

        SuspensionCoordinator.addHold(context, pkg, HoldReason.WATCHDOG)
        val remainingAfterManual = SuspensionCoordinator.removeHold(context, pkg, HoldReason.MANUAL)
        assertEquals(setOf(HoldReason.WATCHDOG), remainingAfterManual)
        assertTrue(dpm.isPackageSuspended(admin, pkg))

        val remainingAfterWatchdog = SuspensionCoordinator.removeHold(context, pkg, HoldReason.WATCHDOG)
        assertTrue(remainingAfterWatchdog.isEmpty())
        assertFalse(dpm.isPackageSuspended(admin, pkg))
    }

    @Test
    fun `manual unsuspend clears only manual and quarantine holds`() {
        SuspensionCoordinator.addHold(context, pkg, HoldReason.MANUAL)
        SuspensionCoordinator.addHold(context, pkg, HoldReason.QUARANTINE)
        SuspensionCoordinator.addHold(context, pkg, HoldReason.WATCHDOG)
        SuspensionCoordinator.addHold(context, pkg, HoldReason.SPAM)
        SuspensionCoordinator.addHold(context, pkg, HoldReason.IMPULSE)

        val remaining = SuspensionCoordinator.clearManualHolds(context, pkg)
        assertEquals(
            setOf(HoldReason.WATCHDOG, HoldReason.SPAM, HoldReason.IMPULSE),
            remaining
        )
        assertTrue(dpm.isPackageSuspended(admin, pkg))
    }

    @Test
    fun `protected packages are never held`() {
        val systemUi = "com.android.systemui"
        assertFalse(SuspensionCoordinator.addHold(context, systemUi, HoldReason.MANUAL))
        assertFalse(SuspensionCoordinator.hasHold(context, systemUi))
        assertTrue(ProtectedPackages.isProtected(context, systemUi))
    }

    @Test
    fun `time limit and background media holds stay suspended until midnight release`() {
        assertTrue(SuspensionCoordinator.addHold(context, pkg, HoldReason.TIME_LIMIT))
        assertTrue(SuspensionCoordinator.addHold(context, pkg, HoldReason.BACKGROUND_MEDIA))
        assertTrue(SuspensionCoordinator.hasHold(context, pkg))
        assertTrue(dpm.isPackageSuspended(admin, pkg))

        SuspensionCoordinator.releaseDailyHolds(context)

        assertFalse(SuspensionCoordinator.hasHold(context, pkg))
        assertFalse(dpm.isPackageSuspended(admin, pkg))
    }
}
