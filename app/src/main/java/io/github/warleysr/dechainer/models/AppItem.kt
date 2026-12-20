package io.github.warleysr.dechainer.models

import android.graphics.drawable.Drawable

data class AppItem(
    val name: String,
    val packageName: String,
    val icon: Drawable,
    val isSystem: Boolean,
    val isUninstallBlocked: Boolean = false,
    val isUpdateBlocked: Boolean = false,
    val isHidden: Boolean = false,
    val timeLimit: TimeLimit = TimeLimit.NONE,
    val reopeningSeconds: Int = 0,
    val timeWindows: TimeWindows = TimeWindows.NONE,
    val isSuspended: Boolean = false,
    val trackBackgroundMedia: Boolean = false
)
