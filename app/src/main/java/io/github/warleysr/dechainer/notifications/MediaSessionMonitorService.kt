package io.github.warleysr.dechainer.notifications

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import io.github.warleysr.dechainer.security.NotificationListenerWatchdog
import io.github.warleysr.dechainer.utils.ShizukuRunner
import timber.log.Timber

/**
 * Minimal [NotificationListenerService] used solely to authorize
 * [android.media.session.MediaSessionManager.getActiveSessions] so Dechainer can detect
 * active local media playback in the background. It never reads or stores notifications.
 */
class MediaSessionMonitorService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        Timber.d("MediaSessionMonitorService connected")
        isConnected = true
        runCatching { NotificationListenerWatchdog.clearPenaltyIfNeeded(applicationContext) }
        onConnectionChanged?.invoke(true)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Timber.d("MediaSessionMonitorService disconnected")
        isConnected = false
        runCatching { NotificationListenerWatchdog.enforceIfUnexpectedlyDisabled(applicationContext) }
        onConnectionChanged?.invoke(false)
    }

    companion object {
        const val ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners"

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var onConnectionChanged: ((Boolean) -> Unit)? = null

        fun componentName(context: Context): ComponentName =
            ComponentName(context.applicationContext, MediaSessionMonitorService::class.java)

        private fun enabledListeners(context: Context): List<String> =
            Settings.Secure.getString(context.contentResolver, ENABLED_NOTIFICATION_LISTENERS)
                .orEmpty().split(':').filter { it.isNotBlank() }

        /** Whether this service is listed in `Settings.Secure.enabled_notification_listeners`. */
        fun isEnabledInSettings(context: Context): Boolean {
            val target = componentName(context)
            return enabledListeners(context).any { ComponentName.unflattenFromString(it) == target }
        }

        /**
         * Adds or removes this listener in `enabled_notification_listeners`, keeping all others.
         * Needs `WRITE_SECURE_SETTINGS`; returns false without it.
         */
        fun setEnabledInSettings(context: Context, enabled: Boolean): Boolean {
            val target = componentName(context)
            val others = enabledListeners(context).filter { ComponentName.unflattenFromString(it) != target }
            val listeners = if (enabled) others + target.flattenToString() else others
            return try {
                Settings.Secure.putString(
                    context.contentResolver,
                    ENABLED_NOTIFICATION_LISTENERS,
                    listeners.joinToString(":")
                )
                true
            } catch (e: SecurityException) {
                Timber.w(e, "WRITE_SECURE_SETTINGS missing; can't change notification listener")
                false
            }
        }

        fun isEnabled(context: Context): Boolean {
            val target = componentName(context)
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm != null) {
                val granted = runCatching { nm.isNotificationListenerAccessGranted(target) }.getOrNull()
                if (granted != null) return granted
            }
            if (isConnected) return true
            val flat = Settings.Secure.getString(
                context.contentResolver,
                ENABLED_NOTIFICATION_LISTENERS
            ) ?: return false
            return flat.split(':').any { ComponentName.unflattenFromString(it) == target }
        }

        /** Grants notification listener access via Shizuku if available. Blocking: call off the main thread. */
        fun grantViaShizuku(context: Context): Boolean {
            if (isEnabled(context)) return true
            val component = componentName(context).flattenToString()
            runCatching {
                ShizukuRunner.exec("cmd", "notification", "allow_listener", component)
            }.onFailure {
                Timber.w(it, "Failed to grant notification listener access via Shizuku")
            }
            return isEnabled(context)
        }

        fun openSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
