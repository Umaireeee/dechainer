package io.github.warleysr.dechainer.activities

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import io.github.warleysr.dechainer.R

/**
 * Lightweight zero-animation blocker shown for a moment when a blocked activity/window is
 * detected. It exists only to swallow taps while the accessibility service sends the user home.
 */
class BlockedActivityActivity : Activity() {

    companion object {
        const val EXTRA_BLOCKED_PACKAGE = "blockedPackage"
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        val label = TextView(this).apply {
            text = getString(R.string.activity_blocked_message)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            textSize = 20f
            setPadding(64, 64, 64, 64)
        }
        setContentView(label)
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        overridePendingTransition(0, 0)
    }
}
