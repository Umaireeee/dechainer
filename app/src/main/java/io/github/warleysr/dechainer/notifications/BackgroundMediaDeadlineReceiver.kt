package io.github.warleysr.dechainer.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.warleysr.dechainer.DechainerAccessibilityService
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.data.DeviceAdmin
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
            val dpm = runCatching { DeviceAdmin.policyManager }.getOrNull()
            if (dpm != null) {
                runCatching {
                    dpm.setPackagesSuspended(DeviceAdmin.component, packages.toTypedArray(), true)
                }.onSuccess {
                    AppRepository.invalidateCache()
                    packages.forEach { pkg ->
                        SuspensionLogRepository.log(
                            context,
                            pkg,
                            SuspensionReason.BACKGROUND_MEDIA,
                            "Background media limit reached"
                        )
                    }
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
