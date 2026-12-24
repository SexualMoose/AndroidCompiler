package com.androidcompiler.feature.settings.ui

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.androidcompiler.core.common.model.AppSettings
import com.androidcompiler.core.common.model.CoreType
import com.androidcompiler.core.common.model.NetworkType
import com.androidcompiler.core.common.model.ThemeMode
import com.androidcompiler.core.common.util.ErrorLog
import com.androidcompiler.core.data.repository.SettingsRepository
import android.app.ActivityManager
import android.content.Intent
import android.os.PowerManager
import android.os.Process
import com.androidcompiler.toolchain.pipeline.BuildSizing
import com.androidcompiler.toolchain.update.ComponentUpdateChecker
import com.androidcompiler.toolchain.update.UpdateInfo
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val updateChecker: ComponentUpdateChecker
) : ViewModel() {

    val settings: StateFlow<AppSettings> = settingsRepository.settings
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = AppSettings()
        )

    private val _updateResults = MutableStateFlow<List<UpdateInfo>>(emptyList())
    val updateResults: StateFlow<List<UpdateInfo>> = _updateResults.asStateFlow()

    private val _isCheckingUpdates = MutableStateFlow(false)
    val isCheckingUpdates: StateFlow<Boolean> = _isCheckingUpdates.asStateFlow()

    private val _updateMessage = MutableStateFlow<String?>(null)
    val updateMessage: StateFlow<String?> = _updateMessage.asStateFlow()

    private val _isApplyingUpdates = MutableStateFlow(false)
    val isApplyingUpdates: StateFlow<Boolean> = _isApplyingUpdates.asStateFlow()

    private val _backgroundBuildsAllowed = MutableStateFlow(readBackgroundAllowed())
    /** True when Android lets a build start while the app is closed (battery optimisation is off for it). */
    val backgroundBuildsAllowed: StateFlow<Boolean> = _backgroundBuildsAllowed.asStateFlow()

    val versionName: String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    } catch (_: Exception) { "?" }

    /** One line saying what a build gets on this device. */
    val deviceSummary: String = run {
        val memory = ActivityManager.MemoryInfo().also {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
        }
        val ramMb = memory.totalMem / (1024 * 1024)
        val cores = Runtime.getRuntime().availableProcessors()
        val plan = BuildSizing.plan(ramMb, cores, Process.is64Bit())
        "$ramMb MB memory, $cores processors, ${if (Process.is64Bit()) 64 else 32}-bit: " +
            "builds get ${plan.heapMb} MB and ${plan.workers} parallel worker${if (plan.workers == 1) "" else "s"}"
    }

    private fun readBackgroundAllowed(): Boolean =
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .isIgnoringBatteryOptimizations(context.packageName)

    fun refreshBackgroundBuilds() {
        _backgroundBuildsAllowed.value = readBackgroundAllowed()
    }

    fun setRemoteBuildsEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setRemoteBuildsEnabled(enabled) }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsRepository.setThemeMode(mode) }
    }

    fun setCoreTypes(types: Set<CoreType>) {
        viewModelScope.launch { settingsRepository.setCoreTypes(types) }
    }

    fun setNetworkTypes(types: Set<NetworkType>) {
        viewModelScope.launch { settingsRepository.setNetworkTypes(types) }
    }

    fun setDefaultInputFolder(uri: Uri) {
        keepAccess(uri, write = false)
        viewModelScope.launch { settingsRepository.setDefaultInputFolder(uri.toString()) }
    }

    fun setDefaultOutputFolder(uri: Uri) {
        keepAccess(uri, write = true)
        viewModelScope.launch { settingsRepository.setDefaultOutputFolder(uri.toString()) }
    }

    /** Without this Android forgets the folder permission when the app restarts. */
    private fun keepAccess(uri: Uri, write: Boolean) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            (if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        try {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (e: Exception) {
            ErrorLog.error("Settings", "keeping access to the chosen folder failed", e)
        }
    }

    fun setIncrementalFileNames(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setIncrementalFileNames(enabled) }
    }

    fun checkForUpdates() {
        _isCheckingUpdates.value = true
        _updateMessage.value = null
        viewModelScope.launch {
            try {
                val results = updateChecker.checkAll()
                _updateResults.value = results
                val updatesAvailable = results.count { it.hasUpdate }
                _updateMessage.value = if (updatesAvailable > 0) {
                    "$updatesAvailable update(s) available"
                } else {
                    "All components are up to date"
                }
            } catch (e: Exception) {
                ErrorLog.error("Updates", "update check failed", e)
                _updateMessage.value = "Update check failed: ${e.message}"
            } finally {
                _isCheckingUpdates.value = false
            }
        }
    }

    fun applyAllUpdates() {
        val updates = _updateResults.value.filter { it.hasUpdate }
        if (updates.isEmpty()) return

        _isApplyingUpdates.value = true
        _updateMessage.value = "Updating ${updates.size} component(s)..."
        viewModelScope.launch {
            var successCount = 0
            var failCount = 0
            updateChecker.applyAllUpdates(
                updates = updates,
                onComponentProgress = { id, progress ->
                    val name = updates.find { it.componentId == id }?.displayName ?: id
                    _updateMessage.value = "Updating $name... ${(progress * 100).toInt()}%"
                },
                onComponentComplete = { id, success, error ->
                    if (success) successCount++ else failCount++
                }
            )
            _updateMessage.value = if (failCount == 0) {
                "$successCount component(s) updated successfully"
            } else {
                "$successCount updated, $failCount failed"
            }
            // Re-check to clear the update flags
            _updateResults.value = _updateResults.value.map {
                if (it.hasUpdate) it.copy(hasUpdate = false) else it
            }
            _isApplyingUpdates.value = false
        }
    }

    fun applySingleUpdate(componentId: String) {
        val update = _updateResults.value.find { it.componentId == componentId && it.hasUpdate }
            ?: return

        _isApplyingUpdates.value = true
        _updateMessage.value = "Updating ${update.displayName}..."
        viewModelScope.launch {
            val result = updateChecker.applyUpdate(update) { progress ->
                _updateMessage.value = "Updating ${update.displayName}... ${(progress * 100).toInt()}%"
            }
            if (result.isSuccess) {
                _updateMessage.value = "${update.displayName} updated to ${update.latestVersion}"
                _updateResults.value = _updateResults.value.map {
                    if (it.componentId == componentId) it.copy(hasUpdate = false) else it
                }
            } else {
                _updateMessage.value = "Failed to update ${update.displayName}: ${result.exceptionOrNull()?.message}"
            }
            _isApplyingUpdates.value = false
        }
    }
}
