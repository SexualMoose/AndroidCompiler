package com.androidcompiler.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/**
 * Downloads one file safely.
 *
 * The bytes go to `<name>.part` next to the target and the target only appears
 * once the download is complete and (when a checksum or size is given) verified,
 * so a failed or interrupted download can never be mistaken for an installed
 * file. An interrupted download resumes from where it stopped. Transient
 * failures are retried.
 *
 * (The class keeps its old name; it no longer splits a file into parallel
 * chunks. That code wrote unchecked range responses into a pre-sized file,
 * which could leave a full-length file of garbage behind.)
 */
@Singleton
class ChunkedDownloader @Inject constructor() {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * @param expectedSha256 lower- or upper-case hex; the download fails when the
     *   finished file does not match.
     * @param expectedSize the download fails when the finished file has another size.
     */
    suspend fun download(
        url: String,
        outputFile: File,
        expectedSha256: String? = null,
        expectedSize: Long? = null,
        expectedSha1: String? = null,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        val part = File(outputFile.parentFile, outputFile.name + ".part")
        outputFile.parentFile?.mkdirs()
        var lastError: Exception? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                // A partial file is continued only when the result is checked
                // against a hash; otherwise two versions of a file that changed
                // on the server could be joined and accepted.
                if (expectedSha256 == null && expectedSha1 == null) part.delete()
                fetch(url, part, expectedSize, onProgress)
                verify(part, expectedSha256, expectedSha1, expectedSize, url)
                if (outputFile.exists() && !outputFile.delete()) {
                    throw IOException("Could not replace ${outputFile.name}")
                }
                if (!part.renameTo(outputFile)) {
                    part.copyTo(outputFile, overwrite = true)
                    part.delete()
                }
                return@withContext Result.success(outputFile)
            } catch (e: CancellationException) {
                throw e
            } catch (e: PermanentDownloadException) {
                part.delete()
                return@withContext Result.failure(e)
            } catch (e: Exception) {
                lastError = e
                if (e is VerificationException) part.delete()
                if (attempt < MAX_ATTEMPTS) delay(1000L * attempt * attempt)
            }
        }
        part.delete()
        Result.failure(lastError ?: IOException("Download failed: $url"))
    }

    private suspend fun fetch(
        url: String,
        part: File,
        expectedSize: Long?,
        onProgress: (Long, Long) -> Unit
    ) {
        var have = if (part.exists()) part.length() else 0L
        if (expectedSize != null && have > expectedSize) {
            part.delete()
            have = 0L
        }
        if (expectedSize != null && have == expectedSize && have > 0) return

        val builder = Request.Builder().url(url)
        if (have > 0) builder.header("Range", "bytes=$have-")
        client.newCall(builder.build()).execute().use { response ->
            val code = response.code
            if (code == 416 && have > 0) {
                // Our partial file is longer than the server's file: start over.
                part.delete()
                throw IOException("Server rejected the resume point for $url; restarting")
            }
            if (code == 404 || code == 410 || code == 403) {
                throw PermanentDownloadException("HTTP $code for $url")
            }
            if (!response.isSuccessful) throw IOException("HTTP $code for $url")
            val body = response.body ?: throw IOException("Empty response for $url")
            val resumed = code == 206 && have > 0 &&
                response.header("Content-Range")?.startsWith("bytes $have-") == true
            if (!resumed) have = 0L
            val bodyLength = body.contentLength()
            val total = expectedSize ?: if (bodyLength >= 0) have + bodyLength else -1L

            RandomAccessFile(part, "rw").use { raf ->
                raf.setLength(have)
                raf.seek(have)
                val buffer = ByteArray(BUFFER_SIZE)
                var downloaded = have
                var lastReport = 0L
                body.byteStream().use { input ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        raf.write(buffer, 0, n)
                        downloaded += n
                        if (downloaded - lastReport >= REPORT_EVERY) {
                            lastReport = downloaded
                            onProgress(downloaded, total)
                        }
                    }
                }
                onProgress(downloaded, total)
                if (bodyLength >= 0 && downloaded != (if (resumed) have + bodyLength else bodyLength)) {
                    throw IOException("Connection closed early for $url")
                }
            }
        }
    }

    private fun verify(part: File, expectedSha256: String?, expectedSha1: String?, expectedSize: Long?, url: String) {
        if (!part.exists() || part.length() == 0L) throw VerificationException("Empty download: $url")
        if (expectedSize != null && part.length() != expectedSize) {
            throw VerificationException(
                "Wrong size for $url: got ${part.length()} bytes, expected $expectedSize"
            )
        }
        if (!expectedSha256.isNullOrBlank()) {
            val actual = digest(part, "SHA-256")
            if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                throw VerificationException("Checksum mismatch for $url (got $actual)")
            }
        }
        if (!expectedSha1.isNullOrBlank()) {
            val actual = digest(part, "SHA-1")
            if (!actual.equals(expectedSha1.trim(), ignoreCase = true)) {
                throw VerificationException("Checksum mismatch for $url (got $actual)")
            }
        }
    }

    /** The file was fetched but is not the file we asked for. */
    class VerificationException(message: String) : IOException(message)

    /** Retrying cannot help (the server says the file is not there). */
    class PermanentDownloadException(message: String) : IOException(message)

    companion object {
        private const val MAX_ATTEMPTS = 4
        private const val BUFFER_SIZE = 128 * 1024
        private const val REPORT_EVERY = 512L * 1024

        fun sha256(file: File): String = digest(file, "SHA-256")

        fun digest(file: File, algorithm: String): String {
            val digest = MessageDigest.getInstance(algorithm)
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
