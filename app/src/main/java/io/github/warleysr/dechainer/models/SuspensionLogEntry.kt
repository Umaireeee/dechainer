package io.github.warleysr.dechainer.models

import io.github.warleysr.dechainer.R

enum class SuspensionReason(val titleResId: Int) {
    UNSUPPORTED_BROWSER(R.string.suspension_reason_browser_unsupported),
    RATED_18_PLUS(R.string.suspension_reason_18_plus),
    VISUAL_BLOCKING(R.string.suspension_reason_visual_blocking),
    IMPULSE_LOCK(R.string.suspension_reason_impulse),
    ACCESSIBILITY_DISABLED(R.string.suspension_reason_accessibility_disabled),
    NOTIFICATION_ACCESS_REVOKED(R.string.suspension_reason_notification_access_revoked),
    BLOCKED_ACTIVITY_SPAM(R.string.suspension_reason_blocked_activity_spam),
    BACKGROUND_MEDIA(R.string.suspension_reason_background_media),
    TIME_LIMIT(R.string.suspension_reason_time_limit),
    TIME_WINDOW(R.string.suspension_reason_time_window),
    QUARANTINE(R.string.suspension_reason_quarantine),
    MANUAL(R.string.suspension_reason_manual);

    val isInstallationBlock: Boolean
        get() = this == UNSUPPORTED_BROWSER || this == RATED_18_PLUS
}

data class SuspensionLogEntry(
    val id: String = java.util.UUID.randomUUID().toString(),
    val packageName: String,
    val appName: String,
    val timestamp: Long = System.currentTimeMillis(),
    val reason: SuspensionReason,
    val details: String? = null
)
