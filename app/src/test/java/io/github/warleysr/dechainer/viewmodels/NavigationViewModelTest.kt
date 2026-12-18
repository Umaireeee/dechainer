package io.github.warleysr.dechainer.viewmodels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationViewModelTest {

    @Test
    fun `default root tab is focus`() {
        val nav = NavigationViewModel()
        assertEquals("focus", nav.selectedTab())
        assertEquals(listOf("focus"), nav.openScreens())
    }

    @Test
    fun `a settings screen opened from Config leaves Config open below it`() {
        val nav = NavigationViewModel()
        nav.navigateTo("config")
        nav.navigateTo("appearance")
        assertEquals(listOf("config", "appearance"), nav.openScreens())
    }

    @Test
    fun `shield sub-screen leaves shield open below it`() {
        val nav = NavigationViewModel()
        nav.navigateTo("shield")
        nav.navigateTo("restrictions")
        assertEquals(listOf("shield", "restrictions"), nav.openScreens())
    }

    @Test
    fun `legacy aliases normalize to focus and analytics root tabs`() {
        val nav = NavigationViewModel()
        nav.navigateTo("stats_dashboard")
        assertEquals(listOf("analytics"), nav.openScreens())
        nav.navigateTo("focus_mode")
        assertEquals(listOf("focus"), nav.openScreens())
    }

    @Test
    fun `closedScreens returns screens no longer on the stack and never open ones`() {
        val nav = NavigationViewModel()
        val seen = setOf("focus", "analytics", "shield", "restrictions", "config", "appearance", "apps")

        val expectedClosedByStep = listOf<Pair<() -> Unit, Set<String>>>(
            { nav.navigateTo("config") } to setOf("focus", "analytics", "shield", "restrictions", "appearance", "apps"),
            { nav.navigateTo("appearance") } to setOf("focus", "analytics", "shield", "restrictions", "apps"),
            { nav.goBack(); Unit } to setOf("focus", "analytics", "shield", "restrictions", "appearance", "apps"),
            { nav.navigateTo("shield") } to setOf("focus", "analytics", "restrictions", "config", "appearance", "apps"),
            { nav.navigateTo("restrictions") } to setOf("focus", "analytics", "config", "appearance", "apps"),
            { nav.navigateTo("apps") } to setOf("focus", "analytics", "shield", "restrictions", "config", "appearance")
        )

        for ((step, expectedClosed) in expectedClosedByStep) {
            step()
            val closed = NavigationViewModel.closedScreens(seen, nav.openScreens())
            assertEquals(expectedClosed, closed)
            assertTrue(nav.openScreens().none { it in closed })
            assertTrue(nav.selectedTab() !in closed)
        }
    }
}
