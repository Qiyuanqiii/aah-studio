package dev.aah.lab

import android.os.Bundle
import android.system.Os
import android.util.Log
import androidx.annotation.Keep
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import rikka.shizuku.Shizuku

internal const val SHIZUKU_NAMES = "names"
internal const val SHIZUKU_LOG_PID = "pid"
internal const val SHIZUKU_LOG_TRUNCATED = "truncated"
internal const val SHIZUKU_LOG_TIME = "time"
internal const val SHIZUKU_LOG_LEVEL = "level"
internal const val SHIZUKU_LOG_TAG = "tag"
internal const val SHIZUKU_LOG_MESSAGE = "message"
private const val TAG = "AAH.ShizukuFiles"
private const val WIRE_VERSION = 1
private class FileOperationRejected(message: String) : IOException(message)

internal enum class ShizukuFileAction { LIST, READ, SHA256, CREATE, REPLACE, LOGCAT }

internal data class ShizukuFileRequest(
    val action: ShizukuFileAction,
    val packageName: String,
    val path: String,
    val device: Long = 0,
    val inode: Long = 0,
    val previous: String = "",
    val content: String = "",
    val pid: Int = 0,
    val maxLines: Int = 0,
    val maxBytes: Int = 0,
) {
    val writes: Boolean get() = action == ShizukuFileAction.CREATE || action == ShizukuFileAction.REPLACE

    fun send(output: DataOutputStream) {
        output.writeByte(WIRE_VERSION)
        output.writeUTF(action.name)
        output.writeUTF(packageName)
        output.writeUTF(path)
        if (action == ShizukuFileAction.REPLACE) {
            output.writeLong(device)
            output.writeLong(inode)
            output.writeUTF(previous)
        }
        if (action == ShizukuFileAction.LOGCAT) {
            output.writeInt(pid)
            output.writeInt(maxLines)
            output.writeInt(maxBytes)
        }
        if (writes) output.writeUTF(content)
        output.flush()
    }

    fun writeReply(output: DataOutputStream, reply: Bundle) {
        output.writeBoolean(true)
        if (action == ShizukuFileAction.LIST) {
            val names = checkNotNull(reply.getStringArray(SHIZUKU_NAMES))
            output.writeInt(names.size)
            names.forEach(output::writeUTF)
        } else if (action == ShizukuFileAction.LOGCAT) {
            val page = reply.logPage()
            output.writeInt(page.pid)
            output.writeBoolean(page.truncated)
            output.writeInt(page.entries.size)
            for (entry in page.entries) {
                output.writeUTF(entry.time)
                output.writeUTF(entry.level)
                output.writeUTF(entry.tag)
                output.writeUTF(entry.message)
            }
        } else {
            output.writeUTF(checkNotNull(reply.getString(SHIZUKU_READ_TEXT)))
            if (action == ShizukuFileAction.READ || action == ShizukuFileAction.REPLACE) {
                output.writeLong(reply.getLong(SHIZUKU_READ_DEVICE))
                output.writeLong(reply.getLong(SHIZUKU_READ_INODE))
            }
        }
    }

    fun readReply(input: DataInputStream): Bundle {
        if (!input.readBoolean()) {
            val error = input.readUTF()
            if (error == SHIZUKU_FILE_CHANGED) throw ShizukuFileChangedException()
            throw FileOperationRejected(error)
        }
        if (action == ShizukuFileAction.LIST) {
            val count = input.readInt()
            if (count !in 0..128) throw IOException("文件服务返回的目录条数无效")
            return namesReply(Array(count) { input.readUTF() })
        }
        if (action == ShizukuFileAction.LOGCAT) {
            val pid = input.readInt()
            val truncated = input.readBoolean()
            val count = input.readInt()
            if (count !in 0..SHIZUKU_LOG_MAX_LINES) throw IOException("文件服务返回的日志条数无效")
            return logPageReply(ShizukuLogPage(pid, List(count) {
                ShizukuLogEntry(input.readUTF(), input.readUTF(), input.readUTF(), input.readUTF())
            }, truncated))
        }
        return textReply(input.readUTF()).apply {
            if (action == ShizukuFileAction.READ || action == ShizukuFileAction.REPLACE) {
                putLong(SHIZUKU_READ_DEVICE, input.readLong())
                putLong(SHIZUKU_READ_INODE, input.readLong())
            }
        }
    }

    companion object {
        fun receive(input: DataInputStream): ShizukuFileRequest {
            require(input.readUnsignedByte() == WIRE_VERSION) { "文件服务协议版本不匹配" }
            val action = ShizukuFileAction.valueOf(input.readUTF())
            val packageName = input.readUTF()
            val path = input.readUTF()
            return when (action) {
                ShizukuFileAction.REPLACE -> ShizukuFileRequest(
                    action, packageName, path, input.readLong(), input.readLong(), input.readUTF(), input.readUTF(),
                )
                ShizukuFileAction.CREATE -> ShizukuFileRequest(action, packageName, path, content = input.readUTF())
                ShizukuFileAction.LOGCAT -> ShizukuFileRequest(
                    action, packageName, path, pid = input.readInt(), maxLines = input.readInt(), maxBytes = input.readInt(),
                )
                else -> ShizukuFileRequest(action, packageName, path)
            }
        }
    }
}

