package io.github.warleysr.dechainer.viewmodels

import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.ViewModel
import io.github.warleysr.dechainer.models.AppItem

/** Screen stack behind [io.github.warleysr.dechainer.activities.MainActivity]'s single-Activity routing. */
class NavigationViewModel : ViewModel() {
    private val stack = mutableStateListOf("focus")
    var selectedAppForRestrictions: AppItem? = null
    var selectedProfileId: String? = null

    fun selectedTab() = stack.lastOrNull() ?: "focus"

    /** The open screens, bottom to top. */
    fun openScreens(): List<String> = stack.toList()

    fun navigateTo(screen: String) {
        val target = when (screen) {
            "focus_mode" -> "focus"
            "stats_dashboard" -> "analytics"
            else -> screen
        }
        if (target in ROOT_TABS) {
            if (stack.size == 1 && stack.first() == target) return
            stack.clear()
        } else if (stack.lastOrNull() == target) {
            return
        }
        stack.add(target)
    }

    fun navigateToAppRestrictions(app: AppItem) {
        selectedAppForRestrictions = app
        navigateTo("app_restrictions")
    }

    fun navigateToProfileDetail(profileId: String) {
        selectedProfileId = profileId
        navigateTo("profile_detail")
    }

    companion object {
        val ROOT_TABS = setOf("focus", "analytics", "apps", "shield", "config")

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
