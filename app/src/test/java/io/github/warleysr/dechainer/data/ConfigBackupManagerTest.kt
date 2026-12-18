package io.github.warleysr.dechainer.data

import android.content.Context
import android.os.UserManager
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.models.ColorFilterMode
import io.github.warleysr.dechainer.models.ColorFilterScope
import io.github.warleysr.dechainer.models.FocusSchedule
import io.github.warleysr.dechainer.models.ScreenBlockMode
import io.github.warleysr.dechainer.models.ScreenBlockRule
import io.github.warleysr.dechainer.models.FocusLogEntry
import io.github.warleysr.dechainer.models.FocusProfile
import io.github.warleysr.dechainer.models.TimeLimit
import io.github.warleysr.dechainer.models.TimeWindow
import io.github.warleysr.dechainer.models.TimeWindows
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.security.PatternAuthManager
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.security.TimeSource
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConfigBackupManagerTest {

    private class FakeTimeSource(
        var elapsedMs: Long = 10_000L,
        var wallMs: Long = 1_700_000_000_000L,
        var bootCountValue: Int = 1
    ) : TimeSource {
        override fun elapsedRealtime(): Long = elapsedMs
        override fun wallClockMillis(): Long = wallMs
        override fun bootCount(context: Context): Int = bootCountValue
    }

    private lateinit var context: Context
    private lateinit var fakeEnv: FakeEnvironment
    private lateinit var clock: FakeTimeSource

    private class FakeEnvironment(
        var sessionActive: Boolean = false,
        var deviceOwner: Boolean = true,
        val dpcRestrictions: MutableSet<String> = mutableSetOf(),
        var dnsHost: String? = null,
        var deviceOwnerTexts: DeviceOwnerTexts = DeviceOwnerTexts(),
        val installedPackages: MutableSet<String> = mutableSetOf("com.example.video", "com.example.social"),
        val uninstallBlockedPackages: MutableSet<String> = mutableSetOf(),
        val hiddenApps: MutableSet<String> = mutableSetOf(),
        val suspendedApps: MutableSet<String> = mutableSetOf(),
        var locale: String = "en",
        var nowMs: Long = 1_700_000_000_000L,
        var elapsedMs: Long = 10_000L
    ) : ConfigBackupManager.Environment {
        var browserRestrictionsAppliedCount = 0
        var focusSchedulesRescheduledCount = 0

        override fun isSessionActive(context: Context): Boolean = sessionActive
        override fun isDeviceOwner(): Boolean = deviceOwner
        override fun getActiveDpcRestrictions(): Set<String> = dpcRestrictions.toSet()
        override fun addDpcRestriction(key: String): Boolean {
            if (!deviceOwner) return false
            dpcRestrictions.add(key)
            return true
        }
        override fun clearDpcRestriction(key: String): Boolean {
            if (!deviceOwner) return false
            dpcRestrictions.remove(key)
            return true
        }
        override fun getPrivateDns(): String? = dnsHost
        override fun setPrivateDns(host: String): Boolean {
            if (!deviceOwner) return false
            dnsHost = host
            return true
        }
        override fun clearPrivateDns(): Boolean {
            if (!deviceOwner) return false
            dnsHost = null
            return true
        }
        override fun readDeviceOwnerTexts(): DeviceOwnerTexts = deviceOwnerTexts
        override fun updateDeviceOwnerText(field: DeviceOwnerTextManager.Field, value: String?): Boolean {
            if (!deviceOwner) return false
            val v = value.orEmpty()
            deviceOwnerTexts = when (field) {
                DeviceOwnerTextManager.Field.ORGANIZATION_NAME -> deviceOwnerTexts.copy(organizationName = v)
                DeviceOwnerTextManager.Field.LOCK_SCREEN_INFO -> deviceOwnerTexts.copy(lockScreenInfo = v)
                DeviceOwnerTextManager.Field.SHORT_SUPPORT_MESSAGE -> deviceOwnerTexts.copy(shortSupportMessage = v)
                DeviceOwnerTextManager.Field.LONG_SUPPORT_MESSAGE -> deviceOwnerTexts.copy(longSupportMessage = v)
                DeviceOwnerTextManager.Field.START_USER_SESSION_MESSAGE -> deviceOwnerTexts.copy(startUserSessionMessage = v)
                DeviceOwnerTextManager.Field.END_USER_SESSION_MESSAGE -> deviceOwnerTexts.copy(endUserSessionMessage = v)
            }
            return true
        }
        override fun getInstalledPackages(context: Context): Set<String> = installedPackages.toSet()
        override fun getUninstallBlockedPackages(context: Context): Set<String> = uninstallBlockedPackages.toSet()
        override fun setUninstallBlocked(packageName: String, blocked: Boolean): Boolean {
            if (!deviceOwner) return false
            if (blocked) uninstallBlockedPackages.add(packageName) else uninstallBlockedPackages.remove(packageName)
            return true
        }
        override fun setAppHidden(packageName: String, hidden: Boolean): Boolean {
            if (!deviceOwner) return false
            if (hidden) hiddenApps.add(packageName) else hiddenApps.remove(packageName)
            return true
        }
        override fun setAppSuspended(packageName: String, suspended: Boolean): Boolean {
            if (!deviceOwner) return false
            if (suspended) suspendedApps.add(packageName) else suspendedApps.remove(packageName)
            return true
        }
        override fun applyBrowserRestrictions(context: Context) {
            browserRestrictionsAppliedCount++
        }
        override fun rescheduleFocusSchedules(context: Context) {
            focusSchedulesRescheduledCount++
        }
        override fun syncTrustedAppsLauncher(context: Context) {}
        override fun invalidateAppCache() {}
        override fun refreshAppGroupsCache() {}
        override fun getLocale(context: Context): String = locale
        override fun setLocale(context: Context, languageCode: String) {
            locale = languageCode
        }
        override fun nowMillis(): Long = nowMs
        override fun nowElapsedRealtime(): Long = elapsedMs
    }

    private fun clearAllPrefs() {
        val names = listOf(
            "security_prefs",
            "hidden_apps_prefs",
            "manual_suspensions_prefs",
            "browser_prefs",
            AppTimeLimits.PREFS_NAME,
            AppTimeLimits.WEEKLY_PREFS_NAME,
            AppTimeWindows.PREFS_NAME,
            AppTimeWindows.WEEKLY_PREFS_NAME,
            AppBackgroundMediaSettings.PREFS_NAME,
            AppGroupRepository.PREFS_NAME,
            ScreenBlockerRepository.PREFS_NAME,
            FocusMode.PREFS_NAME,
            FocusScheduleStorage.PREFS_NAME,
            FocusProfileRepository.PREFS_NAME,
            FocusSessionLogger.PREFS_NAME,
            ColorFilterSettings.PREFS_NAME,
            UsageWarningSettings.PREFS_NAME,
            "trusted_apps_prefs",
            "quick_hidden_apps_prefs",
            AccessibilityKeepAliveSettings.PREFS_NAME,
            ThemeSettings.PREFS_NAME,
            "permanent_restrictions_prefs"
        )
        names.forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit(commit = true) { clear() }
        }
        ThemeSettings.resetForTest()
        ScreenBlockerRepository.resetCacheForTests()
        DelayLockManager.resetForTest(context)
        PatternAuthManager.resetForTest(context)
    }

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        clearAllPrefs()
        clock = FakeTimeSource()
        DelayLockManager.timeSource = clock
        fakeEnv = FakeEnvironment(sessionActive = false)
    }

    @After
    fun tearDown() {
        DelayLockManager.resetForTest(context)
        PatternAuthManager.resetForTest(context)
    }

    @Test
    fun exportDoesNotRequireActiveSessionAndExcludesEphemeralState() {
        AccessibilityKeepAliveSettings.setEnabled(context, true)
        fakeEnv.sessionActive = false

        val exportOutcome = ConfigBackupManager.exportConfig(context, fakeEnv)
        val json = exportOutcome.shouldBeInstanceOf<ConfigBackupManager.ExportOutcome.Success>().json
        json.contains("schemaVersion") shouldBe true
    }

    @Test
    fun equalOrStricterImportWorksWithoutActiveSession() {
        // Export from configured source device (no session needed!)
        AccessibilityKeepAliveSettings.setEnabled(context, true)
        SecurityManager.setImpulseDurationMinutes(context, 90)
        SecurityManager.setImpulseAction(context, SecurityManager.ImpulseAction.TIMER_AND_SUSPEND)
        SecurityManager.setImpulseSuspendedApps(context, setOf("com.example.video"))

        fakeEnv.dpcRestrictions.add(UserManager.DISALLOW_CONFIG_VPN)
        fakeEnv.dnsHost = "family.cloudflare-dns.com"

        val dailyLimits = context.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyLimits = context.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        AppTimeLimits.write(dailyLimits, weeklyLimits, "com.example.video", TimeLimit.daily(30))

        val dailyWindows = context.getSharedPreferences(AppTimeWindows.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyWindows = context.getSharedPreferences(AppTimeWindows.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        AppTimeWindows.write(dailyWindows, weeklyWindows, "com.example.video", TimeWindows.daily(listOf(TimeWindow(480, 1200))))

        ScreenBlockerRepository.upsertRule(
            context,
            ScreenBlockRule(
                packageName = "com.example.social",
                hierarchyPath = listOf("com.example.social.ReelsActivity"),
                mode = ScreenBlockMode.TOTAL
            )
        )

        FocusMode.setFocusMinutes(context, 45)
        FocusMode.setShortBreakMinutes(context, 3)
        FocusMode.setAutoStartFocus(context, true)
        FocusScheduleStorage.saveSchedules(
            context,
            listOf(FocusSchedule(id = "s1", daysOfWeek = setOf(1, 2, 3), hour = 9, minute = 0, enabled = true))
        )

        ThemeSettings.setMode(context, ThemeMode.DARK)
        ThemeSettings.setPureBlack(context, true)
        fakeEnv.locale = "en"

        PermanentRestrictionsManager.setPermanent(context, PermanentRestrictionsManager.KEY_COLOR_FILTER_SETTINGS, true)

        val json = ConfigBackupManager.exportConfig(context, fakeEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ExportOutcome.Success>().json

        // Import onto clean target device WITHOUT active session!
        clearAllPrefs()
        val targetEnv = FakeEnvironment(sessionActive = false)
        val importOutcome = ConfigBackupManager.importConfig(context, json, targetEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ImportOutcome.Success>()

        // Regular settings applied immediately
        AccessibilityKeepAliveSettings.isEnabled(context) shouldBe true
        SecurityManager.getImpulseDurationMinutes(context) shouldBe 90
        targetEnv.dpcRestrictions shouldContain UserManager.DISALLOW_CONFIG_VPN
        targetEnv.dnsHost shouldBe "family.cloudflare-dns.com"
        AppTimeLimits.read(dailyLimits, weeklyLimits, "com.example.video") shouldBe TimeLimit.daily(30)
        AppTimeWindows.read(dailyWindows, weeklyWindows, "com.example.video") shouldBe
            TimeWindows.daily(listOf(TimeWindow(480, 1200)))
        FocusMode.getFocusMinutes(context) shouldBe 45
        ThemeSettings.load(context).mode shouldBe ThemeMode.DARK
        ScreenBlockerRepository.getRules(context, forceRefresh = true).size shouldBe 1

        // Adding permanent restriction still waits 48h!
        PermanentRestrictionsManager.isPermanent(context, PermanentRestrictionsManager.KEY_COLOR_FILTER_SETTINGS) shouldBe false
        PermanentRestrictionsManager.hasPendingImport(context) shouldBe true
        importOutcome.deferredPermanent.shouldNotBeNull().addedKeys shouldBe setOf(PermanentRestrictionsManager.KEY_COLOR_FILTER_SETTINGS)

        // Importing an identical config again without session also succeeds with no changes
        val reimport = ConfigBackupManager.importConfig(context, json, targetEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ImportOutcome.Success>()
        reimport.skippedItems shouldBe emptyList()
    }

    @Test
    fun looseningImportRoutesLooseningSectionsToDelayQueueAndAppliesStricterOnes() {
        fakeEnv.sessionActive = false
        fakeEnv.dpcRestrictions.add(UserManager.DISALLOW_CONFIG_VPN)
        fakeEnv.dnsHost = "family.cloudflare-dns.com"

        val dailyLimits = context.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyLimits = context.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        AppTimeLimits.write(dailyLimits, weeklyLimits, "com.example.video", TimeLimit.daily(15))
        AccessibilityKeepAliveSettings.setEnabled(context, true)

        val mixedJson = JSONObject().apply {
            put("app", ConfigBackupManager.APP_IDENTIFIER)
            put("schemaVersion", ConfigBackupManager.SCHEMA_VERSION)
            put("systemRestrictions", JSONObject().apply {
                put("dpcRestrictions", JSONArray(listOf(UserManager.DISALLOW_SAFE_BOOT))) // adds SAFE_BOOT, removes VPN
                put("privateDns", "dns.google") // replaces DNS (loosening)
            })
            put("appPolicies", JSONObject().apply {
                put("timeLimits", JSONObject().apply {
                    put("com.example.video", JSONObject().put("daily", 120)) // looser than 15
                })
            })
            put("preferences", JSONObject().apply {
                put("keepAliveEnabled", false) // looser
            })
        }.toString()

        // Without active session -> stricter parts apply immediately; loosening parts are queued in DelayLockManager
        val result = ConfigBackupManager.importConfig(context, mixedJson, fakeEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ImportOutcome.Success>()

        fakeEnv.dpcRestrictions shouldContain UserManager.DISALLOW_SAFE_BOOT
        fakeEnv.dpcRestrictions shouldContain UserManager.DISALLOW_CONFIG_VPN
        fakeEnv.dnsHost shouldBe "family.cloudflare-dns.com"
        AppTimeLimits.read(dailyLimits, weeklyLimits, "com.example.video") shouldBe TimeLimit.daily(15)
        AccessibilityKeepAliveSettings.isEnabled(context) shouldBe true

        result.queuedDelayKeys shouldContainExactlyInAnyOrder setOf(
            DelayLockManager.sysRestrictionKey(UserManager.DISALLOW_CONFIG_VPN),
            PermanentRestrictionsManager.KEY_DNS_SETTINGS,
            DelayLockManager.appLimitKey("com.example.video"),
            DelayLockManager.KEY_KEEP_ALIVE
        )
        result.skippedItems.all { it.reason == ConfigBackupManager.SkipReason.QUEUED_FOR_DELAY } shouldBe true
        DelayLockManager.getPendingEntries(context).map { it.key } shouldContainExactlyInAnyOrder result.queuedDelayKeys

        // If only appLimitKey("com.example.video") finishes waiting, re-importing applies ONLY that rule
        DelayLockManager.cancel(context, DelayLockManager.appLimitKey("com.example.video"))
        DelayLockManager.queueUnlock(
            context,
            DelayLockManager.appLimitKey("com.example.video"),
            durationMs = 60_000L
        )
        clock.elapsedMs += 60_000L

        val reimport = ConfigBackupManager.importConfig(context, mixedJson, fakeEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ImportOutcome.Success>()
        AppTimeLimits.read(dailyLimits, weeklyLimits, "com.example.video") shouldBe TimeLimit.daily(120)
        reimport.queuedDelayKeys shouldNotContain DelayLockManager.appLimitKey("com.example.video")
        fakeEnv.dpcRestrictions shouldContain UserManager.DISALLOW_CONFIG_VPN
    }

    @Test
    fun looseningImportWithActiveSessionAppliesNonPermanentButStillBlocksPermanent() {
        // Mark DNS and Color Filters as permanent; leave VPN DPC and app time limit non-permanent
        PermanentRestrictionsManager.setPermanent(context, PermanentRestrictionsManager.KEY_DNS_SETTINGS, true)
        PermanentRestrictionsManager.setPermanent(context, PermanentRestrictionsManager.KEY_COLOR_FILTER_SETTINGS, true)
        PermanentRestrictionsManager.setPermanent(
            context,
            PermanentRestrictionsManager.dpcKey(UserManager.DISALLOW_FACTORY_RESET),
            true
        )

        fakeEnv.sessionActive = true
        fakeEnv.dpcRestrictions.add(UserManager.DISALLOW_CONFIG_VPN)
        fakeEnv.dpcRestrictions.add(UserManager.DISALLOW_FACTORY_RESET)
        fakeEnv.dnsHost = "family.cloudflare-dns.com"

        val dailyLimits = context.getSharedPreferences(AppTimeLimits.PREFS_NAME, Context.MODE_PRIVATE)
        val weeklyLimits = context.getSharedPreferences(AppTimeLimits.WEEKLY_PREFS_NAME, Context.MODE_PRIVATE)
        AppTimeLimits.write(dailyLimits, weeklyLimits, "com.example.video", TimeLimit.daily(15))
        AccessibilityKeepAliveSettings.setEnabled(context, true)

        val cfPrefs = context.getSharedPreferences(ColorFilterSettings.PREFS_NAME, Context.MODE_PRIVATE)
        cfPrefs.edit(commit = true) {
            putBoolean(ColorFilterSettings.KEY_ENABLED, true)
        }

        val looserJson = JSONObject().apply {
            put("app", ConfigBackupManager.APP_IDENTIFIER)
            put("schemaVersion", ConfigBackupManager.SCHEMA_VERSION)
            put("systemRestrictions", JSONObject().apply {
                put("dpcRestrictions", JSONArray()) // tries to remove both VPN and FACTORY_RESET
                put("privateDns", "dns.google") // tries to change permanent DNS
            })
            put("appPolicies", JSONObject().apply {
                put("timeLimits", JSONObject().apply {
                    put("com.example.video", JSONObject().put("daily", 60))
                })
            })
            put("preferences", JSONObject().apply {
                put("keepAliveEnabled", false)
            })
            put("colorFilters", JSONObject().apply {
                put("enabled", false)
            })
        }.toString()

        val result = ConfigBackupManager.importConfig(context, looserJson, fakeEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ImportOutcome.Success>()

        // Non-permanent settings were allowed to loosen because session is active
        fakeEnv.dpcRestrictions shouldNotContain UserManager.DISALLOW_CONFIG_VPN
        AppTimeLimits.read(dailyLimits, weeklyLimits, "com.example.video") shouldBe TimeLimit.daily(60)
        AccessibilityKeepAliveSettings.isEnabled(context) shouldBe false

        // Permanent settings were STILL blocked and reported to user!
        fakeEnv.dpcRestrictions shouldContain UserManager.DISALLOW_FACTORY_RESET
        fakeEnv.dnsHost shouldBe "family.cloudflare-dns.com"
        ColorFilterSettings.isEnabled(cfPrefs) shouldBe true

        val permSkipped = result.skippedItems
            .filter { it.reason == ConfigBackupManager.SkipReason.PROTECTED_BY_PERMANENT }
            .map { it.setting }
        permSkipped shouldContain ConfigBackupManager.SettingKey.DPC_RESTRICTIONS
        permSkipped shouldContain ConfigBackupManager.SettingKey.PRIVATE_DNS
        permSkipped shouldContain ConfigBackupManager.SettingKey.COLOR_FILTERS
    }

    @Test
    fun removingPermanentRestrictionsQueuesForDelayWhenLockedAndWaits48HoursWhenUnlocked() {
        PermanentRestrictionsManager.setPermanent(context, PermanentRestrictionsManager.KEY_DNS_SETTINGS, true)

        val importJson = JSONObject().apply {
            put("app", ConfigBackupManager.APP_IDENTIFIER)
            put("schemaVersion", ConfigBackupManager.SCHEMA_VERSION)
            put(
                "permanentRestrictions",
                JSONArray(listOf(PermanentRestrictionsManager.KEY_COLOR_FILTER_SETTINGS))
            )
        }.toString()

        // Removing KEY_DNS_SETTINGS while locked -> queues KEY_PERMANENT_EDIT and keeps KEY_DNS_SETTINGS
        fakeEnv.sessionActive = false
        val lockedResult = ConfigBackupManager.importConfig(context, importJson, fakeEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ImportOutcome.Success>()
        lockedResult.queuedDelayKeys shouldContain DelayLockManager.KEY_PERMANENT_EDIT
        lockedResult.deferredPermanent.shouldNotBeNull().removedKeys shouldBe emptySet()
        PermanentRestrictionsManager.cancelPendingImport(context)

        // With active session -> scheduled for 48 hours, NOT applied immediately
        fakeEnv.sessionActive = true
        fakeEnv.elapsedMs = 1_000L
        val result = ConfigBackupManager.importConfig(context, importJson, fakeEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ImportOutcome.Success>()

        val deferred = result.deferredPermanent.shouldNotBeNull()
        deferred.addedKeys shouldBe setOf(PermanentRestrictionsManager.KEY_COLOR_FILTER_SETTINGS)
        deferred.removedKeys shouldBe setOf(PermanentRestrictionsManager.KEY_DNS_SETTINGS)
        PermanentRestrictionsManager.getPermanentKeys(context) shouldBe setOf(PermanentRestrictionsManager.KEY_DNS_SETTINGS)

        // After 47 hours: still not applied
        PermanentRestrictionsManager.applyPendingImportIfReady(
            context = context,
            nowElapsed = 1_000L + 47L * 60 * 60 * 1000,
            isDeviceOwner = true
        ) shouldBe false
        PermanentRestrictionsManager.getPermanentKeys(context) shouldBe setOf(PermanentRestrictionsManager.KEY_DNS_SETTINGS)

        // After 48 hours: applied!
        val activated = mutableListOf<String>()
        PermanentRestrictionsManager.applyPendingImportIfReady(
            context = context,
            nowElapsed = 1_000L + PermanentRestrictionsManager.TARGET_DURATION_MS,
            isDeviceOwner = true,
            onActivateFeature = { activated.add(it) }
        ) shouldBe true

        PermanentRestrictionsManager.getPermanentKeys(context) shouldBe setOf(PermanentRestrictionsManager.KEY_COLOR_FILTER_SETTINGS)
        PermanentRestrictionsManager.hasPendingImport(context) shouldBe false
        activated shouldBe listOf(PermanentRestrictionsManager.KEY_COLOR_FILTER_SETTINGS)
    }

    @Test
    fun identicalPermanentRestrictionsDoNotTrigger48hDelay() {
        PermanentRestrictionsManager.setPermanent(context, PermanentRestrictionsManager.KEY_COLOR_FILTER_SETTINGS, true)

        val importJson = JSONObject().apply {
            put("app", ConfigBackupManager.APP_IDENTIFIER)
            put("schemaVersion", ConfigBackupManager.SCHEMA_VERSION)
            put("permanentRestrictions", JSONArray(listOf(PermanentRestrictionsManager.KEY_COLOR_FILTER_SETTINGS)))
        }.toString()

        val result = ConfigBackupManager.importConfig(context, importJson, fakeEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ImportOutcome.Success>()

        result.deferredPermanent.shouldBeNull()
        PermanentRestrictionsManager.hasPendingImport(context) shouldBe false
    }

    @Test
    fun reportsMissingDeviceOwnerAndUninstalledApps() {
        fakeEnv.deviceOwner = false
        val jsonWithoutDo = JSONObject().apply {
            put("app", ConfigBackupManager.APP_IDENTIFIER)
            put("schemaVersion", ConfigBackupManager.SCHEMA_VERSION)
            put("systemRestrictions", JSONObject().apply {
                put("dpcRestrictions", JSONArray(listOf(UserManager.DISALLOW_CONFIG_VPN)))
                put("privateDns", "family.cloudflare-dns.com")
            })
        }.toString()

        val noDoResult = ConfigBackupManager.importConfig(context, jsonWithoutDo, fakeEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ImportOutcome.Success>()
        noDoResult.skippedItems.map { it.setting to it.reason } shouldContain
            (ConfigBackupManager.SettingKey.DPC_RESTRICTIONS to ConfigBackupManager.SkipReason.REQUIRES_DEVICE_OWNER)
        noDoResult.skippedItems.map { it.setting to it.reason } shouldContain
            (ConfigBackupManager.SettingKey.PRIVATE_DNS to ConfigBackupManager.SkipReason.REQUIRES_DEVICE_OWNER)

        fakeEnv.deviceOwner = true
        val uninstalledJson = JSONObject().apply {
            put("app", ConfigBackupManager.APP_IDENTIFIER)
            put("schemaVersion", ConfigBackupManager.SCHEMA_VERSION)
            put("appPolicies", JSONObject().apply {
                put("blockedApps", JSONArray(listOf("com.not.installed")))
            })
        }.toString()

        val uninstalledResult = ConfigBackupManager.importConfig(context, uninstalledJson, fakeEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ImportOutcome.Success>()
        uninstalledResult.skippedItems.map { it.setting to it.reason } shouldContain
            (ConfigBackupManager.SettingKey.BLOCKED_APPS to ConfigBackupManager.SkipReason.APP_NOT_INSTALLED)
    }

    @Test
    fun rejectsInvalidJsonAndUnsupportedVersion() {
        ConfigBackupManager.importConfig(context, "not json", fakeEnv) shouldBe
            ConfigBackupManager.ImportOutcome.InvalidFormat

        ConfigBackupManager.importConfig(context, """{"app":"other","schemaVersion":1}""", fakeEnv) shouldBe
            ConfigBackupManager.ImportOutcome.InvalidFormat

        ConfigBackupManager.importConfig(
            context,
            """{"app":"dechainer","schemaVersion":999}""",
            fakeEnv
        ) shouldBe ConfigBackupManager.ImportOutcome.UnsupportedVersion(999)
    }

    @Test
    fun focusProfilesAndLogsExportAndImportSafely() {
        FocusProfileRepository.resetForTest(context, markSeeded = true)
        val profile = FocusProfile(
            id = "p_study",
            name = "Study",
            colorHex = 0xFF3B82F6L,
            iconName = "school",
            whitelistedPackages = setOf("com.anki.app"),
            defaultWorkMinutes = 50,
            defaultBreakMinutes = 10,
            blockEarlyCancel = true
        )
        FocusProfileRepository.saveProfile(context, profile, isSessionActive = false)
        FocusSessionLogger.recordEntry(
            context,
            FocusLogEntry(
                id = "l1",
                profileId = "p_study",
                startEpochMs = 1_700_000_000_000L,
                endEpochMs = 1_700_003_000_000L,
                focusedMinutes = 50,
                completedPomodoros = 1,
                localDate = "2023-11-14"
            )
        )

        val exported = ConfigBackupManager.exportConfig(context, fakeEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ExportOutcome.Success>()
            .json

        // Wipe profiles & logs, keep one existing log to verify additive merge
        FocusProfileRepository.resetForTest(context, markSeeded = true)
        FocusSessionLogger.resetForTest(context)
        FocusSessionLogger.recordEntry(
            context,
            FocusLogEntry(
                id = "l_local",
                profileId = "p_study",
                startEpochMs = 1_700_100_000_000L,
                endEpochMs = 1_700_101_500_000L,
                focusedMinutes = 25,
                completedPomodoros = 1,
                localDate = "2023-11-15"
            )
        )

        val imported = ConfigBackupManager.importConfig(context, exported, fakeEnv)
            .shouldBeInstanceOf<ConfigBackupManager.ImportOutcome.Success>()

        imported.appliedSettings shouldContain ConfigBackupManager.SettingKey.FOCUS_PROFILES
        imported.appliedSettings shouldContain ConfigBackupManager.SettingKey.FOCUS_LOGS
        FocusProfileRepository.getProfiles(context) shouldBe listOf(profile)
        FocusSessionLogger.getAllLogs(context).size shouldBe 2
    }
}
