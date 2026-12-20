package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.security.SecurityManager

/** Exact wakeup for an Impulse Lock so suspended apps are always released on time. */
class ImpulseBlockAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_IMPULSE_BLOCK_ALARM) return
        SecurityManager.onImpulseBlockAlarm(context)
    }

    companion object {
        const val ACTION_IMPULSE_BLOCK_ALARM =
            "io.github.warleysr.dechainer.action.IMPULSE_BLOCK_ALARM"
    }
}
