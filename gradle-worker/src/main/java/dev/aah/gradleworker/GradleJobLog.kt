package dev.aah.gradleworker

import java.io.File
import java.io.RandomAccessFile

internal data class GradleLogPage(val data: ByteArray, val nextOffset: Long, val size: Long)

internal fun gradleLogSize(file: File): Long =
    if (file.isFile) RandomAccessFile(file, "r").use { it.utf8Length() } else 0L

internal fun readGradleLog(file: File, offset: Long, limit: Int): GradleLogPage {
    if (!file.isFile) {
        require(offset == 0L) { "Gradle 日志偏移无效" }
        return GradleLogPage(byteArrayOf(), 0, 0)
    }
    return RandomAccessFile(file, "r").use { log ->
        val size = log.utf8Length()
        require(offset in 0..size) { "Gradle 日志偏移无效" }
        log.seek(offset)
        val data = ByteArray(minOf(size - offset, limit.toLong()).toInt())
        log.readFully(data)
        if (data.isNotEmpty() && data.first().isContinuationByte() && offset > 0) {
            // An explicit tail offset may start within a character. Keep the requested
            // byte contract: offer its start instead of dropping or replacing text.
            val from = (offset - 3).coerceAtLeast(0)
            val prefix = ByteArray((offset - from).toInt())
            log.seek(from)
            log.readFully(prefix)
            val start = prefix.indexOfLast { !it.isContinuationByte() }
            require(start < 0 || prefix[start].utf8Width() <= prefix.size - start) {
                "Gradle 日志偏移 $offset 位于 UTF-8 字符内；请从 offset=${from + start} 重试"
            }
        }
        val count = utf8PrefixLength(data)
        GradleLogPage(if (count == data.size) data else data.copyOf(count), offset + count, size)
    }
}

private fun RandomAccessFile.utf8Length(): Long {
    val size = length()
    val tail = ByteArray(minOf(size, 4).toInt())
    seek(size - tail.size)
    readFully(tail)
    return size - tail.size + utf8PrefixLength(tail)
}

private fun Byte.isContinuationByte(): Boolean = (toInt() and 0xc0) == 0x80

private fun Byte.utf8Width(): Int = when (toInt() and 0xff) {
    in 0xc2..0xdf -> 2
    in 0xe0..0xef -> 3
    in 0xf0..0xf4 -> 4
    else -> 1
}

private fun utf8PrefixLength(data: ByteArray): Int {
    var lastStart = data.lastIndex
    while (lastStart >= 0 && data[lastStart].isContinuationByte()) lastStart--
    if (lastStart < 0) return data.size
    val width = data[lastStart].utf8Width()
    return if (data.size - lastStart < width) lastStart else data.size
}
