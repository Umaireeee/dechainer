package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.data.SuspensionCoordinator
import io.github.warleysr.dechainer.data.WatchdogManager

class WatchdogAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != WatchdogManager.ACTION_WATCHDOG_ALARM) return
        WatchdogManager.onAlarm(context, intent.getStringExtra(WatchdogManager.EXTRA_WATCHDOG))
        SuspensionCoordinator.reconcileAll(context, includeSuspendedScan = false)
    }
}
