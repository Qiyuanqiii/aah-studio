package dev.aah.lab

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class StudioAttachmentException(message: String) : IOException(message)

private const val MIB = 1024 * 1024
private const val SOURCE_LIMIT = 4 * MIB
private const val EXPANDED_LIMIT = 8 * MIB
private const val MAX_ENTRIES = 128
private const val LIST_PAGE = 8
private const val TEXT_PAGE = 2 * 1024

/** The only persistent handle is the existing project grant. A source URI never leaves the importer. */
internal class StudioProjectAttachment private constructor(
    private val owner: String,
    val displayName: String,
    val byteCount: Long,
    val isZip: Boolean,
    entries: List<TextEntry>,
    val synthesizedName: Boolean = false,
) {
    val reference = "attachment://" + UUID.randomUUID()
    val entryCount = entries.size
    private val retained = entries.sumOf { it.bytes.size }
    @Volatile private var snapshot: List<TextEntry>? = entries

    fun belongsTo(project: Uri) = project.toString() == owner
    fun release() { snapshot = null }

    private fun files() = snapshot ?: throw StudioAttachmentException("附件已释放，请重新选择")
    private fun ref(index: Int) = "$reference/" + (index + 1)
    private fun find(id: String) = files().withIndex().firstOrNull { ref(it.index) == id }?.value
    fun entryName(id: String) = find(id)?.name

    fun checkSubmission(scope: StudioTaskScope, selected: String?, pending: List<StudioProjectAttachment>) {
        checkProject(scope, selected)
        if (this in pending) throw StudioAttachmentException("这份附件已提交，请重新选择")
        if (pending.size >= 4 || pending.sumOf { it.retained } + retained > 12 * MIB)
            throw StudioAttachmentException("附件队列已满，请先完成或取消其他附件任务")
    }

    fun checkProject(scope: StudioTaskScope, selected: String?) {
        if (scope.mode != TaskMode.PROJECT || scope.target != owner || selected != owner)
            throw StudioAttachmentException("工程已切换，请在当前工程重新选择附件")
        files()
    }

    // Switching the visible project must not destroy a queued task. Paused tasks retain their snapshot.
    fun requireSelected(selected: String?) {
        files()
        if (selected != owner) throw TaskHold(RunPhase.REVIEW, "请切回这条任务的原工程并核对授权后继续")
    }

    // Check the entire immutable snapshot before model approval, not just each individual page.
    fun checkCredential(key: String, extensions: StudioExtensionSettings? = null) {
        val credentials = listOf(key, extensions?.mcpToken.orEmpty()).filter { it.isNotEmpty() }
        if (credentials.isEmpty()) return
        for (file in files()) {
            val body = file.bytes.toString(Charsets.UTF_8)
            if (credentials.any { it in file.name || it in body })
                throw StudioAttachmentException("附件含当前服务凭据，请移除敏感信息后重选")
        }
    }

    fun list(offset: Int): String {
        val entries = files()
        if (offset !in entries.indices) throw StudioAttachmentException("附件目录续页位置无效")
        val end = minOf(entries.size, offset + LIST_PAGE)
        return buildJsonObject {
            put("untrusted", true)
            put("entries", JsonArray((offset until end).map { index ->
                val file = entries[index]
                buildJsonObject {
                    put("reference", ref(index))
                    put("path", file.name)
                    put("bytes", file.bytes.size)
                    put("pages", file.pages)
                }
            }))
            if (end < entries.size) put("next_offset", end)
        }.toString()
    }

    fun read(id: String, page: Int): String {
        val file = find(id) ?: throw StudioAttachmentException("引用不属于本次附件，请先列出附件目录")
        if (page !in 1..file.pages) throw StudioAttachmentException("附件页码超出范围")
        return buildJsonObject {
            put("untrusted", true)
            put("reference", id)
            put("page", page)
            put("pages", file.pages)
            put("content", file.page(page))
            if (page < file.pages) put("next_page", page + 1)
        }.toString()
    }

    private class TextEntry(val name: String, val bytes: ByteArray) {
        private val cuts = buildList {
            add(0)
            while (last() < bytes.size) add(cut(last() + TEXT_PAGE))
        }.toIntArray()
        val pages = cuts.lastIndex

        // Adjacent pages share exactly the same cut, even across a UTF-8 character or CRLF.
        private fun cut(offset: Int): Int {
            if (offset >= bytes.size) return bytes.size
            var at = offset
            while (at > 0 && bytes[at].toInt() and 0xc0 == 0x80) at--
            if (at > 0 && bytes[at] == 10.toByte() && bytes[at - 1] == 13.toByte()) at--
            return at
        }

        fun page(number: Int): String {
            val start = cuts[number - 1]
            return String(bytes, start, cuts[number] - start, Charsets.UTF_8)
        }
    }

    companion object {
        fun importFile(context: Context, project: Uri, source: Uri): StudioProjectAttachment = safeAttachment {
            if (source.scheme != ContentResolver.SCHEME_CONTENT) throw StudioAttachmentException("请用系统选择器选择附件")
            val tree = AndroidProjectTree(context, project)
            tree.checkAccess()
            val resolver = context.contentResolver
            val reportedName = SelectedDocument.displayNameOrNull(resolver, source)
            val name = reportedName ?: "已选文件"
            val input = resolver.openInputStream(source) ?: throw StudioAttachmentException("无法打开所选附件")
            input.use { importSnapshot(project.toString(), name, it, context.cacheDir, synthesizedName = reportedName == null) }.also { tree.checkAccess() }
        }

        @Synchronized
        internal fun importSnapshot(owner: String, name: String, input: InputStream, cache: File,
            synthesizedName: Boolean = false): StudioProjectAttachment =
            safeAttachment {
                if (owner.isBlank() || '/' in name || !safeName(name) || !ProjectRepositoryContext.allowsDirectory(name))
                    throw StudioAttachmentException("请选择名称有效且不含敏感信息的文本或 ZIP")
                val source = input.buffered()
                source.mark(4)
                val zip = name.endsWith(".zip", ignoreCase = true) ||
                    (source.read() == 80 && source.read() == 75 && source.read() in setOf(3, 5, 7))
                source.reset()
                if (zip) return@safeAttachment readZip(owner, name, source, cache, synthesizedName)
                if (!textCandidate(name)) throw StudioAttachmentException("不支持此附件类型")
                val bytes = source.limitedBytes(SOURCE_LIMIT)
                if (!bytes.isReadableText()) throw StudioAttachmentException("请选择非空、无敏感信息的 UTF-8 文本")
                StudioProjectAttachment(owner, name, bytes.size.toLong(), false, listOf(TextEntry(name, bytes)), synthesizedName)
            }

        private fun readZip(owner: String, name: String, source: InputStream, cache: File,
            synthesizedName: Boolean): StudioProjectAttachment {
            // ZipFile validates the central directory. Never use an entry path as a filesystem destination.
            val temp = File.createTempFile("turn-attachment-", ".zip", cache)
            try {
                val size = temp.outputStream().use { source.copyBounded(it, SOURCE_LIMIT) }
                val entries = ZipFile(temp).use { zip ->
                    temp.delete() // Unlink while the descriptor is open if the filesystem permits.
                    if (zip.size() > MAX_ENTRIES) throw StudioAttachmentException("ZIP 最多包含 128 项")
                    val seen = mutableSetOf<String>()
                    var expanded = 0L
                    var retained = 0
                    val texts = mutableListOf<TextEntry>()
                    for (entry in zip.entries()) {
                        checkAttachmentCancellation()
                        val path = entry.name.removeSuffix("/")
                        if (!seen.add(path.lowercase())) throw StudioAttachmentException("ZIP 中有同名条目")
                        if (entry.size !in 0..(EXPANDED_LIMIT - expanded))
                            throw StudioAttachmentException("ZIP 展开后不能超过 8 MiB")
                        expanded += entry.size
                        if (entry.isDirectory || entry.size == 0L || !safeName(path) ||
                            !textCandidate(path)) continue
                        if (entry.size > SOURCE_LIMIT) throw StudioAttachmentException("单个 ZIP 文本不能超过 4 MiB")
                        val bytes = zip.getInputStream(entry).use { it.limitedBytes(entry.size.toInt()) }
                        if (entry.size != bytes.size.toLong() || entry.crc != CRC32().apply { update(bytes) }.value)
                            throw StudioAttachmentException("ZIP 条目校验失败，请重新导出")
                        if (!bytes.isReadableText()) continue
                        retained += bytes.size
                        if (retained > SOURCE_LIMIT) throw StudioAttachmentException("ZIP 内可读文本合计不能超过 4 MiB")
                        texts += TextEntry(path, bytes)
                    }
                    texts
                }
                if (entries.isEmpty()) throw StudioAttachmentException("ZIP 中没有可用的 UTF-8 文本")
                return StudioProjectAttachment(owner, name, size.toLong(), true, entries, synthesizedName)
            } finally {
                Files.deleteIfExists(temp.toPath())
            }
        }
    }
}

