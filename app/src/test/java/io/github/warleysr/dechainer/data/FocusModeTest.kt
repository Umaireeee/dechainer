package io.github.warleysr.dechainer.data

import android.app.AlarmManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.DechainerDeviceAdminReceiver
import io.github.warleysr.dechainer.models.FocusProfile
import io.github.warleysr.dechainer.notifications.FocusSystemReceiver
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.security.SecurityManager
import io.github.warleysr.dechainer.security.TimeSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class FocusModeTest {

    private class FakeTimeSource(
        var elapsedMs: Long = 10_000L,
        var wallMs: Long = 1_766_048_400_000L, // fixed UTC timestamp
        var bootCountValue: Int = 1
    ) : TimeSource {
        override fun elapsedRealtime(): Long = elapsedMs
        override fun wallClockMillis(): Long = wallMs
        override fun bootCount(context: Context): Int = bootCountValue

        fun advance(ms: Long) {
            elapsedMs += ms
            wallMs += ms
        }
    }

    private lateinit var context: Context
    private lateinit var dpm: DevicePolicyManager
    private lateinit var admin: ComponentName
    private lateinit var clock: FakeTimeSource

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        dpm = context.getSystemService(DevicePolicyManager::class.java)
        admin = ComponentName(context, DechainerDeviceAdminReceiver::class.java)

        FocusMode.resetForTest(context)
        FocusProfileRepository.resetForTest(context, markSeeded = true)
        FocusSessionLogger.resetForTest(context)
        DelayLockManager.resetForTest(context)
        AutoQuarantineManager.resetForTest(context)
        context.getSharedPreferences("manual_suspensions_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE).edit().clear().commit()

        clock = FakeTimeSource()
        DelayLockManager.timeSource = clock

        shadowOf(dpm).setDeviceOwner(admin)
        shadowOf(dpm).setActiveAdmin(admin)

        FocusMode.setApps(context, emptySet())
        FocusMode.setGroupIds(context, emptySet())
    }

    @After
    fun tearDown() {
        FocusMode.resetForTest(context)
        FocusProfileRepository.resetForTest(context)
        FocusSessionLogger.resetForTest(context)
        DelayLockManager.resetForTest(context)
        AutoQuarantineManager.resetForTest(context)
        context.getSharedPreferences("manual_suspensions_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun installPkg(pkg: String, isSystem: Boolean = false, isHome: Boolean = false) {
        val shadowPm = shadowOf(context.packageManager)
        shadowPm.installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                flags = if (isSystem) ApplicationInfo.FLAG_SYSTEM else 0
            }
        })
        if (isHome) {
            val resolveInfo = ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = pkg
                    name = "$pkg.HomeActivity"
                }
            }
            shadowPm.addResolveInfoForIntent(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                resolveInfo
            )
        }
    }

    @Test
    fun `getAllTargetApps returns union of individual apps and groups`() {
        val group1 = AppGroupRepository.createGroup("Social")
        AppGroupRepository.setGroupPackages(group1.id, setOf("com.instagram.android", "com.twitter.android"))

        val group2 = AppGroupRepository.createGroup("Games")
        AppGroupRepository.setGroupPackages(group2.id, setOf("com.supercell.clashroyale"))

        FocusMode.setApps(context, setOf("com.reddit.frontpage", "com.instagram.android"))
        FocusMode.setGroupIds(context, setOf(group1.id))

        val targets = FocusMode.getAllTargetApps(context)

        assertEquals(3, targets.size)
        assertTrue(targets.contains("com.instagram.android"))
        assertTrue(targets.contains("com.twitter.android"))
        assertTrue(targets.contains("com.reddit.frontpage"))

        FocusMode.setGroupIds(context, setOf(group1.id, group2.id))
        val targetsWithGroup2 = FocusMode.getAllTargetApps(context)
        assertEquals(4, targetsWithGroup2.size)
        assertTrue(targetsWithGroup2.contains("com.supercell.clashroyale"))

        FocusMode.setGroupIds(context, setOf(group2.id))
        val targetsWithoutGroup1 = FocusMode.getAllTargetApps(context)
        assertEquals(3, targetsWithoutGroup1.size)
        assertTrue(targetsWithoutGroup1.contains("com.instagram.android"))
        assertTrue(targetsWithoutGroup1.contains("com.reddit.frontpage"))
        assertTrue(targetsWithoutGroup1.contains("com.supercell.clashroyale"))
    }

    @Test
    fun `starting profile session suspends non-whitelisted apps and preserves other suspension reasons on end`() {
        installPkg("com.android.settings", isSystem = true)
        installPkg("com.launcher.home", isSystem = false, isHome = true)
        installPkg("com.allowed.study")
        installPkg("com.focus.only")
        installPkg("com.manual.suspended")
        installPkg("com.impulse.app")

        // Pre-existing suspensions from other modules
        AppRepository.setAppSuspended("com.manual.suspended", true)
        AutoQuarantineManager.setEnabled(context, true)
        installPkg("com.quarantined.new")
        AutoQuarantineManager.onPackageAdded(context, "com.quarantined.new", isReplacing = false)
        SecurityManager.setImpulseAction(context, SecurityManager.ImpulseAction.TIMER_AND_SUSPEND)
        SecurityManager.setImpulseSuspendedApps(context, setOf("com.impulse.app"))
        SecurityManager.startImpulseBlock(context)
        SecurityManager.setActiveImpulseSuspension(context, setOf("com.impulse.app"))
        dpm.setPackagesSuspended(admin, arrayOf("com.impulse.app"), true)

        val profile = FocusProfile(
            id = "study",
            name = "Study",
            colorHex = 0xFF3B82F6L,
            iconName = "school",
            whitelistedPackages = setOf("com.allowed.study"),
            defaultWorkMinutes = 25,
            defaultBreakMinutes = 5,
            blockEarlyCancel = true
        )

        val started = FocusMode.startProfileSession(context, profile, durationMillis = 25 * 60_000L)
        assertTrue(started)
        assertTrue(FocusMode.isProfileSessionActive(context))
        assertTrue(dpm.isPackageSuspended(admin, "com.focus.only"))
        assertFalse(dpm.isPackageSuspended(admin, "com.allowed.study"))
        assertFalse(dpm.isPackageSuspended(admin, "com.android.settings"))
        assertFalse(dpm.isPackageSuspended(admin, "com.launcher.home"))

        // Exact alarm scheduled via AlarmManager.setAlarmClock
        val am = context.getSystemService(AlarmManager::class.java)
        assertNotNull(am.nextAlarmClock)

        // Advance to end of session and sync
        clock.advance(25 * 60_000L)
        FocusMode.sync(context)

        assertFalse(FocusMode.isProfileSessionActive(context))
        assertNull(FocusMode.getStatus(context))
        // Focus-only app is released, other reasons stay suspended
        assertFalse(dpm.isPackageSuspended(admin, "com.focus.only"))
        assertTrue(dpm.isPackageSuspended(admin, "com.manual.suspended"))
        assertTrue(dpm.isPackageSuspended(admin, "com.quarantined.new"))
        assertTrue(dpm.isPackageSuspended(admin, "com.impulse.app"))
    }

    @Test
    fun `break phase respects breakWhitelistedPackages and logs only completed or final partial work blocks`() {
        installPkg("com.allowed.work")
        installPkg("com.allowed.break")
        installPkg("com.blocked.always")

        val profile = FocusProfile(
            id = "deep",
            name = "Deep Work",
            colorHex = 0xFF8B5CF6L,
            iconName = "bolt",
            whitelistedPackages = setOf("com.allowed.work"),
            defaultWorkMinutes = 25,
            defaultBreakMinutes = 5,
            breakWhitelistedPackages = setOf("com.allowed.break"),
            blockEarlyCancel = true
        )

        // 40-minute session: 25m work + 5m break + 10m final partial work
        assertTrue(FocusMode.startProfileSession(context, profile, durationMillis = 40 * 60_000L))
        assertTrue(dpm.isPackageSuspended(admin, "com.allowed.break"))
        assertTrue(dpm.isPackageSuspended(admin, "com.blocked.always"))

        // Finish first 25m work block -> transitions to 5m SHORT_BREAK
        clock.advance(25 * 60_000L)
        FocusMode.sync(context)

        val breakStatus = FocusMode.getStatus(context)!!
        assertEquals(FocusMode.Phase.SHORT_BREAK, breakStatus.phase)
        assertEquals(1, breakStatus.completedFocus)
        assertFalse(dpm.isPackageSuspended(admin, "com.allowed.work"))
        assertFalse(dpm.isPackageSuspended(admin, "com.allowed.break"))
        assertTrue(dpm.isPackageSuspended(admin, "com.blocked.always"))

        // Repeated sync during break does not double-log
        FocusMode.sync(context)
        assertEquals(1, FocusSessionLogger.getLogsForProfile(context, "deep").size)

        // Finish 5m break -> transitions to final 10m work block
        clock.advance(5 * 60_000L)
        FocusMode.sync(context)
        val secondWork = FocusMode.getStatus(context)!!
        assertEquals(FocusMode.Phase.FOCUS, secondWork.phase)
        assertEquals(10 * 60_000L, secondWork.phaseDurationMillis)
        assertTrue(dpm.isPackageSuspended(admin, "com.allowed.break"))
        // Break was NOT logged
        assertEquals(1, FocusSessionLogger.getLogsForProfile(context, "deep").size)

        // Finish final 10m partial work block -> ends session and logs 10m with 0 pomodoros
        clock.advance(10 * 60_000L)
        FocusMode.sync(context)

        assertNull(FocusMode.getStatus(context))
        val logs = FocusSessionLogger.getLogsForProfile(context, "deep")
        assertEquals(2, logs.size)
        assertEquals(35, logs.sumOf { it.focusedMinutes }) // 25 + 10; 5m break excluded
        assertEquals(1, logs.sumOf { it.completedPomodoros })
    }

    @Test
    fun `reboot persistence resumes active session re-suspends apps and expires if past end time`() {
        installPkg("com.allowed.app")
        installPkg("com.distraction.app")

        val profile = FocusProfile(
            id = "reading",
            name = "Reading",
            colorHex = 0xFF10B981L,
            iconName = "menu_book",
            whitelistedPackages = setOf("com.allowed.app"),
            defaultWorkMinutes = 30,
            defaultBreakMinutes = 5,
            blockEarlyCancel = true
        )

        FocusMode.startProfileSession(context, profile, durationMillis = 60 * 60_000L)
        val expectedEndWall = FocusMode.getStatus(context)!!.sessionEndsAtWall

        // Simulate device reboot: boot count increments, elapsedRealtime resets, 15 min wall time passed
        clock.bootCountValue = 2
        clock.elapsedMs = 3_000L
        clock.wallMs += 15 * 60_000L
        // Simulate OS clearing or resetting something before BOOT_COMPLETED
        dpm.setPackagesSuspended(admin, arrayOf("com.distraction.app"), false)

        FocusSystemReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        val resumed = FocusMode.getStatus(context)!!
        assertTrue(resumed.isProfileSession)
        assertEquals(expectedEndWall, resumed.sessionEndsAtWall)
        assertEquals(45 * 60_000L, resumed.sessionRemainingMillis)
        assertEquals(15 * 60_000L, resumed.remainingMillis)
        assertTrue(dpm.isPackageSuspended(admin, "com.distraction.app"))
        assertFalse(dpm.isPackageSuspended(admin, "com.allowed.app"))

        // Now simulate offline reboot past session end time
        clock.bootCountValue = 3
        clock.elapsedMs = 2_000L
        clock.wallMs = expectedEndWall + 5 * 60_000L

        FocusSystemReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertNull(FocusMode.getStatus(context))
        assertFalse(dpm.isPackageSuspended(admin, "com.distraction.app"))
    }

    @Test
    fun `blockEarlyCancel prevents early stop and release-pause while allowing extendSession`() {
        installPkg("com.distraction.app")

        val lockedProfile = FocusProfile(
            id = "locked",
            name = "Locked Study",
            colorHex = 0xFF3B82F6L,
            iconName = "school",
            defaultWorkMinutes = 25,
            defaultBreakMinutes = 5,
            blockEarlyCancel = true
        )

        FocusMode.startProfileSession(context, lockedProfile, durationMillis = 30 * 60_000L)
        val initialEnd = FocusMode.getStatus(context)!!.sessionEndsAtWall

        assertFalse(FocusMode.canStopEarly(context))
        assertFalse(FocusMode.tryStop(context))
        assertTrue(FocusMode.isProfileSessionActive(context))

        // Pause with releaseApps=true must keep apps suspended when blockEarlyCancel=true
        FocusMode.pause(context, releaseApps = true)
        assertTrue(FocusMode.getStatus(context)!!.paused)
        assertFalse(FocusMode.getStatus(context)!!.releasedApps)
        assertTrue(dpm.isPackageSuspended(admin, "com.distraction.app"))

        FocusMode.resume(context)

        // Extending session is always allowed
        val extendedEnd = initialEnd + 15 * 60_000L
        assertTrue(FocusMode.extendSession(context, 15 * 60_000L))
        assertEquals(extendedEnd, FocusMode.getStatus(context)!!.sessionEndsAtWall)

        // Session stays active at the original 30m end time and alarm is scheduled for the extended 45m end
        clock.advance(30 * 60_000L)
        FocusMode.sync(context)
        assertTrue(FocusMode.isProfileSessionActive(context))
        val am = context.getSystemService(AlarmManager::class.java)
        assertEquals(extendedEnd, am.nextAlarmClock?.triggerTime)

        // Finish locked session cleanly at the extended end time (keeping fake clock attached)
        clock.advance(15 * 60_000L)
        FocusMode.sync(context)
        assertNull(FocusMode.getStatus(context))
        assertFalse(dpm.isPackageSuspended(admin, "com.distraction.app"))

        val unlockedProfile = lockedProfile.copy(id = "unlocked", blockEarlyCancel = false)
        FocusMode.startProfileSession(context, unlockedProfile, durationMillis = 30 * 60_000L)
        clock.advance(10 * 60_000L)

        assertTrue(FocusMode.canStopEarly(context))
        assertTrue(FocusMode.tryStop(context))
        assertNull(FocusMode.getStatus(context))
        assertFalse(dpm.isPackageSuspended(admin, "com.distraction.app"))
        val logs = FocusSessionLogger.getLogsForProfile(context, "unlocked")
        assertEquals(1, logs.size)
        assertEquals(10, logs[0].focusedMinutes)
        assertEquals(0, logs[0].completedPomodoros)
    }
}
