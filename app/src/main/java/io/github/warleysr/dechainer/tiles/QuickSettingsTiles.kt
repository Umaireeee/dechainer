package io.github.warleysr.dechainer.tiles

import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.DeviceOwnerRepository
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.utils.LocaleUtils
import java.util.Locale
import kotlin.math.ceil

/**
 * Quick Settings tile to trigger the configured Impulse Lock (panic button).
 * Requires a second tap within [CONFIRM_WINDOW_MS] to guard against accidental single taps
 * while pulling down or scrolling the notification shade.
 */
class ImpulseLockTileService : TileService() {

    private val confirmGuard = TileConfirmGuard { updateTile() }

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onStopListening() {
        super.onStopListening()
        confirmGuard.clear()
    }

    override fun onDestroy() {
        confirmGuard.clear()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        if (!SecurityManager.isRecoveryCodeSet(this) || !DeviceOwnerRepository.isDeviceOwner()) {
            confirmGuard.clear()
            updateTile()
            return
        }
        // Active impulse blocks cannot be cancelled early; just refresh the remaining time.
        if (SecurityManager.getImpulseBlockRemainingTime(this) > 0L) {
            confirmGuard.clear()
            updateTile()
            return
        }
        runUnlocked {
            if (confirmGuard.consumeOrArm()) {
                SecurityManager.startImpulseBlock(this)
            }
            updateTile()
        }
    }

    internal fun updateTile() {
        val tile = qsTile ?: return
        val ctx = localizedContext(this)
        tile.label = ctx.getString(R.string.impulse_lock)

        if (!SecurityManager.isRecoveryCodeSet(this) || !DeviceOwnerRepository.isDeviceOwner()) {
            tile.state = Tile.STATE_UNAVAILABLE
            tile.subtitle = null
            tile.updateTile()
            return
        }

        val remaining = SecurityManager.getImpulseBlockRemainingTime(this)
        if (remaining > 0L) {
            confirmGuard.clear()
            tile.state = Tile.STATE_ACTIVE
            tile.subtitle = formatRemainingMillis(ctx, remaining)
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.subtitle = if (confirmGuard.isArmed) {
                ctx.getString(R.string.tile_impulse_tap_again)
            } else {
                formatMinutes(ctx, SecurityManager.getImpulseDurationMinutes(this))
            }
        }
        tile.updateTile()
    }

    companion object {
        internal const val CONFIRM_WINDOW_MS = TILE_CONFIRM_WINDOW_MS

        fun requestUpdate(context: Context) {
            requestTileUpdate(context, ImpulseLockTileService::class.java)
        }
    }
}

private const val TILE_CONFIRM_WINDOW_MS = 5_000L

private class TileConfirmGuard(private val onExpired: () -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private var armedUntilElapsed: Long = 0L
    private val expireRunnable = Runnable {
        armedUntilElapsed = 0L
        onExpired()
    }

    val isArmed: Boolean
        get() = armedUntilElapsed > SystemClock.elapsedRealtime()

    fun consumeOrArm(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (armedUntilElapsed > now) {
            clear()
            return true
        }
        armedUntilElapsed = now + TILE_CONFIRM_WINDOW_MS
        handler.removeCallbacks(expireRunnable)
        handler.postDelayed(expireRunnable, TILE_CONFIRM_WINDOW_MS)
        return false
    }

    fun clear() {
        armedUntilElapsed = 0L
        handler.removeCallbacks(expireRunnable)
    }
}

private fun TileService.runUnlocked(action: () -> Unit) {
    if (isLocked) unlockAndRun(action) else action()
}

private fun requestTileUpdate(context: Context, serviceClass: Class<out TileService>) {
    runCatching {
        TileService.requestListeningState(
            context.applicationContext,
            ComponentName(context.applicationContext, serviceClass)
        )
    }
}

private fun localizedContext(context: Context): Context {
    val locale = Locale.forLanguageTag(LocaleUtils.getLocale(context))
    val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
    return context.createConfigurationContext(config)
}

private fun formatRemainingMillis(context: Context, millis: Long): String {
    val totalMinutes = ceil(millis / 60_000.0).toInt().coerceAtLeast(1)
    return formatMinutes(context, totalMinutes)
}

private fun formatMinutes(context: Context, totalMinutes: Int): String {
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return if (hours > 0) {
        context.getString(R.string.time_hours_minutes, hours, minutes)
    } else {
        context.getString(R.string.time_minutes, minutes)
    }
}
