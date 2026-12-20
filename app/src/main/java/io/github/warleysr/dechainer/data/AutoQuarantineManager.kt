package io.github.warleysr.dechainer.data

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.core.content.edit
import io.github.warleysr.dechainer.models.SuspensionReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Quarantines apps installed while the lock is armed. New packages are suspended until the user
 * un-quarantines them through the per-item delay queue; app updates (`EXTRA_REPLACING == true`)
 * are never touched.
 */
object AutoQuarantineManager {

    private const val PREFS_NAME = "auto_quarantine_prefs"
    private const val KEY_INITIALIZED = "initialized"
    private const val KEY_APPROVED_PACKAGES = "approved_packages"
    private const val KEY_QUARANTINED_PACKAGES = "quarantined_packages"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = LockPolicyEngine.isAutoQuarantineEnabled(context)

    fun isActive(context: Context): Boolean =
        isEnabled(context) && LockPolicyEngine.isArmed(context)

    fun isInitialized(context: Context): Boolean = prefs(context).getBoolean(KEY_INITIALIZED, false)

    fun getApprovedPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_APPROVED_PACKAGES, emptySet()).orEmpty().toSet()

    fun getQuarantinedPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_QUARANTINED_PACKAGES, emptySet()).orEmpty().toSet()

    fun isQuarantined(context: Context, packageName: String): Boolean =
        packageName in getQuarantinedPackages(context)

    fun isApproved(context: Context, packageName: String): Boolean =
        packageName in getApprovedPackages(context)

    /** Initializes the approved set with all currently installed non-system user packages. */
    fun ensureInitialized(context: Context, excludePackage: String? = null) {
        val prefs = prefs(context)
        if (prefs.getBoolean(KEY_INITIALIZED, false)) return
        val installed = installedUserPackages(context) - setOfNotNull(excludePackage)
        prefs.edit(commit = true) {
            putStringSet(KEY_APPROVED_PACKAGES, installed)
            putBoolean(KEY_INITIALIZED, true)
        }
    }

    fun ensureInitializedAsync(context: Context) {
        val app = context.applicationContext
        scope.launch { ensureInitialized(app) }
    }

    fun addApproved(context: Context, packageName: String) {
        val prefs = prefs(context)
        val approved = getApprovedPackages(context) + packageName
        prefs.edit(commit = true) { putStringSet(KEY_APPROVED_PACKAGES, approved) }
    }

    fun removeApproved(context: Context, packageName: String) {
        val prefs = prefs(context)
        val approved = getApprovedPackages(context) - packageName
        prefs.edit(commit = true) { putStringSet(KEY_APPROVED_PACKAGES, approved) }
    }

    /** Called when the lock transitions from UNLOCKED to an armed mode. */
    fun onArmed(context: Context, approveInstalled: Boolean = true) {
        if (!isEnabled(context)) return
        val app = context.applicationContext
        scope.launch {
            ensureInitialized(app)
            if (approveInstalled) snapshotInstalledAsApproved(app)
            reconcileBlocking(app)
        }
    }

    private fun snapshotInstalledAsApproved(context: Context) {
        val installed = installedUserPackages(context)
        if (installed.isEmpty()) return
        val approved = getApprovedPackages(context)
        val updated = approved + installed
        if (updated != approved) {
            prefs(context).edit(commit = true) { putStringSet(KEY_APPROVED_PACKAGES, updated) }
        }
    }

    /**
     * Suspends the package and adds it to the quarantined set. Returns `true` when the package is
     * quarantined (or already was).
     */
    fun quarantinePackage(context: Context, packageName: String): Boolean {
        if (ProtectedPackages.isProtected(context, packageName)) return false
        val alreadyQuarantined = getQuarantinedPackages(context)
        val isNew = packageName !in alreadyQuarantined

        val suspended = runCatching {
            val dpm = DeviceAdmin.policyManager
            val admin = DeviceAdmin.component
            if (!dpm.isAdminActive(admin) && !dpm.isDeviceOwnerApp(context.packageName)) return@runCatching false
            SuspensionCoordinator.addHold(
                context,
                packageName,
                SuspensionCoordinator.HoldReason.QUARANTINE
            )
        }.onFailure { Timber.w(it, "Failed to quarantine %s", packageName) }.getOrDefault(false)

        if (suspended && isNew) {
            val prefs = prefs(context)
            prefs.edit(commit = true) {
                putStringSet(KEY_QUARANTINED_PACKAGES, getQuarantinedPackages(context) + packageName)
            }
            SuspensionLogRepository.log(context, packageName, SuspensionReason.QUARANTINE)
        }
        AppRepository.invalidateCache()
        return suspended
    }

    /** Adds the package to approved_packages and lifts MANUAL/QUARANTINE holds. */
    fun approveAndUnsuspend(context: Context, packageName: String) {
        if (ProtectedPackages.isProtected(context, packageName)) return
        addApproved(context, packageName)
        val prefs = prefs(context)
        val quarantined = getQuarantinedPackages(context) - packageName
        prefs.edit(commit = true) { putStringSet(KEY_QUARANTINED_PACKAGES, quarantined) }

        SuspensionCoordinator.clearManualHolds(context, packageName)
        AppRepository.setManualSuspension(packageName, false)
        AppRepository.invalidateCache()
    }

    internal fun cleanupStaleQuarantine(context: Context, packageName: String) {
        val app = context.applicationContext
        val quarantined = getQuarantinedPackages(app)
        if (packageName in quarantined) {
            val updated = quarantined - packageName
            val approved = getApprovedPackages(app) + packageName
            prefs(app).edit(commit = true) {
                putStringSet(KEY_QUARANTINED_PACKAGES, updated)
                putStringSet(KEY_APPROVED_PACKAGES, approved)
            }
        }
    }

    /** Releases every quarantined package without leaving orphan QUARANTINE holds. */
    fun releaseAllQuarantines(context: Context) {
        val app = context.applicationContext
        val quarantined = getQuarantinedPackages(app)
        if (quarantined.isEmpty()) return
        val approved = getApprovedPackages(app) + quarantined
        prefs(app).edit(commit = true) {
            putStringSet(KEY_QUARANTINED_PACKAGES, emptySet())
            putStringSet(KEY_APPROVED_PACKAGES, approved)
        }
        quarantined.forEach { pkg ->
            SuspensionCoordinator.removeHold(
                app,
                pkg,
                SuspensionCoordinator.HoldReason.QUARANTINE
            )
        }
        AppRepository.invalidateCache()
    }

    /** Auto-relock for an un-quarantined app: removes approval and suspends it again. */
    fun requarantinePackage(context: Context, packageName: String) {
        removeApproved(context, packageName)
        quarantinePackage(context, packageName)
    }

    fun onPackageRemoved(context: Context, packageName: String) {
        val prefs = prefs(context)
        val approved = getApprovedPackages(context) - packageName
        val quarantined = getQuarantinedPackages(context) - packageName
        prefs.edit(commit = true) {
            putStringSet(KEY_APPROVED_PACKAGES, approved)
            putStringSet(KEY_QUARANTINED_PACKAGES, quarantined)
        }
        SuspensionCoordinator.forgetPackage(context, packageName)
    }

    /**
     * Dynamic `ACTION_PACKAGE_ADDED` handler. Returns `true` when the package was quarantined.
     * Updates (`EXTRA_REPLACING == true`), protected packages and our own package pass through.
     */
    fun onPackageAdded(context: Context, packageName: String, replacing: Boolean): Boolean {
        if (replacing) return false
        if (ProtectedPackages.isProtected(context, packageName)) return false
        if (!LockPolicyEngine.isArmed(context) || !isEnabled(context)) {
            addApproved(context, packageName)
            return false
        }

        ensureInitialized(context, excludePackage = packageName)
        if (isApproved(context, packageName)) return false
        return quarantinePackage(context, packageName)
    }

    /**
     * Reconciles every currently installed user package against the persisted approved list.
     * Installations that completed while the service/boot was down are caught here.
     */
    fun reconcile(context: Context) {
        val app = context.applicationContext
        scope.launch { reconcileBlocking(app) }
    }

    private fun reconcileBlocking(context: Context) {
        if (!isEnabled(context) || !LockPolicyEngine.isArmed(context)) return
        ensureInitialized(context)

        val approved = getApprovedPackages(context)
        val installed = installedUserPackages(context)
        installed
            .filter { it !in approved && !ProtectedPackages.isProtected(context, it) }
            .forEach { pkg ->
                quarantinePackage(context, pkg)
            }
    }

    private fun installedUserPackages(context: Context): Set<String> {
        val pm = context.packageManager
        val apps = runCatching {
            pm.getInstalledApplications(0)
        }.getOrDefault(emptyList())
        val protected = ProtectedPackages.all(context)
        return apps.asSequence()
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .map { it.packageName }
            .filter { it !in protected }
            .toSet()
    }
}
