package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.data.SuspensionCoordinator
import io.github.warleysr.dechainer.data.SuspensionLogRepository
import io.github.warleysr.dechainer.models.SuspensionReason

/**
 * Exact [android.app.AlarmManager] cutoff for background media. Suspends the expired packages
 * immediately through Device Owner policy, even when the accessibility service process is gone.
 */
class BackgroundMediaDeadlineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_DEADLINE) return

        val packages = intent.getStringArrayExtra(EXTRA_PACKAGES)
            ?.filter { it.isNotBlank() }
            ?.distinct()
            .orEmpty()

        if (packages.isNotEmpty()) {
            val app = context.applicationContext
            DechainerAccessibilityService.flushLiveUsage(app)
            packages.forEach { pkg ->
                val before = SuspensionCoordinator.getHolds(app, pkg)
                val suspended = SuspensionCoordinator.addHold(
                    app,
                    pkg,
                    SuspensionCoordinator.HoldReason.BACKGROUND_MEDIA
                )
                if (suspended && SuspensionCoordinator.HoldReason.BACKGROUND_MEDIA !in before) {
                    SuspensionLogRepository.log(
                        app,
                        pkg,
                        SuspensionReason.BACKGROUND_MEDIA,
                        "Background media limit reached"
                    )
                }
            }
        }

        DechainerAccessibilityService.onBackgroundMediaDeadline()
    }

    companion object {
        const val ACTION_DEADLINE = "io.github.warleysr.dechainer.ACTION_BG_MEDIA_DEADLINE"
        const val EXTRA_PACKAGES = "packages"
    }
}
