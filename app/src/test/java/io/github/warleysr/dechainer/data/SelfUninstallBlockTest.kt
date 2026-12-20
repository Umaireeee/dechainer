package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SelfUninstallBlockTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val dpm: DevicePolicyManager
        get() = context.getSystemService(DevicePolicyManager::class.java)
    private val admin: ComponentName
        get() = ComponentName(context, DechainerDeviceAdminReceiver::class.java)

    @Before
    fun setUp() {
        shadowOf(dpm).setDeviceOwner(admin)
        shadowOf(dpm).setActiveAdmin(admin)
    }

    @Test
    fun `self uninstall block is not blocked by ProtectedPackages and can be toggled`() {
        val self = context.packageName
        assertTrue(ProtectedPackages.isProtected(context, self))

        AppRepository.setUninstallBlocked(self, true)
        assertTrue(dpm.isUninstallBlocked(admin, self))

        AppRepository.setUninstallBlocked(self, false)
        assertFalse(dpm.isUninstallBlocked(admin, self))
    }
}
