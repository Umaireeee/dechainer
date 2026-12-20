package io.github.warleysr.dechainer.viewmodels

import android.content.Context
import android.content.RestrictionEntry
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.warleysr.dechainer.data.AppRepository
import io.github.warleysr.dechainer.data.DeviceOwnerRepository
import io.github.warleysr.dechainer.data.DeviceOwnerTextManager
import io.github.warleysr.dechainer.data.DeviceOwnerTexts
import rikka.shizuku.Shizuku
import rikka.shizuku.Shizuku.OnRequestPermissionResultListener
import timber.log.Timber

class DeviceOwnerViewModel : ViewModel() {

    private var shizukuPermission = mutableStateOf(
        runCatching { Shizuku.pingBinder() && DeviceOwnerRepository.checkShizukuPermission() }
            .getOrDefault(false)
    )
    private var isDeviceOwner = mutableStateOf(
        runCatching { DeviceOwnerRepository.isDeviceOwner() }.getOrDefault(false)
    )

    private val requestResultPermissionListener =
        OnRequestPermissionResultListener { requestCode: Int, grantResult: Int ->
            shizukuPermission.value = grantResult == PackageManager.PERMISSION_GRANTED
        }

    fun addShizukuListener() {
        Shizuku.addRequestPermissionResultListener(requestResultPermissionListener)
    }

    fun removeShizukuListener() {
        Shizuku.removeRequestPermissionResultListener(requestResultPermissionListener)
    }

    fun isShizukuPermissionGranted() = shizukuPermission.value

    fun isDeviceOwner() = isDeviceOwner.value

    fun refreshDeviceOwner() {
        isDeviceOwner.value = runCatching { DeviceOwnerRepository.isDeviceOwner() }.getOrDefault(false)
        shizukuPermission.value = runCatching {
            Shizuku.pingBinder() && DeviceOwnerRepository.checkShizukuPermission()
        }.getOrDefault(false)
    }

    fun isShizukuInstalled() = DeviceOwnerRepository.isShizukuInstalled()

    fun installShizuku() = DeviceOwnerRepository.installShizuku()

    fun openShizukuSetupGuide() = DeviceOwnerRepository.openShizukuSetupGuide()

    fun removeDeviceOwner() = processDeviceOwnerPrivileges(remove = true)

    fun processDeviceOwnerPrivileges(
        remove: Boolean = false,
        onComplete: ((String) -> Unit)? = null
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val output = runCatching {
                DeviceOwnerRepository.processDeviceOwnerPrivileges(remove)
            }.getOrDefault("")
            val granted = runCatching { DeviceOwnerRepository.isDeviceOwner() }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                isDeviceOwner.value = granted
                onComplete?.invoke(output)
            }
        }
    }

    fun setPrivateDNS(host: String): Int =
        if (!isDeviceOwner()) -1
        else runCatching { DeviceOwnerRepository.setPrivateDNS(host) }
            .onFailure { Timber.w(it, "Failed to set private DNS") }
            .getOrDefault(-1)

    fun getPrivateDNS(): String? =
        if (!isDeviceOwner()) null
        else runCatching { DeviceOwnerRepository.getPrivateDNS() }
            .onFailure { Timber.w(it, "Failed to read private DNS") }
            .getOrNull()

    fun getAllAccountsViaShizuku(): List<Pair<String, String>> = DeviceOwnerRepository.getAllAccountsViaShizuku()

    fun getAppNameFromAccountType(context: Context, accountType: String): String =
        DeviceOwnerRepository.getAppNameFromAccountType(context, accountType)

    fun getCurrentDeviceOwner(): Pair<String, String>? = DeviceOwnerRepository.getCurrentDeviceOwner()

    fun getExtraUsersInfo(): List<String> = DeviceOwnerRepository.getExtraUsersInfo()

    fun changeAccessibilityPermission(grant: Boolean) {
        if (!isDeviceOwner()) return
        runCatching { DeviceOwnerRepository.changeAccessibilityPermission(grant) }
            .onFailure { Timber.w(it, "Failed to change accessibility permission") }
    }

    fun getApplicationRestrictions(packageName: String): Bundle =
        if (!isDeviceOwner()) Bundle()
        else runCatching { AppRepository.getApplicationRestrictions(packageName) }
            .onFailure { Timber.w(it, "Failed to read restrictions for %s", packageName) }
            .getOrDefault(Bundle())

    fun setApplicationRestrictions(packageName: String, restrictions: Bundle, merge: Boolean = false) {
        if (!isDeviceOwner()) return
        runCatching { AppRepository.setApplicationRestrictions(packageName, restrictions, merge) }
            .onFailure { Timber.w(it, "Failed to set restrictions for %s", packageName) }
    }

    fun getAvailableRestrictions(packageName: String): List<RestrictionEntry> =
        if (!isDeviceOwner()) emptyList()
        else runCatching { AppRepository.getAvailableRestrictions(packageName) }
            .onFailure { Timber.w(it, "Failed to read available restrictions for %s", packageName) }
            .getOrDefault(emptyList())

    fun loadDeviceOwnerTexts(): DeviceOwnerTexts = DeviceOwnerTextManager.readAll()

    fun updateDeviceOwnerText(field: DeviceOwnerTextManager.Field, value: String?): Boolean =
        DeviceOwnerTextManager.updateField(field, value)

    fun resetAllDeviceOwnerTexts(): Boolean = DeviceOwnerTextManager.resetAll()
}
