package dev.aah.lab

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

/** Opens a fresh stream at a byte offset. An unavailable length is reported as null. */
internal class DocumentTextReader(
    private val openAt: (startOffset: Long) -> InputStream,
    private val sizeHint: () -> Long? = { null },
    private val checkCancelled: () -> Unit = {
        if (Thread.currentThread().isInterrupted) throw CancellationException("文档读取已取消")
    },
) {
    fun readPage(page: Int): String {
        if (page != -1 && page < 1) throw DocumentReadException("页码须从 1 开始，或使用 -1 读取末尾")
        checkCancelled()
        val length = sizeHint()?.takeIf { it >= 0 }
        if (page == -1) return readTail(length)

        val start = (page - 1L) * PAGE_BYTES
        val end = start + PAGE_BYTES
        if (length != null && page > lastPage(length)) {
            // A SAF provider's size is a hint. Probe the previous EOF before rejecting an
            // appended log page, without seeking a pipe to a potentially enormous page number.
            if (!readFrom(length) { it.hasByte() }) throw DocumentReadException("文件没有第 $page 页")
        }
        val window = readWindow(start, end)
        if (page > 1 && window.text.isEmpty()) throw DocumentReadException("文件没有第 $page 页")
        // A non-EOF window has already disproved any hint at or before this boundary.
        val total = (window.eof ?: length?.takeIf { it > end })?.let(::lastPage)
        val header = if (total == null) "Page $page" else "Page $page of $total"
        return "$header\n${window.text}"
    }

    fun findText(query: String): String {
        if (query.isEmpty() || query.length > MAX_QUERY_CHARS || !Charsets.UTF_8.newEncoder().canEncode(query)) {
            throw DocumentReadException("搜索文字须包含 1 到 $MAX_QUERY_CHARS 个 UTF-16 字符单位")
        }
        val needle = query.codePoints().toArray()
        val needleBytes = needle.sumOf(::utf8Width)
        val prefix = prefixLengths(needle)
        val recent = CodePointRing(needle.size + CONTEXT_POINTS)
        val matches = mutableListOf<Match>()
        readFrom(0) { input ->
            var matched = 0
            var firstPending = 0
            while (matches.size < MAX_MATCHES || firstPending < matches.size || input.offset < HEADER_BYTES) {
                val point = input.readCodePoint()
                if (point < 0) break
                for (index in firstPending until matches.size) {
                    val match = matches[index]
                    match.excerpt.appendCodePoint(point)
                    if (--match.remainingContext == 0) firstPending++
                }
                if (matches.size == MAX_MATCHES) continue

                recent.add(point)
                while (matched > 0 && point != needle[matched]) matched = prefix[matched - 1]
                if (point == needle[matched]) matched++
                if (matched == needle.size) {
                    val firstEnd = input.offset - needleBytes + utf8Width(needle[0])
                    matches.add(Match(lastPage(firstEnd), lastPage(input.offset), recent.appendTo(StringBuilder())))
                    matched = prefix[matched - 1]
                }
            }
        }
        return buildString {
            append(if (matches.size == MAX_MATCHES) "Matches: at least $MAX_MATCHES (first $MAX_MATCHES shown)"
                else "Matches: ${matches.size}")
            for (match in matches) {
                append('\n')
                append(if (match.firstPage == match.lastPage) "Page ${match.firstPage}: " else
                    "Pages ${match.firstPage}–${match.lastPage}: ")
                for (character in match.excerpt) {
                    when (character) {
                        '\t' -> append("\\t")
                        '\r' -> append("\\r")
                        '\n' -> append("\\n")
                        '\u000C' -> append("\\f")
                        else -> append(character)
                    }
                }
            }
        }
    }

    private fun readTail(length: Long?): String {
        // A provider can append to, or replace, the selected file between querying its
        // length and opening a stream. A tail is only a tail if that window ends at EOF.
        fun fromHint(size: Long): Window? =
            readWindow((size - PAGE_BYTES).coerceAtLeast(0), size).takeIf { it.eof == size }
        val window = if (length != null) {
            // An unchanged stale hint will never be corrected by repeating the same seek.
            // Fall back to the one-pass bounded-memory path also used by unknown-length providers.
            fromHint(length) ?: sizeHint()?.takeIf { it >= 0 && it != length }?.let { updated ->
                fromHint(updated) ?: throw DocumentReadException("所选文件在读取期间发生变化，请重新读取末尾")
            }
        } else null
        val tail = window ?: readFrom(0) { input ->
            val recent = CodePointRing(PAGE_BYTES)
            while (true) {
                val point = input.readCodePoint()
                if (point < 0) break
                recent.add(point)
            }
            recent.tail(input.offset)
        }
        val end = lastPage(requireNotNull(tail.eof))
        val start = tail.firstPage ?: end
        val header = if (start == end) "Tail (page $end)" else "Tail (pages $start–$end)"
        return "$header\n${tail.text}"
    }

    private fun readWindow(start: Long, end: Long): Window {
        if (start > 0) {
            readFrom(0) { input ->
                while (input.offset < HEADER_BYTES && input.readCodePoint() >= 0) Unit
            }
        }
        // A code point belongs to the page containing its last byte. Looking back three
        // bytes allows a page to include a character that started on the previous page.
        val offset = (start - 3).coerceAtLeast(0)
        return readFrom(offset) { input ->
            if (offset > 0) input.discardPartialCodePoint()
            val text = StringBuilder()
            var firstPage: Long? = null
            while (input.offset < end) {
                val point = input.readCodePoint()
                if (point < 0) break
                if (input.offset > start && input.offset <= end) {
                    if (firstPage == null) firstPage = lastPage(input.offset)
                    text.appendCodePoint(point)
                }
            }
            Window(text.toString(), input.offset.takeUnless { input.hasByte() }, firstPage)
        }
    }

    private inline fun <T> readFrom(offset: Long, read: (Utf8Input) -> T): T {
        checkCancelled()
        try {
            val result = openAt(offset).use { read(Utf8Input(it, offset, checkCancelled)) }
            checkCancelled()
            return result
        } catch (error: IOException) {
            checkCancelled()
            throw error
        }
    }

    private class Match(val firstPage: Long, val lastPage: Long, val excerpt: StringBuilder) {
        var remainingContext = CONTEXT_POINTS
    }

    private data class Window(val text: String, val eof: Long?, val firstPage: Long?)

    private class CodePointRing(capacity: Int) {
        private val points = IntArray(capacity)
        private var next = 0
        private var size = 0

        fun add(point: Int) {
            points[next] = point
            next = (next + 1) % points.size
            if (size < points.size) size++
        }

        fun appendTo(text: StringBuilder, count: Int = size): StringBuilder {
            var index = (next - count + points.size) % points.size
            repeat(count) {
                text.appendCodePoint(points[index])
                index = (index + 1) % points.size
            }
            return text
        }

        fun tail(end: Long): Window {
            val start = (end - PAGE_BYTES).coerceAtLeast(0)
            var offset = end
            var index = next
            var count = 0
            var firstEnd = end
            while (offset > start && count < size) {
                firstEnd = offset
                index = (index - 1 + points.size) % points.size
                offset -= utf8Width(points[index])
                count++
            }
            return Window(appendTo(StringBuilder(), count).toString(), end, lastPage(firstEnd))
        }
    }

    private class Utf8Input(
        private val stream: InputStream,
        start: Long,
        private val checkCancelled: () -> Unit,
    ) {
        private val buffer = ByteArray(8 * 1024)
        private var next = 0
        private var available = 0
        private var pdfPrefix = if (start == 0L) 0 else -1
        var offset = start
            private set

        fun hasByte(): Boolean {
            if (next < available) return true
            if (available < 0) return false
            checkCancelled()
            next = 0
            available = stream.read(buffer)
            if (available == 0) {
                val byte = stream.read()
                if (byte < 0) available = -1 else {
                    buffer[0] = byte.toByte()
                    available = 1
                }
            }
            return available > 0
        }

        fun discardPartialCodePoint() {
            val end = offset + 3
            while (hasByte() && (buffer[next].toInt() and 0xc0) == 0x80) {
                if (offset == end) invalidText()
                readByte()
            }
        }

        fun readCodePoint(): Int {
            val first = readByte()
            val point = when (first) {
                -1 -> return -1
                in 0..0x7f -> first
                in 0xc2..0xdf -> ((first and 0x1f) shl 6) or continuation()
                in 0xe0..0xef -> ((first and 0x0f) shl 12) or (continuation() shl 6) or continuation()
                in 0xf0..0xf4 -> ((first and 0x07) shl 18) or (continuation() shl 12) or
                    (continuation() shl 6) or continuation()
                else -> invalidText()
            }
            if ((first >= 0xf0 && point !in 0x10000..0x10ffff) ||
                (first >= 0xe0 && point < 0x800) || point in 0xd800..0xdfff ||
                (Character.isISOControl(point) && point !in ALLOWED_CONTROLS)
            ) invalidText()
            if (offset == 3L && point == 0xfeff) return readCodePoint()
            if (pdfPrefix >= 0) {
                pdfPrefix = if (point == PDF_SIGNATURE[pdfPrefix].code) pdfPrefix + 1 else -1
                if (pdfPrefix == PDF_SIGNATURE.length) invalidText()
            }
            return point
        }

        private fun readByte(): Int {
            if (!hasByte()) return -1
            offset++
            return buffer[next++].toInt() and 0xff
        }

        private fun continuation(): Int {
            val byte = readByte()
            if (byte !in 0x80..0xbf) invalidText()
            return byte and 0x3f
        }
    }

    private companion object {
        const val PAGE_BYTES = 12 * 1024
        const val HEADER_BYTES = 4 * 1024
        const val MAX_QUERY_CHARS = 256
        const val MAX_MATCHES = 8
        const val CONTEXT_POINTS = 64
        const val PDF_SIGNATURE = "%PDF-"
        val ALLOWED_CONTROLS = setOf('\t'.code, '\r'.code, '\n'.code, '\u000C'.code)

        fun lastPage(length: Long): Long = ((length - 1).coerceAtLeast(0) / PAGE_BYTES) + 1

        fun utf8Width(point: Int): Int = when {
            point < 0x80 -> 1
            point < 0x800 -> 2
            point < 0x10000 -> 3
            else -> 4
        }

        fun invalidText(): Nothing = throw DocumentReadException("请选择 UTF-8 编码的文本文件")

        fun prefixLengths(needle: IntArray): IntArray {
            val lengths = IntArray(needle.size)
            var matched = 0
            for (index in 1 until needle.size) {
                while (matched > 0 && needle[index] != needle[matched]) matched = lengths[matched - 1]
                if (needle[index] == needle[matched]) matched++
                lengths[index] = matched
            }
            return lengths
        }
    }
}
