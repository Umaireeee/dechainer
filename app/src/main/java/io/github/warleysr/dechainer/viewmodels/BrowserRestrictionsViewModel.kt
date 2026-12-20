package io.github.warleysr.dechainer.viewmodels

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.warleysr.dechainer.DechainerApplication
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.data.BrowserRestrictionsManager
import io.github.warleysr.dechainer.models.AppItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class BlockedList(
    val id: String,
    val title: String,
    val sites: List<String>
)

class BrowserRestrictionsViewModel : ViewModel() {
    private val context = DechainerApplication.getInstance()
    private val manager = BrowserRestrictionsManager(context)

    var browsers = mutableStateListOf<AppItem>()
        private set

    var blockedLists = mutableStateListOf<BlockedList>()
        private set

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val possibleBrowsers = runCatching { manager.getPossibleBrowsers() }.getOrDefault(emptyList())
                val browserPackages = possibleBrowsers.map { it.activityInfo.packageName }.toSet()
                val loadedBrowsers = runCatching {
                    AppRepository.getApps().filter { it.packageName in browserPackages }
                }.getOrDefault(emptyList())
                loadedBrowsers to loadBlockedListsData()
            }
            browsers.clear()
            browsers.addAll(loaded.first)
            blockedLists.clear()
            blockedLists.addAll(loaded.second)
        }
    }

    fun loadBrowsers() = refresh()

    private fun loadBlockedListsData(): List<BlockedList> {
        val prefs = context.getSharedPreferences("browser_prefs", Context.MODE_PRIVATE)
        val json = prefs.getString("blocked_lists_json", null) ?: return emptyList()
        return parseJsonToList(json)
    }

    private fun parseJsonToList(json: String): List<BlockedList> {
        val result = mutableListOf<BlockedList>()
        try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val id = obj.getString("id")
                val title = obj.getString("title")
                val sitesArray = obj.getJSONArray("sites")
                val sites = mutableListOf<String>()
                for (j in 0 until sitesArray.length()) {
                    sites.add(sitesArray.getString(j))
                }
                result.add(BlockedList(id, title, sites))
            }
        } catch (e: Exception) { e.printStackTrace() }
        return result
    }

    fun setBrowserSuspended(packageName: String, suspended: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                AppRepository.setAppSuspended(packageName, suspended)
            }
            refresh()
        }
    }

    fun saveOrUpdateList(id: String?, title: String, sitesString: String) {
        val sites = sitesString.lines().filter { it.isNotBlank() }.map { it.trim() }
        val newListId = id ?: System.currentTimeMillis().toString()
        val newList = BlockedList(newListId, title, sites)

        val index = blockedLists.indexOfFirst { it.id == newListId }
        if (index != -1) {
            blockedLists[index] = newList
        } else {
            blockedLists.add(newList)
        }

        val snapshot = blockedLists.toList()
        viewModelScope.launch(Dispatchers.IO) {
            saveBlockedLists(snapshot)
            manager.applyRestrictions()
        }
    }

    fun removeList(id: String) {
        if (blockedLists.removeIf { it.id == id }) {
            val snapshot = blockedLists.toList()
            viewModelScope.launch(Dispatchers.IO) {
                saveBlockedLists(snapshot)
                manager.applyRestrictions()
            }
        }
    }

    private fun saveBlockedLists(lists: List<BlockedList>) {
        val prefs = context.getSharedPreferences("browser_prefs", Context.MODE_PRIVATE)
        val array = JSONArray()
        lists.forEach { list ->
            val obj = JSONObject().apply {
                put("id", list.id)
                put("title", list.title)
                put("sites", JSONArray(list.sites))
            }
            array.put(obj)
        }
        prefs.edit { putString("blocked_lists_json", array.toString()) }
    }
}
