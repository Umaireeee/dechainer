package io.github.warleysr.dechainer.data

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.models.FocusProfile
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
class FocusProfileRepositoryTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        FocusProfileRepository.resetForTest(context)
    }

    @After
    fun tearDown() {
        FocusProfileRepository.resetForTest(context)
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
    fun `starter templates are seeded once and stay empty after deleting all`() {
        val initial = FocusProfileRepository.getProfiles(context)
        assertEquals(3, initial.size)
        assertEquals(listOf("Study", "Deep Work", "Reading"), initial.map { it.name })

        initial.forEach { profile ->
            val res = FocusProfileRepository.deleteProfile(context, profile.id, isSessionActive = false)
            assertEquals(FocusProfileRepository.MutationResult.Success, res)
        }

        val afterDelete = FocusProfileRepository.getProfiles(context)
        assertTrue(afterDelete.isEmpty())
    }

    @Test
    fun `create edit delete and JSON persistence round-trip`() {
        FocusProfileRepository.resetForTest(context, markSeeded = true)
        val created = FocusProfile(
            id = "study_custom",
            name = "Exam Prep",
            colorHex = 0xFF8B5CF6L,
            iconName = "school",
            whitelistedPackages = setOf("com.anki.app", "com.obsidian.md"),
            defaultWorkMinutes = 45,
            defaultBreakMinutes = 10,
            breakWhitelistedPackages = setOf("com.spotify.music"),
            blockEarlyCancel = true
        )

        assertEquals(
            FocusProfileRepository.MutationResult.Success,
            FocusProfileRepository.saveProfile(context, created, isSessionActive = false)
        )

        val fetched = FocusProfileRepository.getProfile(context, "study_custom")
        assertNotNull(fetched)
        assertEquals(created, fetched)

        val edited = created.copy(
            name = "Exam Prep Updated",
            defaultWorkMinutes = 60,
            whitelistedPackages = setOf("com.anki.app")
        )
        assertEquals(
            FocusProfileRepository.MutationResult.Success,
            FocusProfileRepository.saveProfile(context, edited, isSessionActive = false)
        )
        assertEquals(edited, FocusProfileRepository.getProfile(context, "study_custom"))

        val encoded = FocusProfileRepository.encode(FocusProfileRepository.getProfiles(context))
        val decoded = FocusProfileRepository.decode(encoded)
        assertEquals(listOf(edited), decoded)

        assertEquals(
            FocusProfileRepository.MutationResult.Success,
            FocusProfileRepository.deleteProfile(context, "study_custom", isSessionActive = false)
        )
        assertNull(FocusProfileRepository.getProfile(context, "study_custom"))
    }

    @Test
    fun `deleting or loosening profile is blocked during active session while tightening is allowed`() {
        FocusProfileRepository.resetForTest(context, markSeeded = true)
        val base = FocusProfile(
            id = "work",
            name = "Deep Work",
            colorHex = 0xFF3B82F6L,
            iconName = "bolt",
            whitelistedPackages = setOf("com.docs.app"),
            defaultWorkMinutes = 30,
            defaultBreakMinutes = 5,
            breakWhitelistedPackages = emptySet(),
            blockEarlyCancel = true
        )
        FocusProfileRepository.saveProfile(context, base, isSessionActive = false)

        // Delete blocked
        assertTrue(
            FocusProfileRepository.deleteProfile(context, base.id, isSessionActive = true)
                is FocusProfileRepository.MutationResult.Blocked
        )

        // Adding whitelisted app -> blocked
        assertTrue(
            FocusProfileRepository.saveProfile(
                context,
                base.copy(whitelistedPackages = base.whitelistedPackages + "com.youtube"),
                isSessionActive = true
            ) is FocusProfileRepository.MutationResult.Blocked
        )

        // Adding break whitelisted app -> blocked
        assertTrue(
            FocusProfileRepository.saveProfile(
                context,
                base.copy(breakWhitelistedPackages = setOf("com.reddit")),
                isSessionActive = true
            ) is FocusProfileRepository.MutationResult.Blocked
        )

        // Lowering work minutes -> blocked
        assertTrue(
            FocusProfileRepository.saveProfile(
                context,
                base.copy(defaultWorkMinutes = 20),
                isSessionActive = true
            ) is FocusProfileRepository.MutationResult.Blocked
        )

        // Increasing break minutes -> blocked
        assertTrue(
            FocusProfileRepository.saveProfile(
                context,
                base.copy(defaultBreakMinutes = 10),
                isSessionActive = true
            ) is FocusProfileRepository.MutationResult.Blocked
        )

        // Disabling blockEarlyCancel -> blocked
        assertTrue(
            FocusProfileRepository.saveProfile(
                context,
                base.copy(blockEarlyCancel = false),
                isSessionActive = true
            ) is FocusProfileRepository.MutationResult.Blocked
        )

        // Tightening (removing whitelisted app, increasing work, decreasing break, renaming) -> allowed
        val tightened = base.copy(
            name = "Strict Deep Work",
            whitelistedPackages = emptySet(),
            defaultWorkMinutes = 40,
            defaultBreakMinutes = 3
        )
        assertEquals(
            FocusProfileRepository.MutationResult.Success,
            FocusProfileRepository.saveProfile(context, tightened, isSessionActive = true)
        )
        assertEquals("Strict Deep Work", FocusProfileRepository.getProfile(context, base.id)?.name)
    }

    @Test
    fun `safety exclusions protect self system packages and launchers from suspension`() {
        installPkg("com.android.systemui", isSystem = true)
        installPkg("com.android.settings", isSystem = true)
        installPkg("com.android.phone", isSystem = true)
        installPkg("com.custom.launcher", isSystem = false, isHome = true)
        installPkg("com.allowed.notes", isSystem = false)
        installPkg("com.distraction.social", isSystem = false)
        installPkg("com.distraction.video", isSystem = false)

        val protectedPkgs = FocusProfileRepository.getProtectedSystemPackages(context)
        assertTrue(context.packageName in protectedPkgs)
        assertTrue("com.android.systemui" in protectedPkgs)
        assertTrue("com.android.settings" in protectedPkgs)
        assertTrue("com.android.phone" in protectedPkgs)
        assertTrue("com.custom.launcher" in protectedPkgs)

        val toSuspend = FocusProfileRepository.computePackagesToSuspend(
            context,
            allowedPackages = setOf("com.allowed.notes")
        )
        assertEquals(setOf("com.distraction.social", "com.distraction.video"), toSuspend)
        assertFalse("com.allowed.notes" in toSuspend)
        assertFalse("com.custom.launcher" in toSuspend)
        assertFalse("com.android.settings" in toSuspend)
        assertFalse(context.packageName in toSuspend)
    }
}
