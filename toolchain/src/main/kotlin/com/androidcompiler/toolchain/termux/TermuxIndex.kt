package com.androidcompiler.toolchain.termux

/** One entry of a Termux `Packages` index. */
data class TermuxPackage(
    val name: String,
    val version: String,
    /** Path below the repository root, e.g. `pool/main/z/zlib/zlib_1.4_aarch64.deb`. */
    val filename: String,
    val size: Long,
    val sha256: String,
    val depends: List<String>
)

/**
 * Pure helpers for the Termux package index (no Android or network code, so
 * they run in plain unit tests).
 */
object TermuxIndex {

    /** The folder every Termux package installs under. */
    const val TERMUX_PREFIX = "/data/data/com.termux/files/usr"

    /** Android ABI name → Termux architecture name. Null when Termux has no packages for it. */
    fun archForAbi(abi: String): String? = when (abi) {
        "arm64-v8a" -> "aarch64"
        "armeabi-v7a", "armeabi" -> "arm"
        "x86_64" -> "x86_64"
        "x86" -> "i686"
        else -> null
    }

    /**
     * Parses a `Packages` file. [wanted] limits what is kept in memory (the
     * full index is about 2 MB and lists thousands of packages); pass null to
     * keep everything.
     */
    fun parse(lines: Sequence<String>, wanted: ((String) -> Boolean)? = null): Map<String, TermuxPackage> {
        val result = LinkedHashMap<String, TermuxPackage>()
        val fields = HashMap<String, String>()
        fun flush() {
            val name = fields["Package"]
            val file = fields["Filename"]
            if (name != null && file != null && (wanted == null || wanted(name))) {
                result[name] = TermuxPackage(
                    name = name,
                    version = fields["Version"].orEmpty(),
                    filename = file,
                    size = fields["Size"]?.toLongOrNull() ?: -1L,
                    sha256 = fields["SHA256"].orEmpty(),
                    depends = parseDepends(fields["Depends"]) + parseDepends(fields["Pre-Depends"])
                )
            }
            fields.clear()
        }
        for (line in lines) {
            if (line.isBlank()) {
                flush()
                continue
            }
            if (line[0] == ' ' || line[0] == '\t') continue // continuation of a long field
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            fields[line.substring(0, colon)] = line.substring(colon + 1).trim()
        }
        flush()
        return result
    }

    /** `a, b (>= 1.0), c | d` → `[a, b, c]` (first alternative, version limits dropped). */
    fun parseDepends(value: String?): List<String> {
        if (value.isNullOrBlank()) return emptyList()
        return value.split(',').mapNotNull { item ->
            item.substringBefore('|').substringBefore('(').trim().takeIf { it.isNotEmpty() }
        }
    }

    /**
     * [roots] plus everything they depend on, in a stable order. Packages in
     * [exclude] are left out together with anything only they need.
     *
     * @throws IllegalStateException when a needed package is not in the index.
     */
    fun closure(
        index: Map<String, TermuxPackage>,
        roots: List<String>,
        exclude: Set<String> = emptySet()
    ): List<TermuxPackage> {
        val seen = LinkedHashMap<String, TermuxPackage>()
        val queue = ArrayDeque(roots)
        while (queue.isNotEmpty()) {
            val name = queue.removeFirst()
            if (name in seen || name in exclude) continue
            val pkg = index[name] ?: throw IllegalStateException("Package \"$name\" is not in the Termux index")
            seen[name] = pkg
            queue.addAll(pkg.depends)
        }
        return seen.values.toList()
    }

    /** `17.0.21.1` → 17, `1:2026.12.03` → 2026, `21.0.13.1-2` → 21. Null when there is no number. */
    fun majorVersion(version: String): Int? =
        version.substringAfter(':').takeWhile { it.isDigit() }.toIntOrNull()
}
