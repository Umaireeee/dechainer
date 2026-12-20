package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.security.SecurityManager
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Persisted, reference-counted suspension holds. A package is suspended while at least one hold
 * reason exists for it; removing a hold only lifts the OS suspension once no reason remains.
 *
 * Timed holds (IMPULSE, SPAM, WATCHDOG) and limit/window/media holds are validated against their
 * source of truth when reconciling so an expired restriction can never orphan an app in Suspended.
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

    /**
     * Reconciles one package's holds and OS suspension. Expired timed holds and stale
     * limit/window/media holds are dropped first; the package is unsuspended when nothing remains.
     */
    @Synchronized
    fun reconcilePackage(context: Context, packageName: String): Set<HoldReason> {
        val app = context.applicationContext
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return emptySet()
        return pruneAndReconcilePackageLocked(app, pkg)
    }

    /**
     * Prunes stale holds for every known held package and reconciles DPM. When [includeSuspendedScan]
     * is true also lifts any OS suspension that has no corresponding active hold.
     */
    @Synchronized
    fun reconcileAll(context: Context, includeSuspendedScan: Boolean = true) {
        val app = context.applicationContext
        val holds = load(app)
        val toCleanup = mutableMapOf<String, Set<HoldReason>>()
        var changed = false

        holds.keys.toList().forEach { pkg ->
            val reasons = holds[pkg]?.toMutableSet() ?: return@forEach
            val stale = staleReasons(app, pkg, reasons)
            if (stale.isNotEmpty()) {
                reasons.removeAll(stale)
                changed = true
                toCleanup[pkg] = stale
                if (reasons.isEmpty()) holds.remove(pkg) else holds[pkg] = reasons
            }
        }
        if (changed) save(app, holds)

        toCleanup.forEach { (pkg, stale) -> cleanupExpiredMetadata(app, pkg, stale) }

        val heldPackages = holds.keys.toSet()
        heldPackages.forEach { pkg ->
            reconcilePackageLocked(app, pkg, shouldBeSuspended = true)
        }
        toCleanup.keys.forEach { pkg ->
            if (pkg !in heldPackages) {
                reconcilePackageLocked(app, pkg, shouldBeSuspended = false)
            }
        }

        if (includeSuspendedScan) {
            val dpm = runCatching { app.getSystemService(DevicePolicyManager::class.java) }.getOrNull()
            if (dpm != null) {
                val admin = ComponentName(app, DechainerDeviceAdminReceiver::class.java)
                val installed = runCatching {
                    app.packageManager.getInstalledApplications(0).map { it.packageName }
                }.getOrDefault(emptyList())
                installed.forEach { pkg ->
                    if (pkg in heldPackages) return@forEach
                    if (ProtectedPackages.isProtected(app, pkg)) return@forEach
                    val suspended = runCatching { dpm.isPackageSuspended(admin, pkg) }.getOrDefault(false)
                    if (suspended) {
                        SafeSuspension.setSuspended(app, listOf(pkg), false)
                    }
                }
            }
        }
    }

    /**
     * Re-evaluates a package's TIME_LIMIT hold against the current app/group limits and usage.
     * Called immediately after any limit edit so raising/disabling/deleting a limit releases a
     * suspended app, while lowering a limit below current usage suspends it right away.
     */
    @Synchronized
    fun reconcileTimeLimitHold(context: Context, packageName: String) {
        val app = context.applicationContext
        val pkg = packageName.trim()
        if (pkg.isEmpty() || ProtectedPackages.isProtected(app, pkg)) return
        val active = LimitRules.isTimeLimitReached(app, pkg)
        val reasons = load(app)[pkg].orEmpty()
        if (active) {
            if (HoldReason.TIME_LIMIT !in reasons) {
                if (addHold(app, pkg, HoldReason.TIME_LIMIT)) {
                    SuspensionLogRepository.log(app, pkg, SuspensionReason.TIME_LIMIT, "Time limit reached")
                }
            } else {
                reconcilePackageLocked(app, pkg, shouldBeSuspended = true)
            }
        } else if (HoldReason.TIME_LIMIT in reasons) {
            removeHold(app, pkg, HoldReason.TIME_LIMIT)
        }
    }

    @Synchronized
    fun reconcileTimeLimitHolds(context: Context, packages: Collection<String>) {
        packages.forEach { reconcileTimeLimitHold(context, it) }
    }

    /** Drops stale TIME_LIMIT/BACKGROUND_MEDIA/timed holds for a package without clearing manual holds. */
    @Synchronized
    fun prunePackage(context: Context, packageName: String): Set<HoldReason> {
        val app = context.applicationContext
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return emptySet()
        return pruneAndReconcilePackageLocked(app, pkg)
    }

    private fun pruneAndReconcilePackageLocked(app: Context, pkg: String): Set<HoldReason> {
        val holds = load(app)
        val reasons = holds[pkg]
        if (reasons == null) {
            reconcilePackageLocked(app, pkg, shouldBeSuspended = false)
            return emptySet()
        }
        val stale = staleReasons(app, pkg, reasons)
        if (stale.isNotEmpty()) {
            reasons.removeAll(stale)
            if (reasons.isEmpty()) holds.remove(pkg) else holds[pkg] = reasons
            save(app, holds)
            cleanupExpiredMetadata(app, pkg, stale)
        }
        val remaining = holds[pkg]?.toSet() ?: emptySet()
        reconcilePackageLocked(app, pkg, shouldBeSuspended = remaining.isNotEmpty())
        return remaining
    }

    private fun staleReasons(
        app: Context,
        pkg: String,
        reasons: Set<HoldReason>
    ): Set<HoldReason> {
        val stale = mutableSetOf<HoldReason>()
        if (HoldReason.TIME_LIMIT in reasons && !LimitRules.isTimeLimitReached(app, pkg)) {
            stale.add(HoldReason.TIME_LIMIT)
        }
        if (HoldReason.TIME_WINDOW in reasons && !LimitRules.isOutsideTimeWindow(app, pkg)) {
            stale.add(HoldReason.TIME_WINDOW)
        }
        if (HoldReason.BACKGROUND_MEDIA in reasons && !LimitRules.isBackgroundMediaRestricted(app, pkg)) {
            stale.add(HoldReason.BACKGROUND_MEDIA)
        }
        if (HoldReason.IMPULSE in reasons && SecurityManager.isImpulseHoldStale(app, pkg)) {
            stale.add(HoldReason.IMPULSE)
        }
        if (HoldReason.SPAM in reasons && ActivitySpamBreaker.isHoldExpired(app, pkg)) {
            stale.add(HoldReason.SPAM)
        }
        if (HoldReason.WATCHDOG in reasons && WatchdogManager.isHoldExpired(app, pkg)) {
            stale.add(HoldReason.WATCHDOG)
        }
        if (HoldReason.QUARANTINE in reasons &&
            (pkg !in AutoQuarantineManager.getQuarantinedPackages(app) ||
                !LockPolicyEngine.isAutoQuarantineEnabled(app))
        ) {
            stale.add(HoldReason.QUARANTINE)
        }
        return stale
    }

    private fun cleanupExpiredMetadata(app: Context, pkg: String, stale: Set<HoldReason>) {
        if (HoldReason.IMPULSE in stale) {
            runCatching { SecurityManager.cleanupExpiredImpulseMetadata(app, pkg) }
                .onFailure { Timber.w(it, "Failed to clean expired impulse metadata") }
        }
        if (HoldReason.SPAM in stale) {
            runCatching { ActivitySpamBreaker.cleanupExpiredMetadata(app, pkg) }
                .onFailure { Timber.w(it, "Failed to clean expired spam metadata") }
        }
        if (HoldReason.WATCHDOG in stale) {
            runCatching { WatchdogManager.cleanupExpiredMetadata(app, pkg) }
                .onFailure { Timber.w(it, "Failed to clean expired watchdog metadata") }
        }
        if (HoldReason.QUARANTINE in stale) {
            runCatching { AutoQuarantineManager.cleanupStaleQuarantine(app, pkg) }
                .onFailure { Timber.w(it, "Failed to clean stale quarantine metadata") }
        }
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
     * Manual unsuspend clears MANUAL and QUARANTINE, then re-evaluates TIME_LIMIT and timed holds.
     * WATCHDOG, SPAM and IMPULSE holds remain only while their underlying timer/block is active.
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
        val stale = staleReasons(app, pkg, reasons)
        if (stale.isNotEmpty()) {
            reasons.removeAll(stale)
        }
        if (reasons.isEmpty()) {
            holds.remove(pkg)
            save(app, holds)
            if (stale.isNotEmpty()) cleanupExpiredMetadata(app, pkg, stale)
            reconcilePackageLocked(app, pkg, shouldBeSuspended = false)
            return emptySet()
        }
        holds[pkg] = reasons
        save(app, holds)
        if (stale.isNotEmpty()) cleanupExpiredMetadata(app, pkg, stale)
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
