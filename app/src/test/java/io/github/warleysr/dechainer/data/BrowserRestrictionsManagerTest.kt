package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.RestrictionEntry
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.security.TimeSource
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class BrowserRestrictionsManagerTest {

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
    private lateinit var manager: BrowserRestrictionsManager
    private lateinit var clock: FakeTimeSource

    @Before
    fun setUp() {
        DelayLockManager.resetForTest(context)
        clock = FakeTimeSource()
        DelayLockManager.timeSource = clock
        manager = BrowserRestrictionsManager(context)
        context.getSharedPreferences("browser_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        DelayLockManager.resetForTest(context)
    }

    @Test
    fun `browser with CATEGORY_APP_BROWSER is recognized as browser`() {
        val shadowPm = shadowOf(context.packageManager)
        val pkg = "com.example.browser.explicit"

        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_APP_BROWSER)
        }
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = "$pkg.MainActivity"
            }
            this.filter = filter
        }

        shadowPm.addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER),
            resolveInfo
        )

        assertTrue(manager.isBrowser(pkg))
    }

    @Test
    fun `genuine browser handling both generic HTTP and HTTPS is recognized as browser`() {
        val shadowPm = shadowOf(context.packageManager)
        val pkg = "com.example.browser.web"

        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = "$pkg.BrowserActivity"
            }
            filter = IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("http")
                addDataScheme("https")
            }
        }

        val httpIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("http://www.google.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val httpsIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }

        shadowPm.addResolveInfoForIntent(httpIntent, resolveInfo)
        shadowPm.addResolveInfoForIntent(httpsIntent, resolveInfo)

        assertTrue(manager.isBrowser(pkg))
    }

    @Test
    fun `app handling only HTTPS without authority like Cronometer rationale is NOT recognized as browser`() {
        val shadowPm = shadowOf(context.packageManager)
        val pkg = "com.cronometer.android.gold"

        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = "$pkg.PermissionsRationaleActivity"
            }
            filter = IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("https")
                // Notice: no authority/host specified, reproducing Cronometer's manifest bug
            }
        }

        val httpsIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        shadowPm.addResolveInfoForIntent(httpsIntent, resolveInfo)

        // It only handles https, NOT http
        assertFalse(manager.isBrowser(pkg))
    }

    @Test
    fun `app handling deep links with specific domains is NOT recognized as browser`() {
        val shadowPm = shadowOf(context.packageManager)
        val pkg = "com.itau.app"

        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = "$pkg.DeepLinkActivity"
            }
            filter = IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("http")
                addDataScheme("https")
                addDataAuthority("itau.com.br", null)
            }
        }

        val httpIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("http://www.google.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val httpsIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        shadowPm.addResolveInfoForIntent(httpIntent, resolveInfo)
        shadowPm.addResolveInfoForIntent(httpsIntent, resolveInfo)

        assertFalse(manager.isBrowser(pkg))
    }

    @Test
    fun `applyRestrictions pushes ExtensionInstallBlocklist wildcard even without blocked site lists`() {
        val shadowPm = shadowOf(context.packageManager)
        val pkg = "com.microsoft.emmx"
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = "$pkg.MainActivity"
            }
            filter = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_BROWSER)
            }
        }
        shadowPm.addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER),
            resolveInfo
        )

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(DeviceAdmin.component)

        manager.applyRestrictions(installed = true)

        val applied = dpm.getApplicationRestrictions(DeviceAdmin.component, pkg)
        assertArrayEquals(
            arrayOf("*"),
            applied.getStringArray(BrowserRestrictionsManager.EXTENSION_INSTALL_BLOCKLIST_KEY)
        )
        assertTrue(applied.getBoolean("ForceGoogleSafeSearch", false))
    }

    private fun registerBrowser(pkg: String) {
        val shadowPm = shadowOf(context.packageManager)
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = "$pkg.MainActivity"
            }
            filter = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_BROWSER)
            }
        }
        shadowPm.addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER),
            resolveInfo
        )
    }

    @Test
    fun `applyIncognitoRestriction applies policy to Chromium browsers and skips unsupported ones`() {
        val chromePkg = "com.android.chrome"
        val edgePkg = "com.microsoft.emmx"
        val firefoxPkg = "org.mozilla.firefox"
        registerBrowser(chromePkg)
        registerBrowser(edgePkg)
        registerBrowser(firefoxPkg)

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(DeviceAdmin.component)

        val choiceEntry = RestrictionEntry(RestrictionEntry.TYPE_CHOICE, BrowserRestrictionsManager.INCOGNITO_MODE_AVAILABILITY_KEY)
        val intEntry = RestrictionEntry(RestrictionEntry.TYPE_INTEGER, BrowserRestrictionsManager.INCOGNITO_MODE_AVAILABILITY_KEY)

        val customManager = BrowserRestrictionsManager(context) { pkg ->
            when (pkg) {
                chromePkg -> listOf(choiceEntry)
                edgePkg -> listOf(intEntry)
                else -> null
            }
        }

        val applied = customManager.applyIncognitoRestriction()

        assertEquals(listOf(chromePkg, edgePkg), applied)
        assertEquals(
            "1",
            dpm.getApplicationRestrictions(DeviceAdmin.component, chromePkg)
                .getString(BrowserRestrictionsManager.INCOGNITO_MODE_AVAILABILITY_KEY)
        )
        assertEquals(
            1,
            dpm.getApplicationRestrictions(DeviceAdmin.component, edgePkg)
                .getInt(BrowserRestrictionsManager.INCOGNITO_MODE_AVAILABILITY_KEY)
        )
        assertFalse(
            dpm.getApplicationRestrictions(DeviceAdmin.component, firefoxPkg)
                .containsKey(BrowserRestrictionsManager.INCOGNITO_MODE_AVAILABILITY_KEY)
        )
    }

    @Test
    fun `supportsRestrictions returns false for non-compliant browsers even when manifest declares all keys`() {
        NonCompliantBrowsers.clearMemoryCache()
        context.getSharedPreferences(NonCompliantBrowsers.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        val fullRestrictions = listOf(
            RestrictionEntry(RestrictionEntry.TYPE_STRING, "URLBlocklist"),
            RestrictionEntry(RestrictionEntry.TYPE_BOOLEAN, "ForceGoogleSafeSearch"),
            RestrictionEntry(RestrictionEntry.TYPE_STRING, BrowserRestrictionsManager.EXTENSION_INSTALL_BLOCKLIST_KEY)
        )

        val customManager = BrowserRestrictionsManager(
            context = context,
            manifestRestrictionsProvider = { fullRestrictions }
        )

        assertTrue(customManager.supportsRestrictions("com.android.chrome"))
        assertFalse(customManager.supportsRestrictions("net.quetta.browser"))
    }

    private fun registerHttpsBrowser(pkg: String) {
        val shadowPm = shadowOf(context.packageManager)
        shadowPm.installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg }
        })
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = "$pkg.BrowserActivity"
            }
            filter = IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("https")
            }
        }
        val httpsIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        shadowPm.addResolveInfoForIntent(httpsIntent, resolveInfo)
    }

    @Test
    fun `Brave DoH hardening pushes managed bundle and suspends other ACTION_VIEW https browsers`() {
        val firefoxPkg = "org.mozilla.firefox"
        val operaPkg = "com.opera.browser"
        registerHttpsBrowser(BrowserRestrictionsManager.BRAVE_PACKAGE)
        registerHttpsBrowser(firefoxPkg)
        registerHttpsBrowser(operaPkg)

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(DeviceAdmin.component)
        shadowOf(dpm).setActiveAdmin(DeviceAdmin.component)

        val dohUrl = "https://dns.nextdns.io/abc123"
        assertTrue(manager.setDohTemplateUrl(dohUrl) is BrowserRestrictionsManager.PolicyChangeResult.Applied)
        assertTrue(manager.setBravePolicyEnabled(true) is BrowserRestrictionsManager.PolicyChangeResult.Applied)

        val bundle = dpm.getApplicationRestrictions(DeviceAdmin.component, BrowserRestrictionsManager.BRAVE_PACKAGE)
        assertEquals(
            BrowserRestrictionsManager.DNS_OVER_HTTPS_MODE_SECURE,
            bundle.getString(BrowserRestrictionsManager.DNS_OVER_HTTPS_MODE_KEY)
        )
        assertEquals(dohUrl, bundle.getString(BrowserRestrictionsManager.DNS_OVER_HTTPS_TEMPLATES_KEY))
        assertTrue(bundle.getBoolean(BrowserRestrictionsManager.FORCE_GOOGLE_SAFE_SEARCH_KEY, false))
        assertEquals(
            BrowserRestrictionsManager.INCOGNITO_MODE_DISABLED,
            bundle.getInt(BrowserRestrictionsManager.INCOGNITO_MODE_AVAILABILITY_KEY, -1)
        )
        assertArrayEquals(
            arrayOf("*"),
            bundle.getStringArray(BrowserRestrictionsManager.EXTENSION_INSTALL_BLOCKLIST_KEY)
        )
        val blocklist = bundle.getStringArray(BrowserRestrictionsManager.URL_BLOCKLIST_KEY)?.toSet().orEmpty()
        assertTrue("brave://flags" in blocklist)
        assertTrue("chrome://flags" in blocklist)

        assertFalse(dpm.isPackageSuspended(DeviceAdmin.component, BrowserRestrictionsManager.BRAVE_PACKAGE))
        assertTrue(dpm.isPackageSuspended(DeviceAdmin.component, firefoxPkg))
        assertTrue(dpm.isPackageSuspended(DeviceAdmin.component, operaPkg))
    }

    @Test
    fun `disabling Brave policy changing DoH URL or allowing another browser is gated by KEY_BRAVE_POLICY`() {
        val otherBrowser = "org.mozilla.firefox"
        registerHttpsBrowser(BrowserRestrictionsManager.BRAVE_PACKAGE)
        registerHttpsBrowser(otherBrowser)

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(DeviceAdmin.component)
        shadowOf(dpm).setActiveAdmin(DeviceAdmin.component)

        // Invalid template rejected immediately.
        assertTrue(
            manager.setDohTemplateUrl("http://insecure.example/dns-query")
                is BrowserRestrictionsManager.PolicyChangeResult.InvalidTemplate
        )

        manager.setDohTemplateUrl("https://dns.nextdns.io/abc123")
        manager.setBravePolicyEnabled(true)
        assertTrue(dpm.isPackageSuspended(DeviceAdmin.component, otherBrowser))

        // Changing DoH URL while active queues behind KEY_BRAVE_POLICY.
        assertTrue(
            manager.setDohTemplateUrl("https://freedns.controld.com/p0")
                is BrowserRestrictionsManager.PolicyChangeResult.Queued
        )
        assertEquals("https://dns.nextdns.io/abc123", manager.getDohTemplateUrl())

        // Allowing another browser while active also queues behind KEY_BRAVE_POLICY.
        assertTrue(
            manager.setBrowserAllowed(otherBrowser, true)
                is BrowserRestrictionsManager.PolicyChangeResult.AlreadyPending
        )
        assertTrue(dpm.isPackageSuspended(DeviceAdmin.component, otherBrowser))

        // Advance past global delay -> unlock window opens and allows disabling Brave policy.
        clock.elapsedMs += DelayLockManager.getGlobalDelayMs(context)
        assertTrue(manager.setBravePolicyEnabled(false) is BrowserRestrictionsManager.PolicyChangeResult.Applied)
        assertFalse(manager.isBravePolicyEnabled())
        assertFalse(dpm.isPackageSuspended(DeviceAdmin.component, otherBrowser))
    }
}
