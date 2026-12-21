package io.github.warleysr.dechainer.data

import android.content.RestrictionEntry
import android.content.RestrictionsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.os.Bundle
import androidx.core.content.edit
import org.json.JSONArray
import android.content.pm.PackageManager
import androidx.core.net.toUri
import timber.log.Timber

class BrowserRestrictionsManager(
    private val context: Context,
    private val manifestRestrictionsProvider: (String) -> List<RestrictionEntry>? = { packageName ->
        val rm = context.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
        rm.getManifestRestrictions(packageName)
    }
) {

    companion object {
        const val EXTENSION_INSTALL_BLOCKLIST_KEY = "ExtensionInstallBlocklist"
        private const val LEGACY_EXTENSION_INSTALL_FORCELIST_KEY = "ExtensionInstallForcelist"
        const val EXTENSION_INSTALL_ALLOWLIST_KEY = "ExtensionInstallAllowlist"
        const val EXTENSION_DEVELOPER_MODE_SETTINGS_KEY = "ExtensionDeveloperModeSettings"
        const val EXTENSION_DEVELOPER_MODE_DISABLED = 1
        const val INCOGNITO_MODE_AVAILABILITY_KEY = "IncognitoModeAvailability"
        const val INCOGNITO_MODE_DISABLED = 1
        const val URL_BLOCKLIST_KEY = "URLBlocklist"
        const val FORCE_GOOGLE_SAFE_SEARCH_KEY = "ForceGoogleSafeSearch"
        const val FORCE_YOUTUBE_RESTRICT_KEY = "ForceYouTubeRestrict"
        const val FORCE_YOUTUBE_RESTRICT_STRICT = 2
        const val DNS_OVER_HTTPS_MODE_KEY = "DnsOverHttpsMode"
        const val DNS_OVER_HTTPS_MODE_OFF = "off"
        const val BRAVE_VPN_DISABLED_KEY = "BraveVPNDisabled"
        const val TOR_DISABLED_KEY = "TorDisabled"

        private const val BRAVE_PACKAGE_PREFIX = "com.brave.browser"

        const val POLICY_LOCK_EXTENSIONS = "policy_lock_extensions"
        const val POLICY_DISABLE_INCOGNITO = "policy_disable_incognito"
        const val POLICY_FORCE_SAFESEARCH = "policy_force_safesearch"
        const val POLICY_FORCE_YOUTUBE_RESTRICT = "policy_force_youtube_restrict"
        const val POLICY_DISABLE_DOH = "policy_disable_doh"

        const val TITANIUM_BROWSER_PACKAGE = "io.github.jqssun.helium"

        val CHROMIUM_BROWSER_PACKAGES: Set<String> = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary",
            "org.chromium.chrome",
            "com.brave.browser",
            "com.brave.browser_beta",
            "com.brave.browser_nightly",
            "com.microsoft.emmx",
            "app.vanadium.browser",
            TITANIUM_BROWSER_PACKAGE
        )

        val LOCKED_CHROME_URLS: List<String> = listOf(
            "chrome://extensions",
            "chrome://flags",
            "chrome://chrome-urls",
            "chrome-extension://jlbggdgofbcndkkdimpeccablefilpkm",
            "chromewebstore.google.com",
            "chrome.google.com/webstore"
        )

        val ALL_POLICY_KEYS: List<String> = listOf(
            POLICY_LOCK_EXTENSIONS,
            POLICY_DISABLE_INCOGNITO,
            POLICY_FORCE_SAFESEARCH,
            POLICY_FORCE_YOUTUBE_RESTRICT,
            POLICY_DISABLE_DOH
        )
    }

    private val browserPrefs
        get() = context.getSharedPreferences("browser_prefs", Context.MODE_PRIVATE)

    fun isPolicyEnabled(policyKey: String): Boolean =
        browserPrefs.getBoolean(policyKey, true)

    fun readPolicyFlags(): Map<String, Boolean> =
        ALL_POLICY_KEYS.associateWith { isPolicyEnabled(it) }

    fun setPolicyEnabled(policyKey: String, enabled: Boolean) {
        browserPrefs.edit { putBoolean(policyKey, enabled) }
        applyRestrictions()
    }

    fun isKnownChromiumBrowser(packageName: String): Boolean =
        packageName in CHROMIUM_BROWSER_PACKAGES

    fun isBraveBrowser(packageName: String): Boolean =
        packageName.startsWith(BRAVE_PACKAGE_PREFIX)

    private fun isGenericWebFilter(filter: IntentFilter?): Boolean {
        if (filter == null) return false

        // Check if this intent filter is restricted to specific domains (like itau.com.br)
        // A genuine web browser does NOT restrict data authorities to specific domains.
        val hasSpecificAuthority = filter.countDataAuthorities() > 0 &&
                (0 until filter.countDataAuthorities()).none { i ->
                    val host = filter.getDataAuthority(i)?.host
                    host == null || host == "*" || host.isEmpty()
                }

        return !hasSpecificAuthority
    }

    fun getPossibleBrowsers(): List<ResolveInfo> {
        val pm = context.packageManager
        val resolvedPackages = mutableSetOf<String>()
        val results = mutableListOf<ResolveInfo>()

        // 1. Apps explicitly declared as browsers via CATEGORY_APP_BROWSER
        val browserCategoryIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_APP_BROWSER)
        }
        pm.queryIntentActivities(browserCategoryIntent, PackageManager.MATCH_ALL).forEach { resolveInfo ->
            val packageName = resolveInfo.activityInfo?.packageName ?: return@forEach
            if (packageName != context.packageName && resolvedPackages.add(packageName)) {
                results.add(resolveInfo)
            }
        }

        // 2. Apps handling generic HTTP AND HTTPS with CATEGORY_BROWSABLE
        // In accordance with Android standards (AOSP RoleManager.ROLE_BROWSER), a genuine
        // browser must be able to handle BOTH http and https schemes without domain restrictions.
        // Apps with malformed filters handling only https (like health rationale screens) are excluded.
        val httpIntent = Intent(Intent.ACTION_VIEW, "http://www.google.com".toUri()).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val httpsIntent = Intent(Intent.ACTION_VIEW, "https://www.google.com".toUri()).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }

        val httpPackages = mutableMapOf<String, ResolveInfo>()
        pm.queryIntentActivities(
            httpIntent,
            PackageManager.MATCH_ALL or PackageManager.GET_RESOLVED_FILTER
        ).forEach { resolveInfo ->
            val packageName = resolveInfo.activityInfo?.packageName ?: return@forEach
            if (packageName != context.packageName && isGenericWebFilter(resolveInfo.filter)) {
                httpPackages[packageName] = resolveInfo
            }
        }

        val httpsPackages = mutableMapOf<String, ResolveInfo>()
        pm.queryIntentActivities(
            httpsIntent,
            PackageManager.MATCH_ALL or PackageManager.GET_RESOLVED_FILTER
        ).forEach { resolveInfo ->
            val packageName = resolveInfo.activityInfo?.packageName ?: return@forEach
            if (packageName != context.packageName && isGenericWebFilter(resolveInfo.filter)) {
                httpsPackages[packageName] = resolveInfo
            }
        }

        // Only packages that support both http AND https generically qualify as web browsers
        httpPackages.keys.intersect(httpsPackages.keys).forEach { packageName ->
            if (resolvedPackages.add(packageName)) {
                results.add(httpsPackages[packageName] ?: httpPackages[packageName]!!)
            }
        }

        // First-class Chromium-family browsers (including Titanium/Helium) are always recognized
        // when installed, even if their manifest filters are unusual.
        CHROMIUM_BROWSER_PACKAGES.forEach { packageName ->
            if (packageName == context.packageName || !resolvedPackages.add(packageName)) return@forEach
            val installed = runCatching { pm.getApplicationInfo(packageName, 0) }.isSuccess
            if (!installed) {
                resolvedPackages.remove(packageName)
                return@forEach
            }
            results.add(
                ResolveInfo().apply {
                    activityInfo = ActivityInfo().apply {
                        this.packageName = packageName
                        name = ""
                    }
                }
            )
        }

        return results
    }

    fun isBrowser(packageName: String): Boolean {
        return getPossibleBrowsers().any { it.activityInfo?.packageName == packageName }
    }

    fun supportsRestrictions(packageName: String): Boolean {
        if (packageName in CHROMIUM_BROWSER_PACKAGES) return true
        return try {
            val restrictions = manifestRestrictionsProvider(packageName) ?: return false
            restrictions.any { it.key == URL_BLOCKLIST_KEY }
                    && restrictions.any { it.key == FORCE_GOOGLE_SAFE_SEARCH_KEY }
                    && restrictions.any { it.key == EXTENSION_INSTALL_BLOCKLIST_KEY }
        } catch (_: Exception) {
            false
        }
    }

    fun getIncognitoRestrictionEntry(packageName: String): RestrictionEntry? {
        return try {
            manifestRestrictionsProvider(packageName)?.firstOrNull {
                it.key == INCOGNITO_MODE_AVAILABILITY_KEY
            }
        } catch (_: Exception) {
            null
        }
    }

    fun supportsIncognitoRestriction(packageName: String): Boolean {
        return packageName in CHROMIUM_BROWSER_PACKAGES ||
            getIncognitoRestrictionEntry(packageName) != null
    }

    private fun putIncognitoDisabled(bundle: Bundle, entry: RestrictionEntry?) {
        // Chromium-family browsers expect the integer value 1 regardless of manifest entry type.
        bundle.putInt(INCOGNITO_MODE_AVAILABILITY_KEY, INCOGNITO_MODE_DISABLED)
    }

    /**
     * Disables Incognito mode (`IncognitoModeAvailability = 1`) via managed app restrictions
     * on every supported browser (or the subset in [packageNames]).
     * Returns the package names to which the policy was applied.
     */
    fun applyIncognitoRestriction(packageNames: Collection<String>? = null): List<String> {
        val targets = packageNames ?: getPossibleBrowsers().map { it.activityInfo.packageName }
        val applied = mutableListOf<String>()

        targets.forEach { packageName ->
            val entry = getIncognitoRestrictionEntry(packageName)
            if (entry == null && packageName !in CHROMIUM_BROWSER_PACKAGES) return@forEach
            val bundle = Bundle().apply {
                putIncognitoDisabled(this, entry)
            }
            try {
                AppRepository.setApplicationRestrictions(packageName, bundle, merge = true)
                applied.add(packageName)
            } catch (e: SecurityException) {
                Timber.w(e, "Failed to apply incognito restriction to %s", packageName)
            }
        }

        return applied
    }

    private fun parseUrlBlocklist(bundle: Bundle): Set<String> {
        val result = mutableSetOf<String>()
        when (val raw = bundle.get(URL_BLOCKLIST_KEY)) {
            is String -> {
                try {
                    val array = JSONArray(raw)
                    for (i in 0 until array.length()) {
                        array.optString(i).takeIf { it.isNotEmpty() }?.let { result.add(it) }
                    }
                } catch (_: Exception) {
                }
            }
            is Array<*> -> raw.filterIsInstance<String>().forEach { result.add(it) }
            else -> {
                bundle.getStringArray(URL_BLOCKLIST_KEY)?.forEach { result.add(it) }
            }
        }
        return result
    }

    fun applyRestrictions() {
        val json = browserPrefs.getString("blocked_lists_json", null)
        val lockExtensions = isPolicyEnabled(POLICY_LOCK_EXTENSIONS)
        val disableIncognito = isPolicyEnabled(POLICY_DISABLE_INCOGNITO)
        val forceSafeSearch = isPolicyEnabled(POLICY_FORCE_SAFESEARCH)
        val forceYouTubeRestrict = isPolicyEnabled(POLICY_FORCE_YOUTUBE_RESTRICT)
        val disableDoh = isPolicyEnabled(POLICY_DISABLE_DOH)

        val blockedSites = mutableSetOf<String>()
        if (json != null) {
            try {
                val array = JSONArray(json)
                for (i in 0 until array.length()) {
                    val sitesArray = array.getJSONObject(i).getJSONArray("sites")
                    for (j in 0 until sitesArray.length()) {
                        blockedSites.add(sitesArray.getString(j))
                    }
                }
            } catch (_: Exception) {
            }
        }

        getPossibleBrowsers().forEach { info ->
            val packageName = info.activityInfo.packageName
            if (packageName !in CHROMIUM_BROWSER_PACKAGES && !supportsRestrictions(packageName)) return@forEach

            val current = runCatching { AppRepository.getApplicationRestrictions(packageName) }
                .getOrDefault(Bundle())
            val urlBlocklist = mutableSetOf<String>().apply {
                addAll(parseUrlBlocklist(current))
                removeAll(LOCKED_CHROME_URLS)
                addAll(blockedSites)
                if (lockExtensions) addAll(LOCKED_CHROME_URLS)
            }
            val browserRestrictions = Bundle(current)
            // Rebuild managed policy keys from scratch so turning a toggle off actually clears it.
            browserRestrictions.remove(URL_BLOCKLIST_KEY)
            browserRestrictions.remove(EXTENSION_INSTALL_BLOCKLIST_KEY)
            browserRestrictions.remove(LEGACY_EXTENSION_INSTALL_FORCELIST_KEY)
            browserRestrictions.remove(EXTENSION_INSTALL_ALLOWLIST_KEY)
            browserRestrictions.remove(EXTENSION_DEVELOPER_MODE_SETTINGS_KEY)
            browserRestrictions.remove(INCOGNITO_MODE_AVAILABILITY_KEY)
            browserRestrictions.remove(FORCE_GOOGLE_SAFE_SEARCH_KEY)
            browserRestrictions.remove(FORCE_YOUTUBE_RESTRICT_KEY)
            browserRestrictions.remove(DNS_OVER_HTTPS_MODE_KEY)
            browserRestrictions.remove(BRAVE_VPN_DISABLED_KEY)
            browserRestrictions.remove(TOR_DISABLED_KEY)

            if (urlBlocklist.isNotEmpty()) {
                browserRestrictions.putString(
                    URL_BLOCKLIST_KEY,
                    JSONArray(urlBlocklist.toList()).toString()
                )
            }
            if (lockExtensions) {
                browserRestrictions.putInt(
                    EXTENSION_DEVELOPER_MODE_SETTINGS_KEY,
                    EXTENSION_DEVELOPER_MODE_DISABLED
                )
            }
            if (forceSafeSearch) {
                browserRestrictions.putBoolean(FORCE_GOOGLE_SAFE_SEARCH_KEY, true)
            }
            if (forceYouTubeRestrict) {
                browserRestrictions.putInt(
                    FORCE_YOUTUBE_RESTRICT_KEY,
                    FORCE_YOUTUBE_RESTRICT_STRICT
                )
            }
            if (disableDoh) {
                browserRestrictions.putString(DNS_OVER_HTTPS_MODE_KEY, DNS_OVER_HTTPS_MODE_OFF)
            }
            if (disableIncognito) {
                putIncognitoDisabled(browserRestrictions, getIncognitoRestrictionEntry(packageName))
            }
            if (isBraveBrowser(packageName)) {
                browserRestrictions.putBoolean(BRAVE_VPN_DISABLED_KEY, true)
                browserRestrictions.putBoolean(TOR_DISABLED_KEY, true)
            }

            try {
                AppRepository.setApplicationRestrictions(packageName, browserRestrictions, merge = false)
            } catch (e: SecurityException) {
                Timber.w(e, "Failed to apply browser restrictions to %s", packageName)
            }
        }
    }
}
