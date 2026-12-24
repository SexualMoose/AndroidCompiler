package com.androidcompiler.toolchain.registry

import android.content.Context
import com.androidcompiler.core.common.model.ComponentStatus
import com.androidcompiler.core.common.model.ComponentType
import com.androidcompiler.core.common.model.DownloadSource
import com.androidcompiler.core.common.model.ToolchainComponent
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ToolchainRegistry @Inject constructor(
    @ApplicationContext private val context: Context
) {
    val toolchainDir: File
        get() = File(context.filesDir, "toolchain").apply { mkdirs() }

    /** The downloads a Gradle build needs. Shown on the Components screen. */
    fun getComponents(): List<ToolchainComponent> = listOf(
        ToolchainComponent(
            id = "jdk",
            displayName = "OpenJDK 17 (Java Development Kit)",
            version = getInstalledVersion("jdk") ?: "17",
            sizeBytes = 98_000_000,
            type = ComponentType.JDK_ARCHIVE,
            sources = listOf(DownloadSource("https://packages.termux.dev/apt/termux-main", "Termux", 1)),
            sha256 = "",   // every package is checked against the Termux package index
            installPath = "jdk17"
        ),
        ToolchainComponent(
            id = "aapt2",
            displayName = "AAPT2 (Android Asset Packaging Tool 2)",
            version = getInstalledVersion("aapt2") ?: "latest",
            sizeBytes = 4_700_000,
            type = ComponentType.NATIVE_BINARY,
            sources = listOf(DownloadSource("https://packages.termux.dev/apt/termux-main", "Termux", 1)),
            sha256 = "",
            installPath = "aapt2-prefix/bin/aapt2"
        ),
        ToolchainComponent(
            id = "gradle-wrapper",
            displayName = "Gradle Wrapper",
            version = GRADLE_WRAPPER_VERSION,
            sizeBytes = 43_583,
            type = ComponentType.JAR,
            sources = GRADLE_WRAPPER_URLS.mapIndexed { i, url -> DownloadSource(url, "GitHub", i + 1) },
            sha256 = "",
            installPath = "gradle-wrapper.jar"
        )
    )

    fun getComponentFile(component: ToolchainComponent): File =
        File(toolchainDir, component.installPath)

    fun getComponentStatus(component: ToolchainComponent): ComponentStatus {
        val installed = when (component.id) {
            "jdk" -> isJdkReady(DEFAULT_JDK)
            "aapt2" -> isAapt2Ready()
            else -> getComponentFile(component).let { it.exists() && it.length() > 0 }
        }
        return if (installed) ComponentStatus.Installed else ComponentStatus.NotInstalled
    }

    /** True when everything a Gradle build needs is installed. */
    fun isAllInstalled(): Boolean =
        getComponents().all { getComponentStatus(it) is ComponentStatus.Installed }

    /**
     * Removes downloads that app versions before 1.2.0 made for the removed
     * single-file compile path (about 100 MB), and their old build cache.
     */
    fun removeLegacyFiles(): Long {
        var freed = 0L
        val legacy = LEGACY_FILES.map { File(toolchainDir, it) } +
            File(context.filesDir, "build-workspace")
        for (file in legacy) {
            if (!file.exists()) continue
            freed += file.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
            file.deleteRecursively()
        }
        return freed
    }

    // ── JDK and AAPT2 (installed from Termux packages) ───────────────────────

    /** The install folder ("prefix") of a JDK; the JDK itself is at [javaHomeFor]. */
    fun jdkPrefix(major: Int = DEFAULT_JDK): File = File(toolchainDir, "jdk$major")

    fun javaHomeFor(major: Int = DEFAULT_JDK): File =
        File(jdkPrefix(major), "lib/jvm/java-$major-openjdk")

    fun isJdkReady(major: Int = DEFAULT_JDK): Boolean =
        installMarker(jdkPrefix(major)).exists() && File(javaHomeFor(major), "bin/java.real").exists()

    fun aapt2Prefix(): File = File(toolchainDir, "aapt2-prefix")

    fun isAapt2Ready(): Boolean =
        installMarker(aapt2Prefix()).exists() && File(aapt2Prefix(), "bin/aapt2.real").exists()

    /**
     * Written last, after the installed tool has been run successfully. Installs
     * from app versions before 1.2.0 have no marker and are replaced: their
     * programs were links to version-locked launchers the APK no longer ships.
     */
    private fun installMarker(prefix: File): File = File(prefix, ".ac-installed")

    fun markInstalled(prefix: File, version: String) {
        installMarker(prefix).writeText("layout=$INSTALL_LAYOUT\nversion=$version\n")
    }

    fun getJdkDir(): File = jdkPrefix(DEFAULT_JDK)

    fun getJavaHome(): File? = javaHomeFor(DEFAULT_JDK).takeIf { isJdkReady(DEFAULT_JDK) }

    // --- Installed version tracking ---
    private val versionsFile: File
        get() = File(toolchainDir, "installed_versions.properties")

    fun getInstalledVersion(componentId: String): String? {
        if (!versionsFile.exists()) return null
        val props = java.util.Properties()
        try {
            versionsFile.inputStream().use { props.load(it) }
        } catch (_: Exception) { return null }
        return props.getProperty(componentId)
    }

    @Synchronized
    fun saveInstalledVersion(componentId: String, version: String) {
        val props = java.util.Properties()
        try {
            if (versionsFile.exists()) versionsFile.inputStream().use { props.load(it) }
        } catch (_: Exception) { }
        props.setProperty(componentId, version)
        try {
            versionsFile.outputStream().use { props.store(it, "Installed toolchain component versions") }
        } catch (_: Exception) { }
    }

    fun getAapt2Binary(): File = File(aapt2Prefix(), "bin/aapt2")
    fun getAapt2LibDir(): File = File(aapt2Prefix(), "lib")
    fun gradleWrapperJar(): File = File(toolchainDir, "gradle-wrapper.jar")

    // ── Versions offered in the app ──────────────────────────────────────────

    /** Android API levels a project may compile against (the platform is downloaded on first use). */
    val supportedApiLevels: List<Int> = AndroidPlatforms.intLevels()

    /** Gradle versions offered as an override. A project's own version is used as it is. */
    val supportedGradleVersions: List<String> = listOf(
        "7.6.6", "8.0.2", "8.2.1", "8.4", "8.5", "8.7", "8.9", "8.10.2", "8.11.1", "8.13", "8.14.9",
        "9.0.0", "9.1.0", "9.2.1", "9.3.1", "9.4.1", "9.5.1", "9.6.1", "9.7.1", "9.8.2", "9.9.4"
    )

    /** Used when a project names no Gradle version. */
    val defaultGradleVersion: String = "8.11.1"

    /** Used when a project names no compileSdk. */
    val defaultApiLevel: Int = 35

    companion object {
        const val DEFAULT_JDK = 17
        val SUPPORTED_JDKS = listOf(17, 21)
        const val INSTALL_LAYOUT = 2
        const val GRADLE_WRAPPER_VERSION = "8.11.1"
        private val LEGACY_FILES = listOf(
            "ecj.jar", "kotlin-compiler-embeddable.jar", "kotlin-stdlib.jar", "kotlin-script-runtime.jar",
            "r8.jar", "android.jar", "android-jars", "gradle-wrappers", "gradle-dists"
        )
        /**
         * Where the wrapper jar comes from, with the SHA-256 Gradle publishes for
         * it (services.gradle.org/distributions/gradle-<version>-wrapper.jar.sha256).
         */
        val GRADLE_WRAPPERS = listOf(
            "https://raw.githubusercontent.com/gradle/gradle/v8.11.1/gradle/wrapper/gradle-wrapper.jar" to
                "2db75c40782f5e8ba1fc278a5574bab070adccb2d21ca5a6e5ed840888448046",
            "https://raw.githubusercontent.com/gradle/gradle/v8.13.0/gradle/wrapper/gradle-wrapper.jar" to
                "81a82aaea5abcc8ff68b3dfcb58b3c3c429378efd98e7433460610fecd7ae45f"
        )
        val GRADLE_WRAPPER_URLS = GRADLE_WRAPPERS.map { it.first }
    }
}
