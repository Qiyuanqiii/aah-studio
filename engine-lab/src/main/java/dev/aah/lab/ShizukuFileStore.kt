package dev.aah.lab

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.EACCES
import android.system.OsConstants.EEXIST
import android.system.OsConstants.ELOOP
import android.system.OsConstants.ENOENT
import android.system.OsConstants.ENOTDIR
import android.system.OsConstants.EPERM
import android.system.OsConstants.O_CLOEXEC
import android.system.OsConstants.O_CREAT
import android.system.OsConstants.O_EXCL
import android.system.OsConstants.O_NOFOLLOW
import android.system.OsConstants.O_NONBLOCK
import android.system.OsConstants.O_RDONLY
import android.system.OsConstants.O_RDWR
import android.system.OsConstants.O_WRONLY
import android.system.OsConstants.SEEK_SET
import android.system.OsConstants.S_ISDIR
import android.system.OsConstants.S_ISREG
import android.system.OsConstants.errnoName
import android.system.StructStat
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import kotlin.concurrent.thread

internal const val SHIZUKU_IO_ERROR = "shizuku-file-io:"
internal const val SHIZUKU_FILE_CHANGED = "shizuku-file-changed"
internal const val SHIZUKU_READ_TEXT = "text"
internal const val SHIZUKU_READ_DEVICE = "device"
internal const val SHIZUKU_READ_INODE = "inode"
internal const val SHIZUKU_WRITE_UNCERTAIN = "写入后的文件状态无法确认，请重新读取并人工核对"

class ShizukuFileChangedException : IOException("文件已变化，请重新读取")

internal class ShizukuFileStore(userId: Int, private val checkAlive: () -> Unit) {
    private val storage = "/storage/emulated/$userId"

    fun list(packageName: String, relativePath: String): Array<String> {
        val parts = ShizukuFileScope.path(packageName, relativePath, file = false)
        return inDirectory(parts) { directory ->
            val entries = mutableListOf<String>()
            Files.newDirectoryStream(Paths.get(fdPath(directory))).use { stream ->
                for ((index, entry) in stream.withIndex()) {
                    checkAlive()
                    if (index >= 128) throw IOException("目录超过 128 项，请输入更具体的路径")
                    val name = entry.fileName.toString()
                    if (!ShizukuFileScope.validName(name)) continue
                    val stat = statIfPresent(fdPath(directory, name)) ?: continue
                    when {
                        S_ISDIR(stat.st_mode) -> entries += "$name/"
                        regular(stat) -> entries += name
                    }
                }
            }
            entries.sorted().toTypedArray()
        }
    }

    fun read(packageName: String, relativePath: String): Bundle {
        val parts = ShizukuFileScope.path(packageName, relativePath, file = true)
        return inDirectory(parts.dropLast(1)) { directory ->
            readSnapshot(fdPath(directory, parts.last())).toBundle()
        }
    }

    fun sha256(packageName: String, relativePath: String): String {
        val parts = ShizukuFileScope.path(packageName, relativePath, file = true)
        return inDirectory(parts.dropLast(1)) { directory ->
            val path = fdPath(directory, parts.last())
            readRegular(path, limit = 32 * 1024 * 1024, tooLarge = "校验文件不能超过 32 MiB") { descriptor, limit ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteBuffer.allocate(16 * 1024)
                var total = 0
                while (true) {
                    checkAlive()
                    val count = Os.read(descriptor, buffer)
                    if (count == 0) break
                    total += count
                    if (total > limit) throw IOException("校验文件不能超过 32 MiB")
                    buffer.flip()
                    digest.update(buffer)
                    buffer.clear()
                }
                digest.digest().toHexString()
            }.second
        }
    }

    fun create(packageName: String, relativePath: String, content: String): String {
        val parts = ShizukuFileScope.path(packageName, relativePath, file = true)
        val bytes = ShizukuFileScope.encodeText(content)
        return inDirectory(parts.dropLast(1)) { directory ->
            val path = fdPath(directory, parts.last())
            checkAlive()
            var created: StructStat? = null
            try {
                open(path, O_WRONLY or O_CREAT or O_EXCL, FILE_MODE).use { output ->
                    created = Os.fstat(output.fileDescriptor)
                    write(output, bytes)
                }
                verify(path, checkNotNull(created), content).text.also { created = null }
            } finally {
                val ownFile = created
                if (ownFile != null && sameFile(ownFile, statIfPresent(path))) Files.delete(Paths.get(path))
            }
        }
    }