internal fun textReply(text: String) = Bundle().apply { putString(SHIZUKU_READ_TEXT, text) }

internal fun namesReply(names: Array<String>) = Bundle().apply { putStringArray(SHIZUKU_NAMES, names) }

internal fun logPageReply(page: ShizukuLogPage) = Bundle().apply {
    putInt(SHIZUKU_LOG_PID, page.pid)
    putBoolean(SHIZUKU_LOG_TRUNCATED, page.truncated)
    putStringArray(SHIZUKU_LOG_TIME, page.entries.map(ShizukuLogEntry::time).toTypedArray())
    putStringArray(SHIZUKU_LOG_LEVEL, page.entries.map(ShizukuLogEntry::level).toTypedArray())
    putStringArray(SHIZUKU_LOG_TAG, page.entries.map(ShizukuLogEntry::tag).toTypedArray())
    putStringArray(SHIZUKU_LOG_MESSAGE, page.entries.map(ShizukuLogEntry::message).toTypedArray())
}

internal fun Bundle.logPage(): ShizukuLogPage {
    val time = checkNotNull(getStringArray(SHIZUKU_LOG_TIME))
    val level = checkNotNull(getStringArray(SHIZUKU_LOG_LEVEL))
    val tag = checkNotNull(getStringArray(SHIZUKU_LOG_TAG))
    val message = checkNotNull(getStringArray(SHIZUKU_LOG_MESSAGE))
    check(time.size == level.size && time.size == tag.size && time.size == message.size) { "日志字段数量不一致" }
    return ShizukuLogPage(getInt(SHIZUKU_LOG_PID), time.indices.map {
        ShizukuLogEntry(time[it], level[it], tag[it], message[it])
    }, getBoolean(SHIZUKU_LOG_TRUNCATED))
}

/** Legacy Shizuku 13 transport for devices whose UserService starter cannot load an Application. */
internal class ShizukuFilesProcess(private val apk: String, private val userId: Int) {
    private val cancelled = AtomicBoolean()
    @Volatile private var process: Process? = null
    @Volatile private var input: OutputStream? = null
    @Volatile var submitted = false
        private set

    fun run(request: ShizukuFileRequest): Bundle {
        check(!cancelled.get())
        val child = start()
        process = child
        try {
            val stdin = child.outputStream
            input = stdin
            if (cancelled.get()) throw IOException("文件操作已取消")
            submitted = true
            request.send(DataOutputStream(stdin.buffered()))
            return DataInputStream(child.inputStream.buffered()).use(request::readReply)
        } catch (failure: FileOperationRejected) {
            throw failure
        } catch (failure: ShizukuFileChangedException) {
            throw failure
        } catch (failure: IOException) {
            throw IOException(
                if (request.writes && submitted) SHIZUKU_WRITE_UNCERTAIN else "Shizuku 文件进程未返回结果",
                failure,
            )
        } finally {
            cancel()
            stop()
            process = null
        }
    }

