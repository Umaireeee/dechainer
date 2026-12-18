package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.security.DelayLockManager

/** Advances [DelayLockManager] state when an AlarmClock boundary fires and re-arms the next alarm. */
class DelayLockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_ALARM_TICK) {
            DelayLockManager.sync(context)
            DelayLockNotifier.sync(context)
            DelayLockManager.scheduleNextAlarm(context)
        }
    }

    companion object {
        const val ACTION_ALARM_TICK = "io.github.warleysr.dechainer.delay.ALARM_TICK"
    }
}
