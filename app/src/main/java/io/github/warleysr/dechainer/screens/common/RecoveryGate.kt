package io.github.warleysr.dechainer.screens.common

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.PermanentRestrictionsManager
import io.github.warleysr.dechainer.security.LockGate
import io.github.warleysr.dechainer.security.PassThroughLockGate
import io.github.warleysr.dechainer.security.SecurityManager
import kotlinx.coroutines.delay

/**
 * Gates a sensitive loosening action through [lockGate] (stubbed via [PassThroughLockGate] until
 * Milestone 2 wires `DelayLockManager`), while keeping tightening actions behind a 5s undo window.
 */
class RecoveryGate(
    private val context: Context,
    private val permanentKey: String? = null,
    private val lockGate: LockGate = PassThroughLockGate
) {
    var isPermanentBlockedDialogVisible by mutableStateOf(false)
        private set

    /** Whether a session is active — screens use this to enable/disable gated controls. */
    var isSessionActive by mutableStateOf(SecurityManager.isSessionActive())
        internal set

    fun updateSessionActive() {
        val active = SecurityManager.isSessionActive()
        if (isSessionActive != active) {
            isSessionActive = active
        }
    }

    fun showPermanentBlockedDialog() {
        isPermanentBlockedDialogVisible = true
    }

    fun dismissPermanentBlockedDialog() {
        isPermanentBlockedDialogVisible = false
    }

    private fun checkBlocked(key: String?, onCancel: (() -> Unit)?): Boolean {
        if (key != null && PermanentRestrictionsManager.isPermanent(context, key)) {
            onCancel?.invoke()
            isPermanentBlockedDialogVisible = true
            return true
        }
        return false
    }

    /** [onCancel] runs if the gate declines — for rolling back optimistic UI updates. */
    fun run(onCancel: (() -> Unit)? = null, action: () -> Unit) {
        runForFeature(permanentKey, onCancel, action)
    }

    fun runForFeature(featureKey: String?, onCancel: (() -> Unit)? = null, action: () -> Unit) {
        if (checkBlocked(featureKey, onCancel)) return
        if (SecurityManager.isSessionActive() || lockGate.isUnlocked(context)) {
            action()
        } else {
            lockGate.requestUnlock(context, featureKey, onCancel, action)
        }
    }

    /** Loosening routes through [lockGate]; anything stricter is applied after an undo window instead. */
    fun change(loosening: Boolean, onCancel: (() -> Unit)? = null, action: () -> Unit) {
        changeForFeature(permanentKey, loosening, onCancel, action)
    }

    fun changeForFeature(featureKey: String?, loosening: Boolean, onCancel: (() -> Unit)? = null, action: () -> Unit) {
        if (loosening && checkBlocked(featureKey, onCancel)) return
        if (loosening) runForFeature(featureKey, onCancel, action)
        else if (SecurityManager.isSessionActive() || lockGate.isUnlocked(context)) action()
        else PendingChange.schedule(
            messageForSeconds = { seconds ->
                context.resources.getQuantityString(R.plurals.restriction_pending, seconds, seconds)
            },
            undoLabel = context.getString(R.string.undo),
            onUndo = onCancel,
            action = action
        )
    }
}

@Composable
fun rememberRecoveryGate(
    permanentKey: String? = null,
    lockGate: LockGate = PassThroughLockGate
): RecoveryGate {
    val context = LocalContext.current
    val gate = remember(permanentKey, lockGate) { RecoveryGate(context, permanentKey, lockGate) }

    LaunchedEffect(gate, SecurityManager.sessionEndTime) {
        gate.updateSessionActive()
        while (gate.isSessionActive) {
            val remaining = SecurityManager.sessionEndTime - System.currentTimeMillis()
            if (remaining <= 0) {
                gate.updateSessionActive()
                break
            }
            delay(remaining.coerceAtMost(1000L))
            gate.updateSessionActive()
        }
    }

    return gate
}

@Composable
fun RecoveryGateDialog(gate: RecoveryGate) {
    if (gate.isPermanentBlockedDialogVisible) {
        AlertDialog(
            onDismissRequest = { gate.dismissPermanentBlockedDialog() },
            title = { Text(stringResource(R.string.permanent_restrictions)) },
            text = { Text(stringResource(R.string.permanent_banner_text)) },
            confirmButton = {
                TextButton(onClick = { gate.dismissPermanentBlockedDialog() }) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }
}