    fun cancel() {
        cancelled.set(true)
        // EOF cancels further work and leaves a bounded in-place write time to verify or recover.
        runCatching { input?.close() }
    }

    fun stop() {
        val child = process ?: return
        runCatching { child.destroy() }
    }

    private fun start(): Process {
        val method = try {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java,
            ).apply { isAccessible = true }
        } catch (failure: ReflectiveOperationException) {
            throw IOException("当前 Shizuku SDK 不提供兼容文件进程", failure)
        }
        // Keep Android's ART environment. Runtime.exec replaces it if envp is supplied.
        // The executable and entry point are fixed. File arguments travel only on stdin.
        val command = arrayOf(
            "/system/bin/env", "CLASSPATH=$apk", "/system/bin/app_process", "/system/bin",
            ShizukuFilesEntry::class.java.name, userId.toString(),
        )
        return try {
            method.invoke(null, command, null, null) as Process
        } catch (failure: InvocationTargetException) {
            val cause = failure.targetException
            if (cause is SecurityException) throw cause
            throw IOException("Shizuku 无法启动兼容文件进程", cause)
        }
    }
}

/** Called by app_process once per operation, with the already authorized shell UID. */
@Keep
internal object ShizukuFilesEntry {
    @JvmStatic
    fun main(args: Array<String>) {
        // AndroidRuntime can redirect Java System.out to logcat. Use the actual process pipes.
        val output = DataOutputStream(FileOutputStream(FileDescriptor.out).buffered())
        try {
            check(Os.getuid() == SHIZUKU_SHELL_UID && Os.geteuid() == SHIZUKU_SHELL_UID) {
                "仅支持 ADB 模式的 Shizuku"
            }
            val userId = args.single().toInt()
            require(userId >= 0)
            val input = DataInputStream(FileInputStream(FileDescriptor.`in`).buffered())
            val request = ShizukuFileRequest.receive(input)
            val cancelled = AtomicBoolean()
            thread(isDaemon = true, name = "aah-file-lifetime") {
                runCatching { input.read() }
                cancelled.set(true)
            }
            val alive = { if (cancelled.get()) throw IOException("文件操作已取消") }
            val files = ShizukuFileStore(userId, alive)
            val reply = shizukuFileErrors { request.execute(files, ShizukuLogReader(alive)) }
            request.writeReply(output, reply)
        } catch (failure: Exception) {
            val message = if (failure is IllegalStateException) {
                failure.message.orEmpty().removePrefix(SHIZUKU_IO_ERROR)
            } else if (failure is IllegalArgumentException) {
                failure.message.orEmpty()
            } else {
                "Shizuku 文件进程无法处理请求"
            }
            runCatching {
                output.writeBoolean(false)
                output.writeUTF(message.ifBlank { "Shizuku 文件进程无法处理请求" }.take(1024))
            }
            Log.w(TAG, "Compatibility file operation failed: ${failure.javaClass.simpleName}")
        }
        runCatching { output.flush() }
        exitProcess(0)
    }

    private fun ShizukuFileRequest.execute(files: ShizukuFileStore, logs: ShizukuLogReader): Bundle = when (action) {
        ShizukuFileAction.LIST -> namesReply(files.list(packageName, path))
        ShizukuFileAction.READ -> files.read(packageName, path)
        ShizukuFileAction.SHA256 -> textReply(files.sha256(packageName, path))
        ShizukuFileAction.CREATE -> textReply(files.create(packageName, path, content))
        ShizukuFileAction.REPLACE -> files.replace(packageName, path, device, inode, previous, content)
        ShizukuFileAction.LOGCAT -> logs.read(packageName, pid, maxLines, maxBytes)
    }
}
