package com.androidcompiler.toolchain.pipeline

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ProjectExtractor @Inject constructor() {
    fun extract(zipPath: String, buildDir: File): File {
        val projectDir = File(buildDir, "project").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        var entries = 0
        var total = 0L
        ZipInputStream(File(zipPath).inputStream().buffered()).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            while (entry != null) {
                if (++entries > MAX_ENTRIES) throw SecurityException("The ZIP has more than $MAX_ENTRIES entries")
                val outFile = File(projectDir, entry.name)
                // Security: prevent zip slip
                if (!outFile.canonicalPath.startsWith(projectDir.canonicalPath + File.separator) &&
                    outFile.canonicalPath != projectDir.canonicalPath) {
                    throw SecurityException("Zip entry outside target dir: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        val buffer = ByteArray(1 shl 16)
                        while (true) {
                            val n = zis.read(buffer)
                            if (n < 0) break
                            total += n
                            // A small ZIP can unpack to an enormous size; stop before the disk fills.
                            if (total > MAX_UNPACKED_BYTES) throw SecurityException("The ZIP unpacks to more than 4 GB")
                            fos.write(buffer, 0, n)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        // A project zipped as one top-level folder: build inside that folder.
        val children = projectDir.listFiles() ?: return projectDir
        if (children.size == 1 && children[0].isDirectory) {
            return children[0]
        }
        return projectDir
    }

    private companion object {
        const val MAX_ENTRIES = 200_000
        const val MAX_UNPACKED_BYTES = 4L * 1024 * 1024 * 1024
    }
}

// Utility function for executing native processes (AAPT2)
fun findManifest(projectDir: File): File? {
    val candidates = listOf(
        "app/src/main/AndroidManifest.xml",
        "src/main/AndroidManifest.xml",
        "AndroidManifest.xml"
    )
    return candidates.map { File(projectDir, it) }.firstOrNull { it.exists() }
}

fun findNextIncrementalFile(outputDir: File, baseName: String): File {
    val base = File(outputDir, "$baseName.apk")
    if (!base.exists()) return base

    var version = 2
    while (true) {
        val candidate = File(outputDir, "${baseName}_v$version.apk")
        if (!candidate.exists()) return candidate
        version++
        if (version > 9999) return File(outputDir, "${baseName}_${System.currentTimeMillis()}.apk")
    }
}

data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String)

fun executeProcess(vararg command: String): ProcessResult {
    // One merged stream: reading stdout and stderr one after the other can
    // deadlock when the program fills the pipe that is not being read.
    val process = ProcessBuilder(*command).redirectErrorStream(true).start()
    process.outputStream.close()
    val output = process.inputStream.bufferedReader().readText()
    return ProcessResult(process.waitFor(), output, "")
}
