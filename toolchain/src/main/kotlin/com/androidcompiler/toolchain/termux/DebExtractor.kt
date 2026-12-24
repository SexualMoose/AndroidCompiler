package com.androidcompiler.toolchain.termux

import android.system.Os
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Unpacks a Termux `.deb` (an `ar` archive holding `data.tar.xz`) into a
 * prefix folder of ours. Everything Termux installs under
 * `/data/data/com.termux/files/usr` lands under [prefix] instead, and symlinks
 * that point into the Termux prefix are re-pointed the same way.
 *
 * Any error is thrown: a half-unpacked package must never look installed.
 */
object DebExtractor {

    private const val TAR_ROOT = "data/data/com.termux/files/usr/"

    /**
     * @param skip return true for a path (relative to the prefix) that should
     *   not be written, e.g. manual pages.
     * @return number of files, folders and links written.
     */
    fun extract(deb: File, prefix: File, skip: (String) -> Boolean = { false }): Int {
        BufferedInputStream(deb.inputStream(), 1 shl 16).use { input ->
            val magic = ByteArray(8)
            readFully(input, magic)
            if (String(magic, Charsets.US_ASCII) != "!<arch>\n") {
                throw IOException("${deb.name} is not a .deb file")
            }
            val header = ByteArray(60)
            while (true) {
                if (!readFullyOrEof(input, header)) break
                val name = String(header, 0, 16, Charsets.US_ASCII).trim().trimEnd('/')
                val size = String(header, 48, 10, Charsets.US_ASCII).trim().toLongOrNull()
                    ?: throw IOException("Bad archive header in ${deb.name}")
                if (name.startsWith("data.tar")) {
                    val member = BoundedInputStream(input, size)
                    val tar: InputStream = when {
                        name.endsWith(".xz") -> XZInputStream(member)
                        name.endsWith(".gz") -> java.util.zip.GZIPInputStream(member)
                        name == "data.tar" -> member
                        else -> throw IOException("Unsupported package compression: $name")
                    }
                    return extractTar(tar, prefix, skip)
                }
                skipFully(input, size + (size and 1L))
            }
        }
        throw IOException("${deb.name} has no data archive")
    }

    private fun extractTar(tar: InputStream, prefix: File, skip: (String) -> Boolean): Int {
        val prefixPath = prefix.canonicalPath
        prefix.mkdirs()
        val block = ByteArray(512)
        val buffer = ByteArray(1 shl 16)
        var longName: String? = null
        var longLink: String? = null
        var count = 0
        while (true) {
            if (!readFullyOrEof(tar, block)) break
            if (block.all { it == 0.toByte() }) break
            val size = parseOctal(block, 124, 12)
            val type = block[156].toInt().toChar()
            when (type) {
                'L' -> { longName = readString(tar, size); continue }
                'K' -> { longLink = readString(tar, size); continue }
                'x' -> {
                    val pax = parsePax(readString(tar, size))
                    pax["path"]?.let { longName = it }
                    pax["linkpath"]?.let { longLink = it }
                    continue
                }
                'g' -> { skipFully(tar, padded(size)); continue }
            }
            val headerName = cString(block, 0, 100)
            val headerPrefix = if (cString(block, 257, 5) == "ustar") cString(block, 345, 155) else ""
            val name = longName ?: if (headerPrefix.isEmpty()) headerName else "$headerPrefix/$headerName"
            val link = longLink ?: cString(block, 157, 100)
            val mode = parseOctal(block, 100, 8).toInt()
            longName = null
            longLink = null

            val rel = relativePath(name)
            val isFile = type == '0' || type == '\u0000' || type == '7'
            if (rel == null || rel.isEmpty() || skip(rel)) {
                if (isFile) skipFully(tar, padded(size))
                continue
            }
            val target = File(prefix, rel)
            val targetPath = target.canonicalFile.path
            if (targetPath != prefixPath && !targetPath.startsWith(prefixPath + File.separator)) {
                throw IOException("Package entry escapes the install folder: $name")
            }
            when {
                type == '5' -> target.mkdirs()
                isFile -> {
                    target.parentFile?.mkdirs()
                    removeExisting(target)
                    target.outputStream().use { out ->
                        var left = size
                        while (left > 0) {
                            val n = tar.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                            if (n < 0) throw EOFException("Package ended early at $name")
                            out.write(buffer, 0, n)
                            left -= n
                        }
                    }
                    skipFully(tar, padded(size) - size)
                    target.setReadable(true, true)
                    if (mode and 0b001_001_001 != 0) target.setExecutable(true, true)
                }
                type == '2' -> {
                    target.parentFile?.mkdirs()
                    removeExisting(target)
                    Os.symlink(mapLinkTarget(link, prefix), target.path)
                }
                type == '1' -> {
                    val source = relativePath(link)?.let { File(prefix, it) }
                    if (source == null || !source.exists()) throw IOException("Broken hard link in package: $name")
                    target.parentFile?.mkdirs()
                    removeExisting(target)
                    source.copyTo(target, overwrite = true)
                    if (source.canExecute()) target.setExecutable(true, true)
                }
                else -> continue // device nodes and the like: never in these packages
            }
            count++
        }
        return count
    }

