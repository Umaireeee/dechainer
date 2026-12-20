package io.github.warleysr.dechainer.viewmodels

import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.ViewModel
import io.github.warleysr.dechainer.models.AppItem

/** Screen stack behind [io.github.warleysr.dechainer.activities.MainActivity]'s single-Activity routing. */
class NavigationViewModel : ViewModel() {
    private val stack = mutableStateListOf(ROOT_APPS)
    var selectedAppForRestrictions: AppItem? = null

    fun selectedTab() = stack.lastOrNull() ?: ROOT_APPS

    /** The open screens, bottom to top. */
    fun openScreens(): List<String> = stack.toList()

    fun navigateTo(screen: String) {
        if (screen in ROOT_SCREENS) {
            stack.clear()
        }
        stack.add(screen)
    }

    fun navigateToAppRestrictions(app: AppItem) {
        selectedAppForRestrictions = app
        navigateTo("app_restrictions")
    }

    companion object {
        const val ROOT_APPS = "apps"
        const val ROOT_SETTINGS = "config"
        val ROOT_SCREENS = setOf(ROOT_APPS, ROOT_SETTINGS)

        /** Screens whose saved state can be dropped: ones seen before that are no longer open. */
        fun closedScreens(seen: Set<String>, open: List<String>): Set<String> = seen - open.toSet()
    }

    fun goBack(): Boolean {
        if (stack.size > 1) {
            stack.removeAt(stack.size - 1)
            return true
        }
        return false
    }
}
