package dev.aah.lab

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal const val STUDIO_ARCHIVE_SOURCE_BYTES = 4L * 1024 * 1024
private const val ARCHIVE_EXPANDED_BYTES = 8L * 1024 * 1024
private const val ARCHIVE_ENTRY_COUNT = 128
private const val ARCHIVE_INDEX_COUNT = 512
private const val ARCHIVE_LIST_PAGE = 48
private const val ARCHIVE_TEXT_BYTES = 512 * 1024
private const val ARCHIVE_PAGE_BYTES = 2 * 1024
private const val ARCHIVE_TEXT_PAGES = 272

internal fun String.isStudioArchivePreview() = endsWith(".zip", ignoreCase = true)

internal class StudioArchivePreviewException(message: String) : IOException(message)

internal data class StudioArchiveEntry(
    val path: String,
    val name: String,
    val bytes: Long,
    val isDirectory: Boolean,
    val canReadText: Boolean,
)

internal data class StudioArchivePage(val entries: List<StudioArchiveEntry>, val nextOffset: Int? = null)

/** Text only: the UI must not dispatch any archive member to an HTML, SVG, or media renderer. */
internal class StudioArchiveText private constructor(private val bytes: ByteArray) {
    private val bounds = buildList {
        add(0)
        if (bytes.isEmpty()) add(0)
        while (last() < bytes.size) {
            archiveCancellation()
            var end = minOf(last() + ARCHIVE_PAGE_BYTES, bytes.size)
            if (end < bytes.size) {
                while ((bytes[end].toInt() and 0xc0) == 0x80) end--
                if (bytes[end] == 0x0a.toByte() && bytes[end - 1] == 0x0d.toByte()) end--
            }
            add(end)
            if (size > ARCHIVE_TEXT_PAGES + 1) throw StudioArchivePreviewException("ZIP 文本页数超过上限")
        }
    }

    // Index once while the source is opened. CRLF is never split by a page boundary,
    // and no byte of a multibyte UTF-8 code point can be mistaken for CR or LF.
    private val firstLines = IntArray(bounds.lastIndex).apply {
        var line = 1
        for (page in indices) {
            archiveCancellation()
            this[page] = line
            if (page == lastIndex) break
            for (i in bounds[page] until bounds[page + 1]) {
                when (bytes[i].toInt()) {
                    13 -> line++
                    10 -> if (i == 0 || bytes[i - 1].toInt() != 13) line++
                }
            }
        }
    }

    val pageCount = bounds.lastIndex
    fun firstLine(number: Int): Int {
        require(number in 1..pageCount) { "ZIP 文本页码超出范围" }
        return firstLines[number - 1]
    }

    fun page(number: Int): String {
        require(number in 1..pageCount) { "ZIP 文本页码超出范围" }
        return String(bytes, bounds[number - 1], bounds[number] - bounds[number - 1], Charsets.UTF_8)
    }

    companion object {
        internal fun read(input: InputStream, entry: ZipEntry): StudioArchiveText {
            val length = entry.size
            if (length !in 0..ARCHIVE_TEXT_BYTES.toLong()) throw StudioArchivePreviewException("单个 ZIP 文本预览最多 512 KiB")
            val out = ByteArrayOutputStream(length.toInt())
            // Bound the actual decoded bytes by their declared size (also checked against the archive-wide limit).
            val count = input.copyArchiveBytes(out, length, "ZIP 条目大小不一致")
            val bytes = out.toByteArray()
            if (count != length || entry.crc != CRC32().apply { update(bytes) }.value) {
                throw StudioArchivePreviewException("ZIP 条目校验失败")
            }
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
            } catch (_: CharacterCodingException) {
                throw StudioArchivePreviewException("此条目不是 UTF-8 文本")
            }
            if (text.any { it.isISOControl() && it !in "\t\r\n\u000c" }) {
                throw StudioArchivePreviewException("此条目不是 UTF-8 文本")
            }
            return StudioArchiveText(bytes)
        }
    }
}

