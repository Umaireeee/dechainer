package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.models.SuspensionReason
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.security.TimeSource
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ApkUpdateInstallerTest {

    private class FakeTimeSource(
        var elapsedMs: Long = 10_000L,
        var wallMs: Long = 1_700_000_000_000L,
        var bootCountValue: Int = 1
    ) : TimeSource {
        override fun elapsedRealtime(): Long = elapsedMs
        override fun wallClockMillis(): Long = wallMs
        override fun bootCount(context: Context): Int = bootCountValue
    }

    private lateinit var clock: FakeTimeSource

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        DelayLockManager.resetForTest(context)
        clock = FakeTimeSource()
        DelayLockManager.timeSource = clock
    }

    @After
    fun tearDown() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        DelayLockManager.resetForTest(context)
    }

    @Test
    fun `requestDowngrade sets INSTALL_REQUEST_DOWNGRADE and INSTALL_ALLOW_DOWNGRADE in installFlags`() {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        ApkUpdateInstaller.requestDowngrade(params)

        val flags = PackageInstaller.SessionParams::class.java.getField("installFlags").getInt(params)
        (flags and 0x00000080) shouldBe 0x00000080
        (flags and 0x00100000) shouldBe 0x00100000
    }

    @Test
    fun `restorePreDowngradeState logs suspension reason when restoring suspended package`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val shadowDpm = shadowOf(dpm)
        val admin = DeviceAdmin.component
        shadowDpm.setProfileOwner(admin)
        shadowDpm.setDeviceOwner(admin)

        val pkg = "com.example.updated"
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = pkg
                versionCode = 1
            }
        )

        // Simulate app was suspended with UNSUPPORTED_BROWSER
        SuspensionLogRepository.log(context, pkg, SuspensionReason.UNSUPPORTED_BROWSER)
        dpm.setPackagesSuspended(admin, arrayOf(pkg), true)

        ApkUpdateInstaller.savePreDowngradeState(context, pkg)

        // Clear logs to verify restore re-logs it
        SuspensionLogRepository.clearLogs(context)

        ApkUpdateInstaller.restorePreDowngradeState(context, pkg)

        val logs = SuspensionLogRepository.getLogs(context)
        logs.size shouldBe 1
        logs.first().packageName shouldBe pkg
        logs.first().reason shouldBe SuspensionReason.UNSUPPORTED_BROWSER
    }

    private fun fakeDpm(restrictions: MutableSet<String>): DevicePolicyManager {
        val dpm = mockk<DevicePolicyManager>(relaxed = true)
        every { dpm.isAdminActive(any()) } returns true
        every { dpm.getUserRestrictions(any()) } answers {
            Bundle().apply { restrictions.forEach { putBoolean(it, true) } }
        }
        every { dpm.addUserRestriction(any(), any()) } answers {
            restrictions.add(secondArg())
        }
        every { dpm.clearUserRestriction(any(), any()) } answers {
            restrictions.remove(secondArg())
        }
        return dpm
    }

    @Test
    fun `isUnknownSourcesRestricted returns true when DISALLOW_INSTALL_APPS is active`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val restrictions = mutableSetOf(UserManager.DISALLOW_INSTALL_APPS)
        val dpm = fakeDpm(restrictions)

        mockkObject(DeviceAdmin)
        try {
            every { DeviceAdmin.policyManager } returns dpm
            ApkUpdateInstaller.isUnknownSourcesRestricted(context) shouldBe true
        } finally {
            unmockkObject(DeviceAdmin)
        }
    }

    @Test
    fun `install lifts install restrictions before createSession and restores them on SecurityException`() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val restrictions = mutableSetOf(
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY
        )
        val dpm = fakeDpm(restrictions)

        val pkg = "com.example.updated"
        val installedInfo = PackageInfo().apply {
            packageName = pkg
            versionCode = 1
        }

        var disallowInstallAppsDuringCreateSession: Boolean? = null
        var disallowUnknownSourcesDuringCreateSession: Boolean? = null

        val mockInstaller = mockk<PackageInstaller>(relaxed = true)
        every { mockInstaller.mySessions } returns emptyList()
        every { mockInstaller.createSession(any()) } answers {
            disallowInstallAppsDuringCreateSession = UserManager.DISALLOW_INSTALL_APPS in restrictions
            disallowUnknownSourcesDuringCreateSession =
                UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY in restrictions
            throw SecurityException("User restriction prevents installing")
        }

        val mockPm = mockk<PackageManager>(relaxed = true)
        every { mockPm.packageInstaller } returns mockInstaller
        every { mockPm.getPackageInfo(pkg, 0) } returns installedInfo

        val wrappedContext = object : ContextWrapper(baseContext) {
            override fun getPackageManager(): PackageManager = mockPm
        }

        val tempApk = File.createTempFile("test-update", ".apk", baseContext.cacheDir).apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val update = ApkUpdateInstaller.Inspection.Update(
            file = tempApk,
            packageName = pkg,
            label = "Example",
            icon = null,
            installedVersion = "1.0",
            newVersion = "2.0",
            isDowngrade = false
        )

        mockkObject(DeviceAdmin)
        try {
            every { DeviceAdmin.policyManager } returns dpm

            val result = ApkUpdateInstaller.install(wrappedContext, update)

            result shouldBe false
            disallowInstallAppsDuringCreateSession shouldBe false
            disallowUnknownSourcesDuringCreateSession shouldBe false
            (UserManager.DISALLOW_INSTALL_APPS in restrictions) shouldBe true
            (UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY in restrictions) shouldBe true
            tempApk.exists() shouldBe false
        } finally {
            unmockkObject(DeviceAdmin)
        }
    }

    @Test
    fun `inspectFile rejects self-update when self_update gate is locked`() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val selfPkg = baseContext.packageName
        val archiveInfo = PackageInfo().apply { packageName = selfPkg }

        val mockPm = mockk<PackageManager>(relaxed = true)
        every { mockPm.getPackageArchiveInfo(any(), 0) } returns archiveInfo

        val wrappedContext = object : ContextWrapper(baseContext) {
            override fun getPackageManager(): PackageManager = mockPm
        }

        val tempApk = File.createTempFile("self-inspect", ".apk", baseContext.cacheDir).apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }

        val result = ApkUpdateInstaller.inspectFile(wrappedContext, tempApk)
        result.shouldBeInstanceOf<ApkUpdateInstaller.Inspection.SelfUpdateLocked>()
        tempApk.exists() shouldBe false
    }

    @Test
    fun `install blocks self-update when locked and permits only during active 72h unlock window`() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val selfPkg = baseContext.packageName
        val restrictions = mutableSetOf(
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY
        )
        val dpm = fakeDpm(restrictions)
        val installedInfo = PackageInfo().apply {
            packageName = selfPkg
            versionCode = 1
        }

        val mockInstaller = mockk<PackageInstaller>(relaxed = true)
        every { mockInstaller.mySessions } returns emptyList()
        every { mockInstaller.createSession(any()) } throws SecurityException("Stop after passing gate")

        val mockPm = mockk<PackageManager>(relaxed = true)
        every { mockPm.packageInstaller } returns mockInstaller
        every { mockPm.getPackageInfo(selfPkg, 0) } returns installedInfo

        val wrappedContext = object : ContextWrapper(baseContext) {
            override fun getPackageManager(): PackageManager = mockPm
        }

        fun makeSelfUpdate(): ApkUpdateInstaller.Inspection.Update {
            val file = File.createTempFile("self-update", ".apk", baseContext.cacheDir).apply {
                writeBytes(byteArrayOf(1, 2, 3))
            }
            return ApkUpdateInstaller.Inspection.Update(
                file = file,
                packageName = selfPkg,
                label = "FocusGuard",
                icon = null,
                installedVersion = "1.0",
                newVersion = "2.0",
                isDowngrade = false
            )
        }

        mockkObject(DeviceAdmin)
        try {
            every { DeviceAdmin.policyManager } returns dpm

            // 1. Locked: install returns false immediately without touching PackageInstaller or restrictions
            val lockedUpdate = makeSelfUpdate()
            ApkUpdateInstaller.install(wrappedContext, lockedUpdate) shouldBe false
            verify(exactly = 0) { mockInstaller.createSession(any()) }
            (UserManager.DISALLOW_INSTALL_APPS in restrictions) shouldBe true
            lockedUpdate.file.exists() shouldBe false

            // 2. Queue self_update and advance 48h -> still locked (72h floor)
            DelayLockManager.startSelfUpdateUnlock(wrappedContext)
            clock.elapsedMs += 48L * 60 * 60 * 1000
            ApkUpdateInstaller.install(wrappedContext, makeSelfUpdate()) shouldBe false
            verify(exactly = 0) { mockInstaller.createSession(any()) }

            // 3. Advance remaining 24h (72h total) -> inside 15-minute window, gate passes to createSession
            clock.elapsedMs += 24L * 60 * 60 * 1000
            DelayLockManager.isSelfUpdateUnlocked(wrappedContext) shouldBe true
            ApkUpdateInstaller.install(wrappedContext, makeSelfUpdate())
            verify(exactly = 1) { mockInstaller.createSession(any()) }

            // 4. Advance past 15-minute unlock window -> auto-relocked, createSession not called again
            clock.elapsedMs += DelayLockManager.UNLOCK_WINDOW_MS
            DelayLockManager.isSelfUpdateUnlocked(wrappedContext) shouldBe false
            ApkUpdateInstaller.install(wrappedContext, makeSelfUpdate()) shouldBe false
            verify(exactly = 1) { mockInstaller.createSession(any()) }
        } finally {
            unmockkObject(DeviceAdmin)
        }
    }
}
