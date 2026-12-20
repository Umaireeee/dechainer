package io.github.warleysr.dechainer.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AutoQuarantineManagerTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        val dp = context.createDeviceProtectedStorageContext()
        dp.getSharedPreferences("auto_quarantine_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        dp.getSharedPreferences(LockPolicyEngine.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putBoolean("auto_quarantine_enabled", true)
            .putString("lock_mode", LockPolicyEngine.LockMode.UNLOCKED.name)
            .commit()
    }

    @Test
    fun `package installed while unlocked is approved instead of quarantined when locking later`() {
        val pkg = "com.example.installed.unlocked"

        val quarantined = AutoQuarantineManager.onPackageAdded(
            context,
            pkg,
            replacing = false
        )

        assertFalse(quarantined)
        assertTrue(AutoQuarantineManager.isApproved(context, pkg))
        assertFalse(AutoQuarantineManager.isQuarantined(context, pkg))
    }

    @Test
    fun `quarantinePackage does not persist when suspension hold fails`() {
        val pkg = "com.example.not.quarantined"

        val result = AutoQuarantineManager.quarantinePackage(context, pkg)

        assertFalse(result)
        assertFalse(AutoQuarantineManager.isQuarantined(context, pkg))
    }
}