private fun InputStream.copyBounded(out: OutputStream, limit: Int): Int {
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        checkAttachmentCancellation()
        val count = read(buffer, 0, minOf(buffer.size, limit - total + 1))
        if (count < 0) return total
        if (count !in 1..(limit - total)) throw StudioAttachmentException("附件超过 4 MiB 或 ZIP 条目大小有误")
        out.write(buffer, 0, count)
        total += count
    }
}

private fun InputStream.limitedBytes(limit: Int) = ByteArrayOutputStream().also { copyBounded(it, limit) }.toByteArray()

private val unsupportedMedia = setOf(
    // SVG is permitted only as UTF-8 source text. Never decode images or expand nested archives.
    "jpg", "jpeg", "jfif", "png", "apng", "gif", "heic", "heif", "webp", "avif", "bmp", "ico", "tif", "tiff", "jxl", "svgz",
    "mp4", "webm", "mov", "mp3", "wav", "ogg",
    "sqlite", "sqlite3", "db", "rar", "7z", "tar", "bz2", "xz", "zst", "docx", "xlsx", "pptx",
)
private fun textCandidate(path: String) = ProjectRepositoryContext.allowsFile(path) &&
    path.substringAfterLast('.', "").lowercase() !in unsupportedMedia

private val credentialMarker = Regex(
    """(?i)Bearer\s+\S|\bsk-[a-z0-9_-]+|-----BEGIN [A-Z ]*PRIVATE KEY-----|""" +
        """(?:api[_-]?key|access[_-]?token|client[_-]?secret|password)["']?\s*[:=]\s*["']?[^\s"']""",
)