    fun replace(
        packageName: String,
        relativePath: String,
        device: Long,
        inode: Long,
        previous: String,
        content: String,
    ): Bundle {
        val parts = ShizukuFileScope.path(packageName, relativePath, file = true)
        val before = ShizukuFileScope.encodeText(previous)
        val bytes = ShizukuFileScope.encodeText(content)
        return inDirectory(parts.dropLast(1)) { directory ->
            val path = fdPath(directory, parts.last())
            val named = statIfPresent(path)
            if (named == null || !regular(named) || named.st_dev != device || named.st_ino != inode) {
                throw ShizukuFileChangedException()
            }
            if (named.st_mode and WRITE_BITS == 0) throw IOException("文件没有写权限")
            if (named.st_mode and SET_ID_BITS != 0) throw IOException("文件权限不支持写回")
            open(path, O_RDWR or O_NONBLOCK).use { target ->
                val descriptor = target.fileDescriptor
                val initial = readPinned(path, descriptor)
                if (!sameVersion(named, initial.first) || !initial.second.contentEquals(before)) {
                    throw ShizukuFileChangedException()
                }
                requireNamedVersion(parts, initial.first)
                checkAlive()
                val saved = updatePinned(parts, path, descriptor, initial.first, before, bytes)
                Snapshot(saved, content).toBundle()
            }
        }
    }

    private fun updatePinned(
        parts: List<String>,
        path: String,
        descriptor: FileDescriptor,
        original: StructStat,
        before: ByteArray,
        bytes: ByteArray,
    ): StructStat {
        if (before.contentEquals(bytes)) return original
        val buffer = ByteBuffer.wrap(bytes)
        var truncated = false
        try {
            if (!sameVersion(original, Os.fstat(descriptor))) throw ShizukuFileChangedException()
            writeFromStart(descriptor, buffer)
            Os.ftruncate(descriptor, bytes.size.toLong())
            truncated = true
            Os.fsync(descriptor)
            return verifyPinned(parts, path, descriptor, original, bytes)
        } catch (failure: ShizukuFileChangedException) {
            if (buffer.position() == 0 && !truncated) throw failure
            throw IOException(SHIZUKU_WRITE_UNCERTAIN, failure)
        } catch (failure: Exception) {
            // Restore only a named inode with exactly the partial bytes this write produced.
            val written = buffer.position()
            val partial = before.copyOf(if (truncated) bytes.size else maxOf(before.size, written))
            bytes.copyInto(partial, endIndex = written)
            val restored = runCatching {
                verifyPinned(parts, path, descriptor, original, partial)
                if (!partial.contentEquals(before)) {
                    writeFromStart(descriptor, ByteBuffer.wrap(before))
                    Os.ftruncate(descriptor, before.size.toLong())
                    Os.fsync(descriptor)
                    verifyPinned(parts, path, descriptor, original, before)
                }
            }
            if (restored.isFailure) throw IOException(SHIZUKU_WRITE_UNCERTAIN, failure)
            throw IOException("写入失败，已确认原内容", failure)
        }
    }

    private fun readPinned(path: String, descriptor: FileDescriptor): Pair<StructStat, ByteArray> {
        val stat = Os.fstat(descriptor)
        if (!regular(stat) || !sameVersion(stat, statIfPresent(path))) throw ShizukuFileChangedException()
        if (stat.st_size > SHIZUKU_TEXT_BYTES) throw IOException("文本不能超过 32 KiB")
        Os.lseek(descriptor, 0, SEEK_SET)
        val buffer = ByteBuffer.allocate(SHIZUKU_TEXT_BYTES + 1)
        while (buffer.hasRemaining() && Os.read(descriptor, buffer) > 0) {
            // Once writing begins, allow the bounded verification and recovery to finish.
        }
        if (!buffer.hasRemaining()) throw IOException("文本不能超过 32 KiB")
        if (!sameVersion(stat, Os.fstat(descriptor)) || !sameVersion(stat, statIfPresent(path))) {
            throw ShizukuFileChangedException()
        }
        return stat to buffer.array().copyOf(buffer.position())
    }

