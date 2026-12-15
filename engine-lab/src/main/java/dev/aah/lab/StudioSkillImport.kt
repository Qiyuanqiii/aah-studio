package dev.aah.lab

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

private const val SKILL_BYTES = 64 * 1024
private const val PACKAGE_BYTES = 2 * 1024 * 1024
private const val PACKAGE_ENTRIES = 128

/** One immutable preview. Never reopen the source URI or use a ZIP member name as a destination. */
internal class StudioSkillImport private constructor(
    val name: String,
    val description: String,
    val pages: List<String>,
    val byteCount: Int,
    val skippedFiles: Int,
) {
    val content = pages.joinToString("")
    val path = ".agents/skills/$name/SKILL.md"

    companion object {
        fun read(input: InputStream, cache: File): StudioSkillImport {
            val source = input.buffered()
            source.mark(2)
            val archive = source.read() == 'P'.code && source.read() == 'K'.code
            source.reset()
            if (!archive) return parse(source.skillBytes(), 0)

            // ZipFile validates the directory and lets us skip every other member without inflating it.
            val file = File.createTempFile("skill-", ".zip", cache)
            try {
                file.outputStream().use { source.copyLimited(it, PACKAGE_BYTES, "技能压缩包不能超过 2 MiB") }
                return ZipFile(file).use { readPackage(it) }
            } catch (failure: IOException) {
                throw IllegalArgumentException("无法读取技能压缩包，请选择完整、未加密的 ZIP 文件", failure)
            } finally {
                Files.deleteIfExists(file.toPath())
            }
        }

        private fun readPackage(zip: ZipFile): StudioSkillImport {
            require(zip.size() <= PACKAGE_ENTRIES) { "技能压缩包最多包含 128 项" }
            var markdown: ZipEntry? = null
            var files = 0
            val seen = mutableSetOf<String>()
            for (entry in zip.entries()) {
                val path = entry.name.removeSuffix("/")
                val parts = path.split('/')
                require(path.length <= 1024 && parts.size <= 40 &&
                    parts.all { it.length in 1..255 } && ProjectRepositoryContext.allowsDirectory(path) &&
                    seen.add(path.lowercase())) { "压缩包包含不支持的路径或重复条目" }
                if (entry.isDirectory) continue
                files++
                if (!parts.last().equals("SKILL.md", ignoreCase = true)) continue
                require(parts.size <= 2 && parts.last() == "SKILL.md" && markdown == null) {
                    "请在压缩包根目录或一层子目录中只放一份 SKILL.md"
                }
                markdown = entry
            }
            val entry = requireNotNull(markdown) { "压缩包中找不到 SKILL.md" }
            require(entry.size in 1..SKILL_BYTES.toLong()) { "SKILL.md 不能为空或超过 64 KiB" }
            val bytes = zip.getInputStream(entry).use { it.skillBytes() }
            require(bytes.size.toLong() == entry.size && CRC32().apply { update(bytes) }.value == entry.crc) {
                "压缩包中的 SKILL.md 校验失败"
            }
            return parse(bytes, files - 1)
        }

        private fun parse(bytes: ByteArray, skipped: Int): StudioSkillImport {
            // Use the same first page and metadata parser as AndroidProjectTree.findStudioSkill.
            val pages = try {
                ProjectTextReader(bytes.inputStream()).use { reader ->
                    buildList<String> {
                        do {
                            val page = reader.readPage(reader.position, 4096, 80)
                            add(page.content)
                        } while (page.next != null)
                    }
                }
            } catch (failure: CharacterCodingException) {
                throw IllegalArgumentException("请使用 UTF-8 编码的 SKILL.md", failure)
            } catch (failure: ProjectTextFormatException) {
                throw IllegalArgumentException("SKILL.md 含有非文本字符", failure)
            }
            val metadata = requireNotNull(studioSkillMetadata(pages.first())) {
                "请检查 SKILL.md 开头的 YAML：需要 name 和 description，并在前 80 行、4096 个字符内以 --- 结束"
            }
            require(validStudioSkillName(metadata.name)) { "技能名称只允许 1 至 64 个小写字母、数字和分隔用的连字符" }
            val preview = StudioSkillImport(metadata.name, metadata.description, pages, bytes.size, skipped)
            require(ProjectRepositoryContext.allowsFile(preview.path)) { "该技能名称属于工程保留目录" }
            return preview
        }
    }
}

private fun InputStream.skillBytes(): ByteArray = ByteArrayOutputStream().also {
    copyLimited(it, SKILL_BYTES, "请选择不超过 64 KiB 的 SKILL.md，或包含它的 ZIP 文件")
}.toByteArray()

private fun InputStream.copyLimited(output: OutputStream, limit: Int, error: String) {
    val buffer = ByteArray(8192)
    var remaining = limit
    while (true) {
        if (Thread.currentThread().isInterrupted) throw CancellationException()
        val count = read(buffer, 0, minOf(buffer.size, remaining + 1))
        if (count < 0) break
        require(count in 1..remaining) { error }
        output.write(buffer, 0, count)
        remaining -= count
    }
}
