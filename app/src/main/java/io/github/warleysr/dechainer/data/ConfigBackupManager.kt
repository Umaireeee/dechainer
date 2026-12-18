package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.edit
import io.github.warleysr.dechainer.BuildConfig
import io.github.warleysr.dechainer.models.AppGroup
import io.github.warleysr.dechainer.models.BlockedList
import io.github.warleysr.dechainer.models.ColorFilterMode
import io.github.warleysr.dechainer.models.ColorFilterScope
import io.github.warleysr.dechainer.models.FocusSchedule
import io.github.warleysr.dechainer.models.ScreenBlockRule
import io.github.warleysr.dechainer.models.TimeLimit
import io.github.warleysr.dechainer.models.TimeWindow
import io.github.warleysr.dechainer.models.TimeWindows
import io.github.warleysr.dechainer.screens.common.isLooserLimit
import io.github.warleysr.dechainer.screens.common.isLooserWindows
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.utils.LocaleUtils
import io.github.warleysr.dechainer.utils.ScreenRuleMatcher
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.time.DayOfWeek
import java.util.Date
import java.util.Locale

/**
 * Exports and imports Dechainer configuration as a portable JSON file for use across devices.
 *
 * Security & anti-bypass invariants:
 * - Exporting does NOT require a recovery code / active session, so sharing configs is effortless.
 * - Sensitive/ephemeral local state (recovery code, active timers, crash/suspension logs, usage stats)
 *   is never exported.
 * - Importing requires an active recovery session IF AND ONLY IF the imported configuration would
 *   loosen any non-permanent restriction or remove any permanent restriction. Equal or stricter
 *   configurations are imported immediately without asking for the recovery code.
 * - Features or DPC restrictions currently marked permanent can NEVER be loosened by import
 *   (even with an active session) and are reported to the user.
 * - Permanent restrictions (`permanent_keys`), whenever different from the current device's set,
 *   are NOT applied immediately — they are scheduled to take effect after the 48-hour waiting period
 *   and reported to the user.
 */
object ConfigBackupManager {

    const val SCHEMA_VERSION = 1
    const val APP_IDENTIFIER = "dechainer"
    private const val EXPORT_CACHE_DIR = "config_exports"

    private const val HIDDEN_APPS_PREFS = "hidden_apps_prefs"
    private const val KEY_HIDDEN_PACKAGES = "hidden_packages"
    private const val MANUAL_SUSPENSIONS_PREFS = "manual_suspensions_prefs"
    private const val BROWSER_PREFS = "browser_prefs"

    enum class SkipReason {
        LOOSER_THAN_CURRENT,
        QUEUED_FOR_DELAY,
        PROTECTED_BY_PERMANENT,
        REQUIRES_DEVICE_OWNER,
        APP_NOT_INSTALLED,
        APPLY_FAILED
    }

    enum class SettingKey {
        DPC_RESTRICTIONS,
        PRIVATE_DNS,
        DEVICE_OWNER_TEXTS,
        BLOCKED_APPS,
        SUSPENDED_APPS,
        UNINSTALL_BLOCKED_APPS,
        APP_TIME_LIMITS,
        APP_TIME_WINDOWS,
        APP_BACKGROUND_MEDIA,
        APP_GROUPS,
        HIDE_APPS,
        BROWSER_RESTRICTIONS,
        SCREEN_BLOCKER,
        IMPULSE_LOCK,
        FOCUS_MODE,
        FOCUS_SCHEDULES,
        FOCUS_PROFILES,
        FOCUS_LOGS,
        COLOR_FILTERS,
        USAGE_WARNINGS,
        TRUSTED_APPS,
        KEEP_ALIVE_NOTIFICATION,
        APPEARANCE,
        LANGUAGE,
        PERMANENT_RESTRICTIONS
    }

    data class SkippedItem(
        val setting: SettingKey,
        val reason: SkipReason,
        val detail: String? = null
    )

    data class DeferredPermanentChange(
        val addedKeys: Set<String>,
        val removedKeys: Set<String>
    )

    sealed interface ExportOutcome {
        data class Success(val json: String) : ExportOutcome
        data class Error(val message: String) : ExportOutcome
    }

    sealed interface ImportOutcome {
        data class Success(
            val appliedSettings: Set<SettingKey>,
            val skippedItems: List<SkippedItem>,
            val deferredPermanent: DeferredPermanentChange?,
            val queuedDelayKeys: Set<String> = emptySet()
        ) : ImportOutcome {
            val hasUnappliedChanges: Boolean
                get() = skippedItems.isNotEmpty() || deferredPermanent != null || queuedDelayKeys.isNotEmpty()
        }

        data object SessionRequired : ImportOutcome
        data object InvalidFormat : ImportOutcome
        data class UnsupportedVersion(val version: Int) : ImportOutcome
        data class Error(val message: String) : ImportOutcome
    }

    interface Environment {
        fun isSessionActive(context: Context): Boolean
        fun isRuleUnlocked(context: Context, delayKey: String): Boolean =
            isSessionActive(context) || DelayLockManager.isUnlocked(context, delayKey)
        fun queueRuleUnlock(context: Context, delayKey: String, label: String) {
            DelayLockManager.queueUnlock(context, delayKey, label)
        }
        fun isDeviceOwner(): Boolean
        fun getActiveDpcRestrictions(): Set<String>
        fun addDpcRestriction(key: String): Boolean
        fun clearDpcRestriction(key: String): Boolean
        fun getPrivateDns(): String?
        fun setPrivateDns(host: String): Boolean
        fun clearPrivateDns(): Boolean
        fun readDeviceOwnerTexts(): DeviceOwnerTexts
        fun updateDeviceOwnerText(field: DeviceOwnerTextManager.Field, value: String?): Boolean
        fun getInstalledPackages(context: Context): Set<String>
        fun getUninstallBlockedPackages(context: Context): Set<String>
        fun setUninstallBlocked(packageName: String, blocked: Boolean): Boolean
        fun setAppHidden(packageName: String, hidden: Boolean): Boolean
        fun setAppSuspended(packageName: String, suspended: Boolean): Boolean
        fun applyBrowserRestrictions(context: Context)
        fun rescheduleFocusSchedules(context: Context)
        fun syncTrustedAppsLauncher(context: Context)
        fun invalidateAppCache()
        fun refreshAppGroupsCache()
        fun getLocale(context: Context): String
        fun setLocale(context: Context, languageCode: String)
        fun nowMillis(): Long
        fun nowElapsedRealtime(): Long
    }

    val defaultEnvironment: Environment = object : Environment {
        override fun isSessionActive(context: Context): Boolean =
            SecurityManager.isSessionActive()

        override fun isDeviceOwner(): Boolean =
            runCatching { DeviceOwnerRepository.isDeviceOwner() }.getOrDefault(false)

        override fun getActiveDpcRestrictions(): Set<String> {
            if (!isDeviceOwner()) return emptySet()
            return runCatching {
                val bundle = DeviceAdmin.policyManager.getUserRestrictions(DeviceAdmin.component)
                SystemRestrictions.allKeys.filterTo(mutableSetOf()) { bundle.getBoolean(it, false) }
            }.getOrDefault(emptySet())
        }

        override fun addDpcRestriction(key: String): Boolean {
            if (!isDeviceOwner()) return false
            return runCatching {
                DeviceAdmin.policyManager.addUserRestriction(DeviceAdmin.component, key)
                true
            }.getOrElse {
                Timber.w(it, "Config import: failed to add DPC restriction %s", key)
                false
            }
        }

        override fun clearDpcRestriction(key: String): Boolean {
            if (!isDeviceOwner()) return false
            return runCatching {
                DeviceAdmin.policyManager.clearUserRestriction(DeviceAdmin.component, key)
                true
            }.getOrElse {
                Timber.w(it, "Config import: failed to clear DPC restriction %s", key)
                false
            }
        }

        override fun getPrivateDns(): String? {
            if (!isDeviceOwner()) return null
            return runCatching { DeviceOwnerRepository.getPrivateDNS() }.getOrNull()
        }

        override fun setPrivateDns(host: String): Boolean {
            if (!isDeviceOwner()) return false
            return runCatching {
                DeviceOwnerRepository.setPrivateDNS(host) == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR
            }.getOrDefault(false)
        }

        override fun clearPrivateDns(): Boolean {
            if (!isDeviceOwner()) return false
            return runCatching {
                DeviceAdmin.policyManager.setGlobalPrivateDnsModeOpportunistic(DeviceAdmin.component) ==
                    DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR
            }.getOrDefault(false)
        }

        override fun readDeviceOwnerTexts(): DeviceOwnerTexts {
            if (!isDeviceOwner()) return DeviceOwnerTexts()
            return runCatching { DeviceOwnerTextManager.readAll() }.getOrDefault(DeviceOwnerTexts())
        }

        override fun updateDeviceOwnerText(field: DeviceOwnerTextManager.Field, value: String?): Boolean {
            if (!isDeviceOwner()) return false
            return DeviceOwnerTextManager.updateField(field, value)
        }

        override fun getInstalledPackages(context: Context): Set<String> = runCatching {
            context.packageManager.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
                .mapTo(mutableSetOf()) { it.packageName }
        }.getOrDefault(emptySet())

        override fun getUninstallBlockedPackages(context: Context): Set<String> {
            if (!isDeviceOwner()) return emptySet()
            val dpm = DeviceAdmin.policyManager
            val admin = DeviceAdmin.component
            return getInstalledPackages(context).filterTo(mutableSetOf()) { pkg ->
                pkg != context.packageName && runCatching { dpm.isUninstallBlocked(admin, pkg) }.getOrDefault(false)
            }
        }

        override fun setUninstallBlocked(packageName: String, blocked: Boolean): Boolean {
            if (!isDeviceOwner()) return false
            return runCatching {
                AppRepository.setUninstallBlocked(packageName, blocked)
                true
            }.getOrDefault(false)
        }

        override fun setAppHidden(packageName: String, hidden: Boolean): Boolean {
            if (!isDeviceOwner()) return false
            return runCatching {
                AppRepository.setAppHidden(packageName, hidden)
                AppRepository.isAppBlocked(packageName) == hidden
            }.getOrDefault(false)
        }

        override fun setAppSuspended(packageName: String, suspended: Boolean): Boolean {
            if (!isDeviceOwner()) return false
            return runCatching {
                AppRepository.setAppSuspended(packageName, suspended)
                true
            }.getOrDefault(false)
        }

        override fun applyBrowserRestrictions(context: Context) {
            if (!isDeviceOwner()) return
            runCatching { BrowserRestrictionsManager(context).applyRestrictions() }
        }

        override fun rescheduleFocusSchedules(context: Context) {
            runCatching { FocusScheduleManager.reschedule(context) }
        }

        override fun syncTrustedAppsLauncher(context: Context) {
            runCatching { TrustedApps.syncLauncherEntry(context) }
        }

        override fun invalidateAppCache() {
            runCatching { AppRepository.invalidateCache() }
        }

        override fun refreshAppGroupsCache() {
            runCatching { AppGroupRepository.getGroups(forceRefresh = true) }
        }

        override fun getLocale(context: Context): String = LocaleUtils.getLocale(context)

        override fun setLocale(context: Context, languageCode: String) {
            runCatching { LocaleUtils.setLocale(context, languageCode) }
        }

        override fun nowMillis(): Long = System.currentTimeMillis()

        override fun nowElapsedRealtime(): Long = SystemClock.elapsedRealtime()
    }

