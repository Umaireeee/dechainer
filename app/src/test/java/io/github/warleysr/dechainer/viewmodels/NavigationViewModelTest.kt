package io.github.warleysr.dechainer.viewmodels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationViewModelTest {

    @Test
    fun `a settings screen opened from Config leaves Config open below it`() {
        val nav = NavigationViewModel()
        nav.navigateTo("config")
        nav.navigateTo("focus_mode")
        assertEquals(listOf("config", "focus_mode"), nav.openScreens())
    }

    @Test
    fun `closedScreens returns screens no longer on the stack and never open ones`() {
        val nav = NavigationViewModel()
        val seen = setOf("restrictions", "config", "focus_mode", "apps")

        val expectedClosedByStep = listOf<Pair<() -> Unit, Set<String>>>(
            { nav.navigateTo("config") } to setOf("restrictions", "focus_mode", "apps"),
            { nav.navigateTo("focus_mode") } to setOf("restrictions", "apps"),
            { nav.goBack(); Unit } to setOf("restrictions", "focus_mode", "apps"),
            { nav.navigateTo("apps") } to setOf("restrictions", "config", "focus_mode")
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