/** A local UI snapshot with no source URI, model attachment registration, or extraction destination. */
internal class StudioArchivePreview private constructor(
    val displayName: String,
    val byteCount: Long,
    private val zip: ZipFile,
    private val remainingSnapshot: File?,
    private val index: Map<String, Node>,
) : Closeable {
    private class Node(val info: StudioArchiveEntry, val zipEntry: ZipEntry?)

    private val byParent = index.values.map(Node::info).groupBy { it.path.substringBeforeLast('/', "") }
        .mapValues { (_, entries) ->
            entries.sortedWith(compareBy<StudioArchiveEntry> { !it.isDirectory }
                .thenBy { it.name.lowercase(Locale.ROOT) }.thenBy { it.name })
        }

    private val closed = AtomicBoolean()

    fun list(directory: String = "", offset: Int = 0): StudioArchivePage {
        ensureOpen()
        if (directory.isNotEmpty() && index[directory]?.info?.isDirectory != true) {
            throw StudioArchivePreviewException("找不到 ZIP 目录")
        }
        val entries = byParent[directory].orEmpty()
        if (offset < 0 || offset != 0 && offset >= entries.size) throw StudioArchivePreviewException("ZIP 目录续页位置无效")
        val end = minOf(offset + ARCHIVE_LIST_PAGE, entries.size)
        return StudioArchivePage(entries.subList(offset, end).toList(), end.takeIf { it < entries.size })
    }

    fun readText(path: String): StudioArchiveText = archiveOperation {
        ensureOpen()
        val node = index[path]?.takeIf { it.info.canReadText }
            ?: throw StudioArchivePreviewException("此 ZIP 条目不能作为文本预览")
        val entry = checkNotNull(node.zipEntry)
        zip.getInputStream(entry).use { StudioArchiveText.read(it, entry) }.also { ensureOpen() }
    }

    private fun ensureOpen() {
        archiveCancellation()
        if (closed.get()) throw StudioArchivePreviewException("ZIP 预览已关闭，请重新打开")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            zip.close()
        } finally {
            remainingSnapshot?.delete()
        }
    }

    companion object {
        fun openSelected(context: Context, source: Uri): StudioArchivePreview = archiveOperation {
            if (source.scheme != ContentResolver.SCHEME_CONTENT) {
                throw StudioArchivePreviewException("请用系统文件选择器打开 ZIP")
            }
            val resolver = context.contentResolver
            val name = SelectedDocument.displayName(resolver, source)
            snapshot(name, context.cacheDir) { output ->
                val input = resolver.openInputStream(source) ?: throw StudioArchivePreviewException("无法打开所选 ZIP")
                input.use { it.copyArchiveBytes(output, STUDIO_ARCHIVE_SOURCE_BYTES, "ZIP 文件不能超过 4 MiB") }
            }
        }

        // The caller must resolve and copy one already selected project path through the SAF
        // view boundary, never from a path supplied by an archive member or model output.
        internal fun openProjectSnapshot(path: String, cache: File, copy: (OutputStream) -> Long): StudioArchivePreview = archiveOperation {
            if (!path.isStudioArchivePreview()) throw StudioArchivePreviewException("仅支持 ZIP 预览")
            snapshot(path.substringAfterLast('/'), cache, copy)
        }

        internal fun openSnapshot(name: String, input: InputStream, cache: File): StudioArchivePreview = archiveOperation {
            snapshot(name, cache) { input.copyArchiveBytes(it, STUDIO_ARCHIVE_SOURCE_BYTES, "ZIP 文件不能超过 4 MiB") }
        }

        private fun snapshot(name: String, cache: File, copy: (OutputStream) -> Long): StudioArchivePreview {
            val temp = File.createTempFile("archive-preview-", ".zip", cache)
            var zip: ZipFile? = null
            try {
                val bytes = temp.outputStream().use { copy(ArchiveSnapshotOutput(it)) }
                archiveCancellation()
                if (bytes !in 0..STUDIO_ARCHIVE_SOURCE_BYTES || temp.length() != bytes)
                    throw StudioArchivePreviewException("ZIP 文件不能超过 4 MiB")
                val archive = ZipFile(temp)
                zip = archive
                // Android can unlink the private file while ZipFile owns its descriptor. If the
                // filesystem won't, keep only this path for deletion, never the original URI.
                val leftover = temp.takeUnless(File::delete)
                val contents = buildIndex(archive)
                archiveCancellation()
                val safeName = name.substringAfterLast('/').substringAfterLast('\\')
                    .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                    .take(160).dropLastWhile(Character::isHighSurrogate).ifBlank { "ZIP 文件" }
                return StudioArchivePreview(safeName, bytes, archive, leftover, contents)
            } catch (failure: Throwable) {
                runCatching { zip?.close() }
                runCatching { temp.delete() }
                throw failure
            }
        }

        private fun buildIndex(zip: ZipFile): Map<String, Node> {
            if (zip.size() > ARCHIVE_ENTRY_COUNT) throw StudioArchivePreviewException("ZIP 最多包含 128 项")
            val nodes = linkedMapOf<String, Node>()
            val explicit = mutableSetOf<String>()
            val canonicalNames = mutableMapOf<String, String>()
            var declaredBytes = 0L
            fun key(path: String) = Normalizer.normalize(path, Normalizer.Form.NFC).lowercase(Locale.ROOT)
            fun put(path: String, directory: Boolean, entry: ZipEntry?) {
                val canonical = key(path)
                val previousPath = canonicalNames.putIfAbsent(canonical, path)
                val previous = nodes[path]
                if (previousPath != null && previousPath != path || previous != null && previous.info.isDirectory != directory) {
                    throw StudioArchivePreviewException("ZIP 中有重名文件或目录")
                }
                if (previous == null || entry != null) {
                    val size = if (directory) 0L else checkNotNull(entry).size
                    val name = path.substringAfterLast('/')
                    nodes[path] = Node(StudioArchiveEntry(path, name, size, directory,
                        !directory && size <= ARCHIVE_TEXT_BYTES && isArchiveTextName(name)), entry)
                    if (nodes.size > ARCHIVE_INDEX_COUNT) throw StudioArchivePreviewException("ZIP 目录过于复杂")
                }
            }
            for (entry in zip.entries()) {
                archiveCancellation()
                val path = if (entry.isDirectory) entry.name.removeSuffix("/") else entry.name
                if (!validArchivePathName(path)) throw StudioArchivePreviewException("ZIP 中含有不支持的条目路径")
                if (!explicit.add(key(path))) throw StudioArchivePreviewException("ZIP 中有重名文件或目录")
                if (entry.size !in 0..(ARCHIVE_EXPANDED_BYTES - declaredBytes)) {
                    throw StudioArchivePreviewException("ZIP 声明的展开总量不能超过 8 MiB")
                }
                declaredBytes += entry.size
                if (!ProjectRepositoryContext.allowsDirectory(path)) continue
                var parent = path.substringBeforeLast('/', "")
                while (parent.isNotEmpty()) {
                    put(parent, directory = true, entry = null)
                    parent = parent.substringBeforeLast('/', "")
                }
                put(path, entry.isDirectory, entry)
            }
            return nodes
        }
    }
}

