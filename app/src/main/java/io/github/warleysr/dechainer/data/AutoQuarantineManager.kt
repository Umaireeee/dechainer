package io.github.warleysr.dechainer.data

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.core.content.edit
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.notifications.AutoQuarantineReceiver
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.utils.ExactAlarmScheduler
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Automatically quarantines brand-new user-installed apps via `DevicePolicyManager.setPackagesSuspended`
 * for [DelayLockManager.getGlobalDelayMs] while letting updates (`EXTRA_REPLACING == true` or
 * packages already in `knownInstalledPackages`) and system apps through untouched.
 *
 * Also manages an optional toggle to auto-suspend secondary OEM app stores while keeping
 * Google Play Store (`com.android.vending`) usable.
 */
object AutoQuarantineManager {

    const val PREFS_NAME = "auto_quarantine_prefs"
    const val PLAY_STORE_PACKAGE = "com.android.vending"

    val OEM_APP_STORE_PACKAGES: Set<String> = setOf(
        "com.xiaomi.mipicks",
        "com.sec.android.app.samsungapps",
        "com.huawei.appmarket",
        "com.hihonor.appmarket",
        "com.vivo.appstore",
        "com.bbk.appstore",
        "com.heytap.market",
        "com.oppo.market",
        "com.oneplus.store",
        "com.amazon.venezia"
    )

    private const val KEY_ENABLED = "enabled"
    private const val KEY_SUSPEND_OEM_STORES = "suspend_oem_stores"
    private const val KEY_KNOWN_PACKAGES = "known_installed_packages"
    private const val KEY_QUARANTINED_ENTRIES = "quarantined_entries_json"
    private const val KEY_OEM_SUSPENDED_PACKAGES = "oem_suspended_packages"
    private const val KEY_LAST_ELAPSED_MS = "last_elapsed_ms"
    private const val KEY_LAST_BOOT_COUNT = "last_boot_count"

    private const val ALARM_REQUEST_CODE = 0x51554101

    @Volatile
    var onStateChanged: (() -> Unit)? = null

    data class QuarantineEntry(
        val packageName: String,
        val targetDurationMs: Long,
        val accumulatedMs: Long
    ) {
        val remainingMs: Long
            get() = (targetDurationMs - accumulatedMs).coerceAtLeast(0L)
    }

    sealed interface ToggleResult {
        data object Applied : ToggleResult
        data class Queued(val entry: DelayLockManager.DelayEntry) : ToggleResult
        data class AlreadyPending(val entry: DelayLockManager.DelayEntry) : ToggleResult
    }

    enum class InstallAction {
        ALLOWED_DISABLED,
        ALLOWED_UPDATE,
        ALLOWED_KNOWN,
        ALLOWED_SYSTEM,
        QUARANTINED,
        ALREADY_QUARANTINED,
        OEM_STORE_SUSPENDED,
        IGNORED
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    @Synchronized
    fun isSuspendOemStoresEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SUSPEND_OEM_STORES, false)

