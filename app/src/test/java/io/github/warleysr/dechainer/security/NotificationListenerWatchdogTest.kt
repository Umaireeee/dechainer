package io.github.warleysr.dechainer.security

import android.Manifest
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.data.AppBackgroundMediaSettings
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.data.AppTimeLimits
import io.github.warleysr.dechainer.notifications.MediaSessionMonitorService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class NotificationListenerWatchdogTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val dpm: DevicePolicyManager get() = context.getSystemService(DevicePolicyManager::class.java)
    private val admin: ComponentName get() = ComponentName(context, DechainerDeviceAdminReceiver::class.java)
    private val selfListener: String
        get() = ComponentName(context, MediaSessionMonitorService::class.java).flattenToString()
    private val otherListener = "com.example.wear/com.example.wear.Listener"
    private val mediaApp = "com.example.music"
    private val limitedApp = "com.example.video"

    @Before
    fun setUp() {
        NotificationListenerWatchdog.resetForTest(context)
        context.getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, Context.MODE_PRIVATE)
            .edit(commit = true) { clear() }
        context.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
            .edit(commit = true) { clear() }
        context.getSharedPreferences("manual_suspensions_prefs", Context.MODE_PRIVATE)
            .edit(commit = true) { clear() }
        Settings.Secure.putString(
            context.contentResolver,
            MediaSessionMonitorService.ENABLED_NOTIFICATION_LISTENERS,
            ""
        )

        shadowOf(dpm).setDeviceOwner(admin)
        shadowOf(dpm).setActiveAdmin(admin)
        listOf(mediaApp, limitedApp).forEach { pkg ->
            shadowOf(context.packageManager).installPackage(PackageInfo().apply {
                packageName = pkg
                applicationInfo = ApplicationInfo().apply { packageName = pkg }
            })
        }
    }

    @After
    fun tearDown() {
        NotificationListenerWatchdog.resetForTest(context)
    }

    @Test
    fun `auto-reenables notification listener via WRITE_SECURE_SETTINGS keeping other listeners`() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        Settings.Secure.putString(
            context.contentResolver,
            MediaSessionMonitorService.ENABLED_NOTIFICATION_LISTENERS,
            otherListener
        )
        NotificationListenerWatchdog.recordExpectedEnabled(context, true)

        val outcome = NotificationListenerWatchdog.enforceIfUnexpectedlyDisabled(context)

        assertEquals(NotificationListenerWatchdog.Outcome.REENABLED, outcome)
        assertTrue(MediaSessionMonitorService.isEnabledInSettings(context))
        val value = Settings.Secure.getString(
            context.contentResolver,
            MediaSessionMonitorService.ENABLED_NOTIFICATION_LISTENERS
        )
        assertTrue(value.contains(otherListener))
        assertTrue(value.contains(selfListener))
    }

    @Test
    fun `suspends tracked media and time-limited apps when re-enable fails and clears on restore`() {
        shadowOf(context as Application).denyPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        NotificationListenerWatchdog.recordExpectedEnabled(context, true)

        val bgPrefs = context.getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, Context.MODE_PRIVATE)
        AppBackgroundMediaSettings.setEnabled(bgPrefs, mediaApp, true)
        context.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
            .edit(commit = true) { putInt(limitedApp, 30) }

        val outcome = NotificationListenerWatchdog.enforceIfUnexpectedlyDisabled(context)

        assertEquals(NotificationListenerWatchdog.Outcome.PENALTY_APPLIED, outcome)
        assertTrue(dpm.isPackageSuspended(admin, mediaApp))
        assertTrue(dpm.isPackageSuspended(admin, limitedApp))

        // Manually suspend limitedApp too; restore should leave manually suspended apps alone.
        AppRepository.setManualSuspension(limitedApp, true)
        Settings.Secure.putString(
            context.contentResolver,
            MediaSessionMonitorService.ENABLED_NOTIFICATION_LISTENERS,
            selfListener
        )
        NotificationListenerWatchdog.clearPenaltyIfNeeded(context)

        assertFalse(dpm.isPackageSuspended(admin, mediaApp))
        assertTrue(dpm.isPackageSuspended(admin, limitedApp))
        assertTrue(NotificationListenerWatchdog.getPenaltySuspendedPackages(context).isEmpty())
    }

    @Test
    fun `returns NO_ACTION when listener is not expected or already enabled`() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        NotificationListenerWatchdog.recordExpectedEnabled(context, false)

        assertEquals(
            NotificationListenerWatchdog.Outcome.NO_ACTION,
            NotificationListenerWatchdog.enforceIfUnexpectedlyDisabled(context)
        )

        NotificationListenerWatchdog.recordExpectedEnabled(context, true)
        Settings.Secure.putString(
            context.contentResolver,
            MediaSessionMonitorService.ENABLED_NOTIFICATION_LISTENERS,
            selfListener
        )
        assertEquals(
            NotificationListenerWatchdog.Outcome.NO_ACTION,
            NotificationListenerWatchdog.enforceIfUnexpectedlyDisabled(context)
        )
    }
}