private fun safeName(path: String) = path.length in 1..160 && path.toByteArray().size <= 240 &&
    path.split('/').let { it.size <= 32 && it.all { part -> part.isNotBlank() && part == part.trim() } } &&
    path.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } &&
    !credentialMarker.containsMatchIn(path)

private fun ByteArray.isReadableText(): Boolean {
    if (isEmpty()) return false
    try {
        InputStreamReader(inputStream(), Charsets.UTF_8.newDecoder()).use { reader ->
            val buffer = CharArray(8192)
            var tail = ""
            while (true) {
                checkAttachmentCancellation()
                val count = reader.read(buffer)
                if (count < 0) break
                val text = tail + String(buffer, 0, count)
                if (text.any { it.isISOControl() && it !in "\t\r\n\u000C" } || credentialMarker.containsMatchIn(text)) return false
                tail = text.takeLast(128)
            }
        }
        return true
    } catch (_: CharacterCodingException) {
        return false
    }
}

private fun checkAttachmentCancellation() {
    if (Thread.currentThread().isInterrupted) throw CancellationException("已取消导入附件")
}

internal inline fun <T> safeAttachment(block: () -> T): T {
    try {
        checkAttachmentCancellation()
        return block().also { checkAttachmentCancellation() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: InterruptedException) {
        throw CancellationException("已取消导入附件")
    } catch (e: StudioAttachmentException) {
        throw e
    } catch (_: ProjectAccessException) {
        throw StudioAttachmentException("无法访问当前工程，请检查授权并重新打开工程")
    } catch (_: SecurityException) {
        throw StudioAttachmentException("附件或工程授权已失效，请重新选择")
    } catch (_: Exception) {
        checkAttachmentCancellation()
        throw StudioAttachmentException("无法读取附件，请检查工程授权和文件，ZIP 须完整且未加密")
    }
}