    @Synchronized
    fun getKnownPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_KNOWN_PACKAGES, emptySet()).orEmpty().toSet()

    @Synchronized
    fun getQuarantinedEntries(context: Context): List<QuarantineEntry> =
        decodeEntries(prefs(context).getString(KEY_QUARANTINED_ENTRIES, null))

    @Synchronized
    fun getQuarantinedPackages(context: Context): Set<String> =
        getQuarantinedEntries(context).mapTo(mutableSetOf()) { it.packageName }

    @Synchronized
    fun isQuarantined(context: Context, packageName: String): Boolean =
        getQuarantinedEntries(context).any { it.packageName == packageName }

    @Synchronized
    fun isOemStoreSuspended(context: Context, packageName: String): Boolean =
        packageName in prefs(context).getStringSet(KEY_OEM_SUSPENDED_PACKAGES, emptySet()).orEmpty()

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean): ToggleResult {
        val app = context.applicationContext
        if (enabled) {
            val installed = app.packageManager
                .getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
                .mapTo(mutableSetOf()) { it.packageName }
            installed.add(app.packageName)

            val nowElapsed = DelayLockManager.timeSource.elapsedRealtime().coerceAtLeast(0L)
            val nowBoot = DelayLockManager.timeSource.bootCount(app)
            prefs(app).edit(commit = true) {
                putBoolean(KEY_ENABLED, true)
                putStringSet(KEY_KNOWN_PACKAGES, installed)
                putLong(KEY_LAST_ELAPSED_MS, nowElapsed)
                putInt(KEY_LAST_BOOT_COUNT, nowBoot)
            }
            onStateChanged?.invoke()
            return ToggleResult.Applied
        }

        if (!isEnabled(app)) {
            return ToggleResult.Applied
        }

        if (DelayLockManager.isUnlocked(app, DelayLockManager.KEY_AUTO_QUARANTINE)) {
            DelayLockManager.consumeUnlock(app, DelayLockManager.KEY_AUTO_QUARANTINE)
            val entries = getQuarantinedEntries(app)
            val known = getKnownPackages(app).toMutableSet()
            val releasable = mutableListOf<String>()
            entries.forEach { entry ->
                known.add(entry.packageName)
                DelayLockManager.cancel(app, DelayLockManager.quarantineKey(entry.packageName))
                if (!UsageLimitEngine.shouldKeepSuspended(app, entry.packageName, ignoreQuarantine = true)) {
                    releasable.add(entry.packageName)
                }
            }
            if (releasable.isNotEmpty()) {
                suspendViaDpm(app, releasable.toTypedArray(), false)
            }
            prefs(app).edit(commit = true) {
                putBoolean(KEY_ENABLED, false)
                putStringSet(KEY_KNOWN_PACKAGES, known)
                remove(KEY_QUARANTINED_ENTRIES)
            }
            ExactAlarmScheduler.cancel(app, alarmPendingIntent(app))
            onStateChanged?.invoke()
            return ToggleResult.Applied
        }

        return when (val q = DelayLockManager.queueUnlock(
            app,
            DelayLockManager.KEY_AUTO_QUARANTINE,
            "Disable Auto-Quarantine"
        )) {
            is DelayLockManager.QueueResult.Queued -> ToggleResult.Queued(q.entry)
            is DelayLockManager.QueueResult.AlreadyPending -> ToggleResult.AlreadyPending(q.entry)
            is DelayLockManager.QueueResult.AlreadyUnlocked -> {
                DelayLockManager.consumeUnlock(app, DelayLockManager.KEY_AUTO_QUARANTINE)
                setEnabled(app, false)
            }
        }
    }

    @Synchronized
    fun onPackageAdded(
        context: Context,
        packageName: String,
        isReplacing: Boolean
    ): InstallAction {
        val app = context.applicationContext
        if (packageName.isBlank() || packageName == app.packageName) {
            return InstallAction.IGNORED
        }

        if (isSuspendOemStoresEnabled(app) &&
            packageName in OEM_APP_STORE_PACKAGES &&
            packageName != PLAY_STORE_PACKAGE
        ) {
            if (suspendViaDpm(app, arrayOf(packageName), true)) {
                SuspensionLogRepository.log(app, packageName, SuspensionReason.OEM_APP_STORE)
            }
            val currentOem = prefs(app).getStringSet(KEY_OEM_SUSPENDED_PACKAGES, emptySet()).orEmpty().toMutableSet()
            if (currentOem.add(packageName)) {
                prefs(app).edit(commit = true) { putStringSet(KEY_OEM_SUSPENDED_PACKAGES, currentOem) }
            }
            onStateChanged?.invoke()
            return InstallAction.OEM_STORE_SUSPENDED
        }

        if (!isEnabled(app)) {
            return InstallAction.ALLOWED_DISABLED
        }

        val known = getKnownPackages(app).toMutableSet()
        if (isReplacing) {
            if (known.add(packageName)) {
                prefs(app).edit(commit = true) { putStringSet(KEY_KNOWN_PACKAGES, known) }
                onStateChanged?.invoke()
            }
            return InstallAction.ALLOWED_UPDATE
        }

        if (packageName in known) {
            return InstallAction.ALLOWED_KNOWN
        }

        val appInfo = runCatching {
            app.packageManager.getApplicationInfo(packageName, 0)
        }.getOrNull() ?: return InstallAction.IGNORED

        if (isSystemPackage(appInfo)) {
            if (known.add(packageName)) {
                prefs(app).edit(commit = true) { putStringSet(KEY_KNOWN_PACKAGES, known) }
                onStateChanged?.invoke()
            }
            return InstallAction.ALLOWED_SYSTEM
        }

        val entries = syncInternal(app).toMutableList()
        if (entries.any { it.packageName == packageName }) {
            suspendViaDpm(app, arrayOf(packageName), true)
            return InstallAction.ALREADY_QUARANTINED
        }

        val durationMs = DelayLockManager.getGlobalDelayMs(app)
        suspendViaDpm(app, arrayOf(packageName), true)
        SuspensionLogRepository.log(app, packageName, SuspensionReason.AUTO_QUARANTINE)
        AppRepository.invalidateCache()

        entries.add(QuarantineEntry(packageName = packageName, targetDurationMs = durationMs, accumulatedMs = 0L))
        saveEntriesAndAnchor(app, entries)
        scheduleNextAlarm(app, entries)
        onStateChanged?.invoke()
        return InstallAction.QUARANTINED
    }

    @Synchronized
    fun onPackageFullyRemoved(context: Context, packageName: String) {
        val app = context.applicationContext
        val entries = getQuarantinedEntries(app).toMutableList()
        val removedEntry = entries.removeAll { it.packageName == packageName }
        val known = getKnownPackages(app).toMutableSet()
        val removedKnown = known.remove(packageName)
        val oem = prefs(app).getStringSet(KEY_OEM_SUSPENDED_PACKAGES, emptySet()).orEmpty().toMutableSet()
        val removedOem = oem.remove(packageName)

        if (removedEntry || removedKnown || removedOem) {
            prefs(app).edit(commit = true) {
                putStringSet(KEY_KNOWN_PACKAGES, known)
                putStringSet(KEY_OEM_SUSPENDED_PACKAGES, oem)
                putString(KEY_QUARANTINED_ENTRIES, encodeEntries(entries))
            }
            if (removedEntry) {
                DelayLockManager.cancel(app, DelayLockManager.quarantineKey(packageName))
                scheduleNextAlarm(app, entries)
            }
            onStateChanged?.invoke()
        }
    }

    /**
     * Frame-1 fallback called from `DechainerAccessibilityService`: immediately blocks and
     * quarantines an unapproved newly installed package (or re-suspends a quarantined one).
     * Returns `true` if the package should be ejected from the foreground.
     */
    @Synchronized
    fun handlePackageOpened(context: Context, packageName: String): Boolean {
        val app = context.applicationContext
        if (packageName.isBlank() || packageName == app.packageName) return false
        if (isQuarantined(app, packageName)) {
            suspendViaDpm(app, arrayOf(packageName), true)
            return true
        }
        val action = onPackageAdded(app, packageName, isReplacing = false)
        return action == InstallAction.QUARANTINED ||
            action == InstallAction.ALREADY_QUARANTINED ||
            action == InstallAction.OEM_STORE_SUSPENDED
    }

    @Synchronized
    fun sync(context: Context): List<String> {
        val app = context.applicationContext
        val entries = getQuarantinedEntries(app)
        if (entries.isEmpty()) {
            anchorClock(app)
            return emptyList()
        }
        val released = mutableListOf<String>()
        val updated = syncInternal(app, releasedOut = released)
        scheduleNextAlarm(app, updated)
        if (released.isNotEmpty()) {
            onStateChanged?.invoke()
        }
        return released
    }

    @Synchronized
    fun scanInstalledPackages(context: Context): List<String> {
        val app = context.applicationContext
        val installedApps = app.packageManager.getInstalledApplications(0)

        if (isSuspendOemStoresEnabled(app)) {
            val installedOemStores = installedApps
                .map { it.packageName }
                .filter { it in OEM_APP_STORE_PACKAGES && it != PLAY_STORE_PACKAGE && it != app.packageName }
            if (installedOemStores.isNotEmpty()) {
                val trackedOem = prefs(app).getStringSet(KEY_OEM_SUSPENDED_PACKAGES, emptySet()).orEmpty().toMutableSet()
                val newlySuspended = installedOemStores.filter { it !in trackedOem }
                suspendViaDpm(app, installedOemStores.toTypedArray(), true)
                if (newlySuspended.isNotEmpty()) {
                    newlySuspended.forEach { SuspensionLogRepository.log(app, it, SuspensionReason.OEM_APP_STORE) }
                    trackedOem.addAll(newlySuspended)
                    prefs(app).edit(commit = true) { putStringSet(KEY_OEM_SUSPENDED_PACKAGES, trackedOem) }
                    onStateChanged?.invoke()
                }
            }
        }

        if (!isEnabled(app)) {
            return emptyList()
        }

        val released = mutableListOf<String>()
        val entries = syncInternal(app, releasedOut = released).toMutableList()
        val known = getKnownPackages(app).toMutableSet()
        val quarantinedSet = entries.mapTo(mutableSetOf()) { it.packageName }
        val durationMs = DelayLockManager.getGlobalDelayMs(app)
        val newlyQuarantined = mutableListOf<String>()
        var knownChanged = false

        for (appInfo in installedApps) {
            val pkg = appInfo.packageName
            if (pkg == app.packageName || pkg in known || pkg in quarantinedSet) continue
            if (isSystemPackage(appInfo)) {
                known.add(pkg)
                knownChanged = true
                continue
            }
            if (isSuspendOemStoresEnabled(app) && pkg in OEM_APP_STORE_PACKAGES) {
                continue
            }
            newlyQuarantined.add(pkg)
            entries.add(QuarantineEntry(packageName = pkg, targetDurationMs = durationMs, accumulatedMs = 0L))
            quarantinedSet.add(pkg)
        }

        if (newlyQuarantined.isNotEmpty()) {
            suspendViaDpm(app, newlyQuarantined.toTypedArray(), true)
            newlyQuarantined.forEach { pkg ->
                SuspensionLogRepository.log(app, pkg, SuspensionReason.AUTO_QUARANTINE)
            }
            AppRepository.invalidateCache()
        }

        if (knownChanged) {
            prefs(app).edit(commit = true) { putStringSet(KEY_KNOWN_PACKAGES, known) }
        }
        if (newlyQuarantined.isNotEmpty()) {
            saveEntriesAndAnchor(app, entries)
        }
        scheduleNextAlarm(app, entries)
        if (newlyQuarantined.isNotEmpty() || released.isNotEmpty() || knownChanged) {
            onStateChanged?.invoke()
        }
        return newlyQuarantined
    }

    fun syncAndScan(context: Context): List<String> = scanInstalledPackages(context)

    @Synchronized
    fun requestEarlyRelease(context: Context, packageName: String): ToggleResult {
        val app = context.applicationContext
        val entries = syncInternal(app).toMutableList()
        if (entries.none { it.packageName == packageName }) {
            return ToggleResult.Applied
        }

        val key = DelayLockManager.quarantineKey(packageName)
        if (DelayLockManager.isUnlocked(app, key)) {
            DelayLockManager.consumeUnlock(app, key)
            entries.removeAll { it.packageName == packageName }
            val known = getKnownPackages(app).toMutableSet().apply { add(packageName) }
            prefs(app).edit(commit = true) {
                putStringSet(KEY_KNOWN_PACKAGES, known)
                putString(KEY_QUARANTINED_ENTRIES, encodeEntries(entries))
            }
            if (!UsageLimitEngine.shouldKeepSuspended(app, packageName, ignoreQuarantine = true)) {
                suspendViaDpm(app, arrayOf(packageName), false)
            }
            scheduleNextAlarm(app, entries)
            onStateChanged?.invoke()
            return ToggleResult.Applied
        }

        return when (val q = DelayLockManager.queueUnlock(app, key, "Release $packageName early")) {
            is DelayLockManager.QueueResult.Queued -> ToggleResult.Queued(q.entry)
            is DelayLockManager.QueueResult.AlreadyPending -> ToggleResult.AlreadyPending(q.entry)
            is DelayLockManager.QueueResult.AlreadyUnlocked -> {
                DelayLockManager.consumeUnlock(app, key)
                requestEarlyRelease(app, packageName)
            }
        }
    }

    @Synchronized
    fun setSuspendOemStores(context: Context, enabled: Boolean): ToggleResult {
        val app = context.applicationContext
        if (enabled) {
            val installedOem = app.packageManager.getInstalledApplications(0)
                .map { it.packageName }
                .filter { it in OEM_APP_STORE_PACKAGES && it != PLAY_STORE_PACKAGE && it != app.packageName }
            if (installedOem.isNotEmpty()) {
                suspendViaDpm(app, installedOem.toTypedArray(), true)
                installedOem.forEach { SuspensionLogRepository.log(app, it, SuspensionReason.OEM_APP_STORE) }
                AppRepository.invalidateCache()
            }
            prefs(app).edit(commit = true) {
                putBoolean(KEY_SUSPEND_OEM_STORES, true)
                putStringSet(KEY_OEM_SUSPENDED_PACKAGES, installedOem.toSet())
            }
            onStateChanged?.invoke()
            return ToggleResult.Applied
        }

        if (!isSuspendOemStoresEnabled(app)) {
            return ToggleResult.Applied
        }

        if (DelayLockManager.isUnlocked(app, DelayLockManager.KEY_AUTO_QUARANTINE)) {
            DelayLockManager.consumeUnlock(app, DelayLockManager.KEY_AUTO_QUARANTINE)
            val suspendedOem = prefs(app).getStringSet(KEY_OEM_SUSPENDED_PACKAGES, emptySet()).orEmpty()
            val releasable = suspendedOem.filterNot { pkg ->
                UsageLimitEngine.shouldKeepSuspended(app, pkg, ignoreOemStore = true)
            }
            if (releasable.isNotEmpty()) {
                suspendViaDpm(app, releasable.toTypedArray(), false)
                AppRepository.invalidateCache()
            }
            prefs(app).edit(commit = true) {
                putBoolean(KEY_SUSPEND_OEM_STORES, false)
                remove(KEY_OEM_SUSPENDED_PACKAGES)
            }
            onStateChanged?.invoke()
            return ToggleResult.Applied
        }

        return when (val q = DelayLockManager.queueUnlock(
            app,
            DelayLockManager.KEY_AUTO_QUARANTINE,
            "Allow OEM app stores"
        )) {
            is DelayLockManager.QueueResult.Queued -> ToggleResult.Queued(q.entry)
            is DelayLockManager.QueueResult.AlreadyPending -> ToggleResult.AlreadyPending(q.entry)
            is DelayLockManager.QueueResult.AlreadyUnlocked -> {
                DelayLockManager.consumeUnlock(app, DelayLockManager.KEY_AUTO_QUARANTINE)
                setSuspendOemStores(app, false)
            }
        }
    }

    @Synchronized
    fun resetForTest(context: Context) {
        prefs(context).edit(commit = true) { clear() }
        onStateChanged = null
    }

    private fun syncInternal(
        app: Context,
        releasedOut: MutableList<String>? = null
    ): List<QuarantineEntry> {
        val p = prefs(app)
        val nowElapsed = DelayLockManager.timeSource.elapsedRealtime().coerceAtLeast(0L)
        val nowBoot = DelayLockManager.timeSource.bootCount(app)
        val lastElapsed = p.getLong(KEY_LAST_ELAPSED_MS, -1L)
        val lastBoot = p.getInt(KEY_LAST_BOOT_COUNT, -1)

        val rebooted = lastElapsed >= 0L &&
            ((lastBoot != -1 && nowBoot != -1 && nowBoot != lastBoot) || nowElapsed < lastElapsed)
        val delta = when {
            lastElapsed < 0L -> 0L
            rebooted -> nowElapsed
            else -> (nowElapsed - lastElapsed).coerceAtLeast(0L)
        }

        val current = decodeEntries(p.getString(KEY_QUARANTINED_ENTRIES, null))
        if (current.isEmpty()) {
            p.edit(commit = true) {
                putLong(KEY_LAST_ELAPSED_MS, nowElapsed)
                putInt(KEY_LAST_BOOT_COUNT, nowBoot)
            }
            return emptyList()
        }

        val kept = mutableListOf<QuarantineEntry>()
        val expiredPackages = mutableListOf<String>()
        for (entry in current) {
            val nextAcc = entry.accumulatedMs + delta
            if (nextAcc >= entry.targetDurationMs) {
                expiredPackages.add(entry.packageName)
            } else {
                kept.add(entry.copy(accumulatedMs = nextAcc))
            }
        }

        val known = getKnownPackages(app).toMutableSet()
        if (expiredPackages.isNotEmpty()) {
            known.addAll(expiredPackages)
            expiredPackages.forEach { pkg ->
                DelayLockManager.cancel(app, DelayLockManager.quarantineKey(pkg))
            }
        }

        p.edit(commit = true) {
            putLong(KEY_LAST_ELAPSED_MS, nowElapsed)
            putInt(KEY_LAST_BOOT_COUNT, nowBoot)
            putString(KEY_QUARANTINED_ENTRIES, encodeEntries(kept))
            if (expiredPackages.isNotEmpty()) {
                putStringSet(KEY_KNOWN_PACKAGES, known)
            }
        }

        if (expiredPackages.isNotEmpty()) {
            val releasable = expiredPackages.filterNot { pkg ->
                UsageLimitEngine.shouldKeepSuspended(app, pkg, ignoreQuarantine = true)
            }
            if (releasable.isNotEmpty()) {
                suspendViaDpm(app, releasable.toTypedArray(), false)
                AppRepository.invalidateCache()
            }
            releasedOut?.addAll(expiredPackages)
        }

        return kept
    }

    private fun saveEntriesAndAnchor(app: Context, entries: List<QuarantineEntry>) {
        val nowElapsed = DelayLockManager.timeSource.elapsedRealtime().coerceAtLeast(0L)
        val nowBoot = DelayLockManager.timeSource.bootCount(app)
        prefs(app).edit(commit = true) {
            putLong(KEY_LAST_ELAPSED_MS, nowElapsed)
            putInt(KEY_LAST_BOOT_COUNT, nowBoot)
            putString(KEY_QUARANTINED_ENTRIES, encodeEntries(entries))
        }
    }

    private fun anchorClock(app: Context) {
        val nowElapsed = DelayLockManager.timeSource.elapsedRealtime().coerceAtLeast(0L)
        val nowBoot = DelayLockManager.timeSource.bootCount(app)
        prefs(app).edit(commit = true) {
            putLong(KEY_LAST_ELAPSED_MS, nowElapsed)
            putInt(KEY_LAST_BOOT_COUNT, nowBoot)
        }
    }

    private fun scheduleNextAlarm(app: Context, entries: List<QuarantineEntry>) {
        val minRemainingMs = entries.minOfOrNull { it.remainingMs }
        val pi = alarmPendingIntent(app)
        if (minRemainingMs == null) {
            ExactAlarmScheduler.cancel(app, pi)
            return
        }
        val nowWall = DelayLockManager.timeSource.wallClockMillis()
        ExactAlarmScheduler.schedule(
            context = app,
            requestCode = ALARM_REQUEST_CODE,
            triggerWallMs = nowWall + minRemainingMs.coerceAtLeast(500L),
            operation = pi,
            minTriggerWallMs = nowWall
        )
    }

    private fun alarmPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            Intent(context, AutoQuarantineReceiver::class.java)
                .setAction(AutoQuarantineReceiver.ACTION_QUARANTINE_TICK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun isSystemPackage(appInfo: ApplicationInfo): Boolean =
        (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
            (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0

    private fun suspendViaDpm(context: Context, packages: Array<String>, suspend: Boolean): Boolean {
        if (packages.isEmpty()) return false
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = ComponentName(context, DechainerDeviceAdminReceiver::class.java)
        if (!dpm.isDeviceOwnerApp(context.packageName) && !dpm.isAdminActive(admin)) return false
        return runCatching {
            dpm.setPackagesSuspended(admin, packages, suspend)
            true
        }.onFailure { e ->
            Timber.w(e, "Failed to update quarantine suspension=$suspend for ${packages.joinToString()}")
        }.getOrDefault(false)
    }

    private fun encodeEntries(entries: List<QuarantineEntry>): String {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(JSONObject().apply {
                put("pkg", entry.packageName)
                put("targetMs", entry.targetDurationMs)
                put("accMs", entry.accumulatedMs)
            })
        }
        return array.toString()
    }

    private fun decodeEntries(raw: String?): List<QuarantineEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val pkg = obj.optString("pkg", "").trim()
                if (pkg.isEmpty()) return@mapNotNull null
                QuarantineEntry(
                    packageName = pkg,
                    targetDurationMs = obj.optLong("targetMs", DelayLockManager.DEFAULT_GLOBAL_DELAY_MS).coerceAtLeast(1L),
                    accumulatedMs = obj.optLong("accMs", 0L).coerceAtLeast(0L)
                )
            }
        }.getOrDefault(emptyList())
    }
}
