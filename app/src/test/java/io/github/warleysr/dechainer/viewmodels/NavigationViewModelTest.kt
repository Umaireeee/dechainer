package io.github.warleysr.dechainer.viewmodels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationViewModelTest {

    @Test
    fun `default root tab is Apps and Settings is the only other root`() {
        val nav = NavigationViewModel()
        assertEquals("apps", nav.selectedTab())
        assertEquals(listOf("apps"), nav.openScreens())

        nav.navigateTo("impulse_lock")
        assertEquals(listOf("apps", "impulse_lock"), nav.openScreens())

        nav.navigateTo("config")
        assertEquals(listOf("config"), nav.openScreens())
    }

    @Test
    fun `a settings screen opened from Settings leaves Settings open below it`() {
        val nav = NavigationViewModel()
        nav.navigateTo("config")
        nav.navigateTo("impulse_lock")
        assertEquals(listOf("config", "impulse_lock"), nav.openScreens())
    }

    @Test
    fun `closedScreens returns screens no longer on the stack and never open ones`() {
        val nav = NavigationViewModel()
        val seen = setOf("restrictions", "config", "impulse_lock", "apps")

        val expectedClosedByStep = listOf<Pair<() -> Unit, Set<String>>>(
            { nav.navigateTo("config") } to setOf("restrictions", "impulse_lock", "apps"),
            { nav.navigateTo("impulse_lock") } to setOf("restrictions", "apps"),
            { nav.goBack(); Unit } to setOf("restrictions", "impulse_lock", "apps"),
            { nav.navigateTo("apps") } to setOf("restrictions", "config", "impulse_lock")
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
