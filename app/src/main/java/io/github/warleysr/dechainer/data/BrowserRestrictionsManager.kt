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
import android.net.Uri
import androidx.core.net.toUri

class BrowserRestrictionsManager(
    private val context: Context,
    private val manifestRestrictionsProvider: (String) -> List<RestrictionEntry>? = { packageName ->
        val rm = context.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
        rm.getManifestRestrictions(packageName)
    }
) {

    companion object {
        const val EXTENSION_INSTALL_BLOCKLIST_KEY = "ExtensionInstallBlocklist"
        const val INCOGNITO_MODE_AVAILABILITY_KEY = "IncognitoModeAvailability"
        const val INCOGNITO_MODE_DISABLED = 1
        const val URL_BLOCKLIST_KEY = "URLBlocklist"
        const val FORCE_GOOGLE_SAFE_SEARCH_KEY = "ForceGoogleSafeSearch"
        const val DNS_OVER_HTTPS_MODE_KEY = "DnsOverHttpsMode"
        const val DNS_OVER_HTTPS_MODE_OFF = "off"

        const val POLICY_LOCK_EXTENSIONS = "policy_lock_extensions"
        const val POLICY_DISABLE_INCOGNITO = "policy_disable_incognito"
        const val POLICY_FORCE_SAFESEARCH = "policy_force_safesearch"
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
            "chrome://chrome-urls"
        )

        val ALL_POLICY_KEYS: List<String> = listOf(
            POLICY_LOCK_EXTENSIONS,
            POLICY_DISABLE_INCOGNITO,
            POLICY_FORCE_SAFESEARCH,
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

    fun getPossibleTorrentApps(): Set<String> {
        val pm = context.packageManager

        // 1. Magnet links: magnet scheme is uniquely used by torrent clients
        val magnetIntent = Intent(Intent.ACTION_VIEW, "magnet:?xt=urn:btih:1234567890ABCDEF".toUri())
        val magnetHandlers = pm.queryIntentActivities(
            magnetIntent,
            PackageManager.MATCH_ALL or PackageManager.GET_RESOLVED_FILTER
        ).mapNotNull { it.activityInfo?.packageName }

        // 2. Torrent files: must specifically handle "application/x-bittorrent" or ".torrent" extension
        // Excludes generic file handlers that merely declare wildcards (*/* or application/*)
        val torrentIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse("content://dummy/file.torrent"), "application/x-bittorrent")
        }
        val torrentHandlers = pm.queryIntentActivities(
            torrentIntent,
            PackageManager.MATCH_ALL or PackageManager.GET_RESOLVED_FILTER
        ).filter { resolveInfo ->
            val filter = resolveInfo.filter ?: return@filter false

            // Explicit MIME type application/x-bittorrent (not */* or application/*)
            val hasExplicitMime = filter.typesIterator()?.asSequence()?.any { type ->
                type.equals("application/x-bittorrent", ignoreCase = true)
            } == true

            // Explicit .torrent file extension in data path
            val hasTorrentPath = (0 until filter.countDataPaths()).any { i ->
                val path = filter.getDataPath(i)
                path.path.endsWith(".torrent", ignoreCase = true)
            }

            val hasMagnetScheme = filter.hasDataScheme("magnet")

            hasExplicitMime || hasTorrentPath || hasMagnetScheme
        }.mapNotNull { it.activityInfo?.packageName }

        return (magnetHandlers + torrentHandlers).toSet()
    }

    fun isTorrentApp(packageName: String): Boolean {
        return getPossibleTorrentApps().any { it == packageName }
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
        when (entry?.type) {
            RestrictionEntry.TYPE_CHOICE, RestrictionEntry.TYPE_STRING -> {
                bundle.putString(INCOGNITO_MODE_AVAILABILITY_KEY, INCOGNITO_MODE_DISABLED.toString())
            }
            else -> {
                bundle.putInt(INCOGNITO_MODE_AVAILABILITY_KEY, INCOGNITO_MODE_DISABLED)
            }
        }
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
            } catch (_: SecurityException) {
                // App is not currently Device Owner; skip silently.
            }
        }

        return applied
    }

    fun applyRestrictions(installed: Boolean = false) {
        val json = browserPrefs.getString("blocked_lists_json", null)
        val lockExtensions = isPolicyEnabled(POLICY_LOCK_EXTENSIONS)
        val disableIncognito = isPolicyEnabled(POLICY_DISABLE_INCOGNITO)
        val forceSafeSearch = isPolicyEnabled(POLICY_FORCE_SAFESEARCH)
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

        val urlBlocklist = mutableSetOf<String>().apply {
            addAll(blockedSites)
            if (lockExtensions) addAll(LOCKED_CHROME_URLS)
        }

        getPossibleBrowsers().forEach { info ->
            val packageName = info.activityInfo.packageName
            if (packageName !in CHROMIUM_BROWSER_PACKAGES && !supportsRestrictions(packageName)) return@forEach

            val current = runCatching { AppRepository.getApplicationRestrictions(packageName) }
                .getOrDefault(Bundle())
            val browserRestrictions = Bundle(current)
            // Rebuild managed policy keys from scratch so turning a toggle off actually clears it.
            browserRestrictions.remove(URL_BLOCKLIST_KEY)
            browserRestrictions.remove(EXTENSION_INSTALL_BLOCKLIST_KEY)
            browserRestrictions.remove(INCOGNITO_MODE_AVAILABILITY_KEY)
            browserRestrictions.remove(FORCE_GOOGLE_SAFE_SEARCH_KEY)
            browserRestrictions.remove(DNS_OVER_HTTPS_MODE_KEY)

            if (urlBlocklist.isNotEmpty()) {
                browserRestrictions.putStringArray(URL_BLOCKLIST_KEY, urlBlocklist.toTypedArray())
            }
            if (lockExtensions) {
                browserRestrictions.putStringArray(EXTENSION_INSTALL_BLOCKLIST_KEY, arrayOf("*"))
            }
            if (forceSafeSearch) {
                browserRestrictions.putBoolean(FORCE_GOOGLE_SAFE_SEARCH_KEY, true)
            }
            if (disableDoh) {
                browserRestrictions.putString(DNS_OVER_HTTPS_MODE_KEY, DNS_OVER_HTTPS_MODE_OFF)
            }
            if (disableIncognito) {
                putIncognitoDisabled(browserRestrictions, getIncognitoRestrictionEntry(packageName))
            }

            try {
                AppRepository.setApplicationRestrictions(packageName, browserRestrictions, merge = false)
            } catch (_: SecurityException) {
                // App is not currently Device Owner; skip silently.
            }
        }
    }
}
