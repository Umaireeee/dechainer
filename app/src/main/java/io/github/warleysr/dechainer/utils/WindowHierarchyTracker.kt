package io.github.warleysr.dechainer.utils

import io.github.warleysr.dechainer.models.ScreenBlockRule

/**
 * Tracks the currently active window/screen hierarchy path inside the foreground app
 * (e.g. `MainActivity > FrameLayout > Dialog`) across accessibility events.
 */
class WindowHierarchyTracker {

    data class StackEntry(
        val windowId: Int,
        val className: String,
        val isActivity: Boolean
    )

    data class ActiveWindowSnapshot(
        val packageName: String,
        val className: String?,
        val windowId: Int,
        val isFocused: Boolean
    )

    data class BlockedWindowMatch(
        val packageName: String,
        val hierarchyPath: List<String>,
        val windowId: Int,
        val className: String?
    )

    private var activePackage: String? = null
    private val activeStack = mutableListOf<StackEntry>()

    fun currentPath(): List<String> = activeStack.map { it.className }

    fun reset() {
        activePackage = null
        activeStack.clear()
    }

    /**
     * Updates the stack when `TYPE_WINDOW_STATE_CHANGED` fires and returns the resulting path.
     *
     * - Switching packages clears the previous app's stack.
     * - An Activity starts a new root under the app.
     * - A non-Activity window/container (Dialog, FrameLayout, BottomSheet, PopupWindow, etc.)
     *   nests beneath the currently live parent window(s). If it already exists in the stack
     *   (e.g. the user dismissed a child dialog and returned to its parent), the stack pops
     *   back to that entry.
     */
    fun onWindowStateChanged(
        packageName: String,
        className: String,
        windowId: Int,
        isActivity: Boolean,
        liveWindowIds: Set<Int>
    ): List<String> {
        if (className.isBlank()) return currentPath()

        if (packageName != activePackage) {
            activePackage = packageName
            activeStack.clear()
        }

        if (isActivity) {
            activeStack.clear()
            activeStack.add(StackEntry(windowId, className, isActivity = true))
            return currentPath()
        }

        pruneClosedWindows(liveWindowIds, keepWindowId = windowId)

        val existingIndex = activeStack.indexOfFirst { entry ->
            entry.className == className && (windowId == -1 || entry.windowId == -1 || entry.windowId == windowId)
        }
        if (existingIndex >= 0) {
            while (activeStack.size > existingIndex + 1) {
                activeStack.removeAt(activeStack.lastIndex)
            }
            if (windowId != -1 && activeStack[existingIndex].windowId == -1) {
                activeStack[existingIndex] = activeStack[existingIndex].copy(windowId = windowId)
            }
        } else if (activeStack.size < MAX_DEPTH) {
            activeStack.add(StackEntry(windowId, className, isActivity = false))
        } else {
            activeStack[activeStack.lastIndex] = StackEntry(windowId, className, isActivity = false)
        }

        return currentPath()
    }

    /**
     * Reconciles the stack on `TYPE_WINDOW_CONTENT_CHANGED` so that dialogs/overlays whose
     * dismissal didn't emit a fresh `TYPE_WINDOW_STATE_CHANGED` are pruned promptly.
     */
    fun onWindowContentChanged(
        packageName: String,
        windowId: Int,
        liveWindowIds: Set<Int>
    ): List<String> {
        if (packageName != activePackage) return emptyList()
        pruneClosedWindows(liveWindowIds, keepWindowId = -1)
        return currentPath()
    }

