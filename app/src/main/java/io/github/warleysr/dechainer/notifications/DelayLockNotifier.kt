package io.github.warleysr.dechainer.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.activities.MainActivity
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.utils.LocaleUtils
import timber.log.Timber
import java.util.Locale

/**
 * Posts a persistent countdown notification whenever a Nuclear Device Owner Removal timer
 * is pending or inside its 15-minute unlock window.
 */
object DelayLockNotifier {
    const val CHANNEL_ID = "nuclear_removal_countdown"
    const val NOTIFICATION_ID = 0x4E55434C

    private fun localized(context: Context): Context {
        val locale = Locale.forLanguageTag(LocaleUtils.getLocale(context))
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        return context.createConfigurationContext(config)
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val localizedContext = localized(context)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    localizedContext.getString(R.string.nuclear_removal_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
        }
    }

    fun sync(context: Context) {
        syncWithEntry(context, DelayLockManager.getNuclearRemovalEntry(context))
    }

    fun syncWithEntry(context: Context, entry: DelayLockManager.DelayEntry?) {
        if (entry == null) {
            cancel(context)
            return
        }

        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return

        ensureChannel(context)
        val localizedContext = localized(context)

        val contentIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_SCREEN, "delay_queue")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val (title, text) = if (entry.status == DelayLockManager.EntryStatus.UNLOCKED) {
            localizedContext.getString(R.string.nuclear_removal_notif_unlocked_title) to
                localizedContext.getString(
                    R.string.nuclear_removal_notif_unlocked_text,
                    DelayLockManager.formatCountdownShort(entry.windowRemainingMs)
                )
        } else {
            localizedContext.getString(R.string.nuclear_removal_notif_pending_title) to
                localizedContext.getString(
                    R.string.nuclear_removal_notif_pending_text,
                    DelayLockManager.formatDurationDhm(entry.countdownRemainingMs)
                )
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_time_warning)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(contentIntent)
            .build()

        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Timber.w(e, "Nuclear removal: could not post countdown notification")
        }
    }

    fun cancel(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }
}
