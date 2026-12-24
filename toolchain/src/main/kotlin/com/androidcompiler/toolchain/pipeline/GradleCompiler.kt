package com.androidcompiler.toolchain.pipeline

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.util.Log
import com.androidcompiler.core.common.model.CompilationError
import com.androidcompiler.core.common.model.ErrorSeverity
import com.androidcompiler.toolchain.install.ToolchainInstaller
import com.androidcompiler.toolchain.registry.AndroidPlatforms
import com.androidcompiler.toolchain.registry.ToolchainRegistry
import com.androidcompiler.toolchain.sdk.AndroidSdkProvisioner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs a project's own Gradle build on the device.
 *
 * Gradle runs in one Java process (no daemon, Kotlin compiled in-process),
 * with the heap and worker count sized to the device. Our settings go in the
 * Gradle user home, which wins over the project's own `gradle.properties`, so
 * the project's files are not rewritten.
 */
@Singleton
class GradleCompiler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val registry: ToolchainRegistry,
    private val installer: ToolchainInstaller,
    private val sdk: AndroidSdkProvisioner
) {
    data class VersionOverrides(
        val gradleVersion: String? = null,
        val compileSdk: Int? = null
    )

    private val gradleUserHome: File get() = File(context.filesDir, "gradle_home")

    /**
     * @param projectDir the extracted project (on internal storage).
     * @param workDir a folder that lives as long as the project key: build
     *   outputs go here, so they survive the sources being replaced.
     * @return the produced APK / AAB files, the best one first.
     */
    suspend fun compile(
        projectDir: File,
        workDir: File,
        projectInfo: ProjectAnalyzer.ProjectInfo,
        onLog: LogCallback,
        overrides: VersionOverrides = VersionOverrides(),
        request: BuildRequest = BuildRequest()
    ): StepResult = withContext(Dispatchers.IO) {
        request.problem()?.let { return@withContext failure("Request", it) }
        val info: (String) -> Unit = { onLog(it, ErrorSeverity.INFO) }

        // 1. Tools
        if (!installer.isReady(request.jdk)) {
            info("Build tools are not installed yet; installing them now (about 100 MB, one time)")
            installer.ensureReady(request.jdk, onLog = info).onFailure {
                return@withContext failure("Setup", "Could not install the build tools: ${it.message}")
            }
        }
        installer.relink(request.jdk)
        val scan = ProjectScan.scan(projectDir)
        val toolchainJdks = scan.javaToolchains.filter { it != request.jdk && it in ToolchainRegistry.SUPPORTED_JDKS }
        for (major in toolchainJdks) {
            info("The project asks for a Java $major toolchain; installing it")
            installer.installJdk(major, onLog = info).onFailure {
                return@withContext failure("Setup", "Could not install Java $major: ${it.message}")
            }
            installer.relink(major)
        }
        scan.javaToolchains.filter { it !in ToolchainRegistry.SUPPORTED_JDKS }.forEach {
            onLog("The project asks for a Java $it toolchain, which is not available on-device " +
                "(available: ${ToolchainRegistry.SUPPORTED_JDKS}). The build may fail.", ErrorSeverity.WARNING)
        }
        val javaHome = registry.javaHomeFor(request.jdk)

        // 2. Android SDK
        val wanted = (scan.compileSdks + listOfNotNull(overrides.compileSdk?.toString(),
            projectInfo.requiredCompileSdk?.toString())).toMutableSet()
        if (wanted.isEmpty()) wanted += registry.defaultApiLevel.toString()
        for (key in wanted.toList()) {
            if (AndroidPlatforms.find(key) == null) {
                onLog("compileSdk $key is not in the list of downloadable platforms; skipping it", ErrorSeverity.WARNING)
                wanted -= key
                continue
            }
            sdk.ensurePlatform(key, onLog = info).onFailure {
                return@withContext failure("Setup", it.message ?: "Could not install Android platform $key")
            }
        }
        try {
            sdk.prepareBuildTools(scan.buildToolsVersion)
        } catch (e: Exception) {
            return@withContext failure("Setup", "Could not prepare the Android SDK folder: ${e.message}")
        }
        writeLocalProperties(projectDir)

        // 3. Gradle wrapper
        val agp = projectInfo.requiredAgpVersion ?: scan.agpVersion
        val gradleVersion = overrides.gradleVersion ?: projectInfo.requiredGradleVersion
        val wrapperJar = prepareWrapper(projectDir, gradleVersion, agp, overrides.gradleVersion != null, info)
            ?: return@withContext failure("Setup", "The Gradle wrapper is missing. Open Components and install it.")

        // 4. Settings and command
        val memory = ActivityManager.MemoryInfo().also {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
        }
        val plan = BuildSizing.plan(
            totalRamMb = memory.totalMem / (1024 * 1024),
            cores = Runtime.getRuntime().availableProcessors(),
            is64Bit = Process.is64Bit()
        )
        val tmpDir = File(context.cacheDir, "tmp").apply { mkdirs() }
        val userHome = File(context.filesDir, "home").apply { mkdirs() }
        val jvmArgs = buildList {
            add("-Xmx${plan.heapMb}m")
            if (plan.serialGc) add("-XX:+UseSerialGC")
            plan.codeCacheMb?.let { add("-XX:ReservedCodeCacheSize=${it}m") }
            add("-Dfile.encoding=UTF-8")
            add("-Djava.io.tmpdir=${tmpDir.path}")
            add("-Duser.home=${userHome.path}")
            add("-Djdk.lang.Process.launchMechanism=FORK")
        }
        writeGradleProperties(jvmArgs, plan, javaHome, toolchainJdks, wanted)

        val modulesRoot = File(workDir, "modules").apply { mkdirs() }
        val projectCache = File(workDir, "gradle-project-cache").apply { mkdirs() }
        val initScript = writeInitScript(workDir, modulesRoot, overrides.compileSdk)
        val environment = installer.toolEnvironment(request.jdk) + mapOf(
            "ANDROID_HOME" to sdk.sdkRoot.path,
            "ANDROID_USER_HOME" to File(context.filesDir, "android-user-home").apply { mkdirs() }.path,
            "GRADLE_USER_HOME" to gradleUserHome.path,
            "JAVA_TOOL_OPTIONS" to "-Djdk.lang.Process.launchMechanism=FORK " +
                "-Djava.io.tmpdir=${tmpDir.path} -Duser.home=${userHome.path}",
            "TERM" to "dumb"
        )
        val command = buildList {
            add(File(javaHome, "bin/java").path)
            // This first Java process only starts Gradle and passes its output
            // on, as gradlew does; the build runs in the process Gradle starts
            // from it with the arguments in gradle.properties. Running the build
            // in this one would need its options to equal a list that changes
            // with every Gradle version.
            addAll(LAUNCHER_JVM_ARGS)
            add("-cp"); add(wrapperJar.path)
            add("org.gradle.wrapper.GradleWrapperMain")
            addAll(request.tasks)
            add("--no-daemon")
            add("--console=plain")
            if (request.stacktrace) add("--stacktrace")
            add("--init-script"); add(initScript.path)
            add("--project-cache-dir"); add(projectCache.path)
        }
        info("Device: ${memory.totalMem / (1024 * 1024)} MB memory, " +
            "${Runtime.getRuntime().availableProcessors()} processors, " +
            "${if (Process.is64Bit()) "64" else "32"}-bit → Gradle heap ${plan.heapMb} MB, ${plan.workers} workers")
        info("Gradle ${gradleVersion ?: "(project default)"}, Android Gradle Plugin ${agp ?: "unknown"}, " +
            "compileSdk ${wanted.joinToString(", ")}, tasks: ${request.tasks.joinToString(" ")}")
        BuildDiagnostics.append(context, "command: ${command.joinToString(" ")}")

        // 5. Run, with a few targeted retries
        var run: GradleRun
        var attempt = 0
        val startedAt = System.currentTimeMillis()
        val installedDuringBuild = mutableSetOf<String>()
        var jdkRepaired = false
        var networkRetried = false
        while (true) {
            attempt++
            run = runGradle(command, projectDir, environment, onLog)
            if (run.exitCode == 0 || attempt >= MAX_ATTEMPTS) break

            val missing = run.missingPlatform?.takeIf { it !in installedDuringBuild }
            if (missing != null && AndroidPlatforms.find(missing) != null) {
                onLog("The build asked for Android platform $missing; installing it and trying again",
                    ErrorSeverity.WARNING)
                installedDuringBuild += missing
                if (sdk.ensurePlatform(missing, onLog = info).isSuccess) {
                    wanted += missing
                    writeGradleProperties(jvmArgs, plan, javaHome, toolchainJdks, wanted)
                    continue
                }
                break
            }
            if (run.jvmDidNotStart && !jdkRepaired) {
                jdkRepaired = true
                onLog("Java did not start; reinstalling it and trying again", ErrorSeverity.WARNING)
                registry.jdkPrefix(request.jdk).deleteRecursively()
                if (installer.installJdk(request.jdk, onLog = info).isSuccess) continue
                break
            }
            if (run.networkFailure && !networkRetried) {
                networkRetried = true
                onLog("A download failed during the build; trying once more in 5 seconds", ErrorSeverity.WARNING)
                delay(5_000)
                continue
            }
            break
        }

        if (run.exitCode != 0) {
            val errors = parseGradleErrors(run.errorText).ifEmpty {
                listOf(CompilationError("Gradle", ErrorSeverity.ERROR,
                    "Gradle build failed (exit code ${run.exitCode})", rawOutput = run.tail.takeLast(3000)))
            }
            return@withContext StepResult.Failure(errors)
        }
        if (run.forkedDaemon) {
            Log.w(TAG, "Gradle forked a second Java process for this build (settings mismatch)")
        }

        val artifacts = collectArtifacts(modulesRoot, projectDir, startedAt, request)
        if (artifacts.isEmpty()) {
            return@withContext failure("Gradle", "Gradle finished without errors, but these tasks produce no APK " +
                "or app bundle: ${request.tasks.joinToString(" ")}")
        }
        StepResult.Success(artifacts)
    }

    private fun failure(step: String, message: String): StepResult.Failure =
        StepResult.Failure(listOf(CompilationError(step, ErrorSeverity.ERROR, message)))

    // ── Files written before a build ─────────────────────────────────────────

    private fun writeLocalProperties(projectDir: File) {
        val file = File(projectDir, "local.properties")
        val kept = if (file.exists()) {
            file.readLines().filterNot { it.trimStart().startsWith("sdk.dir") || it.trimStart().startsWith("ndk.dir") }
        } else emptyList()
        file.writeText((kept + "sdk.dir=${sdk.sdkRoot.path}").joinToString("\n") + "\n")
    }

    /**
     * Settings in the Gradle user home win over the project's own
     * `gradle.properties`, so the heap and worker count chosen for this
     * device replace whatever the project asks for.
     */
    private fun writeGradleProperties(
        jvmArgs: List<String>,
        plan: BuildSizing.Plan,
        javaHome: File,
        extraJdks: List<Int>,
        compileSdks: Set<String>
    ) {
        gradleUserHome.mkdirs()
        val jdkPaths = (listOf(javaHome) + extraJdks.map { registry.javaHomeFor(it) }).joinToString(",") { it.path }
        File(gradleUserHome, "gradle.properties").writeText(
            """
            # Written by Android Compiler before every build. Do not edit.
            org.gradle.daemon=false
            org.gradle.jvmargs=${jvmArgs.joinToString(" ")}
            org.gradle.workers.max=${plan.workers}
            org.gradle.parallel=true
            org.gradle.caching=true
            org.gradle.configuration-cache=false
            org.gradle.vfs.watch=false
            org.gradle.java.installations.auto-detect=false
            org.gradle.java.installations.auto-download=false
            org.gradle.java.installations.paths=$jdkPaths
            kotlin.compiler.execution.strategy=in-process
            android.useAndroidX=true
            android.builder.sdkDownload=false
            android.aapt2FromMavenOverride=${registry.getAapt2Binary().path}
            android.suppressUnsupportedCompileSdk=${compileSdks.joinToString(",")}
            """.trimIndent() + "\n"
        )
    }

    /**
     * Puts every module's build folder under [modulesRoot], outside the source
     * tree, so replacing the sources for the next build keeps the outputs.
     * Gradle runs this script once for the project and once for each build
     * inside it (`buildSrc`, `includeBuild`); those get folders of their own.
     * With [compileSdk] set, it also replaces the project's compileSdk.
     */
    private fun writeInitScript(workDir: File, modulesRoot: File, compileSdk: Int?): File {
        val root = modulesRoot.path.replace("\\", "\\\\").replace("'", "\\'")
        return File(workDir, "redirect-build-dir.init.gradle").apply {
            writeText(
                """
                // Written by Android Compiler. Do not edit.
                def __acBuildRoot = new File('$root')
                def __acCompileSdk = ${compileSdk ?: "null"}
                def __acMain = gradle.parent == null
                gradle.rootProject { rp ->
                    def __base = __acMain ? __acBuildRoot : new File(__acBuildRoot, '_builds/' +
                        rp.name.replaceAll('[^A-Za-z0-9._-]', '_') + '-' +
                        Integer.toHexString(rp.projectDir.absolutePath.hashCode()))
                    rp.allprojects { proj ->
                        def __safe = (proj.path == ':' ? '_root' : proj.path.substring(1).replace(':', '~'))
                        proj.layout.buildDirectory.set(new File(__base, __safe))
                        if (__acMain && __acCompileSdk != null) {
                            proj.pluginManager.withPlugin('com.android.base') {
                                def __components = proj.extensions.findByName('androidComponents')
                                if (__components != null) {
                                    __components.finalizeDsl({ ext -> ext.compileSdk = __acCompileSdk } as org.gradle.api.Action)
                                }
                            }
                        }
                    }
                }
                """.trimIndent() + "\n"
            )
        }
    }

    /**
     * Makes sure the project has a wrapper jar and properties. A project's own
     * Gradle version is respected; it is only written when missing or overridden.
     */
    private fun prepareWrapper(
        projectDir: File,
        gradleVersion: String?,
        agpVersion: String?,
        forced: Boolean,
        info: (String) -> Unit
    ): File? {
        val wrapperDir = File(projectDir, "gradle/wrapper").apply { mkdirs() }
        val properties = File(wrapperDir, "gradle-wrapper.properties")
        if (forced || !properties.exists() || gradleVersion == null) {
            val version = gradleVersion ?: defaultGradleFor(agpVersion)
            properties.writeText(
                "distributionBase=GRADLE_USER_HOME\n" +
                    "distributionPath=wrapper/dists\n" +
                    "distributionUrl=https\\://services.gradle.org/distributions/gradle-$version-bin.zip\n" +
                    "networkTimeout=60000\n" +
                    "zipStoreBase=GRADLE_USER_HOME\n" +
                    "zipStorePath=wrapper/dists\n"
            )
            info("Using Gradle $version")
        }
        val jar = File(wrapperDir, "gradle-wrapper.jar")
        if (jar.exists() && jar.length() > 10_000) return jar
        val ours = registry.gradleWrapperJar()
        if (!ours.exists() || ours.length() < 10_000) return null
        ours.copyTo(jar, overwrite = true)
        return jar
    }

    private fun defaultGradleFor(agpVersion: String?): String {
        val parts = agpVersion?.split('.')?.mapNotNull { it.toIntOrNull() }.orEmpty()
        val major = parts.getOrNull(0) ?: return registry.defaultGradleVersion
        val minor = parts.getOrNull(1) ?: 0
        return when {
            major >= 9 -> "9.7.1"
            major == 8 && minor >= 8 -> "8.14.9"
            major == 8 -> registry.defaultGradleVersion
            else -> "7.6.6"
        }
    }

    // ── Running Gradle ───────────────────────────────────────────────────────

    private class GradleRun(
        val exitCode: Int,
        val tail: String,
        val errorText: String,
        val missingPlatform: String?,
        val jvmDidNotStart: Boolean,
        val networkFailure: Boolean,
        val forkedDaemon: Boolean
    )

    private suspend fun runGradle(
        command: List<String>,
        projectDir: File,
        environment: Map<String, String>,
        onLog: LogCallback
    ): GradleRun = coroutineScope {
        // `exec` makes Java the process we hold, so stopping the build stops Java.
        val shell = listOf("/system/bin/sh", "-c", "ulimit -n 65535 2>/dev/null; exec \"\$@\"", "sh") + command
        val builder = ProcessBuilder(shell).directory(projectDir).redirectErrorStream(true)
        builder.environment().apply {
            remove("LD_PRELOAD")
            putAll(environment)
        }
        // A cancel that arrived while the tools were being prepared stops here;
        // one that arrives later is caught by the watcher below, which starts
        // at once so that it cannot miss it.
        coroutineContext.ensureActive()
        val process = builder.start()
        process.outputStream.close()
        val killer = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                stop(process)
            }
        }

        val tail = ArrayDeque<String>()
        val errorLines = ArrayList<String>()
        var missingPlatform: String? = null
        var jvmDidNotStart = false
        var networkFailure = false
        var forkedDaemon = false
        var lines = 0
        var noise = 0
        try {
            process.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    // AAPT2 prints one of these per resource while linking; they mean nothing.
                    if (line.contains("No package ID 7f found for resource ID")) {
                        noise++
                        continue
                    }
                    lines++
                    tail.addLast(line)
                    if (tail.size > TAIL_LINES) tail.removeFirst()
                    val severity = severityOf(line)
                    if (severity == ErrorSeverity.ERROR && errorLines.size < MAX_ERROR_LINES) errorLines += line
                    PLATFORM_MISSING.find(line)?.let { missingPlatform = it.groupValues[1] }
                    if (lines <= 40 && JVM_START_FAILURES.any { line.contains(it) }) jvmDidNotStart = true
                    if (NETWORK_FAILURES.any { line.contains(it) }) networkFailure = true
                    if (line.contains("single-use Daemon process will be forked")) forkedDaemon = true
                    onLog(line, severity)
                }
            }
        } catch (_: java.io.IOException) {
            // The stream closes when the process is stopped.
        }
        val exit = process.waitFor()
        killer.cancel()
        if (noise > 0) Log.d(TAG, "dropped $noise AAPT2 notice lines")
        GradleRun(
            exitCode = exit,
            tail = tail.joinToString("\n"),
            errorText = (errorLines + tail).joinToString("\n"),
            missingPlatform = missingPlatform,
            jvmDidNotStart = jvmDidNotStart,
            networkFailure = networkFailure,
            forkedDaemon = forkedDaemon
        )
    }

    private fun severityOf(line: String): ErrorSeverity = when {
        line.startsWith("e: ") || line.contains(": error: ") || line.startsWith("FAILURE:") ||
            line.startsWith("BUILD FAILED") || line.endsWith(" FAILED") || line.startsWith("* What went wrong") ->
            ErrorSeverity.ERROR
        line.startsWith("w: ") || line.contains("warning: ") || line.startsWith("WARNING") -> ErrorSeverity.WARNING
        else -> ErrorSeverity.INFO
    }

    /** Asks the build to stop, waits briefly, then forces it; also ends helpers it started. */
    private fun stop(process: java.lang.Process) {
        if (process.isAlive) {
            process.destroy()
            try {
                if (!process.waitFor(8, TimeUnit.SECONDS)) process.destroyForcibly()
            } catch (_: InterruptedException) {
                process.destroyForcibly()
            }
        }
        killHelpers()
    }

    /**
     * Ends leftover programs of ours (AAPT2 helpers, a forked Java) after a
     * stopped build. Only processes of this app whose command line points into
     * our tool folder are touched.
     */
    fun killHelpers(): Int {
        val mine = Process.myPid()
        val marker = registry.toolchainDir.path
        var killed = 0
        File("/proc").listFiles { f -> f.isDirectory && f.name.all(Char::isDigit) }?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            if (pid == mine) return@forEach
            val commandLine = try { File(dir, "cmdline").readText() } catch (_: Exception) { return@forEach }
            if (commandLine.contains(marker)) {
                Process.killProcess(pid)
                killed++
            }
        }
        return killed
    }

    // ── Results ──────────────────────────────────────────────────────────────

    private fun collectArtifacts(
        modulesRoot: File,
        projectDir: File,
        startedAt: Long,
        request: BuildRequest
    ): List<File> {
        val all = sequenceOf(modulesRoot, projectDir).flatMap { root ->
            root.walkTopDown().maxDepth(9).onEnter { it.name != "intermediates" && it.name != "tmp" }
        }.filter { file ->
            file.isFile && (file.extension == "apk" || file.extension == "aab") &&
                file.path.contains("/outputs/") && !file.path.contains("androidTest")
        }.toList()
        if (all.isEmpty()) return emptyList()

        // Variant names asked for: assembleFreeDebug → "freedebug".
        val variants = request.tasks.mapNotNull { task ->
            val name = task.substringAfterLast(':')
            listOf("assemble", "bundle", "package").firstOrNull { name.startsWith(it) && name.length > it.length }
                ?.let { name.removePrefix(it).lowercase() }
        }
        // A task that builds every variant: assemble, bundle, build.
        val everything = request.tasks.any { it.substringAfterLast(':') in setOf("assemble", "bundle", "build") }
        // Written by this run, plus the files of the variants asked for that
        // Gradle found up to date and left alone. Files left by earlier builds
        // of other variants are not this build's result.
        val fresh = all.filter { it.lastModified() >= startedAt - 2_000 }
        val byVariant = all.filter { file ->
            // outputs/apk/free/debug → "freedebug"; assembleDebug covers every flavor's debug.
            val folder = file.parentFile?.path.orEmpty().substringAfter("/outputs/").substringAfter('/')
                .replace("/", "").lowercase()
            variants.any { folder == it || folder.endsWith(it) || folder.startsWith(it) }
        }
        var chosen = if (everything) all else (fresh + byVariant).distinct()
        if (chosen.isEmpty()) return emptyList()
        val signed = chosen.filterNot { it.name.contains("unsigned") }
        if (!request.includeUnsigned && signed.isNotEmpty()) chosen = signed
        return chosen.sortedWith(
            compareBy<File> { it.name.contains("unsigned") }.thenByDescending { it.lastModified() }
        )
    }

    private fun parseGradleErrors(output: String): List<CompilationError> {
        val errors = mutableListOf<CompilationError>()
        val raw = output.takeLast(2000)
        Regex("""e: file:///(.+?):(\d+):(\d+):? (.+)""").findAll(output).forEach { m ->
            errors.add(CompilationError("kotlinc", ErrorSeverity.ERROR, m.groupValues[4], m.groupValues[1],
                m.groupValues[2].toIntOrNull(), m.groupValues[3].toIntOrNull(), raw))
        }
        Regex("""(.+\.java):(\d+): error: (.+)""").findAll(output).forEach { m ->
            errors.add(CompilationError("javac", ErrorSeverity.ERROR, m.groupValues[3], m.groupValues[1],
                m.groupValues[2].toIntOrNull(), rawOutput = raw))
        }
        Regex("""Execution failed for task '(.+?)'\.\s*\n>\s*(.+)""").findAll(output).forEach { m ->
            errors.add(CompilationError("Gradle", ErrorSeverity.ERROR,
                "Task ${m.groupValues[1]}: ${m.groupValues[2]}", rawOutput = raw))
        }
        if (errors.isEmpty()) {
            Regex("""\* What went wrong:\s*\n(.+(?:\n> .+)?)""").find(output)?.let { m ->
                errors.add(CompilationError("Gradle", ErrorSeverity.ERROR, m.groupValues[1].trim(), rawOutput = raw))
            }
        }
        return errors.distinctBy { Triple(it.filePath, it.line, it.message) }
    }

    companion object {
        private val LAUNCHER_JVM_ARGS = listOf("-Xmx128m", "-Xss1m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1")
        private const val TAG = BuildDiagnostics.TAG
        private const val MAX_ATTEMPTS = 4
        private const val TAIL_LINES = 300
        private const val MAX_ERROR_LINES = 400

        private val PLATFORM_MISSING =
            Regex("""(?:hash string '|platforms;|Platform SDK with path: platforms;)android-([0-9.]+)""")

        /** Only looked for in the first lines of output: Java itself failing to start. */
        private val JVM_START_FAILURES = listOf(
            "Could not create the Java Virtual Machine",
            "Error occurred during initialization of VM",
            "Failed to load libjli",
            "JNI_CreateJavaVM",
            "CANNOT LINK EXECUTABLE",
            "acexec:"
        )

        private val NETWORK_FAILURES = listOf(
            "Could not GET ", "Could not HEAD ", "Read timed out", "Connection reset",
            "Connect timed out", "UnknownHostException"
        )
    }
}

