package io.github.warleysr.dechainer.security

import android.content.Context

/**
 * Gate for sensitive loosening actions, backed by [DelayLockManager].
 */
interface LockGate {
    fun isUnlocked(context: Context, featureKey: String? = null): Boolean
    fun requestUnlock(
        context: Context,
        featureKey: String?,
        onCancel: (() -> Unit)? = null,
        onGranted: () -> Unit
    )
}

object DelayLockGate : LockGate {
    const val DEFAULT_KEY = "general_settings"

    override fun isUnlocked(context: Context, featureKey: String?): Boolean {
        val key = featureKey ?: return false
        return DelayLockManager.isUnlocked(context, key)
    }

    override fun requestUnlock(
        context: Context,
        featureKey: String?,
        onCancel: (() -> Unit)?,
        onGranted: () -> Unit
    ) {
        val key = featureKey ?: DEFAULT_KEY
        if (DelayLockManager.isUnlocked(context, key)) {
            onGranted()
            return
        }
        DelayLockManager.queueUnlock(context, key, label = key)
        onCancel?.invoke()
    }
}