    fun suggestedExportFileName(nowMillis: Long = System.currentTimeMillis()): String {
        val formatter = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        return "dechainer-config-${formatter.format(Date(nowMillis))}.json"
    }

    fun writeExportFileToCache(context: Context, json: String): File {
        val dir = File(context.cacheDir, EXPORT_CACHE_DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { runCatching { it.delete() } }
        val file = File(dir, suggestedExportFileName())
        file.writeText(json, Charsets.UTF_8)
        return file
    }

    /** Exporting does not require a recovery code so sharing configs across devices is effortless. */
    fun exportConfig(
        context: Context,
        env: Environment = defaultEnvironment
    ): ExportOutcome {
        return try {
            val root = JSONObject().apply {
                put("app", APP_IDENTIFIER)
                put("schemaVersion", SCHEMA_VERSION)
                put("appVersion", BuildConfig.VERSION_NAME)
                put("exportedAt", env.nowMillis())

                put("systemRestrictions", exportSystemRestrictions(env))
                put("appPolicies", exportAppPolicies(context, env))
                put("browserRestrictions", exportBrowserRestrictions(context))
                put("screenBlocker", exportScreenBlocker(context))
                put("impulseLock", exportImpulseLock(context))
                put("focusMode", exportFocusMode(context))
                put("focusSchedules", JSONArray(FocusScheduleStorage.encode(FocusScheduleStorage.getSchedules(context))))
                put("focusProfiles", JSONArray(FocusProfileRepository.encode(FocusProfileRepository.getProfiles(context))))
                put("focusLogs", JSONArray(FocusSessionLogger.encode(FocusSessionLogger.getAllLogs(context))))
                put("colorFilters", exportColorFilters(context))
                put("usageWarnings", exportUsageWarnings(context))
                put("trustedApps", exportTrustedApps(context))
                put("hideApps", exportHideApps(context))
                put("preferences", exportPreferences(context, env))
                put("permanentRestrictions", JSONArray(PermanentRestrictionsManager.getPermanentKeys(context).sorted()))
            }
            ExportOutcome.Success(root.toString(2))
        } catch (t: Throwable) {
            Timber.e(t, "Failed to export configuration")
            ExportOutcome.Error(t.localizedMessage ?: "Export error")
        }
    }

    /**
     * Imports a configuration JSON string.
     *
     * Requires an active recovery session IF AND ONLY IF the imported configuration would loosen
     * any non-permanent restriction or remove any permanent restriction. Equal or stricter
     * configurations are applied without prompting for the recovery code.
     */
    fun importConfig(
        context: Context,
        rawJson: String,
        env: Environment = defaultEnvironment
    ): ImportOutcome {
        val root = try {
            JSONObject(rawJson)
        } catch (_: Throwable) {
            return ImportOutcome.InvalidFormat
        }

        if (root.optString("app") != APP_IDENTIFIER || !root.has("schemaVersion")) {
            return ImportOutcome.InvalidFormat
        }

        val schemaVersion = root.optInt("schemaVersion", -1)
        if (schemaVersion <= 0 || schemaVersion > SCHEMA_VERSION) {
            return ImportOutcome.UnsupportedVersion(schemaVersion)
        }

        return try {
            val applied = linkedSetOf<SettingKey>()
            val skipped = mutableListOf<SkippedItem>()
            val queued = linkedSetOf<String>()
            val isDo = env.isDeviceOwner()
            val installedPackages = env.getInstalledPackages(context)

            root.optJSONObject("systemRestrictions")?.let {
                importSystemRestrictions(context, it, isDo, env, applied, skipped, queued)
            }
            root.optJSONObject("appPolicies")?.let {
                importAppPolicies(context, it, isDo, installedPackages, env, applied, skipped, queued)
            }
            root.optJSONObject("browserRestrictions")?.let {
                importBrowserRestrictions(context, it, isDo, env, applied, skipped, queued)
            }
            root.optJSONObject("screenBlocker")?.let {
                importScreenBlocker(context, it, env, applied, skipped, queued)
            }
            root.optJSONObject("impulseLock")?.let {
                importImpulseLock(context, it, env, applied, skipped, queued)
            }
            root.optJSONObject("focusMode")?.let {
                importFocusMode(context, it, env, applied, skipped, queued)
            }
            root.optJSONArray("focusSchedules")?.let {
                importFocusSchedules(context, it, env, applied, skipped, queued)
            }
            root.optJSONArray("focusProfiles")?.let {
                importFocusProfiles(context, it, env, applied, skipped, queued)
            }
            root.optJSONArray("focusLogs")?.let {
                importFocusLogs(context, it, applied)
            }
            root.optJSONObject("colorFilters")?.let {
                importColorFilters(context, it, env, applied, skipped, queued)
            }
            root.optJSONObject("usageWarnings")?.let {
                importUsageWarnings(context, it, applied)
            }
            root.optJSONObject("trustedApps")?.let {
                importTrustedApps(context, it, isDo, env, applied, skipped, queued)
            }
            root.optJSONObject("hideApps")?.let {
                importHideApps(context, it, isDo, applied, skipped)
            }
            root.optJSONObject("preferences")?.let {
                importPreferences(context, it, env, applied, skipped, queued)
            }

            val deferredPermanent = root.optJSONArray("permanentRestrictions")?.let {
                importPermanentRestrictions(context, it, env, skipped, queued)
            }

            env.invalidateAppCache()

            ImportOutcome.Success(
                appliedSettings = applied,
                skippedItems = skipped,
                deferredPermanent = deferredPermanent,
                queuedDelayKeys = queued
            )
        } catch (t: Throwable) {
            Timber.e(t, "Failed to import configuration")
            ImportOutcome.Error(t.localizedMessage ?: "Import error")
        }
    }

    // -------------------------------------------------------------------------
    // Export helpers
    // -------------------------------------------------------------------------

    private fun exportSystemRestrictions(env: Environment): JSONObject = JSONObject().apply {
        put("dpcRestrictions", JSONArray(env.getActiveDpcRestrictions().sorted()))
        env.getPrivateDns()?.let { put("privateDns", it) }
        val texts = env.readDeviceOwnerTexts()
        put("deviceOwnerTexts", JSONObject().apply {
            put("organizationName", texts.organizationName)
            put("lockScreenInfo", texts.lockScreenInfo)
            put("shortSupportMessage", texts.shortSupportMessage)
            put("longSupportMessage", texts.longSupportMessage)
            put("startUserSessionMessage", texts.startUserSessionMessage)
            put("endUserSessionMessage", texts.endUserSessionMessage)
        })
    }

    private fun exportAppPolicies(context: Context, env: Environment): JSONObject = JSONObject().apply {
        val hiddenPrefs = context.getSharedPreferences(HIDDEN_APPS_PREFS, Context.MODE_PRIVATE)
        val blockedApps = hiddenPrefs.getStringSet(KEY_HIDDEN_PACKAGES, emptySet()).orEmpty().sorted()
        put("blockedApps", JSONArray(blockedApps))

        val manualSuspPrefs = context.getSharedPreferences(MANUAL_SUSPENSIONS_PREFS, Context.MODE_PRIVATE)
        val suspendedApps = manualSuspPrefs.all.mapNotNull { (pkg, v) -> if (v == true) pkg else null }.sorted()
        put("suspendedApps", JSONArray(suspendedApps))

        put("uninstallBlockedApps", JSONArray(env.getUninstallBlockedPackages(context).sorted()))

        val dailyLimits = context.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyLimits = context.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        val limitsObj = JSONObject()
        AppTimeLimits.readAll(dailyLimits, weeklyLimits).forEach { (pkg, limit) ->
            limitsObj.put(pkg, JSONObject().apply {
                put("daily", limit.dailyMinutes)
                limit.weeklyMinutes?.let { put("weekly", JSONArray(it)) }
            })
        }
        put("timeLimits", limitsObj)

        val dailyWindows = context.getSharedPreferences(AppTimeWindows.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyWindows = context.getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        val windowsObj = JSONObject()
        AppTimeWindows.readAll(dailyWindows, weeklyWindows).forEach { (pkg, windows) ->
            windowsObj.put(pkg, JSONObject().apply {
                put("daily", AppTimeWindows.encodeList(windows.dailyWindows))
                windows.weeklyWindows?.let { put("weekly", AppTimeWindows.encodeWeekly(it)) }
            })
        }
        put("timeWindows", windowsObj)

        val bgPrefs = context.getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, Context.MODE_PRIVATE)
        put("backgroundMediaApps", JSONArray(AppBackgroundMediaSettings.readAll(bgPrefs).sorted()))

        val groupsRaw = context.getSharedPreferences(AppGroupRepository.PREFS_NAME, Context.MODE_PRIVATE)
            .getString("groups", null)
        put("groups", if (!groupsRaw.isNullOrBlank()) JSONArray(groupsRaw) else JSONArray())
    }

    private fun exportBrowserRestrictions(context: Context): JSONObject = JSONObject().apply {
        val prefs = context.getSharedPreferences(BROWSER_PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString("blocked_lists_json", null)
        put("blockedLists", if (!raw.isNullOrBlank()) JSONArray(raw) else JSONArray())
    }

    private fun exportScreenBlocker(context: Context): JSONObject {
        val rules = ScreenBlockerRepository.getRules(context, forceRefresh = true)
        return JSONObject().apply {
            put("rules", JSONArray(ScreenBlockerRepository.encodeRules(rules)))
        }
    }

    private fun exportImpulseLock(context: Context): JSONObject = JSONObject().apply {
        put("impulseAction", SecurityManager.getImpulseAction(context).name)
        put("impulseDurationMinutes", SecurityManager.getImpulseDurationMinutes(context))
        put("impulseSuspendedApps", JSONArray(SecurityManager.getImpulseSuspendedApps(context).sorted()))
    }

    private fun exportFocusMode(context: Context): JSONObject = JSONObject().apply {
        put("focusMinutes", FocusMode.getFocusMinutes(context))
        put("shortBreakMinutes", FocusMode.getShortBreakMinutes(context))
        put("longBreakMinutes", FocusMode.getLongBreakMinutes(context))
        put("cyclesBeforeLongBreak", FocusMode.getCyclesBeforeLongBreak(context))
        put("autoStartFocus", FocusMode.isAutoStartFocus(context))
        put("soundEnabled", FocusMode.isSoundEnabled(context))
        put("vibrationEnabled", FocusMode.isVibrationEnabled(context))
        put("suspendedApps", JSONArray(FocusMode.getApps(context).sorted()))
        put("suspendedGroups", JSONArray(FocusMode.getGroupIds(context).sorted()))
        put("focusRestrictions", JSONArray(FocusMode.getFocusRestrictions(context).sorted()))
    }

    private fun exportColorFilters(context: Context): JSONObject {
        val prefs = context.getSharedPreferences(ColorFilterSettings.PREFS_NAME, Context.MODE_PRIVATE)
        ColorFilterSettings.migrate(prefs)
        val perMode = JSONObject()
        ColorFilterMode.entries.forEach { mode ->
            perMode.put(mode.name, JSONObject().apply {
                put("windows", AppTimeWindows.encodeList(ColorFilterSettings.loadWindows(prefs, mode)))
                put("scope", ColorFilterSettings.loadScope(prefs, mode).name)
                put("excludedApps", JSONArray(ColorFilterSettings.loadExcludedApps(prefs, mode).sorted()))
                put("onlyApps", JSONArray(ColorFilterSettings.loadOnlyApps(prefs, mode).sorted()))
            })
        }
        return JSONObject().apply {
            put("enabled", ColorFilterSettings.isEnabled(prefs))
            put("modes", JSONArray(ColorFilterSettings.loadModes(prefs).map { it.name }.sorted()))
            put("nightLightIntensity", ColorFilterSettings.nightLightIntensity(prefs))
            put("nightLightTemperature", ColorFilterSettings.nightLightTemperature(prefs))
            put("extraDimLevel", ColorFilterSettings.extraDimLevel(prefs))
            put("perMode", perMode)
        }
    }

    private fun exportUsageWarnings(context: Context): JSONObject {
        val prefs = context.getSharedPreferences(UsageWarningSettings.PREFS_NAME, Context.MODE_PRIVATE)
        return JSONObject().apply {
            put("enabled", prefs.getBoolean(UsageWarningSettings.KEY_ENABLED, UsageWarningSettings.DEFAULT_ENABLED))
            put("stages", JSONArray(UsageWarningSettings.encodeStages(UsageWarningSettings.loadOrSeedStages(prefs))))
        }
    }

    private fun exportTrustedApps(context: Context): JSONObject = JSONObject().apply {
        put("packages", JSONArray(TrustedApps.getPackages(context).sorted()))
        put("launcherEntryEnabled", TrustedApps.isLauncherEntryEnabled(context))
        val limits = JSONObject()
        TrustedApps.Limit.entries.forEach { limit ->
            limits.put(limit.key, TrustedApps.get(context, limit))
        }
        put("limits", limits)
    }

    private fun exportHideApps(context: Context): JSONObject = JSONObject().apply {
        put("selectedPackages", JSONArray(HiddenAppsManager.getSelectedPackages(context).sorted()))
        put("hidingActive", HiddenAppsManager.isHidingActive(context))
    }

    private fun exportPreferences(context: Context, env: Environment): JSONObject {
        val theme = ThemeSettings.load(context)
        return JSONObject().apply {
            put("keepAliveEnabled", AccessibilityKeepAliveSettings.isEnabled(context))
            put("themeMode", theme.mode.id)
            put("themePreset", theme.preset.id)
            put("pureBlack", theme.pureBlack)
            put("language", env.getLocale(context))
        }
    }

    // -------------------------------------------------------------------------
    // Import helpers
    // -------------------------------------------------------------------------

    private fun importSystemRestrictions(
        context: Context,
        obj: JSONObject,
        isDo: Boolean,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        val importedDpc = obj.optJSONArray("dpcRestrictions").toStringSet()
            .filterTo(mutableSetOf()) { it !in SystemRestrictions.excludedKeys }
        val currentDpc = env.getActiveDpcRestrictions()

        if (importedDpc.isNotEmpty() || currentDpc.isNotEmpty()) {
            if (!isDo && importedDpc.isNotEmpty()) {
                skipped.add(SkippedItem(SettingKey.DPC_RESTRICTIONS, SkipReason.REQUIRES_DEVICE_OWNER))
            } else if (isDo) {
                val toAdd = importedDpc - currentDpc
                val toRemove = currentDpc - importedDpc
                var anyApplied = false
                toAdd.forEach { key ->
                    if (env.addDpcRestriction(key)) {
                        anyApplied = true
                    } else {
                        skipped.add(SkippedItem(SettingKey.DPC_RESTRICTIONS, SkipReason.APPLY_FAILED, key))
                    }
                }
                val permBlocked = mutableListOf<String>()
                val queuedKeys = mutableListOf<String>()
                toRemove.forEach { key ->
                    if (PermanentRestrictionsManager.isDpcPermanent(context, key)) {
                        permBlocked.add(key)
                    } else {
                        val delayKey = DelayLockManager.sysRestrictionKey(key)
                        if (env.isRuleUnlocked(context, delayKey)) {
                            if (env.clearDpcRestriction(key)) anyApplied = true
                            else skipped.add(SkippedItem(SettingKey.DPC_RESTRICTIONS, SkipReason.APPLY_FAILED, key))
                        } else {
                            env.queueRuleUnlock(context, delayKey, key)
                            queued.add(delayKey)
                            queuedKeys.add(key)
                        }
                    }
                }
                if (anyApplied) applied.add(SettingKey.DPC_RESTRICTIONS)
                if (permBlocked.isNotEmpty()) {
                    skipped.add(SkippedItem(SettingKey.DPC_RESTRICTIONS, SkipReason.PROTECTED_BY_PERMANENT, permBlocked.sorted().joinToString(", ")))
                }
                if (queuedKeys.isNotEmpty()) {
                    skipped.add(SkippedItem(SettingKey.DPC_RESTRICTIONS, SkipReason.QUEUED_FOR_DELAY, queuedKeys.sorted().joinToString(", ")))
                }
            }
        }

        val importedDns = obj.optString("privateDns", "").trim().ifEmpty { null }
        val currentDns = env.getPrivateDns()?.trim()?.ifEmpty { null }
        if (importedDns != currentDns) {
            val dnsDelayKey = PermanentRestrictionsManager.KEY_DNS_SETTINGS
            val dnsUnlocked = currentDns == null || env.isRuleUnlocked(context, dnsDelayKey)
            when {
                !isDo && importedDns != null -> {
                    skipped.add(SkippedItem(SettingKey.PRIVATE_DNS, SkipReason.REQUIRES_DEVICE_OWNER, importedDns))
                }
                currentDns != null && PermanentRestrictionsManager.isPermanent(context, PermanentRestrictionsManager.KEY_DNS_SETTINGS) -> {
                    skipped.add(SkippedItem(SettingKey.PRIVATE_DNS, SkipReason.PROTECTED_BY_PERMANENT, currentDns))
                }
                currentDns != null && !dnsUnlocked -> {
                    env.queueRuleUnlock(context, dnsDelayKey, "Private DNS")
                    queued.add(dnsDelayKey)
                    skipped.add(SkippedItem(SettingKey.PRIVATE_DNS, SkipReason.QUEUED_FOR_DELAY, currentDns))
                }
                importedDns != null && isDo -> {
                    if (env.setPrivateDns(importedDns)) applied.add(SettingKey.PRIVATE_DNS)
                    else skipped.add(SkippedItem(SettingKey.PRIVATE_DNS, SkipReason.APPLY_FAILED, importedDns))
                }
                importedDns == null && currentDns != null && isDo && dnsUnlocked -> {
                    if (env.clearPrivateDns()) applied.add(SettingKey.PRIVATE_DNS)
                    else skipped.add(SkippedItem(SettingKey.PRIVATE_DNS, SkipReason.APPLY_FAILED, currentDns))
                }
            }
        }

        obj.optJSONObject("deviceOwnerTexts")?.let { textsObj ->
            val fields = listOf(
                DeviceOwnerTextManager.Field.ORGANIZATION_NAME to textsObj.optString("organizationName", ""),
                DeviceOwnerTextManager.Field.LOCK_SCREEN_INFO to textsObj.optString("lockScreenInfo", ""),
                DeviceOwnerTextManager.Field.SHORT_SUPPORT_MESSAGE to textsObj.optString("shortSupportMessage", ""),
                DeviceOwnerTextManager.Field.LONG_SUPPORT_MESSAGE to textsObj.optString("longSupportMessage", ""),
                DeviceOwnerTextManager.Field.START_USER_SESSION_MESSAGE to textsObj.optString("startUserSessionMessage", ""),
                DeviceOwnerTextManager.Field.END_USER_SESSION_MESSAGE to textsObj.optString("endUserSessionMessage", "")
            )
            val hasAnyImportedText = fields.any { it.second.isNotBlank() }
            if (hasAnyImportedText) {
                if (!isDo) {
                    skipped.add(SkippedItem(SettingKey.DEVICE_OWNER_TEXTS, SkipReason.REQUIRES_DEVICE_OWNER))
                } else {
                    var anyUpdated = false
                    fields.forEach { (field, value) ->
                        if (value.isNotBlank() && env.updateDeviceOwnerText(field, value)) {
                            anyUpdated = true
                        }
                    }
                    if (anyUpdated) applied.add(SettingKey.DEVICE_OWNER_TEXTS)
                }
            }
        }
    }

    private fun importAppPolicies(
        context: Context,
        obj: JSONObject,
        isDo: Boolean,
        installedPackages: Set<String>,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        val selfPkg = context.packageName

        // 1. Blocked (hidden) apps
        val importedBlocked = obj.optJSONArray("blockedApps").toStringSet() - selfPkg
        val hiddenPrefs = context.getSharedPreferences(HIDDEN_APPS_PREFS, Context.MODE_PRIVATE)
        val currentBlocked = hiddenPrefs.getStringSet(KEY_HIDDEN_PACKAGES, emptySet()).orEmpty()
        val toUnblock = currentBlocked - importedBlocked
        val toBlock = importedBlocked - currentBlocked
        if (toBlock.isNotEmpty() || toUnblock.isNotEmpty()) {
            if (!isDo) {
                if (toBlock.isNotEmpty()) skipped.add(SkippedItem(SettingKey.BLOCKED_APPS, SkipReason.REQUIRES_DEVICE_OWNER))
            } else {
                var anyApplied = false
                val notInstalled = mutableListOf<String>()
                toBlock.forEach { pkg ->
                    if (pkg !in installedPackages) notInstalled.add(pkg)
                    else if (env.setAppHidden(pkg, true)) anyApplied = true
                    else skipped.add(SkippedItem(SettingKey.BLOCKED_APPS, SkipReason.APPLY_FAILED, pkg))
                }
                val queuedUnblock = mutableListOf<String>()
                toUnblock.forEach { pkg ->
                    val delayKey = DelayLockManager.appBlockKey(pkg)
                    if (env.isRuleUnlocked(context, delayKey)) {
                        if (env.setAppHidden(pkg, false)) anyApplied = true
                    } else {
                        env.queueRuleUnlock(context, delayKey, "Unblock $pkg")
                        queued.add(delayKey)
                        queuedUnblock.add(pkg)
                    }
                }
                if (queuedUnblock.isNotEmpty()) {
                    skipped.add(SkippedItem(SettingKey.BLOCKED_APPS, SkipReason.QUEUED_FOR_DELAY, queuedUnblock.sorted().joinToString(", ")))
                }
                if (anyApplied) applied.add(SettingKey.BLOCKED_APPS)
                if (notInstalled.isNotEmpty()) {
                    skipped.add(SkippedItem(SettingKey.BLOCKED_APPS, SkipReason.APP_NOT_INSTALLED, notInstalled.sorted().joinToString(", ")))
                }
            }
        }

        // 2. Manually suspended apps
        val importedSuspended = obj.optJSONArray("suspendedApps").toStringSet() - selfPkg
        val suspPrefs = context.getSharedPreferences(MANUAL_SUSPENSIONS_PREFS, Context.MODE_PRIVATE)
        val currentSuspended = suspPrefs.all.mapNotNull { (pkg, v) -> if (v == true) pkg else null }.toSet()
        val toUnsuspend = currentSuspended - importedSuspended
        val toSuspend = importedSuspended - currentSuspended
        if (toSuspend.isNotEmpty() || toUnsuspend.isNotEmpty()) {
            if (!isDo) {
                if (toSuspend.isNotEmpty()) skipped.add(SkippedItem(SettingKey.SUSPENDED_APPS, SkipReason.REQUIRES_DEVICE_OWNER))
            } else {
                var anyApplied = false
                val notInstalled = mutableListOf<String>()
                toSuspend.forEach { pkg ->
                    if (pkg !in installedPackages) notInstalled.add(pkg)
                    else if (env.setAppSuspended(pkg, true)) anyApplied = true
                    else skipped.add(SkippedItem(SettingKey.SUSPENDED_APPS, SkipReason.APPLY_FAILED, pkg))
                }
                val queuedUnsuspend = mutableListOf<String>()
                toUnsuspend.forEach { pkg ->
                    val delayKey = DelayLockManager.appSuspendKey(pkg)
                    if (env.isRuleUnlocked(context, delayKey)) {
                        if (env.setAppSuspended(pkg, false)) anyApplied = true
                    } else {
                        env.queueRuleUnlock(context, delayKey, "Unsuspend $pkg")
                        queued.add(delayKey)
                        queuedUnsuspend.add(pkg)
                    }
                }
                if (queuedUnsuspend.isNotEmpty()) {
                    skipped.add(SkippedItem(SettingKey.SUSPENDED_APPS, SkipReason.QUEUED_FOR_DELAY, queuedUnsuspend.sorted().joinToString(", ")))
                }
                if (anyApplied) applied.add(SettingKey.SUSPENDED_APPS)
                if (notInstalled.isNotEmpty()) {
                    skipped.add(SkippedItem(SettingKey.SUSPENDED_APPS, SkipReason.APP_NOT_INSTALLED, notInstalled.sorted().joinToString(", ")))
                }
            }
        }

        // 3. Uninstall-blocked apps
        val importedUninstallBlocked = obj.optJSONArray("uninstallBlockedApps").toStringSet() - selfPkg
        val currentUninstallBlocked = env.getUninstallBlockedPackages(context)
        val toAllowUninstall = currentUninstallBlocked - importedUninstallBlocked
        val toBlockUninstall = importedUninstallBlocked - currentUninstallBlocked
        if (toBlockUninstall.isNotEmpty() || toAllowUninstall.isNotEmpty()) {
            if (!isDo) {
                if (toBlockUninstall.isNotEmpty()) skipped.add(SkippedItem(SettingKey.UNINSTALL_BLOCKED_APPS, SkipReason.REQUIRES_DEVICE_OWNER))
            } else {
                var anyApplied = false
                val notInstalled = mutableListOf<String>()
                toBlockUninstall.forEach { pkg ->
                    if (pkg !in installedPackages) notInstalled.add(pkg)
                    else if (env.setUninstallBlocked(pkg, true)) anyApplied = true
                    else skipped.add(SkippedItem(SettingKey.UNINSTALL_BLOCKED_APPS, SkipReason.APPLY_FAILED, pkg))
                }
                val queuedUninstall = mutableListOf<String>()
                toAllowUninstall.forEach { pkg ->
                    val delayKey = DelayLockManager.appUninstallKey(pkg)
                    if (env.isRuleUnlocked(context, delayKey)) {
                        if (env.setUninstallBlocked(pkg, false)) anyApplied = true
                    } else {
                        env.queueRuleUnlock(context, delayKey, "Allow uninstall $pkg")
                        queued.add(delayKey)
                        queuedUninstall.add(pkg)
                    }
                }
                if (queuedUninstall.isNotEmpty()) {
                    skipped.add(SkippedItem(SettingKey.UNINSTALL_BLOCKED_APPS, SkipReason.QUEUED_FOR_DELAY, queuedUninstall.sorted().joinToString(", ")))
                }
                if (anyApplied) applied.add(SettingKey.UNINSTALL_BLOCKED_APPS)
                if (notInstalled.isNotEmpty()) {
                    skipped.add(SkippedItem(SettingKey.UNINSTALL_BLOCKED_APPS, SkipReason.APP_NOT_INSTALLED, notInstalled.sorted().joinToString(", ")))
                }
            }
        }

        // 4. Per-app time limits
        val dailyLimits = context.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyLimits = context.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        val currentLimits = AppTimeLimits.readAll(dailyLimits, weeklyLimits)
        val importedLimits = parseImportedTimeLimits(obj.optJSONObject("timeLimits"), selfPkg)
        var anyLimitApplied = false
        val looserLimitPkgs = mutableListOf<String>()
        (currentLimits.keys + importedLimits.keys).forEach { pkg ->
            val current = currentLimits[pkg] ?: TimeLimit.NONE
            val imported = importedLimits[pkg] ?: TimeLimit.NONE
            if (current == imported) return@forEach
            val delayKey = DelayLockManager.appLimitKey(pkg)
            if (isLooserLimit(current, imported) && !env.isRuleUnlocked(context, delayKey)) {
                env.queueRuleUnlock(context, delayKey, "Time limit $pkg")
                queued.add(delayKey)
                looserLimitPkgs.add(pkg)
            } else {
                AppTimeLimits.write(dailyLimits, weeklyLimits, pkg, imported)
                anyLimitApplied = true
            }
        }
        if (anyLimitApplied) applied.add(SettingKey.APP_TIME_LIMITS)
        if (looserLimitPkgs.isNotEmpty()) {
            skipped.add(SkippedItem(SettingKey.APP_TIME_LIMITS, SkipReason.QUEUED_FOR_DELAY, looserLimitPkgs.sorted().joinToString(", ")))
        }

        // 5. Per-app time windows
        val dailyWindows = context.getSharedPreferences(AppTimeWindows.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyWindows = context.getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        val currentWindows = AppTimeWindows.readAll(dailyWindows, weeklyWindows)
        val importedWindows = parseImportedTimeWindows(obj.optJSONObject("timeWindows"), selfPkg)
        var anyWindowApplied = false
        val looserWindowPkgs = mutableListOf<String>()
        (currentWindows.keys + importedWindows.keys).forEach { pkg ->
            val current = currentWindows[pkg] ?: TimeWindows.NONE
            val imported = importedWindows[pkg] ?: TimeWindows.NONE
            if (current == imported) return@forEach
            val delayKey = DelayLockManager.appWindowKey(pkg)
            if (isLooserWindows(current, imported) && !env.isRuleUnlocked(context, delayKey)) {
                env.queueRuleUnlock(context, delayKey, "Time windows $pkg")
                queued.add(delayKey)
                looserWindowPkgs.add(pkg)
            } else {
                AppTimeWindows.write(dailyWindows, weeklyWindows, pkg, imported)
                anyWindowApplied = true
            }
        }
        if (anyWindowApplied) applied.add(SettingKey.APP_TIME_WINDOWS)
        if (looserWindowPkgs.isNotEmpty()) {
            skipped.add(SkippedItem(SettingKey.APP_TIME_WINDOWS, SkipReason.QUEUED_FOR_DELAY, looserWindowPkgs.sorted().joinToString(", ")))
        }

        // 6. Per-app background media tracking
        val bgPrefs = context.getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, Context.MODE_PRIVATE)
        val currentBg = AppBackgroundMediaSettings.readAll(bgPrefs)
        val importedBg = obj.optJSONArray("backgroundMediaApps").toStringSet() - selfPkg
        val removedBg = currentBg - importedBg
        val addedBg = importedBg - currentBg
        var anyBgApplied = false
        if (addedBg.isNotEmpty()) {
            addedBg.forEach { AppBackgroundMediaSettings.setEnabled(bgPrefs, it, true) }
            anyBgApplied = true
        }
        val queuedBg = mutableListOf<String>()
        removedBg.forEach { pkg ->
            val delayKey = DelayLockManager.appBgMediaKey(pkg)
            if (env.isRuleUnlocked(context, delayKey)) {
                AppBackgroundMediaSettings.setEnabled(bgPrefs, pkg, false)
                anyBgApplied = true
            } else {
                env.queueRuleUnlock(context, delayKey, "Background media $pkg")
                queued.add(delayKey)
                queuedBg.add(pkg)
            }
        }
        if (queuedBg.isNotEmpty()) {
            skipped.add(SkippedItem(SettingKey.APP_BACKGROUND_MEDIA, SkipReason.QUEUED_FOR_DELAY, queuedBg.sorted().joinToString(", ")))
        }
        if (anyBgApplied) applied.add(SettingKey.APP_BACKGROUND_MEDIA)

        // 8. App groups
        obj.optJSONArray("groups")?.let { groupsArr ->
            importAppGroups(context, groupsArr, env, applied, skipped, queued)
        }
    }

    private fun importAppGroups(
        context: Context,
        groupsArr: JSONArray,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        val prefs = context.getSharedPreferences(AppGroupRepository.PREFS_NAME, Context.MODE_PRIVATE)
        val currentGroups = decodeGroups(prefs.getString("groups", null))
        val importedGroups = decodeGroups(groupsArr.toString())
        if (currentGroups.isEmpty() && importedGroups.isEmpty()) return

        val currentById = currentGroups.associateBy { it.id }
        val importedById = importedGroups.associateBy { it.id }
        val merged = mutableListOf<AppGroup>()
        var anyApplied = false
        val looserGroupNames = mutableListOf<String>()

        currentGroups.forEach { current ->
            val imported = importedById[current.id]
            val delayKey = DelayLockManager.appGroupKey(current.id)
            val unlocked = env.isRuleUnlocked(context, delayKey)
            if (imported == null) {
                val hasRestrictions = current.timeLimit.isSet || current.timeWindows.isSet || current.trackBackgroundMedia
                if (hasRestrictions && !unlocked) {
                    env.queueRuleUnlock(context, delayKey, current.name)
                    queued.add(delayKey)
                    looserGroupNames.add(current.name)
                    merged.add(current)
                } else {
                    anyApplied = true
                }
            } else {
                val isLooser = isLooserLimit(current.timeLimit, imported.timeLimit) ||
                    isLooserWindows(current.timeWindows, imported.timeWindows) ||
                    !imported.packageNames.containsAll(current.packageNames) ||
                    (current.trackBackgroundMedia && !imported.trackBackgroundMedia)
                if (isLooser && !unlocked) {
                    env.queueRuleUnlock(context, delayKey, current.name)
                    queued.add(delayKey)
                    looserGroupNames.add(current.name)
                    merged.add(current)
                } else {
                    if (imported != current) anyApplied = true
                    merged.add(imported)
                }
            }
        }

        val alreadyClaimedPackages = merged.flatMapTo(mutableSetOf()) { it.packageNames }
        importedGroups.forEach { imported ->
            if (imported.id !in currentById) {
                val availablePackages = imported.packageNames - alreadyClaimedPackages
                merged.add(imported.copy(packageNames = availablePackages))
                alreadyClaimedPackages.addAll(availablePackages)
                anyApplied = true
            }
        }

        if (anyApplied) {
            prefs.edit { putString("groups", encodeGroups(merged)) }
            env.refreshAppGroupsCache()
            applied.add(SettingKey.APP_GROUPS)
        }
        if (looserGroupNames.isNotEmpty()) {
            skipped.add(SkippedItem(SettingKey.APP_GROUPS, SkipReason.QUEUED_FOR_DELAY, looserGroupNames.joinToString(", ")))
        }
    }

    private fun importBrowserRestrictions(
        context: Context,
        obj: JSONObject,
        isDo: Boolean,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        val prefs = context.getSharedPreferences(BROWSER_PREFS, Context.MODE_PRIVATE)
        val currentLists = decodeBlockedLists(prefs.getString("blocked_lists_json", null))
        val importedLists = decodeBlockedLists(obj.optJSONArray("blockedLists")?.toString())

        if (currentLists.isEmpty() && importedLists.isEmpty()) return

        val key = PermanentRestrictionsManager.KEY_BROWSER_RESTRICTIONS
        val isPermanent = PermanentRestrictionsManager.isPermanent(context, key)
        val canLoosen = !isPermanent && env.isRuleUnlocked(context, key)

        if (canLoosen) {
            if (importedLists != currentLists) {
                prefs.edit { putString("blocked_lists_json", encodeBlockedLists(importedLists)) }
                if (isDo) {
                    env.applyBrowserRestrictions(context)
                    applied.add(SettingKey.BROWSER_RESTRICTIONS)
                } else {
                    skipped.add(SkippedItem(SettingKey.BROWSER_RESTRICTIONS, SkipReason.REQUIRES_DEVICE_OWNER))
                }
            }
            return
        }

        val currentAllSites = currentLists.flatMapTo(mutableSetOf()) { it.sites }
        val importedAllSites = importedLists.flatMapTo(mutableSetOf()) { it.sites }
        val omittedSites = currentAllSites - importedAllSites

        if (omittedSites.isNotEmpty()) {
            if (!isPermanent) {
                env.queueRuleUnlock(context, key, "Browser restrictions")
                queued.add(key)
            }
            skipped.add(
                SkippedItem(
                    SettingKey.BROWSER_RESTRICTIONS,
                    if (isPermanent) SkipReason.PROTECTED_BY_PERMANENT else SkipReason.QUEUED_FOR_DELAY
                )
            )
        }

        val mergedById = linkedMapOf<String, BlockedList>()
        currentLists.forEach { mergedById[it.id] = it }
        var changed = false
        importedLists.forEach { imported ->
            val existing = mergedById[imported.id]
            if (existing == null) {
                mergedById[imported.id] = imported
                changed = true
            } else {
                val unionSites = (existing.sites + imported.sites).distinct()
                if (unionSites != existing.sites || imported.title != existing.title) {
                    mergedById[imported.id] = existing.copy(title = imported.title, sites = unionSites)
                    changed = true
                }
            }
        }

        if (changed) {
            prefs.edit { putString("blocked_lists_json", encodeBlockedLists(mergedById.values.toList())) }
            if (isDo) {
                env.applyBrowserRestrictions(context)
                applied.add(SettingKey.BROWSER_RESTRICTIONS)
            } else {
                skipped.add(SkippedItem(SettingKey.BROWSER_RESTRICTIONS, SkipReason.REQUIRES_DEVICE_OWNER))
            }
        }
    }

    private fun importScreenBlocker(
        context: Context,
        obj: JSONObject,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        val currentRules = ScreenBlockerRepository.getRules(context, forceRefresh = true)
        val importedRules = ScreenBlockerRepository.decodeRules(obj.optJSONArray("rules")?.toString())
        if (currentRules.isEmpty() && importedRules.isEmpty()) return

        val key = PermanentRestrictionsManager.KEY_BLOCKED_ACTIVITIES
        val isPermanent = PermanentRestrictionsManager.isPermanent(context, key)
        val canLoosen = !isPermanent && env.isRuleUnlocked(context, key)

        if (canLoosen) {
            if (importedRules != currentRules) {
                ScreenBlockerRepository.replaceRules(context, importedRules)
                applied.add(SettingKey.SCREEN_BLOCKER)
            }
            return
        }

        val importedByTarget = importedRules.associateBy { it.targetKey() }
        val merged = mutableListOf<ScreenBlockRule>()
        var anyApplied = false
        var anyBlocked = false

        currentRules.forEach { current ->
            val imported = importedByTarget[current.targetKey()]
            if (imported == null || ScreenRuleMatcher.isLoosening(current, imported)) {
                anyBlocked = true
                merged.add(current)
            } else {
                val updated = imported.copy(id = current.id)
                if (updated != current) anyApplied = true
                merged.add(updated)
            }
        }

        val existingTargets = merged.mapTo(mutableSetOf()) { it.targetKey() }
        importedRules.forEach { imported ->
            if (imported.targetKey() !in existingTargets) {
                merged.add(imported)
                existingTargets.add(imported.targetKey())
                anyApplied = true
            }
        }

        if (anyApplied) {
            ScreenBlockerRepository.replaceRules(context, merged)
            applied.add(SettingKey.SCREEN_BLOCKER)
        }
        if (anyBlocked) {
            if (!isPermanent) {
                env.queueRuleUnlock(context, key, "Blocked activities")
                queued.add(key)
            }
            skipped.add(
                SkippedItem(
                    SettingKey.SCREEN_BLOCKER,
                    if (isPermanent) SkipReason.PROTECTED_BY_PERMANENT else SkipReason.QUEUED_FOR_DELAY
                )
            )
        }
    }

    private fun importImpulseLock(
        context: Context,
        obj: JSONObject,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        val key = PermanentRestrictionsManager.KEY_IMPULSE_LOCK
        val isPermanent = PermanentRestrictionsManager.isPermanent(context, key)
        val canLoosen = !isPermanent && env.isRuleUnlocked(context, key)
        var anyApplied = false
        var anyBlocked = false

        val currentAction = SecurityManager.getImpulseAction(context)
        val importedAction = obj.optString("impulseAction", currentAction.name)
            .let { runCatching { SecurityManager.ImpulseAction.valueOf(it) }.getOrDefault(currentAction) }
        if (!canLoosen && currentAction == SecurityManager.ImpulseAction.TIMER_AND_SUSPEND &&
            importedAction == SecurityManager.ImpulseAction.TIMER_ONLY
        ) {
            anyBlocked = true
        } else if (importedAction != currentAction) {
            SecurityManager.setImpulseAction(context, importedAction)
            anyApplied = true
        }

        val currentDuration = SecurityManager.getImpulseDurationMinutes(context)
        val importedDuration = obj.optInt("impulseDurationMinutes", currentDuration)
            .coerceIn(SecurityManager.IMPULSE_MIN_DURATION_MINUTES, SecurityManager.IMPULSE_MAX_DURATION_MINUTES)
        if (!canLoosen && importedDuration < currentDuration) {
            anyBlocked = true
        } else if (importedDuration != currentDuration) {
            SecurityManager.setImpulseDurationMinutes(context, importedDuration)
            anyApplied = true
        }

        val currentApps = SecurityManager.getImpulseSuspendedApps(context)
        val importedApps = obj.optJSONArray("impulseSuspendedApps").toStringSet()
        val nextApps = if (!canLoosen && !importedApps.containsAll(currentApps)) {
            anyBlocked = true
            currentApps + importedApps
        } else importedApps
        if (nextApps != currentApps) {
            SecurityManager.setImpulseSuspendedApps(context, nextApps)
            anyApplied = true
        }

        if (anyApplied) applied.add(SettingKey.IMPULSE_LOCK)
        if (anyBlocked) {
            if (!isPermanent) {
                env.queueRuleUnlock(context, key, "Impulse lock")
                queued.add(key)
            }
            skipped.add(
                SkippedItem(
                    SettingKey.IMPULSE_LOCK,
                    if (isPermanent) SkipReason.PROTECTED_BY_PERMANENT else SkipReason.QUEUED_FOR_DELAY
                )
            )
        }
    }

    private fun importFocusMode(
        context: Context,
        obj: JSONObject,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        val key = PermanentRestrictionsManager.KEY_FOCUS_MODE
        val isPermanent = PermanentRestrictionsManager.isPermanent(context, key)
        val canLoosen = !isPermanent && env.isRuleUnlocked(context, key)
        var anyApplied = false
        var anyBlocked = false

        val currentFocus = FocusMode.getFocusMinutes(context)
        val importedFocus = obj.optInt("focusMinutes", currentFocus)
            .coerceIn(FocusMode.FOCUS_MIN_MINUTES, FocusMode.FOCUS_MAX_MINUTES)
        if (!canLoosen && importedFocus < currentFocus) anyBlocked = true
        else if (importedFocus != currentFocus) {
            FocusMode.setFocusMinutes(context, importedFocus)
            anyApplied = true
        }

        val currentShort = FocusMode.getShortBreakMinutes(context)
        val importedShort = obj.optInt("shortBreakMinutes", currentShort)
            .coerceIn(FocusMode.SHORT_BREAK_MIN_MINUTES, FocusMode.SHORT_BREAK_MAX_MINUTES)
        if (!canLoosen && importedShort > currentShort) anyBlocked = true
        else if (importedShort != currentShort) {
            FocusMode.setShortBreakMinutes(context, importedShort)
            anyApplied = true
        }

        val currentLong = FocusMode.getLongBreakMinutes(context)
        val importedLong = obj.optInt("longBreakMinutes", currentLong)
            .coerceIn(FocusMode.LONG_BREAK_MIN_MINUTES, FocusMode.LONG_BREAK_MAX_MINUTES)
        if (!canLoosen && importedLong > currentLong) anyBlocked = true
        else if (importedLong != currentLong) {
            FocusMode.setLongBreakMinutes(context, importedLong)
            anyApplied = true
        }

        val currentCycles = FocusMode.getCyclesBeforeLongBreak(context)
        val importedCycles = obj.optInt("cyclesBeforeLongBreak", currentCycles)
            .coerceIn(FocusMode.CYCLES_MIN, FocusMode.CYCLES_MAX)
        if (!canLoosen && importedCycles < currentCycles) anyBlocked = true
        else if (importedCycles != currentCycles) {
            FocusMode.setCyclesBeforeLongBreak(context, importedCycles)
            anyApplied = true
        }

        val currentAutoStart = FocusMode.isAutoStartFocus(context)
        val importedAutoStart = obj.optBoolean("autoStartFocus", currentAutoStart)
        if (!canLoosen && currentAutoStart && !importedAutoStart) anyBlocked = true
        else if (importedAutoStart != currentAutoStart) {
            FocusMode.setAutoStartFocus(context, importedAutoStart)
            anyApplied = true
        }

        if (obj.has("soundEnabled")) {
            val importedSound = obj.optBoolean("soundEnabled", FocusMode.isSoundEnabled(context))
            if (importedSound != FocusMode.isSoundEnabled(context)) {
                FocusMode.setSoundEnabled(context, importedSound)
                anyApplied = true
            }
        }
        if (obj.has("vibrationEnabled")) {
            val importedVib = obj.optBoolean("vibrationEnabled", FocusMode.isVibrationEnabled(context))
            if (importedVib != FocusMode.isVibrationEnabled(context)) {
                FocusMode.setVibrationEnabled(context, importedVib)
                anyApplied = true
            }
        }

        val currentApps = FocusMode.getApps(context)
        val importedApps = obj.optJSONArray("suspendedApps").toStringSet()
        val nextApps = if (!canLoosen && !importedApps.containsAll(currentApps)) {
            anyBlocked = true
            currentApps + importedApps
        } else importedApps
        if (nextApps != currentApps) {
            FocusMode.setApps(context, nextApps)
            anyApplied = true
        }

        val currentGroups = FocusMode.getGroupIds(context)
        val importedGroups = obj.optJSONArray("suspendedGroups").toStringSet()
        val nextGroups = if (!canLoosen && !importedGroups.containsAll(currentGroups)) {
            anyBlocked = true
            currentGroups + importedGroups
        } else importedGroups
        if (nextGroups != currentGroups) {
            FocusMode.setGroupIds(context, nextGroups)
            anyApplied = true
        }

        val currentRestrictions = FocusMode.getFocusRestrictions(context)
        val importedRestrictions = obj.optJSONArray("focusRestrictions").toStringSet()
            .filterTo(mutableSetOf()) { it !in SystemRestrictions.excludedKeys }
        val nextRestrictions = if (!canLoosen && !importedRestrictions.containsAll(currentRestrictions)) {
            anyBlocked = true
            currentRestrictions + importedRestrictions
        } else importedRestrictions
        if (nextRestrictions != currentRestrictions) {
            FocusMode.setFocusRestrictions(context, nextRestrictions)
            anyApplied = true
        }

        if (anyApplied) applied.add(SettingKey.FOCUS_MODE)
        if (anyBlocked) {
            if (!isPermanent) {
                env.queueRuleUnlock(context, key, "Focus mode")
                queued.add(key)
            }
            skipped.add(
                SkippedItem(
                    SettingKey.FOCUS_MODE,
                    if (isPermanent) SkipReason.PROTECTED_BY_PERMANENT else SkipReason.QUEUED_FOR_DELAY
                )
            )
        }
    }

    private fun importFocusSchedules(
        context: Context,
        arr: JSONArray,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        val current = FocusScheduleStorage.getSchedules(context)
        val imported = FocusScheduleStorage.decode(arr.toString())
        if (current.isEmpty() && imported.isEmpty()) return

        val key = PermanentRestrictionsManager.KEY_FOCUS_MODE
        val isPermanent = PermanentRestrictionsManager.isPermanent(context, key)
        val canLoosen = !isPermanent && env.isRuleUnlocked(context, key)

        if (canLoosen) {
            if (imported != current) {
                FocusScheduleStorage.saveSchedules(context, imported)
                env.rescheduleFocusSchedules(context)
                applied.add(SettingKey.FOCUS_SCHEDULES)
            }
            return
        }

        val importedById = imported.associateBy { it.id }
        val merged = mutableListOf<FocusSchedule>()
        var anyApplied = false
        var anyBlocked = false

        current.forEach { cur ->
            val imp = importedById[cur.id]
            if (imp == null) {
                if (cur.enabled) anyBlocked = true
                merged.add(cur)
            } else {
                val disabled = cur.enabled && !imp.enabled
                val daysRemoved = cur.enabled && !imp.daysOfWeek.containsAll(cur.daysOfWeek)
                if (disabled || daysRemoved) {
                    anyBlocked = true
                    merged.add(cur)
                } else {
                    if (imp != cur) anyApplied = true
                    merged.add(imp)
                }
            }
        }

        val existingIds = merged.mapTo(mutableSetOf()) { it.id }
        imported.forEach { imp ->
            if (imp.id !in existingIds) {
                merged.add(imp)
                existingIds.add(imp.id)
                anyApplied = true
            }
        }

        if (anyApplied) {
            FocusScheduleStorage.saveSchedules(context, merged)
            env.rescheduleFocusSchedules(context)
            applied.add(SettingKey.FOCUS_SCHEDULES)
        }
        if (anyBlocked) {
            if (!isPermanent) {
                env.queueRuleUnlock(context, key, "Focus mode")
                queued.add(key)
            }
            skipped.add(
                SkippedItem(
                    SettingKey.FOCUS_SCHEDULES,
                    if (isPermanent) SkipReason.PROTECTED_BY_PERMANENT else SkipReason.QUEUED_FOR_DELAY
                )
            )
        }
    }

    private fun importFocusProfiles(
        context: Context,
        arr: JSONArray,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        if (FocusMode.isProfileSessionActive(context)) {
            skipped.add(
                SkippedItem(
                    SettingKey.FOCUS_PROFILES,
                    SkipReason.APPLY_FAILED,
                    "Active focus session"
                )
            )
            return
        }

        val current = FocusProfileRepository.getProfiles(context)
        val imported = FocusProfileRepository.decode(arr.toString())
        if (current.isEmpty() && imported.isEmpty()) return

        val key = PermanentRestrictionsManager.KEY_FOCUS_MODE
        val isPermanent = PermanentRestrictionsManager.isPermanent(context, key)
        val canLoosen = !isPermanent && env.isRuleUnlocked(context, key)

        if (canLoosen) {
            if (imported != current) {
                FocusProfileRepository.saveAllForImport(context, imported)
                applied.add(SettingKey.FOCUS_PROFILES)
            }
            return
        }

        val importedById = imported.associateBy { it.id }
        val merged = mutableListOf<io.github.warleysr.dechainer.models.FocusProfile>()
        var anyApplied = false
        var anyBlocked = false

        current.forEach { cur ->
            val imp = importedById[cur.id]
            if (imp == null) {
                anyBlocked = true
                merged.add(cur)
            } else if (FocusProfileRepository.isLoosening(cur, imp)) {
                anyBlocked = true
                merged.add(cur)
            } else {
                if (imp != cur) anyApplied = true
                merged.add(imp)
            }
        }

        val existingIds = merged.mapTo(mutableSetOf()) { it.id }
        imported.forEach { imp ->
            if (imp.id !in existingIds) {
                merged.add(imp)
                existingIds.add(imp.id)
                anyApplied = true
            }
        }

        if (anyApplied) {
            FocusProfileRepository.saveAllForImport(context, merged)
            applied.add(SettingKey.FOCUS_PROFILES)
        }
        if (anyBlocked) {
            if (!isPermanent) {
                env.queueRuleUnlock(context, key, "Focus mode")
                queued.add(key)
            }
            skipped.add(
                SkippedItem(
                    SettingKey.FOCUS_PROFILES,
                    if (isPermanent) SkipReason.PROTECTED_BY_PERMANENT else SkipReason.QUEUED_FOR_DELAY
                )
            )
        }
    }

    private fun importFocusLogs(
        context: Context,
        arr: JSONArray,
        applied: MutableSet<SettingKey>
    ) {
        val imported = FocusSessionLogger.decode(arr.toString())
        if (imported.isEmpty()) return
        val added = FocusSessionLogger.mergeLogs(context, imported)
        if (added > 0) {
            applied.add(SettingKey.FOCUS_LOGS)
        }
    }

    private fun importColorFilters(
        context: Context,
        obj: JSONObject,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        val prefs = context.getSharedPreferences(ColorFilterSettings.PREFS_NAME, Context.MODE_PRIVATE)
        ColorFilterSettings.migrate(prefs)
        val key = PermanentRestrictionsManager.KEY_COLOR_FILTER_SETTINGS
        val isPermanent = PermanentRestrictionsManager.isPermanent(context, key)
        val canLoosen = !isPermanent && env.isRuleUnlocked(context, key)

        val currentEnabled = ColorFilterSettings.isEnabled(prefs)
        val currentModes = ColorFilterSettings.loadModes(prefs)

        var anyApplied = false
        var anyBlocked = false

        val importedEnabled = obj.optBoolean("enabled", currentEnabled)
        val newEnabled = if (!canLoosen && currentEnabled && !importedEnabled) {
            anyBlocked = true
            true
        } else {
            if (importedEnabled != currentEnabled) anyApplied = true
            importedEnabled
        }

        val importedModes = obj.optJSONArray("modes")?.toStringSet()
            ?.mapNotNull { name -> ColorFilterMode.entries.firstOrNull { it.name == name } }
            ?.filter { it.isAvailable }
            ?.toSet()
            ?: currentModes
        val newModes = if (!canLoosen && currentEnabled && !importedModes.containsAll(currentModes)) {
            anyBlocked = true
            currentModes + importedModes
        } else importedModes
        if (newModes != currentModes) anyApplied = true

        val currentIntensity = ColorFilterSettings.nightLightIntensity(prefs)
        val importedIntensity = obj.optInt("nightLightIntensity", currentIntensity)
            .coerceIn(0, ColorFilterSettings.MAX_NIGHT_LIGHT_INTENSITY)
        val newIntensity = if (!canLoosen && currentEnabled && importedIntensity < currentIntensity) {
            anyBlocked = true
            currentIntensity
        } else {
            if (importedIntensity != currentIntensity) anyApplied = true
            importedIntensity
        }

        val currentTemp = ColorFilterSettings.nightLightTemperature(prefs)
        val importedTemp = obj.optInt("nightLightTemperature", currentTemp)
        val newTemp = if (importedTemp in ColorFilterSettings.NIGHT_LIGHT_TEMPERATURES) {
            if (!canLoosen && currentEnabled && importedTemp > currentTemp) {
                anyBlocked = true
                currentTemp
            } else {
                if (importedTemp != currentTemp) anyApplied = true
                importedTemp
            }
        } else currentTemp

        val currentExtraDim = ColorFilterSettings.extraDimLevel(prefs)
        val importedExtraDim = obj.optInt("extraDimLevel", currentExtraDim).coerceIn(0, 100)
        val newExtraDim = if (!canLoosen && currentEnabled && importedExtraDim < currentExtraDim) {
            anyBlocked = true
            currentExtraDim
        } else {
            if (importedExtraDim != currentExtraDim) anyApplied = true
            importedExtraDim
        }

        val perModeObj = obj.optJSONObject("perMode")
        val modeUpdates = mutableMapOf<ColorFilterMode, Pair<List<TimeWindow>, ColorFilterScope.Coverage>>()
        ColorFilterMode.entries.forEach { mode ->
            val mObj = perModeObj?.optJSONObject(mode.name) ?: return@forEach
            val curWindows = ColorFilterSettings.loadWindows(prefs, mode)
            val impWindows = decodeTimeWindowList(mObj.optJSONArray("windows"))
            val windowsLooser = !canLoosen && currentEnabled && mode in currentModes &&
                isLooserActiveFilterWindows(curWindows, impWindows)
            val finalWindows = if (windowsLooser) {
                anyBlocked = true
                curWindows
            } else {
                if (impWindows != curWindows) anyApplied = true
                impWindows
            }

            val curCoverage = ColorFilterSettings.loadCoverage(prefs, mode)
            val impScope = mObj.optString("scope", curCoverage.scope.name)
                .let { name -> ColorFilterScope.entries.firstOrNull { it.name == name } ?: curCoverage.scope }
            val impCoverage = ColorFilterScope.Coverage(
                scope = impScope,
                excludedApps = mObj.optJSONArray("excludedApps").toStringSet(),
                onlyApps = mObj.optJSONArray("onlyApps").toStringSet()
            )
            val coverageLooser = !canLoosen && currentEnabled && mode in currentModes &&
                ColorFilterScope.isLoosening(curCoverage, impCoverage)
            val finalCoverage = if (coverageLooser) {
                anyBlocked = true
                curCoverage
            } else {
                if (impCoverage != curCoverage) anyApplied = true
                impCoverage
            }

            modeUpdates[mode] = finalWindows to finalCoverage
        }

        if (anyApplied) {
            prefs.edit {
                putBoolean(ColorFilterSettings.KEY_ENABLED, newEnabled)
                putStringSet(ColorFilterSettings.KEY_MODES, ColorFilterSettings.encodeModes(newModes))
                putInt(ColorFilterSettings.KEY_NIGHT_LIGHT_INTENSITY, newIntensity)
                putInt(ColorFilterSettings.KEY_NIGHT_LIGHT_TEMPERATURE, newTemp)
                putInt(ColorFilterSettings.KEY_EXTRA_DIM_LEVEL, newExtraDim)
                modeUpdates.forEach { (mode, pair) ->
                    val (windows, coverage) = pair
                    putString(ColorFilterSettings.windowsKey(mode), AppTimeWindows.encode(windows))
                    putString(ColorFilterSettings.scopeKey(mode), coverage.scope.name)
                    putStringSet(ColorFilterSettings.excludedAppsKey(mode), coverage.excludedApps)
                    putStringSet(ColorFilterSettings.onlyAppsKey(mode), coverage.onlyApps)
                }
            }
            applied.add(SettingKey.COLOR_FILTERS)
        }
        if (anyBlocked) {
            if (!isPermanent) {
                env.queueRuleUnlock(context, key, "Color filters")
                queued.add(key)
            }
            skipped.add(
                SkippedItem(
                    SettingKey.COLOR_FILTERS,
                    if (isPermanent) SkipReason.PROTECTED_BY_PERMANENT else SkipReason.QUEUED_FOR_DELAY
                )
            )
        }
    }

    private fun importUsageWarnings(
        context: Context,
        obj: JSONObject,
        applied: MutableSet<SettingKey>
    ) {
        val prefs = context.getSharedPreferences(UsageWarningSettings.PREFS_NAME, Context.MODE_PRIVATE)
        val curEnabled = prefs.getBoolean(UsageWarningSettings.KEY_ENABLED, UsageWarningSettings.DEFAULT_ENABLED)
        val impEnabled = obj.optBoolean("enabled", curEnabled)
        val curStages = UsageWarningSettings.loadOrSeedStages(prefs)
        val impStages = obj.optJSONArray("stages")?.let { UsageWarningSettings.decodeStages(it.toString()) } ?: curStages

        if (impEnabled != curEnabled || impStages != curStages) {
            prefs.edit {
                putBoolean(UsageWarningSettings.KEY_ENABLED, impEnabled)
                putString(UsageWarningSettings.KEY_STAGES, UsageWarningSettings.encodeStages(impStages))
            }
            applied.add(SettingKey.USAGE_WARNINGS)
        }
    }

    private fun importTrustedApps(
        context: Context,
        obj: JSONObject,
        isDo: Boolean,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        val currentPkgs = TrustedApps.getPackages(context)
        val importedPkgs = obj.optJSONArray("packages").toStringSet() - context.packageName

        if (!isDo && importedPkgs.isNotEmpty()) {
            skipped.add(SkippedItem(SettingKey.TRUSTED_APPS, SkipReason.REQUIRES_DEVICE_OWNER))
            return
        }

        val key = PermanentRestrictionsManager.KEY_TRUSTED_APPS
        val isPermanent = PermanentRestrictionsManager.isPermanent(context, key)
        val canLoosen = !isPermanent && env.isRuleUnlocked(context, key)
        var anyApplied = false
        var anyBlocked = false

        val addedPkgs = importedPkgs - currentPkgs
        if (addedPkgs.isNotEmpty()) {
            if (canLoosen) {
                addedPkgs.forEach { TrustedApps.addPackage(context, it) }
                anyApplied = true
            } else {
                anyBlocked = true
            }
        }
        val removedPkgs = currentPkgs - importedPkgs
        if (removedPkgs.isNotEmpty()) {
            removedPkgs.forEach { TrustedApps.removePackage(context, it) }
            anyApplied = true
        }

        val limitsObj = obj.optJSONObject("limits")
        TrustedApps.Limit.entries.forEach { limit ->
            if (limitsObj != null && limitsObj.has(limit.key)) {
                val cur = TrustedApps.get(context, limit)
                val imp = limitsObj.optInt(limit.key, cur).coerceIn(limit.min, limit.max)
                if (imp == cur) return@forEach
                if (!canLoosen && limit.isLoosening(imp, cur)) {
                    anyBlocked = true
                } else {
                    TrustedApps.set(context, limit, imp)
                    anyApplied = true
                }
            }
        }

        if (obj.has("launcherEntryEnabled")) {
            val curLauncher = TrustedApps.isLauncherEntryEnabled(context)
            val impLauncher = obj.optBoolean("launcherEntryEnabled", curLauncher)
            if (impLauncher != curLauncher) {
                TrustedApps.setLauncherEntryEnabled(context, impLauncher)
                anyApplied = true
            }
        }

        if (anyApplied) {
            env.syncTrustedAppsLauncher(context)
            applied.add(SettingKey.TRUSTED_APPS)
        }
        if (anyBlocked) {
            if (!isPermanent) {
                env.queueRuleUnlock(context, key, "Trusted apps")
                queued.add(key)
            }
            skipped.add(
                SkippedItem(
                    SettingKey.TRUSTED_APPS,
                    if (isPermanent) SkipReason.PROTECTED_BY_PERMANENT else SkipReason.QUEUED_FOR_DELAY
                )
            )
        }
    }

    private fun importHideApps(
        context: Context,
        obj: JSONObject,
        isDo: Boolean,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>
    ) {
        val importedSelected = obj.optJSONArray("selectedPackages").toStringSet() - context.packageName
        if (importedSelected.isEmpty()) return
        if (!isDo) {
            skipped.add(SkippedItem(SettingKey.HIDE_APPS, SkipReason.REQUIRES_DEVICE_OWNER))
            return
        }
        val currentSelected = HiddenAppsManager.getSelectedPackages(context)
        val merged = currentSelected + importedSelected
        if (merged != currentSelected) {
            HiddenAppsManager.setSelectedPackages(context, merged)
            applied.add(SettingKey.HIDE_APPS)
        }
    }

    private fun importPreferences(
        context: Context,
        obj: JSONObject,
        env: Environment,
        applied: MutableSet<SettingKey>,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ) {
        if (obj.has("keepAliveEnabled")) {
            val cur = AccessibilityKeepAliveSettings.isEnabled(context)
            val imp = obj.optBoolean("keepAliveEnabled", cur)
            val delayKey = DelayLockManager.KEY_KEEP_ALIVE
            if (cur && !imp && !env.isRuleUnlocked(context, delayKey)) {
                env.queueRuleUnlock(context, delayKey, "Persistent notification")
                queued.add(delayKey)
                skipped.add(SkippedItem(SettingKey.KEEP_ALIVE_NOTIFICATION, SkipReason.QUEUED_FOR_DELAY))
            } else if (imp != cur) {
                AccessibilityKeepAliveSettings.setEnabled(context, imp)
                applied.add(SettingKey.KEEP_ALIVE_NOTIFICATION)
            }
        }

        val currentTheme = ThemeSettings.load(context)
        val impMode = ThemeMode.fromId(obj.optString("themeMode", currentTheme.mode.id))
        val impPreset = AppThemePreset.fromId(obj.optString("themePreset", currentTheme.preset.id))
        val impPureBlack = obj.optBoolean("pureBlack", currentTheme.pureBlack)
        if (impMode != currentTheme.mode || impPreset != currentTheme.preset || impPureBlack != currentTheme.pureBlack) {
            ThemeSettings.setMode(context, impMode)
            ThemeSettings.setPreset(context, impPreset)
            ThemeSettings.setPureBlack(context, impPureBlack)
            applied.add(SettingKey.APPEARANCE)
        }

        val impLang = obj.optString("language", "").trim()
        if (impLang.isNotEmpty() && impLang != env.getLocale(context)) {
            env.setLocale(context, impLang)
            applied.add(SettingKey.LANGUAGE)
        }
    }

    private fun importPermanentRestrictions(
        context: Context,
        arr: JSONArray,
        env: Environment,
        skipped: MutableList<SkippedItem>,
        queued: MutableSet<String>
    ): DeferredPermanentChange? {
        val validAppKeys = PermanentRestrictionsManager.appFeatures.mapTo(mutableSetOf()) { it.key }
        val importedKeys = arr.toStringSet().filterTo(mutableSetOf()) { key ->
            key in validAppKeys ||
                (key.startsWith("dpc:") && key.removePrefix("dpc:") !in SystemRestrictions.excludedKeys)
        }
        val currentKeys = PermanentRestrictionsManager.getPermanentKeys(context)

        if (importedKeys == currentKeys) {
            return null
        }

        val removedKeys = currentKeys - importedKeys
        val canRemove = removedKeys.isEmpty() || env.isRuleUnlocked(context, DelayLockManager.KEY_PERMANENT_EDIT)
        val effectiveTarget = if (canRemove) {
            importedKeys
        } else {
            env.queueRuleUnlock(context, DelayLockManager.KEY_PERMANENT_EDIT, "Edit permanent restrictions")
            queued.add(DelayLockManager.KEY_PERMANENT_EDIT)
            skipped.add(
                SkippedItem(
                    SettingKey.PERMANENT_RESTRICTIONS,
                    SkipReason.QUEUED_FOR_DELAY,
                    removedKeys.sorted().joinToString(", ")
                )
            )
            importedKeys + removedKeys
        }

        if (effectiveTarget == currentKeys) {
            return null
        }

        // Permanent restrictions, whenever different from current, only take effect after 48 hours.
        PermanentRestrictionsManager.schedulePendingImport(
            context = context,
            targetKeys = effectiveTarget,
            nowElapsed = env.nowElapsedRealtime()
        )
        return DeferredPermanentChange(
            addedKeys = effectiveTarget - currentKeys,
            removedKeys = currentKeys - effectiveTarget
        )
    }

    // -------------------------------------------------------------------------
    // Utility helpers
    // -------------------------------------------------------------------------

    internal fun isLooserActiveFilterWindows(current: List<TimeWindow>, imported: List<TimeWindow>): Boolean {
        if (current.isEmpty()) return false
        return (0 until 1440).any { minute ->
            current.any { it.contains(minute) } && imported.none { it.contains(minute) }
        }
    }

    private fun parseImportedTimeLimits(obj: JSONObject?, selfPkg: String): Map<String, TimeLimit> {
        val result = mutableMapOf<String, TimeLimit>()
        obj?.keys()?.forEach { pkg ->
            if (pkg == selfPkg) return@forEach
            val item = obj.optJSONObject(pkg) ?: return@forEach
            val weeklyArr = item.optJSONArray("weekly")
            val limit = if (weeklyArr != null && weeklyArr.length() == DayOfWeek.entries.size) {
                TimeLimit.perDay((0 until weeklyArr.length()).map { weeklyArr.getInt(it).coerceAtLeast(0) })
            } else {
                TimeLimit.daily(item.optInt("daily", 0).coerceAtLeast(0))
            }
            if (limit.isSet) result[pkg] = limit
        }
        return result
    }

    private fun parseImportedTimeWindows(obj: JSONObject?, selfPkg: String): Map<String, TimeWindows> {
        val result = mutableMapOf<String, TimeWindows>()
        obj?.keys()?.forEach { pkg ->
            if (pkg == selfPkg) return@forEach
            val item = obj.optJSONObject(pkg) ?: return@forEach
            val weekly = AppTimeWindows.decodeWeekly(item.optJSONArray("weekly"))
            val daily = decodeTimeWindowList(item.optJSONArray("daily"))
            val tw = weekly?.let { TimeWindows.perDay(it) } ?: TimeWindows.daily(daily)
            if (tw.isSet) result[pkg] = tw
        }
        return result
    }

    private fun JSONArray?.toStringSet(): Set<String> {
        if (this == null) return emptySet()
        val result = mutableSetOf<String>()
        for (i in 0 until length()) {
            val s = optString(i, "").trim()
            if (s.isNotEmpty()) result.add(s)
        }
        return result
    }

    private fun decodeTimeWindowList(arr: JSONArray?): List<TimeWindow> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            runCatching { TimeWindow(o.getInt("s"), o.getInt("e")) }.getOrNull()
        }
    }

