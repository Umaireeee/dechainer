package io.github.warleysr.dechainer.data

import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import io.github.warleysr.dechainer.models.ScreenBlockMode
import io.github.warleysr.dechainer.models.ScreenBlockRule
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ScreenBlockerRepositoryTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(ScreenBlockerRepository.PREFS_NAME, Context.MODE_PRIVATE).edit { clear() }
        ScreenBlockerRepository.resetCacheForTests()
    }

    @Test
    fun `migrates legacy blocked_activities into TOTAL rules`() {
        context.getSharedPreferences(ScreenBlockerRepository.PREFS_NAME, Context.MODE_PRIVATE).edit {
            putStringSet("blocked_activities", setOf("com.android.settings.Settings"))
        }

        val rules = ScreenBlockerRepository.getRules(context, forceRefresh = true)
        assertEquals(1, rules.size)

        val legacyActivityRule = rules.single()
        assertEquals(listOf("com.android.settings.Settings"), legacyActivityRule.hierarchyPath)
        assertEquals(ScreenBlockMode.TOTAL, legacyActivityRule.mode)
    }

    @Test
    fun `decodeRules skips legacy PASSIVE_WORDS entries without promoting them to TOTAL`() {
        val raw = """
            [
              {"id":"1","packageName":"com.example.a","hierarchyPath":[],"mode":"PASSIVE_WORDS","words":["foo"]},
              {"id":"2","packageName":"com.example.b","hierarchyPath":["com.example.b.Main"],"mode":"TOTAL"}
            ]
        """.trimIndent()
        val decoded = ScreenBlockerRepository.decodeRules(raw)
        assertEquals(1, decoded.size)
        assertEquals("com.example.b", decoded.single().packageName)
        assertEquals(ScreenBlockMode.TOTAL, decoded.single().mode)
    }

    @Test
    fun `persists and merges multi-level screen hierarchies`() {
        val pkg = "com.example.app"
        ScreenBlockerRepository.recordPath(
            context,
            pkg,
            listOf("com.example.app.MainActivity", "android.widget.FrameLayout", "android.app.Dialog"),
            now = 1_000L
        )
        ScreenBlockerRepository.recordPath(
            context,
            pkg,
            listOf("com.example.app.MainActivity", "android.widget.FrameLayout", "android.app.AlertDialog"),
            now = 2_000L
        )

        ScreenBlockerRepository.resetCacheForTests()
        val hierarchies = ScreenBlockerRepository.getHierarchies(context, forceRefresh = true)
        assertEquals(1, hierarchies.size)

        val mainNode = hierarchies[0].nodes.single()
        assertEquals("com.example.app.MainActivity", mainNode.className)

        val frameNode = mainNode.children.single()
        assertEquals("android.widget.FrameLayout", frameNode.className)
        assertEquals(
            setOf("android.app.Dialog", "android.app.AlertDialog"),
            frameNode.children.map { it.className }.toSet()
        )
    }

    @Test
    fun `upsertRule replaces rule on same hierarchy target and clearUnusedHierarchies keeps ruled paths`() {
        val pkg = "com.example.app"
        val dialogPath = listOf("com.example.app.MainActivity", "android.widget.FrameLayout", "android.app.Dialog")
        ScreenBlockerRepository.recordPath(context, pkg, dialogPath, now = 1_000L)
        ScreenBlockerRepository.recordPath(context, "com.unused.app", listOf("com.unused.app.Home"), now = 1_500L)

        ScreenBlockerRepository.upsertRule(
            context,
            ScreenBlockRule(
                packageName = pkg,
                hierarchyPath = dialogPath,
                mode = ScreenBlockMode.TOTAL
            )
        )
        ScreenBlockerRepository.upsertRule(
            context,
            ScreenBlockRule(
                packageName = pkg,
                hierarchyPath = dialogPath,
                mode = ScreenBlockMode.TOTAL
            )
        )

        val rules = ScreenBlockerRepository.getRules(context, forceRefresh = true)
        assertEquals(1, rules.size)
        assertEquals(ScreenBlockMode.TOTAL, rules[0].mode)

        val kept = ScreenBlockerRepository.clearUnusedHierarchies(context)
        assertEquals(1, kept.size)
        assertEquals(pkg, kept[0].packageName)
        assertEquals("android.app.Dialog", kept[0].nodes.single().children.single().children.single().className)
    }
}
