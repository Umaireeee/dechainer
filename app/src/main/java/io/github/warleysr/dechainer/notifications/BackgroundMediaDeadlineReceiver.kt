package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.data.UsageLimitEngine

/**
 * Wakes [DechainerAccessibilityService] / [UsageLimitEngine] via [android.app.AlarmManager] when
 * a background-media time limit or time window deadline expires while the screen is off / in Doze mode.
 */
class BackgroundMediaDeadlineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_DEADLINE) return
        if (DechainerAccessibilityService.isRunning) {
            DechainerAccessibilityService.onBackgroundMediaDeadline()
        } else {
            UsageLimitEngine.onDeadlineAlarm(context)
        }
    }

    companion object {
        const val ACTION_DEADLINE = "io.github.warleysr.dechainer.ACTION_BG_MEDIA_DEADLINE"
    }
}
