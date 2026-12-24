package com.androidcompiler.fleet

import android.app.ActivityManager
import android.app.Service
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import com.androidcompiler.BuildConfig
import com.androidcompiler.core.data.repository.SettingsRepository
import com.androidcompiler.toolchain.install.ToolchainInstaller
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import com.androidcompiler.toolchain.jobs.BuildJobManager
import com.androidcompiler.toolchain.pipeline.BuildRequest
import com.androidcompiler.toolchain.pipeline.BuildSizing
import com.androidcompiler.toolchain.registry.AndroidPlatforms
import com.androidcompiler.toolchain.registry.ToolchainRegistry
import com.androidcompiler.toolchain.sdk.AndroidSdkProvisioner
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile

/**
 * The build node: another fleet app hands this app a project ZIP and collects
 * the built APK. Contract: docs/BUILD-NODE-CONTRACT.md.
 *
 * Calls (`ContentResolver.call(authority, method, arg, extras)`), each
 * answering a Bundle with `ok`, `json` and, on failure, `error`:
 * `status`, `prepare`, `create`, `start`, `poll`, `cancel`, `delete`, `list`.
 *
 * Files (`openFile`): `jobs/<id>/input` (write the ZIP), `jobs/<id>/log` and
 * `jobs/<id>/artifact/<name>` (read).
 *
 * Only this app itself, apps signed with the same key, and FleetGuardian
 * signed with the fleet key may call. On a debuggable build the adb shell may
 * too, for testing.
 */
