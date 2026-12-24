package com.androidcompiler.feature.compiler.ui

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.androidcompiler.core.common.model.CompilationError
import com.androidcompiler.core.common.model.CompilationState
import com.androidcompiler.core.common.model.CompilationStep
import com.androidcompiler.core.common.model.ErrorSeverity
import com.androidcompiler.core.common.util.UriPathResolver
import com.androidcompiler.core.data.repository.SettingsRepository
import com.androidcompiler.toolchain.jobs.BuildJobManager
import com.androidcompiler.toolchain.pipeline.BuildRequest
import com.androidcompiler.toolchain.registry.ToolchainRegistry
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import com.androidcompiler.core.common.util.ErrorLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipInputStream
import javax.inject.Inject

data class LogEntry(
    val message: String,
    val severity: ErrorSeverity,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * Version info detected from the loaded project + any user-selected overrides.
 * When both fields on a row are non-null, effective = override (yellow chip in UI).
 */
data class DetectedVersions(
    val detectedGradleVersion: String? = null,
    val detectedCompileSdk: Int? = null,
    val detectedAgpVersion: String? = null,
    val gradleVersionOverride: String? = null,
    val compileSdkOverride: Int? = null
) {
    val effectiveGradleVersion: String? get() = gradleVersionOverride ?: detectedGradleVersion
    val effectiveCompileSdk: Int? get() = compileSdkOverride ?: detectedCompileSdk
}

@HiltViewModel
class CompilerViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val jobs: BuildJobManager,
    private val settingsRepository: SettingsRepository,
    private val registry: ToolchainRegistry
) : ViewModel() {

    private val _compilationState = MutableStateFlow<CompilationState>(CompilationState.Idle)
    val compilationState: StateFlow<CompilationState> = _compilationState.asStateFlow()

    private val _logEntries = MutableStateFlow<List<LogEntry>>(emptyList())
    val logEntries: StateFlow<List<LogEntry>> = _logEntries.asStateFlow()

    private val _detectedVersions = MutableStateFlow(DetectedVersions())
    val detectedVersions: StateFlow<DetectedVersions> = _detectedVersions.asStateFlow()

    /** All Gradle versions the app can use (subset that's installed + all supported). */
    val supportedGradleVersions: List<String> get() = registry.supportedGradleVersions
    /** All API levels the app can use. */
    val supportedApiLevels: List<Int> get() = registry.supportedApiLevels

    private var currentProjectUri: Uri? = null
    private var currentProjectName: String = ""
    private var currentErrors: List<CompilationError> = emptyList()
    private var lastApkPath: String? = null

    /** The build this screen is showing. It keeps running if the screen goes away. */
    @Volatile
    private var activeJobId: String? = null

    // The log is a bounded buffer published a few times a second: a build
    // prints thousands of lines, and one list copy per line froze the screen.
    private val logBuffer = ArrayDeque<LogEntry>()
    @Volatile
    private var logDirty = false

    init {
        // Pick up a build started from this screen earlier that is still running.
        jobs.jobs.value.values.firstOrNull {
            it.source == SOURCE &&
                (it.state == BuildJobManager.State.QUEUED || it.state == BuildJobManager.State.RUNNING)
        }?.let { job ->
            activeJobId = job.id
            currentProjectName = job.label
        }
        viewModelScope.launch {
            jobs.logs.collect { line -> if (line.jobId == activeJobId) addLog(line.message, line.severity) }
        }
        viewModelScope.launch {
            // Only this screen's job, and only when it changes: other jobs (a
            // remote build's progress) must not redraw this screen.
            jobs.jobs.map { all -> activeJobId?.let { all[it] } }.distinctUntilChanged()
                .collect { job -> job?.let(::showJob) }
        }
        viewModelScope.launch {
            while (isActive) {
                delay(150)
                if (logDirty) {
                    logDirty = false
                    _logEntries.value = synchronized(logBuffer) { logBuffer.toList() }
                }
            }
        }
    }

    private fun showJob(job: BuildJobManager.BuildJob) {
        when (job.state) {
            BuildJobManager.State.CREATED -> Unit
            BuildJobManager.State.QUEUED, BuildJobManager.State.RUNNING -> {
                val step = CompilationStep.entries.firstOrNull { it.displayName == job.step }
                    ?: CompilationStep.GRADLE_BUILD
                _compilationState.value = CompilationState.Compiling(step, job.progress)
            }
            BuildJobManager.State.SUCCEEDED -> {
                val name = job.artifacts.firstOrNull()?.name
                val shared = name?.let { File(File(context.getExternalFilesDir(null) ?: context.filesDir, "output"), it) }
                val apk = shared?.takeIf { it.isFile } ?: name?.let { jobs.artifactFile(job.id, it) }
                lastApkPath = apk?.absolutePath
                _compilationState.value = if (apk != null) CompilationState.Complete(apk.absolutePath)
                else CompilationState.Failed(listOf(CompilationError("Output", ErrorSeverity.ERROR, "The built APK is gone")))
            }
            BuildJobManager.State.FAILED -> {
                currentErrors = job.errors
                _compilationState.value = CompilationState.Failed(job.errors)
            }
            BuildJobManager.State.CANCELLED -> {
                currentErrors = emptyList()
                _compilationState.value = CompilationState.Failed(
                    listOf(CompilationError("Build", ErrorSeverity.WARNING, "Build cancelled"))
                )
            }
        }
    }

    /** The folder the ZIP picker opens in, when one is set in Settings. */
    val defaultInputFolder: StateFlow<String?> = settingsRepository.settings
        .map { it.defaultInputFolder }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val isBuilding: Boolean get() = activeJobId?.let { jobs.get(it)?.state?.finished == false } == true

    fun cancel() {
        activeJobId?.let { jobs.cancel(it) }
    }

    fun loadProject(uri: Uri) {
        // A finished build of the previous project no longer belongs on screen.
        if (!isBuilding) activeJobId = null
        currentProjectUri = uri
        currentProjectName = DocumentFile.fromSingleUri(context, uri)?.name
            ?.removeSuffix(".zip") ?: "Unknown Project"
        _compilationState.value = CompilationState.ProjectLoaded(
            projectName = currentProjectName,
            projectPath = uri.toString()
        )
        currentErrors = emptyList()
        addLog("Project loaded: $currentProjectName", ErrorSeverity.INFO)

        // Peek inside the ZIP to detect required versions without a full extract.
        // Same regex parsers as ProjectAnalyzer but on streamed ZIP entries.
        viewModelScope.launch {
            detectVersionsFromZip(uri)
        }
    }

    private suspend fun detectVersionsFromZip(uri: Uri) = withContext(Dispatchers.IO) {
        var gradleVersion: String? = null
        var compileSdk: Int? = null
        var agpVersion: String? = null

        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                ZipInputStream(input.buffered()).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val name = entry.name.lowercase()
                        val isWrapperProps = name.endsWith("gradle-wrapper.properties")
                        val isBuildFile = name.endsWith("build.gradle.kts") ||
                                name.endsWith("build.gradle") ||
                                name.endsWith("settings.gradle.kts") ||
                                name.endsWith("settings.gradle")
                        if ((isWrapperProps || isBuildFile) && !entry.isDirectory) {
                            val content = zis.readBytes().decodeToString()
                            if (isWrapperProps && gradleVersion == null) {
                                gradleVersion = Regex("""gradle-(\d+\.\d+(?:\.\d+)?)-(bin|all)\.zip""")
                                    .find(content)?.groupValues?.get(1)
                            }
                            if (isBuildFile) {
                                if (compileSdk == null) {
                                    compileSdk = Regex("""\bcompileSdk(?:Version)?\s*[=\s]\s*(\d+)""")
                                        .find(content)?.groupValues?.get(1)?.toIntOrNull()
                                }
                                if (agpVersion == null) {
                                    agpVersion = Regex("""com\.android\.tools\.build:gradle:(\d+\.\d+\.\d+)""")
                                        .find(content)?.groupValues?.get(1)
                                        ?: Regex("""id\s*\(?\s*["']com\.android\.(?:application|library)["']\s*\)?\s*(?:version\s*\(?\s*)?["'](\d+\.\d+\.\d+)""")
                                            .find(content)?.groupValues?.get(1)
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
        } catch (e: Exception) {
            addLog("Version detection failed: ${e.message}", ErrorSeverity.WARNING)
        }

        _detectedVersions.value = _detectedVersions.value.copy(
            detectedGradleVersion = gradleVersion,
            detectedCompileSdk = compileSdk,
            detectedAgpVersion = agpVersion,
            // Clear any stale overrides when loading a new project
            gradleVersionOverride = null,
            compileSdkOverride = null
        )

        val g = gradleVersion ?: "default"
        val s = compileSdk?.toString() ?: "default"
        addLog("Detected: Gradle $g, compileSdk $s" + if (agpVersion != null) ", AGP $agpVersion" else "",
            ErrorSeverity.INFO)
    }

    fun setGradleVersionOverride(version: String?) {
        _detectedVersions.value = _detectedVersions.value.copy(gradleVersionOverride = version)
    }

    fun setCompileSdkOverride(apiLevel: Int?) {
        _detectedVersions.value = _detectedVersions.value.copy(compileSdkOverride = apiLevel)
    }

    fun compile() {
        val uri = currentProjectUri ?: return
        if (isBuilding) return
        currentErrors = emptyList()
        _compilationState.value = CompilationState.Compiling(CompilationStep.EXTRACTING, 0f)

        viewModelScope.launch {
            addLog("Starting build of $currentProjectName...", ErrorSeverity.INFO)
            val job = try {
                jobs.create(
                    request = BuildRequest(projectKey = BuildRequest.keyFor(currentProjectName)),
                    label = currentProjectName,
                    source = SOURCE,
                    gradleVersion = _detectedVersions.value.gradleVersionOverride,
                    compileSdk = _detectedVersions.value.compileSdkOverride
                )
            } catch (e: Exception) {
                failNow("Could not start the build: ${e.message}")
                return@launch
            }
            activeJobId = job.id
            var started = false
            try {
                val copied = withContext(Dispatchers.IO) {
                    try {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            jobs.inputFile(job.id).outputStream().use { output -> input.copyTo(output, 1 shl 16) }
                        } != null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                }
                if (!copied) {
                    failNow("Could not read the project ZIP. Select it again.")
                    return@launch
                }

                val settings = settingsRepository.settings.first()
                // A folder we hold lasting permission for is written through
                // Android's document access after the build. One picked before
                // that permission was kept falls back to a plain path, as before.
                val tree = settings.defaultOutputFolder?.takeIf { it.startsWith("content://") }?.let(Uri::parse)
                val writable = tree != null && context.contentResolver.persistedUriPermissions
                    .any { it.uri == tree && it.isWritePermission }
                val outputDir = if (writable) null else withContext(Dispatchers.IO) {
                    UriPathResolver.resolveOutputDir(context, settings.defaultOutputFolder)
                }
                // The copy to the chosen folder belongs to the job, not to this
                // screen, so it still happens when the screen is gone by then.
                val save = if (writable) saveStep(context, jobs, tree!!, settings.incrementalFileNames) else null
                started = jobs.start(job.id, outputDir, settings.incrementalFileNames, save).onFailure {
                    failNow("Could not start the build: ${it.message}")
                }.isSuccess
            } finally {
                // Left before the build was queued (screen closed while the ZIP
                // was being copied, or a failure above): no half-made job stays.
                if (!started) jobs.delete(job.id)
            }
        }
    }

    private fun failNow(message: String) {
        addLog(message, ErrorSeverity.ERROR)
        _compilationState.value = CompilationState.Failed(listOf(CompilationError("Build", ErrorSeverity.ERROR, message)))
    }

    fun clearLog() {
        synchronized(logBuffer) { logBuffer.clear() }
        _logEntries.value = emptyList()
    }

    /** The whole log as text, cut to a size the clipboard accepts. */
    fun logText(): String {
        val text = synchronized(logBuffer) { logBuffer.joinToString("\n") { it.message } }
        return if (text.length <= MAX_CLIPBOARD_CHARS) text
        else "(first part cut)\n" + text.takeLast(MAX_CLIPBOARD_CHARS)
    }

    fun getApkPath(): String? = lastApkPath

    suspend fun generateClaudePrompt(): String = withContext(Dispatchers.IO) {
        if (currentErrors.isEmpty()) return@withContext "No errors to report."

        buildString {
            appendLine("Fix the following Android compilation errors in my project:")
            appendLine()

            currentErrors.groupBy { it.filePath }.forEach { (file, errors) ->
                appendLine("## File: ${file ?: "Unknown"}")

                // Include source context if we can read the file
                file?.let { filePath ->
                    try {
                        val sourceFile = File(filePath)
                        if (sourceFile.exists()) {
                            val lines = sourceFile.readLines()
                            val errorLines = errors.mapNotNull { it.line }.distinct().sorted()
                            appendLine("```kotlin")
                            errorLines.forEach { lineNum ->
                                val start = maxOf(0, lineNum - 4)
                                val end = minOf(lines.size, lineNum + 3)
                                for (i in start until end) {
                                    val marker = if (i + 1 == lineNum) " <<< ERROR" else ""
                                    appendLine("${i + 1}: ${lines[i]}$marker")
                                }
                                appendLine("...")
                            }
                            appendLine("```")
                        }
                    } catch (_: Exception) { }
                }

                errors.forEach { err ->
                    val location = buildString {
                        if (err.line != null) append("Line ${err.line}")
                        if (err.column != null) append(":${err.column}")
                    }
                    appendLine("- $location: ${err.message}")
                }
                appendLine()
            }
            appendLine("Please provide the corrected files with the full file content.")
        }
    }

    private fun addLog(message: String, severity: ErrorSeverity) {
        synchronized(logBuffer) {
            logBuffer.addLast(LogEntry(message, severity))
            while (logBuffer.size > MAX_LOG_LINES) logBuffer.removeFirst()
        }
        logDirty = true
    }

    private companion object {
        /**
         * Copies a finished APK into the output folder chosen in Settings, through
         * Android's document access (the only way an app may write to a folder the
         * user picked). Holds the application context only.
         */
        private fun saveStep(
            appContext: Context,
            jobs: BuildJobManager,
            tree: Uri,
            incremental: Boolean
        ): suspend (BuildJobManager.BuildJob) -> Unit = step@{ job ->
            val apk = job.artifacts.firstOrNull()?.let { jobs.artifactFile(job.id, it.name) } ?: return@step
            val saved = withContext(Dispatchers.IO) {
                try {
                    val folder = DocumentFile.fromTreeUri(appContext, tree) ?: return@withContext null
                    var name = apk.name
                    val existing = folder.findFile(name)
                    if (existing != null) {
                        if (incremental) {
                            val base = apk.nameWithoutExtension
                            var n = 2
                            while (folder.findFile("$base-$n.apk") != null) n++
                            name = "$base-$n.apk"
                        } else {
                            existing.delete()
                        }
                    }
                    val target = folder.createFile("application/vnd.android.package-archive", name)
                        ?: return@withContext null
                    appContext.contentResolver.openOutputStream(target.uri)?.use { output ->
                        apk.inputStream().use { it.copyTo(output, 1 shl 16) }
                    } ?: return@withContext null
                    name
                } catch (e: Exception) {
                    ErrorLog.error("Output", "saving the APK to the chosen folder failed", e)
                    null
                }
            }
            if (saved != null) jobs.note(job.id, "Saved $saved to your output folder")
            else jobs.note(job.id, "Could not save to your output folder. Choose it again in Settings.",
                ErrorSeverity.WARNING)
        }

        const val SOURCE = "app"
        const val MAX_LOG_LINES = 4000
        /** Android drops clipboard data near 1 MB; stay well under it. */
        const val MAX_CLIPBOARD_CHARS = 200_000
    }
}
