package io.github.warleysr.dechainer.data

import android.content.Context
import android.telecom.TelecomManager

/**
 * Packages that must never be suspended, limited, watched or spammed by Dechainer. The current
 * default dialer is resolved dynamically from [TelecomManager] on every check.
 */
object ProtectedPackages {

    private val STATIC_PROTECTED = setOf(
        "android",
        "com.android.systemui",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.dialer",
        "com.google.android.dialer"
    )

    fun defaultDialerPackage(context: Context): String? = runCatching {
        context.applicationContext.getSystemService(TelecomManager::class.java)
            ?.defaultDialerPackage
    }.getOrNull()?.takeIf { it.isNotBlank() }

    fun all(context: Context): Set<String> = buildSet {
        add(context.applicationContext.packageName)
        addAll(STATIC_PROTECTED)
        defaultDialerPackage(context)?.let { add(it) }
    }

    fun isProtected(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return true
        return packageName in all(context)
    }

    fun filterAllowed(context: Context, packages: Collection<String>): Set<String> {
        val protected = all(context)
        return packages.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in protected }
            .toSet()
    }
}
