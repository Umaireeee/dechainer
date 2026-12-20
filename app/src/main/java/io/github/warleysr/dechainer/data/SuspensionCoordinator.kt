package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Persisted, reference-counted suspension holds. A package is suspended while at least one hold
 * reason exists for it; removing a hold only lifts the OS suspension once no reason remains.
 */
object SuspensionCoordinator {

    enum class HoldReason {
        MANUAL,
        TIME_LIMIT,
        TIME_WINDOW,
        BACKGROUND_MEDIA,
        BOOT_LOCK,
        UNSUPPORTED_BROWSER,
        QUARANTINE,
        WATCHDOG,
        SPAM,
        IMPULSE
    }

    private const val PREFS_NAME = "suspension_coordinator_prefs"
    private const val KEY_HOLDS = "holds"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun load(context: Context): MutableMap<String, MutableSet<HoldReason>> {
        val raw = prefs(context).getString(KEY_HOLDS, null)
        if (raw.isNullOrBlank()) return mutableMapOf()
        return try {
            val root = JSONObject(raw)
            val result = mutableMapOf<String, MutableSet<HoldReason>>()
            root.keys().forEach { pkg ->
                val array = root.optJSONArray(pkg) ?: return@forEach
                val reasons = mutableSetOf<HoldReason>()
                for (i in 0 until array.length()) {
                    val name = array.optString(i)
                    runCatching { HoldReason.valueOf(name) }.getOrNull()?.let { reasons.add(it) }
                }
                if (reasons.isNotEmpty()) result[pkg] = reasons
            }
            result
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    private fun save(context: Context, holds: Map<String, Set<HoldReason>>) {
        val root = JSONObject()
        holds.forEach { (pkg, reasons) ->
            if (reasons.isNotEmpty()) {
                val array = JSONArray()
                reasons.forEach { array.put(it.name) }
                root.put(pkg, array)
            }
        }
        prefs(context).edit(commit = true) {
            if (holds.isEmpty()) remove(KEY_HOLDS) else putString(KEY_HOLDS, root.toString())
        }
    }

    @Synchronized
    fun getHolds(context: Context, packageName: String): Set<HoldReason> =
        load(context)[packageName]?.toSet() ?: emptySet()

    @Synchronized
    fun hasHold(context: Context, packageName: String): Boolean =
        getHolds(context, packageName).isNotEmpty()

    @Synchronized
    fun getHeldPackages(context: Context): Set<String> = load(context).keys.toSet()

    /**
     * Adds [reason] to [packageName]'s hold set and (re)applies the OS suspension. State is
     * persisted only after DPM accepts the suspension so a failed call never leaves a phantom hold.
     * Protected packages are never held.
     */
    @Synchronized
    fun addHold(context: Context, packageName: String, reason: HoldReason): Boolean {
        val app = context.applicationContext
        val pkg = packageName.trim()
        if (pkg.isEmpty() || ProtectedPackages.isProtected(app, pkg)) return false
        val suspended = SafeSuspension.setSuspended(app, listOf(pkg), true)
        if (suspended.isEmpty()) return false
        val holds = load(app)
        val reasons = holds.getOrPut(pkg) { mutableSetOf() }
        if (reasons.add(reason)) save(app, holds)
        return true
    }

    @Synchronized
    fun addHolds(context: Context, packages: Collection<String>, reason: HoldReason): Set<String> =
        packages.mapNotNull { pkg -> pkg.takeIf { addHold(context, pkg, reason) } }.toSet()

    /**
     * Removes [reason]. The OS suspension is lifted only when no other hold reason remains, and the
     * real OS suspension state is always reconciled so a package can never stay stuck suspended.
     */
    @Synchronized
    fun removeHold(context: Context, packageName: String, reason: HoldReason): Set<HoldReason> {
        val app = context.applicationContext
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return emptySet()
        val holds = load(app)
        val reasons = holds[pkg]
        if (reasons == null) {
            reconcilePackageLocked(app, pkg, shouldBeSuspended = false)
            return emptySet()
        }
        reasons.remove(reason)
        if (reasons.isEmpty()) {
            holds.remove(pkg)
            save(app, holds)
            reconcilePackageLocked(app, pkg, shouldBeSuspended = false)
            return emptySet()
        }
        holds[pkg] = reasons
        save(app, holds)
        reconcilePackageLocked(app, pkg, shouldBeSuspended = true)
        return reasons.toSet()
    }

    @Synchronized
    fun removeHolds(context: Context, packages: Collection<String>, reason: HoldReason) {
        packages.forEach { removeHold(context, it, reason) }
    }

    @Synchronized
    fun removeAllHoldsWithReason(context: Context, reason: HoldReason) {
        val app = context.applicationContext
        val holds = load(app)
        if (holds.isEmpty()) return
        var changed = false
        holds.keys.toList().forEach { pkg ->
            val reasons = holds[pkg] ?: return@forEach
            if (!reasons.remove(reason)) return@forEach
            changed = true
            if (reasons.isEmpty()) {
                holds.remove(pkg)
                reconcilePackageLocked(app, pkg, shouldBeSuspended = false)
            } else {
                holds[pkg] = reasons
                reconcilePackageLocked(app, pkg, shouldBeSuspended = true)
            }
        }
        if (changed) save(app, holds)
    }

    fun releaseDailyHolds(context: Context) {
        removeAllHoldsWithReason(context, HoldReason.TIME_LIMIT)
        removeAllHoldsWithReason(context, HoldReason.BACKGROUND_MEDIA)
    }

    /** Reconciles one package's OS suspension with its persisted hold set. */
    @Synchronized
    fun reconcilePackage(context: Context, packageName: String) {
        val app = context.applicationContext
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return
        val reasons = load(app)[pkg]
        reconcilePackageLocked(app, pkg, shouldBeSuspended = !reasons.isNullOrEmpty())
    }

    private fun reconcilePackageLocked(app: Context, pkg: String, shouldBeSuspended: Boolean) {
        if (ProtectedPackages.isProtected(app, pkg)) return
        if (!shouldBeSuspended) {
            SafeSuspension.setSuspended(app, listOf(pkg), false)
            return
        }
        val dpm = runCatching { app.getSystemService(DevicePolicyManager::class.java) }.getOrNull() ?: return
        val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
        val currentlySuspended = runCatching { dpm.isPackageSuspended(admin, pkg) }.getOrDefault(false)
        if (!currentlySuspended) {
            SafeSuspension.setSuspended(app, listOf(pkg), true)
        }
    }

    /**
     * Manual unsuspend clears only MANUAL and QUARANTINE; WATCHDOG, SPAM and IMPULSE holds keep the
     * package suspended.
     */
    @Synchronized
    fun clearManualHolds(context: Context, packageName: String): Set<HoldReason> {
        val app = context.applicationContext
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return emptySet()
        val holds = load(app)
        val reasons = holds[pkg]
        if (reasons == null) {
            reconcilePackageLocked(app, pkg, shouldBeSuspended = false)
            return emptySet()
        }
        reasons.remove(HoldReason.MANUAL)
        reasons.remove(HoldReason.QUARANTINE)
        if (reasons.isEmpty()) {
            holds.remove(pkg)
            save(app, holds)
            reconcilePackageLocked(app, pkg, shouldBeSuspended = false)
            return emptySet()
        }
        holds[pkg] = reasons
        save(app, holds)
        reconcilePackageLocked(app, pkg, shouldBeSuspended = true)
        return reasons.toSet()
    }

    @Synchronized
    fun manualUnsuspend(context: Context, packageName: String): Set<HoldReason> =
        clearManualHolds(context, packageName)

    /** Drops persisted state for an uninstalled package without touching DPM. */
    @Synchronized
    fun forgetPackage(context: Context, packageName: String) {
        val app = context.applicationContext
        val holds = load(app)
        if (holds.remove(packageName.trim()) != null) {
            runCatching { save(app, holds) }.onFailure { Timber.w(it, "Failed to forget holds for %s", packageName) }
        }
    }
}
