package com.androidcompiler.toolchain.termux

import android.content.Context
import android.os.Build
import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.androidcompiler.network.ChunkedDownloader
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Installs Termux packages (the Bionic-linked OpenJDK, AAPT2 and their
 * libraries) into a private prefix folder, and makes their programs runnable.
 *
 * Android 10 and later refuse to exec a file from an app's data folder. The
 * APK therefore ships one tiny program, `libacexec.so` (source in `native/`),
 * in its native library folder, which is the one place an app may exec from.
 * Each installed program `bin/x` is renamed `bin/x.real` and `bin/x` becomes a
 * symlink to `libacexec.so`, which starts `x.real` through the system linker.
 * Nothing in the APK depends on the version of the downloaded tools, so they
 * can be updated without a new APK.
 */
@Singleton
class TermuxPackageInstaller @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloader: ChunkedDownloader
) {
    /** The ABI this process runs as (a 64-bit device can still run a 32-bit app). */
    val abi: String
        get() {
            val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
            return abis.firstOrNull() ?: Build.SUPPORTED_ABIS.first()
        }

    /** Termux architecture for [abi]; null when this device cannot be a build node. */
    val arch: String? get() = TermuxIndex.archForAbi(abi)

    /** The exec helper shipped in the APK; null when the APK has none for this ABI. */
    fun launcher(): File? =
        File(context.applicationInfo.nativeLibraryDir, LAUNCHER_NAME).takeIf { it.exists() }

    private val workDir: File get() = File(context.cacheDir, "termux").apply { mkdirs() }

    /** Downloads (or reuses a copy younger than six hours of) the package index for this device. */
    suspend fun loadIndex(forceRefresh: Boolean = false): Map<String, TermuxPackage> = withContext(Dispatchers.IO) {
        val arch = arch ?: throw IOException("Unsupported device ABI: $abi")
        val file = File(workDir, "Packages-$arch")
        val fresh = file.exists() && file.length() > 0 &&
            System.currentTimeMillis() - file.lastModified() < INDEX_MAX_AGE_MS
        if (forceRefresh || !fresh) {
            var error: Throwable? = null
            var done = false
            for (base in REPOSITORIES) {
                val result = downloader.download("$base/dists/stable/main/binary-$arch/Packages", file)
                if (result.isSuccess) { done = true; break }
                error = result.exceptionOrNull()
            }
            if (!done && !(file.exists() && file.length() > 0)) {
                throw IOException("Could not download the Termux package index: ${error?.message}", error)
            }
        }
        file.bufferedReader().useLines { TermuxIndex.parse(it) }
    }

    /**
     * Installs [roots] and what they depend on into [prefix]. Every package is
     * checked against the SHA-256 in the index before it is unpacked.
     *
     * @return the packages installed.
     */
    suspend fun install(
        roots: List<String>,
        prefix: File,
        exclude: Set<String> = emptySet(),
        skip: (String) -> Boolean = { false },
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {},
        beforeUnpack: () -> Unit = {}
    ): List<TermuxPackage> = withContext(Dispatchers.IO) {
        var refreshed = false
        var packages = try {
            TermuxIndex.closure(loadIndex(), roots, exclude)
        } catch (e: IllegalStateException) {
            // A stale cached index can miss a new dependency: refresh once.
            refreshed = true
            TermuxIndex.closure(loadIndex(forceRefresh = true), roots, exclude)
        }
        val debDir = File(workDir, "debs").apply { mkdirs() }
        // 1. Download and check every package before anything is unpacked, so a
        //    failed download leaves the installed copy as it was.
        val debs = try {
            downloadAll(packages, debDir, onProgress, onLog)
        } catch (e: IOException) {
            // The repository replaces a package file when it is updated, so a
            // cached index can name a file that is gone: refresh once.
            if (refreshed) throw e
            onLog("A package could not be downloaded; reading the package list again")
            packages = TermuxIndex.closure(loadIndex(forceRefresh = true), roots, exclude)
            downloadAll(packages, debDir, onProgress, onLog)
        }

        // 2. Unpack.
        beforeUnpack()
        prefix.mkdirs()
        packages.forEachIndexed { i, pkg ->
            coroutineContext.ensureActive()
            val written = DebExtractor.extract(debs[i], prefix, skip)
            debs[i].delete()
            onLog("Installed ${pkg.name} ${pkg.version} ($written entries)")
            onProgress(0.8f + 0.15f * (i + 1) / packages.size)
        }
        packages
    }

    private suspend fun downloadAll(
        packages: List<TermuxPackage>,
        debDir: File,
        onProgress: (Float) -> Unit,
        onLog: (String) -> Unit
    ): List<File> {
        val totalBytes = packages.sumOf { it.size.coerceAtLeast(0) }.coerceAtLeast(1)
        var doneBytes = 0L
        return packages.map { pkg ->
            if (pkg.sha256.isBlank()) throw IOException("The package list has no checksum for ${pkg.name}")
            val deb = File(debDir, pkg.filename.substringAfterLast('/').replace(':', '_'))
            // A copy already downloaded and checked by an interrupted install is reused.
            var ok = deb.isFile && deb.length() == pkg.size &&
                ChunkedDownloader.sha256(deb).equals(pkg.sha256, ignoreCase = true)
            if (!ok) onLog("Downloading ${pkg.name} ${pkg.version} (${pkg.size / 1024} KB)")
            var error: Throwable? = null
            for (base in if (ok) emptyList() else REPOSITORIES) {
                val result = downloader.download(
                    url = "$base/${pkg.filename}",
                    outputFile = deb,
                    expectedSha256 = pkg.sha256,
                    expectedSize = pkg.size.takeIf { it > 0 }
                ) { got, _ -> onProgress(((doneBytes + got).toFloat() / totalBytes * 0.8f).coerceIn(0f, 0.8f)) }
                if (result.isSuccess) { ok = true; break }
                error = result.exceptionOrNull()
                if (error is CancellationException) throw error
            }
            if (!ok) throw IOException("Could not download ${pkg.name}: ${error?.message}", error)
            doneBytes += pkg.size.coerceAtLeast(0)
            onProgress((doneBytes.toFloat() / totalBytes * 0.8f).coerceIn(0f, 0.8f))
            deb
        }
    }

    /**
     * Makes every program in [binDir] runnable (see the class comment). Safe to
     * call again at any time; it also repairs links after an app update, which
     * moves the native library folder.
     *
     * @return how many programs are linked, or -1 when the APK has no launcher.
     */
    fun linkPrograms(binDir: File): Int {
        val launcher = launcher() ?: return -1
        val entries = binDir.listFiles() ?: return 0
        for (file in entries) {
            if (file.name.endsWith(REAL_SUFFIX)) continue
            if (isRegularFile(file) && isElf(file)) {
                val real = File(binDir, file.name + REAL_SUFFIX)
                DebExtractor.removeExisting(real)
                if (!file.renameTo(real)) throw IOException("Could not prepare ${file.name}")
            }
        }
        var linked = 0
        for (real in binDir.listFiles().orEmpty()) {
            if (!real.name.endsWith(REAL_SUFFIX)) continue
            real.setReadable(true, true)
            real.setExecutable(true, true) // needed on Android 9, where it is exec'd directly
            val link = File(binDir, real.name.removeSuffix(REAL_SUFFIX))
            val current = try { Os.readlink(link.path) } catch (_: Exception) { null }
            if (current != launcher.path) {
                DebExtractor.removeExisting(link)
                Os.symlink(launcher.path, link.path)
            }
            linked++
        }
        return linked
    }

    private fun isRegularFile(file: File): Boolean = try {
        OsConstants.S_ISREG(Os.lstat(file.path).st_mode)
    } catch (_: Exception) {
        false
    }

    private fun isElf(file: File): Boolean = try {
        file.inputStream().use { input ->
            val magic = ByteArray(4)
            input.read(magic) == 4 && magic[0] == 0x7f.toByte() &&
                magic[1] == 'E'.code.toByte() && magic[2] == 'L'.code.toByte() && magic[3] == 'F'.code.toByte()
        }
    } catch (_: Exception) {
        false
    }

    companion object {
        const val LAUNCHER_NAME = "libacexec.so"
        const val REAL_SUFFIX = ".real"
        private const val INDEX_MAX_AGE_MS = 6L * 60 * 60 * 1000

        /** The official repository and its content-delivery-network copy. */
        val REPOSITORIES = listOf(
            "https://packages.termux.dev/apt/termux-main",
            "https://packages-cf.termux.dev/apt/termux-main"
        )
    }
}
