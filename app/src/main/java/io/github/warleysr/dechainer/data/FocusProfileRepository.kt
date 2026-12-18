package io.github.warleysr.dechainer.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Settings
import android.telecom.TelecomManager
import androidx.core.content.edit
import io.github.warleysr.dechainer.models.FocusProfile
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Persists reusable [FocusProfile] definitions and enforces active-session loosening guards
 * and system safety exclusions so critical OS packages are never suspended.
 */
object FocusProfileRepository {
    const val PREFS_NAME = "focus_profiles_prefs"
    private const val KEY_PROFILES_JSON = "profiles_json"
    private const val KEY_SEEDED = "starter_templates_seeded"

    const val WORK_MIN_MINUTES = 1
    const val WORK_MAX_MINUTES = 180
    const val BREAK_MIN_MINUTES = 0
    const val BREAK_MAX_MINUTES = 60

    val CRITICAL_SYSTEM_PACKAGES: Set<String> = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.incallui",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.samsung.android.incallui",
        "com.android.emergency",
        "com.google.android.cellbroadcastreceiver",
        "com.android.cellbroadcastreceiver",
        "com.android.providers.telephony",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.keychain",
        "com.android.inputmethod.latin",
        "com.google.android.inputmethod.latin",
        "com.samsung.android.honeyboard",
        "com.android.nfc",
        "com.android.bluetooth"
    )

    val DEFAULT_PROFILES: List<FocusProfile> = listOf(
        FocusProfile(
            id = "starter_study",
            name = "Study",
            colorHex = 0xFF3B82F6L,
            iconName = "school",
            defaultWorkMinutes = 50,
            defaultBreakMinutes = 10
        ),
        FocusProfile(
            id = "starter_deep_work",
            name = "Deep Work",
            colorHex = 0xFF8B5CF6L,
            iconName = "bolt",
            defaultWorkMinutes = 25,
            defaultBreakMinutes = 5
        ),
        FocusProfile(
            id = "starter_reading",
            name = "Reading",
            colorHex = 0xFF10B981L,
            iconName = "menu_book",
            defaultWorkMinutes = 30,
            defaultBreakMinutes = 5
        )
    )

    sealed interface MutationResult {
        data object Success : MutationResult
        data class Blocked(val reason: String) : MutationResult
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun getProfiles(context: Context): List<FocusProfile> {
        val p = prefs(context)
        if (!p.getBoolean(KEY_SEEDED, false) && !p.contains(KEY_PROFILES_JSON)) {
            p.edit(commit = true) {
                putBoolean(KEY_SEEDED, true)
                putString(KEY_PROFILES_JSON, encode(DEFAULT_PROFILES))
            }
            return DEFAULT_PROFILES
        }
        return decode(p.getString(KEY_PROFILES_JSON, null).orEmpty())
    }

    @Synchronized
    fun getProfile(context: Context, id: String): FocusProfile? =
        getProfiles(context).firstOrNull { it.id == id }

    fun isLoosening(existing: FocusProfile, updated: FocusProfile): Boolean {
        if (updated.whitelistedPackages.any { it !in existing.whitelistedPackages }) return true
        if (updated.breakWhitelistedPackages.any { it !in existing.breakWhitelistedPackages }) return true
        if (updated.defaultWorkMinutes < existing.defaultWorkMinutes) return true
        if (updated.defaultBreakMinutes > existing.defaultBreakMinutes) return true
        if (existing.blockEarlyCancel && !updated.blockEarlyCancel) return true
        return false
    }

    @Synchronized
    fun saveProfile(
        context: Context,
        profile: FocusProfile,
        isSessionActive: Boolean = FocusMode.isProfileSessionActive(context),
        activeProfileId: String? = FocusMode.getActiveProfileId(context)
    ): MutationResult {
        val normalized = normalize(profile)
        val current = getProfiles(context).toMutableList()
        val idx = current.indexOfFirst { it.id == normalized.id }
        if (idx >= 0) {
            if (isSessionActive && isLoosening(current[idx], normalized)) {
                return MutationResult.Blocked("Cannot loosen profile settings while a focus session is active")
            }
            current[idx] = normalized
        } else {
            current.add(normalized)
        }
        prefs(context).edit(commit = true) {
            putBoolean(KEY_SEEDED, true)
            putString(KEY_PROFILES_JSON, encode(current))
        }
        if (isSessionActive && activeProfileId == normalized.id) {
            FocusMode.onActiveProfileTightened(context, normalized)
        }
        return MutationResult.Success
    }

    @Synchronized
    fun deleteProfile(
        context: Context,
        id: String,
        isSessionActive: Boolean = FocusMode.isProfileSessionActive(context)
    ): MutationResult {
        if (isSessionActive) {
            return MutationResult.Blocked("Cannot delete a profile while a focus session is active")
        }
        val next = getProfiles(context).filterNot { it.id == id }
        prefs(context).edit(commit = true) {
            putBoolean(KEY_SEEDED, true)
            putString(KEY_PROFILES_JSON, encode(next))
        }
        return MutationResult.Success
    }

    @Synchronized
    fun saveAllForImport(context: Context, profiles: List<FocusProfile>) {
        val normalized = profiles.map(::normalize)
        prefs(context).edit(commit = true) {
            putBoolean(KEY_SEEDED, true)
            putString(KEY_PROFILES_JSON, encode(normalized))
        }
    }

    fun getProtectedSystemPackages(context: Context): Set<String> {
        val app = context.applicationContext
        val protected = HashSet<String>(CRITICAL_SYSTEM_PACKAGES)
        protected.add(app.packageName)

        runCatching {
            val pm = app.packageManager
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
                ?.takeIf { it.isNotBlank() && it != "android" }
                ?.let { protected.add(it) }
            pm.queryIntentActivities(homeIntent, 0).forEach { info ->
                info.activityInfo?.packageName
                    ?.takeIf { it.isNotBlank() && it != "android" }
                    ?.let { protected.add(it) }
            }
        }

        runCatching {
            app.getSystemService(TelecomManager::class.java)
                ?.defaultDialerPackage
                ?.takeIf { it.isNotBlank() }
                ?.let { protected.add(it) }
        }

        runCatching {
            Settings.Secure.getString(app.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                ?.substringBefore('/')
                ?.takeIf { it.isNotBlank() }
                ?.let { protected.add(it) }
        }

        return protected
    }

    fun computePackagesToSuspend(context: Context, allowedPackages: Set<String>): Set<String> {
        val protectedPkgs = getProtectedSystemPackages(context)
        val installed = runCatching {
            context.applicationContext.packageManager.getInstalledApplications(0)
        }.getOrDefault(emptyList())

        return installed.asSequence()
            .filter { info ->
                val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                    (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                !isSystem &&
                    info.packageName !in allowedPackages &&
                    info.packageName !in protectedPkgs
            }
            .map { it.packageName }
            .toSet()
    }

    fun encode(profiles: List<FocusProfile>): String {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(JSONObject().apply {
                put("id", profile.id)
                put("name", profile.name)
                put("colorHex", profile.colorHex)
                put("iconName", profile.iconName)
                put("whitelistedPackages", JSONArray(profile.whitelistedPackages.sorted()))
                put("defaultWorkMinutes", profile.defaultWorkMinutes)
                put("defaultBreakMinutes", profile.defaultBreakMinutes)
                put("breakWhitelistedPackages", JSONArray(profile.breakWhitelistedPackages.sorted()))
                put("blockEarlyCancel", profile.blockEarlyCancel)
            })
        }
        return array.toString()
    }

    fun decode(raw: String): List<FocusProfile> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val id = obj.optString("id", "").trim()
                val name = obj.optString("name", "").trim()
                if (id.isEmpty() || name.isEmpty()) return@mapNotNull null
                FocusProfile(
                    id = id,
                    name = name,
                    colorHex = obj.optLong("colorHex", 0xFF3B82F6L),
                    iconName = obj.optString("iconName", "timer").ifBlank { "timer" },
                    whitelistedPackages = readStringSet(obj.optJSONArray("whitelistedPackages")),
                    defaultWorkMinutes = obj.optInt("defaultWorkMinutes", 25)
                        .coerceIn(WORK_MIN_MINUTES, WORK_MAX_MINUTES),
                    defaultBreakMinutes = obj.optInt("defaultBreakMinutes", 5)
                        .coerceIn(BREAK_MIN_MINUTES, BREAK_MAX_MINUTES),
                    breakWhitelistedPackages = readStringSet(obj.optJSONArray("breakWhitelistedPackages")),
                    blockEarlyCancel = obj.optBoolean("blockEarlyCancel", true)
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun resetForTest(context: Context, markSeeded: Boolean = false) {
        prefs(context).edit(commit = true) {
            clear()
            if (markSeeded) {
                putBoolean(KEY_SEEDED, true)
            }
        }
    }

    private fun normalize(profile: FocusProfile): FocusProfile = profile.copy(
        id = profile.id.trim().ifEmpty { UUID.randomUUID().toString() },
        name = profile.name.trim().ifEmpty { "Focus" },
        iconName = profile.iconName.trim().ifEmpty { "timer" },
        whitelistedPackages = profile.whitelistedPackages.filterTo(mutableSetOf()) { it.isNotBlank() },
        defaultWorkMinutes = profile.defaultWorkMinutes.coerceIn(WORK_MIN_MINUTES, WORK_MAX_MINUTES),
        defaultBreakMinutes = profile.defaultBreakMinutes.coerceIn(BREAK_MIN_MINUTES, BREAK_MAX_MINUTES),
        breakWhitelistedPackages = profile.breakWhitelistedPackages.filterTo(mutableSetOf()) { it.isNotBlank() }
    )

    private fun readStringSet(array: JSONArray?): Set<String> {
        if (array == null) return emptySet()
        return (0 until array.length())
            .mapNotNull { idx -> array.optString(idx, "").trim().takeIf { it.isNotEmpty() } }
            .toSet()
    }
}