class BuildNodeProvider : ContentProvider() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun jobs(): BuildJobManager
        fun installer(): ToolchainInstaller
        fun registry(): ToolchainRegistry
        fun sdk(): AndroidSdkProvisioner
        fun settings(): SettingsRepository
    }

    private val deps: Dependencies by lazy {
        EntryPointAccessors.fromApplication(context!!.applicationContext, Dependencies::class.java)
    }

    override fun onCreate(): Boolean = true

    // ── Who may call ─────────────────────────────────────────────────────────

    private fun callerAllowed(): Boolean {
        val ctx = context ?: return false
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return true
        val debuggable = ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable && (uid == Process.SHELL_UID || uid == Process.ROOT_UID)) return true
        val pm = ctx.packageManager
        if (pm.checkSignatures(Process.myUid(), uid) == PackageManager.SIGNATURE_MATCH) return true
        val packages = pm.getPackagesForUid(uid) ?: return false
        return packages.any { FleetReporter.receiverTrusted(it, FleetReporter.signerShas(ctx, it)) }
    }

    private fun requireCaller() {
        if (!callerAllowed()) throw SecurityException("Caller is not a fleet app")
    }

    // ── Calls ────────────────────────────────────────────────────────────────

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        requireCaller()
        val identity = Binder.clearCallingIdentity()
        return try {
            val enabled = remoteBuildsEnabled()
            // Switched off in Settings: say so, and accept nothing new. Jobs
            // already here can still be read, cancelled and deleted.
            if (!enabled && method in setOf("prepare", "create", "start")) return fail(SWITCHED_OFF)
            when (method) {
                "status" -> ok(status().put("enabled", enabled))
                "prepare" -> ok(JSONObject().put("started", deps.jobs().prepareToolchain()))
                "create" -> create(extras ?: Bundle.EMPTY)
                "start" -> job(arg) { id ->
                    deps.jobs().start(id).fold({ ok(describe(it, extras)) }, { fail(it.message ?: "Could not start") })
                }
                "poll" -> job(arg) { id -> ok(describe(deps.jobs().get(id)!!, extras)) }
                "cancel" -> job(arg) { id -> ok(JSONObject().put("cancelled", deps.jobs().cancel(id))) }
                "delete" -> job(arg) { id -> ok(JSONObject().put("deleted", deps.jobs().delete(id))) }
                "list" -> ok(JSONObject().put("jobs", JSONArray().apply {
                    deps.jobs().jobs.value.values.sortedByDescending { it.createdAt }
                        .forEach { put(BuildJobManager.toJson(it)) }
                }))
                else -> fail("Unknown method: $method")
            }
        } catch (e: Exception) {
            fail("${e.javaClass.simpleName}: ${e.message}")
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun remoteBuildsEnabled(): Boolean =
        runBlocking { deps.settings().settings.first().remoteBuildsEnabled }

    private fun ok(json: JSONObject) = Bundle().apply {
        putBoolean("ok", true)
        putString("json", json.toString())
    }

    private fun fail(message: String) = Bundle().apply {
        putBoolean("ok", false)
        putString("error", message)
        putString("json", JSONObject().put("error", message).toString())
    }

    private inline fun job(id: String?, block: (String) -> Bundle): Bundle {
        if (id == null || !BuildJobManager.isValidId(id) || deps.jobs().get(id) == null) return fail("No such job")
        return block(id)
    }

    private fun create(extras: Bundle): Bundle {
        val tasks: List<String> = when (val raw = extras.get("tasks")) {
            null -> listOf("assembleDebug")
            is Array<*> -> raw.map { it.toString() }
            is Collection<*> -> raw.map { it.toString() }
            else -> raw.toString().split(' ', ',').filter { it.isNotBlank() }
        }
        fun flag(key: String) = extras.get(key)?.toString()?.equals("true", ignoreCase = true) == true
        val request = BuildRequest(
            tasks = tasks,
            projectKey = extras.getString("projectKey"),
            includeUnsigned = flag("includeUnsigned"),
            stacktrace = flag("stacktrace"),
            jdk = extras.get("jdk")?.toString()?.toIntOrNull() ?: ToolchainRegistry.DEFAULT_JDK,
            publishToUserOutput = false
        )
        request.problem()?.let { return fail(it) }
        deps.installer().unsupportedReason?.let { return fail(it) }
        val gradleVersion = extras.getString("gradleVersion")
        if (gradleVersion != null && !Regex("""\d+\.\d+(\.\d+)?""").matches(gradleVersion)) {
            return fail("Not a Gradle version: $gradleVersion")
        }
        val compileSdk = extras.get("compileSdk")?.toString()?.let {
            it.toIntOrNull()?.takeIf { level -> AndroidPlatforms.find(level.toString()) != null }
                ?: return fail("Not an Android platform this app can download: $it")
        }
        val job = deps.jobs().create(
            request = request,
            label = extras.getString("label") ?: request.projectKey ?: "Remote build",
            source = "remote",
            gradleVersion = gradleVersion,
            compileSdk = compileSdk
        )
        return ok(BuildJobManager.toJson(job))
    }

    private fun describe(job: BuildJobManager.BuildJob, extras: Bundle?): JSONObject {
        val json = BuildJobManager.toJson(job)
        val log = deps.jobs().logFile(job.id)
        json.put("logSize", if (log.isFile) log.length() else 0)
        val tail = (extras?.get("logTail")?.toString()?.toIntOrNull() ?: 0).coerceIn(0, MAX_LOG_TAIL)
        if (tail > 0 && log.isFile) {
            RandomAccessFile(log, "r").use { file ->
                val start = (file.length() - tail).coerceAtLeast(0)
                val bytes = ByteArray((file.length() - start).toInt())
                file.seek(start)
                file.readFully(bytes)
                json.put("logTail", String(bytes, Charsets.UTF_8))
            }
        }
        return json
    }

    private fun status(): JSONObject {
        val ctx = context!!
        val memory = ActivityManager.MemoryInfo().also {
            (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
        }
        val ramMb = memory.totalMem / (1024 * 1024)
        val cores = Runtime.getRuntime().availableProcessors()
        val plan = BuildSizing.plan(ramMb, cores, Process.is64Bit())
        val jobs = deps.jobs()
        val active = jobs.jobs.value.values.firstOrNull { it.state == BuildJobManager.State.RUNNING }
        val power = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        return JSONObject().apply {
            put("apiVersion", API_VERSION)
            put("package", ctx.packageName)
            put("versionName", BuildConfig.VERSION_NAME)
            put("versionCode", BuildConfig.VERSION_CODE)
            put("androidSdk", Build.VERSION.SDK_INT)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("abi", if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS.firstOrNull() else Build.SUPPORTED_32_BIT_ABIS.firstOrNull())
            put("is64Bit", Process.is64Bit())
            put("supported", deps.installer().unsupportedReason == null)
            put("unsupportedReason", deps.installer().unsupportedReason ?: JSONObject.NULL)
            put("toolchainReady", deps.installer().isReady())
            put("preparing", jobs.preparing.value?.toDouble() ?: JSONObject.NULL)
            put("prepareError", jobs.lastPrepareError ?: JSONObject.NULL)
            put("busy", jobs.isBusy)
            put("activeJob", active?.id ?: JSONObject.NULL)
            put("queued", jobs.jobs.value.values.count { it.state == BuildJobManager.State.QUEUED })
            put("ramMb", ramMb)
            put("cores", cores)
            put("heapMb", plan.heapMb)
            put("workers", plan.workers)
            put("freeBytes", StatFs(ctx.filesDir.path).availableBytes)
            put("backgroundReady", power.isIgnoringBatteryOptimizations(ctx.packageName))
            put("jdks", JSONArray(ToolchainRegistry.SUPPORTED_JDKS.filter { deps.registry().isJdkReady(it) }))
            put("platformsInstalled", JSONArray(deps.sdk().installedPlatforms()))
            put("platformsAvailable", JSONArray(AndroidPlatforms.keys()))
            put("maxInputBytes", BuildJobManager.MAX_INPUT_BYTES)
        }
    }

    // ── Files ────────────────────────────────────────────────────────────────

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        requireCaller()
        val parts = uri.pathSegments
        if (parts.size < 3 || parts[0] != "jobs" || !BuildJobManager.isValidId(parts[1])) {
            throw FileNotFoundException("Unknown path")
        }
        val jobs = deps.jobs()
        val job = jobs.get(parts[1]) ?: throw FileNotFoundException("No such job")
        return when {
            parts[2] == "input" && parts.size == 3 -> {
                if (!remoteBuildsEnabled()) throw SecurityException(SWITCHED_OFF)
                if (!mode.startsWith("w")) throw SecurityException("The input can only be written")
                if (job.state != BuildJobManager.State.CREATED) throw IllegalStateException("The job has already started")
                if (StatFs(context!!.filesDir.path).availableBytes < MIN_FREE_BYTES) {
                    throw IllegalStateException("Not enough free storage on the device")
                }
                val file = jobs.inputFile(job.id).apply { parentFile?.mkdirs() }
                ParcelFileDescriptor.open(
                    file,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or
                        ParcelFileDescriptor.MODE_WRITE_ONLY
                )
            }
            parts[2] == "log" && parts.size == 3 -> readOnly(mode, jobs.logFile(job.id))
            parts[2] == "artifact" && parts.size == 4 ->
                readOnly(mode, jobs.artifactFile(job.id, parts[3]) ?: throw FileNotFoundException("No such artifact"))
            else -> throw FileNotFoundException("Unknown path")
        }
    }

    private fun readOnly(mode: String, file: File): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read only")
        if (!file.isFile) throw FileNotFoundException("Not available yet")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = when {
        uri.lastPathSegment?.endsWith(".apk") == true -> "application/vnd.android.package-archive"
        uri.lastPathSegment == "log" -> "text/plain"
        else -> "application/octet-stream"
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val API_VERSION = 1
        private const val SWITCHED_OFF = "Remote builds are switched off in Android Compiler's settings"
        private const val MIN_FREE_BYTES = 1024L * 1024 * 1024
        private const val MAX_LOG_TAIL = 64 * 1024
    }
}

/**
 * Bound by a fleet app for as long as its job runs. Being bound by a running
 * app keeps this app's process alive and unfrozen; the service does nothing
 * else. Only apps holding the signature permission can bind (see the manifest).
 */
class BuildNodeKeepAliveService : Service() {
    private val binder = Binder()
    override fun onBind(intent: Intent?): IBinder = binder
}
