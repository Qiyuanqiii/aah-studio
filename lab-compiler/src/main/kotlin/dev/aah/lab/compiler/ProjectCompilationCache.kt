package dev.aah.lab.compiler

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/** One immutable file per successful compilation stage. Callers only use private per-build copies. */
internal class ProjectCompilationCache(
    private val directory: File,
    private val observer: (String, Boolean) -> Unit = { _, _ -> },
    private val maxBytes: Long = 128L * 1024 * 1024,
    private val maxEntries: Int = 24,
) {
    fun materialize(stage: String, key: String?, output: File, build: () -> Boolean) {
        checkCompilationInterrupted()
        require(stage == "main" || stage == "test")
        require(!output.exists())
        val entry = key?.let {
            require(it.matches(KEY))
            File(directory, "$stage-$it.bin")
        }
        val hit = entry != null && restore(entry, output)
        observer(stage, hit)
        checkCompilationInterrupted()
        if (hit) return
        check(output.mkdir())
        if (!build()) return
        checkCompilationInterrupted()
        if (entry != null) publish(entry, output)
    }

    // Cache IO is serialized; compilers and JUnit never run inside this lock. A torn file,
    // a renamed entry, or a failed extraction cannot contribute even a partial classpath.
    private fun restore(entry: File, output: File): Boolean = synchronized(lock) {
        if (!entry.isFile || Files.isSymbolicLink(entry.toPath())) return@synchronized false
        try {
            valid(entry.length() in 1..maxBytes)
            valid(output.mkdir())
            val digest = checksum(entry)
            DataInputStream(DigestInputStream(entry.inputStream().buffered(), digest)).use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                var count = 0
                while (true) {
                    checkCompilationInterrupted()
                    val path = input.readUTF()
                    if (path.isEmpty()) break
                    valid(++count <= MAX_ITEMS && safePath(path))
                    val file = File(output, path)
                    val length = input.readLong()
                    if (length == DIRECTORY) valid(file.mkdir()) else {
                        valid(length in 0..maxBytes && file.createNewFile())
                        file.outputStream().use { transfer(input, it, length, buffer) }
                    }
                }
                val actual = digest.digest()
                val expected = ByteArray(actual.size)
                input.readFully(expected)
                valid(count > 0 && MessageDigest.isEqual(actual, expected) && input.read() == -1)
            }
            entry.setLastModified(System.currentTimeMillis())
            true
        } catch (_: IOException) {
            checkCompilationInterrupted()
            entry.delete()
            check(!output.exists() || output.deleteRecursively()) { "无法清理不完整的编译缓存" }
            false
        }
    }

    private fun publish(entry: File, output: File) = synchronized(lock) {
        checkCompilationInterrupted()
        if (!directory.isDirectory && !directory.mkdirs()) return@synchronized
        var temporary: File? = null
        try {
            val staged = Files.createTempFile(directory.toPath(), "write-", ".part").toFile()
            temporary = staged
            val digest = checksum(entry)
            DataOutputStream(DigestOutputStream(staged.outputStream().buffered(), digest)).use { stream ->
                val buffer = ByteArray(BUFFER_SIZE)
                var count = 0
                for (file in output.walkTopDown().onFail { _, failure -> throw failure }.drop(1)) {
                    checkCompilationInterrupted()
                    val path = file.relativeTo(output).invariantSeparatorsPath
                    valid(++count <= MAX_ITEMS && safePath(path) && !Files.isSymbolicLink(file.toPath()))
                    stream.writeUTF(path)
                    val length = if (file.isDirectory) DIRECTORY else file.length()
                    stream.writeLong(length)
                    // Reserve the two-byte UTF terminator and the SHA-256 trailer.
                    valid(stream.size() + maxOf(0L, length) + 2 + digest.digestLength <= maxBytes)
                    if (length != DIRECTORY) file.inputStream().use { transfer(it, stream, length, buffer) }
                }
                valid(count > 0)
                stream.writeUTF("")
                stream.write(digest.digest())
            }
            checkCompilationInterrupted()
            valid(staged.length() <= maxBytes)
            makeRoom(entry, staged)
            checkCompilationInterrupted()
            Files.move(staged.toPath(), entry.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: IOException) {
            // Cache pressure or a discarded codeCacheDir must not invalidate a successful build.
            checkCompilationInterrupted()
        } finally {
            temporary?.delete()
        }
    }

    private fun makeRoom(entry: File, staged: File) {
        val files = directory.listFiles() ?: throw IOException("Cannot list compilation cache")
        val others = files.filter { it != staged && it != entry && it.isFile }
        var bytes = staged.length() + others.sumOf(File::length)
        var count = others.size + 1
        for (file in others.sortedBy(File::lastModified)) {
            checkCompilationInterrupted()
            if (file.extension != "part" && count <= maxEntries && bytes <= maxBytes) continue
            val size = file.length()
            valid(file.delete())
            bytes -= size
            count--
        }
    }

    private fun checksum(entry: File): MessageDigest = MessageDigest.getInstance("SHA-256").apply {
        update(entry.name.toByteArray())
    }

    private fun safePath(path: String): Boolean = path.length in 1..4096 && '\\' !in path && ':' !in path &&
        '\u0000' !in path && path.split('/').none { it.isEmpty() || it == "." || it == ".." }

    private fun transfer(input: InputStream, output: OutputStream, length: Long, buffer: ByteArray) {
        var remaining = length
        while (remaining > 0) {
            checkCompilationInterrupted()
            val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            valid(read > 0)
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun valid(condition: Boolean) {
        if (!condition) throw IOException("Invalid or oversized compilation cache entry")
    }

    private companion object {
        val lock = Any()
        val KEY = Regex("[0-9a-f]{64}")
        const val DIRECTORY = -1L
        const val MAX_ITEMS = 32_768
        const val BUFFER_SIZE = 64 * 1024
    }
}
