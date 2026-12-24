package com.androidcompiler.toolchain.update

import com.androidcompiler.core.common.model.ToolchainComponent
import com.androidcompiler.toolchain.install.ToolchainInstaller
import com.androidcompiler.toolchain.registry.ToolchainRegistry
import com.androidcompiler.toolchain.termux.TermuxPackageInstaller
import javax.inject.Inject
import javax.inject.Singleton

data class UpdateInfo(
    val componentId: String,
    val displayName: String,
    val currentVersion: String,
    val latestVersion: String?,
    val hasUpdate: Boolean,
    val updatedComponent: ToolchainComponent? = null
)

/**
 * Compares the installed Java Development Kit (JDK) and AAPT2 (Android Asset
 * Packaging Tool 2) with the newest packages in the Termux repository. An
 * update reinstalls the tool. If that fails, the tool is installed again the
 * next time a build starts or from the Components screen.
 */
@Singleton
class ComponentUpdateChecker @Inject constructor(
    private val registry: ToolchainRegistry,
    private val termux: TermuxPackageInstaller,
    private val installer: ToolchainInstaller
) {
    private val packages = mapOf("jdk" to "openjdk-${ToolchainRegistry.DEFAULT_JDK}", "aapt2" to "aapt2")

    suspend fun checkAll(): List<UpdateInfo> {
        val index = termux.loadIndex(forceRefresh = true)
        return registry.getComponents().mapNotNull { component ->
            val packageName = packages[component.id] ?: return@mapNotNull null
            val installed = registry.getInstalledVersion(component.id) ?: return@mapNotNull null
            val latest = index[packageName]?.version
            UpdateInfo(
                componentId = component.id,
                displayName = component.displayName,
                currentVersion = installed,
                latestVersion = latest,
                hasUpdate = latest != null && latest != installed,
                updatedComponent = component
            )
        }
    }

    suspend fun applyUpdate(updateInfo: UpdateInfo, onProgress: (Float) -> Unit): Result<Unit> =
        when (updateInfo.componentId) {
            "jdk" -> installer.installJdk(ToolchainRegistry.DEFAULT_JDK, onProgress, force = true).map { }
            "aapt2" -> installer.installAapt2(onProgress, force = true).map { }
            else -> Result.failure(IllegalArgumentException("Nothing to update for ${updateInfo.componentId}"))
        }

    suspend fun applyAllUpdates(
        updates: List<UpdateInfo>,
        onComponentProgress: (componentId: String, progress: Float) -> Unit,
        onComponentComplete: (componentId: String, success: Boolean, error: String?) -> Unit
    ) {
        for (update in updates.filter { it.hasUpdate }) {
            val result = applyUpdate(update) { onComponentProgress(update.componentId, it) }
            onComponentComplete(update.componentId, result.isSuccess, result.exceptionOrNull()?.message)
        }
    }
}