    /** `./data/data/com.termux/files/usr/lib/x` → `lib/x`; null for anything outside the Termux prefix. */
    internal fun relativePath(tarName: String): String? {
        val clean = tarName.removePrefix("./").removePrefix("/")
        if (clean == TAR_ROOT.trimEnd('/')) return ""
        if (!clean.startsWith(TAR_ROOT)) return null
        val rel = clean.substring(TAR_ROOT.length).trimEnd('/')
        if (rel.split('/').any { it == ".." }) return null
        return rel
    }

    internal fun mapLinkTarget(link: String, prefix: File): String =
        if (link == TermuxIndex.TERMUX_PREFIX || link.startsWith(TermuxIndex.TERMUX_PREFIX + "/")) {
            prefix.absolutePath + link.substring(TermuxIndex.TERMUX_PREFIX.length)
        } else link

    /** Deletes a file or a (possibly dangling) symlink; `File.exists()` is false for a dangling link. */
    fun removeExisting(file: File) {
        try {
            Os.lstat(file.path)
        } catch (_: Exception) {
            return
        }
        if (!file.delete()) {
            try { Os.remove(file.path) } catch (_: Exception) { }
        }
    }

    private fun padded(size: Long): Long = (size + 511) / 512 * 512

    private fun readString(input: InputStream, size: Long): String {
        val data = ByteArray(size.toInt())
        readFully(input, data)
        skipFully(input, padded(size) - size)
        return String(data, Charsets.UTF_8).trimEnd('\u0000', '\n')
    }

    private fun parsePax(text: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (record in text.split('\n')) {
            val body = record.substringAfter(' ', "")
            val eq = body.indexOf('=')
            if (eq > 0) out[body.substring(0, eq)] = body.substring(eq + 1)
        }
        return out
    }

    private fun cString(block: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && block[end] != 0.toByte()) end++
        return String(block, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(block: ByteArray, offset: Int, length: Int): Long {
        var i = offset
        val end = offset + length
        while (i < end && (block[i] == ' '.code.toByte() || block[i] == 0.toByte())) i++
        var value = 0L
        while (i < end) {
            val c = block[i].toInt()
            if (c < '0'.code || c > '7'.code) break
            value = value * 8 + (c - '0'.code)
            i++
        }
        return value
    }

    private fun readFully(input: InputStream, data: ByteArray) {
        if (!readFullyOrEof(input, data)) throw EOFException("Unexpected end of package")
    }

    private fun readFullyOrEof(input: InputStream, data: ByteArray): Boolean {
        var off = 0
        while (off < data.size) {
            val n = input.read(data, off, data.size - off)
            if (n < 0) {
                if (off == 0) return false
                throw EOFException("Unexpected end of package")
            }
            off += n
        }
        return true
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        val scratch = ByteArray(8192)
        while (left > 0) {
            val n = input.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
            if (n < 0) throw EOFException("Unexpected end of package")
            left -= n
        }
    }

    /** Reads at most [limit] bytes of [source] and never closes it. */
    private class BoundedInputStream(private val source: InputStream, private var limit: Long) : InputStream() {
        override fun read(): Int {
            if (limit <= 0) return -1
            val b = source.read()
            if (b >= 0) limit--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (limit <= 0) return -1
            val n = source.read(b, off, minOf(len.toLong(), limit).toInt())
            if (n > 0) limit -= n
            return n
        }
    }
}
