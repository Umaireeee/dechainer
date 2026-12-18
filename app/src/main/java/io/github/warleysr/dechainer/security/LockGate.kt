package io.github.warleysr.dechainer.security

import android.content.Context

/**
 * Gate for sensitive loosening actions. Temporarily implemented as [PassThroughLockGate]
 * until Milestone 2 backs it with `DelayLockManager`.
 */
interface LockGate {
    fun isUnlocked(context: Context): Boolean
    fun requestUnlock(
        context: Context,
        featureKey: String?,
        onCancel: (() -> Unit)? = null,
        onGranted: () -> Unit
    )
}

object PassThroughLockGate : LockGate {
    override fun isUnlocked(context: Context): Boolean = false

    override fun requestUnlock(
        context: Context,
        featureKey: String?,
        onCancel: (() -> Unit)?,
        onGranted: () -> Unit
    ) {
        onGranted()
    }
}
