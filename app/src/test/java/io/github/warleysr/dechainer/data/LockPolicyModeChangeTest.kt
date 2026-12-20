package io.github.warleysr.dechainer.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LockPolicyModeChangeTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        val dp = context.createDeviceProtectedStorageContext()
        dp.getSharedPreferences(LockPolicyEngine.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `DELAY_ONLY cannot be escaped to CODE_ONLY by direct arm`() {
        LockPolicyEngine.arm(context, LockPolicyEngine.LockMode.DELAY_ONLY)
        assertEquals(LockPolicyEngine.LockMode.DELAY_ONLY, LockPolicyEngine.getLockMode(context))

        assertTrue(LockPolicyEngine.allowsDirectArm(
            LockPolicyEngine.LockMode.UNLOCKED,
            LockPolicyEngine.LockMode.DELAY_ONLY
        ))
        assertFalse(LockPolicyEngine.allowsDirectArm(
            LockPolicyEngine.LockMode.DELAY_ONLY,
            LockPolicyEngine.LockMode.CODE_ONLY
        ))
        assertFalse(LockPolicyEngine.allowsDirectArm(
            LockPolicyEngine.LockMode.DELAY_ONLY,
            LockPolicyEngine.LockMode.UNLOCKED
        ))

        LockPolicyEngine.arm(context, LockPolicyEngine.LockMode.CODE_ONLY)
        assertEquals(LockPolicyEngine.LockMode.DELAY_ONLY, LockPolicyEngine.getLockMode(context))
    }

    @Test
    fun `queued lock mode action can still transition after delay`() {
        LockPolicyEngine.arm(context, LockPolicyEngine.LockMode.DELAY_ONLY)
        LockPolicyEngine.executeImmediate(
            context = context,
            actionType = LockPolicyEngine.ACTION_SET_LOCK_MODE,
            targetKey = "lock_mode",
            label = "lock_mode",
            payload = LockPolicyEngine.payload(
                LockPolicyEngine.LockMode.CODE_ONLY.name,
                LockPolicyEngine.LockMode.DELAY_ONLY.name
            )
        )
        assertEquals(LockPolicyEngine.LockMode.CODE_ONLY, LockPolicyEngine.getLockMode(context))
    }
}
