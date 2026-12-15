package dev.aah.lab

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException

internal const val SHIZUKU_SHELL_UID = 2000
internal const val SHIZUKU_TEXT_BYTES = 32 * 1024
internal const val SHIZUKU_LOG_MAX_LINES = 200
internal const val SHIZUKU_LOG_MAX_BYTES = 12 * 1024

internal object ShizukuFileScope {
    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    fun path(packageName: String, relativePath: String, file: Boolean): List<String> {
        targetPackage(packageName)
        require(relativePath.length <= 4096 && relativePath.toByteArray(Charsets.UTF_8).size <= 4096) { "相对路径过长" }
        val parts = relativePath.split('/')
        require(parts.size <= 32 && parts.all(::validName)) { "请输入有效的相对路径" }
        require(parts.first() == "files" || parts.first() == "cache") { "相对路径必须从 files 或 cache 开始" }
        require(!file || parts.size > 1) { "请选择具体文件" }
        return listOf("Android", "data", packageName) + parts
    }

    fun targetPackage(packageName: String): String {
        require(packageName.length <= 255 && packagePattern.matches(packageName)) { "请输入有效的 Android 包名" }
        return packageName
    }

    fun validName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it.isISOControl() } &&
        try {
            Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(name)).remaining() <= 255
        } catch (_: CharacterCodingException) {
            false
        }

    fun encodeText(text: String): ByteArray {
        require(text.length <= SHIZUKU_TEXT_BYTES) { "文本不能超过 32 KiB" }
        require('\u0000' !in text) { "仅支持 UTF-8 文本" }
        val bytes = try {
            Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text))
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("仅支持 UTF-8 文本")
        }
        require(bytes.remaining() <= SHIZUKU_TEXT_BYTES) { "文本不能超过 32 KiB" }
        return ByteArray(bytes.remaining()).also { bytes.get(it) }
    }

    fun decodeText(content: ByteBuffer): String {
        val text = try {
            Charsets.UTF_8.newDecoder().decode(content).toString()
        } catch (_: CharacterCodingException) {
            throw IOException("仅支持 UTF-8 文本")
        }
        if ('\u0000' in text) throw IOException("仅支持 UTF-8 文本")
        return text
    }
}

data class ShizukuLogEntry(val time: String, val level: String, val tag: String, val message: String)

data class ShizukuLogPage(val pid: Int, val entries: List<ShizukuLogEntry>, val truncated: Boolean)

internal object ShizukuLogScope {
    // logcat -v threadtime: "MM-DD HH:MM:SS.mmm  pid  tid level tag: message".
    private val threadTime = Regex("""(\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})\s+(\d+)\s+(\d+)\s+([VDIWEFS])\s+([^:]{1,64}): ?(.*)""")

    fun maxLines(lines: Int): Int {
        require(lines in 1..SHIZUKU_LOG_MAX_LINES) { "日志行数须在 1 到 $SHIZUKU_LOG_MAX_LINES 之间" }
        return lines
    }

    fun maxBytes(bytes: Int): Int {
        require(bytes in 1..SHIZUKU_LOG_MAX_BYTES) { "日志字节上限须在 1 到 $SHIZUKU_LOG_MAX_BYTES 之间" }
        return bytes
    }

    fun parse(line: String): ShizukuLogRecord? {
        val match = threadTime.matchEntire(line) ?: return null
        return ShizukuLogRecord(
            match.groupValues[2].toInt(),
            ShizukuLogEntry(match.groupValues[1], match.groupValues[4], match.groupValues[5].trimEnd(), match.groupValues[6]),
        )
    }
}

internal data class ShizukuLogRecord(val pid: Int, val entry: ShizukuLogEntry)

/**
 * Keeps the newest records of one target process inside fixed line and byte budgets. Everything logcat
 * printed for another process is dropped here, so an unrelated system log never leaves this object.
 */
internal class ShizukuLogWindow(pid: Int, maxLines: Int, maxBytes: Int) {
    private val pid = pid
    private val maxLines = ShizukuLogScope.maxLines(maxLines)
    private val maxBytes = ShizukuLogScope.maxBytes(maxBytes)
    private val entries = ArrayDeque<ShizukuLogEntry>()
    private var bytes = 0
    private var open = false
    var truncated = false
        private set

    fun add(line: String) {
        val record = ShizukuLogScope.parse(line)
        if (record == null) {
            append(line)
            return
        }
        // A message with line breaks continues on the following raw lines.
        open = record.pid == pid
        if (open) push(record.entry)
    }

    fun page() = ShizukuLogPage(pid, entries.toList(), truncated || bytes > maxBytes)

    private fun push(entry: ShizukuLogEntry) {
        entries.addLast(entry)
        bytes += entry.encodedBytes
        while (entries.size > maxLines || (bytes > maxBytes && entries.size > 1)) {
            bytes -= entries.removeFirst().encodedBytes
            truncated = true
        }
    }

    private fun append(line: String) {
        val last = entries.lastOrNull() ?: return
        if (!open) return
        val message = last.message + "\n" + line
        val added = message.encodedSize - last.message.encodedSize
        if (bytes + added > maxBytes) {
            truncated = true
            return
        }
        entries[entries.size - 1] = last.copy(message = message)
        bytes += added
    }
}

private val String.encodedSize: Int get() = toByteArray(Charsets.UTF_8).size

private val ShizukuLogEntry.encodedBytes: Int
    get() = time.encodedSize + level.encodedSize + tag.encodedSize + message.encodedSize
