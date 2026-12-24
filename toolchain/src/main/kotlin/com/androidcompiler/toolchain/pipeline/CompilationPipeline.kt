package com.androidcompiler.toolchain.pipeline

import android.content.Context
import android.util.Log
import com.androidcompiler.core.common.model.CompilationError
import com.androidcompiler.core.common.model.CompilationStep
import com.androidcompiler.core.common.model.ErrorSeverity
import com.androidcompiler.core.common.util.ErrorLog
import com.androidcompiler.toolchain.compute.PerformanceHintHelper
import com.androidcompiler.toolchain.install.ToolchainInstaller
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

sealed interface CompilationResult {
    /** @param artifacts every produced APK / app bundle, [apkFile] first. */
    data class Success(val apkFile: File, val artifacts: List<File> = listOf(apkFile)) : CompilationResult
    data class Failure(val errors: List<CompilationError>, val step: CompilationStep) : CompilationResult
}

typealias ProgressCallback = (step: CompilationStep, progress: Float) -> Unit
typealias LogCallback = (message: String, severity: ErrorSeverity) -> Unit

/**
 * One build, from a project ZIP to APK files: unpack, check, run Gradle, copy
 * the results out. Only one build may run at a time (see BuildJobManager).
 */
@Singleton
class CompilationPipeline @Inject constructor(
    @ApplicationContext private val context: Context,
    private val projectExtractor: ProjectExtractor,
    private val projectAnalyzer: ProjectAnalyzer,
    private val gradleCompiler: GradleCompiler,
    private val installer: ToolchainInstaller,
    private val performanceHintHelper: PerformanceHintHelper
) {
    fun isToolchainReady(): Boolean = installer.isReady()

    /** Where each project key keeps its sources and build outputs. */
    private val workRoot: File get() = File(context.filesDir, "work")

    /**
     * @param artifactsDir the produced files are copied here (it is created).
     * @param userOutputDir also copy the main APK here, if the request asks for it.
     */
    suspend fun compile(
        zipPath: String,
        artifactsDir: File,
        userOutputDir: File? = null,
        incrementalFileNames: Boolean = false,
        overrides: GradleCompiler.VersionOverrides = GradleCompiler.VersionOverrides(),
        request: BuildRequest = BuildRequest(),
        onProgress: ProgressCallback,
        onLog: LogCallback
    ): CompilationResult = withContext(Dispatchers.Default) {
        BuildDiagnostics.beginSession(context, "Build: ${File(zipPath).name}")
        val log: LogCallback = { message, severity ->
            when (severity) {
                ErrorSeverity.ERROR -> Log.e(BuildDiagnostics.TAG, message)
                ErrorSeverity.WARNING -> Log.w(BuildDiagnostics.TAG, message)
                else -> Log.i(BuildDiagnostics.TAG, message)
            }
            BuildDiagnostics.append(context, "[$severity] $message")
            onLog(message, severity)
        }
        request.problem()?.let { return@withContext fail(log, "Request", it, CompilationStep.EXTRACTING) }

        // Without a key the build gets a work folder of its own (named after the
        // job's folder), so one project's outputs can never be returned for another.
        val key = request.projectKey
            ?: ("job-" + BuildRequest.keyFor(File(zipPath).absoluteFile.parentFile?.name ?: "x").take(48))
        val workDir = File(workRoot, key)
        val sourceDir = File(workDir, "src")
        val startTime = System.nanoTime()
        performanceHintHelper.beginCompilationSession()
        try {
            // Unpack. The sources are replaced; the build outputs next to them are kept.
            onProgress(CompilationStep.EXTRACTING, 0f)
            log("Unpacking the project...", ErrorSeverity.INFO)
            val projectDir = try {
                sourceDir.deleteRecursively()
                sourceDir.mkdirs()
                projectExtractor.extract(zipPath, sourceDir)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorLog.error("Build", "unpacking the project failed", e)
                return@withContext fail(log, "Extract", "Could not unpack the ZIP: ${e.message}",
                    CompilationStep.EXTRACTING)
            }
            File(workDir, ".last-used").writeText(System.currentTimeMillis().toString())
            onProgress(CompilationStep.EXTRACTING, 1f)

            val projectInfo = projectAnalyzer.analyze(projectDir)
            log("Source files: ${projectInfo.sourceFiles.size}", ErrorSeverity.INFO)
            if (projectInfo.type != ProjectAnalyzer.ProjectType.GRADLE_PROJECT) {
                return@withContext fail(log, "Analyze",
                    "This ZIP is not a Gradle project. It needs settings.gradle(.kts) and build.gradle(.kts) " +
                        "at its top level (or inside one top-level folder).", CompilationStep.EXTRACTING)
            }

            val result = runGradle(projectDir, File(workDir, "out"), projectInfo, overrides, request, onProgress, log)
            when (result) {
                is StepResult.Failure -> {
                    log("BUILD FAILED with ${result.errors.size} error(s)", ErrorSeverity.ERROR)
                    CompilationResult.Failure(result.errors, CompilationStep.GRADLE_BUILD)
                }
                is StepResult.Success -> {
                    onProgress(CompilationStep.SIGNING, 1f)
                    val copies = copyArtifacts(result.outputs, artifactsDir)
                    val main = copies.first()
                    if (request.publishToUserOutput) publishToUser(main, userOutputDir, incrementalFileNames, log)
                    copies.forEach { log("Output: ${it.name} (${it.length() / 1024} KB)", ErrorSeverity.INFO) }
                    CompilationResult.Success(main, copies)
                }
            }
        } finally {
            performanceHintHelper.reportActualDuration(System.nanoTime() - startTime)
            performanceHintHelper.endSession()
            pruneWorkspaces(keep = key)
        }
    }

    private fun fail(log: LogCallback, step: String, message: String, at: CompilationStep): CompilationResult.Failure {
        log(message, ErrorSeverity.ERROR)
        return CompilationResult.Failure(listOf(CompilationError(step, ErrorSeverity.ERROR, message)), at)
    }

    private suspend fun runGradle(
        projectDir: File,
        outDir: File,
        projectInfo: ProjectAnalyzer.ProjectInfo,
        overrides: GradleCompiler.VersionOverrides,
        request: BuildRequest,
        onProgress: ProgressCallback,
        onLog: LogCallback
    ): StepResult {
        onProgress(CompilationStep.GRADLE_BUILD, 0.02f)
        // Gradle prints no task total up front, so the bar follows the task
        // count (never reaching the end) and jumps forward at known milestones.
        var tasksSeen = 0
        var lastProgress = 0.02f
        var step = CompilationStep.GRADLE_BUILD
        val progressLog: LogCallback = { message, severity ->
            val line = message.trimStart()
            if (line.startsWith("> Task")) tasksSeen++
            val milestone = gradleMilestone(line)
            if (milestone != null) step = milestone.first
            val byCount = 0.05f + 0.85f * (tasksSeen.toFloat() / (tasksSeen + 14f))
            val progress = maxOf(lastProgress, milestone?.second ?: 0f, byCount).coerceAtMost(0.97f)
            if (progress > lastProgress || milestone != null) {
                lastProgress = progress
                onProgress(step, progress)
            }
            onLog(message, severity)
        }
        return gradleCompiler.compile(projectDir, outDir.apply { mkdirs() }, projectInfo, progressLog, overrides, request)
    }

    /** Maps a Gradle task line to a step and a fraction of the bar. Matches any variant name. */
    private fun gradleMilestone(line: String): Pair<CompilationStep, Float>? {
        if (line.contains("BUILD SUCCESSFUL")) return CompilationStep.SIGNING to 0.99f
        if (line.startsWith("> Configure project")) return CompilationStep.GRADLE_BUILD to 0.05f
        if (!line.startsWith("> Task")) return null
        val task = line.removePrefix("> Task").trim().substringBefore(' ').substringAfterLast(':')
        return when {
            task.startsWith("assemble") || task.startsWith("bundle") -> CompilationStep.SIGNING to 0.97f
            task.startsWith("package") && !task.endsWith("Resources") -> CompilationStep.PACKAGING to 0.90f
            task.startsWith("minify") -> CompilationStep.DEXING to 0.84f
            task.startsWith("dexBuilder") || task.startsWith("mergeDex") || task.startsWith("mergeProjectDex") ||
                task.startsWith("mergeExtDex") || task.startsWith("mergeLibDex") -> CompilationStep.DEXING to 0.80f
            task.endsWith("JavaRes") || task.endsWith("JavaResource") -> CompilationStep.COMPILING_SOURCES to 0.68f
            task.startsWith("compile") && task.endsWith("JavaWithJavac") -> CompilationStep.COMPILING_SOURCES to 0.60f
            (task.startsWith("compile") && task.endsWith("Kotlin")) || task.startsWith("kapt") ||
                task.startsWith("ksp") -> CompilationStep.COMPILING_SOURCES to 0.50f
            task.startsWith("merge") && task.endsWith("Resources") -> CompilationStep.COMPILING_RESOURCES to 0.32f
            task.startsWith("process") && task.endsWith("Resources") -> CompilationStep.COMPILING_RESOURCES to 0.34f
            task.startsWith("process") && task.endsWith("Manifest") -> CompilationStep.COMPILING_RESOURCES to 0.28f
            task.startsWith("pre") && task.endsWith("Build") -> CompilationStep.GRADLE_BUILD to 0.10f
            else -> null
        }
    }

    private fun copyArtifacts(outputs: List<File>, artifactsDir: File): List<File> {
        artifactsDir.mkdirs()
        val used = HashSet<String>()
        return outputs.map { source ->
            var name = source.name
            if (!used.add(name)) {
                // Two modules can both produce "app-debug.apk": keep both, told apart by module.
                val module = source.path.substringBefore("/outputs/").substringAfterLast('/')
                name = "${module}-${source.name}"
                var n = 2
                while (!used.add(name)) name = "${module}-${n++}-${source.name}"
            }
            File(artifactsDir, name).also { source.copyTo(it, overwrite = true) }
        }
    }

    /**
     * Copies the APK where the user can reach it: always the app's own output
     * folder (used by Install), plus the folder chosen in Settings when it can
     * be written.
     */
    private fun publishToUser(apk: File, userDir: File?, incrementalNames: Boolean, log: LogCallback) {
        val appDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "output").apply { mkdirs() }
        try {
            apk.copyTo(File(appDir, apk.name), overwrite = true)
        } catch (e: Exception) {
            log("Could not copy the APK to ${appDir.path}: ${e.message}", ErrorSeverity.WARNING)
        }
        if (userDir == null || userDir.absolutePath == appDir.absolutePath) return
        try {
            userDir.mkdirs()
            val target = if (incrementalNames) findNextIncrementalFile(userDir, apk.nameWithoutExtension)
            else File(userDir, apk.name)
            apk.copyTo(target, overwrite = true)
            log("Saved a copy to ${target.absolutePath}", ErrorSeverity.INFO)
        } catch (e: Exception) {
            log("Could not save a copy to ${userDir.absolutePath} (${e.message}). " +
                "The APK is still available through Install.", ErrorSeverity.WARNING)
        }
    }

    /**
     * Keeps disk use bounded: build folders of projects not built for
     * [MAX_AGE_DAYS] days are removed, and only the [MAX_WORKSPACES] most
     * recently used are kept. These hold copies of sources and build outputs
     * only; finished APKs are stored elsewhere.
     */
    private fun pruneWorkspaces(keep: String) {
        try {
            val now = System.currentTimeMillis()
            val all = workRoot.listFiles { f -> f.isDirectory }?.map { dir ->
                dir to (File(dir, ".last-used").takeIf { it.exists() }?.readText()?.toLongOrNull() ?: dir.lastModified())
            }?.sortedByDescending { it.second } ?: return
            all.forEachIndexed { index, (dir, lastUsed) ->
                val old = now - lastUsed > MAX_AGE_DAYS * 86_400_000L
                if (dir.name != keep && (old || index >= MAX_WORKSPACES)) dir.deleteRecursively()
            }
        } catch (e: Exception) {
            Log.w(BuildDiagnostics.TAG, "pruning build folders failed", e)
        }
    }

    companion object {
        private const val MAX_WORKSPACES = 6
        private const val MAX_AGE_DAYS = 21
    }
}

sealed interface StepResult {
    data class Success(val outputs: List<File>) : StepResult
    data class Failure(val errors: List<CompilationError>) : StepResult
}
