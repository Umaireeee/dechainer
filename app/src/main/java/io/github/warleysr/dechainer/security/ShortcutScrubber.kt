package io.github.warleysr.dechainer.security

import android.content.ComponentName
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.github.warleysr.dechainer.DechainerAccessibilityService
import timber.log.Timber

/**
 * Observes Android accessibility shortcut settings and immediately scrubs this app's
 * accessibility service component out of them via `WRITE_SECURE_SETTINGS` so hardware-key,
 * accessibility-button, Quick Settings, or lock-screen shortcuts cannot be used to disable it.
 */
object ShortcutScrubber {

    const val KEY_BUTTON_TARGETS = "accessibility_button_targets"
    const val KEY_SHORTCUT_TARGET_SERVICE = "accessibility_shortcut_target_service"
    const val KEY_QS_TARGETS = "accessibility_qs_targets"
    const val KEY_SHORTCUT_ON_LOCK_SCREEN = "accessibility_shortcut_on_lock_screen"

    val TARGET_LIST_KEYS = listOf(
        KEY_BUTTON_TARGETS,
        KEY_SHORTCUT_TARGET_SERVICE,
        KEY_QS_TARGETS
    )

    val ALL_KEYS = TARGET_LIST_KEYS + KEY_SHORTCUT_ON_LOCK_SCREEN

    internal fun selfComponent(context: Context): ComponentName =
        ComponentName(context.applicationContext, DechainerAccessibilityService::class.java)

    /**
     * Removes [target] (matching full, short, `${target.packageName}/...`, and unflattened forms)
     * from a colon-delimited Settings.Secure value. Returns the scrubbed string ONLY if at least
     * one entry matched, or `null` if [raw] did not contain [target].
     */
    internal fun removeComponent(raw: String?, target: ComponentName): String? {
        if (raw.isNullOrBlank()) return null
        val full = target.flattenToString()
        val short = target.flattenToShortString()
        val packagePrefix = "${target.packageName}/"
        val entries = raw.split(':').filter { it.isNotBlank() }
        var removed = false
        val kept = entries.filter { entry ->
            val trimmed = entry.trim()
            val matches = trimmed == full ||
                trimmed == short ||
                trimmed.startsWith(packagePrefix) ||
                ComponentName.unflattenFromString(trimmed) == target
            if (matches) {
                removed = true
                false
            } else {
                true
            }
        }
        return if (removed) kept.joinToString(":") else null
    }

    /**
     * Scrubs [DechainerAccessibilityService] from all 4 accessibility shortcut secure settings.
     * Returns `true` if any setting was modified.
     */
    @Synchronized
    fun scrubAll(context: Context): Boolean {
        val appContext = context.applicationContext
        if (!DechainerAccessibilityService.hasSecureSettingsPermission(appContext)) {
            return false
        }
        val resolver = appContext.contentResolver
        val self = selfComponent(appContext)
        var modified = false
        var scrubbedAnyTarget = false
        var remainingInShortcutTarget = false
        var anyOtherTargetPresent = false

        for (key in TARGET_LIST_KEYS) {
            val raw = runCatching { Settings.Secure.getString(resolver, key) }.getOrNull()
            val scrubbed = removeComponent(raw, self)
            val effectiveValue = if (scrubbed != null) {
                val wrote = runCatching {
                    Settings.Secure.putString(resolver, key, scrubbed)
                    true
                }.onFailure { e ->
                    if (e is SecurityException) {
                        Timber.w(e, "WRITE_SECURE_SETTINGS missing; cannot scrub $key")
                    }
                }.getOrDefault(false)
                if (wrote) {
                    modified = true
                    scrubbedAnyTarget = true
                    scrubbed
                } else {
                    raw.orEmpty()
                }
            } else {
                raw.orEmpty()
            }

            val hasNonEmptyEntries = effectiveValue.split(':').any { it.isNotBlank() }
            if (key == KEY_SHORTCUT_TARGET_SERVICE) {
                remainingInShortcutTarget = hasNonEmptyEntries
            }
            if (hasNonEmptyEntries) {
                anyOtherTargetPresent = true
            }
        }

        val lockScreenRaw = runCatching {
            Settings.Secure.getString(resolver, KEY_SHORTCUT_ON_LOCK_SCREEN)
        }.getOrNull()
        val lockScreenEnabledAsInt = runCatching {
            Settings.Secure.getInt(resolver, KEY_SHORTCUT_ON_LOCK_SCREEN, 0) == 1
        }.getOrDefault(false)
        val isLockScreenFlagEnabled = lockScreenRaw?.trim() == "1" || lockScreenEnabledAsInt

        val scrubbedLockScreen = removeComponent(lockScreenRaw, self)
        if (scrubbedLockScreen != null) {
            val wrote = runCatching {
                Settings.Secure.putString(resolver, KEY_SHORTCUT_ON_LOCK_SCREEN, scrubbedLockScreen)
                true
            }.onFailure { e ->
                if (e is SecurityException) {
                    Timber.w(e, "WRITE_SECURE_SETTINGS missing; cannot scrub $KEY_SHORTCUT_ON_LOCK_SCREEN")
                }
            }.getOrDefault(false)
            if (wrote) modified = true
        } else if (
            isLockScreenFlagEnabled &&
            ((scrubbedAnyTarget && !remainingInShortcutTarget) || !anyOtherTargetPresent)
        ) {
            val wrote = runCatching {
                Settings.Secure.putInt(resolver, KEY_SHORTCUT_ON_LOCK_SCREEN, 0)
                true
            }.onFailure { e ->
                if (e is SecurityException) {
                    Timber.w(e, "WRITE_SECURE_SETTINGS missing; cannot clear $KEY_SHORTCUT_ON_LOCK_SCREEN")
                }
            }.getOrDefault(false)
            if (wrote) modified = true
        }

        return modified
    }

    fun register(
        context: Context,
        handler: Handler = Handler(Looper.getMainLooper())
    ): ContentObserver {
        val appContext = context.applicationContext
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                scrubAll(appContext)
            }
        }
        val resolver = appContext.contentResolver
        ALL_KEYS.forEach { key ->
            runCatching {
                resolver.registerContentObserver(Settings.Secure.getUriFor(key), false, observer)
            }
        }
        scrubAll(appContext)
        return observer
    }

    fun unregister(context: Context, observer: ContentObserver) {
        runCatching {
            context.applicationContext.contentResolver.unregisterContentObserver(observer)
        }
    }
}