    private fun verifyPinned(
        parts: List<String>,
        path: String,
        descriptor: FileDescriptor,
        original: StructStat,
        expected: ByteArray,
    ): StructStat {
        val (current, actual) = readPinned(path, descriptor)
        if (!sameFile(original, current) || original.st_uid != current.st_uid ||
            original.st_gid != current.st_gid || original.st_mode != current.st_mode ||
            !expected.contentEquals(actual)
        ) throw ShizukuFileChangedException()
        requireNamedVersion(parts, current, cancellable = false)
        return current
    }

    private fun requireNamedVersion(parts: List<String>, stat: StructStat, cancellable: Boolean = true) {
        inDirectory(parts.dropLast(1), cancellable) { directory ->
            if (!sameVersion(stat, statIfPresent(fdPath(directory, parts.last())))) {
                throw ShizukuFileChangedException()
            }
        }
    }

    private fun writeFromStart(descriptor: FileDescriptor, buffer: ByteBuffer) {
        Os.lseek(descriptor, 0, SEEK_SET)
        while (buffer.hasRemaining()) {
            if (Os.write(descriptor, buffer) <= 0) throw IOException("文件写入中断")
        }
    }

    private data class Snapshot(val stat: StructStat, val text: String) {
        fun toBundle() = Bundle().apply {
            putString(SHIZUKU_READ_TEXT, text)
            putLong(SHIZUKU_READ_DEVICE, stat.st_dev)
            putLong(SHIZUKU_READ_INODE, stat.st_ino)
        }
    }

    private fun readSnapshot(path: String): Snapshot {
        val (stat, text) = readRegular(path, SHIZUKU_TEXT_BYTES, "文本不能超过 32 KiB") { descriptor, limit ->
            val buffer = ByteBuffer.allocate(limit + 1)
            while (buffer.hasRemaining() && Os.read(descriptor, buffer) > 0) checkAlive()
            if (!buffer.hasRemaining()) throw IOException("文本不能超过 32 KiB")
            buffer.flip()
            ShizukuFileScope.decodeText(buffer)
        }
        return Snapshot(stat, text)
    }

    private fun <T> readRegular(
        path: String,
        limit: Int,
        tooLarge: String,
        read: (FileDescriptor, Int) -> T,
    ): Pair<StructStat, T> {
        val result = open(path, O_RDONLY or O_NONBLOCK).use { source ->
            val descriptor = source.fileDescriptor
            val stat = Os.fstat(descriptor)
            if (!regular(stat)) throw IOException("仅支持普通文件")
            if (stat.st_size > limit) throw IOException(tooLarge)
            val value = read(descriptor, limit)
            if (!sameVersion(stat, Os.fstat(descriptor))) throw ShizukuFileChangedException()
            stat to value
        }
        if (!sameVersion(result.first, statIfPresent(path))) throw ShizukuFileChangedException()
        return result
    }

    private fun write(output: ParcelFileDescriptor, bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        val descriptor = output.fileDescriptor
        while (buffer.hasRemaining()) {
            checkAlive()
            if (Os.write(descriptor, buffer) <= 0) throw IOException("文件写入中断")
        }
        Os.fsync(descriptor)
    }

    private fun verify(path: String, expected: StructStat, content: String): Snapshot {
        val snapshot = readSnapshot(path)
        if (!sameFile(expected, snapshot.stat) || snapshot.text != content) {
            throw IOException("文件回读与写入内容不一致")
        }
        return snapshot
    }

    private fun regular(stat: StructStat): Boolean = S_ISREG(stat.st_mode) && stat.st_nlink == 1L

    private fun sameFile(original: StructStat, current: StructStat?): Boolean =
        current != null && regular(current) && original.st_dev == current.st_dev && original.st_ino == current.st_ino

    private fun sameVersion(original: StructStat, current: StructStat?): Boolean =
        current != null && sameFile(original, current) && original.st_size == current.st_size &&
            original.st_uid == current.st_uid && original.st_gid == current.st_gid && original.st_mode == current.st_mode &&
            original.st_mtim == current.st_mtim && original.st_ctim == current.st_ctim

    private fun <T> inDirectory(
        parts: List<String>,
        cancellable: Boolean = true,
        operation: (ParcelFileDescriptor) -> T,
    ): T {
        var directory = openDirectory(storage)
        try {
            for (part in parts) {
                if (cancellable) checkAlive()
                val child = openDirectory(fdPath(directory, part))
                directory.close()
                directory = child
            }
            return operation(directory)
        } finally {
            directory.close()
        }
    }