/** What a project's build files say it needs. Plain text matching, no Gradle. */
object ProjectScan {
    data class Result(
        val compileSdks: Set<String>,
        val buildToolsVersion: String?,
        val javaToolchains: Set<Int>,
        val agpVersion: String?
    )

    private val COMPILE_SDK = Regex("""\bcompileSdk(?:Version)?\s*(?:=|\(|\s)\s*["']?(?:android-)?(\d{2})\b""")
    private val RELEASE = Regex("""\brelease\(\s*(\d{2})\s*\)""")
    private val MINOR = Regex("""\bminorApiLevel\s*=\s*(\d)\b""")
    private val BUILD_TOOLS = Regex("""\bbuildToolsVersion\s*(?:=|\(|\s)\s*["'](\d+\.\d+\.\d+)["']""")
    private val TOOLCHAIN = Regex("""(?:jvmToolchain\(\s*|JavaLanguageVersion\.of\(\s*)(\d{1,2})\s*\)""")
    private val AGP = Regex(
        """(?:com\.android\.tools\.build:gradle:|com\.android\.(?:application|library)["']\s*\)?\s*version\s*\(?\s*["']|\bagp\s*=\s*["'])(\d+\.\d+\.\d+)"""
    )

    fun scan(projectDir: File): Result = scanTexts(buildFiles(projectDir).map { it.readText() })

