package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.RestrictionEntry
import android.content.RestrictionsManager
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Bundle
import androidx.core.content.edit
import androidx.core.net.toUri
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.security.DelayLockManager
import org.json.JSONArray
import java.net.URI

class BrowserRestrictionsManager(
    private val context: Context,
    private val nonCompliantPackageChecker: (String) -> Boolean = { packageName ->
        NonCompliantBrowsers.isNonCompliant(context, packageName)
    },
    private val manifestRestrictionsProvider: (String) -> List<RestrictionEntry>? = { packageName ->
        val rm = context.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
        rm.getManifestRestrictions(packageName)
    }
) {

    sealed interface PolicyChangeResult {
        data object Applied : PolicyChangeResult
        data class Queued(val entry: DelayLockManager.DelayEntry) : PolicyChangeResult
        data class AlreadyPending(val entry: DelayLockManager.DelayEntry) : PolicyChangeResult
        data class InvalidTemplate(val reason: String) : PolicyChangeResult
    }

    data class HardeningResult(
        val braveConfigured: Boolean,
        val suspendedBrowsers: List<String>,
        val unsuspendedBrowsers: List<String>
    )

    companion object {
        const val PREFS_NAME = "browser_prefs"
        const val BRAVE_PACKAGE = "com.brave.browser"

        const val EXTENSION_INSTALL_BLOCKLIST_KEY = "ExtensionInstallBlocklist"
        const val INCOGNITO_MODE_AVAILABILITY_KEY = "IncognitoModeAvailability"
        const val INCOGNITO_MODE_DISABLED = 1
        const val DNS_OVER_HTTPS_MODE_KEY = "DnsOverHttpsMode"
        const val DNS_OVER_HTTPS_MODE_SECURE = "secure"
        const val DNS_OVER_HTTPS_TEMPLATES_KEY = "DnsOverHttpsTemplates"
        const val FORCE_GOOGLE_SAFE_SEARCH_KEY = "ForceGoogleSafeSearch"
        const val URL_BLOCKLIST_KEY = "URLBlocklist"

        val MANDATORY_BRAVE_BLOCKLIST: List<String> = listOf(
            "brave://flags",
            "chrome://flags"
        )

        private const val KEY_BLOCKED_LISTS_JSON = "blocked_lists_json"
        private const val KEY_BRAVE_POLICY_ENABLED = "brave_policy_enabled"
        private const val KEY_DOH_TEMPLATE_URL = "brave_doh_template_url"
        private const val KEY_ALLOWED_BROWSERS = "brave_allowed_browsers"
        private const val KEY_SUSPENDED_BY_POLICY = "brave_suspended_browsers"

        fun isSuspendedByPolicy(context: Context, packageName: String): Boolean {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return packageName in prefs.getStringSet(KEY_SUSPENDED_BY_POLICY, emptySet()).orEmpty()
        }

        fun isValidDohTemplate(url: String): Boolean {
            val trimmed = url.trim()
            if (!trimmed.startsWith("https://", ignoreCase = true)) return false
            val withoutVars = trimmed.substringBefore('{')
            return runCatching {
                val uri = URI(withoutVars)
                !uri.host.isNullOrBlank()
            }.getOrDefault(false)
        }
    }

    private fun prefs() = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isBravePolicyEnabled(): Boolean =
        prefs().getBoolean(KEY_BRAVE_POLICY_ENABLED, false)

    fun getDohTemplateUrl(): String =
        prefs().getString(KEY_DOH_TEMPLATE_URL, "").orEmpty()

    fun getAllowedBrowsers(): Set<String> =
        prefs().getStringSet(KEY_ALLOWED_BROWSERS, emptySet()).orEmpty().toSet()

    fun getSuspendedBrowsersByPolicy(): Set<String> =
        prefs().getStringSet(KEY_SUSPENDED_BY_POLICY, emptySet()).orEmpty().toSet()

    fun setBravePolicyEnabled(enabled: Boolean): PolicyChangeResult {
        val app = context.applicationContext
        if (enabled) {
            prefs().edit(commit = true) { putBoolean(KEY_BRAVE_POLICY_ENABLED, true) }
            applyBraveHardening()
            return PolicyChangeResult.Applied
        }

        if (!isBravePolicyEnabled()) {
            return PolicyChangeResult.Applied
        }

        if (DelayLockManager.isUnlocked(app, DelayLockManager.KEY_BRAVE_POLICY)) {
            DelayLockManager.consumeUnlock(app, DelayLockManager.KEY_BRAVE_POLICY)
            val suspendedByPolicy = getSuspendedBrowsersByPolicy()
            prefs().edit(commit = true) {
                putBoolean(KEY_BRAVE_POLICY_ENABLED, false)
                remove(KEY_SUSPENDED_BY_POLICY)
            }
            val releasable = suspendedByPolicy.filterNot { pkg ->
                UsageLimitEngine.shouldKeepSuspended(app, pkg, ignoreBrowserPolicy = true)
            }
            if (releasable.isNotEmpty()) {
                suspendViaDpm(releasable.toTypedArray(), false)
            }
            return PolicyChangeResult.Applied
        }

        return queueBravePolicyUnlock("Disable Brave DoH policy")
    }

    fun setDohTemplateUrl(templateUrl: String): PolicyChangeResult {
        val app = context.applicationContext
        val trimmed = templateUrl.trim()
        if (trimmed.isNotEmpty() && !isValidDohTemplate(trimmed)) {
            return PolicyChangeResult.InvalidTemplate("DoH template must be a valid https:// URL")
        }

        val current = getDohTemplateUrl()
        if (trimmed == current) {
            return PolicyChangeResult.Applied
        }

        val requiresGate = isBravePolicyEnabled() && current.isNotEmpty()
        if (requiresGate) {
            if (!DelayLockManager.isUnlocked(app, DelayLockManager.KEY_BRAVE_POLICY)) {
                return queueBravePolicyUnlock("Change Brave DoH template")
            }
            DelayLockManager.consumeUnlock(app, DelayLockManager.KEY_BRAVE_POLICY)
        }

        prefs().edit(commit = true) { putString(KEY_DOH_TEMPLATE_URL, trimmed) }
        if (isBravePolicyEnabled()) {
            applyBraveHardening()
        }
        return PolicyChangeResult.Applied
    }

    fun setBrowserAllowed(packageName: String, allowed: Boolean): PolicyChangeResult {
        val app = context.applicationContext
        if (packageName == BRAVE_PACKAGE || packageName == app.packageName) {
            return PolicyChangeResult.Applied
        }
        val current = getAllowedBrowsers().toMutableSet()
        if (allowed) {
            if (packageName in current) return PolicyChangeResult.Applied
            if (isBravePolicyEnabled()) {
                if (!DelayLockManager.isUnlocked(app, DelayLockManager.KEY_BRAVE_POLICY)) {
                    return queueBravePolicyUnlock("Allow browser $packageName")
                }
                DelayLockManager.consumeUnlock(app, DelayLockManager.KEY_BRAVE_POLICY)
            }
            current.add(packageName)
            prefs().edit(commit = true) { putStringSet(KEY_ALLOWED_BROWSERS, current) }
            if (isBravePolicyEnabled()) {
                applyBraveHardening()
            }
            return PolicyChangeResult.Applied
        } else {
            if (current.remove(packageName)) {
                prefs().edit(commit = true) { putStringSet(KEY_ALLOWED_BROWSERS, current) }
            }
            if (isBravePolicyEnabled()) {
                applyBraveHardening()
            }
            return PolicyChangeResult.Applied
        }
    }

    fun buildBraveRestrictionsBundle(
        dohTemplate: String = getDohTemplateUrl(),
        extraBlockedUrls: Set<String> = loadBlockedSites()
    ): Bundle = Bundle().apply {
        if (dohTemplate.isNotBlank()) {
            putString(DNS_OVER_HTTPS_MODE_KEY, DNS_OVER_HTTPS_MODE_SECURE)
            putString(DNS_OVER_HTTPS_TEMPLATES_KEY, dohTemplate.trim())
        }
        putBoolean(FORCE_GOOGLE_SAFE_SEARCH_KEY, true)
        putInt(INCOGNITO_MODE_AVAILABILITY_KEY, INCOGNITO_MODE_DISABLED)
        putStringArray(EXTENSION_INSTALL_BLOCKLIST_KEY, arrayOf("*"))
        val combinedBlocklist = (extraBlockedUrls + MANDATORY_BRAVE_BLOCKLIST).toTypedArray()
        putStringArray(URL_BLOCKLIST_KEY, combinedBlocklist)
    }

    /**
     * Pushes Chromium managed policies (DoH over HTTPS port 443, SafeSearch, no Incognito,
     * extension blocklist, flags blocklist) to Brave and suspends all other installed browsers
     * discovered via `ACTION_VIEW` `https://` and browser category resolution (excluding Brave
     * and explicitly allowed browsers).
     */
    fun applyBraveHardening(): HardeningResult {
        val app = context.applicationContext
        val bundle = buildBraveRestrictionsBundle()
        val braveConfigured = setMergedApplicationRestrictions(BRAVE_PACKAGE, bundle)

        val discovered = getHttpsAndCategoryBrowserPackages()
        val allowed = getAllowedBrowsers()
        val toSuspend = discovered.filter { pkg ->
            pkg != BRAVE_PACKAGE && pkg != app.packageName && pkg !in allowed
        }

        val previousSuspended = getSuspendedBrowsersByPolicy()
        val suspendedNow = mutableListOf<String>()
        if (toSuspend.isNotEmpty() && suspendViaDpm(toSuspend.toTypedArray(), true)) {
            toSuspend.forEach { pkg ->
                suspendedNow.add(pkg)
                if (pkg !in previousSuspended) {
                    SuspensionLogRepository.log(
                        app,
                        pkg,
                        SuspensionReason.UNSUPPORTED_BROWSER,
                        "Non-Brave browser suspended by Brave DoH policy"
                    )
                }
            }
        }

        val nextSuspendedSet = suspendedNow.toSet()
        prefs().edit(commit = true) { putStringSet(KEY_SUSPENDED_BY_POLICY, nextSuspendedSet) }

        val dropped = previousSuspended - nextSuspendedSet
        val unsuspended = dropped.filterNot { pkg ->
            UsageLimitEngine.shouldKeepSuspended(app, pkg, ignoreBrowserPolicy = true)
        }
        if (unsuspended.isNotEmpty()) {
            suspendViaDpm(unsuspended.toTypedArray(), false)
        }

        return HardeningResult(
            braveConfigured = braveConfigured,
            suspendedBrowsers = suspendedNow,
            unsuspendedBrowsers = unsuspended
        )
    }

    private fun queueBravePolicyUnlock(label: String): PolicyChangeResult {
        val app = context.applicationContext
        return when (val q = DelayLockManager.queueUnlock(app, DelayLockManager.KEY_BRAVE_POLICY, label)) {
            is DelayLockManager.QueueResult.Queued -> PolicyChangeResult.Queued(q.entry)
            is DelayLockManager.QueueResult.AlreadyPending -> PolicyChangeResult.AlreadyPending(q.entry)
            is DelayLockManager.QueueResult.AlreadyUnlocked -> PolicyChangeResult.AlreadyPending(q.entry)
        }
    }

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

    private fun getHttpsAndCategoryBrowserPackages(): Set<String> {
        val pm = context.packageManager
        val packages = getPossibleBrowsers()
            .mapNotNullTo(mutableSetOf()) { it.activityInfo?.packageName }

        val httpsIntent = Intent(Intent.ACTION_VIEW, "https://www.google.com".toUri()).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        pm.queryIntentActivities(
            httpsIntent,
            PackageManager.MATCH_ALL or PackageManager.GET_RESOLVED_FILTER
        ).forEach { resolveInfo ->
            val pkg = resolveInfo.activityInfo?.packageName ?: return@forEach
            if (pkg == context.packageName) return@forEach
            if (resolveInfo.filter == null || isGenericWebFilter(resolveInfo.filter)) {
                packages.add(pkg)
            }
        }
        return packages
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

        return results
    }

    fun isBrowser(packageName: String): Boolean {
        return getPossibleBrowsers().any { it.activityInfo?.packageName == packageName }
    }

    fun supportsRestrictions(packageName: String): Boolean {
        if (nonCompliantPackageChecker(packageName)) return false
        return try {
            val restrictions = manifestRestrictionsProvider(packageName) ?: return false
            restrictions.any { it.key == URL_BLOCKLIST_KEY } &&
                restrictions.any { it.key == FORCE_GOOGLE_SAFE_SEARCH_KEY } &&
                restrictions.any { it.key == EXTENSION_INSTALL_BLOCKLIST_KEY }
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
        return getIncognitoRestrictionEntry(packageName) != null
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
            val entry = getIncognitoRestrictionEntry(packageName) ?: return@forEach
            val bundle = Bundle().apply {
                putIncognitoDisabled(this, entry)
            }
            if (setMergedApplicationRestrictions(packageName, bundle)) {
                applied.add(packageName)
            }
        }

        return applied
    }

    fun applyRestrictions(installed: Boolean = false) {
        val sites = loadBlockedSites()
        val hasSitesJson = prefs().getString(KEY_BLOCKED_LISTS_JSON, null) != null

        val baseRestrictions = Bundle().apply {
            if (hasSitesJson) {
                putStringArray(URL_BLOCKLIST_KEY, sites.toTypedArray())
            }
            putStringArray(EXTENSION_INSTALL_BLOCKLIST_KEY, arrayOf("*"))
            if (installed) {
                putBoolean(FORCE_GOOGLE_SAFE_SEARCH_KEY, true)
            }
        }

        getPossibleBrowsers().forEach { info ->
            val packageName = info.activityInfo.packageName
            setMergedApplicationRestrictions(packageName, Bundle(baseRestrictions))
        }

        if (isBravePolicyEnabled()) {
            applyBraveHardening()
        }
    }

    private fun loadBlockedSites(): Set<String> {
        val json = prefs().getString(KEY_BLOCKED_LISTS_JSON, null) ?: return emptySet()
        val allSites = mutableSetOf<String>()
        runCatching {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val sitesArray = array.getJSONObject(i).getJSONArray("sites")
                for (j in 0 until sitesArray.length()) {
                    val site = sitesArray.optString(j).trim()
                    if (site.isNotEmpty()) allSites.add(site)
                }
            }
        }
        return allSites
    }

    private fun setMergedApplicationRestrictions(packageName: String, restrictions: Bundle): Boolean {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = ComponentName(context, DechainerDeviceAdminReceiver::class.java)
        if (!dpm.isDeviceOwnerApp(context.packageName) && !dpm.isAdminActive(admin)) return false
        return runCatching {
            val current = dpm.getApplicationRestrictions(admin, packageName)
            current.putAll(restrictions)
            dpm.setApplicationRestrictions(admin, packageName, current)
            true
        }.getOrDefault(false)
    }

    private fun suspendViaDpm(packages: Array<String>, suspend: Boolean): Boolean {
        if (packages.isEmpty()) return false
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = ComponentName(context, DechainerDeviceAdminReceiver::class.java)
        if (!dpm.isDeviceOwnerApp(context.packageName) && !dpm.isAdminActive(admin)) return false
        return runCatching {
            dpm.setPackagesSuspended(admin, packages, suspend)
            AppRepository.invalidateCache()
            true
        }.getOrDefault(false)
    }
}
