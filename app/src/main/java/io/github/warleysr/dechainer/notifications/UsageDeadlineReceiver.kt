package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.data.UsageLimitEngine

/**
 * Receives exact [android.app.AlarmManager.setAlarmClock] triggers from [UsageLimitEngine]
 * for time limits, time windows, background media deadlines, and stage usage warnings.
 */
class UsageDeadlineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ACTION_DEADLINE -> UsageLimitEngine.onDeadlineAlarm(context)
            ACTION_WARNING_TICK -> UsageLimitEngine.onWarningAlarm(context)
        }
    }

    companion object {
        const val ACTION_DEADLINE = "io.github.warleysr.dechainer.usage.DEADLINE"
        const val ACTION_WARNING_TICK = "io.github.warleysr.dechainer.usage.WARNING_TICK"
    }
}
