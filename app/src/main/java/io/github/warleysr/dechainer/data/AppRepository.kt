package io.github.warleysr.dechainer.data

import android.content.Context
import android.content.Intent
import android.content.RestrictionEntry
import android.content.RestrictionsManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.DechainerApplication
import io.github.warleysr.dechainer.models.AppItem
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.models.TimeLimit
import io.github.warleysr.dechainer.models.TimeWindows
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

object AppRepository {
    private const val UPDATE_BLOCKED_APPS_PREFS = "update_blocked_apps_prefs"
    private const val KEY_UPDATE_BLOCKED_PACKAGES = "update_blocked_packages"
    private const val MANUAL_SUSPENSIONS_PREFS = "manual_suspensions_prefs"

    private val context get() = DechainerApplication.getInstance()
    private val packageManager get() = context.packageManager
    private val dpm get() = DeviceAdmin.policyManager
    private val adminName get() = DeviceAdmin.component

    private val updateBlockedAppsPrefs
        get() = context.getSharedPreferences(UPDATE_BLOCKED_APPS_PREFS, Context.MODE_PRIVATE)

    private val manualSuspensionsPrefs
        get() = context.getSharedPreferences(MANUAL_SUSPENSIONS_PREFS, Context.MODE_PRIVATE)

    private val dailyLimitsPrefs
        get() = context.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)

    private val weeklyLimitsPrefs
        get() = context.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)

    private val dailyTimeWindowsPrefs
        get() = context.getSharedPreferences(AppTimeWindows.PREFS_NAME, Context.MODE_PRIVATE)

    private val weeklyTimeWindowsPrefs
        get() = context.getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)

    private val backgroundMediaPrefs
        get() = context.getSharedPreferences(AppBackgroundMediaSettings.PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var cachedApps: List<AppItem>? = null
    private val cacheLock = Any()
    private val scanLock = Any()
    private val cacheGeneration = AtomicLong(0L)

    fun getApps(forceRefresh: Boolean = false): List<AppItem> {
        if (!forceRefresh) {
            cachedApps?.let { return it }
        }
        // Slow PackageManager/DPM scans must never run while holding cacheLock, otherwise a
        // main-thread invalidateCache() would block behind the scan.
        synchronized(scanLock) {
            if (!forceRefresh) cachedApps?.let { return it }
            if (forceRefresh) {
                runCatching { SuspensionCoordinator.reconcileAll(context) }
            }
            val generation = cacheGeneration.get()
            val fresh = loadAppsFromSystem()
            synchronized(cacheLock) {
                if (cacheGeneration.get() == generation) {
                    cachedApps = fresh
                    return fresh
                }
                return cachedApps ?: fresh
            }
        }
    }

    private fun loadAppsFromSystem(): List<AppItem> {
        val limitsPrefs = dailyLimitsPrefs
        val weeklyPrefs = weeklyLimitsPrefs
        val reopenPrefs = context.getSharedPreferences("reopen_times", Context.MODE_PRIVATE)
        val dailyWindowsPrefs = dailyTimeWindowsPrefs
        val weeklyWindowsPrefs = weeklyTimeWindowsPrefs
        val bgMediaPrefs = backgroundMediaPrefs

        val installedApps = packageManager.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)

        return installedApps.asSequence()
            .filter { it.packageName != context.packageName }
            .map { appInfo ->
                val packageName = appInfo.packageName
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0

                val isUninstallBlocked = try { dpm.isUninstallBlocked(adminName, packageName) } catch (_: Exception) { false }
                val isUpdateBlocked = isUpdateBlocked(packageName)
                val isHidden = try { dpm.isApplicationHidden(adminName, packageName) } catch (_: Exception) { false }
                val isSuspended = try { dpm.isPackageSuspended(adminName, packageName) } catch (_: Exception) { false }

                AppItem(
                    name = appInfo.loadLabel(packageManager).toString(),
                    packageName = packageName,
                    icon = appInfo.loadIcon(packageManager),
                    isSystem = isSystem,
                    isUninstallBlocked = isUninstallBlocked,
                    isUpdateBlocked = isUpdateBlocked,
                    isHidden = isHidden,
                    timeLimit = AppTimeLimits.read(limitsPrefs, weeklyPrefs, packageName),
                    reopeningSeconds = reopenPrefs.getInt(packageName, 0),
                    timeWindows = AppTimeWindows.read(dailyWindowsPrefs, weeklyWindowsPrefs, packageName),
                    isSuspended = isSuspended,
                    trackBackgroundMedia = AppBackgroundMediaSettings.isEnabled(bgMediaPrefs, packageName)
                )
            }
            .sortedBy { it.name.lowercase() }
            .toList()
    }

    fun invalidateCache() {
        cacheGeneration.incrementAndGet()
        synchronized(cacheLock) {
            cachedApps = null
        }
    }

    /** Packages with a launcher entry (ACTION_MAIN + CATEGORY_LAUNCHER). */
    fun getLaunchablePackages(): Set<String> = runCatching {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        packageManager.queryIntentActivities(intent, 0)
            .mapNotNull { it.activityInfo?.packageName }
            .toSet()
    }.getOrDefault(emptySet())

    private fun updateCachedApp(packageName: String, transform: (AppItem) -> AppItem) {
        cacheGeneration.incrementAndGet()
        synchronized(cacheLock) {
            cachedApps = cachedApps?.map { if (it.packageName == packageName) transform(it) else it }
        }
    }

    fun getApp(packageName: String): AppItem? {
        return getApps().firstOrNull { it.packageName == packageName }
    }

    fun setAppSuspended(packageName: String, suspended: Boolean) {
        if (ProtectedPackages.isProtected(context, packageName)) return
        setManualSuspension(packageName, suspended)
        if (suspended) {
            val previousHolds = SuspensionCoordinator.getHolds(context, packageName)
            val applied = SuspensionCoordinator.addHold(
                context,
                packageName,
                SuspensionCoordinator.HoldReason.MANUAL
            )
            if (applied && SuspensionCoordinator.HoldReason.MANUAL !in previousHolds) {
                SuspensionLogRepository.log(context, packageName, SuspensionReason.MANUAL)
            }
        } else {
            SuspensionCoordinator.clearManualHolds(context, packageName)
        }
        // Never optimistically flip cached suspension state: other holds/failures may keep it
        // suspended, so drop the cache and let the next read verify real DPM state.
        invalidateCache()
    }

    fun setManualSuspension(packageName: String, suspended: Boolean) {
        if (ProtectedPackages.isProtected(context, packageName)) return
        manualSuspensionsPrefs.edit {
            putBoolean(packageName, suspended)
        }
    }

    fun isManuallyControlled(packageName: String): Boolean {
        return manualSuspensionsPrefs.contains(packageName)
    }

    fun isManuallyUnsuspended(packageName: String): Boolean {
        return manualSuspensionsPrefs.contains(packageName) && !manualSuspensionsPrefs.getBoolean(packageName, false)
    }

    fun isManuallySuspended(packageName: String): Boolean {
        return manualSuspensionsPrefs.contains(packageName) && manualSuspensionsPrefs.getBoolean(packageName, false)
    }

    fun shouldBlockSuspension(packageName: String, reason: SuspensionReason?): Boolean {
        return reason?.isInstallationBlock == true && isManuallyUnsuspended(packageName)
    }

    fun clearManualSuspension(packageName: String) {
        manualSuspensionsPrefs.edit {
            remove(packageName)
        }
    }

    fun setUninstallBlocked(packageName: String, block: Boolean) {
        if (packageName != context.packageName && ProtectedPackages.isProtected(context, packageName)) return
        DeviceOwnerRepository.setUninstallBlocked(packageName, block)
        invalidateCache()
    }

    fun setAppHidden(packageName: String, hidden: Boolean) {
        if (ProtectedPackages.isProtected(context, packageName)) return
        DeviceOwnerRepository.setApplicationHidden(packageName, hidden)
        invalidateCache()
    }

    fun isUpdateBlocked(packageName: String): Boolean =
        updateBlockedAppsPrefs.getStringSet(KEY_UPDATE_BLOCKED_PACKAGES, emptySet())
            ?.contains(packageName) == true

    fun setUpdateBlocked(packageName: String, block: Boolean) {
        if (ProtectedPackages.isProtected(context, packageName)) return
        val current = updateBlockedAppsPrefs.getStringSet(KEY_UPDATE_BLOCKED_PACKAGES, emptySet()) ?: emptySet()
        val updated = if (block) current + packageName else current - packageName
        updateBlockedAppsPrefs.edit {
            putStringSet(KEY_UPDATE_BLOCKED_PACKAGES, updated)
        }
        updateCachedApp(packageName) { it.copy(isUpdateBlocked = block) }
    }

    fun setAppTimeLimit(packageName: String, limit: TimeLimit) {
        if (ProtectedPackages.isProtected(context, packageName)) return
        DechainerAccessibilityService.flushLiveUsage(context)
        AppTimeLimits.write(dailyLimitsPrefs, weeklyLimitsPrefs, packageName, limit)
        updateCachedApp(packageName) { it.copy(timeLimit = limit) }
        SuspensionCoordinator.reconcileTimeLimitHold(context, packageName)
        SuspensionCoordinator.prunePackage(context, packageName)
        invalidateCache()
    }

    fun setAppTrackBackgroundMedia(packageName: String, enabled: Boolean) {
        if (ProtectedPackages.isProtected(context, packageName)) return
        AppBackgroundMediaSettings.setEnabled(backgroundMediaPrefs, packageName, enabled)
        updateCachedApp(packageName) { it.copy(trackBackgroundMedia = enabled) }
        SuspensionCoordinator.prunePackage(context, packageName)
        invalidateCache()
    }

    fun getAppTimeLimits(): Map<String, TimeLimit> = AppTimeLimits.readAll(dailyLimitsPrefs, weeklyLimitsPrefs)

    fun getAppUsage(packageName: String, inMinutes: Boolean = false): Long {
        val used = DechainerAccessibilityService.getAppUsageMillis(context, packageName)
        return if (inMinutes) TimeUnit.MILLISECONDS.toMinutes(used) else used
    }

    fun setAppReopenTime(packageName: String, seconds: Int) {
        if (ProtectedPackages.isProtected(context, packageName)) return
        context.getSharedPreferences("reopen_times", Context.MODE_PRIVATE).edit {
            if (seconds > 0) putInt(packageName, seconds) else remove(packageName)
        }
        updateCachedApp(packageName) { it.copy(reopeningSeconds = seconds) }
    }

    fun getAppReopenTime(packageName: String): Int {
        return context.getSharedPreferences("reopen_times", Context.MODE_PRIVATE).getInt(packageName, 0)
    }

    fun setAppTimeWindows(packageName: String, windows: TimeWindows) {
        if (ProtectedPackages.isProtected(context, packageName)) return
        AppTimeWindows.write(dailyTimeWindowsPrefs, weeklyTimeWindowsPrefs, packageName, windows)
        updateCachedApp(packageName) { it.copy(timeWindows = windows) }
        TimeWindowEnforcer.reconcile(context)
        TimeWindowEnforcer.scheduleNextBoundary(context)
        SuspensionCoordinator.prunePackage(context, packageName)
        invalidateCache()
    }

    fun getApplicationRestrictions(packageName: String): Bundle {
        return dpm.getApplicationRestrictions(adminName, packageName)
    }

    fun setApplicationRestrictions(packageName: String, restrictions: Bundle, merge: Boolean = false) {
        val finalBundle = if (merge) {
            val current = dpm.getApplicationRestrictions(adminName, packageName)
            current.putAll(restrictions)
            current
        } else {
            restrictions
        }
        dpm.setApplicationRestrictions(adminName, packageName, finalBundle)
        invalidateCache()
    }

    fun getAvailableRestrictions(packageName: String): List<RestrictionEntry> {
        val rm = context.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager

        try {
            val appInfo = context.packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            if (appInfo.metaData == null) return emptyList()
        } catch (_: PackageManager.NameNotFoundException) {
            return emptyList()
        }

        val restrictions = rm.getManifestRestrictions(packageName)
        return restrictions?.toList() ?: emptyList()
    }
}
