package com.androidcompiler.toolchain.jobs

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.androidcompiler.core.common.model.CompilationError
import com.androidcompiler.core.common.model.ErrorSeverity
import com.androidcompiler.core.common.util.ErrorLog
import com.androidcompiler.network.ChunkedDownloader
import com.androidcompiler.toolchain.install.ToolchainInstaller
import com.androidcompiler.toolchain.pipeline.BuildRequest
import com.androidcompiler.toolchain.pipeline.CompilationPipeline
import com.androidcompiler.toolchain.pipeline.CompilationResult
import com.androidcompiler.toolchain.pipeline.GradleCompiler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Every build, whether started in the app or sent by another app, is a job
 * here. Jobs run one at a time, outlive the screen that started them, keep the
 * processor awake while running, and leave their log and results on disk.
 */
@Singleton
class BuildJobManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pipeline: CompilationPipeline,
    private val gradleCompiler: GradleCompiler,
    private val installer: ToolchainInstaller
) {
    enum class State { CREATED, QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED;
        val finished: Boolean get() = this == SUCCEEDED || this == FAILED || this == CANCELLED
    }

    data class Artifact(val name: String, val size: Long, val sha256: String)

    data class BuildJob(
        val id: String,
        val label: String,
        /** "app" for builds started on this device's screen, "remote" for the build-node interface. */
        val source: String,
        val request: BuildRequest,
        val gradleVersion: String? = null,
        val compileSdk: Int? = null,
        val state: State = State.CREATED,
        val step: String = "",
        val progress: Float = 0f,
        val message: String = "",
        val errors: List<CompilationError> = emptyList(),
        val artifacts: List<Artifact> = emptyList(),
        val createdAt: Long = System.currentTimeMillis(),
        val startedAt: Long = 0,
        val finishedAt: Long = 0
    )

    data class LogLine(val jobId: String, val message: String, val severity: ErrorSeverity)

    /** Lets the app show a notification / hold a foreground service while a build runs. */
    interface Host {
        fun onBuildActive(title: String)
        fun onBuildIdle()
    }

    @Volatile
    var host: Host? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runLock = Mutex()
    private val running = ConcurrentHashMap<String, Job>()
    /** Start, cancel and delete arrive on several threads at once (the build node); one at a time. */
    private val stateLock = Any()

    private val _jobs = MutableStateFlow<Map<String, BuildJob>>(emptyMap())
    val jobs: StateFlow<Map<String, BuildJob>> = _jobs.asStateFlow()

    private val _logs = MutableSharedFlow<LogLine>(extraBufferCapacity = 4096, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val logs: SharedFlow<LogLine> = _logs.asSharedFlow()

    private val jobsRoot: File get() = File(context.filesDir, "jobs").apply { mkdirs() }

    init {
        loadFromDisk()
    }

    /** Null when idle; 0..1 while the build tools are being installed on request. */
    private val _preparing = MutableStateFlow<Float?>(null)
    val preparing: StateFlow<Float?> = _preparing.asStateFlow()

    @Volatile
    var lastPrepareError: String? = null
        private set

    /** Installs the build tools now, in the background. False when already running or installed. */
    fun prepareToolchain(): Boolean {
        if (_preparing.value != null || installer.isReady()) return false
        _preparing.value = 0f
        lastPrepareError = null
        scope.launch {
            host?.onBuildActive("Installing build tools")
            var wakeLock: PowerManager.WakeLock? = null
            try {
                wakeLock = acquireWakeLock()
                installer.ensureReady(onProgress = { _preparing.value = it }).onFailure {
                    lastPrepareError = it.message
                }
            } finally {
                try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) { }
                _preparing.value = null
                if (running.isEmpty()) host?.onBuildIdle()
            }
        }
        return true
    }

    val isBusy: Boolean get() = _preparing.value != null || _jobs.value.values.any { it.state == State.RUNNING || it.state == State.QUEUED }

    fun get(id: String): BuildJob? = _jobs.value[id]

    fun jobDir(id: String): File = File(jobsRoot, id)
    fun inputFile(id: String): File = File(jobDir(id), "input.zip")
    fun logFile(id: String): File = File(jobDir(id), "build.log")
    fun artifactsDir(id: String): File = File(jobDir(id), "artifacts")

    /** The file for an artifact name of a job, or null. Names never contain a path. */
    fun artifactFile(id: String, name: String): File? {
        if (!isValidId(id) || name.contains('/') || name.contains("..")) return null
        return File(artifactsDir(id), name).takeIf { it.isFile }
    }

    fun create(
        request: BuildRequest,
        label: String,
        source: String,
        gradleVersion: String? = null,
        compileSdk: Int? = null
    ): BuildJob {
        request.problem()?.let { throw IllegalArgumentException(it) }
        val job = BuildJob(
            id = UUID.randomUUID().toString().replace("-", "").take(16),
            label = label.take(80),
            source = source,
            request = request,
            gradleVersion = gradleVersion,
            compileSdk = compileSdk
        )
        jobDir(job.id).mkdirs()
        put(job)
        prune()
        return job
    }

    /** Queues a created job whose input ZIP has been written. */
    /**
     * Queues a created job whose input ZIP has been written.
     *
     * @param onSucceeded runs after a successful build, before the job is
     *   reported as finished (the app uses it to copy the APK to the user's
     *   folder). It must not hold on to a screen: the build outlives it.
     */
    fun start(
        id: String,
        userOutputDir: File? = null,
        incrementalFileNames: Boolean = false,
        onSucceeded: (suspend (BuildJob) -> Unit)? = null
    ): Result<BuildJob> = synchronized(stateLock) {
        val job = get(id) ?: return Result.failure(NoSuchElementException("No such job: $id"))
        if (job.state != State.CREATED) return Result.failure(IllegalStateException("Job is already ${job.state}"))
        val input = inputFile(id)
        if (!input.isFile || input.length() < 22) {
            return Result.failure(IllegalStateException("The project ZIP has not been uploaded for this job"))
        }
        if (input.length() > MAX_INPUT_BYTES) {
            return Result.failure(IllegalStateException("The project ZIP is larger than ${MAX_INPUT_BYTES / (1024 * 1024)} MB"))
        }
        val queued = update(id) { it.copy(state = State.QUEUED, message = "Waiting for the running build") }!!
        // ATOMIC: the job's clean-up runs even when it is cancelled before it gets a thread.
        running[id] = scope.launch(start = CoroutineStart.ATOMIC) {
            execute(id, userOutputDir, incrementalFileNames, onSucceeded)
        }
        Result.success(queued)
    }

    /** Adds a line to a job's live log (shown on the Compile screen). */
    fun note(id: String, message: String, severity: ErrorSeverity = ErrorSeverity.INFO) {
        _logs.tryEmit(LogLine(id, message, severity))
    }

    fun cancel(id: String): Boolean = synchronized(stateLock) {
        val job = get(id) ?: return false
        if (job.state.finished) return false
        val coroutine = running[id]
        if (coroutine == null) {
            finish(id, State.CANCELLED, "Cancelled")
            return true
        }
        coroutine.cancel(CancellationException("Cancelled by request"))
        true
    }

    /** Removes a finished job and its files. */
    fun delete(id: String): Boolean = synchronized(stateLock) {
        val job = get(id) ?: return false
        if (!job.state.finished && job.state != State.CREATED) return false
        _jobs.update { it - id }
        jobDir(id).deleteRecursively()
        true
    }

    private suspend fun execute(
        id: String,
        userOutputDir: File?,
        incrementalFileNames: Boolean,
        onSucceeded: (suspend (BuildJob) -> Unit)?
    ) {
        var writer: BufferedWriter? = null
        var wakeLock: PowerManager.WakeLock? = null
        var endState = State.FAILED
        var endMessage = "The build stopped unexpectedly"
        // True once this job holds the build lock. A job cancelled while it
        // waits in the queue must not stop the programs of the running job.
        var started = false
        var usingTools = false
        try {
            runLock.withLock {
                started = true
                val job = update(id) {
                    it.copy(state = State.RUNNING, startedAt = System.currentTimeMillis(), message = "Starting")
                } ?: return
                host?.onBuildActive(job.label)
                wakeLock = acquireWakeLock()
                installer.beginUse()
                usingTools = true
                val log = logFile(id).bufferedWriter().also { writer = it }
                var lastPersist = 0L
                val result = pipeline.compile(
                    zipPath = inputFile(id).path,
                    artifactsDir = artifactsDir(id),
                    userOutputDir = userOutputDir,
                    incrementalFileNames = incrementalFileNames,
                    overrides = GradleCompiler.VersionOverrides(job.gradleVersion, job.compileSdk),
                    request = job.request,
                    onProgress = { step, progress ->
                        val now = System.currentTimeMillis()
                        update(id, persist = now - lastPersist > 5_000) {
                            it.copy(step = step.displayName, progress = progress)
                        }
                        if (now - lastPersist > 5_000) lastPersist = now
                    },
                    onLog = { message, severity ->
                        synchronized(log) {
                            if (severity != ErrorSeverity.INFO) log.write("[$severity] ")
                            log.write(message)
                            log.newLine()
                        }
                        _logs.tryEmit(LogLine(id, message, severity))
                    }
                )
                when (result) {
                    is CompilationResult.Success -> {
                        val artifacts = result.artifacts.map {
                            Artifact(it.name, it.length(), ChunkedDownloader.sha256(it))
                        }
                        val built = update(id) { it.copy(artifacts = artifacts, progress = 1f) }
                        if (onSucceeded != null && built != null) {
                            try {
                                onSucceeded(built)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "after-build step failed for $id", e)
                            }
                        }
                        endState = State.SUCCEEDED
                        endMessage = "Built ${artifacts.joinToString { it.name }}"
                    }
                    is CompilationResult.Failure -> {
                        update(id) { it.copy(errors = result.errors.take(MAX_ERRORS)) }
                        endState = State.FAILED
                        endMessage = result.errors.firstOrNull()?.message?.take(500) ?: "Build failed"
                    }
                }
            }
        } catch (e: CancellationException) {
            endState = State.CANCELLED
            endMessage = "Cancelled"
        } catch (e: Throwable) {
            Log.e(TAG, "job $id crashed", e)
            ErrorLog.error("Build", "a build job crashed", e)
            endState = State.FAILED
            endMessage = "Internal error: ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            try { writer?.close() } catch (_: Exception) { }
            try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) { }
            if (usingTools) installer.endUse()
            if (endState == State.CANCELLED && started) gradleCompiler.killHelpers()
            inputFile(id).delete()
            // Under the lock: start() may still be recording this job as running.
            synchronized(stateLock) {
                running.remove(id)
                finish(id, endState, endMessage)
            }
            if (running.isEmpty()) host?.onBuildIdle()
        }
    }

    private fun finish(id: String, state: State, message: String) {
        update(id) { it.copy(state = state, message = message, finishedAt = System.currentTimeMillis()) }
        _logs.tryEmit(LogLine(id, "Job ${state.name.lowercase()}: $message",
            if (state == State.SUCCEEDED) ErrorSeverity.INFO else ErrorSeverity.ERROR))
    }

    private fun acquireWakeLock(): PowerManager.WakeLock? = try {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidCompiler:build").apply {
            setReferenceCounted(false)
            acquire(MAX_BUILD_MILLIS)
        }
    } catch (e: Exception) {
        Log.w(TAG, "no wake lock", e)
        null
    }

    // ── State and persistence ────────────────────────────────────────────────

    private fun put(job: BuildJob) {
        _jobs.update { it + (job.id to job) }
        persist(job)
    }

    private fun update(id: String, persist: Boolean = true, change: (BuildJob) -> BuildJob): BuildJob? {
        var changed: BuildJob? = null
        _jobs.update { map ->
            val current = map[id] ?: return@update map
            val next = change(current)
            changed = next
            map + (id to next)
        }
        if (persist) changed?.let { persist(it) }
        return changed
    }

    private fun persist(job: BuildJob) {
        try {
            val dir = jobDir(job.id)
            if (!dir.isDirectory) return
            val temp = File(dir, "job.json.tmp")
            temp.writeText(toJson(job).toString())
            temp.renameTo(File(dir, "job.json"))
        } catch (e: Exception) {
            Log.w(TAG, "could not save job ${job.id}", e)
        }
    }

    private fun loadFromDisk() {
        val loaded = HashMap<String, BuildJob>()
        jobsRoot.listFiles { f -> f.isDirectory }?.forEach { dir ->
            val file = File(dir, "job.json")
            val job = try { if (file.isFile) fromJson(JSONObject(file.readText())) else null } catch (_: Exception) { null }
            if (job == null || job.state == State.CREATED) {
                dir.deleteRecursively()    // never started, or unreadable
                return@forEach
            }
            // A job that was running when the app's process ended cannot continue.
            if (!job.state.finished) File(dir, "input.zip").delete()
            loaded[job.id] = if (job.state.finished) job else job.copy(
                state = State.FAILED,
                message = "Interrupted: the app was stopped while this build was running",
                finishedAt = System.currentTimeMillis()
            ).also { persist(it) }
        }
        _jobs.value = loaded
    }

    /** Keeps the newest [MAX_KEPT_JOBS] finished jobs; unstarted jobs expire after an hour. */
    private fun prune() {
        val now = System.currentTimeMillis()
        val all = _jobs.value.values
        val stale = all.filter { it.state == State.CREATED && now - it.createdAt > 3_600_000 }
        val extra = all.filter { it.state.finished }.sortedByDescending { it.finishedAt }.drop(MAX_KEPT_JOBS)
        (stale + extra).forEach { job ->
            _jobs.update { it - job.id }
            jobDir(job.id).deleteRecursively()
        }
    }

    companion object {
        private const val TAG = "ACBuild"
        private const val MAX_KEPT_JOBS = 8
        private const val MAX_ERRORS = 100
        const val MAX_INPUT_BYTES = 512L * 1024 * 1024
        private const val MAX_BUILD_MILLIS = 3 * 60 * 60 * 1000L

        fun isValidId(id: String): Boolean = id.length in 8..32 && id.all { it.isLetterOrDigit() }

        fun toJson(job: BuildJob): JSONObject = JSONObject().apply {
            put("id", job.id)
            put("label", job.label)
            put("source", job.source)
            put("tasks", JSONArray(job.request.tasks))
            put("projectKey", job.request.projectKey ?: JSONObject.NULL)
            put("includeUnsigned", job.request.includeUnsigned)
            put("stacktrace", job.request.stacktrace)
            put("jdk", job.request.jdk)
            put("publishToUserOutput", job.request.publishToUserOutput)
            put("gradleVersion", job.gradleVersion ?: JSONObject.NULL)
            put("compileSdk", job.compileSdk ?: JSONObject.NULL)
            put("state", job.state.name)
            put("step", job.step)
            put("progress", job.progress.toDouble())
            put("message", job.message)
            put("createdAt", job.createdAt)
            put("startedAt", job.startedAt)
            put("finishedAt", job.finishedAt)
            put("errors", JSONArray().apply {
                job.errors.forEach { e ->
                    put(JSONObject().apply {
                        put("step", e.step)
                        put("severity", e.severity.name)
                        put("message", e.message)
                        put("file", e.filePath ?: JSONObject.NULL)
                        put("line", e.line ?: JSONObject.NULL)
                        put("column", e.column ?: JSONObject.NULL)
                    })
                }
            })
            put("artifacts", JSONArray().apply {
                job.artifacts.forEach { a ->
                    put(JSONObject().apply {
                        put("name", a.name)
                        put("size", a.size)
                        put("sha256", a.sha256)
                    })
                }
            })
        }

        fun fromJson(json: JSONObject): BuildJob {
            fun JSONObject.stringOrNull(key: String) = if (isNull(key)) null else getString(key)
            fun JSONObject.intOrNull(key: String) = if (isNull(key)) null else getInt(key)
            val tasks = json.getJSONArray("tasks").let { a -> List(a.length()) { a.getString(it) } }
            val errors = json.optJSONArray("errors")?.let { a ->
                List(a.length()) {
                    val e = a.getJSONObject(it)
                    CompilationError(
                        e.getString("step"), ErrorSeverity.valueOf(e.getString("severity")), e.getString("message"),
                        e.stringOrNull("file"), e.intOrNull("line"), e.intOrNull("column")
                    )
                }
            }.orEmpty()
            val artifacts = json.optJSONArray("artifacts")?.let { a ->
                List(a.length()) {
                    val o = a.getJSONObject(it)
                    Artifact(o.getString("name"), o.getLong("size"), o.getString("sha256"))
                }
            }.orEmpty()
            return BuildJob(
                id = json.getString("id"),
                label = json.optString("label"),
                source = json.optString("source", "remote"),
                request = BuildRequest(
                    tasks = tasks,
                    projectKey = json.stringOrNull("projectKey"),
                    includeUnsigned = json.optBoolean("includeUnsigned"),
                    stacktrace = json.optBoolean("stacktrace"),
                    jdk = json.optInt("jdk", 17),
                    publishToUserOutput = json.optBoolean("publishToUserOutput")
                ),
                gradleVersion = json.stringOrNull("gradleVersion"),
                compileSdk = json.intOrNull("compileSdk"),
                state = State.valueOf(json.getString("state")),
                step = json.optString("step"),
                progress = json.optDouble("progress", 0.0).toFloat(),
                message = json.optString("message"),
                errors = errors,
                artifacts = artifacts,
                createdAt = json.optLong("createdAt"),
                startedAt = json.optLong("startedAt"),
                finishedAt = json.optLong("finishedAt")
            )
        }
    }
}