    /**
     * Inspects every active application window (split-screen halves, floating/freeform windows
     * included) on `TYPE_WINDOWS_CHANGED` and returns the first blocked-window match, if any.
     * Only package/class metadata is inspected; no view hierarchy is traversed.
     */
    fun findBlockedActiveWindow(
        windows: List<ActiveWindowSnapshot>,
        rules: List<ScreenBlockRule>
    ): BlockedWindowMatch? {
        if (rules.isEmpty()) return null
        windowLoop@ for (window in windows) {
            val pkg = window.packageName
            if (pkg.isBlank()) continue@windowLoop
            val candidatePaths = candidatePathsFor(window)
            ruleLoop@ for (rule in rules) {
                if (rule.isLegacyClassOnly) {
                    val targetClass = rule.hierarchyPath.firstOrNull() ?: continue@ruleLoop
                    if (candidatePaths.any { it.lastOrNull() == targetClass } || window.className == targetClass) {
                        return BlockedWindowMatch(
                            packageName = pkg,
                            hierarchyPath = listOf(targetClass),
                            windowId = window.windowId,
                            className = window.className
                        )
                    }
                } else if (rule.packageName == pkg) {
                    val matches = if (rule.hierarchyPath.isEmpty()) {
                        true
                    } else {
                        candidatePaths.any { ScreenRuleMatcher.matches(rule, pkg, it) }
                    }
                    if (matches) {
                        return BlockedWindowMatch(
                            packageName = pkg,
                            hierarchyPath = if (rule.hierarchyPath.isEmpty()) {
                                candidatePaths.firstOrNull() ?: emptyList()
                            } else {
                                rule.hierarchyPath
                            },
                            windowId = window.windowId,
                            className = window.className
                        )
                    }
                }
            }
        }
        return null
    }

    private fun candidatePathsFor(window: ActiveWindowSnapshot): List<List<String>> {
        val paths = mutableListOf<List<String>>()
        if (activePackage == window.packageName && activeStack.isNotEmpty()) {
            paths.add(currentPath())
        }
        val className = window.className
        if (!className.isNullOrBlank()) {
            paths.add(listOf(className))
        }
        if (paths.isEmpty()) {
            paths.add(emptyList())
        }
        return paths.distinct()
    }

    private fun pruneClosedWindows(liveWindowIds: Set<Int>, keepWindowId: Int) {
        if (liveWindowIds.isEmpty()) return
        // Prune from top down any non-activity window whose windowId is no longer alive.
        while (activeStack.isNotEmpty()) {
            val top = activeStack.last()
            if (top.isActivity) break
            if (top.windowId != -1 && top.windowId != keepWindowId && top.windowId !in liveWindowIds) {
                activeStack.removeAt(activeStack.lastIndex)
            } else {
                break
            }
        }
    }

    companion object {
        const val MAX_DEPTH = 8
    }
}

/**
 * Pure matching logic between a [ScreenBlockRule] and the currently active `(packageName, activePath)`.
 */
object ScreenRuleMatcher {

    fun matches(rule: ScreenBlockRule, packageName: String, activePath: List<String>): Boolean {
        if (rule.isLegacyClassOnly) {
            val targetClass = rule.hierarchyPath.firstOrNull() ?: return false
            return activePath.lastOrNull() == targetClass
        }

        if (rule.packageName != packageName) return false

        // Empty hierarchyPath means the rule targets the entire app.
        if (rule.hierarchyPath.isEmpty()) return true

        if (activePath.size < rule.hierarchyPath.size) return false
        for (i in rule.hierarchyPath.indices) {
            if (activePath[i] != rule.hierarchyPath[i]) return false
        }
        return true
    }

    /**
     * Determines whether replacing [existing] with [updated] loosens the restriction
     * (and therefore should require the recovery gate when applicable).
     */
    fun isLoosening(existing: ScreenBlockRule?, updated: ScreenBlockRule?): Boolean {
        if (existing == null) return false
        if (updated == null) return true
        if (existing.mode != updated.mode) return true
        if (existing.isLegacyClassOnly || updated.isLegacyClassOnly) {
            if (existing.isLegacyClassOnly != updated.isLegacyClassOnly) return true
            return existing.packageName != updated.packageName ||
                existing.hierarchyPath != updated.hierarchyPath
        }
        if (existing.packageName != updated.packageName) return true

        val oldPath = existing.hierarchyPath
        val newPath = updated.hierarchyPath
        if (newPath == oldPath) return false
        // Matching is prefix-based, so a shorter prefix covers a superset (stricter). A longer,
        // different or unrelated path no longer blocks everything the old rule matched (looser).
        if (newPath.size > oldPath.size) return true
        for (i in newPath.indices) {
            if (newPath[i] != oldPath[i]) return true
        }
        return false
    }
}