private class ArchiveSnapshotOutput(output: OutputStream) : FilterOutputStream(output) {
    private var written = 0L
    private fun admit(length: Int) {
        archiveCancellation()
        if (length < 0 || length > STUDIO_ARCHIVE_SOURCE_BYTES - written) {
            throw StudioArchivePreviewException("ZIP 文件不能超过 4 MiB")
        }
        written += length
    }
    override fun write(value: Int) {
        admit(1)
        out.write(value)
    }
    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        admit(length)
        out.write(bytes, offset, length)
    }
}

private fun validArchivePathName(path: String): Boolean = path.length in 1..240 &&
    path.toByteArray(Charsets.UTF_8).size <= 480 &&
    path.split('/').let { segments ->
        segments.size <= 16 && segments.all { it.isNotBlank() && it == it.trim() && it != "." && it != ".." }
    } && path.none { it == '\\' || it == ':' || it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }

private val archiveTextExtensions = setOf(
    "txt", "md", "markdown", "html", "htm", "css", "js", "mjs", "cjs", "svg", "xml", "json", "csv",
    "tsv", "yaml", "yml", "toml", "ini", "kt", "kts", "java", "rs", "py", "go",
)
private val archiveTextNames = setOf("readme", "license", "licence", "notice", "changelog")
private fun isArchiveTextName(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase(Locale.ROOT) in archiveTextExtensions ||
        name.lowercase(Locale.ROOT) in archiveTextNames

private fun InputStream.copyArchiveBytes(output: OutputStream, limit: Long, error: String): Long {
    val buffer = ByteArray(8192)
    var copied = 0L
    while (true) {
        archiveCancellation()
        val count = read(buffer, 0, minOf(buffer.size.toLong(), limit - copied + 1).toInt())
        if (count < 0) return copied
        if (count == 0 || count > limit - copied) throw StudioArchivePreviewException(error)
        output.write(buffer, 0, count)
        copied += count
    }
}

private fun archiveCancellation() {
    if (Thread.currentThread().isInterrupted) throw CancellationException("已取消 ZIP 预览")
}

private inline fun <T> archiveOperation(block: () -> T): T {
    archiveCancellation()
    return try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: InterruptedException) {
        throw CancellationException("已取消 ZIP 预览")
    } catch (known: StudioArchivePreviewException) {
        throw known
    } catch (_: SecurityException) {
        throw StudioArchivePreviewException("ZIP 或工程授权已失效，请重新选择")
    } catch (_: ProjectAccessException) {
        throw StudioArchivePreviewException("无法打开当前工程中的 ZIP，请检查文件与授权")
    } catch (_: IllegalStateException) {
        archiveCancellation()
        throw StudioArchivePreviewException("ZIP 快照不可用，请重新打开")
    } catch (_: IOException) {
        archiveCancellation()
        throw StudioArchivePreviewException("无法读取 ZIP，请确认压缩包完整且未加密")
    }
}
