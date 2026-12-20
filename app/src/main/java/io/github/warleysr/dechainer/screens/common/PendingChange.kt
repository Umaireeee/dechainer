package io.github.warleysr.dechainer.screens.common

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.warleysr.dechainer.models.TimeLimit
import io.github.warleysr.dechainer.models.TimeWindow
import io.github.warleysr.dechainer.models.TimeWindows
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.DayOfWeek

/** Snackbar feedback for queued loosening actions. */
object PendingChange {
    /** Hosted by the main Scaffold. */
    val snackbarHost = SnackbarHostState()

    private var queuedMessage by mutableStateOf<String?>(null)

    val currentMessage: String
        get() = queuedMessage.orEmpty()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Immediate feedback when a loosening action enters the Lock & Delay queue. */
    fun showQueued(message: String) {
        queuedMessage = message
        scope.launch {
            try {
                snackbarHost.showSnackbar(message, duration = SnackbarDuration.Short)
            } finally {
                if (queuedMessage == message) queuedMessage = null
            }
        }
    }
}

// 0 means "no limit".
private fun cap(minutes: Int) = if (minutes == 0) Int.MAX_VALUE else minutes

fun isLooserLimit(old: TimeLimit, new: TimeLimit) =
    DayOfWeek.entries.any { cap(new.minutesFor(it)) > cap(old.minutesFor(it)) }

/** Windows are the *allowed* periods and an empty list means always allowed: loosening is allowing a minute that wasn't. */
fun isLooserWindows(old: List<TimeWindow>, new: List<TimeWindow>): Boolean {
    fun allowed(windows: List<TimeWindow>, minute: Int) = windows.isEmpty() || windows.any { it.contains(minute) }
    return (0 until 1440).any { allowed(new, it) && !allowed(old, it) }
}

fun isLooserWindows(old: TimeWindows, new: TimeWindows): Boolean =
    DayOfWeek.entries.any { day ->
        isLooserWindows(old.windowsFor(day), new.windowsFor(day))
    }

fun isLooserRestrictions(current: android.os.Bundle, new: android.os.Bundle): Boolean {
    for (key in current.keySet()) {
        val oldVal = current.get(key)
        val newVal = if (new.containsKey(key)) new.get(key) else null
        when (oldVal) {
            is Boolean -> {
                if (oldVal && newVal != true) return true
            }
            is String -> {
                if (oldVal.isNotEmpty() && (newVal as? String).isNullOrEmpty()) return true
            }
            is Number -> {
                if (oldVal.toLong() != 0L && (newVal == null || (newVal as? Number)?.toLong() == 0L)) return true
            }
            is Array<*> -> {
                val newSet = (newVal as? Array<*>)?.toSet() ?: emptySet()
                if (!newSet.containsAll(oldVal.toSet())) return true
            }
            is android.os.Bundle -> {
                if (newVal !is android.os.Bundle || isLooserRestrictions(oldVal, newVal)) return true
            }
        }
    }
    return false
}

fun isLooserSet(old: Set<String>, new: Set<String>) = !new.containsAll(old)
