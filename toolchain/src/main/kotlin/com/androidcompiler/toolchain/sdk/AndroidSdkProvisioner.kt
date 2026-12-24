package com.androidcompiler.toolchain.sdk

import android.content.Context
import android.system.Os
import com.androidcompiler.network.ChunkedDownloader
import com.androidcompiler.toolchain.registry.AndroidPlatforms
import com.androidcompiler.toolchain.registry.ToolchainRegistry
import com.androidcompiler.toolchain.termux.DebExtractor
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds the Android SDK folder that Gradle is pointed at (`sdk.dir`).
 *
 * Platforms are Google's real platform packages, downloaded the first time a
 * project asks for that `compileSdk` and checked against Google's published
 * checksum. Build-Tools cannot be the real thing (Google ships them for
 * desktop processors only), so the folders hold our AAPT2 and placeholders for
 * tools a normal build does not run.
 */
@Singleton
class AndroidSdkProvisioner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val registry: ToolchainRegistry,
    private val downloader: ChunkedDownloader
) {
    private val lock = Mutex()

    val sdkRoot: File get() = File(context.filesDir, "android-sdk")

    fun platformDir(key: String): File = File(sdkRoot, "platforms/android-$key")

    fun isPlatformInstalled(key: String): Boolean {
        val platform = AndroidPlatforms.find(key) ?: return false
        return File(platformDir(platform.key), COMPLETE_MARKER).exists()
    }

    fun installedPlatforms(): List<String> = AndroidPlatforms.keys().filter { isPlatformInstalled(it) }

    /**
     * Makes sure the platform for [compileSdk] is installed.
     * @return the platform folder.
     */
    suspend fun ensurePlatform(
        compileSdk: String,
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        val platform = AndroidPlatforms.find(compileSdk)
            ?: return@withContext Result.failure(
                IOException(
                    "compileSdk $compileSdk is not available on this device. " +
                        "Available: ${AndroidPlatforms.keys().joinToString(", ")}."
                )
            )
        lock.withLock {
            val dir = platformDir(platform.key)
            if (File(dir, COMPLETE_MARKER).exists()) return@withLock Result.success(dir)
            onLog("Downloading Android platform ${platform.key} (${platform.size / 1_000_000} MB)")
            val zip = File(context.cacheDir, platform.zip)
            val download = downloader.download(
                url = platform.url,
                outputFile = zip,
                expectedSize = platform.size,
                expectedSha1 = platform.sha1
            ) { got, total -> if (total > 0) onProgress(0.85f * got / total) }
            if (download.isFailure) {
                return@withLock Result.failure(
                    IOException("Could not download Android platform ${platform.key}: " +
                        download.exceptionOrNull()?.message, download.exceptionOrNull())
                )
            }
            try {
                dir.deleteRecursively()
                val count = unzipPlatform(zip, dir)
                if (!File(dir, "android.jar").exists()) throw IOException("android.jar missing from ${platform.zip}")
                File(dir, "package.xml").writeText(packageXml(platform))
                File(dir, COMPLETE_MARKER).writeText(platform.zip + "\n")
                onLog("Android platform ${platform.key} installed ($count files)")
                onProgress(1f)
                Result.success(dir)
            } catch (e: Exception) {
                dir.deleteRecursively()
                Result.failure(IOException("Could not unpack Android platform ${platform.key}: ${e.message}", e))
            } finally {
                zip.delete()
            }
        }
    }

    /** Unpacks a platform zip, dropping its single top-level folder and the emulator skins. */
    private fun unzipPlatform(zip: File, dir: File): Int {
        dir.mkdirs()
        val root = dir.canonicalPath + File.separator
        var count = 0
        ZipInputStream(zip.inputStream().buffered(1 shl 16)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                val rel = entry.name.substringAfter('/', "")
                if (rel.isEmpty() || rel.startsWith("skins/") || rel.startsWith("templates/")) continue
                val target = File(dir, rel)
                if (!target.canonicalPath.startsWith(root)) throw IOException("Bad path in platform zip: ${entry.name}")
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    target.outputStream().use { input.copyTo(it, 1 shl 16) }
                    count++
                }
            }
        }
        return count
    }

    /** The small description file the SDK tools normally write next to an installed package. */
    private fun packageXml(platform: AndroidPlatforms.Platform): String = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <ns2:repository xmlns:ns2="http://schemas.android.com/repository/android/common/02" xmlns:ns11="http://schemas.android.com/sdk/android/repo/repository2/03">
        <localPackage path="platforms;${platform.folderName}" obsolete="false">
        <type-details xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="ns11:platformDetailsType">
        <api-level>${platform.apiLevel}</api-level><layoutlib api="15"/>
        </type-details>
        <revision><major>1</major></revision>
        <display-name>Android SDK Platform ${platform.key}</display-name>
        </localPackage>
        </ns2:repository>
    """.trimIndent() + "\n"

    /**
     * Writes the Build-Tools folders and licence files. Cheap; called before
     * every build because the AAPT2 link has to follow app updates.
     *
     * @param extraBuildTools a `buildToolsVersion` named by the project, if any.
     */
    fun prepareBuildTools(extraBuildTools: String? = null) {
        val aapt2 = registry.getAapt2Binary()
        val versions = (AndroidPlatforms.buildToolsVersions + listOfNotNull(extraBuildTools)).distinct()
        for (version in versions) {
            val dir = File(sdkRoot, "build-tools/$version").apply { mkdirs() }
            File(dir, "source.properties").writeText(
                "Pkg.Revision=$version\nPkg.Path=build-tools;$version\nPkg.Desc=Android SDK Build-Tools $version\n"
            )
            val link = File(dir, "aapt2")
            val current = try { Os.readlink(link.path) } catch (_: Exception) { null }
            if (current != aapt2.path) {
                DebExtractor.removeExisting(link)
                Os.symlink(aapt2.path, link.path)
            }
            for (tool in PLACEHOLDER_TOOLS) {
                val stub = File(dir, tool)
                if (!stub.exists()) {
                    stub.writeText(
                        "#!/system/bin/sh\necho '$tool is not available in on-device builds' >&2\nexit 1\n"
                    )
                    stub.setExecutable(true, true)
                }
            }
            for (jar in PLACEHOLDER_JARS) {
                val file = File(dir, jar)
                if (!file.exists()) {
                    file.parentFile?.mkdirs()
                    file.writeBytes(emptyJar())
                }
            }
            File(dir, "renderscript/lib").mkdirs()
            File(dir, "renderscript/include").mkdirs()
        }
        // Android Gradle Plugin warns when this folder is absent; a build never runs adb.
        val platformTools = File(sdkRoot, "platform-tools").apply { mkdirs() }
        File(platformTools, "source.properties").writeText(
            "Pkg.Revision=36.0.0\nPkg.Path=platform-tools\nPkg.Desc=Android SDK Platform-Tools\n"
        )
        val licenses = File(sdkRoot, "licenses").apply { mkdirs() }
        File(licenses, "android-sdk-license").writeText(
            "\n24333f8a63b6825ea9c5514f83c2829b004d1fee\n" +
                "\n84831b9409646a918e30573bab4c9c91346d8abd\n" +
                "\nd975f751698a77b662f1254ddbeed3901e976f5a\n"
        )
        File(licenses, "android-sdk-preview-license").writeText("\n84831b9409646a918e30573bab4c9c91346d8abd\n")
    }

    private fun emptyJar(): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        java.util.jar.JarOutputStream(bytes, java.util.jar.Manifest()).close()
        return bytes.toByteArray()
    }

    companion object {
        private const val COMPLETE_MARKER = ".ac-complete"
        private val PLACEHOLDER_TOOLS = listOf(
            "aapt", "aidl", "dexdump", "split-select", "llvm-rs-cc", "zipalign", "apksigner"
        )
        private val PLACEHOLDER_JARS = listOf("core-lambda-stubs.jar", "lib/d8.jar", "lib/apksigner.jar")
    }
}
