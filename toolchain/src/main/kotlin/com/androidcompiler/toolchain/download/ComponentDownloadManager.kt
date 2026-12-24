package com.androidcompiler.toolchain.download

import com.androidcompiler.core.common.model.ToolchainComponent
import com.androidcompiler.toolchain.install.ToolchainInstaller
import com.androidcompiler.toolchain.registry.ToolchainRegistry
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Installs the build tools shown on the Components and Setup screens. */
@Singleton
class ComponentDownloadManager @Inject constructor(
    private val registry: ToolchainRegistry,
    private val installer: ToolchainInstaller
) {
    suspend fun downloadComponent(
        component: ToolchainComponent,
        onProgress: (Float) -> Unit
    ): Result<File> = when (component.id) {
        "jdk" -> installer.installJdk(ToolchainRegistry.DEFAULT_JDK, onProgress)
        "aapt2" -> installer.installAapt2(onProgress)
        "gradle-wrapper" -> installer.installGradleWrapper(onProgress)
        else -> Result.failure(IllegalArgumentException("Unknown component: ${component.id}"))
    }

    /** Installs everything that is missing, one component after the other. */
    suspend fun downloadAll(
        onComponentProgress: (componentId: String, progress: Float) -> Unit,
        onComponentComplete: (componentId: String, success: Boolean, error: String?) -> Unit
    ) {
        for (component in registry.getComponents()) {
            val result = downloadComponent(component) { onComponentProgress(component.id, it) }
            onComponentComplete(component.id, result.isSuccess, result.exceptionOrNull()?.message)
        }
    }
}
