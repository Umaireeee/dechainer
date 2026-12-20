package io.github.warleysr.dechainer.screens.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/**
 * Single lightweight countdown ticker. Only runs while [hasActiveTimers] is true and stops
 * completely (zero wakeups) once every countdown/session on the screen is idle.
 */
@Composable
fun rememberCountdownTicker(hasActiveTimers: Boolean): Long {
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(hasActiveTimers) {
        if (!hasActiveTimers) return@LaunchedEffect
        while (true) {
            delay(1_000L)
            tick++
        }
    }
    return tick
}
