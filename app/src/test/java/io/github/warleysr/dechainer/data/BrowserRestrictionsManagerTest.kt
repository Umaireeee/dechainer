package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.RestrictionEntry
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class BrowserRestrictionsManagerTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var manager: BrowserRestrictionsManager

    @Before
    fun setUp() {
        manager = BrowserRestrictionsManager(context)
        context.getSharedPreferences("browser_prefs", Context.MODE_PRIVATE).edit().clear().commit()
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

    private fun parseBlocklist(bundle: android.os.Bundle): Set<String> {
        val raw = bundle.getString(BrowserRestrictionsManager.URL_BLOCKLIST_KEY)
        assertNotNull("URLBlocklist must be stored as a JSON string", raw)
        val array = org.json.JSONArray(raw)
        return (0 until array.length()).map { array.getString(it) }.toSet()
    }

    @Test
    fun `applyRestrictions enforces extension lock via JSON URLBlocklist without extension install policies`() {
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

        manager.applyRestrictions()

        val applied = dpm.getApplicationRestrictions(DeviceAdmin.component, pkg)
        assertFalse(applied.containsKey(BrowserRestrictionsManager.EXTENSION_INSTALL_BLOCKLIST_KEY))
        assertFalse(applied.containsKey(BrowserRestrictionsManager.EXTENSION_INSTALL_ALLOWLIST_KEY))
        assertFalse(applied.containsKey("ExtensionInstallForcelist"))
        assertTrue(applied.getStringArray(BrowserRestrictionsManager.URL_BLOCKLIST_KEY) == null)
        assertEquals(
            BrowserRestrictionsManager.LOCKED_CHROME_URLS.toSet(),
            parseBlocklist(applied)
        )
        assertEquals(
            1,
            applied.getInt(BrowserRestrictionsManager.EXTENSION_DEVELOPER_MODE_SETTINGS_KEY, -1)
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
    fun `applyRestrictions writes exact managed keys for Titanium and Chromium and never blocks chrome policy`() {
        val titanium = BrowserRestrictionsManager.TITANIUM_BROWSER_PACKAGE
        val chrome = "com.android.chrome"
        registerBrowser(titanium)
        registerBrowser(chrome)

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(DeviceAdmin.component)

        manager.applyRestrictions()

        listOf(titanium, chrome).forEach { pkg ->
            val applied = dpm.getApplicationRestrictions(DeviceAdmin.component, pkg)
            assertFalse(applied.containsKey(BrowserRestrictionsManager.EXTENSION_INSTALL_BLOCKLIST_KEY))
            assertFalse(applied.containsKey(BrowserRestrictionsManager.EXTENSION_INSTALL_ALLOWLIST_KEY))
            assertFalse(applied.containsKey("ExtensionInstallForcelist"))
            val urls = parseBlocklist(applied)
            assertEquals(
                setOf(
                    "chrome://extensions",
                    "chrome://flags",
                    "chrome://chrome-urls",
                    "chrome-extension://jlbggdgofbcndkkdimpeccablefilpkm",
                    "chromewebstore.google.com",
                    "chrome.google.com/webstore"
                ),
                urls
            )
            assertFalse(urls.contains("chrome://policy"))

            assertEquals(
                1,
                applied.getInt(BrowserRestrictionsManager.EXTENSION_DEVELOPER_MODE_SETTINGS_KEY, -1)
            )

            val incognito = applied.get(BrowserRestrictionsManager.INCOGNITO_MODE_AVAILABILITY_KEY)
            assertTrue("Incognito restriction must be an Int", incognito is Int)
            assertEquals(1, incognito as Int)
            assertTrue(applied.getBoolean(BrowserRestrictionsManager.FORCE_GOOGLE_SAFE_SEARCH_KEY, false))
            assertEquals(
                "off",
                applied.getString(BrowserRestrictionsManager.DNS_OVER_HTTPS_MODE_KEY)
            )
        }
    }

    @Test
    fun `turning extension lock off removes extension policies and only extension URLs from URLBlocklist`() {
        val chrome = "com.android.chrome"
        registerBrowser(chrome)

        context.getSharedPreferences("browser_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean(BrowserRestrictionsManager.POLICY_LOCK_EXTENSIONS, false)
            .putString("blocked_lists_json", """[{"id":"1","title":"list","sites":["example.com"]}]""")
            .commit()

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(DeviceAdmin.component)

        val seeded = android.os.Bundle().apply {
            putString(
                BrowserRestrictionsManager.URL_BLOCKLIST_KEY,
                org.json.JSONArray(
                    listOf(
                        "chrome://extensions",
                        "chrome-extension://jlbggdgofbcndkkdimpeccablefilpkm",
                        "kept.example"
                    )
                ).toString()
            )
            putStringArray(BrowserRestrictionsManager.EXTENSION_INSTALL_BLOCKLIST_KEY, arrayOf("*"))
            putStringArray(
                BrowserRestrictionsManager.EXTENSION_INSTALL_ALLOWLIST_KEY,
                arrayOf("jlbggdgofbcndkkdimpeccablefilpkm")
            )
            putString("ExtensionInstallForcelist", "jlbggdgofbcndkkdimpeccablefilpkm;https://clients2.google.com/service/update2/crx")
            putInt(BrowserRestrictionsManager.EXTENSION_DEVELOPER_MODE_SETTINGS_KEY, 1)
        }
        dpm.setApplicationRestrictions(DeviceAdmin.component, chrome, seeded)

        manager.applyRestrictions()

        val applied = dpm.getApplicationRestrictions(DeviceAdmin.component, chrome)
        assertFalse(applied.containsKey("ExtensionInstallForcelist"))
        assertFalse(applied.containsKey(BrowserRestrictionsManager.EXTENSION_INSTALL_ALLOWLIST_KEY))
        assertFalse(applied.containsKey(BrowserRestrictionsManager.EXTENSION_INSTALL_BLOCKLIST_KEY))
        assertFalse(applied.containsKey(BrowserRestrictionsManager.EXTENSION_DEVELOPER_MODE_SETTINGS_KEY))

        val urls = parseBlocklist(applied)
        assertEquals(setOf("example.com", "kept.example"), urls)
        assertFalse(urls.any { it.startsWith("chrome://") })
        assertFalse(urls.contains("chrome-extension://jlbggdgofbcndkkdimpeccablefilpkm"))
        assertFalse(urls.contains("chromewebstore.google.com"))
        assertFalse(urls.contains("chrome.google.com/webstore"))
    }

    @Test
    fun `applyRestrictions merges locked extension URLs with existing URLBlocklist and blocked sites`() {
        val chrome = "com.android.chrome"
        registerBrowser(chrome)

        context.getSharedPreferences("browser_prefs", Context.MODE_PRIVATE).edit()
            .putString(
                "blocked_lists_json",
                """[{"id":"1","title":"list","sites":["example.com","shared.example"]}]"""
            )
            .commit()

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(DeviceAdmin.component)

        val seeded = android.os.Bundle().apply {
            putString(
                BrowserRestrictionsManager.URL_BLOCKLIST_KEY,
                org.json.JSONArray(listOf("existing.example", "shared.example")).toString()
            )
        }
        dpm.setApplicationRestrictions(DeviceAdmin.component, chrome, seeded)

        manager.applyRestrictions()

        val applied = dpm.getApplicationRestrictions(DeviceAdmin.component, chrome)
        val urls = parseBlocklist(applied)
        assertEquals(
            setOf("example.com", "shared.example", "existing.example") +
                BrowserRestrictionsManager.LOCKED_CHROME_URLS,
            urls
        )
    }

    @Test
    fun `applyRestrictions preserves ForceYouTubeRestrict and other policy keys`() {
        val chrome = "com.android.chrome"
        registerBrowser(chrome)

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(DeviceAdmin.component)
        val seeded = android.os.Bundle().apply {
            putInt(BrowserRestrictionsManager.FORCE_YOUTUBE_RESTRICT_KEY, 2)
        }
        dpm.setApplicationRestrictions(DeviceAdmin.component, chrome, seeded)

        manager.applyRestrictions()

        val applied = dpm.getApplicationRestrictions(DeviceAdmin.component, chrome)
        assertEquals(
            2,
            applied.getInt(BrowserRestrictionsManager.FORCE_YOUTUBE_RESTRICT_KEY, -1)
        )
        assertTrue(applied.getBoolean(BrowserRestrictionsManager.FORCE_GOOGLE_SAFE_SEARCH_KEY, false))
        assertEquals(
            "off",
            applied.getString(BrowserRestrictionsManager.DNS_OVER_HTTPS_MODE_KEY)
        )
        assertEquals(1, applied.getInt(BrowserRestrictionsManager.INCOGNITO_MODE_AVAILABILITY_KEY, -1))
    }

    @Test
    fun `applyRestrictions writes Brave VPN and Tor disable policies only for Brave packages`() {
        val brave = "com.brave.browser"
        val chrome = "com.android.chrome"
        registerBrowser(brave)
        registerBrowser(chrome)

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(DeviceAdmin.component)

        manager.applyRestrictions()

        val braveRestrictions = dpm.getApplicationRestrictions(DeviceAdmin.component, brave)
        assertTrue(braveRestrictions.getBoolean(BrowserRestrictionsManager.BRAVE_VPN_DISABLED_KEY, false))
        assertTrue(braveRestrictions.getBoolean(BrowserRestrictionsManager.TOR_DISABLED_KEY, false))
        assertEquals(
            true,
            braveRestrictions.get(BrowserRestrictionsManager.BRAVE_VPN_DISABLED_KEY)
        )
        assertEquals(
            true,
            braveRestrictions.get(BrowserRestrictionsManager.TOR_DISABLED_KEY)
        )

        val chromeRestrictions = dpm.getApplicationRestrictions(DeviceAdmin.component, chrome)
        assertFalse(chromeRestrictions.containsKey(BrowserRestrictionsManager.BRAVE_VPN_DISABLED_KEY))
        assertFalse(chromeRestrictions.containsKey(BrowserRestrictionsManager.TOR_DISABLED_KEY))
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
        listOf(chromePkg, edgePkg).forEach { pkg ->
            val bundle = dpm.getApplicationRestrictions(DeviceAdmin.component, pkg)
            val value = bundle.get(BrowserRestrictionsManager.INCOGNITO_MODE_AVAILABILITY_KEY)
            assertTrue("Incognito restriction for $pkg must be stored as Int", value is Int)
            assertEquals(1, value as Int)
        }
        assertFalse(
            dpm.getApplicationRestrictions(DeviceAdmin.component, firefoxPkg)
                .containsKey(BrowserRestrictionsManager.INCOGNITO_MODE_AVAILABILITY_KEY)
        )
    }

}
