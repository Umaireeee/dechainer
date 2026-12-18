package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.data.AutoQuarantineManager

/**
 * Fires on exact [android.app.AlarmManager.setAlarmClock] quarantine expiry boundaries
 * to release apps whose quarantine countdown has completed.
 */
class AutoQuarantineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == ACTION_QUARANTINE_TICK) {
            AutoQuarantineManager.sync(context)
        }
    }

    companion object {
        const val ACTION_QUARANTINE_TICK = "io.github.warleysr.dechainer.quarantine.TICK"
    }
}
