package io.github.warleysr.dechainer.models

import io.github.warleysr.dechainer.R

enum class SuspensionReason(val titleResId: Int) {
    UNSUPPORTED_BROWSER(R.string.suspension_reason_browser_unsupported),
    IMPULSE_LOCK(R.string.suspension_reason_impulse),
    FOCUS_MODE(R.string.suspension_reason_focus),
    ACCESSIBILITY_DISABLED(R.string.suspension_reason_accessibility_disabled),
    MANUAL(R.string.suspension_reason_manual),
    AUTO_QUARANTINE(R.string.suspension_reason_auto_quarantine),
    OEM_APP_STORE(R.string.suspension_reason_oem_app_store),
    NOTIFICATION_LISTENER_DISABLED(R.string.suspension_reason_notification_listener_disabled),
    TIME_LIMIT(R.string.suspension_reason_time_limit),
    OUTSIDE_TIME_WINDOW(R.string.suspension_reason_outside_time_window);

    val isInstallationBlock: Boolean
        get() = this == UNSUPPORTED_BROWSER
}

data class SuspensionLogEntry(
    val id: String = java.util.UUID.randomUUID().toString(),
    val packageName: String,
    val appName: String,
    val timestamp: Long = System.currentTimeMillis(),
    val reason: SuspensionReason,
    val details: String? = null
)
