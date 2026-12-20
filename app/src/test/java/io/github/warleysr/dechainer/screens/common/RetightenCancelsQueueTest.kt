package io.github.warleysr.dechainer.screens.common

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.data.LockPolicyEngine
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RetightenCancelsQueueTest {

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
    fun `re-tightening cancels matching queued loosening and applies immediately`() {
        LockPolicyEngine.arm(context, LockPolicyEngine.LockMode.DELAY_ONLY)
        val gate = RecoveryGate(context)
        val actionType = LockPolicyEngine.ACTION_SET_APP_SUSPENDED
        val targetKey = "com.example.target"

        LockPolicyEngine.enqueueUnlockItem(
            context = context,
            actionType = actionType,
            targetKey = targetKey,
            label = "Target app",
            payload = LockPolicyEngine.payload(false, true)
        )
        assertTrue(
            LockPolicyEngine.getPendingItems(context).any {
                it.actionType == actionType && it.targetKey == targetKey
            }
        )

        var tightened = false
        gate.change(
            loosening = false,
            actionType = actionType,
            targetKey = targetKey,
            label = "Target app",
            payload = LockPolicyEngine.payload(true, false)
        ) {
            tightened = true
        }

        assertTrue(tightened)
        assertTrue(
            LockPolicyEngine.getPendingItems(context).none {
                it.actionType == actionType && it.targetKey == targetKey
            }
        )
    }
}
