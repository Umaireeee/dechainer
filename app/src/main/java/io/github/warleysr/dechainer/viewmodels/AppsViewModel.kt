package io.github.warleysr.dechainer.viewmodels

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.warleysr.dechainer.data.AppGroupRepository
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.models.AppGroup
import io.github.warleysr.dechainer.models.AppItem
import io.github.warleysr.dechainer.models.TimeLimit
import io.github.warleysr.dechainer.models.TimeWindow
import io.github.warleysr.dechainer.models.TimeWindows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppsViewModel : ViewModel() {
    var apps by mutableStateOf<List<AppItem>>(emptyList())
        private set

    var isLoading by mutableStateOf(false)
        private set

    var refreshTick by mutableIntStateOf(0)
        private set

    var groups by mutableStateOf<List<AppGroup>>(emptyList())
        private set

    init {
        loadApps()
        loadGroups()
    }

    fun loadApps(forceRefresh: Boolean = false) {
        viewModelScope.launch {
            if (apps.isEmpty()) isLoading = true
            apps = withContext(Dispatchers.IO) {
                try {
                    AppRepository.getApps(forceRefresh)
                } catch (e: Exception) {
                    emptyList()
                }
            }
            refreshTick++
            isLoading = false
        }
    }

    fun suspendApp(packageName: String, suspended: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { AppRepository.setAppSuspended(packageName, suspended) }
            }
            loadApps(forceRefresh = true)
        }
    }

    fun setUninstallBlocked(packageName: String, block: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { AppRepository.setUninstallBlocked(packageName, block) }
            }
            loadApps(forceRefresh = true)
        }
    }

    fun setAppHidden(packageName: String, hidden: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { AppRepository.setAppHidden(packageName, hidden) }
            }
            loadApps(forceRefresh = true)
        }
    }

    fun setUpdateBlocked(packageName: String, block: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { AppRepository.setUpdateBlocked(packageName, block) }
            }
            loadApps(forceRefresh = true)
        }
    }

    fun setAppTimeLimit(packageName: String, limit: TimeLimit) {
        AppRepository.setAppTimeLimit(packageName, limit)
        apps = apps.map { if (it.packageName == packageName) it.copy(timeLimit = limit) else it }
        loadApps(forceRefresh = true)
    }

    fun setAppTrackBackgroundMedia(packageName: String, enabled: Boolean) {
        AppRepository.setAppTrackBackgroundMedia(packageName, enabled)
        apps = apps.map { if (it.packageName == packageName) it.copy(trackBackgroundMedia = enabled) else it }
        loadApps(forceRefresh = true)
    }

    fun getAppUsage(packageName: String, inMinutes: Boolean = false): Long {
        return AppRepository.getAppUsage(packageName, inMinutes)
    }

    fun setAppReopenTime(packageName: String, seconds: Int) {
        AppRepository.setAppReopenTime(packageName, seconds)
        apps = apps.map { if (it.packageName == packageName) it.copy(reopeningSeconds = seconds) else it }
    }

    fun getAppReopenTime(packageName: String): Int {
        return AppRepository.getAppReopenTime(packageName)
    }

    fun setAppTimeWindows(packageName: String, windows: TimeWindows) {
        AppRepository.setAppTimeWindows(packageName, windows)
        apps = apps.map { if (it.packageName == packageName) it.copy(timeWindows = windows) else it }
        loadApps(forceRefresh = true)
    }

    fun setAppTimeWindows(packageName: String, windows: List<TimeWindow>) {
        setAppTimeWindows(packageName, TimeWindows.daily(windows))
    }

    fun loadGroups() {
        groups = AppGroupRepository.getGroups()
    }

    fun groupFor(packageName: String): AppGroup? = groups.firstOrNull { packageName in it.packageNames }

    fun createGroup(name: String): AppGroup {
        val group = AppGroupRepository.createGroup(name)
        loadGroups()
        return group
    }

    fun deleteGroup(groupId: String) {
        AppGroupRepository.deleteGroup(groupId)
        loadGroups()
        loadApps(forceRefresh = true)
    }

    fun renameGroup(groupId: String, name: String) {
        AppGroupRepository.renameGroup(groupId, name)
        loadGroups()
    }

    fun setGroupTimeLimit(groupId: String, limit: TimeLimit) {
        AppGroupRepository.setGroupTimeLimit(groupId, limit)
        loadGroups()
        loadApps(forceRefresh = true)
    }

    fun setGroupTimeWindows(groupId: String, windows: TimeWindows) {
        AppGroupRepository.setGroupTimeWindows(groupId, windows)
        loadGroups()
        loadApps(forceRefresh = true)
    }

    fun setGroupTrackBackgroundMedia(groupId: String, enabled: Boolean) {
        AppGroupRepository.setGroupTrackBackgroundMedia(groupId, enabled)
        loadGroups()
        loadApps(forceRefresh = true)
    }

    fun setGroupTimeWindows(groupId: String, windows: List<TimeWindow>) {
        setGroupTimeWindows(groupId, TimeWindows.daily(windows))
    }

    fun setGroupPackages(groupId: String, packageNames: Set<String>) {
        AppGroupRepository.setGroupPackages(groupId, packageNames)
        loadGroups()
        loadApps(forceRefresh = true)
    }

    fun setPackageGroup(packageName: String, groupId: String?) {
        AppGroupRepository.setPackageGroup(packageName, groupId)
        loadGroups()
        loadApps(forceRefresh = true)
    }

    fun getGroupUsage(groupId: String, inMinutes: Boolean = false): Long {
        return AppGroupRepository.getGroupUsage(groupId, inMinutes)
    }
}
