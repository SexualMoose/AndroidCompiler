package com.androidcompiler.toolchain.pipeline

import com.androidcompiler.toolchain.registry.ToolchainRegistry

/** What to build, beyond the project itself. */
data class BuildRequest(
    /** Gradle tasks to run, for example `assembleDebug` or `:app:assembleFleet`. */
    val tasks: List<String> = listOf("assembleDebug"),
    /**
     * A stable name for the project. Builds with the same key share their
     * build folders, so a repeat build only redoes what changed.
     */
    val projectKey: String? = null,
    /** Also return APKs that Gradle left unsigned (a release build with no signing set up). */
    val includeUnsigned: Boolean = false,
    /** Ask Gradle for full stack traces on failure. */
    val stacktrace: Boolean = false,
    /** Java version that runs Gradle. */
    val jdk: Int = ToolchainRegistry.DEFAULT_JDK,
    /** Copy the result into the user's output folder (in-app builds). */
    val publishToUserOutput: Boolean = true
) {
    /** Null when the request is acceptable, else what is wrong with it. */
    fun problem(): String? = when {
        tasks.isEmpty() -> "No Gradle task given"
        tasks.size > MAX_TASKS -> "Too many Gradle tasks (${tasks.size}); the limit is $MAX_TASKS"
        tasks.any { !isValidTask(it) } -> "Not a valid Gradle task name: ${tasks.first { !isValidTask(it) }.take(60)}"
        projectKey != null && !isValidKey(projectKey) -> "Not a valid project key"
        jdk !in ToolchainRegistry.SUPPORTED_JDKS -> "Java $jdk is not available (choose ${ToolchainRegistry.SUPPORTED_JDKS})"
        else -> null
    }

    companion object {
        const val MAX_TASKS = 8
        private val TASK = Regex("""^:?[A-Za-z][A-Za-z0-9_\-]*(:[A-Za-z][A-Za-z0-9_\-]*)*$""")
        private val KEY = Regex("""^[A-Za-z0-9][A-Za-z0-9._\-]{0,63}$""")

        /**
         * Only plain task paths. Anything starting with `-` would be read by
         * Gradle as an option (`--init-script`, `-D…`), which a caller must not
         * be able to pass.
         */
        fun isValidTask(task: String): Boolean = task.length <= 120 && TASK.matches(task)

        fun isValidKey(key: String): Boolean = KEY.matches(key) && key != "." && key != ".."

        /** Turns any name into a valid key (used for projects loaded in the app). */
        fun keyFor(name: String): String {
            val cleaned = name.map { if (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._-") it else '_' }
                .joinToString("").trimStart('.', '_', '-')
            if (cleaned == name && isValidKey(cleaned)) return cleaned
            // Letters that had to be replaced (accents, other scripts, spaces):
            // a short hash keeps two such names apart.
            return cleaned.take(54).ifEmpty { "project" } + "-" + Integer.toHexString(name.hashCode())
        }
    }
}

/** How much memory and how many parallel workers a build gets on this device. */
object BuildSizing {
    data class Plan(val heapMb: Int, val workers: Int, val serialGc: Boolean, val codeCacheMb: Int?)

    /**
     * @param totalRamMb the device's memory.
     * @param cores processors available to the app.
     * @param is64Bit whether the build tools run as 64-bit programs.
     */
    fun plan(totalRamMb: Long, cores: Int, is64Bit: Boolean): Plan {
        // Under half the device's memory: the rest is for Android, the app
        // itself and the helper programs a build starts (AAPT2).
        var heap = (totalRamMb * 45 / 100).coerceIn(768, 6144).toInt()
        // A 32-bit program has about 3 GB of address space for everything.
        if (!is64Bit) heap = heap.coerceAtMost(1024)
        heap = heap / 64 * 64
        var workers = minOf(cores - 1, heap / 768).coerceIn(1, 6)
        if (!is64Bit) workers = workers.coerceAtMost(2)
        return Plan(
            heapMb = heap,
            workers = workers,
            serialGc = !is64Bit || heap <= 1536 || cores <= 2,
            codeCacheMb = if (is64Bit) null else 128
        )
    }
}
