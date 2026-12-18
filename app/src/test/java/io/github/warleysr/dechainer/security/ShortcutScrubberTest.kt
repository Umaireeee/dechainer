package io.github.warleysr.dechainer.security

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.DechainerAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ShortcutScrubberTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val selfFull: String
        get() = ComponentName(context, DechainerAccessibilityService::class.java).flattenToString()
    private val selfShort: String
        get() = ComponentName(context, DechainerAccessibilityService::class.java).flattenToShortString()
    private val talkBack = "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"

    @Before
    fun setUp() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        ShortcutScrubber.TARGET_LIST_KEYS.forEach { key ->
            Settings.Secure.putString(context.contentResolver, key, "")
        }
        Settings.Secure.putInt(context.contentResolver, ShortcutScrubber.KEY_SHORTCUT_ON_LOCK_SCREEN, 0)
    }

    @Test
    fun `scrubAll removes self service from all target keys while preserving other services`() {
        val resolver = context.contentResolver
        Settings.Secure.putString(resolver, ShortcutScrubber.KEY_BUTTON_TARGETS, "$talkBack:$selfFull")
        Settings.Secure.putString(resolver, ShortcutScrubber.KEY_SHORTCUT_TARGET_SERVICE, selfShort)
        Settings.Secure.putString(resolver, ShortcutScrubber.KEY_QS_TARGETS, "$selfFull:$talkBack")
        Settings.Secure.putInt(resolver, ShortcutScrubber.KEY_SHORTCUT_ON_LOCK_SCREEN, 1)

        val changed = ShortcutScrubber.scrubAll(context)

        assertTrue(changed)
        assertEquals(talkBack, Settings.Secure.getString(resolver, ShortcutScrubber.KEY_BUTTON_TARGETS))
        assertEquals("", Settings.Secure.getString(resolver, ShortcutScrubber.KEY_SHORTCUT_TARGET_SERVICE).orEmpty())
        assertEquals(talkBack, Settings.Secure.getString(resolver, ShortcutScrubber.KEY_QS_TARGETS))
        assertEquals(0, Settings.Secure.getInt(resolver, ShortcutScrubber.KEY_SHORTCUT_ON_LOCK_SCREEN, -1))
    }

    @Test
    fun `scrubAll preserves lock-screen flag when another service remains bound to shortcut`() {
        val resolver = context.contentResolver
        Settings.Secure.putString(resolver, ShortcutScrubber.KEY_SHORTCUT_TARGET_SERVICE, "$talkBack:$selfFull")
        Settings.Secure.putInt(resolver, ShortcutScrubber.KEY_SHORTCUT_ON_LOCK_SCREEN, 1)

        val changed = ShortcutScrubber.scrubAll(context)

        assertTrue(changed)
        assertEquals(talkBack, Settings.Secure.getString(resolver, ShortcutScrubber.KEY_SHORTCUT_TARGET_SERVICE))
        assertEquals(1, Settings.Secure.getInt(resolver, ShortcutScrubber.KEY_SHORTCUT_ON_LOCK_SCREEN, 0))
    }

    @Test
    fun `scrubAll also scrubs component string if written directly to lock-screen key`() {
        val resolver = context.contentResolver
        Settings.Secure.putString(resolver, ShortcutScrubber.KEY_SHORTCUT_ON_LOCK_SCREEN, selfFull)

        val changed = ShortcutScrubber.scrubAll(context)

        assertTrue(changed)
        assertEquals("", Settings.Secure.getString(resolver, ShortcutScrubber.KEY_SHORTCUT_ON_LOCK_SCREEN).orEmpty())
    }

    @Test
    fun `scrubAll matches applicationId prefix forms and string lock-screen flag`() {
        val resolver = context.contentResolver
        val appIdRelative = "${context.packageName}/.DechainerAccessibilityService"
        val appIdOther = "${context.packageName}/other.Component"
        Settings.Secure.putString(resolver, ShortcutScrubber.KEY_BUTTON_TARGETS, "$appIdRelative:$talkBack")
        Settings.Secure.putString(resolver, ShortcutScrubber.KEY_SHORTCUT_TARGET_SERVICE, appIdOther)
        Settings.Secure.putString(resolver, ShortcutScrubber.KEY_SHORTCUT_ON_LOCK_SCREEN, "1")

        val changed = ShortcutScrubber.scrubAll(context)

        assertTrue(changed)
        assertEquals(talkBack, Settings.Secure.getString(resolver, ShortcutScrubber.KEY_BUTTON_TARGETS))
        assertEquals("", Settings.Secure.getString(resolver, ShortcutScrubber.KEY_SHORTCUT_TARGET_SERVICE).orEmpty())
        assertEquals(0, Settings.Secure.getInt(resolver, ShortcutScrubber.KEY_SHORTCUT_ON_LOCK_SCREEN, -1))
    }

    @Test
    fun `scrubAll returns false and makes no changes without WRITE_SECURE_SETTINGS`() {
        shadowOf(context as Application).denyPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)
        Settings.Secure.putString(context.contentResolver, ShortcutScrubber.KEY_BUTTON_TARGETS, selfFull)

        val changed = ShortcutScrubber.scrubAll(context)

        assertFalse(changed)
        assertEquals(
            selfFull,
            Settings.Secure.getString(context.contentResolver, ShortcutScrubber.KEY_BUTTON_TARGETS)
        )
    }

    @Test
    fun `register scrubs immediately and unregister detaches cleanly`() {
        Settings.Secure.putString(context.contentResolver, ShortcutScrubber.KEY_QS_TARGETS, selfFull)
        val observer = ShortcutScrubber.register(context)
        assertEquals("", Settings.Secure.getString(context.contentResolver, ShortcutScrubber.KEY_QS_TARGETS).orEmpty())
        ShortcutScrubber.unregister(context, observer)
    }
}
