package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.data.ActivitySpamBreaker
import io.github.warleysr.dechainer.data.SuspensionCoordinator

class ActivitySpamAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ActivitySpamBreaker.ACTION_SPAM_ALARM) return
        val packageName = intent.getStringExtra(ActivitySpamBreaker.EXTRA_PACKAGE) ?: return
        ActivitySpamBreaker.onAlarm(context, packageName)
        SuspensionCoordinator.reconcileAll(context, includeSuspendedScan = false)
    }
}
