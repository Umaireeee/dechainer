package io.github.warleysr.dechainer.utils

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.activities.MainActivity
import timber.log.Timber

/**
 * Shared exact alarm helper backed by [AlarmManager.setAlarmClock], ensuring schedule,
 * time-limit, quarantine, and warning boundaries fire reliably even under Doze.
 */
object ExactAlarmScheduler {

    fun schedule(
        context: Context,
        requestCode: Int,
        triggerWallMs: Long,
        operation: PendingIntent,
        showScreen: String? = null,
        minTriggerWallMs: Long = System.currentTimeMillis() + 500L
    ) {
        val appContext = context.applicationContext
        val alarmManager = appContext.getSystemService(AlarmManager::class.java) ?: return
        val showIntent = PendingIntent.getActivity(
            appContext,
            requestCode + 1,
            Intent(appContext, MainActivity::class.java).apply {
                if (!showScreen.isNullOrBlank()) {
                    putExtra(MainActivity.EXTRA_OPEN_SCREEN, showScreen)
                }
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val effectiveWallMs = maxOf(triggerWallMs, minTriggerWallMs)
        runCatching {
            alarmManager.setAlarmClock(
                AlarmManager.AlarmClockInfo(effectiveWallMs, showIntent),
                operation
            )
        }.onFailure { e ->
            Timber.w(e, "Failed to schedule exact alarm (requestCode=$requestCode)")
        }
    }

    fun cancel(context: Context, operation: PendingIntent) {
        val alarmManager = context.applicationContext.getSystemService(AlarmManager::class.java) ?: return
        runCatching { alarmManager.cancel(operation) }
    }
}