    fun scanTexts(texts: Sequence<String>): Result {
        val sdks = LinkedHashSet<String>()
        val toolchains = LinkedHashSet<Int>()
        var buildTools: String? = null
        var agp: String? = null
        for (text in texts) {
            val majors = (COMPILE_SDK.findAll(text) + RELEASE.findAll(text)).map { it.groupValues[1] }.toList()
            // `release(36) { minorApiLevel = 1 }` means platform 36.1, not 36.
            val minor = MINOR.find(text)?.groupValues?.get(1)?.takeIf { it != "0" }
            sdks += if (minor != null) majors.map { "$it.$minor" } else majors
            if (buildTools == null) buildTools = BUILD_TOOLS.find(text)?.groupValues?.get(1)
            if (agp == null) agp = AGP.find(text)?.groupValues?.get(1)
            TOOLCHAIN.findAll(text).forEach { m -> m.groupValues[1].toIntOrNull()?.let { toolchains += it } }
        }
        return Result(sdks, buildTools, toolchains, agp)
    }

    private fun buildFiles(projectDir: File): Sequence<File> =
        projectDir.walkTopDown().maxDepth(7)
            .onEnter { dir ->
                dir.name !in SKIPPED_DIRS && !(dir.name == "src" && !dir.path.contains("build-logic") &&
                    !dir.path.contains("buildSrc"))
            }
            .filter { file ->
                file.isFile && file.length() < 512_000 && (
                    file.name.endsWith(".gradle") || file.name.endsWith(".gradle.kts") ||
                        file.name.endsWith(".versions.toml") ||
                        (file.extension == "kt" && (file.path.contains("build-logic") || file.path.contains("buildSrc")))
                    )
            }

    private val SKIPPED_DIRS = setOf("build", ".gradle", ".git", ".idea", "node_modules", "ios", "docs")
}