    private fun decodeGroups(json: String?): List<AppGroup> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).map { i ->
                val obj = array.getJSONObject(i)
                val packages = obj.optJSONArray("packages").toStringSet()
                val windows = decodeTimeWindowList(obj.optJSONArray("windows"))
                val weeklyWindows = AppTimeWindows.decodeWeekly(obj.optJSONArray("weeklyWindows"))
                val weekly = obj.optJSONArray("weeklyLimit")
                    ?.let { arr -> (0 until arr.length()).map { arr.getInt(it) } }
                    ?.takeIf { it.size == DayOfWeek.entries.size }
                AppGroup(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    packageNames = packages,
                    timeLimit = weekly?.let { TimeLimit.perDay(it) } ?: TimeLimit.daily(obj.optInt("limit", 0)),
                    timeWindows = weeklyWindows?.let { TimeWindows.perDay(it) } ?: TimeWindows.daily(windows),
                    trackBackgroundMedia = obj.optBoolean("trackBackgroundMedia", false)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun encodeGroups(groups: List<AppGroup>): String {
        val array = JSONArray()
        groups.forEach { group ->
            array.put(JSONObject().apply {
                put("id", group.id)
                put("name", group.name)
                put("packages", JSONArray(group.packageNames.toList()))
                put("limit", group.timeLimit.dailyMinutes)
                group.timeLimit.weeklyMinutes?.let { put("weeklyLimit", JSONArray(it)) }
                put("windows", AppTimeWindows.encodeList(group.timeWindows.dailyWindows))
                group.timeWindows.weeklyWindows?.let { put("weeklyWindows", AppTimeWindows.encodeWeekly(it)) }
                if (group.trackBackgroundMedia) put("trackBackgroundMedia", true)
            })
        }
        return array.toString()
    }

    private fun decodeBlockedLists(json: String?): List<BlockedList> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).map { i ->
                val obj = array.getJSONObject(i)
                val sitesArr = obj.optJSONArray("sites")
                val sites = mutableListOf<String>()
                if (sitesArr != null) {
                    for (j in 0 until sitesArr.length()) {
                        val s = sitesArr.optString(j, "").trim()
                        if (s.isNotEmpty()) sites.add(s)
                    }
                }
                BlockedList(
                    id = obj.getString("id"),
                    title = obj.getString("title"),
                    sites = sites
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun encodeBlockedLists(lists: List<BlockedList>): String {
        val array = JSONArray()
        lists.forEach { list ->
            array.put(JSONObject().apply {
                put("id", list.id)
                put("title", list.title)
                put("sites", JSONArray(list.sites))
            })
        }
        return array.toString()
    }
}
