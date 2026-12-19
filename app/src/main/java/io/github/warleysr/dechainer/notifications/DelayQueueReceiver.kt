package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.data.LockPolicyEngine

/**
 * Exact `ELAPSED_REALTIME_WAKEUP` alarm receiver for the per-item delay queue. Monotonic time
 * advances only through [LockPolicyEngine.onAlarmFired], so wall-clock tampering cannot speed up
 * a queued unlock.
 */
class DelayQueueReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_DELAY_QUEUE_ALARM) {
            LockPolicyEngine.onAlarmFired(context)
        }
    }

    companion object {
        const val ACTION_DELAY_QUEUE_ALARM =
            "io.github.warleysr.dechainer.action.DELAY_QUEUE_ALARM"
    }
}
