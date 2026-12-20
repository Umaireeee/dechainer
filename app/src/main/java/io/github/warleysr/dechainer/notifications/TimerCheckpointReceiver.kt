package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.data.LockPolicyEngine
import io.github.warleysr.dechainer.data.SuspensionCoordinator

/**
 * Fine-grained wakeup that checkpoints all active monotonic timers while a lock timer is running.
 * It is only scheduled while at least one timer/queue item is active.
 */
class TimerCheckpointReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_TIMER_CHECKPOINT) return
        LockPolicyEngine.onCheckpointAlarm(context)
        SuspensionCoordinator.reconcileAll(context, includeSuspendedScan = false)
    }

    companion object {
        const val ACTION_TIMER_CHECKPOINT =
            "io.github.warleysr.dechainer.action.TIMER_CHECKPOINT"
    }
}
