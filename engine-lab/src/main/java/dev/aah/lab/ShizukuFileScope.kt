package dev.aah.lab

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException

internal const val SHIZUKU_SHELL_UID = 2000
internal const val SHIZUKU_TEXT_BYTES = 32 * 1024

internal object ShizukuFileScope {
    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    fun path(packageName: String, relativePath: String, file: Boolean): List<String> {
        require(packageName.length <= 255 && packagePattern.matches(packageName)) { "请输入有效的 Android 包名" }
        require(relativePath.length <= 4096 && relativePath.toByteArray(Charsets.UTF_8).size <= 4096) { "相对路径过长" }
        val parts = relativePath.split('/')
        require(parts.size <= 32 && parts.all(::validName)) { "请输入有效的相对路径" }
        require(parts.first() == "files" || parts.first() == "cache") { "相对路径必须从 files 或 cache 开始" }
        require(!file || parts.size > 1) { "请选择具体文件" }
        return listOf("Android", "data", packageName) + parts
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