    // Every path component is opened relative to a pinned directory descriptor. O_NOFOLLOW
    // applies atomically to the single component following the kernel-managed fd link.
    private fun fdPath(directory: ParcelFileDescriptor, name: String? = null): String {
        val anchor = "/proc/self/fd/${directory.fd}"
        return if (name == null) anchor else "$anchor/$name"
    }

    private fun open(path: String, flags: Int, mode: Int = 0): ParcelFileDescriptor {
        val descriptor = Os.open(path, flags or O_NOFOLLOW or O_CLOEXEC, mode)
        try {
            return ParcelFileDescriptor.dup(descriptor)
        } finally {
            Os.close(descriptor)
        }
    }

    private fun openDirectory(path: String): ParcelFileDescriptor {
        val directory = open(path, O_RDONLY or O_NONBLOCK)
        try {
            if (!S_ISDIR(Os.fstat(directory.fileDescriptor).st_mode)) throw IOException("相对路径需要普通目录")
            return directory
        } catch (failure: Exception) {
            directory.close()
            throw failure
        }
    }

    private fun statIfPresent(path: String): StructStat? = try {
        Os.lstat(path)
    } catch (failure: ErrnoException) {
        if (failure.errno == ENOENT) null else throw failure
    }

    private companion object {
        const val FILE_MODE = 0b110_110_000
        const val WRITE_BITS = 0b010_010_010
        const val SET_ID_BITS = 0b110_000_000_000
    }
}

/** Reads the target process's own logcat records. Nothing is written to the device or to logcat. */
internal class ShizukuLogReader(private val checkAlive: () -> Unit) {
    fun read(packageName: String, pid: Int, maxLines: Int, maxBytes: Int): Bundle {
        val target = ShizukuFileScope.targetPackage(packageName)
        val lines = ShizukuLogScope.maxLines(maxLines)
        val process = targetPid(target, pid)
        val window = ShizukuLogWindow(process, lines, maxBytes)
        val logcat = ProcessBuilder(
            "/system/bin/logcat", "-d", "-v", "threadtime", "--pid=$process", "-t", lines.toString(),
        ).start()
        try {
            thread(isDaemon = true, name = "aah-logcat-stderr") {
                runCatching { logcat.errorStream.use { stream -> while (stream.read() >= 0) Unit } }
            }
            logcat.inputStream.bufferedReader().use { reader ->
                while (true) {
                    checkAlive()
                    window.add(reader.readLine() ?: break)
                }
            }
        } finally {
            logcat.destroy()
        }
        return logPageReply(window.page())
    }

    private fun targetPid(packageName: String, pid: Int): Int {
        if (pid > 0) {
            val name = processName(pid)
            if (name == packageName || name.startsWith("$packageName:")) return pid
            throw IOException("进程 $pid 不属于 $packageName")
        }
        for (candidate in File("/proc").list().orEmpty().mapNotNull(String::toIntOrNull)) {
            if (processName(candidate) == packageName) return candidate
        }
        throw IOException("目标应用未在运行：$packageName")
    }

    private fun processName(pid: Int): String = try {
        File("/proc/$pid/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8)
    } catch (_: IOException) {
        ""
    }
}

internal inline fun <T> shizukuFileErrors(operation: () -> T): T {
    try {
        return operation()
    } catch (failure: ShizukuFileChangedException) {
        throw IllegalStateException(SHIZUKU_FILE_CHANGED)
    } catch (failure: ErrnoException) {
        val message = when (failure.errno) {
            EEXIST -> "同名文件已存在"
            ENOENT -> "指定文件或目录不存在"
            EACCES, EPERM -> "设备拒绝访问此路径"
            ELOOP, ENOTDIR -> "路径不是允许的普通文件或目录"
            else -> "文件操作失败（${errnoName(failure.errno)}）"
        }
        throw IllegalStateException(SHIZUKU_IO_ERROR + message)
    } catch (failure: IOException) {
        throw IllegalStateException(SHIZUKU_IO_ERROR + (failure.message ?: "文件操作失败"))
    } catch (_: DirectoryIteratorException) {
        throw IllegalStateException(SHIZUKU_IO_ERROR + "无法列出指定目录")
    }
}
