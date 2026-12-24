package com.androidcompiler.toolchain.install

import android.content.Context
import android.util.Log
import com.androidcompiler.core.common.util.ErrorLog
import com.androidcompiler.network.ChunkedDownloader
import com.androidcompiler.toolchain.registry.ToolchainRegistry
import com.androidcompiler.toolchain.termux.DebExtractor
import com.androidcompiler.toolchain.termux.TermuxPackageInstaller
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Installs and checks the tools a Gradle build needs on the device: the JDK,
 * AAPT2 and the Gradle wrapper. Every install ends with a real run of the tool
 * (`java -version`, `aapt2 version`); only then is it marked installed, so a
 * broken download can never look ready.
 */
@Singleton
class ToolchainInstaller @Inject constructor(
    @ApplicationContext private val context: Context,
    private val registry: ToolchainRegistry,
    private val termux: TermuxPackageInstaller,
    private val downloader: ChunkedDownloader
) {
    private val installLock = Mutex()
    private val wrapperLock = Mutex()
    private val buildsUsingTools = AtomicInteger(0)

    /** A build calls this while it runs, so a tool update cannot replace the tools under it. */
    fun beginUse() { buildsUsingTools.incrementAndGet() }
    fun endUse() { buildsUsingTools.decrementAndGet() }

    private fun refuseUpdateWhileBuilding(force: Boolean) {
        if (force && buildsUsingTools.get() > 0) {
            throw IOException("A build is running. Update the tools when it has finished.")
        }
    }

    /** Null when this device's CPU type has no Termux packages (so it cannot build). */
    val unsupportedReason: String?
        get() = when {
            termux.arch == null -> "This device's processor type (${termux.abi}) is not supported."
            termux.launcher() == null -> "This build of the app has no launcher for ${termux.abi}."
            else -> null
        }

    // ── JDK ──────────────────────────────────────────────────────────────────

    fun javaHome(major: Int = ToolchainRegistry.DEFAULT_JDK): File? =
        registry.javaHomeFor(major).takeIf { registry.isJdkReady(major) }

    suspend fun installJdk(
        major: Int = ToolchainRegistry.DEFAULT_JDK,
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {},
        force: Boolean = false
    ): Result<File> = guarded("JDK $major", onLog) { log ->
        require(major in ToolchainRegistry.SUPPORTED_JDKS) { "Unsupported JDK version: $major" }
        refuseUpdateWhileBuilding(force)
        if (!force && registry.isJdkReady(major) && smokeTestJdk(major) != null) {
            return@guarded registry.javaHomeFor(major)
        }
        val prefix = registry.jdkPrefix(major)
        log("Installing OpenJDK $major for ${termux.arch} into ${prefix.name}")
        val installed = termux.install(
            roots = listOf("openjdk-$major", "libc++"),
            prefix = prefix,
            // The old copy goes only once every package is downloaded and checked.
            beforeUnpack = { prefix.deleteRecursively() },
            exclude = JDK_EXCLUDED_PACKAGES,
            skip = { rel -> JDK_SKIPPED_PATHS.any { rel.contains(it) } },
            onProgress = onProgress,
            onLog = log
        )
        val home = registry.javaHomeFor(major)
        fixCaCerts(prefix, home)
        val linked = termux.linkPrograms(File(home, "bin"))
        if (linked <= 0) throw IOException("The JDK package has no programs (linked=$linked)")
        val version = smokeTestJdk(major)
            ?: throw IOException("The installed JDK does not start on this device. See the log.")
        val packaged = installed.firstOrNull { it.name == "openjdk-$major" }?.version ?: version
        registry.markInstalled(prefix, packaged)
        registry.saveInstalledVersion(if (major == ToolchainRegistry.DEFAULT_JDK) "jdk" else "jdk$major", packaged)
        log("OpenJDK $packaged is ready ($linked tools)")
        onProgress(1f)
        home
    }

    /**
     * Runs `java -version`. Returns the version string, or null when the JDK
     * does not start. Also re-creates the program links first, which an app
     * update breaks (the native library folder moves).
     */
    fun smokeTestJdk(major: Int = ToolchainRegistry.DEFAULT_JDK): String? {
        val home = registry.javaHomeFor(major)
        val bin = File(home, "bin")
        if (!File(bin, "java" + TermuxPackageInstaller.REAL_SUFFIX).exists()) return null
        return try {
            termux.linkPrograms(bin)
            val result = runTool(listOf(File(bin, "java").path, "-version"), toolEnvironment(major), 60)
            val match = Regex("""version "([^"]+)"""").find(result.output)
            if (result.exitCode == 0 && match != null) match.groupValues[1] else {
                Log.w(TAG, "java -version failed (exit ${result.exitCode}): ${result.output.take(2000)}")
                ErrorLog.error("Toolchain", "the installed JDK did not start", null)
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "java -version could not run", e)
            null
        }
    }

    /**
     * The Termux JDK's trusted-certificate file is a symlink to an absolute
     * Termux path. Put the real file (from the ca-certificates-java package) in
     * its place, or every HTTPS download made by Gradle would fail.
     */
    private fun fixCaCerts(prefix: File, home: File) {
        val real = File(prefix, "etc/tls/certs/java/cacerts")
        val target = File(home, "lib/security/cacerts")
        if (!real.exists() || real.length() == 0L) {
            throw IOException("The Java certificate store is missing from the package set")
        }
        DebExtractor.removeExisting(target)
        target.parentFile?.mkdirs()
        real.copyTo(target, overwrite = true)
    }

    // ── AAPT2 ────────────────────────────────────────────────────────────────

    suspend fun installAapt2(
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {},
        force: Boolean = false
    ): Result<File> = guarded("AAPT2", onLog) { log ->
        if (!force && registry.isAapt2Ready() && smokeTestAapt2() != null) return@guarded registry.getAapt2Binary()
        refuseUpdateWhileBuilding(force)
        val prefix = registry.aapt2Prefix()
        val installed = termux.install(
            roots = listOf("aapt2"),
            prefix = prefix,
            beforeUnpack = { prefix.deleteRecursively() },
            skip = { rel -> rel.startsWith("include/") || rel.startsWith("share/") },
            onProgress = onProgress,
            onLog = log
        )
        if (termux.linkPrograms(File(prefix, "bin")) <= 0) throw IOException("The AAPT2 package has no program")
        val version = smokeTestAapt2()
            ?: throw IOException("The installed AAPT2 does not start on this device. See the log.")
        val packaged = installed.firstOrNull { it.name == "aapt2" }?.version ?: version
        registry.markInstalled(prefix, packaged)
        registry.saveInstalledVersion("aapt2", packaged)
        log("AAPT2 $packaged is ready ($version)")
        onProgress(1f)
        registry.getAapt2Binary()
    }

    fun smokeTestAapt2(): String? {
        val bin = File(registry.aapt2Prefix(), "bin")
        if (!File(bin, "aapt2" + TermuxPackageInstaller.REAL_SUFFIX).exists()) return null
        return try {
            termux.linkPrograms(bin)
            val result = runTool(listOf(File(bin, "aapt2").path, "version"), toolEnvironment(), 30)
            if (result.exitCode == 0 && result.output.contains("Android Asset Packaging Tool")) {
                result.output.lineSequence().first { it.isNotBlank() }.trim()
            } else {
                Log.w(TAG, "aapt2 version failed (exit ${result.exitCode}): ${result.output.take(2000)}")
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "aapt2 could not run", e)
            null
        }
    }

    // ── Gradle wrapper ───────────────────────────────────────────────────────

    /** The small jar that downloads and starts Gradle. Same jar works for every Gradle version. */
    suspend fun installGradleWrapper(onProgress: (Float) -> Unit = {}): Result<File> = withContext(Dispatchers.IO) {
        wrapperLock.withLock {
            val target = registry.gradleWrapperJar()
            if (isValidJar(target)) return@withLock Result.success(target)
            var last: Throwable? = null
            for ((url, sha256) in ToolchainRegistry.GRADLE_WRAPPERS) {
                val result = downloader.download(url, target, expectedSha256 = sha256) { got, total ->
                    if (total > 0) onProgress(got.toFloat() / total)
                }
                if (result.isSuccess && isValidJar(target)) {
                    registry.saveInstalledVersion("gradle-wrapper", ToolchainRegistry.GRADLE_WRAPPER_VERSION)
                    return@withLock Result.success(target)
                }
                target.delete()
                last = result.exceptionOrNull() ?: IOException("Downloaded wrapper is not the published jar")
            }
            Result.failure(last ?: IOException("Could not download the Gradle wrapper"))
        }
    }

    /** True only for a wrapper jar whose SHA-256 is one Gradle published (a copy from an older app version is replaced). */
    private fun isValidJar(file: File): Boolean {
        if (!file.exists() || file.length() < 10_000 || file.length() > 1_000_000) return false
        return try {
            val sha = ChunkedDownloader.sha256(file)
            ToolchainRegistry.GRADLE_WRAPPERS.any { it.second.equals(sha, ignoreCase = true) }
        } catch (_: Exception) {
            false
        }
    }

    // ── Everything a build needs ─────────────────────────────────────────────

    fun isReady(major: Int = ToolchainRegistry.DEFAULT_JDK): Boolean =
        unsupportedReason == null && registry.isJdkReady(major) && registry.isAapt2Ready() &&
            isValidJar(registry.gradleWrapperJar())

    /** Installs whatever is missing. [onProgress] runs 0..1 over the whole set. */
    suspend fun ensureReady(
        major: Int = ToolchainRegistry.DEFAULT_JDK,
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {}
    ): Result<Unit> {
        unsupportedReason?.let { return Result.failure(IOException(it)) }
        installGradleWrapper().onFailure { return Result.failure(it) }
        installAapt2({ onProgress(0.02f + it * 0.06f) }, onLog).onFailure { return Result.failure(it) }
        installJdk(major, { onProgress(0.08f + it * 0.92f) }, onLog).onFailure { return Result.failure(it) }
        onProgress(1f)
        return Result.success(Unit)
    }

    /** Re-creates the program links (cheap). Call before every build. */
    fun relink(major: Int = ToolchainRegistry.DEFAULT_JDK) {
        termux.linkPrograms(File(registry.javaHomeFor(major), "bin"))
        termux.linkPrograms(File(registry.aapt2Prefix(), "bin"))
    }

    // ── Running tools ────────────────────────────────────────────────────────

    /**
     * Environment for running an installed tool. LD_LIBRARY_PATH deliberately
     * has no `lib/server` entry: the Java launcher would otherwise re-exec
     * itself through `/proc/self/exe`, which is the system linker here.
     */
    fun toolEnvironment(major: Int = ToolchainRegistry.DEFAULT_JDK): Map<String, String> {
        val jdkPrefix = registry.jdkPrefix(major)
        val home = registry.javaHomeFor(major)
        val tmp = File(context.cacheDir, "tmp").apply { mkdirs() }
        val userHome = File(context.filesDir, "home").apply { mkdirs() }
        return mapOf(
            "JAVA_HOME" to home.path,
            "LD_LIBRARY_PATH" to listOf(
                File(home, "lib").path,
                File(jdkPrefix, "lib").path,
                File(registry.aapt2Prefix(), "lib").path
            ).joinToString(":"),
            "PATH" to "${home.path}/bin:/system/bin",
            "TMPDIR" to tmp.path,
            "HOME" to userHome.path
        )
    }

    data class ToolResult(val exitCode: Int, val output: String)

    fun runTool(command: List<String>, environment: Map<String, String>, timeoutSeconds: Long): ToolResult {
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        builder.environment().apply {
            remove("LD_PRELOAD")
            putAll(environment)
        }
        val process = builder.start()
        process.outputStream.close()
        val output = StringBuilder()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().use { r ->
                    val chunk = CharArray(4096)
                    while (true) {
                        val n = r.read(chunk)
                        if (n < 0) break
                        if (output.length < 200_000) output.append(chunk, 0, n)
                    }
                }
            } catch (_: Exception) { }
        }.apply { isDaemon = true; start() }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(2000)
            return ToolResult(-2, output.toString() + "\n(timed out after ${timeoutSeconds}s)")
        }
        reader.join(5000)
        return ToolResult(process.exitValue(), output.toString())
    }

    private suspend fun <T> guarded(
        what: String,
        onLog: (String) -> Unit,
        block: suspend ((String) -> Unit) -> T
    ): Result<T> = withContext(Dispatchers.IO) {
        val log: (String) -> Unit = { message ->
            Log.i(TAG, "[install] $message")
            onLog(message)
        }
        unsupportedReason?.let { return@withContext Result.failure(IOException(it)) }
        installLock.withLock {
            try {
                Result.success(block(log))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorLog.error("Toolchain", "installing $what failed", e)
                log("Installing $what failed: ${e.message}")
                Result.failure(e)
            }
        }
    }

    companion object {
        private const val TAG = "ACBuild"

        /**
         * Left out of the JDK's dependency tree: sound and display libraries
         * (about 9 MB of downloads) that a command-line build never loads.
         */
        val JDK_EXCLUDED_PACKAGES = setOf("alsa-plugins", "alsa-lib", "pulseaudio", "libx11")

        /** Parts of the JDK package that a build never reads. */
        val JDK_SKIPPED_PATHS = listOf("/demo/", "/man/", "/include/", "share/doc/", "share/man/")
    }
}
