package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import timber.log.Timber

/**
 * Central safe entry point for package suspension. Every call filters protected and uninstalled
 * packages and wraps the [DevicePolicyManager] call so a single stale package can never crash a
 * watchdog or receiver.
 */
object SafeSuspension {

    fun isInstalled(context: Context, packageName: String): Boolean {
        val pm = context.applicationContext.packageManager
        return runCatching {
            pm.getApplicationInfo(packageName, 0)
            true
        }.getOrElse {
            runCatching {
                pm.getInstalledApplications(0).any { it.packageName == packageName }
            }.getOrDefault(false)
        }
    }

    fun filterEligible(context: Context, packages: Collection<String>): List<String> {
        val app = context.applicationContext
        return packages.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .filterNot { ProtectedPackages.isProtected(app, it) }
            .filter { isInstalled(app, it) }
            .toList()
    }

    fun setSuspended(context: Context, packages: Collection<String>, suspended: Boolean): Set<String> {
        val app = context.applicationContext
        val eligible = filterEligible(app, packages)
        if (eligible.isEmpty()) return emptySet()
        val dpm = runCatching { app.getSystemService(DevicePolicyManager::class.java) }.getOrNull()
            ?: return emptySet()
        val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
        val canManage = runCatching {
            dpm.isAdminActive(admin) || dpm.isDeviceOwnerApp(app.packageName)
        }.getOrDefault(false)
        if (!canManage) return emptySet()
        return runCatching {
            dpm.setPackagesSuspended(admin, eligible.toTypedArray(), suspended)
            AppRepository.invalidateCache()
            eligible.toSet()
        }.onFailure { error ->
            Timber.w(error, "Failed to set suspension=%s for %s", suspended, eligible)
        }.getOrDefault(emptySet())
    }
}
