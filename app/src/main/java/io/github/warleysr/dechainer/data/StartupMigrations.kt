package io.github.warleysr.dechainer.data

import android.content.Context
import androidx.core.content.edit
import java.io.File

object StartupMigrations {
    private const val MIGRATION_PREFS = "startup_migrations"
    private const val KEY_PERMANENT_RESTRICTIONS_CLEARED = "permanent_restrictions_cleared_v1"
    private const val PERMANENT_PREFIX = "permanent_"

    fun run(context: Context) {
        val app = context.applicationContext
        val migrationPrefs = app.getSharedPreferences(MIGRATION_PREFS, Context.MODE_PRIVATE)
        if (migrationPrefs.getBoolean(KEY_PERMANENT_RESTRICTIONS_CLEARED, false)) return

        clearPermanentPreferences(app)
        migrationPrefs.edit(commit = true) {
            putBoolean(KEY_PERMANENT_RESTRICTIONS_CLEARED, true)
        }
    }

    private fun clearPermanentPreferences(context: Context) {
        val deviceContext = runCatching { context.createDeviceProtectedStorageContext() }.getOrNull()
        val directories = listOfNotNull(
            File(context.dataDir, "shared_prefs"),
            deviceContext?.let { File(it.dataDir, "shared_prefs") }
        ).distinct()

        directories.forEach { directory ->
            directory.listFiles()?.forEach { file ->
                if (!file.name.endsWith(".xml")) return@forEach
                val prefsName = file.name.removeSuffix(".xml")
                if (prefsName == MIGRATION_PREFS) return@forEach
                if (prefsName.startsWith(PERMANENT_PREFIX)) {
                    clearPrefs(context, prefsName)
                    deviceContext?.let { clearPrefs(it, prefsName) }
                } else {
                    removePermanentKeys(context, prefsName)
                    deviceContext?.let { removePermanentKeys(it, prefsName) }
                }
            }
        }
    }

    private fun clearPrefs(context: Context, name: String) {
        runCatching {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit(commit = true) { clear() }
        }
    }

    private fun removePermanentKeys(context: Context, name: String) {
        runCatching {
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val keys = prefs.all.keys.filter { it.startsWith(PERMANENT_PREFIX) }
            if (keys.isNotEmpty()) {
                prefs.edit(commit = true) { keys.forEach { remove(it) } }
            }
        }
    }
}
