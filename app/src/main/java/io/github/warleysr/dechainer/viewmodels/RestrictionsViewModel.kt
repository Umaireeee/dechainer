package io.github.warleysr.dechainer.viewmodels

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.ViewModel
import io.github.warleysr.dechainer.data.DeviceAdmin
import io.github.warleysr.dechainer.data.DeviceOwnerRepository
import io.github.warleysr.dechainer.data.SystemRestrictions
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.security.SecurityManager

class RestrictionsViewModel : ViewModel() {
    private val dpm = DeviceAdmin.policyManager
    private val adminName = DeviceAdmin.component

    // Current state in the UI (draft)
    val draftRestrictions = mutableStateMapOf<String, Boolean>()

    // Actual state applied in the system
    val appliedRestrictions = mutableStateMapOf<String, Boolean>()

    val recommendedKeys get() = SystemRestrictions.recommendedKeys
    val otherKeys get() = SystemRestrictions.otherKeys
    private val allKeys get() = SystemRestrictions.allKeys

    fun resourceNameFor(key: String): String? = SystemRestrictions.resourceNameFor(key)

    init {
        loadRestrictions()
    }

    fun loadRestrictions() {
        if (!dpm.isDeviceOwnerApp(adminName.packageName)) return
        val currentRestrictions = dpm.getUserRestrictions(adminName)
        allKeys.forEach { key ->
            val isEnabled = currentRestrictions.getBoolean(key)
            draftRestrictions[key] = isEnabled
            appliedRestrictions[key] = isEnabled
        }
        currentRestrictions.keySet().forEach { key ->
            val isEnabled = currentRestrictions.getBoolean(key)
            if (!draftRestrictions.containsKey(key)) {
                draftRestrictions[key] = isEnabled
                appliedRestrictions[key] = isEnabled
            }
        }
    }

    fun toggleDraft(key: String, enabled: Boolean) {
        draftRestrictions[key] = enabled
    }

    fun toggleAllDrafts(keys: List<String>, enabled: Boolean, permanentKeys: Set<String> = emptySet()) {
        keys.forEach { key ->
            if (!enabled && key in permanentKeys) {
                draftRestrictions[key] = true
            } else {
                draftRestrictions[key] = enabled
            }
        }
    }

    fun pendingEnables(): List<String> {
        val allTrackedKeys = (allKeys + draftRestrictions.keys).distinct()
        return allTrackedKeys.filter { draftRestrictions[it] == true && appliedRestrictions[it] != true }
    }

    fun pendingDisables(): List<String> {
        val allTrackedKeys = (allKeys + draftRestrictions.keys).distinct()
        return allTrackedKeys.filter { appliedRestrictions[it] == true && draftRestrictions[it] != true }
    }

    fun rollbackEnableDrafts(keys: List<String>) {
        keys.forEach { key ->
            draftRestrictions[key] = appliedRestrictions[key] ?: false
        }
    }

    fun applyEnables(keys: List<String>) {
        if (keys.isEmpty()) return
        keys.forEach { key ->
            if (DeviceOwnerRepository.enableUserRestriction(key)) {
                appliedRestrictions[key] = true
                draftRestrictions[key] = true
            }
        }
    }

    fun applyDisables(context: Context, keys: List<String>): List<DelayLockManager.QueueResult> {
        if (keys.isEmpty()) return emptyList()
        val queued = mutableListOf<DelayLockManager.QueueResult>()
        keys.forEach { key ->
            val labelRes = SystemRestrictions.resolveStringRes(context, key)
            val label = labelRes?.let { context.getString(it) } ?: key
            val delayKey = DelayLockManager.sysRestrictionKey(key)
            if (SecurityManager.isSessionActive() || DelayLockManager.isUnlocked(context, delayKey)) {
                if (runCatching { dpm.clearUserRestriction(adminName, key); true }.getOrDefault(false)) {
                    appliedRestrictions[key] = false
                    draftRestrictions[key] = false
                }
            } else {
                queued.add(DelayLockManager.queueUnlock(context, delayKey, label = label))
                draftRestrictions[key] = appliedRestrictions[key] ?: true
            }
        }
        return queued
    }

    fun applyChanges() {
        val currentlyAppliedRestrictions = dpm.getUserRestrictions(adminName)
        val allTrackedKeys = (allKeys + draftRestrictions.keys).distinct()
        allTrackedKeys.forEach { key ->
            val shouldEnable = draftRestrictions[key] ?: false
            if (shouldEnable) {
                dpm.addUserRestriction(adminName, key)
            } else if (currentlyAppliedRestrictions.containsKey(key)) {
                dpm.clearUserRestriction(adminName, key)
            }
        }
        loadRestrictions()
    }

    fun isAllDraftsEnabled(keys: List<String>): Boolean = keys.all { draftRestrictions[it] == true }

    fun hasPendingChanges(): Boolean {
        val allTrackedKeys = (allKeys + draftRestrictions.keys).distinct()
        return allTrackedKeys.any { draftRestrictions[it] != appliedRestrictions[it] }
    }

    fun isLoosening(): Boolean {
        val allTrackedKeys = (allKeys + draftRestrictions.keys).distinct()
        return allTrackedKeys.any { appliedRestrictions[it] == true && draftRestrictions[it] != true }
    }
}
