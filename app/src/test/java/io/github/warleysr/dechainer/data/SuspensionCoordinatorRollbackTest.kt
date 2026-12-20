package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.data.SuspensionCoordinator.HoldReason
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SuspensionCoordinatorRollbackTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val dpm: DevicePolicyManager
        get() = context.getSystemService(DevicePolicyManager::class.java)
    private val admin: ComponentName
        get() = ComponentName(context, DechainerDeviceAdminReceiver::class.java)

    @Before
    fun setUp() {
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences("suspension_coordinator_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `failed DPM suspension rolls back the hold`() {
        val pkg = "com.example.failed"
        org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg }
        })

        // No device owner / active admin: DPM cannot suspend, so the hold must not be persisted.
        assertFalse(SuspensionCoordinator.addHold(context, pkg, HoldReason.TIME_LIMIT))
        assertFalse(SuspensionCoordinator.hasHold(context, pkg))
        assertFalse(runCatching { dpm.isPackageSuspended(admin, pkg) }.getOrDefault(false))
    }
}
