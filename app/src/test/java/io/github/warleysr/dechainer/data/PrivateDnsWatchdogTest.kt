package io.github.warleysr.dechainer.data

import android.Manifest
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class PrivateDnsWatchdogTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val dpm: DevicePolicyManager
        get() = context.getSystemService(DevicePolicyManager::class.java)
    private val admin: ComponentName
        get() = ComponentName(context, DechainerDeviceAdminReceiver::class.java)

    private lateinit var originalWatchdogExecutor: (Runnable) -> Unit
    private lateinit var originalRestorePrivateDns: (Context, String) -> Unit
    private lateinit var originalWriteGlobalSettings: (Context, String) -> Unit

    private fun setSmartDnsState(enabled: Boolean, fallback: Boolean = false) {
        context.getSharedPreferences(SmartPrivateDnsEngine.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(SmartPrivateDnsEngine.KEY_ENABLED, enabled)
            .putBoolean(SmartPrivateDnsEngine.KEY_FALLBACK_ACTIVE, fallback)
            .commit()
    }

    private fun tamperSettings(mode: String = "opportunistic", specifier: String = "") {
        Settings.Global.putString(context.contentResolver, "private_dns_mode", mode)
        Settings.Global.putString(context.contentResolver, "private_dns_specifier", specifier)
    }

    private fun privateDnsMode(): String? =
        Settings.Global.getString(context.contentResolver, "private_dns_mode")

    private fun privateDnsSpecifier(): String? =
        Settings.Global.getString(context.contentResolver, "private_dns_specifier")

    private fun privateDnsRestrictionActive(): Boolean =
        context.getSystemService(UserManager::class.java)
            ?.hasUserRestriction(UserManager.DISALLOW_CONFIG_PRIVATE_DNS) == true

    private fun drainMainLooper() {
        shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
    }

    @Before
    fun setUp() {
        originalWatchdogExecutor = SmartPrivateDnsEngine.watchdogExecutor
        originalRestorePrivateDns = SmartPrivateDnsEngine.restorePrivateDnsWithDeviceAdmin
        originalWriteGlobalSettings = SmartPrivateDnsEngine.writeGlobalPrivateDnsSettings
        SmartPrivateDnsEngine.watchdogExecutor = { it.run() }
        shadowOf(dpm).setDeviceOwner(admin)
        shadowOf(dpm).setActiveAdmin(admin)
        shadowOf(context as Application).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(SmartPrivateDnsEngine.PRIVATE_DNS_GUARD_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.getSharedPreferences(SmartPrivateDnsEngine.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        runCatching { dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS) }
        tamperSettings()
    }

    @After
    fun tearDown() {
        SmartPrivateDnsEngine.watchdogExecutor = originalWatchdogExecutor
        SmartPrivateDnsEngine.restorePrivateDnsWithDeviceAdmin = originalRestorePrivateDns
        SmartPrivateDnsEngine.writeGlobalPrivateDnsSettings = originalWriteGlobalSettings
        runCatching { dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS) }
    }

    @Test
    fun `smart private dns tamper snaps back to default safe host without network probe`() {
        setSmartDnsState(enabled = true)
        tamperSettings(mode = "off", specifier = "evil.example")

        val changed = SmartPrivateDnsEngine.enforcePrivateDnsPolicy(context)

        assertTrue(changed)
        assertEquals("hostname", privateDnsMode())
        assertEquals(SmartPrivateDnsEngine.DEFAULT_SAFE_HOST, privateDnsSpecifier())
        drainMainLooper()
    }

    @Test
    fun `smart private dns snap-back uses persisted last active safe host`() {
        SmartPrivateDnsEngine.recordAppliedSafeHost(context, "family.cloudflare-dns.com")
        setSmartDnsState(enabled = true)
        tamperSettings(mode = "opportunistic", specifier = "family.adguard-dns.com")

        val changed = SmartPrivateDnsEngine.enforcePrivateDnsPolicy(context)

        assertTrue(changed)
        assertEquals("hostname", privateDnsMode())
        assertEquals("family.cloudflare-dns.com", privateDnsSpecifier())
        assertEquals(
            "family.cloudflare-dns.com",
            SmartPrivateDnsEngine.lastAppliedSafeHost(context)
        )
        drainMainLooper()
    }

    @Test
    fun `coalesced settings observer snaps back after short guard delay`() {
        setSmartDnsState(enabled = true)
        tamperSettings(mode = "off", specifier = "")

        SmartPrivateDnsEngine.onPrivateDnsSettingsChanged(context)
        SmartPrivateDnsEngine.onPrivateDnsSettingsChanged(context)
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)

        assertEquals("hostname", privateDnsMode())
        assertEquals(SmartPrivateDnsEngine.DEFAULT_SAFE_HOST, privateDnsSpecifier())
    }

    @Test
    fun `smart private dns matching settings are skipped to avoid observer loops`() {
        setSmartDnsState(enabled = true)
        Settings.Global.putString(context.contentResolver, "private_dns_mode", "hostname")
        Settings.Global.putString(
            context.contentResolver,
            "private_dns_specifier",
            SmartPrivateDnsEngine.DEFAULT_SAFE_HOST
        )

        val changed = SmartPrivateDnsEngine.enforcePrivateDnsPolicy(context)

        assertFalse(changed)
        assertEquals("hostname", privateDnsMode())
        assertEquals(SmartPrivateDnsEngine.DEFAULT_SAFE_HOST, privateDnsSpecifier())
        drainMainLooper()
    }

    @Test
    fun `smart private dns skips snap-back during verified online opportunistic fallback`() {
        setSmartDnsState(enabled = true, fallback = true)
        tamperSettings(mode = "opportunistic", specifier = "")

        val changed = SmartPrivateDnsEngine.enforcePrivateDnsPolicy(context)

        assertFalse(changed)
        assertEquals("opportunistic", privateDnsMode())
        assertEquals("", privateDnsSpecifier())
        drainMainLooper()
    }

    @Test
    fun `disallow config private dns snaps back even when smart dns is off`() {
        SmartPrivateDnsEngine.recordAppliedSafeHost(context, "adult-filter-dns.cleanbrowsing.org")
        setSmartDnsState(enabled = false)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS)
        tamperSettings(mode = "opportunistic", specifier = "dns.google")

        val changed = SmartPrivateDnsEngine.enforcePrivateDnsPolicy(context)

        assertTrue(changed)
        assertEquals("hostname", privateDnsMode())
        assertEquals("adult-filter-dns.cleanbrowsing.org", privateDnsSpecifier())
        runCatching { dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS) }
        drainMainLooper()
    }

    @Test
    fun `disallow config private dns overrides opportunistic fallback`() {
        setSmartDnsState(enabled = true, fallback = true)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS)
        tamperSettings(mode = "opportunistic", specifier = "")

        val changed = SmartPrivateDnsEngine.enforcePrivateDnsPolicy(context)

        assertTrue(changed)
        assertEquals("hostname", privateDnsMode())
        assertEquals(SmartPrivateDnsEngine.DEFAULT_SAFE_HOST, privateDnsSpecifier())
        runCatching { dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS) }
        drainMainLooper()
    }

    @Test
    fun `settings global fallback clears and reapplies disallow config restriction around write`() {
        setSmartDnsState(enabled = true)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS)
        tamperSettings(mode = "off", specifier = "evil.example")

        var restrictionActiveDuringWrite = true
        var wroteFallback = false
        SmartPrivateDnsEngine.restorePrivateDnsWithDeviceAdmin = { _, _ -> }
        SmartPrivateDnsEngine.writeGlobalPrivateDnsSettings = { ctx, expectedHost ->
            wroteFallback = true
            restrictionActiveDuringWrite = privateDnsRestrictionActive()
            originalWriteGlobalSettings(ctx, expectedHost)
        }

        val changed = SmartPrivateDnsEngine.enforcePrivateDnsPolicy(context)

        assertTrue(changed)
        assertTrue(wroteFallback)
        assertFalse(restrictionActiveDuringWrite)
        assertTrue(privateDnsRestrictionActive())
        assertEquals("hostname", privateDnsMode())
        assertEquals(SmartPrivateDnsEngine.DEFAULT_SAFE_HOST, privateDnsSpecifier())
    }

    @Test
    fun `three consecutive hostname to off tampers all snap back`() {
        setSmartDnsState(enabled = true)
        tamperSettings(mode = "hostname", specifier = SmartPrivateDnsEngine.DEFAULT_SAFE_HOST)

        repeat(3) { index ->
            tamperSettings(mode = "off", specifier = "evil$index.example")
            SmartPrivateDnsEngine.onPrivateDnsSettingsChanged(context)
            drainMainLooper()

            assertEquals("hostname", privateDnsMode())
            assertEquals(SmartPrivateDnsEngine.DEFAULT_SAFE_HOST, privateDnsSpecifier())
        }
    }

    @Test
    fun `three consecutive tampers snap back while disallow config private dns is active`() {
        setSmartDnsState(enabled = false)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS)
        tamperSettings(mode = "hostname", specifier = SmartPrivateDnsEngine.DEFAULT_SAFE_HOST)

        try {
            repeat(3) { index ->
                tamperSettings(mode = "off", specifier = "evil$index.example")
                SmartPrivateDnsEngine.onPrivateDnsSettingsChanged(context)
                drainMainLooper()

                assertEquals("hostname", privateDnsMode())
                assertEquals(SmartPrivateDnsEngine.DEFAULT_SAFE_HOST, privateDnsSpecifier())
            }
        } finally {
            runCatching { dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS) }
            drainMainLooper()
        }
    }
}
