package io.github.warleysr.dechainer.notifications

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.data.DeviceAdmin
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class BackgroundMediaDeadlineReceiverTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `deadline alarm suspends expired packages immediately`() {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(DeviceAdmin.component)
        val pkg = "com.example.media"
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg }
        })

        val intent = Intent(BackgroundMediaDeadlineReceiver.ACTION_DEADLINE).apply {
            putExtra(BackgroundMediaDeadlineReceiver.EXTRA_PACKAGES, arrayOf(pkg))
        }
        BackgroundMediaDeadlineReceiver().onReceive(context, intent)

        assertTrue(dpm.isPackageSuspended(DeviceAdmin.component, pkg))
    }
}
